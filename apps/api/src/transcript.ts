import { z } from "zod";

// 유튜브 웹 플레이어 없이 자막 트랙을 받아오기 위해 Android 클라이언트 정보를 써요.
// 이 값이 바뀌면 플레이어 응답에서 captionTracks가 사라질 수 있어요.
const innertubeClient = {
  clientName: "ANDROID",
  clientVersion: "20.10.38",
  androidSdkVersion: 34,
  hl: "ko",
  gl: "KR",
};

const playerSource =
  "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
const windowSeconds = 20;
const maxWindows = 2_000;

export type TranscriptSegment = {
  startSeconds: number;
  durationSeconds: number;
  text: string;
};
export type Transcript = {
  videoId: string;
  language: string;
  kind: "manual" | "asr";
  segments: TranscriptSegment[];
  /** 모델에 넘기는 구간별 자막이에요. 각 줄은 `[MM:SS] 발화` 형식이에요. */
  text: string;
};

export type TranscriptFailureReason =
  | "invalid_video"
  | "unavailable"
  | "no_captions"
  | "temporary"
  | "timeout"
  | "invalid_response";

export class TranscriptError extends Error {
  constructor(
    readonly reason: TranscriptFailureReason,
    readonly httpStatus: number | null = null,
  ) {
    super(`영상 자막을 받아오지 못했어요 (${reason}).`);
    this.name = "TranscriptError";
  }
}

export async function getTranscript(
  videoId: string,
  timeoutMs = 20_000,
): Promise<Transcript> {
  if (!/^[a-zA-Z0-9_-]{11}$/.test(videoId))
    throw new TranscriptError("invalid_video");
  const player = await requestJson(
    playerSource,
    {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ videoId, context: { client: innertubeClient } }),
    },
    timeoutMs,
  );
  const parsedPlayer = playerResponseSchema.safeParse(player);
  if (!parsedPlayer.success) throw new TranscriptError("invalid_response");
  if (parsedPlayer.data.playabilityStatus.status !== "OK")
    throw new TranscriptError("unavailable");

  const tracks =
    parsedPlayer.data.captions?.playerCaptionsTracklistRenderer.captionTracks ??
    [];
  const track = [...tracks].sort((a, b) => trackRank(a) - trackRank(b))[0];
  if (!track) throw new TranscriptError("no_captions");

  const source = new URL(track.baseUrl);
  source.searchParams.set("fmt", "json3");
  const captions = await requestJson(
    source.toString(),
    { headers: { "user-agent": "Mozilla/5.0" } },
    timeoutMs,
  );
  const parsedCaptions = captionsResponseSchema.safeParse(captions);
  if (!parsedCaptions.success) throw new TranscriptError("invalid_response");

  const segments = readSegments(parsedCaptions.data.events ?? []);
  if (!segments.length) throw new TranscriptError("no_captions");
  return {
    videoId,
    language: track.languageCode,
    kind: track.kind === "asr" ? "asr" : "manual",
    segments,
    text: buildTranscriptText(segments),
  };
}

async function requestJson(url: string, init: RequestInit, timeoutMs: number) {
  let response: Response;
  try {
    response = await fetch(url, {
      ...init,
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch (error) {
    if (error instanceof Error && error.name === "TimeoutError")
      throw new TranscriptError("timeout");
    throw new TranscriptError("temporary");
  }
  if (response.status === 429 || response.status >= 500)
    throw new TranscriptError("temporary", response.status);
  if (!response.ok) throw new TranscriptError("unavailable", response.status);
  try {
    return (await response.json()) as unknown;
  } catch {
    throw new TranscriptError("invalid_response", response.status);
  }
}

function readSegments(events: CaptionEvent[]) {
  const segments: TranscriptSegment[] = [];
  for (const event of events) {
    const text = (event.segs ?? [])
      .map((segment) => segment.utf8 ?? "")
      .join("")
      .replace(/\s+/g, " ")
      .trim();
    if (!text) continue;
    const startSeconds = Math.max(0, Math.floor((event.tStartMs ?? 0) / 1000));
    // 같은 시각에 반복되는 자동 자막 조각은 한 번만 남겨요.
    if (
      segments.at(-1)?.startSeconds === startSeconds &&
      segments.at(-1)?.text === text
    )
      continue;
    segments.push({
      startSeconds,
      durationSeconds: Math.max(0, Math.round((event.dDurationMs ?? 0) / 1000)),
      text,
    });
  }
  return segments;
}

/** 자막을 20초 남짓한 구간으로 묶어 프롬프트의 줄 수를 줄여요. */
function buildTranscriptText(segments: TranscriptSegment[]) {
  const windows: { startSeconds: number; text: string }[] = [];
  for (const segment of segments) {
    const last = windows.at(-1);
    if (last && segment.startSeconds - last.startSeconds < windowSeconds)
      last.text += ` ${segment.text}`;
    else if (windows.length < maxWindows)
      windows.push({ startSeconds: segment.startSeconds, text: segment.text });
  }
  return windows
    .map((window) => `[${formatTimestamp(window.startSeconds)}] ${window.text}`)
    .join("\n");
}

export function formatTimestamp(totalSeconds: number) {
  const seconds = Math.max(0, Math.floor(totalSeconds));
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.floor((seconds % 3600) / 60);
  const rest = seconds % 60;
  return hours
    ? `${hours}:${String(minutes).padStart(2, "0")}:${String(rest).padStart(2, "0")}`
    : `${String(minutes).padStart(2, "0")}:${String(rest).padStart(2, "0")}`;
}

function trackRank(track: CaptionTrack) {
  const language = track.languageCode.toLowerCase();
  const languageRank = language.startsWith("ko")
    ? 0
    : language.startsWith("en")
      ? 2
      : 4;
  // 같은 언어에서는 사람이 작성한 자막을 자동 생성 자막보다 먼저 써요.
  return languageRank + (track.kind === "asr" ? 1 : 0);
}

type CaptionEvent = {
  tStartMs?: number;
  dDurationMs?: number;
  segs?: { utf8?: string }[];
};
type CaptionTrack = { baseUrl: string; languageCode: string; kind?: string };

const captionTrackSchema = z.object({
  baseUrl: z.string().url(),
  languageCode: z.string(),
  kind: z.string().optional(),
});
const playerResponseSchema = z.object({
  playabilityStatus: z.object({ status: z.string() }),
  captions: z
    .object({
      playerCaptionsTracklistRenderer: z.object({
        captionTracks: z.array(captionTrackSchema).optional(),
      }),
    })
    .optional(),
});
const captionsResponseSchema = z.object({
  events: z
    .array(
      z.object({
        tStartMs: z.number().optional(),
        dDurationMs: z.number().optional(),
        segs: z.array(z.object({ utf8: z.string().optional() })).optional(),
      }),
    )
    .optional(),
});
