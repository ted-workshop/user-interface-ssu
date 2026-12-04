import { runAuthMail } from "../auth-mail";
import { EmailError, sendEmail } from "../email";
import {
  generateReportFromTranscript,
  OPENCODE_DEFAULT_MODEL,
  openCodeSummaryConfigSchema,
} from "../opencode-summary";
import { renderReportEmail } from "../report-mail";
import {
  generateReport,
  getVideoMetadata,
  SummaryError,
  summaryConfigSchema,
} from "../summary";
import { getTranscript, TranscriptError } from "../transcript";
import { ChannelFetchError, fetchChannelVideos } from "../youtube-videos";
import {
  claimAnalysis,
  completeAnalysis,
  failAnalysis,
  getAnalysisJob,
  markAnalysisDispatched,
  type OpenCodeGenerationProfile,
  parseGenerationProfile,
  recoverAnalysis,
} from "./analysis";
import {
  automationConfigured,
  claimChannelCheck,
  completeChannelCheck,
  failChannelCheck,
  getCheckTarget,
  listCheckTargets,
  MAX_NEW_VIDEOS_PER_CHECK,
  queueFollowUpCheck,
  recordCheckFailure,
  scheduleDueCheck,
  storeBaseline,
  storeNewVideos,
} from "./channels";
import {
  cancelUndispatchedDelivery,
  claimDelivery,
  completeDelivery,
  failDelivery,
  getDeliveryMessage,
  markDeliveryDispatched,
  recoverDeliveries,
} from "./delivery";
import { unixNow } from "./shared";

export type JobProviders = {
  metadata: typeof getVideoMetadata;
  transcript: typeof getTranscript;
  generateFromTranscript: typeof generateReportFromTranscript;
  generate: typeof generateReport;
  send: typeof sendEmail;
  // 채널 확인 테스트는 외부 호출 대신 fixture를 넣어요.
  listVideos: typeof fetchChannelVideos;
  now: () => number;
};
const providers: JobProviders = {
  metadata: getVideoMetadata,
  transcript: getTranscript,
  generateFromTranscript: generateReportFromTranscript,
  generate: generateReport,
  send: sendEmail,
  listVideos: fetchChannelVideos,
  now: unixNow,
};

export async function runBackgroundJobs(
  env: Env,
  io: JobProviders = providers,
) {
  await recoverAnalysis(env.DB, io.now());
  await recoverDeliveries(env.DB, io.now());
  // 확인할 때가 된 채널 자동화만 확인 작업을 만들어요. 설정이 없으면 대기 행도 만들지 않아요.
  if (automationConfigured(env)) await scheduleDueCheck(env.DB, io.now());
  // 각 종류는 D1에서 한 개만 점유해 중첩 Cron도 동시에 같은 공급자를 호출하지 않아요.
  const outcomes = await Promise.allSettled([
    runAnalysis(env, io),
    runDelivery(env, io),
    runChannelCheck(env, io),
    runAuthMail(env, io.send, io.now()),
  ]);
  if (outcomes.some((outcome) => outcome.status === "rejected")) {
    console.error(JSON.stringify({ event: "job.storage_or_runtime_error" }));
    throw new Error(
      "영속 작업 실행을 마치지 못했어요. 다음 예약 실행에서 저장 상태를 확인해요.",
    );
  }
}

async function runAnalysis(env: Env, io: JobProviders) {
  const claim = await claimAnalysis(env.DB, io.now());
  if (!claim) return;
  const job = await getAnalysisJob(env.DB, claim.id);

  let metadata: Awaited<ReturnType<typeof getVideoMetadata>>;
  let profile: Awaited<ReturnType<typeof parseGenerationProfile>>;
  let plan: GenerationPlan;
  try {
    profile = await parseGenerationProfile(
      job.generationConfigJson,
      job.generationKey,
    );
    metadata = await io.metadata(
      `https://www.youtube.com/watch?v=${job.videoId}`,
    );
    if (profile.api === "interactions") {
      plan = { kind: "gemini", settings: geminiSettings(env, profile.model) };
    } else {
      const apiKey = env.OPENCODE_API_KEY?.trim();
      if (!apiKey) throw new SummaryError("configuration");
      try {
        plan = {
          kind: "opencode",
          apiKey,
          transcript: await io.transcript(metadata.videoId),
          profile,
        };
      } catch (error) {
        // 자막 실패는 영상·네트워크 상태만 남기고 자막 본문은 로그에 넣지 않아요.
        console.info(
          JSON.stringify({
            event: "analysis.transcript_fallback",
            jobId: claim.id,
            videoId: metadata.videoId,
            reason: error instanceof TranscriptError ? error.reason : "unknown",
            httpStatus:
              error instanceof TranscriptError ? error.httpStatus : null,
          }),
        );
        // 폴백 설정은 dispatch 전에 확인해, 공급자를 호출하지 않은 작업을 결과 불명으로 남기지 않아요.
        plan = {
          kind: "gemini",
          settings: geminiSettings(env, env.GEMINI_MODEL),
        };
      }
    }
  } catch (error) {
    await failAnalysis(
      env.DB,
      claim,
      error instanceof SummaryError ? error.reason : "configuration",
      io.now(),
    );
    return;
  }
  // 자막 조회는 공급자 호출이 아니므로 dispatch 표시와 660초 실행권을 쓰기 전에 끝내요.
  if (!(await markAnalysisDispatched(env.DB, claim, io.now()))) return;
  let report:
    | Awaited<ReturnType<typeof generateReport>>
    | Awaited<ReturnType<typeof generateReportFromTranscript>>;
  let defaultModel: string;
  try {
    if (plan.kind === "gemini") {
      defaultModel = plan.settings.model;
      report = await io.generate(plan.settings, metadata);
    } else {
      defaultModel = plan.profile.model;
      report = await io.generateFromTranscript(
        {
          apiKey: plan.apiKey,
          model: plan.profile.model,
          reasoningEffort: plan.profile.reasoningEffort,
          timeoutMs: plan.profile.timeoutMs,
        },
        metadata,
        plan.transcript,
      );
    }
  } catch (error) {
    const { code, usage } = generationFailure(error);
    const diagnostic =
      error instanceof SummaryError
        ? { providerReason: error.reason, providerStatus: error.httpStatus }
        : undefined;
    await failAnalysis(env.DB, claim, code, io.now(), usage, diagnostic);
    return;
  }
  // 공급자 성공 후 DB 오류는 공급자 실패로 덮어쓰거나 재호출하지 않아요.
  await completeAnalysis(
    env.DB,
    claim,
    {
      ...report,
      title: metadata.title,
      channel: metadata.channel,
      channelUrl: metadata.channelUrl,
      model: report.model ?? defaultModel,
    },
    io.now(),
  );
}

type GenerationPlan =
  | { kind: "gemini"; settings: ReturnType<typeof geminiSettings> }
  | {
      kind: "opencode";
      apiKey: string;
      transcript: Awaited<ReturnType<typeof getTranscript>>;
      profile: OpenCodeGenerationProfile;
    };

function geminiSettings(env: Env, model: string) {
  const settings = summaryConfigSchema.safeParse({
    apiKey: env.GEMINI_API_KEY,
    model,
  });
  if (!settings.success) throw new SummaryError("configuration");
  return settings.data;
}

function generationFailure(error: unknown) {
  if (!(error instanceof SummaryError))
    return { code: "provider_outcome_unknown", usage: null };

  switch (error.reason) {
    case "temporary":
      // 한 번만 호출하므로 503은 처리되지 않은 요청이에요. 사용자가 다시 시도할 수 있어요.
      if (error.httpStatus === 503)
        return { code: "temporary", usage: error.usage };
      // 다른 5xx는 공급자가 처리하다 실패했을 수 있어 결과 불명으로 남겨요.
      return { code: "provider_outcome_unknown", usage: error.usage };
    case "timeout":
    case "unknown":
      return { code: "provider_outcome_unknown", usage: error.usage };
    default:
      return { code: error.reason, usage: error.usage };
  }
}

async function runDelivery(env: Env, io: JobProviders) {
  const claim = await claimDelivery(env.DB, io.now());
  if (!claim) return;
  const message = await getDeliveryMessage(env.DB, claim.id);
  let html: string;
  try {
    html = renderReportEmail(message.title, message.bodyMarkdown);
  } catch (error) {
    // 렌더링 실패는 SMTP를 호출하지 않았으므로 결과 불명이 아니라 재시도하지 않는 실패예요.
    console.error(
      JSON.stringify({
        event: "delivery.render_failed",
        id: claim.id,
        errorName: error instanceof Error ? error.name : "unknown",
      }),
    );
    await failDelivery(env.DB, claim, "invalid_input", io.now());
    return;
  }
  if (!(await markDeliveryDispatched(env.DB, claim, io.now()))) {
    await cancelUndispatchedDelivery(env.DB, claim, io.now());
    return;
  }
  try {
    await io.send(
      { user: env.SMTP_USER, appPassword: env.SMTP_APP_PASSWORD },
      {
        deliveryId: claim.id,
        to: message.recipientEmail,
        subject: message.title.replace(/[\r\n]/g, " "),
        text: message.bodyMarkdown,
        html,
      },
    );
  } catch (error) {
    await failDelivery(
      env.DB,
      claim,
      error instanceof EmailError ? error.reason : "ambiguous",
      io.now(),
    );
    return;
  }
  await completeDelivery(env.DB, claim, io.now());
}

async function runChannelCheck(env: Env, io: JobProviders) {
  const claim = await claimChannelCheck(env.DB, io.now());
  if (!claim) return;
  const config = openCodeSummaryConfigSchema.safeParse({
    apiKey: env.OPENCODE_API_KEY,
  });
  if (!config.success) {
    await failChannelCheck(env.DB, claim, "configuration", io.now());
    return;
  }
  const listVideos = io.listVideos;
  // 한 invocation의 subrequest·공급자 사용량을 제한해요. 남은 구독은 다음 확인에서 이어가요.
  let budget = MAX_NEW_VIDEOS_PER_CHECK;
  for (const listed of await listCheckTargets(env.DB, claim, io.now())) {
    if (budget <= 0) break;
    // 공급자 호출 전에 중지·삭제·주소 삭제·주기 변경을 다시 확인해요.
    const target = await getCheckTarget(env.DB, claim, listed.id, io.now());
    if (!target) continue;
    let videos: Awaited<ReturnType<typeof listVideos>>;
    try {
      videos = await listVideos(env, target.youtubeChannelId);
    } catch (error) {
      const code =
        error instanceof ChannelFetchError
          ? error.code
          : "provider_unavailable";
      if (code === "configuration") {
        await failChannelCheck(env.DB, claim, "configuration", io.now());
        return;
      }
      await recordCheckFailure(env.DB, claim, target.id, code, io.now());
      continue;
    }
    try {
      if (target.baselineInitializedAt === null)
        await storeBaseline(env.DB, claim, target, videos, io.now());
      else
        budget = await storeNewVideos(
          env.DB,
          claim,
          target,
          videos,
          OPENCODE_DEFAULT_MODEL,
          budget,
          io.now(),
        );
    } catch (error) {
      // 원인 추적용으로 예외 이름과 작업 ID만 남겨요. 메시지 원문·주소·본문은 넣지 않아요.
      console.error(
        JSON.stringify({
          event: "check.channel_error",
          kind: "channel_check",
          jobId: claim.id,
          errorName: error instanceof Error ? error.name : "unknown",
        }),
      );
      // 한 채널의 저장 실패가 다른 계정의 확인을 막지 않게 채널 결과로 남기고 다음 주기로 미뤄요.
      await recordCheckFailure(
        env.DB,
        claim,
        target.id,
        "processing_failed",
        io.now(),
      );
    }
  }
  // 지금 확인은 구독이 상한보다 많으면 남은 구독을 확인할 후속 작업을 대기시켜요.
  if (claim.manual) await queueFollowUpCheck(env.DB, claim, io.now());
  await completeChannelCheck(env.DB, claim, io.now());
}
