# 모델 제공자 지원 범위

최근 제공자 대조일: 2026-11-10. 아래 과거 실호출 기록에는 별도 시험일을 표시한다.
KNU 웹·모바일 대화, 학교 공용 모델, 공지 정제,
문서·이미지 읽기와 임베딩은 서로 다른 호출 경로다. 하나의 연결 시험 성공을
모든 기능의 지원 완료로 확대하지 않는다. Google 로그인과 Gemini 모델 API는 별개다.

## 지원 판정 원칙

- **구현**: 인증·호출 코드가 존재한다. 모든 모델에 대한 동작 보장은 아니다.
- **자동 검증**: 모의 HTTP·fixture 검증. 실제 서비스 로그인·추론 시험과 구별한다.
- **실호출 검증**: 기록된 모델·버전·작업만 검증했다.
- **지원 목표**: 아직 보장하지 않는 범위다.

최소 지원 목표는 Google Gemini API 키, OpenAI API 키, OpenAI Codex OAuth,
로컬 Ollama, LM Studio, vLLM이다. 인증/호출 경로를 기능별로 관리한다.

장기 작업의 권장 모델과 실제 검증 한계는
[장기 문서 작업의 모델 기준](long-task-model-validation.md)을 참고한다.

## 현재 기능별 제공자 목록

| 제공자 (코드 ID) | 학생 개인 대화 계정 | 학교 공용 대화 | 공지 정제·VLM 설정 | 임베딩 |
|---|---|---|---|---|
| Google Gemini API 키 (`google`) | 구현 | 허용·구현 | 허용·구현 | 허용·구현 |
| OpenAI API 키 (`openai`) | 구현 | 허용·구현 | 허용·구현 | 허용·구현 |
| OpenAI Codex OAuth (`openai-codex`) | 구현 | **허용 안 됨** | 허용·구현, 관리자 계정 연결 필요 | 미지원 |
| 로컬 Ollama (`ollama`) | 개인 API 키 계정 방식 아님 | 허용·구현 | 허용·구현 | 허용·구현 |
| LM Studio (`lmstudio`) | 개인 API 키 계정 방식 아님 | 허용·구현 | 허용·구현, 추론 끄기 옵션 교정·자동 검증 | 허용·구현 |
| vLLM (`vllm`) | 개인 API 키 계정 방식 아님 | 허용·구현, 원격 주소·선택적 API 키 | 텍스트 정제 설정 허용·구현; 모델별 이미지 지원은 별도 검증 | 미지원 |

위의 “허용”은 [runtime_settings.py](../server/api/api/runtime_settings.py)의 실제
`ALLOWED_*_PROVIDERS` 기준이다. 설정 허용과 실제 모델 기능/품질 검증은 구별한다.
학교 공용 Ollama·LM Studio 주소에는 기존 loopback HTTP 제한이 있다.
vLLM은 관리자 설정의 원격 HTTP(S) 주소와 프록시 경로를 허용한다. 학생 질문이
서버 주소를 바꾸지는 못한다. `/v1/models`의 실제 모델 ID와 `max_model_len`을
사용하며 LoRA 항목에 한도가 없으면 부모 모델의 한도를 확인한다.
원격 LM Studio/Ollama 배포가 자동 지원된다는 뜻은 아니다.

학생 개인 계정은 [student_llm.py](../server/api/api/student_llm.py)의 OpenAI·Google
API 키와 Codex OAuth 경로다. 관리자 문서 처리 계정·학생 개인 계정·Codmes 계정은
독립적이며 토큰을 자동 공유하지 않는다. Codex OAuth에는 임베딩 endpoint가 없다.

모델 설정의 **내장 모델** 그룹에서 리랭커와 OCR을 각각 독립적으로 켜고 끈다.
스위치는 즉시 저장되며 모델 파일 삭제나 다른 모델 설정 변경을 수행하지 않는다.
리랭커의 허용 제공자는 `local`이며, 끄면 기본 검색 순서를 사용하고 로드된
리랭커 캐시를 해제한다.
내장 문서 인식기는 [document_model.py](../server/api/api/document_model.py)가 관리하는
MinerU Pro다. Apple Silicon은 MLX, 다른 OS와 Intel Mac은 기존 PyTorch 경로를
사용한다. OCR을 끄면 새 스캔·이미지 OCR은 건너뛰되 원본 이미지·페이지 화면과
디지털 PDF·Office·HWP의 직접 추출 텍스트·표는 보존한다. 진행 중인 OCR 페이지는
완료 후 메모리를 해제한다. 켜고 끄기에 따라 분석 캐시 키도 구별한다.
이를 외부 `mlx-lm` 채팅 서버 제공자로 표시하지 않는다.
`mlx-lm`, Anthropic 등은 현재 외부 provider ID의 보장 범위에 포함하지 않는다.

## 실제 프로토콜

| 작업 | 경로 |
|---|---|
| 개인 OpenAI·Codex 대화 | [client/chat.py](../server/api/interfaces/http/client/chat.py)의 `_response`: OpenAI `/v1/responses` 또는 Codex backend `/responses` |
| Google·학교 로컬 대화 | Google OpenAI 호환 `/v1beta/openai/chat/completions`, 또는 로컬 `/v1/chat/completions` |
| 공지 텍스트 정제·VLM | [model.py](../server/api/model.py)의 LangChain Google/OpenAI 호환 client 및 Codex 전용 adapter; Ollama 이미지 요청은 native 경로도 사용 |
| 요청 옵션 | [generation_options.py](../server/api/api/generation_options.py)와 `model.py`의 `_local_extra_body` 등 복수 경로. 모든 작업이 같은 helper를 거치지는 않음 |
| 응답 조립·출력 상한 | [chat_generation.py](../server/api/api/chat_generation.py); Responses는 별도 조립 경로 |
| 맥락 압축 | [agent_runtime.py](../server/api/adapters/agent_runtime.py)가 공통 Node 실행기 `shared/agent_runtime`에 연결. Python의 별도 대화 압축기 없음 |

## 현재 검증된 범위

- 2026-11-10 vLLM-Metal Gemma4 12B 4bit: Codmes 공통 실행기 및 KNU
  Python→Node 브리지에서 실제 도구 조회 후 임의 확인 코드·날짜 답변에 성공했다.
  짧은 요청의 연결 시험이며 큰 문서·자동 압축 통과로 확대하지 않는다.
- 현재 Ollama·LM Studio·vLLM 대화의 추론 수준 미지정 시에는 모델 기본값을
  유지한다. 명시적 `reasoning_effort` 선택은 요청에 전달한다. 아래 10월의 강제
  `none` 시험 기록은 당시 동작이며 현재 기본 정책이 아니다.

- 로컬 Ollama의 Qwen tool parser에 대해 같은 원시 출력의 명세 전후 비교를 수행했다.
  root field 타입 추가 후 `keywords`가 배열, `limit`이 정수로 반환됐다.
- LM Studio 0.4.26+4 / Qwen3.8 27B MLX 4bit 비교 시험:
  기존 root union 명세는 HTTP 400, 타입을 노출한 명세는 도구 인자 검증에 성공했다.
  전체 KNU 서비스 시나리오나 모든 모델의 호환성을 검증한 것은 아니다.
- 동일 LM Studio 모델에서 `chat_template_kwargs.enable_thinking=false`는 추론을
  끄지 못했다. `reasoning_effort=none`은 실호출에서 추론 0토큰으로 확인했다.
  **2026-10-16 KNU의 raw HTTP 및 LangChain 로컬 옵션에 반영·자동 검증했다.**
- OpenAI API 키 경로는 이번 감사에서 클라우드 실호출 전이다. Google 실호출은 아래 별도 기록했다.
  Codex OAuth는 아래 범위의 실호출에 성공했다. 계정별 모델·과금/쿼터·OAuth 갱신을
  포함한 전체 경로를 검증 완료라고 표시하지 않는다.
- 과거의 로컬 시험 기록은 `server/manager/.dev/provider-schema-audit-20261015/`에 있다.
  `.dev`는 개발 자료이므로 배포 사용자에게 해당 파일의 존재를 요구하지 않는다.

## 추가 확인 사항과 발견된 차이

이 표는 수정 완료 목록이 아니라 코드 감사 결과 및 다음 검증 항목이다.

| 우선순위 | 항목 | 현재 상태·필요 작업 |
|---|---|---|
| 높음 | LM Studio 추론 끄기 | 두 경로 모두 reasoning_effort=none으로 교정·회귀시험 통과 |
| 높음 | 옵션 경로의 분산 | 채팅·압축·review·LangChain 정제·VLM이 동일한 정책을 사용한다고 볼 수 없음. 실제 전송 JSON을 경로별로 검증해야 함 |
| 높음 | Codex sampling | 모든 Codex 옵션 분기에서 temperature를 제외하도록 교정·회귀시험 통과. 실제 계정 실호출은 별도 |
| 높음 | Google 다회차 도구 서명 | 스트리밍 조립에서 extra_content 보존을 교정·fixture 검증. 실제 Gemini 다회차 도구 호출 검증 대기 |
| 높음 | Google thinking | raw reasoning_effort와 native thinking_budget/thinking_level을 분리. 2.5 Flash의 끄기와 Pro/3/4의 낮은 추론을 구별·단위 검증 |
| 높음 | 출력 상한 | OpenAI 추론 Chat Completions/VLM의 max_completion_tokens를 구별하도록 교정. 설치된 LangChain의 실제 payload 변환도 확인. Responses/native Ollama는 별도 기존 경로 |
| 중간 | Responses 상태 | 개인 대화는 완료 output을 사용하지만 일반 대화 기록, tool loop, 검토, 압축의 각 경로에서 reasoning item·assistant phase가 보존되는지 확인 필요 |
| 중간 | 구조화 출력 | 도구 실행 단계에서 최종 출력 grammar를 제거하는 처리는 있음. JSON Schema subset, strict, ref/union, required/additionalProperties 제약은 제공자·모델별 검증 필요 |
| 중간 | 종료·오류 | Chat Completions에서 length·중단 검사는 구현됨. Responses incomplete/content filter, 401/403, 429/Retry-After, OAuth 만료, 취소·동시성도 별도로 시험해야 함 |
| 중간 | 이미지·임베딩 | 이미지 지원·형식·해상도와 임베딩 차원/입력 상한은 별도 기능. 채팅 연결 시험으로 대체하지 않으며 임베딩 모델 교체 시 재색인을 확인 |
| 중간 | capability 검증 | 모델 목록에 표시된다고 tools·vision·JSON Schema·thinking을 모두 지원하는 것은 아님. KNU는 Codmes의 최신 capability probe를 자동 공유하지 않음 |

원문·표·모델 출력 인자를 조용히 자르거나 타입 보정하여 호환 성공으로 표시하지 않는다.
실패와 미검증 항목은 관리자에게 보이게 남긴다.

## 최소 지원 완료로 올리는 기준

각 제공자에 대해 다음을 기록한다: 모델 ID/서버 버전, 기능, 요청 옵션, 자동 테스트와
실호출 여부, 실패·제한 사항. 실제 키·OAuth 토큰은 문서나 테스트 fixture에 저장하지 않는다.

1. 설정 화면과 API의 허용 제공자·모델 목록 일치.
2. API 키/OAuth 인증과 갱신·실패 처리.
3. 단순 응답 및 검색→도구 결과→후속 도구/최종 응답의 다회차 경로.
4. 최종 구조화 출력과 모델이 지원하는 이미지 입력.
5. 출력 상한·중단·rate limit·취소 및 사용량 기록.
6. 해당 기능이 있으면 맥락 압축·문서 정제·임베딩의 별도 시험.

하나라도 미검증이면 해당 기능은 “구현/미검증”으로 남긴다. Codmes에서 KNU MCP를
사용하는 경우 모델·하네스는 Codmes가 담당하고 KNU는 데이터 도구를 제공한다.

## 공식 계약 참고

- [Google OpenAI compatibility](https://ai.google.dev/gemini-api/docs/openai): thinking 매핑과 thought signatures.
- [OpenAI reasoning](https://developers.openai.com/api/docs/guides/reasoning): 모델별 effort·상태 보존.
- [OpenAI deployment checklist](https://developers.openai.com/api/docs/guides/deployment-checklist): API 경로와 sampling 제약.
- [LM Studio Chat Completions](https://lmstudio.ai/docs/developer/openai-compat/chat-completions): 요청별 inference 설정.
- [Ollama OpenAI compatibility](https://docs.ollama.com/openai): native/호환 API 계약.

공식 API의 기능 지원과 KNU의 실제 구현·검증은 같은 의미가 아니다.

2026-10-16 교정 회귀시험: generation policy·stream 조립·Codex OAuth·native chat 관련 테스트 33개 통과(모의 HTTP 포함). 실제 클라우드 인증·호출 검증은 별도 기록한다.

## 2026-10-16 Codex OAuth 실호출

KNU 전용 장치 로그인으로 인증을 저장한 뒤 live 모델 목록을 조회하고
`gpt-6-luna`로 기존 KNU 어댑터를 호출했다. 다른 앱의 인증 파일을 복사하지 않았다.

| 항목 | 결과 | 단일 호출 시간 |
|---|---|---|
| 문서용 어댑터 단순 응답 | 17+25 → 42 | 1.587초 |
| 시험 도구 인자 생성 | keywords 배열·limit 정수 검증 통과 | 3.873초 |
| 도구 결과 후속 응답 | 전체 Responses output 재전달 후 시험 결과 응답 | 1.526초 |
| JSON Schema 출력 | answer 문자열·count 정수 검증 통과 | 1.530초 |
| 이미지 입력 | 합성 이미지 TEST 42 판독 | 2.472초 |

모두 실제 클라우드 호출이지만 입력과 도구 결과는 합성 프로토콜 시험 자료다.
실제 공지 DB 검색·수집 전체 경로나 문서 정확도를 검증한 시험은 아니다.
단일 호출 시간이며 성능 보장이나 제공자 간 비교 수치가 아니다.
자동 갱신·만료·rate limit·취소는 이번 실호출에서 별도로 유발하지 않았다.
개발 결과: `server/manager/.dev/codex-provider-live-20261016/results.json`.

## 2026-10-16 Google 계정 연결 확인

사용자가 제공한 키는 프로젝트 인증 저장소(Codmes)와 서버 환경 설정(KNU)에
등록했다. 기존 활성 모델은 변경하지 않았다. 모델 목록 API 조회는 성공했지만
목록의 `gemini-2.5-flash` 호출은 HTTP 404로 거절됐다. 서비스 오류 메시지는
신규 사용자에게 더 이상 제공되지 않는 모델이라고 안내했다. 모델 목록 노출이
계정의 실제 생성 권한을 보장하지 않는 사례이며, 이를 키 오류로 분류하지 않는다.
무료 티어 요청에 따라 대량·반복 시험은 진행하지 않는다. Google 전체 기능의
검증 완료를 의미하지 않으며 Codex Auth와 OpenAI API 키 검증은 별도다.

추가 단건 시험: `gemini-3.8-flash`에서 KNU는 HTTP 오류를 반환했고,
Codmes의 분류 호출은 약 1분간 응답이 없어 시험 프로세스를 중단했다.
KNU 최신 모델 오류의 HTTP 상세는 시험 로그에서 확보하지 못했으므로
원인을 단정하지 않는다. 정상 생성·도구 호출·이미지 처리는 미검증이다.
이번 시험은 목록 조회 1회와 생성 요청 6회(실패·중단 포함)로 종료했다.
사용량 응답을 확보하지 못했으므로 사용 토큰·무료 쿼터 잔량은 미확인이다.

## 2026-10-16 Google 재검증: 성공

이전 실패 기록을 추가 진단했다. `gemini-3.1-flash-lite`는 OpenAI 호환 API와
Google 네이티브 API 양쪽에서 정상 응답했다. 이전 네이티브 401 시험은 API 키를
Bearer 토큰으로도 동시에 보낸 요청이었으며, x-goog-api-key만 사용하는 별도
네이티브 시험은 200이었다. 따라서 Google 네이티브 API가 API 키를 지원하지
않는다는 결론으로 확대하지 않는다. `gemini-3.8-flash` 실패 원인은 미확정이다.

KNU `_completion` 스트림 어댑터·generation_options를 사용하는 실호출 결과:

| 시험 | 결과 | 시간 |
|---|---|---|
| 단순 응답 | 42 | 18.394초 |
| 도구 인자 | keywords 배열·limit 정수 일치 | 7.943초 |
| 도구 결과 후속 응답 | 합성 정류장명·ID 일치 | 1.456초 |
| JSON Schema 출력 | answer·count 타입과 값 일치 | 2.432초 |
| 이미지 | 합성 TEST 42 판독 | 2.415초 |

초기 도구 요청의 HTTP 503 이후 재실행했으며 실패를 성공으로 보정하지 않았다.
합성 입력 기반 통신 시험으로 실제 공지 DB·정제 전체 경로의 검증은 아니다.
Google 네이티브 직접 호출 성공도 KNU LangChain 문서·VLM 전체 경로를
검증했다는 의미는 아니다. 5개 성공 요청에서 응답된 total_tokens 합계는 2,028이다.
실패 요청이나 별도 진단 호출까지 포함한 전체 사용량·무료 잔량은 미확인이다.
결과: `server/manager/.dev/google-provider-live-20261016/knu-results.json`.
