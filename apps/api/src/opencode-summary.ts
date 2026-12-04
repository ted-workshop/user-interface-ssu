import { z } from "zod";
import {
  type getVideoMetadata,
  linkifyYoutubeTimestamps,
  REPORT_PROMPT,
  SummaryError,
} from "./summary";
import type { Transcript } from "./transcript";

const defaultEndpoint =
  "https://opencode.ai/inference/go/openai/v1/chat/completions";
export const OPENCODE_DEFAULT_MODEL = "gpt-6-luna";
export const OPENCODE_DEFAULT_REASONING_EFFORT = "high" as const;
export const OPENCODE_REASONING_EFFORTS = ["low", "high", "max"] as const;
export type OpenCodeReasoningEffort =
  (typeof OPENCODE_REASONING_EFFORTS)[number];
const defaultModel = OPENCODE_DEFAULT_MODEL;
const maxOutputTokens = 32_000;

export const openCodeSummaryConfigSchema = z.object({
  apiKey: z.string().trim().min(1),
  model: z.string().trim().min(1).default(defaultModel),
  reasoningEffort: z
    .enum(OPENCODE_REASONING_EFFORTS)
    .default(OPENCODE_DEFAULT_REASONING_EFFORT),
  timeoutMs: z.number().int().min(1_000).max(600_000).default(600_000),
  endpoint: z.string().url().default(defaultEndpoint),
});
export type OpenCodeSummaryConfig = z.input<typeof openCodeSummaryConfigSchema>;

/**
 * 자막을 근거로 OpenCode Go의 OpenAI 호환 엔드포인트에 리포트 생성을 요청해요.
 * 반환 모양은 기존 Gemini 생성 함수와 같아 영속 실행기가 그대로 저장할 수 있어요.
 */
export async function generateReportFromTranscript(
  config: OpenCodeSummaryConfig,
  video: Awaited<ReturnType<typeof getVideoMetadata>>,
  transcript: Transcript,
) {
  const parsed = openCodeSummaryConfigSchema.safeParse(config);
  if (!parsed.success) throw new SummaryError("configuration");
  const settings = parsed.data;
  const start = performance.now();
  let response: ReportResponse;
  try {
    response = await requestReport(settings, video, transcript);
  } catch (error) {
    if (error instanceof SummaryError) throw error;
    throw new SummaryError("unknown");
  }
  const text = response.choices[0]?.message.content?.trim();
  if (!text || text.length < 200)
    throw new SummaryError(
      "invalid_response",
      null,
      tokenUsage(response.usage),
    );
  return {
    markdown: linkifyYoutubeTimestamps(stripReasoning(text), video.url),
    model: response.model ?? settings.model,
    interactionId: response.id ?? null,
    generationMs: Math.round(performance.now() - start),
    usage: tokenUsage(response.usage),
    timestampVerification: "unverified" as const,
  };
}

async function requestReport(
  settings: z.output<typeof openCodeSummaryConfigSchema>,
  video: Awaited<ReturnType<typeof getVideoMetadata>>,
  transcript: Transcript,
) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), settings.timeoutMs);
  try {
    let response: Response;
    try {
      response = await fetch(settings.endpoint, {
        method: "POST",
        headers: {
          authorization: `Bearer ${settings.apiKey}`,
          "content-type": "application/json",
          // Go 라우팅·프롬프트 캐시가 대화를 구분할 수 있게 요청마다 세션 ID를 보내요.
          "x-opencode-session": `qletter-${video.videoId}-${crypto.randomUUID()}`,
        },
        body: JSON.stringify({
          model: settings.model,
          reasoning_effort: settings.reasoningEffort,
          max_tokens: maxOutputTokens,
          messages: [
            { role: "system", content: systemPrompt() },
            { role: "user", content: userPrompt(video, transcript) },
          ],
        }),
        signal: controller.signal,
      });
    } catch {
      throw controller.signal.aborted
        ? new SummaryError("timeout")
        : new SummaryError("temporary");
    }
    if (!response.ok) {
      const status = response.status;
      const reason =
        status === 401 || status === 403
          ? "configuration"
          : status === 429
            ? "quota"
            : status >= 500
              ? "temporary"
              : "provider_rejected";
      throw new SummaryError(reason, status);
    }
    let payload: unknown;
    try {
      payload = await response.json();
    } catch {
      // 응답 헤더를 받은 뒤 본문을 읽는 동안에도 같은 제한 시간을 적용해요.
      throw controller.signal.aborted
        ? new SummaryError("timeout")
        : new SummaryError("invalid_response");
    }
    const parsed = reportResponseSchema.safeParse(payload);
    if (!parsed.success) throw new SummaryError("invalid_response");
    return parsed.data;
  } finally {
    clearTimeout(timer);
  }
}

function systemPrompt() {
  return `${REPORT_PROMPT}

## 자막 기반 작성 규칙
- 영상 파일을 볼 수 없고, 아래 제공된 자막 전문만 근거로 작성합니다.
- 자막에 없는 사실·수치·발언은 추측하지 않고, 화자의 주장과 확인된 사실을 구분합니다.
- 타임스탬프는 자막 줄 앞의 [MM:SS] 또는 [H:MM:SS] 값을 그대로 쓰고, 링크의 초는 그 시각을 초로 환산합니다. 자막에 없는 시각을 만들지 않습니다.
- 자동 자막의 구어체 오인식은 문맥으로 바로잡되, 원문에 없는 내용을 추가하지 않습니다.
- 한국어 문장 안에 한자·중국어 단어를 섞지 않습니다.`;
}

function userPrompt(
  video: Awaited<ReturnType<typeof getVideoMetadata>>,
  transcript: Transcript,
) {
  return `영상 제목: ${video.title}
채널: ${video.channel}
영상 URL: ${video.url}
자막 언어: ${transcript.language} (${transcript.kind === "asr" ? "자동 생성" : "수동"})

다음은 이 영상의 자막 전문입니다. 자막을 근거로 지정된 형식의 한국어 리포트를 작성하세요.

## 자막
${transcript.text}`;
}

/** 모델이 본문에 섞어 보낸 사고 블록을 제거해요. */
function stripReasoning(text: string) {
  return text
    .replace(/<(?:think|thinking)>[\s\S]*?<\/(?:think|thinking)>/g, "")
    .trim();
}

function tokenUsage(usage: ReportResponse["usage"]) {
  return {
    inputTokens: usage?.prompt_tokens ?? null,
    outputTokens: usage?.completion_tokens ?? null,
    thoughtTokens: usage?.completion_tokens_details?.reasoning_tokens ?? null,
    toolUseTokens: null,
    cachedTokens: usage?.prompt_tokens_details?.cached_tokens ?? null,
    totalTokens: usage?.total_tokens ?? null,
  };
}

const reportResponseSchema = z.object({
  id: z.string().optional(),
  model: z.string().optional(),
  choices: z.array(
    z.object({
      message: z.object({
        content: z.string().optional(),
        reasoning_content: z.string().optional(),
      }),
    }),
  ),
  usage: z
    .object({
      prompt_tokens: z.number().optional(),
      completion_tokens: z.number().optional(),
      total_tokens: z.number().optional(),
      prompt_tokens_details: z
        .object({ cached_tokens: z.number().optional() })
        .optional(),
      completion_tokens_details: z
        .object({ reasoning_tokens: z.number().optional() })
        .optional(),
    })
    .optional(),
});
type ReportResponse = z.infer<typeof reportResponseSchema>;
