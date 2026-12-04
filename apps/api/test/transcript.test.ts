import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import {
  formatTimestamp,
  getTranscript,
  TranscriptError,
} from "../src/transcript";

const videoId = "PRNldZmsNHM";
const network = vi.fn<typeof fetch>();

beforeEach(() => {
  network.mockReset();
  vi.spyOn(globalThis, "fetch").mockImplementation(network);
});
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

function player(tracks: unknown[] = [], status = "OK") {
  return Response.json({
    playabilityStatus: { status },
    captions: {
      playerCaptionsTracklistRenderer: { captionTracks: tracks },
    },
  });
}

function track(languageCode: string, kind?: string, manual = false) {
  return {
    baseUrl: `https://www.youtube.com/api/timedtext?lang=${languageCode}${manual ? "&manual=1" : ""}`,
    languageCode,
    ...(kind ? { kind } : {}),
  };
}

function captions(events: unknown[]) {
  return Response.json({ events });
}

function event(startMs: number, text: string) {
  return { tStartMs: startMs, dDurationMs: 2_000, segs: [{ utf8: text }] };
}

describe("YouTube 자막 추출", () => {
  test("한국어 수동 자막을 우선하고 20초 단위 구간으로 묶어요", async () => {
    network
      .mockResolvedValueOnce(
        player([track("en"), track("ko", "asr"), track("ko", undefined, true)]),
      )
      .mockResolvedValueOnce(
        captions([
          event(0, "안녕"),
          event(5_000, "하세요"),
          event(25_000, "다음"),
          { tStartMs: 26_000, dDurationMs: 1_000, segs: [{ utf8: " " }] },
          event(28_000, "구간"),
        ]),
      );

    const transcript = await getTranscript(videoId);

    expect(transcript).toMatchObject({
      videoId,
      language: "ko",
      kind: "manual",
      segments: [
        { startSeconds: 0, durationSeconds: 2, text: "안녕" },
        { startSeconds: 5, durationSeconds: 2, text: "하세요" },
        { startSeconds: 25, durationSeconds: 2, text: "다음" },
        { startSeconds: 28, durationSeconds: 2, text: "구간" },
      ],
      text: "[00:00] 안녕 하세요\n[00:25] 다음 구간",
    });
    const captionsCall = network.mock.calls[1];
    expect(String(captionsCall?.[0])).toContain("manual=1");
    expect(String(captionsCall?.[0])).toContain("fmt=json3");
  });

  test("한국어 자막이 없으면 영어 자막으로 대체해요", async () => {
    network
      .mockResolvedValueOnce(player([track("ja"), track("en", "asr")]))
      .mockResolvedValueOnce(captions([event(0, "hello")]));

    expect(await getTranscript(videoId)).toMatchObject({
      language: "en",
      kind: "asr",
    });
  });

  test("재생할 수 없는 영상은 unavailable로 실패해요", async () => {
    network.mockResolvedValueOnce(player([track("ko")], "UNPLAYABLE"));
    await expect(getTranscript(videoId)).rejects.toMatchObject({
      reason: "unavailable",
    });
  });

  test("자막 트랙이 없으면 no_captions로 실패해요", async () => {
    network.mockResolvedValueOnce(player([]));
    await expect(getTranscript(videoId)).rejects.toMatchObject({
      reason: "no_captions",
    });
  });

  test("자막 이벤트가 비어 있으면 no_captions로 실패해요", async () => {
    network
      .mockResolvedValueOnce(player([track("ko")]))
      .mockResolvedValueOnce(captions([]));
    await expect(getTranscript(videoId)).rejects.toMatchObject({
      reason: "no_captions",
    });
  });

  test("자막 응답이 JSON이 아니면 invalid_response로 실패해요", async () => {
    network
      .mockResolvedValueOnce(player([track("ko")]))
      .mockResolvedValueOnce(new Response("not json"));
    await expect(getTranscript(videoId)).rejects.toMatchObject({
      reason: "invalid_response",
    });
  });

  test("자막 서버가 5xx면 temporary로 실패해요", async () => {
    network
      .mockResolvedValueOnce(player([track("ko")]))
      .mockResolvedValueOnce(new Response("{}", { status: 503 }));
    await expect(getTranscript(videoId)).rejects.toMatchObject({
      reason: "temporary",
      httpStatus: 503,
    });
  });

  test("영상 재생 요청이 429면 재시도 가능한 실패로 남겨요", async () => {
    network.mockResolvedValueOnce(new Response("{}", { status: 429 }));
    await expect(getTranscript(videoId)).rejects.toMatchObject({
      reason: "temporary",
      httpStatus: 429,
    });
  });

  test("영상 ID가 11자 영문·숫자·_·-가 아니면 요청하지 않아요", async () => {
    await expect(getTranscript("../escape")).rejects.toBeInstanceOf(
      TranscriptError,
    );
    expect(network).not.toHaveBeenCalled();
  });
});

describe("자막 시각 표기", () => {
  test.each([
    [0, "00:00"],
    [65, "01:05"],
    [3_661, "1:01:01"],
  ])("%i초는 %s로 표기해요", (seconds, expected) => {
    expect(formatTimestamp(seconds)).toBe(expected);
  });
});
