# KNU 서버 인터페이스 구조

KNU는 백엔드 프로세스를 클라이언트별로 복제하지 않습니다. 하나의 FastAPI
애플리케이션이 공통 도메인과 저장소를 사용하고, 바깥쪽 인터페이스만 소비자별로
분리합니다.

```text
KNU 웹·모바일 ──┬─ interfaces/http/shared ─┐
                └─ interfaces/http/client ─┤
                                           ├─ db / retrieval / sync / pipelines
Codmes Surface ── interfaces/http/codmes ───┤
Codmes AI ─────── interfaces/mcp ───────────┘
```

## 디렉터리 소유권

```text
server/api/
├── api/
│   ├── main.py          # FastAPI 조립, middleware, lifespan만 담당
│   └── ...              # HTTP 공통 인증·보안·큐 보조 모듈
├── interfaces/
│   ├── http/
│   │   ├── shared/      # 웹·모바일·Codmes가 함께 쓰는 인증·공지·내 정보
│   │   ├── client/      # KNU 클라이언트(웹·모바일)의 대화·기록·모델·검색·동기화 API
│   │   ├── codmes/      # Codmes Surface 전용 data-only adapter
│   │   ├── schemas/     # HTTP 요청·응답 DTO
│   │   └── routes.py    # 세 그룹을 기존 /api 경로에 등록
│   └── mcp/
│       └── server.py    # AI가 호출하는 공지 검색·상세 조회 도구
├── db/                  # PostgreSQL/pgvector 저장소
├── retrieval/           # 검색·리랭킹·RAG
├── sync/                # 포털·LMS 동기화
├── pipelines/           # 공지 수집·정제·임베딩
└── workers/             # Redis/ARQ 백그라운드 작업
```

## 인터페이스별 API

| 경계 | 대표 API | 소비자 |
|---|---|---|
| `http/shared` | `/api/auth/*`, `/api/notices`, `/api/me`, `/api/me/portal` | KNU 웹·모바일, Codmes |
| `http/client` | `/api/chat`, `/api/me/conversations`, `/api/me/llm/accounts`, `/api/search`, `/api/portal/sync/*`, `/api/lms/sync/*` | KNU 웹·모바일 |
| `http/codmes` | `/api/codmes/data/portal` | Codmes Surface |
| `mcp` | `/api/mcp` | 외부 MCP 클라이언트(Codmes 등) |

공유 API는 중복 구현하지 않습니다. 예를 들어 공지와 로그인 상태는 웹·모바일과
Codmes가 동일한 API를 사용하므로 `shared`에 둡니다. `http/client`는 KNU 웹·모바일
공통 경로이며 대화 기록과 모델 연결은 학번을 기준으로 공유합니다. Codmes의 대화
기록은 Codmes가 관리합니다. 내부 모듈 위치와 외부 `/api/*` 주소는 별개입니다.

## 대화 모델 도구와 MCP 도구

`http/client/chat.py`의 `_tool_catalog()`는 학교·개인 모델 모두에 같은 KNU
클라이언트 대화 도구 목록을 제공합니다. MCP의 학교 읽기·준비 도구 6개에
`api/document_tools.py`의 문서 도구 5개와 인증된 학생의 대화 기록 도구 2개를
더합니다.

`interfaces/mcp/server.py`는 상담 제출을 포함한 학교 도구 7개를 공개합니다.
Codmes 같은 외부 호스트는 `/api/document-data/*`에서 검색 결과가 반환한
첨부 참조를 열 수 있습니다. 현재 KNU PICK의 상담 도구는 준비와 상태 조회를 제공합니다.

첨부 목록은 상세 조회의 `attachments`, 학생 프로필은 포털 조회의 `section="profile"`로
확인합니다. 같은 정보를 반환하던 별도 목록·프로필 도구는 제거했습니다.

## 변경 규칙

1. 학생용 웹·모바일의 챗봇·검색·동기화 제어 엔드포인트는 `interfaces/http/client`에 추가합니다.
2. Codmes 선언형 Surface 전용 변환은 `interfaces/http/codmes`에 추가합니다.
3. 클라이언트들이 동일한 데이터 계약을 쓰면 `interfaces/http/shared`에 추가합니다.
4. 학교 MCP 도구는 `interfaces/mcp`에, 앱 하네스의 문서 도구는 `api/document_tools.py`에 둡니다.
5. DB·검색·동기화 로직은 인터페이스에서 직접 복제하지 않고 기존 공통 모듈을 호출합니다.
6. 외부 URL을 변경하지 않고 `interfaces/http/routes.py`에서 조립합니다.

이 구조는 코드 소유권만 분리합니다. 운영 API 서버는 여전히 하나이며 React 정적
파일 서버(Caddy/Vite)만 별도 프로세스로 실행됩니다. 모바일은 서버 프로세스를
포함하지 않고 같은 API 서버를 호출합니다.


## 전체 검토 전용 경로

`retrieval/document_review.py`의 ReviewWalker는 일반 채팅 맥락과 분리된 구간 입력을 생성한다. `api/review_runtime.py`가 현재 선택한 계정으로 예산 검사와 구조화된 JSON 생성을 수행하고, `db/document_reviews.py`가 소유자별 작업·검증한 근거·진행 위치를 원자적으로 저장한다. 저장 성공 이후에만 다음 원문으로 교체한다. 전체 원문과 전체 메모를 대화에 누적하지 않으며 필요한 이전 근거는 작업 저장소에서 한정된 범위로 재조회한다. 일반 AgentContext의 원문 보존 정책은 유지한다.

전체 검토 실행은 MCP 도구가 아니다. KNU 채팅의 ChatDecision 계획을 api/document_review_workflow.py가 처리하며 현재 대화 모델만 사용한다. 공용 MCP는 원문 데이터만 제공하고 외부 소비자는 자신의 하네스로 검토한다. Codmes의 기존 턴 내 압축은 자체 모델로 수행하고, 로컬 review-ledger에 원문·요약을 저장한 뒤 컨텍스트를 교체한다.

## 모델 응답 완료 검사

`api/chat_generation.py`는 Chat Completions 스트림을 조립하고 출력 예산을 제한한다.
빈 출력·출력 한도 초과·끊긴 스트림은 명시적 실패로 반환하며 미완성 도구 호출을 실행하지 않는다.
실패에 따라 프롬프트를 추가하거나 JSON 행동 스키마로 바꿔 자동 재시도하지 않는다.
토큰 반복 패턴으로 실패를 추정하거나 logprobs를 강제하는 처리도 사용하지 않는다.
질문·도구·스키마가 입력 예산을 넘으면 원문을 자르지 않고 기존 예산 오류를 반환한다.

모델 흐름 검증은 실제 `_tool_catalog()`와 MCP 도구 정의를 사용한다.
`tests/knu_document_fixture.py`는 데이터 접근만 시험 자료로 대체하며 도구 목록을 교체하지 않는다.
전송 계층의 조각난 스트림 시험과 모델의 판단·답변 품질 시험은 구분한다.
선택 실행하는 `tests/manual/knu_native_chat_probe.py`는 실제 로컬 모델과 전체 도구 목록을 사용하고,
검토 기록은 임시 PostgreSQL DB에 저장한 후 삭제한다. 검색 결과는 fixture이므로 실제 검색 품질 시험은 아니다.

## 도구 스키마의 타입 노출

`api/tool_schema.py`는 닫힌 객체들의 `anyOf` 스키마에 각 필드의 타입을 최상위 `properties`에도 노출한다.
원래 `anyOf`·`$defs`와 분기별 필수 필드·금지 필드 제약은 그대로 유지한다.
MCP 문서 검색 도구를 등록할 때 적용하고 KNU PICK도 이 스키마를 사용한다.
서버에 반환된 문자열을 배열로 바꾸는 보정은 하지 않고 기존 인자 검증도 유지한다.

Ollama 0.40.4의 Qwen 도구 파서는 최상위 properties에서 인자 타입을 찾는다.
루트가 `$defs` 참조의 `anyOf`로만 구성되면 원시 출력의 배열·정수도 문자열로 반환할 수 있다.
동일한 원시 출력에서 스키마의 타입 노출 여부만으로 반환 타입이 달라지는 것을 확인했다.
이는 모델이 잘못 생성한 배열을 추측해서 복원하는 처리가 아니라, 타입 선언을 도구 전송 계층에서도 읽을 수 있게 하는 변경이다.


### Office 공통 코어

`extractors/office.py`와 `extractors/excel_cells.py`는 `office_engine`의 LibreOffice UNO 코어를 호출한다. 기준 소스는 Codmes `packages/office-engine`; `source-manifest.json`으로 동기화를 확인한다. POI/중복 OOXML 추출기는 사용하지 않는다. 본문·표·차트는 원문에서 읽고 그림만 VLM으로 분석한다. 원본, 구조 JSON, HTML, 이미지와 PDF 미리보기를 함께 보존한다. Excel SQL 조회도 원본 저장 캐시를 감사한 같은 셀 계약을 사용하므로 API Docker 이미지에도 LibreOffice Calc·JRE가 필요하다. 작성/편집 코어는 Codmes Office 도구가 사용하며 KNU에는 새 편집 API를 노출하지 않는다.

이미 추출한 그림은 PDF·Office 모두 `figure-response.json`의 공통 프롬프트·JSON Schema를 사용하며 페이지 레이아웃 검출을 반복하지 않는다. 도표 속 글자는 연결·배치 관계와 함께 설명하고, 독립적인 코드·문장은 `ocrText`로 전사한다. 설명이 불필요한 코드 이미지는 `description`이 비어 있어도 정상이다. 정보가 없는 장식은 `include=false`로 검색 내용에서 제외한다. Python·JS 검증기는 같은 허용·거부 사례로 검사하며 KNU PDF만의 별도 그림 응답 계약은 두지 않는다. 슬라이드 합성 그림도 원래 이미지 경계 안에서만 렌더링한다. 전사 원문은 `<ocr>`·`<table>`, 생성 설명은 `<description>`으로 저장하고 임베딩 입력에서는 저장용 태그를 제거한다. 분석 실패는 원본을 보존하고 `review_required`로 전달한다.

비동기 Office 작업도 같은 객체 추출기를 사용한다. 모든 슬라이드를 VLM으로 재전사하는 경로는 사용하지 않는다. Office 작업 완료는 문서 단위로 기록하고, 캐시 복원은 원본 해시와 그림 해시로 저장된 분석을 연결해 모델 호출 없이 재구성한다. PDF의 페이지별 체크포인트는 별도로 유지하며, 작업 식별자는 각 형식의 추출 정책과 선택한 모델에 묶인다.
