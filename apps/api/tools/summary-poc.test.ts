import { afterEach, beforeEach, expect, mock, spyOn, test } from "bun:test";
import { mkdtemp, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import * as opencode from "../src/opencode-summary";
import * as summary from "../src/summary";
import * as transcript from "../src/transcript";
import { runSummaryPocCommand } from "./summary-poc";

const url = "https://www.youtube.com/watch?v=PRNldZmsNHM";
const video = {
  videoId: "PRNldZmsNHM",
  url,
  title: "테스트 영상",
  channel: "테스트 채널",
  channelUrl: null,
  metadataSource: "https://www.youtube.com/oembed",
};
const transcriptValue = {
  videoId: video.videoId,
  language: "ko",
  kind: "asr" as const,
  segments: [{ startSeconds: 1, durationSeconds: 2, text: "첫 발화" }],
  text: "[00:01] 첫 발화",
};
const generated = {
  markdown: "## 3줄 요약\n테스트 결과예요.",
  model: "gpt-6-luna",
  interactionId: "fixture-id",
  generationMs: 5,
  usage: {
    inputTokens: 10,
    outputTokens: 20,
    thoughtTokens: null,
    toolUseTokens: null,
    cachedTokens: null,
    totalTokens: 30,
  },
  timestampVerification: "unverified" as const,
};
const metadata = mock(async () => video);
const readTranscript = mock(async () => transcriptValue);
const generate = mock(async () => generated);
const directories: string[] = [];
const previousKey = process.env.OPENCODE_API_KEY;

beforeEach(() => {
  metadata.mockReset().mockResolvedValue(video);
  readTranscript.mockReset().mockResolvedValue(transcriptValue);
  generate.mockReset().mockResolvedValue(generated);
  spyOn(summary, "getVideoMetadata").mockImplementation(metadata);
  spyOn(transcript, "getTranscript").mockImplementation(readTranscript);
  spyOn(opencode, "generateReportFromTranscript").mockImplementation(
    generate as never,
  );
  process.env.OPENCODE_API_KEY = "fixture-opencode-key";
});
afterEach(async () => {
  mock.restore();
  if (previousKey === undefined) delete process.env.OPENCODE_API_KEY;
  else process.env.OPENCODE_API_KEY = previousKey;
  for (const directory of directories.splice(0))
    await rm(directory, { recursive: true, force: true });
});

async function setup() {
  const directory = await mkdtemp(join(tmpdir(), "qletter-opencode-"));
  directories.push(directory);
  await writeFile(
    join(directory, "credentials.json"),
    JSON.stringify({ model: "gpt-6-luna" }),
    { mode: 0o600 },
  );
  return directory;
}

test("자막과 리포트를 키 없이 0600 권한의 기록으로 남겨요", async () => {
  const directory = await setup();
  const result = await runSummaryPocCommand([url, "sample"], directory);

  expect(result.state).toBe("generated");
  const path = join(directory, "sample.json");
  const contents = await readFile(path, "utf8");
  expect(contents).not.toContain("fixture-opencode-key");
  expect(JSON.parse(contents)).toMatchObject({
    state: "generated",
    requestedModel: "gpt-6-luna",
    reasoningEffort: "high",
    video,
    transcript: {
      language: "ko",
      kind: "asr",
      segments: 1,
      text: "[00:01] 첫 발화",
    },
    report: generated,
  });
  expect((await stat(path)).mode & 0o777).toBe(0o600);
  expect(generate).toHaveBeenCalledTimes(1);
});

test("자막을 받아오지 못하면 생성을 호출하지 않고 실패 기록을 남겨요", async () => {
  const directory = await setup();
  readTranscript.mockRejectedValue(
    new transcript.TranscriptError("no_captions"),
  );
  const result = await runSummaryPocCommand([url, "no-captions"], directory);

  expect(result.state).toBe("failed");
  expect(generate).not.toHaveBeenCalled();
  expect(
    JSON.parse(await readFile(join(directory, "no-captions.json"), "utf8")),
  ).toMatchObject({
    state: "failed",
    failure: { reason: "no_captions", httpStatus: null },
  });
});

test("중단된 기록이 있으면 덮어쓰지 않아요", async () => {
  const directory = await setup();
  const previous = JSON.stringify({ state: "started" });
  await writeFile(join(directory, "interrupted.json"), previous);
  await expect(
    runSummaryPocCommand([url, "interrupted"], directory),
  ).rejects.toMatchObject({ code: "EEXIST" });
  expect(await readFile(join(directory, "interrupted.json"), "utf8")).toBe(
    previous,
  );
  expect(metadata).not.toHaveBeenCalled();
});
