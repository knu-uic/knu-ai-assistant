# KNU AI Assistant

공주대학교 공지와 학과 자료를 크롤링해 PostgreSQL/pgvector에 저장하고, 학생별 개인 모델이 KNU MCP 검색 도구를 호출하는 맞춤형 안내 서비스입니다.

학생용 웹은 `client/web/`의 React/Vite 클라이언트이며 모바일 앱은 `client/mobile/`의
Kotlin·Compose Multiplatform 프로젝트입니다. Codmes 플러그인은 별도 네이티브 Surface와
MCP를 사용합니다. `server/api/`는 이 클라이언트들이 공유하는 FastAPI 백엔드와
Redis/ARQ 백그라운드 작업을 제공합니다. 운영 도구는 `server/manager/`에 있습니다.
자세한 경계는 [architecture.md](architecture.md)를 참고합니다.

## 현재 기능

- 공주대학교 학생 공지 크롤링
- 컴퓨터공학과 학과공지 크롤링
- 소프트웨어공학과 학과공지 크롤링
- 소프트웨어공학과 교과과정표 PDF 파싱
- 경영학과 학과공지 크롤링
- 컴퓨터공학과 교과과정표 PDF 결정론적 파싱
- 경영학과 교과과정표 HWP 텍스트 추출
- 본문 이미지 OCR, 이미지/PDF/HWPX/HWP/XLSX/XLS/ZIP 첨부 텍스트 추출
- LLM 기반 `summary`, `category`, `periods`, `audiences`, `application` 생성 (`target`과 접수일은 파생)
- 원문 `content` 보존 및 청크 임베딩 저장
- 통합 `content-v3` 상속 모델(공지/학사문서 분리)과 pgvector HNSW 검색
- chunk-first retrieval + BGE reranker 기반 evidence-centric RAG
- KNU 클라이언트(웹·모바일) 공통 대화·기록·학생별 모델 선택과 도구 호출
- 사용자 학과/관심사 기반 홈 추천과 공지 목록
- LMS(Canvas API) 할 일/강의/공지 동기화
- KNUIS 포털 졸업학점/성적/시간표 동기화

## 구조

```text
.
├── api/                           # FastAPI 조립·lifespan·공통 HTTP 보조 모듈
├── interfaces/
│   ├── http/
│   │   ├── shared/                # KNU 웹·모바일·Codmes 공용 인증·공지·내 정보
│   │   ├── client/                # KNU 웹·모바일 공통 대화·기록·모델·검색·동기화 API
│   │   ├── codmes/                # Codmes Surface 전용 data adapter
│   │   ├── schemas/               # HTTP 요청·응답 DTO
│   │   └── routes.py              # 기존 /api URL 조립
│   └── mcp/                       # Codmes AI용 MCP 도구
├── workers/
│   └── arq_worker.py              # Redis/ARQ 워커와 공지 폴링
│
├── db/                            # 데이터베이스 패키지 모듈
│   ├── __init__.py                # DB façade (공개 API 재export)
│   ├── schema.py                  # DB URL/slug/스키마 init
│   ├── documents.py               # 문서/청크/검색 로직
│   ├── users.py                   # 프로필 저장/조회
│   └── lms.py                     # LMS 테이블 저장/조회
│
├── config.py                      # 전역 runtime/config 관리 (루트로 복원)
├── model.py                       # LLM/Embedding/Reranker 설정 (루트로 복원)
├── schema.py                      # 구조화 출력 스키마 (루트로 복원)
├── sitecustomize.py               # pycache 라우팅 (루트로 복원)
│
├── pipelines/                     # 데이터 처리 파이프라인
│   ├── ingest.py                  # 크롤링/적재 배치 (main.py → 이름 변경)
│   ├── refine.py                  # LLM 메타데이터/요약 정제 (Gemini batch)
│   └── rag_flow.md                # RAG 흐름 설명
│
├── sync/                          # 외부 시스템 동기화
│   ├── knuis_sync.py              # KNUIS 포털 동기화 (Playwright + arrData)
│   ├── lms_sync.py                # Canvas LMS 동기화 (API + LearningX)
│   └── lms_login.py               # LMS 로그인 세션 저장
│
├── crawlers/                      # 크롤러
│   ├── registry.py                # 크롤러 등록
│   ├── methods/                   # 공통 크롤러 구현
│   │   ├── board_notice.py        # 게시판 공지 크롤링
│   │   ├── curriculum_page.py     # 교과과정 페이지 크롤링
│   │   └── static_page.py         # 정적 페이지 크롤링
│   └── sites/                     # 사이트/학과별 크롤러 설정
│       ├── kongju.py              # 공주대학교 공통
│       └── departments/           # 학과별
│           ├── computer.py        # 컴퓨터공학과
│           └── business.py        # 경영학과
│
├── extractors/
│   ├── attachments.py             # 다운로드·형식별 전처리 어댑터
│   ├── image_analysis.py          # 모든 이미지의 공통 분석 함수·프롬프트·결과 형식
│   └── page_vlm.py                # 전체 화면 + 내장 원문 → VLM Markdown 전사
├── parsers/
│   ├── curriculum.py              # 공통 PDF 추출 결과의 적용 입학연도 후처리
│   └── pdf_parser.py              # 교과과정표 PDF 결정론적 파싱
├── embedding/
│   └── embed.py                   # 청킹 및 임베딩
├── retrieval/
│   ├── evidence.py                # MCP용 근거 검색·재순위화
│   └── rerank.py                  # BGE reranker 래퍼
├── docs/                          # 문서
│   ├── api.md                     # (현재 파일)
│   └── crawling_guide.md          # 크롤링 가이드
├── data/                          # 생성 데이터 (gitignore 처리)
├── Dockerfile
├── docker-compose.yml
└── requirements.txt
```

## 실행 시작점과 실제 흐름

로컬 개발은 DB·Redis를 Compose로 실행한 뒤 FastAPI, ARQ 워커, client/web/Vite를 각각 시작합니다.

```text
client/web/Vite
  → /api 프록시
  → api/main.py (FastAPI)
     → db/retrieval
     → Redis → workers/arq_worker.py (ARQ: LMS·포털 동기화, 공지 폴링)
```

FastAPI는 `Dockerfile.api`를 사용하고, 무거운 `Dockerfile`은 ARQ 워커를 기본 실행합니다. `pipelines/ingest.py`는 별도 배치 실행용이며, KNU 웹·모바일 대화는 학생이 선택한 학교·개인 모델을 사용합니다. 통합 검색은 `retrieval/hybrid.py`가 담당합니다.

### 1. 크롤링 → 저장 (pipelines/ingest.py)

```text
크롤러 수집
→ extractors/attachments.py가 본문 이미지 OCR + 첨부파일 텍스트 추출
→ pipelines/refine.py에서 LLM으로 summary/category/periods/audiences/application 생성
→ db/documents.py (또는 db): document_* 테이블에 원문 content + summary 저장
→ db/documents.py: content_asset에 위치·설명, content_asset_blob에 첨부·사진 실제 바이트 저장
→ embedding/embed.py에서 body + attachment chunk 청킹 및 임베딩
→ db/documents.py (또는 db): document_*_chunk 테이블에 vector 저장 (HNSW 인덱스)
```

### 2. 학생별 대화·검색

```text
사용자 질문 → 학생별 개인 모델 → KNU MCP 도구 선택
→ vector similarity 검색 → BGE reranker 재정렬 → 도구 결과
→ 학생별 개인 모델이 답변 생성
```

### 3. LMS/KNUIS 동기화 (sync/)

```text
Canvas API (lms_sync.py):
  → 과목 목록 / planner items / announcements / todo items
  → LearningX API 미시청 동영상 강의
  → users 테이블 + lms_tasks / lms_courses 저장

KNUIS 포털 동기화 (sync/knuis_sync.py):
  → Playwright headless 로그인
  → Webcrea arrData 직접 파싱 (졸업학점/성적분포/누적성적/시간표)
  → users 테이블에 JSONB 저장
```

## 데이터베이스

PostgreSQL 16 + pgvector를 사용하며, 현재 스키마는 통합 콘텐츠 상속 모델인 **`content-v3`** 체계입니다.
(KNU Server Manager 및 FastAPI 관리자 API 기준 총 22개의 물리 테이블이 운영됩니다.)

### 핵심 테이블 구조 (content-v3 모델)

공통 제목·본문·출처·메타데이터는 상위 테이블인 `content`에 저장하고, 업무 성격과 생명주기가 다른 공지사항(`notice`)과 상시 학사문서(`academic_document`)를 1:1 서브타입 물리 테이블로 분리합니다.

```text
source ─────────► content ──────┬──► notice (공지사항 1:1)
                    ▲           └──► academic_document (상시 학사문서 1:1)
                    │
category ───────────┤
                    ├──► content_topic ◄── topic
                    ├──► notice_period (신청/제출/발표 등 다중 일정)
                    ├──► notice_target (학과/학년 등 다중 대상 조건)
                    ├──► notice_application (과거 신청 정보 보관; v34부터 미사용)
                    ├──► content_asset (첨부파일 및 추출 텍스트)
                    └──► content_chunk (검색 청크 및 임베딩 벡터) ◄── embedding_dataset
```

#### 1) 콘텐츠 및 검색 도메인 테이블

| 테이블 | 설명 |
| --- | --- |
| `source` | 수집 출처 관리 (공주대 학생 공지, 학과 공지, 교과과정표 등) |
| `content` | 통합 콘텐츠 상위 엔터티 (제목, 원문, 본문 원본, 요약, 출처, 카테고리, 등록일, 보관 상태 등) |
| `notice` | `content` 중 공지사항 하위 엔터티 (`content_type = 'notice'` 전용 1:1) |
| `academic_document` | `content` 중 교과과정표·장학안내 등 상시 학사정보 하위 엔터티 (`document_kind` 보유) |
| `category` | 정규화된 카테고리 사전 (`장학`, `수강`, `취업(진로)`, `행사(공모전)`, `일반(기타)`) |
| `topic` | 본문에서 자동 추출된 세부 주제어 사전 |
| `content_topic` | `content`와 `topic` 간의 N:M 매핑 테이블 |
| `notice_period` | 접수, 서류제출, 결과발표, 행사 등 의미별 일정 (시작일/종료일/근거 문장) |
| `notice_target` | 학과, 학년, 재적상태 등 대상 조건 (구 `notice_audience`는 VIEW로 호환 제공) |
| `notice_application` | 과거 신청 정보 보관. notice-v34부터 별도 추출·조회·편집을 중단하며 관련 답변은 본문·첨부를 확인 |
| `content_asset` | 첨부파일 메타데이터 및 추출 텍스트 (구 `notice_asset`은 VIEW로 호환 제공) |
| `content_chunk` | 본문 및 첨부 텍스트 청크와 pgvector 임베딩 벡터 (구 `notice_chunk`는 VIEW로 호환 제공) |
| `embedding_dataset` | 임베딩 모델/출력차원/청크설정별 데이터셋 및 백그라운드 빌드 상태 관리 |

#### 2) 수집 운영 및 계정·학적 테이블

| 테이블 | 설명 |
| --- | --- |
| `crawl_url_state` | 고정 URL 기준 수집 단계(discovered, collecting, refining, completed, failed) 및 체크포인트 |
| `crawl_run_state` | 수집 강제 종료 후 재개를 위한 런타임 체크포인트 싱글톤 |
| `extraction_review` | 자동 품질 기준 미달 추출물의 격리 보관 및 검토함 |
| `users` | 학교 포털 인증으로 동기화된 학생 프로필, 학적, 시간표, 성적, 졸업학점 JSONB 데이터 |
| `lms_tasks` | Canvas LMS 과제/강의/공지 동기화 할 일 목록 |
| `lms_courses` | Canvas LMS 수강 과목 목록 |

## 청킹 및 임베딩 (embedding/embed.py)

### 청킹 전략

- 기본값은 일반 본문의 **목표 청크 280자**, **중첩 80자**이며 Server Manager의 임베딩 설정에서 변경한다.
- notice-v13부터 파일 형식과 관계없이 공통 분할기가 표·이미지·차트를 하나의 묶음으로 보존한다.
  - HTML 표(중첩·병합 셀 포함), Markdown 표, 표 헤더/행, Excel 시트의 추출 표는 중간에서 자르지 않는다.
  - 이미지 번호·OCR 원문·설명을 함께 유지한다. 독립 이미지 첨부는 전체 추출 결과를 하나의 청크로 유지한다.
  - Word/PPTX 표는 HTML 경계를 보존하고, 본문 이미지는 종료 표시로 여러 문단의 설명까지 묶는다.
  - 표·이미지·차트가 목표 크기를 넘으면 전체를 포함한 큰 청크를 만든다. overlap에도 개체 조각을 넣지 않는다.
  - 페이지 경계가 하나의 묶음 내부에 있으면 먼저 나누지 않고 페이지 범위와 각 원문 span의 위치를 보존한다.
- 현재 Ollama 임베딩 경로는 native `/api/embed`에 `truncate=false`를 전달한다. 모델 입력 한도 초과 시 검색용 표 입력을 완전한 행 경계에서 재분할한다. 원문 청크는 변경하지 않는다. 단일 행도 초과하면 원문과 성공 벡터를 저장하고 실패 검색 입력에 오류를 남긴다.
- 기존 저장 청크는 자동 변경되지 않는다. 새 수집·첨부 재처리 또는 임베딩 재생성을 통해 적용한다.
- attachment_contents는 item별로 별도 청킹 (chunk_type='attachment')
- attachment_name을 청크 메타데이터로 보존
- 본문 이미지 OCR 텍스트는 body_content에 통합된 후 함께 청킹

### 임베딩

- Provider: LM Studio(local), OpenAI, Google 중 선택
- EMBEDDING_DIM: 환경변수로 설정 (모델에 맞게 지정)
- 원문 청크는 보존하고, 검색 입력을 EMBEDDING_DIM 차원의 vector로 임베딩한다. 원문 하나에 여러 검색 벡터가 연결될 수 있다.
- 저장 후 pgvector HNSW cosine 인덱스 자동 생성

## LLM 메타데이터 정제 (pipelines/refine.py)

### refine 입력

- body_content 우선 사용 (원문 보존)
- body가 충분하면(>= 1000자): attachment는 파일명만 LLM에 전달
- body가 빈약하면: attachment excerpt(최대 10000자) 포함

### 처리 방식

- Gemini API `with_structured_output(MetadataSchema)` 사용
- `model.batch()`로 최대 10개 동시 처리
- 실패 항목은 지수 백오프 재시도 (최대 4회)
- 모든 실패 항목은 해당 문서만 드롭 (전체 배치 중단 없음)

### 추출 항목 (MetadataSchema)

| 필드 | 설명 |
|------|------|
| `category` | 5개 고정 대분류 중 1개 |
| `summary` | 2~3문장 핵심 요약 |
| `target` | 학년/재적상태 제한 (없으면 ["전체"]) |
| `start_date` | 접수 시작일 (yyyy-mm-dd) |
| `end_date` | 접수 마감일 (yyyy-mm-dd) |
| `title` | 원문 제목 (덮어쓰기) |
| `content` | 원문 본문 (LLM 축소 방지용 덮어쓰기) |

날짜 보정: LLM이 연도 없는 날짜에 추정 연도를 붙인 경우, 게시글 등록연도로 자동 보정.

## KNU 클라이언트(웹·모바일) 공통 대화와 도구

학생은 학교 포털로 로그인한 뒤 자신의 모델 계정을 연결하고 모델을 선택합니다. 개인 자격증명은 `student_llm_account`에 학번별로 암호화해 저장하며, 같은 학생의 웹·모바일 대화에서 공유합니다. 공지 크롤링·정제용 학교 공용 설정과는 별개입니다. 개인 모델을 선택했는데 계정 또는 모델이 없으면 409를 반환하고 공용 계정으로 대체하지 않습니다.

`interfaces/http/client/`는 웹·모바일 공통 HTTP 경로입니다. 웹은 `POST /api/chat/stream`, 모바일은 `POST /api/chat`을 호출하며 두 엔드포인트 모두 `generate_chat()`을 사용합니다. 질문과 `conversation_id`, `revision`, `request_id`, 모델 선택(`source`)을 받아 인증 토큰의 학번으로 DB 대화 기록을 읽고 답변을 저장합니다. `/api/me/conversations`로 같은 기록을 두 클라이언트에서 조회합니다.

KNU MCP와 KNU PICK은 같은 문서 도구 정의를 사용합니다. Codmes 플러그인은 MCP의 `tools/list`에서 이름·설명·입력 스키마를 가져옵니다. 두 문서 도구는 KNU 채팅에서 첫 모델 요청에 포함됩니다.

| 도구 | 주요 입력 |
| --- | --- |
| `knu_documents_lookup` | 공지 목록·전체 건수 또는 `scope.type="curriculum"`의 적용 원문 |
| `knu_documents_search` | 자연어 `query`와 선택적 `scope`. 교과과정 범위와 기존 문서 참조도 지원 |
| `documents_read` | 검색 결과의 `source_ref`, `table_ref` 또는 `original_table_ref`를 `source_ref` 인자로 전달 |

`knu_documents_lookup({"limit":5})`는 최근 공지 5개를 반환합니다. 장학·취업 공지 건수는 다음과 같이 조회합니다.

```text
knu_documents_lookup({
  "limit":0,
  "scope":{"type":"notice","departments":["경영학과","컴퓨터공학과"],"grades":[3,4],
           "categories":["장학","취업(진로)"],"status":"open","time_scope":"current"}
})
```

공지 조회는 항상 조건 전체의 SQL 집계 `total`을 반환합니다. `limit=0`은 항목 목록을 생략합니다. 여러 배열 값은 OR, 다른 필터는 AND로 적용합니다. 학과를 생략하면 로그인 학생의 학과와 학교 공통 공지를 조회합니다. `open`은 신청·제출·등록 접수 중인 공지를, `in_progress`는 행사·납부처럼 진행 중인 일정을 조회합니다. 페이지는 응답의 `next_arguments`로 이어 읽습니다.

공지 목록과 검색은 `time_scope`를 생략하면 현재 공지를 먼저 조회합니다. 첫 조회가
0건이면 같은 조건으로 과거 공지를 한 번 조회합니다. 과거만 요청하면 `historical`,
현재와 과거가 모두 필요한 범위는 `all`을 지정합니다. 이어 읽을 때는 응답의
`filters.time_scope`를 사용합니다.

내용 검색 예:

```text
knu_documents_search({
  "query":"세종 첫마을 3단지 정류장 승차 위치와 원본 사진",
  "keywords":["51038"]
})
documents_read({"source_ref":검색결과의_관련_발췌_source_ref})
```

query와 핵심 keywords를 분리합니다. 제목3·본문2·첨부1점으로 기본50개 후보를 선정하고 의미 점수·리랭커로 정렬합니다. 키워드가 없거나 0건이면 같은 필터로 의미 검색합니다. 기본5/최대10개와 next_offset을 반환합니다. 다음 후보 묶음은 next_candidate_offset을 candidate_offset에 넣고 offset=0으로 읽습니다. 번호도 부분일치합니다. 후보는 전문이 아니며 추가 내용이 필요하면 상세 조회로 선택한 원문을 읽습니다.

`documents_read`은 관련도순 검색과 별개로 본문·첨부를 원문 순서로 읽습니다. 고정 6,000자 기본 제한은 없으며 클라이언트(웹·모바일)는 현재 질문·대화·누적 도구 결과·도구 스키마를 포함한 토큰 추정으로 반환량을 결정합니다. 입력은 컨텍스트의 68% 안으로 제한하고 나머지는 출력·여유로 예약합니다. 토큰 수는 모델별 정확한 토크나이저가 아닌 추정치이며 최종 요청 예산 검사도 유지합니다. 선택적인 `max_chars`(1,000–120,000)는 추가 상한입니다.

발췌에서 빠진 사실을 확인하려면 해당 결과의 `source_ref`를 `documents_read`에 전달합니다. 원본 페이지·슬라이드 또는 저장 블록만 반환합니다. 확인된 표 행은 검색 결과의 `table_ref`를 같은 `source_ref` 인자에 전달해 읽습니다. 첨부가 확인된 경우 `file_ref`, `page_start`, `page_end`로 직접 범위를 조회할 수 있습니다. `page_end`가 없으면 시작 쪽만 반환합니다. 파일을 모두 읽을 때는 `file_ref`와 `scope=attachment`, 문서를 모두 읽을 때는 `document_ref`와 `scope=document`를 사용합니다.

결과의 `selected_scope`가 실제 선택 범위를 표시하고, `content`의 `[Source slide 3]` / `[Source page 2-3]` 표시는 서버가 붙인 원본 위치 구분자입니다. `block_locations`로 각 블록의 원본 위치를 확인합니다. 범위 조회의 `start_block`/`end_block`은 선택 범위 안의 블록 번호입니다. 이어 읽기는 `next_arguments` 전체를 그대로 전달하며 첨부·페이지·해시·명시한 끝 블록을 유지합니다. 최초 호출에는 `source_hash`를 생략하고 파일 해시나 블록 ID를 대신 넣지 않습니다. 잘못된 첨부 ID, 범위 초과, 페이지 매핑이 없는 문서는 명시적으로 실패하며 공지 본문으로 대체하지 않습니다. 페이지 매핑이 없는 Word 등은 첨부 전체 또는 페이지 이미지 도구를 사용합니다. Excel의 실제 데이터는 `spreadsheets_query`의 시트·행·열 범위로 조회하며 인쇄 페이지 범위를 적용하지 않습니다.

채팅의 시스템 지침, 문서·이미지·Excel 등 도구 설명, 검토·재호출 지침은 영어로 작성하고 사용자 답변은 한국어로 유지합니다. 검색어와 원문, 한국어 카테고리 값 및 그림 참조 프로토콜은 번역하지 않습니다. 공지 메타데이터 추출 등 별도 수집 프롬프트는 이 변경의 범위가 아닙니다.

공통 시스템 지침은 검색·근거 확인·사용자 범위 존중·한국어 답변·최종 제출 확인에 집중합니다. 개별 도구의 인자, 최초/이어 읽기 해시, 페이지 기준, 원본 셀 집계, 자르기 좌표 등의 사용법은 해당 도구 설명과 JSON Schema에 둡니다. 사용자가 파일명이나 페이지를 알려주어야 한다고 가정하지 않으며 질문으로 검색하고 반환된 출처 위치를 이용합니다. 상담의 상세 단계도 준비 도구 설명에 두고 최종 제출 확인 원칙은 공통 지침에 유지합니다.

예산 안이면 `status=complete`, `content_scope=whole_document`와 전문을 반환합니다. 부족하면 문단·표·그림·차트 경계를 지킨 연속 구간을 `status=partial`로 반환합니다. `content_chars`, `available_range`, `returned_range`(블록 번호 1부터, 문자 위치는 0부터 끝 제외), `next_start_block`을 확인하세요. 이어 읽기는 같은 도구에 `start_block=next_start_block`과 직전 `source_hash`를 전달합니다. 원문이 바뀌면 `source_changed`로 알리고, 한 객체도 들어가지 않으면 `block_exceeds_budget`와 `required_chars`를 반환하며 그 객체를 건너뛰지 않습니다. `partial`은 해당 구간만 읽었다는 뜻이며 마지막 구간을 받았다고 앞 구간까지 검토 완료를 뜻하지 않습니다.

```text
documents_read({"document_ref":검색결과document_ref})
documents_read(직전next_arguments)
```

The document-data HTTP API has no model context, so standalone reads use a conservative estimated 12,000-token result budget (`budget_mode=standalone_estimate`). Host clients manage their full request/output budgets. Private KNU chat reads retain the actual remaining-context probe. Whole-document review remains a private chat workflow.

특정 문서 안을 검색하려면 `knu_documents_search`에 `query`와 `scope={"type":"document","document_ref":...}`를 넘깁니다. 원본 표 전체는 `original_table_ref`를 `documents_read`의 `source_ref`로 전달하고, 길면 `next_arguments`로 이어 읽습니다. XLS/XLSX 전체 행 수·합계·평균은 `spreadsheets_query`의 inspect로 범위를 확인한 뒤 aggregate로 계산합니다.

“내 교과과정 원본”은 `knu_documents_lookup({"scope":{"type":"curriculum"}})`으로 조회합니다. “전공필수 이수학점”처럼 내용에 대한 질문은 `knu_documents_search({"query":"전공필수 이수학점","scope":{"type":"curriculum"}})`을 호출합니다. 서버는 학과와 입학연도로 적용 페이지를 먼저 확정하고, 검색에서는 그 페이지 안에서 키워드 관련도로 정렬합니다. 범위의 학과와 입학연도를 생략하면 로그인 학생의 DB 프로필과 학번 앞 네 자리를 사용합니다. 한 번에 기본 2페이지, 최대 4페이지를 반환합니다.

교과과정 파서는 ODL 페이지 Markdown/HTML 표와 PDF 내장 텍스트의 적용 연도를 보관합니다. 명시 범위·단일 연도를 유지하며 '부터 적용'인 이전 판만 다음 개정 직전까지 닫고 range_basis로 구분합니다. 캐시 버전은2이며 기존 자료는 재수집해야 SQL 경로에 포함됩니다.

MCP와 KNU PICK은 조회할 때 인증된 학생의 권한을 적용합니다. 외부 MCP에서 공지 개수를 요청하는 경우 `knu_documents_lookup`에 다음 입력을 전달합니다.

```json
{"limit":0,"scope":{"type":"notice","categories":["장학"],"status":"open"}}
```


`api/agent_context.py`가 현재 답변의 맥락을 매 모델 요청 전에 정리합니다. 현재 질문 원문과 준비된 과거 맥락을 앵커로 보호하며, 시스템 지침도 계속 전달합니다. 호출 가능한 도구의 현재 명세를 각 모델 요청의 tools에 전달합니다.

같은 도구·같은 인자·완전히 동일한 결과를 재조회하면 최신 결과를 그대로 남기고 이전 결과만 `context_reference`와 최신 call ID로 바꿉니다. 출처가 다르거나 값이 달라지면 정리하지 않습니다. 동일한 첨부 페이지 결과와 픽셀까지 일치할 때에만 이전 페이지 이미지도 중복 제거합니다. 표·그림·차트나 서로 다른 공지 원문을 요약·부분 절단하거나 오래됐다는 이유로 버리지 않습니다. 그림 ID·파일명·쪽수·원본 링크는 남아 있는 전체 결과에 보존됩니다.

정리 후에도 예산을 넘으면 현재 도구 기록과 질문을 별도 보호 공간으로 예약하고, 이전 대화만 기존 Codmes 공통 엔진으로 다시 압축합니다. 현재 질문·도구 원문은 요약 모델의 입력에 포함하지 않습니다. 모든 고유 근거와 질문이 한도보다 큰 경우에는 413으로 명시적으로 중단합니다. 무제한 원문을 손실 없이 작은 맥락에 넣는 기능은 아닙니다.

Responses의 현재 기록에 reasoning·compaction·암호화 상태가 있으면 해당 활성 기록은 변경하지 않습니다. 이 경로도 질문 보호·예산 검증·과거 대화 재압축은 적용하지만, 추론 상태와 묶인 도구 왕복을 직접 제거하지 않습니다. 일반 Chat Completions와 추론 항목이 없는 Responses에는 위 정리를 적용합니다. 예산 계산에는 assistant 도구 호출 인자도 포함하며, 불투명한 reasoning/compaction 상태는 직렬화 크기로 보수적으로 예약합니다. 실제 모델 토큰 수라는 보장은 없습니다.

응답 context의 `agent_context` 통계에는 제거된 중복 결과 수, 과거 대화 재압축 수, 추론 기록 보존 여부와 최종 추정 입력 예산이 들어갑니다. 중간 도구 기록은 DB 대화에 저장하지 않으며 사용자 질문과 최종 답변, 기존 과거 대화 체크포인트 저장 방식을 유지합니다.

외부 MCP는 학교 서비스 도구 7개를 공개합니다. KNU PICK 채팅은 학교 도구 6개,
내장 문서 도구 5개, 대화 기록 도구 2개로 시작합니다. 외부 호스트의 내장 문서
도구는 인증된 `POST /api/document-data/{read,pages,image,crop,spreadsheet}`를
통해 같은 문서 서비스에 연결합니다. 상담 제출은 외부 MCP에 제공됩니다.

교과과정 파서/캐시 버전6부터 공지 첨부와 동일한 `extractors.attachments.extract_pdf_bytes`를 사용한다. VLM ON은 공통 페이지 분석·그림 저장, OFF는 공통 ODL/내장 텍스트 경로이며 모두 `<page number="N">` HTML로 보존한다. 신뢰 가능한 내장 텍스트는 공통 추출 메타데이터로 함께 제공해 적용 입학연도의 근거로 사용한다. 생성된 `<description>`은 연도 판별 근거에서 제외한다. 교육과정 전용 처리는 공통 결과의 적용 입학연도·표 조회 표현 생성뿐이다. 공지용 LLM 메타데이터 정제와 임베딩은 계속 생략하며, 관리자 승인·SQL 조회는 유지한다.

캐시는 PDF 해시뿐 아니라 공통 추출 정책·VLM 활성 여부·모델 설정을 비교하며, 참조한 그림 파일이 없어도 다시 추출한다. 불완전한 페이지 분석이나 페이지 수·번호 불일치는 저장 전에 실패시켜 기존 스냅샷을 교체하지 않는다. 연도 미확인·충돌 결과는 검토 대상으로 보존한다. 기존 저장 문서는 자동 변경하지 않으며, 서버 재시작 후 재수집하면 새 형식이 적용된다.

교과과정 PDF는 파서/캐시 버전3부터 세 표현을 분리한다. `content`와 `extra.curriculum.markdown`은 원문 페이지이며 표·주석을 유지한다. `extra.curriculum.table_representations`에는 각 표의 원문 HTML, 행별 `헤더: 값` 검색 표현, 원래 셀 구조를 별도로 저장한다. 셀 구조는 고유 cell_id·원문 text·행/열·rowspan/colspan을 보존하고, 펼친 위치에는 값 복사 대신 원래 셀 ID를 연결한다. 위치 기준은 `extracted_table_grid`이며 PDF 화면 bbox를 추측해서 만들지 않는다.

교과과정 조회 인자 `representation`은 `source`(기본 원문), `search`(표 검색용 텍스트), `cells`(원래 셀 구조)를 선택한다. 입학연도 SQL 선택과 페이지 단위 예산 처리는 유지하며, 반환 페이지의 `tables`에는 표 ID·행/열 수·계산 상태 요약을 담는다. 계산용 데이터 전체는 기본 답변 입력에 추가하지 않는다. 각 표현이 예산을 넘으면 페이지를 자르지 않고 기존 page_exceeds_budget로 필요한 길이를 알린다. cells 출력에는 저장된 검색 텍스트와 펼친 참조 배열을 다시 포함하지 않는다. 기존 도구 이름은 유지한다.

검색 표현에는 문맥을 위해 병합 값이 반복될 수 있으므로 숫자 합산에 사용하지 않는다. 내부 `calculate_cells`는 명시된 원래 셀 ID를 중복 제거하고 Decimal로 계산한다. `3(4)`·`37(36)` 같은 표기는 그대로 보존하며 수치로 해석하지 않는다. OCR/미확인 출처와 중첩 표는 자동 계산을 허용하지 않는다. 이 변경은 계산용 구조 보존 및 내부 계산 검증이며, 새로운 범용 PDF 집계 MCP 도구를 추가한 것은 아니다. `structurally_valid`는 추출된 표 구조의 상태이고 원문 의미·표 인식 정확성을 보증하는 인증은 아니다.

교과과정의 벡터 임베딩은 다시 활성화하지 않는다. search는 재사용할 검색 표현을 저장·조회하는 옵션이고 기본 입학연도 조회는 여전히 SQL이다. 기존 적재 자료의 source 조회는 유지되며 search/cells는 재수집이 필요하다. DB 스키마 변경은 없다.

파서/캐시 버전4부터 학과의 PDF 목록을 먼저 수집·파싱한 뒤 같은 개정 그룹에서 적용 범위를 다시 계산한다. PDF 내부의 입학자·입학생·신입생·학번 적용 문구가 우선이며, `26-29 입학자 적용`처럼 축약된 연도는 문서 목록의 명시된4자리 연도를 세기 근거로만 사용한다. `2026 교육과정표`라는 표시명만으로 입학연도를 지정하지 않는다. 표시명에 입학자·신입생·편입생 대상이 명시된 경우만 본문 미확인 시 보조 근거로 사용한다.

문서에서 적용 범위가 하나만 확인되면 해당 문서의 나머지 페이지에 연결한다. 여러 범위가 있으면 페이지 명시값을 우선하고, 이어지는 페이지는 앞의 적용 문구를 상속한다. `range_source`, `range_inheritance`, `range_anchor_page`를 보존한다. 같은 그룹의 다음 개정 시작이 확인되면 `부터`만 종료 범위를 닫고 `range_end_evidence`에 다음 문서 URL·쪽수·적용 문구를 기록한다. 명시된 종료 연도는 덮어쓰지 않는다. 파일별 파싱 캐시는 원시 결과만 보관하므로 다른 PDF가 갱신돼도 전체 범위를 다시 계산한다.

문서 표시명에 편입생용이라고 명시된 자료는 일반 교육과정과 개정 그룹을 분리한다. 개별 문서 설정 `revision_group`으로 다른 과정도 분리할 수 있고, 대학원·야간·복수전공·부전공 표시가 있는 목록은 별도 그룹이다. 교과과정 인자 `admission_type=freshman`(기본) 또는 `transfer`로 선택하며 편입 자료의 연도는 자료에 명시된 학번/입학연도 기준이다. 학생 프로필만으로 편입 여부를 추정하지 않는다. 소프트웨어학과/소프트웨어공학과 명칭은 같은 설정 자료의 SQL 조회에 연결한다.

겹치는 명시 범위는 삭제·임의 축소하지 않고 `range_conflicts`에 정확한 겹침 연도를 보존한다. 해당 연도 조회는 확정 후보에서 제외하고 `review_candidates`를 반환한다. 확정 페이지가 없으면 `requires_review`, 일부 확정 페이지가 있으면 `partial_with_review`; 단순 빈 결과와 구분한다. 겹치지 않는 연도는 계속 정상 조회한다. 문구 미인식은 `range_status=unknown`, 표시명과 본문의 적용 범위 불일치는 `conflict`다. 기존 운영 DB 자료에 반영하려면 교과과정 재수집이 필요하며 이번 검증은 격리 DB에서 수행했다.

6천자는 텍스트 근거의 기본 예산이며 모델의 전체 컨텍스트 한도가 아닙니다. 시스템·도구 정의·대화·결과를 포함한 입력 예산도 별도로 검증합니다. 실제 페이지 이미지의 base64 전송 문자열은 텍스트 토큰으로 계산하지 않고 이미지당 `KNU_CHAT_IMAGE_TOKEN_RESERVE`(기본 16384)의 시각 입력 예약량을 더합니다. 이는 모델별 정확한 시각 토큰 수가 아닌 조정 가능한 추정치입니다. 원래 이미지 바이트는 모델에 그대로 전달합니다.

이미지 입력이 있는 모델 호출이 읽기 제한시간(180초)을 넘으면 한 번에 한해 이미지 입력을 제외하고 확보된 원문 텍스트로 계속 답변합니다. 해당 답변에는 원본 이미지의 모델 확인이 시간 초과됐음을 표시합니다. 원문·그림 ID는 유지하고, 그 답변 동안 추가 페이지 도구의 텍스트 결과는 사용할 수 있지만 이미지를 다시 모델에 넣지는 않습니다. 텍스트 전용 모델 호출의 오류를 성공으로 처리하지 않습니다.
## 리랭커 (retrieval/rerank.py)

### 제공자 선택

`config.RERANKER_PROVIDER`로 결정:

| 값 | 방식 | 특징 |
|-----|------|------|
| `local` (기본) | BAAI/bge-reranker-v2-m3 CrossEncoder | 로컬, 무료, `sentence-transformers` |
| `jina` | Jina Reranker v3 API | API 키 필요, JINA_API_KEY 환경변수 |

### rerank_scores(query, passages) → List[float]

- local: CrossEncoder.predict() → sigmoid 변환 (0~1)
- jina: urllib POST → relevance_score 매핑 (0~1)
- 둘 다 입력 순서 그대로 점수 리스트 반환 (재정렬은 graph.py에서 수행)

## LMS 동기화 (sync/lms_sync.py)

### Canvas API 연동

| API | 용도 | 동기화 항목 |
|-----|------|-----------|
| `/api/v1/courses` | 수강 과목 목록 | lms_courses 저장 |
| `/api/v1/users/self/favorites/courses` | 즐겨찾기 과목 | users.favorite_courses 갱신 |
| `/api/v1/planner/items` | planner 할 일 | 과제/공지 upsert (source='canvas') |
| `/api/v1/users/self/todo` | todo 항목 | 과제 upsert |
| `/api/v1/announcements` | 강좌별 공지 | lms_tasks upsert (notice type) |
| `/api/v1/courses/{id}/modules` | 강의 모듈 | 미시청 attendance_item upsert (lecture type) |

### LearningX 동기화

- Canvas Access Token으로 LearningX 세션 쿠키(xn_api_token) 백그라운드 갱신
- `_get_learningx_modules()`: LearningX API로 미시청 동영상 강의 조회
- content_type='attendance_item' + 미완료 항목만 저장
- content_data의 content_type이 mp4/movie/readystream인 경우만 저장

### 세션 관리

- Playwright storage_state에 쿠키 저장 (.secrets/lms_storage_state.json)
- Canvas Access Token 자동 발급 (lms_login.py에서 profile/settings 페이지 진입)
- 토큰 파일 (.secrets/lms_canvas_token.txt)

## KNUIS 포털 동기화 (sync/knuis_sync.py)

Android 앱은 학교 로그인과 포털·LMS 수집을 휴대폰 WebView에서 처리한다.
`POST /api/auth/device-login`은 `student_id`, `lms_cookie`를 받아 고정된 학교 LMS의
`/api/v1/users/self/profile`을 HTTPS로 조회한다. 학교가 반환한 계정 식별자가 일치해야
취소 가능한 KNU 앱 토큰을 발급한다. 서버 브라우저를 실행하거나 수집 작업을 예약하지
않으며 비밀번호를 받지 않는다. 세션 증명은 이 요청에서만 사용하고 저장하지 않는다.
리다이렉트를 따라가지 않으며 클라이언트 지정 주소로 학교 쿠키를 보내지 않는다.
웹·Codmes의 기존 `/auth/portal-login` 서버 로그인·수집 경로는 유지한다.

Android의 `SchoolSyncBrowser`는 앱 화면 뒤의 WebView에서 동일한 메뉴의 Webcrea 데이터셋을
읽는다. 수집 결과를 Keystore로 암호화하여 휴대폰에 먼저 저장하고
`PUT /api/me/portal/device-data`로 서버에 반영한다. 이 API는 로그인 토큰의 학번과
본문 `student_id`의 일치를 확인하며, 이미 존재하는 학생만 UPDATE한다. 학생이 삭제된
경우 401을 반환하고 레코드를 재생성하지 않는다. 본문에는 기본 학적정보, 시간표,
성적 표, 졸업학점, `synced_at`, `warnings`와 선택적 `lms`만 허용하며 비밀번호·쿠키는 받지 않는다.
`lms`는 과목, 정규화된 할 일, 관심 강의 및 기기 목록에서 숨긴 항목의 키를 담는다.
학생 행 잠금 안에서 학사정보와 LMS를 함께 반영한다. 기기의 임시 task ID는 DB 행 선택에
사용하지 않고 학교 원본 `external_id`로 upsert하여 기존 서버 ID를 보존한다. LMS 수집이
실패했을 때는 해당 필드를 생략해 이전 서버·기기 자료를 유지한다.
표의 행·열 수, 셀 길이, 학교 페이지 주소와 전체 저장 크기를 제한한다. 학번은 서버가
인증하지만 업로드한 학사 값 자체를 서버가 다시 수집하여 검증하는 API는 아니다.

휴대폰 업로드가 실패하면 로컬 저장본을 유지하고 이후 새로고침·앱 복귀 시 재시도한다.
로그아웃·서버 변경·인증 만료는 해당 기기의 로컬 학사 저장본을 지운다. 아래의
Playwright 절차는 웹·Codmes 및 명시적인 서버 동기화 요청에 해당한다.

### 로그인

- Playwright headless chromium으로 portal.kongju.ac.kr 로그인
- 통합정보시스템 버튼 클릭 → 새 탭 진입
- LeftFrame의 `fn_runFileMDI()` 직접 호출로 메뉴 진입 (DOM 트리 탐색 우회)

### 데이터 파싱 방식

**Webcrea arrData 직접 읽기** (DOM 파싱 대신):
DOM 대신 JavaScript `Webcrea.GetObjectById(gid).arrData`에서 컬럼지향 데이터 직접 추출. 가상화로 인한 행 누락 없이 전체 행 획득 가능.

### 수집 데이터

| 메뉴 | menuId | 테이블 | 저장 필드 |
|------|--------|--------|----------|
| 나의 학적자료 | 1000000033 | F_SRCH arrData | `users.name`, `major`, `year` |
| 시간표 | 1000000062 | G1 arrData | `users.timetable` JSONB |
| 나의 성적분포 | 1000000103 | G1 + F1 arrData | `users.grade_distribution_json` JSONB |
| 누적성적조회 | 1000000102 | G1/G2/G3 arrData | `users.cumulative_grades_json` JSONB |
| 졸업사전예고 | 1000000111 | G4 arrData | `users.graduation_credits` JSONB |

### 동기화 실행 (통합)

```
포털 로그인
→ [3/8] 시간표 파싱
→ [4/8] 나의 성적분포 파싱
→ [5/8] 누적성적조회 파싱 (전체 학기 강제 선택)
→ [6/8] 졸업사전예고 파싱
→ [7/8] DB 일괄 저장 (upsert_user)
```

## 문서 정리 정책

`pipelines/ingest.py`는 더 이상 DB를 전체 초기화하지 않습니다.

실행 시:
1. `init_db()`로 스키마를 비파괴 준비
2. 현재 게시판의 고정 공지 URL 수집
3. `is_pinned` 동기화
4. 한국 날짜 기준으로 게시일(없으면 수집일)이 6개월보다 오래된 공지를 과거 공지로 보관
5. `crawl_url_state`에 정규화 URL별 `discovered/completed/failed` 상태 저장
6. 완료된 과거 URL은 상세 크롤링/OCR 생략
7. 신규·실패 URL을 상세 처리하고 중단된 작업은 체크포인트부터 재개
8. 추출 버전만으로 완료 URL을 재처리하지 않음. 업데이트 내용상 재추출이
   필요하면 저장 데이터를 삭제한 뒤 다시 수집

전체 크롤링은 현재 페이지가 모두 기존 URL이어도 종료하지 않고 실제
마지막 목록 페이지까지 계속한다. 부분 크롤링으로 3~20페이지를
먼저 처리했더라도, 뒤의 전체 크롤링은 21페이지 이후까지 URL을 계속
확인한다. 페이지 번호는 중복 판단에 사용하지 않는다.

고정 공지는 6개월이 지나도 현재 공지로 유지된다. 과거 공지로 분류된 문서의
원문·첨부·임베딩은 계속 보존한다.

모바일 공지 목록의 `GET /api/notices`는 `notice_scope=all|common|department`,
반복 인자 `departments`·`categories`, `q`(제목·요약·본문 검색),
`status=any|open|upcoming|closed`, `time_scope=current|historical|all`,
게시 기간 `date_from`·`date_to`를 지원한다. 행 내부의 선택은 OR, 행 사이는 AND다.
모바일 필터의 `open`은 ‘진행 중’이며, 접수 중인 공지와 진행 중인 다른 일정을 함께 조회한다.
`sort=default|posted_desc|posted_asc|collected_desc|collected_asc`에 맞춰 커서도 같은
순서로 이동한다. 앱의 기본순(`default`)은 마감 공지를 뒤쪽에 두고 그룹마다
게시일 최신순으로 정렬한다. 검색 조건이나 정렬을 바꾸면 커서를 초기화한다.
`GET /api/notices/filter-options`는 지원 카테고리와 실제 설치된 수집 소스의
학과 목록을 반환한다. 모바일은 `personalized=true`를 함께 보내며, 학과를
별도로 선택하지 않으면 로그인 학생의 학과를 사용한다. `전체`는 공통+선택 학과,
`학과`는 선택 학과만 반환한다. 연결된 학과가 없을 때 다른 모든 학과로
범위를 넓히지 않는다. 기존 클라이언트가 `notice_scope`를 생략하면 기존의
내 학과+공통 자동 범위를 유지한다.

Server Manager의 데이터 화면은 `GET /api/admin/notices`의 공지 소스,
카테고리, 시작일~종료일 날짜 범위, 현재/과거 상태, 추출 버전 조건을
조합해 저장 결과를 조회한다. `crawl_enabled=false`이면 예약 수집만
건너뛰며 수동 수집과 API 서버는 계속 동작한다.

`GET /api/admin/tools`는 FastMCP에 현재 등록된 도구의 이름, 그룹, 설명,
입력 JSON Schema, 활성 상태와 MCP 안전 annotation을 그대로 반환한다. Manager가
표시용 목록을 별도로 관리하지 않으므로 MCP 도구 추가·삭제가 이 응답에 자동 반영된다.

## 첨부파일 처리

| 형식 | 처리 |
| --- | --- |
| 본문 이미지 | HTML DOM 순서로 `[본문 그림 N]` 위치·앞뒤 문맥을 보존하고 VLM OCR·설명·독립 청크·`inline_image` asset 저장 |
| 이미지 첨부 | 전체 이미지와 주변 문맥을 VLM에 전달해 Markdown 전사·그림 설명을 원래 순서에 저장 |
| PDF | 디지털 원문·표는 직접 추출, 스캔은 MinerU Pro. 그림만 별도 VLM 분석. 실제 페이지 번호 보존 |
| DOC / DOCX | 공통 LibreOffice UNO 엔진으로 원문·병합 표·내장 그림·차트 추출, 렌더링 PDF의 페이지 수 보존 |
| HWP / HWPX | `rhwp` 단일 Rust 코어로 문단·중첩 표·그룹 그림·차트를 읽고 원문 텍스트 교차 검증, 계산 페이지 출처 보존 |
| PPT / PPTX | 공통 LibreOffice UNO 엔진으로 텍스트·병합 표·그림·차트·연결선 추출, 슬라이드·도형 경로·좌표 보존 |
| XLS / XLSX | 공통 LibreOffice UNO 엔진으로 셀·병합·그림·차트 추출, 원본 셀 타입·저장 수식 캐시 감사. SQL 조회도 같은 엔진 사용 |
| ZIP | 내부의 지원 문서·이미지를 각각 같은 추출 경로로 처리 |
| 기타 | 안내문 저장 |

Office 여섯 형식은 `office_engine`의 LibreOffice UNO 코어를 사용한다. 이 코어의 기준 소스는 Codmes `packages/office-engine`이고 `source-manifest.json`에 동기화된 파일 해시를 기록한다. POI와 형식별 중복 운영 추출기는 제거했다. 원본·구조 JSON·평문/HTML·그림·렌더링 PDF를 같은 번들에서 보존한다. 읽기 HTML은 `<ocr>`, `<table>`, `<figure>`로 구성하며 그림만 VLM에 전달한다. HTML 변환에는 LLM 호출이 없다.

PPT는 슬라이드 번호와 도형 경로·좌표, Writer는 문단 순서 및 LibreOffice 렌더링 기준 페이지 수, Excel은 시트·셀을 출처로 남긴다. 그림 위 텍스트가 겹치면 실제 렌더링의 합성 영역을 사용한다. 내장 Excel 차트는 저장된 활성 시트만 선택한다. MS Graph/BIFF 차트 원시 수치·오차 막대·추세선은 엔진 내부의 원본 레코드 호환 해석으로 보존한다. 표·차트는 청크에서도 전체 개체를 유지한다.

원본을 보존하고 매크로 및 외부 링크 업데이트를 금지한다. Excel 읽기 결과는 원본의 저장 수식 캐시를 사용하며 캐시 누락은 오류로 표시한다. 작성·편집 저장에서는 LibreOffice가 수식을 재계산한다. 변환만으로 모든 Office 기능의 무손실 보존을 보장하지는 않는다.

Manager의 **문서 화면 분석 → 문서 분석 사용**은 `document_analysis.enabled`를 켠다.
그림 후보는 레이아웃 모델로 검출한다. `document_analysis.mode`는 `full_page`이고
실제 VLM 제공자·모델·주소는 `vlm` 설정을 따른다. OFF/미선택이면 이미지·스캔은 원본 보존 및
보류 상태이고 신뢰 가능한 디지털 텍스트는 기존 직접 추출 경로로 읽을 수 있다.

페이지 VLM 버전 10(`notice-v37`)은 레이아웃 검출 → 페이지 전체 VLM JSON 정제·검출 영역별 include/exclude → 서버 자르기·저장을 사용한다. 응답 스키마는 `complete`, `blank`, 순서가 있는 `blocks`와 `region_actions`다. 각 블록은 `{type: text|figure, region_id, text, description}`이며 후보 ID와 포함 결정을 교차 검증한다. 특정 자료·로봇 등에 맞춘 예시는 넣지 않는다.

서버가 본문과 그림 안 실제 전사를 `<ocr>`, 생성한 설명을 `<description>`, 선택된 그림을 `<figure id="N" data-image-sha256="...">`, 표를 `<table>`로 변환한다. 그림 파일·페이지·좌표 연결은 별도 자산 메타데이터에도 보관한다. HTML 변환에 추가 VLM 호출은 없다. Markdown 표와 HTML 표를 지원하고 불필요한 표 속성은 서버가 제거한다. JSON/영역 연결이나 복구 불가능한 구조 오류만 한 번 수정 요청한다. 도식의 OCR와 설명 품질, 장식 그림 제외 정확도가 이 변환만으로 보장되지는 않는다.

원문 HTML과 문자 오프셋은 저장·편집용으로 보존한다. 임베딩에는 태그·속성·이미지 참조 없이 가시 텍스트를 전달한다. 표는 원문 헤더·병합 관계를 보존한 행별 텍스트로 투영한다. 표와 같은 청크에 있는 OCR·그림 설명도 별도 검색 입력으로 남긴다. 생성 설명은 `origin=generated`로 유지하여 공지 메타데이터 정제에서는 제외하고, 그림 안 실제 전사는 원문으로 유지한다. 원본 PDF·물리 페이지와 PPT 슬라이드 번호는 서버가 부여한다. VLM OFF의 신뢰 가능한 원문 추출과 Excel/HWP 원문 구조 파서는 유지한다. 기존 저장 공지를 자동 재작성하지 않고 새 수집·명시적 재정제·재색인부터 적용한다.

`notice-v39` / page_vlm v11부터 PDF·Office 문서 페이지에서 실제 검출 후보가 없으면 JSON Schema가 text 블록만 허용한다. 후보가 없는 상태에서 VLM이 임의의 그림 ID를 생성하거나 표를 그림 블록으로 우회시키지 못하게 한다. 독립 첨부 이미지의 전체 화면 그림 처리는 유지한다. 표는 내용·rowspan/colspan만 담는 HTML로 요청하고 장식 스타일은 생성하지 않는다. Ollama 전송 진단에는 첫 이벤트·첫/마지막 내용 시각·빈 응답 이벤트 수를 남기며, 15초 이상 128회 연속 빈 decoded token이 발생하면 `empty_token_loop`로 취소한다. 이 경우 불완전한 본문은 저장하지 않고 페이지를 실패로 남긴다. 페이지별 240초 제한은 유지한다.

`notice-v38`부터 VLM OFF의 디지털 PDF도 같은 HTML 저장 계약을 사용한다. ODL은 `markdown_with_html=True`로 표의 rowspan/colspan을 보존하고, 본문·표는 공통 변환기, 페이지는 공통 `<page number="N">` 직렬화기를 거친다. `<ocr>`는 기존 호환 원문 태그이며 OCR 수행 여부를 뜻하지 않는다. 실제 출처는 `extraction_engine=opendataloader_pdf|pymupdf_native`와 블록의 `extraction_method`에 남는다. 생성 설명·그림 파일은 OFF 경로에서 만들지 않는다. ODL 실패 또는 페이지 매핑 실패로 PyMuPDF 글자 추출을 사용한 경우에도 HTML 구조는 같으며, `native_pdf_analysis`와 `document`에 `table_structure_status=unavailable` 및 warnings를 기록한다. 원래 페이지 번호는 유지하고 임베딩에는 저장 태그를 제외한 텍스트만 사용한다. 스캔 PDF의 OFF 보류 정책은 유지한다.

표·그림 묶음은 청크 크기를 넘어도 내부에서 분할하지 않는다. 서로 다른 페이지의 객체를
의미만으로 자동 합치지 않는다. 공지 요약·일정·대상 추출은 이후 별도 정제 단계에서 수행한다.

`VLM_MAX_OUTPUT_TOKENS` 기본값은 8,192, `VLM_CONTEXT_WINDOW_TOKENS` 기본값은 16,384다.
한도·반복·시간 초과와 JSON Schema·안전한 표 검증 실패는 실패로 기록하고 중간 생성 내용은 인덱싱하지 않는다.
빈 픽셀은 `[빈 페이지]`로 기록한다. 거의 빈 화면의 가장자리 표시가 있으면 생성하지 않고
원본 확인 대상으로 보존한다. 정상 종료·형식 검사는 글자 및 연결 관계의 정확성을 증명하지 않는다.

PDF는 전체 문서를 한꺼번에 이미지화하지 않고 페이지별로 처리한다. 완료 페이지 체크포인트는
원본·화면·참고 원문·프롬프트 버전·모델 설정이 같을 때만 재사용한다. 벤치마크는 `use_cache=False`다.
기존 `document_regions`와 `/api/admin/settings/document-model` 및 `/api/document-vl/v1`은
비교 도구용 이전 인식 API이며 기본 수집 경로에서 호출하지 않는다.

검색된 `related_images`만 현재 질문의 선택 가능한 그림 근거가 된다.
LLM은 `[그림:asset_id]`로 필요한 그림만 선택하고 서버가 실제 자산 URL로 치환한다.
알 수 없는 ID와 모델이 직접 만든 이미지 URL은 첨부하지 않는다. 웹·Compose 앱은
`/api/notice-assets/{asset_id}/content` 형태만 이미지로 표시한다. 생성한 사진이 아니라 보존한 원본 영역이다.
대화에는 이 참조를 저장하므로 다른 기기에서도 같은 그림을 표시한다. 공지가 삭제되면 그림도
없어질 수 있으며 대화별 이미지 복사·영구 보관은 아직 하지 않는다.

과거 분석 결과는 추출 버전 변경만으로 자동 변경하지 않는다. 재추출이 필요하면
저장 데이터를 삭제한 뒤 다시 수집한다. 호환 여부는 업데이트의 저장 형식·필수 필드 변경에 따라 판단한다.

영구 자산은 PostgreSQL로 통일했다. 원본 첨부/사진/추출 문서의 바이트는
`content_asset_blob`, 재검토 자료는 `extraction_review_asset`, 재개 자료는 `crawl_asset_blob`에
크기·SHA-256과 함께 저장한다. `assets/working-cache/` 및 `assets/checkpoint-cache/`는
작업 공간이며, 최종 저장이 끝난 공지의 소유 폴더만 지운다. 옛 파일은 백업 후 DB로 옮기되 삭제하지 않는다.
같은 내용의 재수집은 자산 ID를 유지한다. 학생 이미지 API와 Manager의 base64 미리보기 API는
주소/응답 형식을 유지하면서 DB 바이너리를 읽는다. 활성 콘텐츠인 SVG/HTML은 이미지로 제공하지 않는다.

`tools.notice_transfer`의 v3 백업은 공지 DB 덤프와 manifest만 포함한다. 동일 DB 스냅샷으로
건수와 바이너리를 내보내며 복원 시 크기·SHA-256·건수 검증 실패는 전체 트랜잭션을 취소한다.
v2 파일 백업은 읽을 수 있고 복원과 동시에 DB로 이전한다. 계정/대화는 공지 백업 범위 밖이며 복원 시 유지한다.
실제 DB 검증은 `KNU_ASSET_TEST_DATABASE_URL`로 지정한 별도 `knu_asset_test*` DB에서만 실행한다.

읽기 전용 실물 검증은 `python -m tools.test_document_regions_real --output 새폴더 자료...`와
`--sequence` 옵션으로 실행한다. 출력 폴더에 원본·영역·OCR·그림 설명·연속성 증거와 소요 시간을 저장하며
공지 DB에 쓰지 않는다. `tools.test_figure_answer_real`은 실제 학교 모델의 그림 선택을 검사하되
검색 도구/자산 ID는 격리된 fixture이므로 운영 DB·실계정 검증과 구분한다.

읽기 전용 비교 도구는 `tools/compare_image_analysis.py`이다. 준비된 Python으로
`--image 원본경로 --engine vlm|ocr_table --output 새결과경로`를 지정하고, 두 실행에
동일한 `--filename`·`--context`를 사용한다. 각 엔진은 별도 프로세스로 순차 실행하여
OCR 메모리를 해제한 뒤 VLM을 호출한다. 이 도구는 공지 DB·임베딩을 수정하지 않으며
기존 결과 파일도 덮어쓰지 않는다. VLM은 평소와 같은 연결 설정·출력/시간 제한을 사용한다.

XLSX는 행마다 헤더를 반복하지 않고 `[표 헤더]`, `[행]` 형식으로 저장합니다. 청킹 중 표가 잘리면 `embedding/embed.py`가 현재 시트/헤더를 청크 앞에 보강합니다.

## 환경변수

`.env` 예시:

```bash
# Database
DB_PASSWORD=your_db_password
DB_USER=knu-uic
DB_NAME=knu-uic
DB_HOST=localhost
DB_PORT=5432
DATABASE_URL=postgresql://knu-uic:pass@localhost:5432/knu-uic

# LLM Provider (local / google / openai)
VLM_PROVIDER=local
LLM_MODEL=gemma-4-12b-it-mlx

# Embedding
EMBEDDING_PROVIDER=local
EMBEDDING_MODEL=text-embedding-nomic-embed-text-v1.5
EMBEDDING_DIM=768

# LM Studio（생성 온도는 요청별 코드에서 0으로 적용）
LOCAL_LLM_PORT=1234
LOCAL_LLM_MAX_TOKENS=2048
LOCAL_LLM_TIMEOUT_SECONDS=180

# Retrieval
RERANK_CANDIDATES=50
RERANK_TOP_N=5
SUPPORT_DOC_TOP_N=3
BROAD_RERANK_CANDIDATES=50
BROAD_DOC_TOP_N=12

# Context
LLM_MAX_CONTEXT_WINDOW_TOKENS=32768
LLM_CHARS_PER_TOKEN=1.5
REFINE_FULL_CONTENT_LIMIT=24000
ATTACHMENT_REFINE_FALLBACK_CHARS=16000
ANSWER_CONTEXT_BUDGET_RATIO=0.70        # answerer context budget 비율
VERIFIER_CONTEXT_BUDGET_RATIO=0.20      # verifier context budget 비율
ATTACHMENT_NAME_RESERVE_RATIO=0.13      # support doc 본문 예산 중 첨부파일명 표기 예약 비율
# 참고: ANSWER_CONTEXT_CHAR_BUDGET 같은 고정 char 수치는 config.py에 없음.
#       context budget = CONTEXT_WINDOW_CHARS(=max(4000, LLM_MAX_CONTEXT_WINDOW_TOKENS * LLM_CHARS_PER_TOKEN)) * 비율

# Verifier
ENABLE_VERIFIER=false

# Refine
REFINE_FULL_CONTENT_LIMIT=24000
ATTACHMENT_REFINE_FALLBACK_CHARS=16000

# API Keys
GOOGLE_API_KEY=
GEMINI_API_KEY=
OPENAI_API_KEY=
JINA_API_KEY=

# HWP/HWPX/PDF/DOCX/XLSX/PPTX 내부 그림
DOCUMENT_IMAGE_ANALYSIS_ENABLED=true
DOCUMENT_ASSETS_ROOT=data/assets

# Reranker
# 비워두면 JINA_API_KEY 유무에 따라 local(BGE CrossEncoder)/jina 자동 결정
RERANKER_PROVIDER=
RERANKER_MODEL=BAAI/bge-reranker-v2-m3
RERANKER_MAX_LENGTH=512

# Crawling
MAX_CRAWL_WORKERS=4
CRAWL_HTTP_TIMEOUT_SECONDS=75
CRAWL_HTTP_MAX_ATTEMPTS=3
CRAWL_HTTP_BACKOFF_SECONDS=3
ATTACHMENT_DOWNLOAD_TIMEOUT_SECONDS=180000
ATTACHMENT_DOWNLOAD_RETRY_ATTEMPTS=3
ATTACHMENT_DOWNLOAD_BACKOFF_SECONDS=3
# 청크 크기/중첩 기본값은 280/80이며 Server Manager 임베딩 설정에서 관리한다.

# LangSmith
LANGSMITH_TRACING=false
LANGSMITH_API_KEY=
LANGSMITH_PROJECT=knu-ai-assistant
```

provider 설정:
- `VLM_PROVIDER`: `local`, `google`, `openai` 중 선택
- `EMBEDDING_PROVIDER`: `local`, `google`, `openai` 중 선택
- `RERANKER_PROVIDER`: `local`(BGE CrossEncoder), `jina`(Jina API) 중 선택
- `DOCUMENT_IMAGE_ANALYSIS_ENABLED`: 지원 문서 형식의 내장 그림을 VLM으로 설명·OCR
- `DOCUMENT_ASSETS_ROOT`: 원본 문서, 구조 파일, 내장 그림을 보존할 루트

기존 배포의 `HWP_IMAGE_ANALYSIS_ENABLED`, `HWP_ASSETS_ROOT`는 호환용 fallback으로
계속 읽지만 새 설정 이름은 모든 문서 형식에 공통으로 적용된다.

Docker 환경에서 워커가 호스트의 LM Studio에 접근해야 하면 `http://host.docker.internal:1234/v1`을 사용합니다.

LM Studio에서 Gemma를 사용할 때는 실제 모델도 같은 컨텍스트 크기로 로드합니다.
환경변수는 앱의 입력 예산을 정할 뿐, 이미 로드된 모델의 컨텍스트를 바꾸지는 않습니다.

```bash
lms unload gemma-4-12b-it-mlx
lms load gemma-4-12b-it-mlx \
  --identifier gemma-4-12b-it-mlx \
  --context-length 32768 \
  --parallel 2 \
  --gpu max \
  --ttl 3600 \
  -y
lms ps
```

## 로컬 실행

DB·Redis만 Docker로 띄우고 FastAPI, ARQ 워커, client/web/Vite는 로컬에서 실행하는 방식입니다.

```bash
docker compose up -d db redis

python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
python3 -m playwright install chromium

# FastAPI HTTP API
python3 -m uvicorn api.main:app --port 8000

# 별도 터미널: Redis 잡 처리와 공지 폴링
arq workers.arq_worker.WorkerSettings

# 별도 터미널: client/web/Vite
cd ../../client/web && npm run dev

# LMS 동기화 (Canvas 계정 필요)
python3 -m sync.lms_login --auto           # 세션 저장
python3 -m sync.lms_sync                   # 할 일 동기화

# KNUIS 포털 동기화 (학번/비번 필요)
python3 -m sync.knuis_sync --username 학번 --password-stdin <<< "비밀번호"
```

스캔 PDF OCR을 쓰려면 로컬에도 poppler가 필요합니다. `opendataloader-pdf`에는 Java 11 이상이 필요합니다. HWP/HWPX는 rhwp 단일 Rust 코어로 원본을 직접 읽습니다.

macOS:

```bash
brew install poppler
brew install openjdk@21
```

Homebrew의 `openjdk@21`이 시스템 기본 Java보다 뒤에 잡히는 환경에서는 서버를
실행할 때 `PATH="/opt/homebrew/bin:$PATH"`를 앞에 붙입니다.

로컬 HWP/HWPX 리더를 한 번 빌드합니다(Python 3.12+, Rust 1.93.1).
Manager의 `npm run setup:dev`는 이 빌드를 자동으로 수행합니다. 실행 시 Rust는 필요 없습니다.

```bash
python third_party/rhwp/prepare.py
```

HWP/HWPX의 문단·표·그룹 그림은 원문 위치 순서로 저장하며, 청크 source spans에
구역·호스트 문단·문자 범위·셀/컨트롤/그룹 경로를 유지합니다. 페이지 번호는
`page_basis=rhwp_layout`, `pagination_status=computed_unverified`로 구분합니다.
중첩 블록은 호스트 문단의 계산된 페이지 범위를 상속하며, 검증된 셀별 절대 쪽수로
취급하지 않습니다. `documents_get_pages`는 HWP/HWPX 계산 페이지의 텍스트를
조회하며 페이지 이미지나 PDF 변환본은 생성하지 않습니다.

## Docker 실행

기본 Compose는 로컬 의존 서비스(DB·Redis)만 실행합니다.

```bash
docker compose up -d db redis
```

제품 컨테이너 구성은 별도의 프로덕션 Compose를 사용합니다. API는 `Dockerfile.api`, 워커는 `Dockerfile`, 웹은 `client/web/`의 Caddy 이미지를 사용합니다.

```bash
docker compose -f docker-compose.prod.yml up --build
```


### 게시판 크롤링 안정성 정책

`BoardNoticeCrawler`는 상세 페이지 HTML을 retry 가능한 HTTP 요청으로 한 번만
가져와 제목·날짜·본문·첨부 링크·본문 이미지 주소를 파싱한다. 일반 공지와 일반
첨부 다운로드와 HWP 처리에는 Chromium을 사용하지 않는다. 구조 파서가 없는
일부 레거시 첨부 미리보기에만 Chromium을 lazy 실행하며, 한 크롤링 실행 안에서는
같은 browser/context를 재사용한다.

HWP/HWPX는 rhwp Rust 코어 한 개로 원본을 직접 읽는다. syhwp와 HWP→HWPX
변환 검사기를 제거했다. HWP의 BodyText 레코드, HWPX의 XML 원문 텍스트를 가볍게
비교하며 토큰 일치도가 0.94 미만이거나 표 좌표가 잘못되면 검토 대상으로 표시한다.
이는 원문 전체의 의미적 정확도나 페이지 번호 정확도를 보증하는 수치가 아니다.

2024 국립공주대학교 요람 실물 테스트에서 표 1,501개·표 셀 43,491개·그림 참조
306개(그룹 내부 163개)·BinData 129개를 읽었다. 원본 BodyText 텍스트와 토큰 F1은
0.9999374였다. 그림 참조 번호는 DocInfo 레코드 순번이며 BINxxxx 저장 번호와
구분하여 연결한다. 이 구분을 수정한 결과에는 벡터 그림이 17곳 있었다.
내용이 같은 AI 파일 4개가 15곳에 반복되고, WMF 파일 1개가 2곳에 반복된다.
그림 306곳 중 바이너리가 없는 참조는 없다. 원본 그림·위치와 본문·표는 보존한다.
사용자 결정에 따라 HWP/HWPX의 벡터 그림(WMF/EMF/SVG 및 PostScript 기반 AI/EPS)은
렌더링·OCR·VLM 분석을 생략한다. 원본 바이너리와 등장 순서는 보존하고,
analysis.status=skipped, skipReason=vector_analysis_disabled로 기록한다.
의도적 생략은 imageReviewCount에 포함하지 않고 vectorSkippedReferenceCount로 집계한다.
일반 래스터 이미지 분석과 누락/외부 참조/알 수 없는 형식의 검토 표시는 유지한다.

편집 가능한 차트는 원문 위치에 `<차트 원문: ...>`으로 저장한다.
사용자 결정에 따라 차트는 LLM 설명을 생성하지 않고 직접 읽은 제목·항목·계열·값만
extracted SourceBlock으로 저장한다. HWP OLE의 OOXMLChartContents 및 HWPX Chart XML은
원본 XML의 항목 인덱스와 숫자 문자열을 읽으며 빈 항목을 0으로 채우지 않는다.
구형 OLE 차트 중 VtChart v6 / VtDataGrid v1의 단일 레이블 행·열 데이터는
네이티브 연결 코드가 타입·셀 수·행열 수·문자 인코딩을 확인하고 직접 읽는다.
원문 데이터 표의 행·열·셀 값과 Contents 스트림의 수치 바이트 위치를 저장한다.
시각적인 축/계열 방향·제목·차트 종류는 이 데이터 표에서 추측하지 않는다.
음수·0·소수·빈 셀을 구분하며, 다른 버전·참조 방식·미지원 구조는 추출 미완료로 남긴다.
검색 본문에 넣는 차트 수치는 upstream의 문자열/숫자 패턴 추정 파서를 사용하지 않는다.
원본 변환·LLM 호출은 없다.
원문을 읽지 못한 차트도 존재와 위치를 남기고 원문 추출 미완료로 표시한다.
정체를 확인하지 못한 OLE는 차트로 추측하지 않고 삽입개체로 표시한다.
표 셀·그룹 내부 차트도 같은 순서를 유지하며 차트 원문/페이지 출처를 청크에 전달한다.

notice-v12는 차트의 수치와 의미 정보의 추출 상태를 구분한다.
OOXML의 제목(rich text/문자열 캐시), 축 ID·위치·제목, 숫자 표시 형식·표시 단위,
범례의 유무·위치·숨김 인덱스와 계열 이름을 원문에서 읽는다.
표시 단위로 원문 수치를 임의 환산하지 않으며, 산점도 X/Y 값은 항목 인덱스로 연결한다.
축 XML 순서나 행/열 레이블로 X/Y·계열 방향을 추측하지 않는다.
원문 XML에 필드가 없는 경우(not_present)와 읽지 못한 경우(unavailable)를 구분한다.
metadataStatus가 partial/unavailable이면 제목·축·단위·범례의 미확인 상태와
`차트 의미 정보 추출 미완료` 안내를 검색 본문에도 남긴다.
title/axis heading의 존재 여부만 확인하여 contextStatus를 기록하며,
heading_present_unverified는 의미 검증 성공이 아니다. 제목·축 제목의 부재가 확인되고
metadataStatus가 parsed이면 heading_not_present로 기록하며 제목 부재를 추출 실패로 분류하지 않는다.
원문 메타데이터를 읽지 못한 상태에서 제목·축 제목도 없으면 requires_context로 기록하고
주변 본문·캡션을 보더라도 자동으로 해소하지 않는다.
품질은 chartDataReviewCount / chartMetadataReviewCount / chartContextReviewCount를
구분하고 chartReviewCount는 이들 대상의 합집합이다. 수치만 읽힌 차트는 accepted가 아니다.

notice-v14부터 OOXML 차트 종류는 원본 요소 이름(bar3DChart, pieChart 등)을 그대로 저장한다.
chartGroups에는 각 차트 그룹의 원본 이름·namespace·속성 및 계열 데이터 외 하위 설정을
순서대로 보존한다. barDir/grouping뿐 아니라 알 수 없는 설정도 이름·값을 변경하지 않는다.
추출 본문에도 원본 종류 및 설정 경로·속성을 출력하며 한국어 종류 풀이를 붙이지 않는다.
복합 차트의 그룹 순서와 각 계열의 원본 종류를 유지하고, rhwp 모델의 enum 값은 XML 원문이
아닌 `파서 값`으로 구분한다. 종류를 인식하지 못했다는 이유로 원본 이름을 unknown으로 치환하지 않는다.
제목/축 제목 요소가 서식만 담고 있거나 값이 비어 있으면 not_present로 처리한다.
참조 수식 등 텍스트 근거가 있는데 값을 읽지 못한 경우는 unavailable로 유지한다.
제목 not_present는 `제목: 없음`으로 출력하며 단독으로 검토 사유가 되지 않는다.

notice-v15는 원본 차트 메타데이터와 검색·LLM용 본문을 분리한다.
chartGroups의 전체 원본 설정, axes의 ID·위치·숫자 표시 형식, 범례 설정과 series의
축 ID는 document.json 및 원본 바이너리에 보존한다. 본문에는 제목·축 제목·계열·수치와
barDir/grouping/scatterStyle/sizeRep를 원문 코드 그대로 출력한다. 색상·범례 위치·내부 ID,
General 형식 및 그 밖의 원본 설정은 본문에 반복하지 않는다. 실제 숫자 형식(0%, 0"명" 등)과
표시 단위는 본문에 유지하며 수치를 환산하지 않는다. General을 측정 단위로 간주하지 않는다.
복합 차트는 그룹 번호와 축 참조(축 1, 축 2 등)로 각 계열의 연결 관계를 보존하고,
축 정의가 없으면 연결 미확인으로 표시한다. X/Y 좌표와 축의 위치가 원문에서 확인된 경우
X축/Y축으로 표시하고, 같은 역할의 축이 여러 개면 번호로 구분한다.
완전하게 읽힌 X/Y 데이터에서 모든 계열의 항목 인덱스·X 좌표·축 연결·그룹이 일치하면
공통 X 열을 가진 표로 출력한다. 계열 순서가 달라도 인덱스로 대응시키고, 좌표/축/그룹이 다르거나
누락·부분 추출이면 계열별 원문 좌표를 유지한다. 원문 항목 인덱스는 메타데이터에 보존한다.
차트 전체와 주변 원문 연결은 공통 청크 분할기에서 하나의 묶음으로 유지한다.

notice-v16은 원문에 축이 없는 것이 확인된 경우(not_present) 축 부재 문구를 출력하지 않는다.
원형차트 등 축 없는 원문도 정상 데이터로 다룬다. 제목·축 제목이 없다는 이유만으로
주변 문맥 확인 경고를 붙이지 않으며, 인접 원문·캡션의 출처 연결은 유지한다.
실제로 축 정보를 읽지 못한 경우와 메타데이터 부분 추출에 대한 미확인 안내는 유지한다.

notice-v17은 축을 XML 순서에 따른 `축 1·축 2` 대신 원본 종류 코드(catAx, valAx,
dateAx, serAx)로 표시한다. 같은 종류가 여러 개면 valAx1/valAx2처럼 구분하여
복합 차트의 계열 연결을 유지한다. X/Y 수치와 valAx 위치가 확인되면 기존의 X축/Y축
참조에 원본 valAx 코드를 함께 표시한다. 차트 종류만 보고 수평·수직·방사형 역할을 추측하지 않는다.
축 제목 not_present는 본문에서 생략하며, 실제 제목·숫자 형식·표시 단위와 unavailable 안내는 유지한다.

notice-v18은 계열 데이터를 category/value 두 열로 제한하지 않는다.
series.dataFields에 원본 필드 이름·경로·참조 수식·캐시 개수·숫자 형식·항목 인덱스와
원본 문자열을 보존한다. numRef/numLit/strRef/strLit/multiLvlStrRef 구조를 공통으로 읽어
xVal/yVal/bubbleSize 및 같은 데이터 구조를 가진 추가 필드를 유지한다.
다단계 항목 캐시는 각 level과 sparse index를 따로 보존하며 빈 항목을 채우거나
상위 항목을 반복·추정하지 않는다. 그룹의 데이터와 errBars/plus 같은 보조 경로도 보존한다.
LLM 본문은 계열별 index와 필드 열을 가진 표로 저장하며, cat → catAx(원본 제목),
val → valAx(원본 제목)처럼 확인된 축 연결을 표시한다. 원형차트 등 축 참조가 없는 경우는
필드 이름만 표시한다. X/Y는 유일한 valAx 위치가 확인될 때만 연결하며 축 순서로 판단하지 않는다.
serAx가 있으면 계열 이름과의 연결을 저장하고, 3D 종류만 보고 Z값을 만들지 않는다.
각 필드의 axisIds/axisBindingStatus와 series.nameAxisIds는 메타데이터에 보존한다.
기존 series.points는 호환용이며 lossless 데이터 및 본문은 dataFields가 기준이다.
barDir/grouping/scatterStyle/sizeRep도 이제 본문에서 생략하고 원본 메타데이터에만 유지한다.
없는 축 정의·모호한 연결은 metadataStatus=partial, 캐시 누락·잘못된 수치·중복 인덱스·
미지원 데이터/확장 구조는 dataStatus=partial/unavailable로 표시한다. 읽힌 부분과 원문 구조는
보존하되 전체 추출 성공으로 취급하지 않는다. 다른 형식의 legacy 데이터 표는 기존 처리를 유지한다.
이 변경은 OOXML 차트 공통 파이썬 연결 코드에 적용하며 rhwp 버전·의존성·변환 도구를 추가하지 않는다.
기존에 저장한 본문은 notice-v18로 재추출해야 새 표현이 반영된다.

notice-v19는 검색·LLM 본문에서 항목 index 열과 `(원문)` 접미사를 생략한다.
산점도 축은 `X축; Y축`으로 표시하며 중복되는 `(valAx)` 설명을 붙이지 않는다.
원본 point index는 dataFields/points에 보존하며 서로 다른 순서의 필드도 기존처럼
index로 정확히 대응시킨 뒤 수치 열만 출력한다. 축 원본 코드·ID·위치·연결은 저장 메타데이터에 유지한다.
중복/잘못된 index로 연결이 불확실하면 필드별로 표시하고 연결 미확인 안내를 남긴다.
차트 종류 코드 및 실제 필드·축 제목·수치·단위와 부분 추출 안내는 유지한다.
기존 저장 본문은 notice-v19로 재추출해야 이 표현이 반영된다.

notice-v20은 실제 항목·축 제목과 계열 이름을 표 열 제목으로 사용한다.
축 목록·축 제목 줄·계열 이름 목록·series: 접두사는 표와 중복되므로 본문에서 생략한다.
예를 들어 원본 축 제목이 년도/판매량이면 `년도 | 남양 판매량 | 서울 판매량`으로 표시한다.
제목이 없으면 cat/val 같은 실제 데이터 필드명을 유지하고 의미를 추측하지 않는다.
같은 그룹의 계열이 모든 필드의 구조·index·축 연결·유효 숫자 형식을 공유하고,
cat/xVal이 index별로 완전히 같을 때만 항목/X 열을 공유하는 표로 합친다.
각 계열의 모든 수치 열(bubbleSize/추가 필드 포함)은 값이 같더라도 별도 열로 남긴다.
다른 항목·축·그룹·필드 구조·숫자 형식, 부분 추출, 보조 데이터 경로 또는 중복 계열명은
계열별 표로 유지한다. 다단계 cache의 sparse level도 임의로 채우지 않는다.
동일한 축 제목이 여러 축에 쓰이면 지역 축 참조로 구분하고, serAx 연결은 계열 열 제목에 유지한다.
원본 종류·축·계열·index·필드 연결 메타데이터와 제목·단위·추출 미완료 안내는 유지한다.
기존 저장 본문은 notice-v20로 재추출해야 이 표현이 반영된다.

notice-v21은 단위·숫자 형식의 부재를 알리는 기본 안내를 본문에 추가하지 않는다.
`별도 표시 단위·숫자 형식: 원문에 없음`과 근거 없이 붙이던 `단위: 미확인`은 생략한다.
실제로 읽힌 특별한 숫자 형식과 표시 단위, 원문 축 제목에 포함된 단위는 그대로 유지한다.
캐시 누락·미지원 구조 등 실제 추출 실패에 대한 검토 상태와 안내는 유지한다.
기존 저장 본문은 notice-v21로 재추출해야 이 표현이 반영된다.

차트 원문은 metadata와 수치 SourceBlock을 구분하되 원래 개체 위치에서 출력한다.
같은 셀·섹션·페이지 범위의 인접 문단과 해당 개체 캡션은 출처를 가진 chart_context로 연결한다.
주변 문단을 차트 제목·단위로 전용하거나, 본문/캡션을 이동·중복하지 않는다.
검색 청크가 차트 중간에서 끊기면 해당 차트의 metadata·주변 원문·캡션을 문맥 접두사로 제공한다.
content_offset과 원문 span 범위는 실제 청크 내용과 분리되어 정확히 유지된다.

차트 데이터 읽기는 한컴의 공개 문서 형식을 참고했다.
본 제품은 (주)한글과컴퓨터의 글 문서 파일(.hwp) 공개 문서를 참고하여 개발하였습니다.

작업 bundle은 원본 `.hwp`/`.hwpx`, 검색용 `document.md`, 구조와 품질 수치의
`document.json`, 추출한 `images/*`를 저장한다. 최종 영구 보관은 DB 바이너리다.
검사용 HWPX나 PDF를 생성하지 않는다. HWP OLE 데이터는 rhwp가 저장 컨테이너의
길이 접두사를 제거한 실제 OLE payload를 제공하며, 원본 컨테이너는 원본 HWP 안에
보존된다. 래스터 이미지 픽셀은 재인코딩하지 않는다.

문자 내 컨트롤 위치, 표 셀 경로와 그룹 자식을 따라 그림을 원래 위치에 넣고
앞뒤 원문을 VLM 문맥으로 제공한다. OCR과 검토를 통과한 설명은 그 위치에 삽입한다.
파일 SHA-256을 포함하는 그림 marker로 첨부 간 충돌을 피한다. 특정 설명이 실패해도
독립적으로 인식된 정상 OCR·표·본문은 유지하며, 생성된 설명과 원문 출처를 구분한다.

같은 그림 계약을 공지 HTML 본문과 HWPX, DOCX, PPTX, XLSX, PDF에도 적용한다.
HTML 본문은 실제 `<img>` DOM 위치에 `[본문 그림 N]`을 넣고 앞뒤 문장과 `alt`
텍스트를 문맥으로 제공한다. 작은 아이콘·추적 이미지·로고는 제외하며, 본문
그림과 첨부 그림이 모두 `그림 1`이어도 서로 충돌하지 않는 별도 marker를 쓴다.
HWPX는 문단의
`binaryItemIDRef`, DOCX는 문단 relationship, PPTX는 슬라이드와 shape 순서,
XLSX는 drawing anchor 셀을 사용하므로 원문 위치와 문맥을 구조적으로 연결한다.
PDF는 객체가 속한 페이지까지는 확정할 수 있지만 일반 PDF의 그리기 명령만으로
문장 사이의 정확한 위치를 항상 복원할 수 없어 페이지 문맥 단위로 연결하며
신뢰도도 더 낮게 기록한다. Office는 공통 LibreOffice 엔진으로 읽고 그림의 겹친 글자·주석은 합성 영역에서 보존한다. 인식할 수 없는 내장 개체는 검토 경고로 남긴다. 기본 제한은 원본 256 MiB, 내장 개체 64 MiB, 시트 사용 범위 200만 셀, 작업 240초, 두 프로세스 합계 메모리 4 GiB다. `OFFICE_TIMEOUT_SECONDS`와 `OFFICE_MEMORY_MB`로 조정한다. 호스트 전체에서 Office 작업 슬롯을 공유하고 임시 프로필·프로세스는 작업 종료 시 정리한다.

검색·채팅·MCP 근거에는 청크가 참조한 번호의 이미지만
`related_images`(asset ID, 안전한 참조 토큰, 번호, 설명, 문맥, 렌더링 URL)로 반환한다. 원본 이미지는
`GET /api/notice-assets/{asset_id}/content`에서 inline으로 제공되며, 문서 구조
JSON·Markdown artifact 자체는 별도 청크로 중복 임베딩하지 않는다. 악보는 원본 이미지와
확인된 제목·작사·작곡만 저장하며, OMR·사람 검토 없이 음표를 검색 사실로
채택하지 않는다.

`related_images`를 받은 Codmes 모델은 모든 그림을 답변 끝에 자동 첨부하지
않는다. 모델이 각 그림의 문맥과 설명을 보고 질문에 실제로 필요한 그림을
0개·1개·여러 개 선택하고, URL 대신 서버가 발급한 정확한 `[그림:assetId]`
토큰만 원하는 답변 위치에 쓴다. Codmes runtime은 **이번 도구 결과에 실제로
포함된 asset ID인지 다시 검증한 뒤에만** 해당 토큰을 안전한 Markdown 이미지로
치환한다. 따라서 모델은 이미지 바이트를 소유하거나 URL을 만들 필요가 없고,
허용되지 않은 ID를 추측해도 이미지로 렌더링되지 않는다. 토큰은 설명 앞·뒤나
연속된 위치 어디든 둘 수 있고, 선택하지 않은 그림은 자동 첨부되지 않는다.

공주대학교 공통 게시판 `main_notice`는 서버 실측 결과에 따라 `max_workers=2`를
사용한다. 전역 기본값은 `MAX_CRAWL_WORKERS=4`이며 다른 출처는 필요하면
`BoardNoticeConfig.max_workers`로 별도 제한할 수 있다.

2026-09-02 상세 HTTP 수집을 두 순서로 비교했다. 서버가 빠른 상태에서는 동시성
4가 더 높은 처리량을 보였지만, 느려진 상태에서는 동시성 4가 전건 실패한 반면
2는 전건 성공했다. 따라서 `2`는 항상 더 빠른 값이 아니라 장애 시 성공률을 위한
보수적인 운영값이다.

| 상태·표본 | 동시성 | 성공 | 실패 | 전체 시간 | 평균 요청 시간 |
|---|---:|---:|---:|---:|---:|
| 응답 지연, 최신 8건 | 2 | 8 | 0 | 1.87초 | 0.46초 |
| 응답 지연, 최신 8건 | 4 | 0 | 8 | 49.90초 | 24.40초 |
| 빠른 응답, 최신 4건(역순) | 4 | 4 | 0 | 0.28초 | 0.20초 |
| 빠른 응답, 최신 4건(역순) | 2 | 4 | 0 | 0.46초 | 0.19초 |

상세 HTML은 기본 75초 timeout과 최대 3회 재시도를 사용한다. 재시도 대기는
3초, 9초처럼 지수적으로 증가한다. 첨부 다운로드는 20MB 이상 파일을 고려해
기본 180초와 최대 3회 재시도를 사용한다.

각 목록 페이지는 이미 DB에 있는 URL과 이번 실행의 성공 건수를 합쳐 기본 50%,
최소 3건 이상 확인되어야 신규 결과를 적재 단계로 전달한다. 기준 미달 페이지의
부분 성공 결과는 보류하고 다음 실행에서 다시 수집한다. 이 판정은 6개월이 지난
공지의 시간 기반 보관 정책과 독립적이므로, 크롤링 실패 여부와 관계없이 오래된
공지는 과거 공지로 이동한다.

Manager 수집 설정은 소스 선택과 자동 수집 주기만 제공하며 새 작업에 `all`을 사용한다.
소스 선택은 공지(학교·학과)와 대학생활(교과과정·안내) 트리다.
worker의 목록 범위 인자는 다음과 같다.

- `all`: `._totPage`에서 실제 마지막 페이지를 읽어 전체 URL 대조
- `range`: 첫 N페이지 또는 시작~끝 페이지 범위
- `recent`: 고정 공지를 제외한 일반 공지가 최근 7일 기준을 벗어나는
  페이지까지 확인

`POST /api/admin/notices/collect-batch`는 `{"items":[{"url":"...","source_code":"main_notice"}]}`를
받는다(최대 1,000건). 각 URL과 게시판의 등록 조합을 검증하고 중복 URL·이미 저장된 항목을
제외한 뒤 한 수집 작업으로 접수한다. `accepted_count`, `already_stored_urls`, `job_id`를
반환하며 모두 저장된 경우 작업을 만들지 않는다. 중단 후 재개하면 기존 완료 기록은
유지하고 저장된 URL은 다운로드 전에 건너뛴다. 선택 삭제는 저장된 문서에만 적용된다.

## 크롤러 추가

학과 게시판을 추가할 때는 `crawlers/sites/departments/`에 설정을 추가하고 `crawlers/registry.py`에 등록합니다.

학과 추천은 `source.department`와 사용자 프로필의 `major`를 비교합니다.
학교 공통 크롤러는 `source.department = '공통'`으로 저장합니다.

```sql
s.department = :major
OR s.department = '공통'
OR s.department IS NULL
```

따라서 학과 게시판 크롤러의 `department` 값을 정확히 넣는 것이 중요합니다.
`target`에는 학과명을 넣지 않고, 본문에 명시된 학년/재적상태 제한만 저장합니다.

## 검증 명령

```bash
python3 -m py_compile \
  api/main.py workers/arq_worker.py \
  pipelines/ingest.py pipelines/refine.py pipelines/list_sync.py \
  config.py model.py schema.py sitecustomize.py \
  db/__init__.py db/schema.py db/documents.py db/users.py db/lms.py \
  embedding/embed.py retrieval/evidence.py retrieval/rerank.py \
  extractors/attachments.py parsers/curriculum.py \
  crawlers/registry.py crawlers/methods/*.py \
  crawlers/sites/academic/*.py crawlers/sites/academic/department/*.py \
  crawlers/sites/notice/*.py crawlers/sites/notice/department/*.py \
  sync/knuis_sync.py sync/lms_sync.py sync/lms_login.py
```

requirements 파일 문법 확인:

```bash
python3 -m pip install --dry-run -r requirements.txt
```

## 주의사항

### 공지 첨부의 순서와 페이지 출처 (notice-v13)

- 본문·표·그림 OCR·생성된 설명은 추출된 위치에 유지한다. 그림을 본문 끝으로 옮기거나 검색용으로 같은 그림을 다시 추가하지 않는다.
- 첨부의 `extra.document.blocks`에 블록 순서, 종류, 원문 문자 범위, 그림 표식, 페이지/슬라이드와 좌표를 저장한다. 생성된 설명은 `origin=generated`로 구분한다.
- 검색 청크의 `source_asset_id`, `provenance`에 원본 첨부 ID, 파일명, SHA-256, 전체 페이지/슬라이드 수, 페이지 범위, 슬라이드, 원문 블록 범위를 보존한다. 페이지 경계를 넘는 청크 겹침은 만들지 않는다.
- 전체 수는 추출·DB 저장 단계에서 확보한다. PDF는 원본 페이지 수, 이미지 화면은 1, PPT/PPTX는 원본 전체 슬라이드 수(빈·숨김 슬라이드 포함), Word는 저장된 렌더링 화면 수, HWP/HWPX는 rhwp 계산 페이지 수다. 청크 위치의 최댓값이나 Word 파일의 저장 통계로 전체 수를 추측하지 않는다. Excel/ZIP에는 페이지 수를 만들지 않는다.
- 공지 상세·청크 검색의 `attachments`에 전체 `page_count` 또는 `slide_count`, `count_status`(`known`/`unknown`/`not_applicable`)와 조회 지원 여부를 전달한다. PPT에는 `page_count`를 넣지 않는다. 전체 수 미확인 또는 저장 화면 미지원인 첨부는 페이지 조회 전에 거절한다. 요청 범위와 실제 저장 화면의 전체 수도 검증한다.
- 기존 첨부의 누락된 전체 수는 `python -m tools.backfill_attachment_pagination --apply --include-native`로 보완한다. 기본 실행은 쓰지 않는 검사 모드다. 원본과 저장 화면을 읽고 필요하면 기존 POI/rhwp를 사용하며, 변환·VLM 호출·임베딩 재생성 없이 첨부와 연결 청크의 출처 메타데이터만 갱신한다.
- PDF는 실제 원본 페이지, PPT/PPTX는 원본 슬라이드 번호를 사용한다. Word는 저장된 LibreOffice 레이아웃의 페이지를 `page_basis=libreoffice_layout`으로 구분한다. HWP/HWPX는 rhwp의 계산된 페이지 범위를 `page_basis=rhwp_layout`으로 구분하며, 원본 한컴 쪽수와의 일치는 아직 미검증이다. 문단/섹션 번호로 페이지를 추정하지 않는다.
- 원본 페이지 번호를 추출할 수 없는 블록은 번호를 비워 둔다. 폐기된 예전 변환 방식의 `page_basis=converted` 메타데이터는 첨부 조회와 새 청크에 사용하지 않는다.
- 특정 그림/페이지 실패는 독립적으로 추출한 정상 본문·표·OCR을 제거하지 않는다. 원본과 실패 상태는 보존한다. 확인된 OCR 품질 오류 블록과 실패한 생성 설명은 검색에서 제외한다.
- 정제 모델의 날짜·금액·대상·신청 URL 입력에서 알려진 생성 설명과 `origin=generated` 블록을 제외한다. 저장·검색하는 원본 순서는 변경하지 않는다. 정제 프롬프트에도 생성 설명을 사실의 근거로 사용하지 않는 규칙을 명시한다.
- 추출 버전 변경만으로 기존 공지를 재처리하지 않는다. 새 저장 구조가 필요한 자료는 저장 데이터를 삭제한 뒤 재수집한다. 기존 청크에 페이지 번호를 일괄 추정해서 채우지 않는다. 기존 임베딩 데이터셋은 재수집된 블록으로 재생성해야 한다. `init_db`가 migration 021을 적용한다.

MCP 도구:

- `documents_read(document_ref, file_ref=None)`: 원문과 함께 `attachments`에 첨부 ID·파일명·다운로드 링크·전체 페이지/슬라이드 수·조회 지원 여부를 반환한다. 긴 문서도 첨부 메타데이터는 반환한다.
- `documents_get_pages(file_ref, page_start, page_end=None)`: 전체 수·지원 여부를 먼저 확인하고 연속 1–4페이지/슬라이드를 조회한다. PDF·이미지는 원본 화면, Word/PPT는 저장된 렌더링 화면을 반환한다. 반환된 픽셀을 답변 모델 입력으로 전달한다. HWP/HWPX는 rhwp 계산 레이아웃의 페이지 이미지와 텍스트를 반환한다.
- `spreadsheets_query`: shared app/MCP tool for original XLS/XLSX cell queries and aggregates. The authenticated `/api/document-data/spreadsheet` HTTP interface is also available.

엑셀 호출은 `action=inspect`로 시트·열 ID(A/B/...)와 원본 행 번호 미리보기를 확인한 뒤 `rows` 또는 `aggregate`를 실행한다. 첫 행을 자동 헤더로 추측하지 않는다. 헤더가 뒤에 있으면 inspect에 `sheet`, `preview_start`를 넣는다. `header_start` 필수, 다중 헤더는 `header_end`; 기본 데이터 범위는 헤더 다음부터 시트 마지막까지다. 합계·메모를 제외해야 하면 `data_start/data_end`를 지정한다. 병합 헤더는 열 제목에만 확장하고, 데이터 병합은 복제·집계하지 않는다. 데이터 범위에 병합 셀이 있으면 집계값 대신 `merged_data_requires_range_selection`을 반환한다. 숨겨진 행도 포함한다.

```json
{"attachment_id":40,"action":"inspect"}
```

```json
{"attachment_id":40,"action":"aggregate","sheet":"공감책꽂이","header_start":3,"filters":[{"column":"G","operator":"eq","value":2019}],"function":"count","first_last_column":"D"}
```

필터는 AND이며 `eq/ne/contains/gt/gte/lt/lte`만 허용한다. `count`는 비어 있지 않은 일치 데이터 행 수이며 column을 받지 않는다. `sum/mean/min/max`는 column이 필요하고 숫자 또는 숫자로 읽을 수 있는 텍스트만 계산한다. 날짜·불리언을 수치로 더하지 않는다. `first_last_column`은 원본 순서의 첫·마지막 값과 행 번호를 반환한다. `rows`는 기본20/최대50행, `next_offset`으로 이어 읽는다. 집계에는 offset·limit을 적용하지 않는다. 반환된 `columns`에는 원본 헤더와 안정적인 열 ID가 함께 있다.

수식은 저장된 계산값만 사용하고 재계산·매크로 실행은 하지 않는다. 저장값의 최신성은 보장하지 않는다. 오류 셀이나 XLSX 수식 캐시 누락이 필터·수치 집계에 영향을 주면 `incomplete`, `result=null`로 반환한다. 수치 집계의 빈 셀은 제외 개수를 명시한다. 원본64MiB·저장 셀200000개·POI60초 제한을 넘으면 부분 집계를 하지 않는다. 도구 결과24000자 초과 시 행을 자르지 않고 `result_exceeds_budget`을 반환한다. 임의 코드·SQL 실행은 지원하지 않는다.
- `/api/notice-attachments/{id}/content`: 공지·학사 문서의 원본 다운로드.
- `/api/notice-attachments/{id}/pages/{page}/image`: 실제 원본 PDF·이미지 또는 저장된 Word/PPT 화면의 PNG. HWP/HWPX는 화면을 제공하지 않는다.

OCR/VLM 자동 라우팅의 의미적 정확성은 아직 검증하지 않았다. 기존 영역 라벨을 사용하며, 이미지 파일이라는 이유로 전체 VLM 분석을 추가하지 않는다. 페이지/이미지 전체를 두 방식에 똑같이 제공하는 `tools/benchmark_notice_analysis.py`는 비교 실험용이며 운영 라우팅 설정을 변경하지 않는다. Qwen 단독은 OCR·설명·요약을 생성하고, 병행 방식은 Paddle 원문·좌표·순서를 참고로 전달하며 Qwen은 설명·요약만 생성한다. 각 시험은 Qwen을 언로드하고 Paddle을 새 프로세스로 시작한다. 설치된 모델 파일과 OS 파일 캐시는 유지되므로 하드웨어 재부팅 이후 측정과는 구분한다.

- 기존 DB에 이미 들어간 문서는 새 `summary` 컬럼이 비어 있을 수 있습니다. 재크롤링 또는 백필이 필요합니다.
- 구형 XLS 차트는 POI가 제공하는 계열 참조를 읽는다. 셀 anchor나 항목 참조가 확인되지 않으면 위치/데이터 미확인을 기록한다. 미지원 내장 객체·확장 차트는 원본에 보존하고 검토 상태로 표시한다.
- `document_asset.extracted_text`는 디버깅/재처리용이고, 검색은 `document.content`에서 만들어진 chunk를 사용합니다.
- Docker에서 LM Studio를 쓰려면 호스트 LM Studio 서버가 켜져 있어야 합니다.
- FastAPI 실행은 `python3 -m uvicorn api.main:app --port 8000`
- ARQ 워커 실행은 `arq workers.arq_worker.WorkerSettings`
- 웹 개발 서버 실행은 `cd ../../client/web && npm run dev`
- 크롤링/적재 실행은 `python3 -m pipelines.ingest`
- LMS 동기화 실행은 `python3 -m sync.lms_sync`
- KNUIS 동기화 실행은 `python3 -m sync.knuis_sync`


Codex Auth 문서·이미지/공지 정제 설정은 Server Manager의 데이터 관리 → 모델에서
각 제공자를 `openai-codex`로 선택합니다. Codex 계정 패널에서 로그인·활성 계정을
관리하고 VLM과 정제 모델을 각각 저장합니다. 모델 목록 새로고침은 목록 조회만 하며,
연결 테스트는 선택한 Codex 모델로 실제 요청을 실행합니다(VLM: PNG 입력, 정제: 텍스트).
캐시/대체 목록이 있다고 실제 호출 성공으로 표시하지 않습니다. 인증/모델 호출 오류와
빈 응답은 연결 실패로 반환합니다. 임베딩 모델은 별도 설정입니다.


### 큰 표의 검색 입력과 원문 분리

- `content_chunk.content`는 기존의 온전한 원문 청크이며 표·그림을 임베딩 한도 때문에 자르지 않는다.
- `content_chunk_search.embedding_text`는 검색용 입력, `content`는 조회용 원문 또는 헤더를 포함한 행 구간이다. `parent_chunk_id`로 원문에 연결한다. 생성 요약·임의 SQL은 사용하지 않는다.
- HTML·Markdown 표는 열 이름과 셀 값을 연결한다. `th`/`thead`·Markdown 헤더는 `header_basis=explicit_header`. 명시 헤더 없는 표는 선두 원문 행을 후보로 사용하며 `leading_source_row_candidate`로 구별한다. 수치로 시작하는 행을 열 제목으로 지정하지 않는다. 중첩 표는 행 계층을 추정해 분할하지 않는다.
- 검색 뷰는 `table_id`, `row_start`, `row_end`, `table_row_count`, `context_rows`를 반환한다. 행 번호는 제목·헤더를 포함한 원본 표 행 기준(1부터, 끝 포함)이다. 임베딩 한도는 제공자의 실제 응답으로 검증하며 초기 UTF-8 6000바이트 묶음 크기는 토큰 수가 아니다.
- 기존 키워드 부분일치 검색과 의미 검색·리랭킹을 유지한다. 키워드 검색도 검색용 입력을 읽으며 기존 원문 키워드 경로를 보존한다.
- 원본 표는 검색 결과의 `original_table_ref`를 `documents_read`의 `source_ref`로 전달해 읽는다. 원본 행 범위는 `start_row`와 `end_row`로 지정한다. `next_arguments`로 이어 읽고 한 행이 예산을 초과하면 `row_exceeds_budget`과 `required_chars`를 반환한다.
- 실패 입력은 `content_chunk_search.error`에 기록되고 데이터셋·수집 검토에도 표시한다. 새 데이터셋에 실패가 있으면 기존 모델 설정을 유지한다. `embedding.search_inputs.retry_failed_segments(dataset_id)`는 실패 입력만 다시 임베딩하며 기존 원문·성공 벡터를 변경하지 않는다. 해당 모델의 입력 한도를 넘는 단일 행은 재시도해도 더 긴 입력 지원 모델 없이는 실패할 수 있다.
- `init_db`에서 migration 025를 적용한다. 이전 데이터셋은 기존 벡터로 검색되며, 검색 뷰는 새 수집·재처리·임베딩 재생성부터 생성된다.


### 표 도구의 행 조회와 개수 (2026-10-14)

- 외부 MCP와 웹·모바일은 같은 `knu_documents_search` 이름과 인자를 사용한다.
- `content_scope=full_table`은 해당 표의 전체 행, `table_rows`는 일부 완전한 행, `source_chunk`는 일반 원문 청크이다. 첫/끝 행·전체 행 수는 source에 기록한다. 기존 검색 벡터에도 행 범위 메타데이터가 있으면 조회 시 scope를 구분한다.
- `next_offset`은 검색 순위의 다음 위치이며 `next_row_start`는 표 원본 행의 다음 위치다. 서로 대신 사용하지 않는다. 지정한 row_end까지 반환했더라도 표 뒤에 행이 남으면 그 다음 행을 안내한다. 마지막은 null이다.
- `source_chunk_count`는 현재 데이터셋의 원문 청크 수, `search_segment_count`는 연결된 검색 입력 수, `ranked_segment_count`는 현재 검색의 순위 구간 수다. 이전의 모호한 `total_chunks` 필드는 문서 내부 검색 결과에서 제거한다.
- 표 행 조회는 임베딩·리랭킹·개인화 필터 조회 없이 이미 선택한 원문을 읽는다. 입력 검증은 자료 ID·표 ID·행 범위·출력 예산만 적용한다.

외부 MCP 행 조회 예시(검색 결과의 실제 ID로 대체):
```json
{"content_id":10,"table_id":"검색에서 반환된 표 ID","row_start":44,"max_chars":6000}
```
클라이언트는 `knu_documents_search`에 위 객체를 직접 전달한다. 예산 안에 44–85행이 들어가면 `row_start=44`, `row_end=85`, `next_row_start=86`, `content_scope=table_rows`와 열 제목이 포함된 내용을 반환한다.


### 전체 검토와 MCP 경계 (2026-10-15)

공용 MCP에는 전체 검토 실행 도구를 등록하지 않는다. MCP는 검색·원문 구간·첨부 페이지·셀 연산 등 데이터를 제공하며, 호출자를 대신해 학교 채팅 모델을 실행하지 않는다. Codmes는 자신의 모델과 도구 루프로 KNU 데이터를 읽고 자신의 컨텍스트 압축을 수행한다.

KNU 웹·모바일은 같은 채팅 경로를 사용한다. 모델의 일반 응답은 ChatDecision JSON의 answer이며, 전체 검토 요청에는 document_review 계획을 반환할 수 있다. 이 계획은 모델 공개 도구나 MCP 호출이 아니다. 현재 KNU 하네스가 현재 대화 계정으로 api/document_review_workflow.py를 실행한다. 별도 분류 모델 호출과 학교 모델로의 대체는 없다.

- 새 계획은 검색으로 확인한 최대4개 content_ids를 사용한다. 검토 목적은 사용자 질문을 그대로 저장한다. 재개는 review_id, 저장 기록의 다음 조회는 records_offset을 사용한다.
- 요청당 최대4개 구간을 별도 모델 입력으로 검토하고, 원문 문단·표·그림은 중간에서 자르지 않는다. 한 객체가 예산을 넘으면 blocked이며 건너뛰지 않는다. 부모 대화에는 저장 상태와 한정된 검토 기록만 전달한다.
- 030_document_review.sql의 작업·발췌·진행 위치는 학생별로 격리한다. 원문 해시를 재검증하며 변경·삭제 시 이전 기록을 현재 근거로 사용하지 않는다. 발췌·숫자·진행 위치를 검증하고 한 트랜잭션으로 저장한 후 다음 구간으로 이동한다. 모델 해석의 정확성까지 보증하는 것은 아니다.
- 부모 대화의 토큰·라운드 한도에 도달하면 실제 저장 범위와 작업 ID를 안내한다. 무한 백그라운드 실행이 아니다. coverage_complete는 전체 구간 기록 저장 여부이며 반환된 기록을 전부 읽었다는 뜻이 아니다. 반환 예산 때문에 제외한 기록의 offset은 넘기지 않는다.
- 이전 근거는 저장소에서 재조회한다. 작업 메모 최대4,000자, 현재 조회 근거 최대4개, 포인터 최대8개를 유지한다. 수치 비교는 검증한 피연산자를 Decimal로 계산하며 XLS/XLSX 전체 집계는 기존 셀 연산 경로를 사용한다.

### 모델 생성 옵션

일반 채팅·공지 정제·VLM·검토 모두 요청별 정책을 사용한다. Ollama/LM Studio는 temperature=0과 각 제공자의 추론 끄기 옵션을 사용한다. Gemma 이미지 경로의 temperature=1 예외는 제거했다. 설정 파일이나 사용자 Modelfile은 변경하지 않는다.

채팅의 도구 없는 응답에는 ChatDecision JSON Schema를 전달한다. 도구 호출과 최종 응답 문법을 동시에 강제하면 Ollama의 함수 호출이 막히는 것을 실제 Qwen에서 확인했으므로, 도구 단계에서는 도구 인자 스키마를 사용하고 반환된 답변·검토 계획은 서버에서 검증한다. 공지 정제는 공지 스키마, 이미지 분석은 이미지 스키마를 전달한다. 페이지 VLM은 `text|figure` 블록과 `region_actions`를 JSON Schema로 반환한다. 서버가 그림을 잘라 저장하고 HTML을 생성하며 원문과 생성 설명의 출처를 구분한다. KNU는 정상 페이지당 VLM 한 번이고, HTML 변환은 추가 모델 호출 없이 수행한다. 내장 Paddle 문서 인식기는 기존 인식 전용 출력·temperature=0을 유지한다.

OpenAI/Google은 지원 모델에 맞는 옵션을 사용한다. GPT-5.6 등 none 지원 모델은 추론을 끄고, GPT-6 Astra·6.1 Sol 등 none 미지원 모델은 low로 요청하며 지원되지 않는 temperature를 보내지 않는다. Gemini 2.5 Flash는 thinking_budget=0을 사용한다. 다른 모델도 모두 추론이 꺼졌다고 보장하지 않는다. Codex Auth에는 Responses 스키마와 지원 모델의 추론 옵션을 전달하지만 실제 인증 호출은 연결 계정으로 검증해야 한다.

옵션 근거: [OpenAI 모델별 생성 옵션](https://developers.openai.com/api/docs/guides/latest-model), [구조화 출력](https://developers.openai.com/api/docs/guides/structured-outputs), [Gemini 호환 API](https://ai.google.dev/gemini-api/docs/openai).

### 현재 문서 처리 계약 (2026-11-06)

정제 단계의 그림 설명 VLM 호출과 서버매니저의 VLM 선택 옵션을 제거했다. 공지 본문 정제·메타데이터 LLM 설정과 답변 모델 설정은 유지한다. 디지털 문자·표는 직접 추출하고, 스캔·독립 이미지는 MinerU Pro로 OCR·표 추출한다. Office/HWP의 개별 그림은 원본으로 보존한다. 이전에 저장된 설명을 자동 삭제하거나 전체 재정제하지 않는다.

`documents_get_pages`는 원본 페이지 화면과 추출 블록, 이미지 해시·크기를 제공한다. `images_read`는 공개된 개별 이미지의 실제 픽셀을 제공한다. `images_crop_page`는 조회한 화면의 해시와 정규화 좌표 `[x0,y0,x1,y1]`를 검증해 원본 영역을 잘라낸다. 파생 이미지는 추가 자산으로 저장하며 원본·청크·임베딩을 교체하지 않는다. 같은 자르기는 중복 저장하지 않는다. 답변은 반환된 `[그림:ID]`로 첨부한다. HWP/HWPX 화면은 rhwp의 계산 레이아웃이다. Excel 페이지는 저장된 LibreOffice 인쇄 레이아웃을 기준으로 하며 시트 수와 구분한다.

MinerU 런타임 v2는 무한 문구 반복과 출력 한도·시간 제한을 구분한다. 반복은 생성 도중 감지하고 작은 문제 영역만 확대해 한 번 재인식한다. 이미 완료한 레이아웃·본문은 유지한다. HTML 셀 반복은 문구 반복으로 처리하지 않는다. PDF OCR의 300dpi와 페이지 240초 제한은 유지한다. 실제 버스 안내 자료의 72dpi 검증 입력에서는 수정 전 표 인식이 7,915토큰 반복 후 출력 한도로 실패했고, 수정 후 같은 입력은 33.075초에 완료됐다. 같은 PDF의 300dpi 입력은 29.508초에 완료됐다. 저해상도 결과의 일부 한글 오인식은 남는다.


### 하네스 문서 도구와 외부 데이터 API

KNU PICK의 `api/document_tools.py`가 `documents_read`, `spreadsheets_query`,
`documents_get_pages`, `images_read`, `images_crop_page`를 채팅 하네스에 제공합니다.
외부 MCP는 학교 도구 9개를 공개하며, 검색 결과에서 KNU 문서와 첨부 참조를 반환합니다.
Codmes 내장 도구는 플러그인의 문서 연결 선언을 통해 동일한 첨부에 접근합니다.

`api/document_service.py` continues to compose the shared document engine and KNU storage adapter independently of transports. Source-read budgets, ownership, continuation, original-cell queries, page pixels and crop hashes are preserved. Without a client context probe, the common reader uses the conservative `standalone_estimate` budget; app reads retain their remaining-context probe. Calling page or source-read tools does not re-run ingestion OCR.

외부 호스트는 아래 JSON POST 경로에 학생 로그인 Bearer 토큰을 보냅니다. 모든 경로에서
사용자 세션과 요청 한도를 검사합니다.

| Endpoint | Request | Response |
|---|---|---|
| `/api/document-data/read` | `source_ref` from search, a `document_ref`, or a scoped `file_ref`, with optional continuation arguments | Stored text/tables, locations, image references, continuation arguments |
| `/api/document-data/pages` | `file_ref`, `page_start`, optional `page_end` (at most four pages) | Page metadata and actual PNG images |
| `/api/document-data/image` | `image_ref` | Image metadata and actual PNG pixels |
| `/api/document-data/crop` | `file_ref`, `page_number`, `page_image_sha256`, normalized `bbox` | Cropped PNG and attachable image reference |
| `/api/document-data/spreadsheet` | `file_ref`, `action`, sheet/row/filter/aggregation arguments | Original-cell results |

HTTP 이미지 응답에는 메타데이터와 `images: [{"mime_type":"image/png","data_base64":"..."}]`가 포함됩니다.

검색 결과의 `document_ref`, `file_ref`, `image_ref`와 구체적 위치의 `source_ref`를
관련 문서 작업에 전달합니다. 같은 범위를 이어서 읽을 때는 반환된 `next_arguments`를 사용합니다.

`conversations_search` and `conversations_read` remain app-only, scoped to the authenticated student's KNU records. They are not registered with external MCP and do not merge Codmes conversations.


MCP source links are absolute for external consumers: the transport uses the incoming request origin or an explicit `KNU_PUBLIC_BASE_URL` (including any reverse-proxy prefix). Without an HTTP request it may use `KNU_API_BASE_URL`, otherwise app-relative links remain unchanged. Source records and tool schemas are not mutated. Do not use a loopback URL as a public deployment address.
