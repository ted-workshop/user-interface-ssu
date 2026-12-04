import { mkdir, rename, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import {
  generateReportFromTranscript,
  openCodeSummaryConfigSchema,
} from "../src/opencode-summary";
import {
  getVideoMetadata,
  parseYouTubeUrl,
  SummaryError,
} from "../src/summary";
import { getTranscript, TranscriptError } from "../src/transcript";

/**
 * Gemini 없이 YouTube 자막 + OpenCode Go 모델로 리포트를 만드는 v2 경로예요.
 * 기존 영속 실행기와 분리해 실제 품질·시간·비용을 비교하는 데만 써요.
 */
export async function runSummaryV2Command(args: string[], directory: string) {
  const [rawUrl, runId] = args;
  if (
    args.length !== 2 ||
    !rawUrl ||
    !runId ||
    !/^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$/.test(runId)
  ) {
    throw new SummaryError("invalid_url");
  }
  const video = parseYouTubeUrl(rawUrl);
  const credentials = await readCredentials(directory);
  const settings = openCodeSummaryConfigSchema.safeParse({
    ...credentials,
    apiKey: process.env.OPENCODE_API_KEY ?? credentials.apiKey,
  });
  if (!settings.success) throw new SummaryError("configuration");
  const path = resolve(directory, `${runId}.json`);
  const startedAt = new Date().toISOString();
  const start = performance.now();
  const base = {
    runId,
    startedAt,
    requestedModel: settings.data.model,
    reasoningEffort: settings.data.reasoningEffort,
    video,
  };
  await mkdir(directory, { recursive: true, mode: 0o700 });
  await writePrivateJson(path, { ...base, state: "started" });
  const result = {
    ...base,
    ...(await analyzeVideo(settings.data, video)),
    elapsedMs: Math.round(performance.now() - start),
  };
  const temporary = `${path}.tmp`;
  await writePrivateJson(temporary, result);
  await rename(temporary, path);
  return {
    runId,
    state: result.state,
    output: path,
    elapsedMs: result.elapsedMs,
  };
}

async function analyzeVideo(
  config: Parameters<typeof generateReportFromTranscript>[0],
  video: ReturnType<typeof parseYouTubeUrl>,
) {
  let metadata: Awaited<ReturnType<typeof getVideoMetadata>> | undefined;
  let transcript: Awaited<ReturnType<typeof getTranscript>> | undefined;
  try {
    metadata = await getVideoMetadata(video.url);
    transcript = await getTranscript(video.videoId);
    const report = await generateReportFromTranscript(
      config,
      metadata,
      transcript,
    );
    return {
      state: "generated" as const,
      video: metadata,
      transcript: {
        language: transcript.language,
        kind: transcript.kind,
        segments: transcript.segments.length,
        chars: transcript.text.length,
        text: transcript.text,
      },
      report,
    };
  } catch (error) {
    return {
      state: "failed" as const,
      video: metadata ?? video,
      transcript: transcript
        ? {
            language: transcript.language,
            kind: transcript.kind,
            segments: transcript.segments.length,
            chars: transcript.text.length,
          }
        : null,
      failure: failureOf(error),
    };
  }
}

function failureOf(error: unknown) {
  if (error instanceof SummaryError)
    return {
      reason: error.reason,
      httpStatus: error.httpStatus,
      usage: error.usage,
      quotaViolations: error.quotaViolations,
    };
  if (error instanceof TranscriptError)
    return { reason: error.reason, httpStatus: error.httpStatus };
  return { reason: "unknown" };
}

/** `credentials.json`에는 OpenCode Console에서 만든 Go 키를 넣지 않고 환경 변수로만 받아요. */
async function readCredentials(directory: string) {
  const file = Bun.file(resolve(directory, "credentials.json"));
  if (!(await file.exists())) return {};
  return (await file.json()) as Record<string, unknown>;
}

function writePrivateJson(path: string, value: object) {
  return writeFile(path, JSON.stringify(value, null, 2), {
    flag: "wx",
    mode: 0o600,
  });
}

if (import.meta.main) {
  try {
    const result = await runSummaryV2Command(
      process.argv.slice(2),
      resolve(import.meta.dir, "../.artifacts/opencode"),
    );
    console.info(JSON.stringify(result));
    if (result.state !== "generated") process.exitCode = 1;
  } catch (error) {
    console.error(
      error instanceof SummaryError
        ? error.message
        : "v2 실행을 중단했어요. 입력과 기존 실행 기록을 확인해 주세요.",
    );
    process.exitCode = 1;
  }
}
