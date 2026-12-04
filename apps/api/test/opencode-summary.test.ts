import { afterEach, beforeEach, expect, test, vi } from "vitest";
import {
  generateReportFromTranscript,
  openCodeSummaryConfigSchema,
} from "../src/opencode-summary";
import { SummaryError } from "../src/summary";
import type { Transcript } from "../src/transcript";

const video = {
  videoId: "PRNldZmsNHM",
  url: "https://www.youtube.com/watch?v=PRNldZmsNHM",
  title: "테스트 영상",
  channel: "테스트 채널",
  channelUrl: null,
  metadataSource: "https://www.youtube.com/oembed",
};
const transcript: Transcript = {
  videoId: video.videoId,
  language: "ko",
  kind: "asr",
  segments: [
    { startSeconds: 1, durationSeconds: 2, text: "인사말" },
    { startSeconds: 45, durationSeconds: 3, text: "핵심 장면" },
  ],
  text: "[00:01] 인사말\n[00:45] 핵심 장면",
};
const markdown = `## 3줄 요약
1. 첫 번째 요약이에요.
2. 두 번째 요약이에요.
3. 세 번째 요약이에요.

## 서론
**주제**: 자막 기반 리포트
**핵심 키워드**: 자막, 요약, 검증

## 본론
첫 장면 [00:01]에서 인사말이 나오고, 핵심 장면 [00:45]에서 주장이 이어져요. ${"자막에서 확인한 내용을 덧붙여요. ".repeat(8)}

## 결론
자막을 근거로 리포트를 작성해요.`;
const settings = {
  apiKey: "fixture-opencode-key",
  model: "gpt-6-luna",
  reasoningEffort: "high" as const,
  timeoutMs: 60_000,
};
const network = vi.fn<typeof fetch>();

beforeEach(() => {
  network.mockReset();
  vi.spyOn(globalThis, "fetch").mockImplementation(network);
});
afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

function completion(overrides: Record<string, unknown> = {}) {
  return Response.json({
    id: "chatcmpl-fixture",
    model: "gpt-6-luna",
    choices: [
      {
        message: {
          content: markdown,
          reasoning_content: "자막을 먼저 정리했어요.",
        },
      },
    ],
    usage: {
      prompt_tokens: 1_200,
      completion_tokens: 800,
      total_tokens: 2_000,
      prompt_tokens_details: { cached_tokens: 100 },
      completion_tokens_details: { reasoning_tokens: 300 },
    },
    ...overrides,
  });
}

test("자막을 GPT-6 Luna high 추론으로 보내고 기존 모양의 결과를 돌려줘요", async () => {
  network.mockResolvedValue(completion());

  const report = await generateReportFromTranscript(
    settings,
    video,
    transcript,
  );

  expect(report).toMatchObject({
    model: "gpt-6-luna",
    interactionId: "chatcmpl-fixture",
    usage: {
      inputTokens: 1_200,
      outputTokens: 800,
      thoughtTokens: 300,
      toolUseTokens: null,
      cachedTokens: 100,
      totalTokens: 2_000,
    },
    timestampVerification: "unverified",
  });
  expect(report.markdown).toContain("[00:45]");
  expect(report.markdown).toContain("&t=45s)");

  const request = network.mock.calls[0];
  expect(String(request?.[0])).toBe(
    "https://opencode.ai/inference/go/openai/v1/chat/completions",
  );
  const headers = request?.[1]?.headers as Record<string, string>;
  expect(headers.authorization).toBe("Bearer fixture-opencode-key");
  expect(headers["x-opencode-session"]).toMatch(
    /^qletter-PRNldZmsNHM-[0-9a-z-]{36}$/,
  );
  const body = JSON.parse(String(request?.[1]?.body));
  expect(body).toMatchObject({
    model: "gpt-6-luna",
    reasoning_effort: "high",
    max_tokens: 32_000,
  });
  expect(body.messages[0].content).toContain("자막 기반 작성 규칙");
  expect(body.messages[1].content).toContain("영상 제목: 테스트 영상");
  expect(body.messages[1].content).toContain("[00:45] 핵심 장면");
});

test.each([
  [401, "configuration"],
  [403, "configuration"],
  [429, "quota"],
  [503, "temporary"],
  [502, "temporary"],
  [400, "provider_rejected"],
])("공급자 %i 응답을 %s 실패로 구분해요", async (status, reason) => {
  network.mockResolvedValue(new Response("{}", { status }));
  await expect(
    generateReportFromTranscript(settings, video, transcript),
  ).rejects.toMatchObject({ reason, httpStatus: status });
});

test("200이어도 본문이 없거나 200자보다 짧으면 invalid_response예요", async () => {
  network.mockResolvedValueOnce(
    completion({ choices: [{ message: { content: "짧아요" } }] }),
  );
  await expect(
    generateReportFromTranscript(settings, video, transcript),
  ).rejects.toMatchObject({ reason: "invalid_response" });
});

test("응답이 JSON이 아니면 invalid_response로 남겨요", async () => {
  network.mockResolvedValue(new Response("not json"));
  await expect(
    generateReportFromTranscript(settings, video, transcript),
  ).rejects.toBeInstanceOf(SummaryError);
});

test("API 키가 없으면 요청하지 않고 configuration으로 실패해요", async () => {
  await expect(
    generateReportFromTranscript(
      { ...settings, apiKey: " " },
      video,
      transcript,
    ),
  ).rejects.toMatchObject({ reason: "configuration" });
  expect(network).not.toHaveBeenCalled();
});

test("응답 본문을 읽는 동안 제한 시간을 넘기면 timeout으로 남겨요", async () => {
  vi.useFakeTimers();
  network.mockImplementation((_input, init) =>
    Promise.resolve({
      ok: true,
      status: 200,
      json: () =>
        new Promise((_resolve, reject) => {
          init?.signal?.addEventListener("abort", () =>
            reject(new DOMException("Aborted", "AbortError")),
          );
        }),
    } as Response),
  );
  const pending = generateReportFromTranscript(
    { ...settings, timeoutMs: 1_000 },
    video,
    transcript,
  ).catch((error: unknown) => error);
  await vi.runAllTimersAsync();
  expect(await pending).toMatchObject({ reason: "timeout" });
});

test("제한 시간을 넘기면 timeout으로 남겨요", async () => {
  vi.useFakeTimers();
  network.mockImplementation(
    (_input, init) =>
      new Promise<Response>((_resolve, reject) => {
        init?.signal?.addEventListener("abort", () =>
          reject(new DOMException("Aborted", "AbortError")),
        );
      }),
  );
  const pending = generateReportFromTranscript(
    { ...settings, timeoutMs: 1_000 },
    video,
    transcript,
  ).catch((error: unknown) => error);
  await vi.runAllTimersAsync();
  expect(await pending).toMatchObject({ reason: "timeout" });
});

test("기본 설정은 GPT-6 Luna와 high 추론이에요", () => {
  expect(
    openCodeSummaryConfigSchema.parse({ apiKey: "fixture-key" }),
  ).toMatchObject({
    model: "gpt-6-luna",
    reasoningEffort: "high",
    timeoutMs: 600_000,
    endpoint: "https://opencode.ai/inference/go/openai/v1/chat/completions",
  });
});
