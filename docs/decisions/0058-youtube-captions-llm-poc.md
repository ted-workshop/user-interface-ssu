# ADR-0058: YouTube 자막과 GPT-6 Luna로 Gemini 503을 우회하는 PoC를 검토해요

- 상태: 확정
- 작성일: 2026-12-04
- 확정일과 근거: 2026-12-04 사용자가 "Gemini fallback으로 하고, default는 OpenCode Go GPT Luna high로 하고, GitHub Secret에 키를 넣고 PR을 올려 달라"고 요청했어요. PoC 결과를 검토한 뒤 운영 경로 전환을 승인한 것으로 봐요.
- 관련 기록: [ADR-0017](0017-report-generation-parity.md), [ADR-0024](0024-direct-summary-http.md), [ADR-0032](0032-gemini-single-call.md), [ADR-0035](0035-worker-provider-call-paths.md), [ADR-0041](0041-gemini-503-backoff.md)
- 구현·검증 상태: PoC 코드와 회귀 검사를 로컬에 구현했고 `mise run api:check`를 통과했어요. 로컬에서 실제 한국어 영상 2편으로 생성 6회를 마쳤어요(GPT-6 Luna 2회, 비교용 DeepSeek 4회). 배포 Worker·운영 키·YouTube 약관 검토는 하지 않았어요.

## 문제와 현재 상태

요약 생성은 Gemini Interactions에 영상 자체를 넘기는 경로예요([ADR-0035](0035-worker-provider-call-paths.md)).
`gemini-3.6-flash`는 2026-11-10에도 세 번 연속 503 `high demand`였고, [ADR-0041](0041-gemini-503-backoff.md)은
503만 5초·10초 간격으로 두 번 더 호출해 실패 1건이 최대 3회의 공급자 호출과 무료 한도를 써요.
[ADR-0032](0032-gemini-single-call.md)의 "사용자 요청 전에는 다시 호출하지 않는다" 정책도 그대로예요.

Gemini에 영상을 보내는 대신, 영상에 자막이 있으면 자막 텍스트를 근거로 리포트를 만들 수 있어요.
자막은 영상 프레임·오디오를 다시 해석하지 않아 입력이 작고, 발화 시각이 남아 타임스탬프 링크를 만들기 쉬워요.
이 기록은 Gemini 호출을 바로 바꾸지 않고, 자막 + GPT-6 Luna 경로의 품질·시간·비용·위험을 먼저 확인하는 PoC예요.

## 결정 또는 제안

다음 구성으로 PoC를 구현했어요. 운영 실행기(`runBackgroundJobs`)와 HTTP 경로는 아직 바꾸지 않았어요.

- `apps/api/src/transcript.ts`: YouTube Innertube 플레이어 응답에서 자막 트랙을 고르고 `timedtext` JSON3를 받아와요.
  한국어 직접 작성 자막 → 한국어 자동 자막 → 영어 → 나머지 순으로 고르고, 발화를 20초 남짓한 구간으로 묶어
  `[MM:SS] 발화` 또는 `[H:MM:SS] 발화` 텍스트를 만들어요.
- `apps/api/src/opencode-summary.ts`: 같은 `REPORT_PROMPT`와 자막 기반 규칙을
  OpenCode Go의 OpenAI 호환 엔드포인트(`/inference/go/openai/v1/chat/completions`)로 보내요.
  모델은 `gpt-6-luna`, 추론 강도는 `high`, 출력 상한은 32,000토큰이에요.
  응답 모양은 기존 `generateReport`와 같아 실행기가 그대로 저장할 수 있어요.
- `apps/api/tools/summary-poc.ts`: URL과 실행 ID를 받아 메타데이터·자막·리포트를
  `.artifacts/opencode/<runId>.json`에 키 없이 남겨요. `bun run summary:poc`으로 실행해요.

운영 전환은 다음처럼 정했어요.

- 새 분석 작업의 기본 생성 프로필은 `opencode`(`gpt-6-luna`, `high`, 자막 v1)예요.
  기존에 대기 중인 Gemini `interactions` 프로필은 파싱·실행 호환을 유지해요.
- 자막이 없거나 플레이어·자막 요청이 실패하면 같은 작업에서 Gemini 영상 입력으로 폴백해요.
  OpenCode 생성 자체가 실패한 경우에는 중복 호출·결과 불명을 피하려고 폴백하지 않아요.
- 접수 가능 여부와 채널 자동화 준비 여부는 `OPENCODE_API_KEY`로 판단해요.
  `GEMINI_API_KEY`는 폴백에만 필요하고, 없으면 자막 없는 영상만 `configuration`으로 실패해요.
- 새 분석 작업은 새 생성 키를 써서 기존 Gemini 리포트를 재사용하지 않아요.
  배포 뒤 기존 영상을 다시 요약하면 새 리포트가 만들어져요.

자막이 없는 영상은 Gemini 폴백으로 덮고, 자막이 있는 영상은 영상 입력 없이 처리해요.
Gemini 503이 계속되면 자막 없는 영상은 여전히 실패할 수 있지만, 자막이 있는 영상은 Gemini 가용성과 분리돼요.

## 근거와 대안

### 로컬 실제 생성 결과

2026-12-04 macOS, Bun 1.4.4, 로컬 `bun tools/summary-poc.ts`에서 확인한 값이에요.
영상은 `PRNldZmsNHM`(슈카월드, 27분 1초, 한국어 자동 자막)이고, 자막은 810개 발화를 79개 구간으로 묶어 14,580자였어요.
같은 날 `2lv5xHjLx1c`(코드팩토리, 20분 53초, 한국어 자동 자막)도 33개 구간·6,839자로 DeepSeek와 GPT-6 Luna에서 각각 생성했어요.

| 실행 | 모델 | 입력 토큰 | 출력 토큰(추론) | 생성 시간 | 리포트 길이 | 인용 수 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| `shuka-gptluna-1204a` | GPT-6 Luna | 9,537 | 5,026(1,170) | 36초 | 7,415자 | 43 |
| `codefactory-gptluna-1204a` | GPT-6 Luna | 4,881 | 3,395(516) | 23초 | 5,337자 | 30 |
| `shuka-wiki-1204a` | DeepSeek V4.1 Flash | 11,007 | 14,944(8,173) | 167초 | 11,490자 | 64 |
| `shuka-wiki-1204b` | DeepSeek V4.1 Flash | 11,007 | 10,873(2,888) | 119초 | 13,239자 | - |
| `shuka-wiki-1204c` | DeepSeek V4.1 Flash | 11,007 | 7,749(1,633) | 52초 | 10,007자 | - |
| `codefactory-argon-1204a` | DeepSeek V4.1 Flash | 5,729 | 9,038(2,475) | 103초 | 10,177자 | 34 |

- 여섯 번 모두 `## 3줄 요약`·`## 서론`·`## 본론`·`## 결론`·`## 한번 생각해보기` 형식을 지켰어요.
- GPT-6 Luna의 인용 43개·30개, DeepSeek `shuka-wiki-1204a`의 64개와 `codefactory-argon-1204a`의 34개를 자막 구간 시작 시각과 대조했을 때 모두 일치했어요.
  기존 Gemini 리포트는 인용 38개였고, 영상 이해 결과를 자막과 대조하지는 않았어요.
- 같은 영상의 기존 Gemini 리포트는 7,021자였어요. GPT-6 Luna는 7,415자, DeepSeek는 10,007~13,239자였어요.
  기존 Gemini 리포트는 자막의 "9%"를 "19%", "방문자 수 세계 12위"를 "10위권"으로 적었고,
  GPT-6 Luna와 DeepSeek 결과는 9%·36%·12위를 자막과 같게 적었어요. 표본 1편의 관찰이라 일반화하지 않아요.
- `shuka-wiki-1204a`에는 "AI 검색의冲击"처럼 중국어 단어가 한 번 섞였어요.
  확인 뒤 시스템 프롬프트에 "한국어 문장 안에 한자·중국어 단어를 섞지 않는다" 규칙을 추가했고, 추가 뒤 재검증은 하지 않았어요.

비용은 2026-12-04 모델 목록 기준 GPT-6 Luna가 1M 토큰당 입력 $0.10·출력 $0.50, 캐시 읽기 $0.01이고,
DeepSeek V4.1 Flash는 입력 $0.30·출력 $1.20(Go 60% 할인 $0.12·$0.48)이에요
([Console 모델 문서](https://opencode.ai/docs/zen/), [Go 문서](https://opencode.ai/docs/console/go/) 확인).
GPT-6 Luna 2회는 목록가 약 $0.0035·$0.0022, DeepSeek `shuka-wiki-1204a`는 약 $0.021이에요.
하루 20회가 모두 GPT-6 Luna라면 대략 $0.04~$0.07이에요. 응답의 실제 Go 차감액은 이 실행에서 기록하지 않았어요.
Gemini 무료 한도와 직접 비교할 수 있는 실제 청구 값도 확인하지 않았어요.

### 네트워크 경로

로컬 workerd 테스트에서 `www.youtube.com/youtubei/v1/player`와 서명된 `timedtext` URL을 실제로 호출해
플레이어 200·자막 200을 확인했어요. 배포된 Cloudflare Worker의 송신 IP에서도 같은 응답이 오는지는 확인하지 않았어요.

### 대안과 채택하지 않은 이유

- Gemini 모델만 바꾸는 방법: 503의 원인이 모델 용량이면 도움이 되지만, 이미 `gemini-3.5-flash-lite`·`3.6`·`3.8`에서
  같은 503을 봤고 영상 입력 비용도 그대로예요.
- YouTube Data API `captions.download`: 공식 API지만 영상 소유자 OAuth가 필요해 제3자 영상에는 쓸 수 없어요.
- 자막 없이 오디오만 전사(STT)하는 방법: 자막이 없는 영상까지 덮지만 새 공급자·비용·긴 처리 시간이 붙어 이번 PoC 범위에서 제외했어요.

## 가정·한계와 영향

- YouTube는 공개된 자막 다운로드 API를 제공하지 않아요. 이 PoC는 웹 플레이어가 쓰는 비공식 Innertube·timedtext 경로를 써요.
  YouTube 약관과 서비스 변경에 취약하고, 운영 적용 전에 팀의 약관 검토가 필요해요.
- 자막이 없는 영상(음악·무발화·Shorts·자막 미제공)은 Gemini 폴백으로 처리해요.
  폴백은 자막 조회 시간 뒤 Gemini를 호출하므로 평소보다 느리고, Gemini 503이 계속되면 그 영상은 실패해요.
  한국어 자막이 없으면 영어 자막으로 대체하므로 한국어 영상의 고유 표현이 줄 수 있어요.
- 자동 자막의 오인식은 문맥으로 보정되지만 원문과 다른 의미가 남을 수 있어요. 타임스탬프가 맞다고 내용이 맞다는 뜻은 아니에요.
- 자막 텍스트는 사용자 입력이 아니라 외부 데이터예요. 자막 안에 지시문이 들어 있어도 따르지 않도록 프롬프트에 경계를 두었지만,
  프롬프트 인젝션을 완전히 막았다고 보지는 않아요.
- OpenCode Go는 "OpenCode와 비슷한 코딩 에이전트" 사용을 전제로 하고 트래픽 남용을 감시한다고 안내해요.
  제품의 대량 영상 요약에 Go 구독 키를 쓰는 것은 의도된 사용 범위를 벗어날 수 있어요.
  운영에는 Console 종량제 키나 모델 공급자 직접 API를 쓰는 편이 맞아요. PoC는 현재 저장된 Go 키로만 확인했어요.
- GPT-6 Luna는 공급자 정책상 요청이 최대 30일 보관될 수 있어요([Go 개인정보 표](https://opencode.ai/docs/console/go/) 확인).
  영상 자막에 민감한 내용이 있으면 보관 정책을 먼저 확인해야 해요.
- 생성 시간이 23~167초로 편차가 컸고 추론 토큰도 516~8,173으로 달랐어요. GPT-6 Luna는 23~36초로 가장 빨랐어요. 1분 Cron과 660초 실행권 안에는 들어오지만
  Gemini보다 느린 경우가 있어요.
- 긴 영상은 20초 구간을 최대 2,000개까지만 만들어 약 11시간을 넘으면 뒤가 잘려요.
  모델 컨텍스트 1M 안에서도 자막 길이·출력 상한을 다시 확인해야 해요.
- `OPENCODE_API_KEY`를 Worker Secret과 GitHub production Environment Secret에 추가했어요.
  `GEMINI_API_KEY`는 폴백용으로 유지해요. D1 스키마는 바꾸지 않았어요.
- 새 생성 프로필은 기존 Gemini 프로필과 생성 키가 달라요. 배포 뒤 같은 영상을 다시 요청하면
  기존 Gemini 리포트를 재사용하지 않고 새 리포트를 만들어요. 이전 리포트는 보관함에 그대로 남아요.
- 자막이 있는 영상도 접수 시에는 Gemini 키 없이 동작하지만, 자막 조회가 실패하는 순간부터는
  `GEMINI_API_KEY`와 `GEMINI_MODEL`이 필요해요. 둘 중 하나가 없으면 그 작업은 `configuration`으로 실패해요.

## 검증과 재검토 조건

- `mise run api:check`를 통과했어요(workerd 테스트 504개, 도구 테스트 19개, 스크립트 테스트 52개, Biome·타입·Worker dry-run 포함).
  새 테스트는 자막 트랙 선택·구간 묶기·실패 이유, 요청 본문·추론 강도·사용량 매핑, 상태 코드 분류, 시간 초과, CLI 기록을 확인해요.
- 로컬 실제 생성은 `OPENCODE_API_KEY=<Go 키> bun run summary:poc <URL> <runId>`로 2편 6회 실행했어요(GPT-6 Luna 2회, 비교용 DeepSeek 4회).
- 새 실행기 테스트는 자막이 있을 때 OpenCode만 호출하는지, 자막이 없을 때 Gemini로 폴백하는지,
  저장된 OpenCode 프로필의 변조를 거부하는지 확인해요. `test/jobs.test.ts`에 두 경로가 있어요.
- 아직 확인하지 않은 항목: GitHub production Secret 등록 뒤 실제 배포 반영, 배포 Worker에서 자막 경로,
  실제 운영 키와 한도, 503 발생률 변화, 11시간 초과 영상, Android 앱에서의 전체 흐름, YouTube 약관 검토.
- 다음 조건이면 Gemini 유지 또는 다른 대안을 다시 검토해요.
  - 배포 Worker에서 플레이어·자막 요청이 차단되거나 PoToken이 요구됨
  - YouTube 약관·정책상 제품 사용이 어렵다고 판단됨
  - 자막 없는 영상 비율이 높아 사용자에게 실패가 잦음
  - 자막 기반 리포트의 사실 오류가 Gemini보다 많다는 표본이 쌓임
  - Go 요금제 사용이 약관상 부적절해 Console 종량제 비용이 예상보다 큼

## 반론과 변경 이력

- 2026-12-04: PoC 구현·로컬 검사·실제 생성 3회를 기록했어요. 운영 전환은 확정하지 않았어요.
- 2026-12-04: 사용자 요청으로 기본 모델을 DeepSeek V4.1 Flash에서 GPT-6 Luna로 바꾸고 같은 영상으로 다시 생성했어요. 36초·7,415자·인용 43개였어요. 같은 날 두 번째 영상도 23초·5,337자·인용 30개로 생성했어요.
- 2026-12-04: 사용자가 자막 우선 + Gemini 폴백, 기본 GPT-6 Luna high, GitHub Secret 등록과 PR 생성을 승인해 상태를 확정으로 바꿨어요.
