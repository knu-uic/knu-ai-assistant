# KNU Server Manager

KNU plugin server를 관리하는 독립 데스크톱 앱입니다. Codmes Server Manager의 부분이 아니며,
KNU plugin/server 운영자가 따로 배포하고 관리합니다.

## 현재 기능

- FastAPI와 ARQ crawler worker 동시 실행·종료
- Ollama, LM Studio, OpenAI API, Gemini API, OpenAI Codex VLM 선택·연결 테스트
- 제공자별 사용 가능 모델 자동 조회와 선택 (Ollama 임베딩 전용 모델은 제외)
- Codex ChatGPT 브라우저 로그인, 다중 계정 선택, 개별 로그아웃, 사용 가능 모델 조회
- 독립된 `수집 관리` 메뉴에서 수집 설정과 문서 분석 모델 관리
- `데이터` 메뉴에서 저장 결과 조회·검수
- 자동 수집 ON/OFF 및 1시간, 6시간, 12시간, 1일 주기
- 수동·자동이 공유하는 전체, 최근 7일, 지정 페이지 범위·소스·추출 설정
- 게시판별 수집 대상 선택
- PostgreSQL에 저장된 공지 본문·구조화 메타데이터·첨부 추출 결과 조회
- 원본 첨부·추출 사진의 바이너리도 PostgreSQL에 보관 (기존 사진 미리보기 API 유지)
- 전체 공지 DB·자산 파일 용량과 공지별 실제 보관 용량 확인
- 공지 소스·카테고리·시작일~종료일 날짜 범위·현재/과거 공지·추출 버전 필터
- 공지 본문 및 HWP/HWPX/Word/PDF/PowerPoint/Excel의 구조 블록·원본 이미지 미리보기
- KNU 서비스 계정과 연결 학적 정보 수정·삭제
- `Tool` 메뉴에서 KNU MCP 공개 도구와 KNU PICK 하네스 전용 도구를 구분해
  도구별 입력 JSON Schema와 읽기/쓰기·파괴적 작업 여부 조회
- API/worker 로그 조회
- 창을 닫아도 메뉴 막대(macOS) 에서 서버 계속 실행
- 상단 메뉴 막대에서 Manager 열기, 서버 실행·종료 및 앱 완전 종료 (Dock 아이콘 없음)

공주대 공식 포털 비밀번호는 저장하지 않으며, Manager는 공식 포털 계정을 수정·삭제하지 않습니다.
Manager를 열어도 서버는 자동으로 시작되지 않습니다. 대시보드의 `서버 시작` 버튼을 눌러야 FastAPI와 crawler worker가 함께 시작됩니다. PostgreSQL·Redis
연결 등의 이유로 시작하지 못하면 앱은 그대로 열리고 `서버 로그`에 원인을 남깁니다.
이전 인스턴스가 8000번 포트를 사용 중이면 새 worker를 따로 시작하지 않고 충돌을
명확히 표시합니다. API가 실제로 준비된 뒤에만 crawler worker를 시작합니다.

도구 목록은 별도 `tools.json` 복사본이 아니라 FastMCP의 실제 등록부에서 직접
읽습니다. KNU Manager는 서버가 무엇을 공개하는지 확인하는 운영자 화면이며,
각 Workspace에서 도구를 사용할지에 대한 승인은 Codmes Server Manager가 담당합니다.

## 크롤링 중복 처리

수집 설정에서는 수집 방식·페이지 범위 선택 없이 소스와 주기를 설정한다.
소스는 공지(학교 공지·학과 공지), 대학생활(교과과정·안내) 트리로 표시하며
상위 체크박스로 하위 소스를 함께 선택할 수 있다. 일부만 선택하면 중간 상태로 표시한다.

공지 목록에서 우클릭 → 선택 모드로 들어가면 저장 공지와 미수집 공지를 모두 선택할 수 있다.
선택 다운로드는 미수집 항목을 한 작업으로 접수하고, 선택 삭제는 저장 항목에만 적용한다.
페이지를 이동해도 선택은 유지하며 검색·필터 변경 시 선택을 초기화한다.
`POST /api/admin/notices/collect-batch`는 `items: [{url, source_code}]`를 받으며,
등록된 URL·게시판 조합을 검증하고 이미 저장된 공지는 건너뛴다. 한 요청당 최대 1,000건이다.

### Office 화면과 대형 첨부파일

PPT/PPTX와 DOC/DOCX는 LibreOffice Headless로 PDF 화면을 만든 뒤,
각 슬라이드·페이지를 한 장씩 Qwen 등 선택한 VLM에 전달한다. Markdown은
원문 순서대로 저장하고 표·그림 묶음은 청크 경계에서 분할하지 않는다.
PPT 출처는 `slide_number`, Word 출처는 `page_basis=libreoffice_layout`이다.
Word 쪽수는 해당 렌더러와 글꼴 환경의 배치 기준이며 MS Word와 같다고 보장하지 않는다.
PDF는 원본 물리 페이지를 사용한다. HWP/HWPX는 계속 rhwp로 직접 읽으며,
Excel은 POI의 시트·셀·수식·차트 데이터 추출 경로를 유지한다.

Apple Silicon Mac의 설치 앱은 처음 열 때 LibreOffice를 앱 데이터 폴더의
`runtime/libreoffice/`에 준비한다. 개발 환경에서는 `OFFICE_RENDER_EXECUTABLE`로
설치된 LibreOffice 실행 파일을 지정할 수 있다.
macOS ARM64에서 확인한 버전은 **25.8.7.2**다. 26.8.1.1 Headless에서는 한글이
PDF 텍스트 레이어에만 남고 화면에서 사라지는 현상이 재현되어 사용하지 않았다.
변환 후 한글 텍스트와 픽셀을 비교하는 제한적인 검사를 수행하며, 이것이 모든
글꼴·배치의 정확도를 보증하지는 않는다. Linux worker 이미지에는 LibreOffice와
Noto CJK·Carlito·Liberation 글꼴을 설치한다. 앱이나 라이브러리의 내부 코드는 수정하지 않는다.

운영 크롤링에서는 모든 PPT/Word와 32페이지를 넘는 PDF를 별도 ARQ 작업으로
처리한다. `DOCUMENT_ASYNC_PAGE_THRESHOLD`로 PDF 기준을 변경할 수 있다.
변환, 한 페이지 판독, 최종 조립을 각각 독립 작업으로 실행한다. 원본·변환 PDF·
페이지 결과·재개 위치는 PostgreSQL에 보존하므로 Redis나 작업 폴더가 사라져도
DB 백업에서 재개할 수 있다. 작업 실행권은 DB에서 관리하며 만료 후 복구한다.
완료된 첨부파일이 있는 공지는 해당 게시판 범위에서 자동으로 재개해 최종 저장한다.
최종 자산 저장이 끝나면 임시 작업 DB 행을 제거한다. 공지 백업에는 미완료 작업도 포함한다.

`수집 설정 > 첨부파일 화면 분석`에서 진행률과 오류를 보고 일시정지·재개할 수 있다.
일시정지는 현재 페이지 저장 뒤 적용한다. 같은 페이지가 3회 실패하면 자동 재시도를
멈추고 완료된 앞부분은 보존한다. 모델 설정이 달라지면 기존 작업을 일시정지하여
서로 다른 모델의 결과가 한 문서에 섞이지 않게 한다.

변환은 기본 1,800초·프로세스 트리 RSS 4,096MB 제한이며, 한 번에 하나씩 실행한다.
환경 변수 `OFFICE_RENDER_TIMEOUT_SECONDS`, `OFFICE_RENDER_MEMORY_MB`로 변경할 수 있다.
LibreOffice는 문서 전체를 메모리에 읽는다. 800장 시험 파일이 통과해도 임의의
800장 문서가 같은 시간·메모리로 처리된다는 뜻은 아니다. 이미지 800장을 한꺼번에
만들지 않으며 DB 자산 저장·체크포인트 복원도 파일 하나씩 처리한다. 파일당 DB 한도는 1GB 미만이다.

저장된 Office PDF 화면은 첨부 원본과 별도로 DB에 보관하며 페이지 조회 시 재변환하지 않는다.
각 공지의 실제 추출 버전은 저장 데이터 목록과 상세에서 확인할 수 있다.

중복 판단은 페이지 번호가 아닌 정규화된 공지 URL로 한다. 전체 수집은
중간 페이지가 모두 기존 URL이어도 종료하지 않고 실제 마지막 페이지까지
목록을 확인한다. `completed`인 과거 URL은 상세 본문·첨부파일을 다시
처리하지 않고, 신규·실패 URL과 중단된 작업을 처리한다.
추출 버전이 바뀌었다는 이유만으로 완료 공지를 재처리하지 않는다.
저장 형식의 호환 여부는 업데이트 내용에 따라 다르며, 재추출이 필요한
공지는 저장 데이터를 삭제한 뒤 다시 수집한다.

자동 수집은 수동 수집과 같은 범위·소스 설정을 사용한다. 수동 `전체 페이지`는 누락 검사나
최초 수집에 사용하며, 부분 수집 이력은 이후 전체 수집의 종료 조건으로
사용하지 않는다.

자동 수집 토글을 켜면 별도의 `수집 시작` 클릭 없이 설정한 주기에 따라
실행된다. 자동 수집이 켜진 동안은 수동 수집과 설정 변경을 막아 동시 작업
충돌을 피한다. 토글·주기·범위·소스 설정은 Manager 재시작 후에도
그대로 유지된다.

Server Manager의 `수집 관리 > 수집 설정`에서 자동 수집을 OFF로 바꾸어야 수동 수집을 시작하거나 설정을 변경할 수 있다. 자동 수집 ON/OFF와 공통 수집 설정은 앱 전용 영구 설정 파일에 보관된다.

### 목록 동기화

공지 화면은 공지 소스, 대학생활 화면은 학사 소스만 동기화하며 소스를 선택하면 해당 소스만 대상으로 합니다.
처음에는 전체 목록을 확인합니다. 이후에는 최신 페이지부터 읽고, 이전에 성공한 동기화 시점까지
등록된 일반 공지 구간에 도달하면 나머지 페이지를 생략합니다. 고정 공지만으로 중단하지 않으며,
실패한 실행에서 일부 등록된 URL은 완료 기준으로 삼지 않습니다. 과거 페이지까지 다시 확인하려면
`전체 목록 다시 확인`을 선택합니다. 목록 수집은 본문·첨부 정제와 별개입니다.

페이지·신규 건수 및 실행 상태는 PostgreSQL에 저장되어 화면을 새로고침해도 복원됩니다.
완료되면 요약으로 자동 축소하고, 진행 중에도 축소하거나 표시를 닫을 수 있습니다.
표시를 닫아도 작업은 계속되며 `동기화 진행 보기` 또는 `최근 동기화 결과`로 다시 엽니다.

## Apple Silicon Private AI Core 빌드

별도 Private AI Core 저장소에서 빌드하고 라이선스 고지를 넣은 Nuitka 배포 폴더를
`KNU_BUILD_PRIVATE_AI_CORE`로 넘기면 서버 매니저가 컴파일된 엔진과 런타임을
`runtime/private-ai-core`에 포함합니다. 배포 단계에서 추론 및 검색 정렬의 Python
원본은 KNU API 리소스에서 제외됩니다.

```bash
KNU_BUILD_PRIVATE_AI_CORE=/path/to/ai_core.dist npm run bundle
```

KNU API가 엔진을 실행하고 API와 수집 워커가 같은 사용자 전용 소켓으로 요청합니다.
기존 방식으로 내려받은 체크포인트는 고정 SHA-256을 다시 확인한 뒤 로컬 암호화 팩으로
변환합니다. 추론은 팩에서 가중치를 메모리로 읽습니다. 기존 다운로드 캐시는 보존되며,
팩이 손상되면 캐시의 검증된 파일로 복구를 시도합니다. 팩은 앱 데이터의 `models/private-ai-core`,
팩 키는 소유자만 읽을 수 있는 `config/private-ai-core` 아래에 준비합니다.

## 개발 실행

기본 개발 모드는 **배포용 실행 도구를 재사용하고 현재 repository의 Python 소스를 직접 실행**합니다.
Docker나 전역 Python/PostgreSQL/Redis, 루트 `.venv`는 사용하지 않습니다. Tauri 빌드용
Node.js 22+, Rust/Cargo와 Apple Command Line Tools가 필요합니다. 누락된 도구는 준비 명령이 안내하며
전역 도구를 몰래 설치하거나 삭제하지 않습니다.

```bash
cd server/manager
npm run setup:dev
npm run tauri dev
```

`setup:dev`는 다음 순서로 준비합니다. DB/API/worker는 아직 시작하지 않습니다.

- OS/CPU·빌드 도구 검사.
- 기존 `runtime/` 또는 macOS 설치 앱의 실행 도구만 재사용. 기존 데이터·비밀 설정은 복사하지 않음.
- 도구가 없는 Apple Silicon Mac은 검증된 0.2.3 GitHub DMG의 실행 도구를 SHA-256 검증 후
  `.dev/runtimes/`에 추출. 최초 다운로드는 큼.
  앱 버전과 준비용 도구 버전은 분리하므로 아직 릴리스하지 않은 코드도 개발 가능.
- Python 의존성이 기존 묶음과 다르면 같은 Python 패치 버전으로 `.dev/python/`을 만들고
  requirements 설치. 설치 앱/공유 런타임에는 pip-install하지 않음.
- 새 Python 환경의 Playwright에 맞는 Chromium은 `.dev/browsers/`에 별도 준비.
  기존 앱에 동봉된 브라우저를 변경하지 않음.
- 설치된 LibreOffice의 UNO Java 라이브러리로 공통 Office 어댑터를 컴파일한다.
  DOC/DOCX/XLS/XLSX/PPT/PPTX의 본문·병합 표·그림·차트를 같은 엔진으로 읽는다.
  `setup:dev`를 실행하는 개발 호스트에 LibreOffice가 필요하다. `OFFICE_EXECUTABLE`, `OFFICE_HOME`, `OFFICE_JAVA_HOME`으로 경로를 지정할 수 있다.
- npm 라이브러리는 최초 또는 package-lock 변경 시 `npm ci`로 설치.
- `.dev/runtime.json` 작성.

이후 앱에서 서버 시작을 누르면 **최신 `server/api` 소스**로 실행됩니다. 개발 DB·자산·인증 정보·
Manager 설정·로그는 **`server/manager/.dev/data/`**에 저장됩니다. 설치 앱의 Application Support와
완전히 분리되며 `.dev/` 전체는 Git 제외입니다. 작은 Python 수정은 서버 중지→시작으로 반영됩니다.
requirements 변경은 준비 명령을 다시 실행하고 Manager 개발 앱도 재시작합니다. 오래된 설정이나
잘못된 OS 실행 도구는 시스템 Python으로 대체하지 않고 오류로 중지합니다.
LLM/Ollama 모델과 연결 설정은 별도로 준비해야 합니다.
처음 실행하는 Python 환경은 무거운 라이브러리 로딩이 오래 걸릴 수 있어 API 준비를 최대
60초 기다립니다. 준비되면 즉시 진행하며 프로세스가 실패하면 즉시 오류를 표시합니다.

직접 준비한 실행 도구 지정: `npm run setup:dev -- --runtime /absolute/path/to/runtime`.
Intel Mac/Linux는 자동 다운로드할 공개 도구가 없으므로 해당 OS/CPU의 runtime을 지정해야 합니다.
Windows ARM64는 현재 자동 준비 대상이 아닙니다. requirements에 비고정 버전도 있으므로 새로
설치한 라이브러리가 과거 묶음과 모두 같다고 보장하지 않습니다. 기존 묶음 재사용 시에는 그 묶음의
설치 결과를 그대로 사용합니다.

### 기존 `.venv` 개발 모드

아래는 명시적으로 `KNU_LEGACY_DEV=1`을 지정할 때만 사용하는 기존 방식입니다.

먼저 repository 루트에 `.venv`를 만들고 `server/api/requirements.txt`를 설치합니다.
PostgreSQL과 Redis는 기존 KNU 서버 설정대로 실행되어 있어야 합니다.

```bash
cd server/manager
npm install
KNU_LEGACY_DEV=1 npm run tauri dev
```

Manager는 기본적으로 repository 루트의 `.venv/bin/python`
을 찾습니다. 다른 위치에서 실행할 때는:

```bash
KNU_SERVER_ROOT=/path/to/knu-ai-assistant \
KNU_PYTHON_PATH=/path/to/python KNU_LEGACY_DEV=1 npm run tauri dev
```

## 독립 실행형 릴리스

최신 GitHub 릴리스의 **최신 macOS 설치 파일 다운로드 (DMG)** 링크에서 DMG 하나를
받아 열면 됩니다. 예전 릴리스에 `.dmg.part-000`과 같은 분할 파일이 남아 있으면
같은 버전의 모든 조각과 `.dmg.sha256`을 한 폴더에 받습니다. 아래에서 `이름.dmg`를
조각 파일 이름에서 `.part-NNN`을 뺀 실제 파일명으로 바꿉니다.

```sh
cat 이름.dmg.part-* > 이름.dmg
shasum -a 256 -c 이름.dmg.sha256
```

검증에 성공한 DMG를 열어 설치합니다.

Apple Silicon Mac에서 Server Manager를 처음 열면 대시보드에 **Office 문서 처리 준비**가 표시됩니다.
릴리스 DMG에 포함된 LibreOffice 25.8.7.2의 SHA-256과 앱 서명을 확인한 후 KNU의 Application Support 폴더에
준비합니다. 이 준비는 인터넷 없이 진행됩니다. 준비가 중단되면 화면에서 **다시 시도**를 누릅니다. 서버가 시작되면 API와
크롤러 워커는 KNU 전용 버전을 사용하고, 문서 작업마다 별도의 임시 프로필을 사용합니다.
KNU 전용 LibreOffice는 공식 파일을 검증한 뒤 macOS 백그라운드 앱으로 구성하므로
Office 문서를 처리하는 동안에도 Dock에 표시되지 않습니다.

### 첨부 보관·사진 표시·백업

영구 자산은 PostgreSQL 한 곳에 저장합니다. `content_asset`은 위치·설명 등의 메타데이터,
`content_asset_blob`은 원본 첨부와 잘라낸 사진의 실제 바이트를 보관합니다. 재검토 자료와
크롤링 재개용 원본도 각각 DB에 함께 보관합니다. `assets/`는 추출 중 작업 공간이며
저장이 완료된 공지별 임시 폴더만 정리합니다. 옛 원본 파일은 자동 삭제하지 않습니다.
기존 파일 등록은 서버 시작 시 백업한 뒤 DB로 이전하며, 누락 파일은 이전 성공으로 처리하지 않습니다.

Server Manager의 사진 미리보기 및 웹/앱 이미지 URL은 바꾸지 않았습니다. API가 DB에서
사진을 읽기 때문에 작업 캐시가 없어도 표시됩니다. 같은 내용의 재수집은 같은 자산 ID를 유지합니다.
공지 삭제는 자산 바이너리를 함께 삭제하므로 그 공지를 참조한 대화 사진도 사라질 수 있습니다.

공지 내보내기 v3 `.knudata`에는 DB 덤프와 검증 정보만 들어가며 파일 폴더를 따로 옮길 필요가 없습니다.
복원은 바이너리 크기·SHA-256·건수를 검증한 뒤 트랜잭션으로 확정합니다. 옛 v2 파일 백업도 가져올 수 있습니다.
이 기능은 **공지 데이터** 백업이며 계정·대화·앱 설정까지 포함하는 전체 서버 백업과는 다릅니다.

디지털 HWP/HWPX·Excel·PPT는 본문/표를 직접 읽고 그림만 공통 분석으로 넘깁니다.
PPT의 사진 위 주석·화살표·잘라내기는 합성 영역을 보관합니다. 완전히 지원하지 못하는
차트·도형·벡터 및 합성 실패는 원본을 보존하고 검토 필요를 표시합니다. 매크로·OLE·수식은 실행하지 않습니다.

### PDF·이미지 영역 분석

PDF의 디지털 본문·표는 PyMuPDF4LLM/Layout으로 읽으며, 표의 실제 벡터 셀 좌표가 있으면
PyMuPDF 좌표를 우선 사용해 병합을 보존합니다. 스캔·읽을 수 없는 내장 텍스트는
MinerU2.5-Pro-2605-1.2B의 고정 리비전으로 인식합니다. 공식 `mineru-vl-utils`의
Transformers 2단계 경로를 사용하며 전체 MinerU/Paddle 프레임워크는 설치하지 않습니다.

MinerU 가중치는 최초 OCR 작업에서 받습니다. CPU 기본 설치에는 CUDA 패키지가 포함되지
않으며 Apple Silicon은 MPS를 사용합니다. 작업별 자식 프로세스가 모델을 소유하고,
완료·취소·시간 초과 시 종료하므로 GPU 텐서가 서버에 상주하지 않습니다.
`PDF_MINERU_PAGE_TIMEOUT` 기본값은 240초입니다. 원본 파일은 수정하지 않습니다.

정제 과정에서는 그림 설명을 생성하지 않으며 서버 VLM 선택 옵션은 없습니다.
추출한 텍스트·표·그림은 `content_format: blocks`, `version: 3` JSON으로 저장합니다.
표는 셀 좌표와 병합 정보를 유지하며, 페이지·슬라이드·원본 이미지 참조도 블록 필드에 보존합니다.
HTML은 화면과 답변에 필요한 표를 표시할 때 생성합니다. 임베딩에는 문자와 표 행만 사용합니다.
관리자 편집은 Tiptap JSON을 저장하고 변경 반영 시 검색 데이터를 갱신합니다.
미배포 상태의 기존 정제 데이터를 초기화했으며 구형 저장 마크업 호환 코드는 제공하지 않습니다. Office 내 이미지 글자·표는 MinerU OCR로 원본 그림에 연결해 저장합니다.

Office는 공통 LibreOffice 엔진, HWP/HWPX는 rhwp로 원본 구조를 읽습니다.
답변 모델은 페이지·개별 이미지·영역 자르기 도구를 사용해 시각 자료를 확인합니다.
이전 Paddle 인식 서비스·MLX 보정·Windows llama.cpp 문서 실행기와 Tesseract 번들은 제거했습니다.

### 배포 구성

릴리스 번들은 운영자 PC의 Homebrew, Docker, Python 가상환경을
사용하지 않는다. 설치 패키지에 다음 런타임을 같은 OS·CPU용으로
포함한다.

- KNU FastAPI·crawler worker 소스
- portable Python 3.12, `requirements.txt` 라이브러리, Playwright Chromium
- PostgreSQL 16과 pgvector
- Redis
- PDF·Office 여섯 형식 처리용 Java runtime과 HWP/HWPX용 rhwp 단일 원본 파서
- Codmes 공통 맥락 엔진 실행용 Node.js 22.23.1 (공식 배포본·체크섬 검증)

번들 빌드 머신에는 Node.js, Rust/Tauri, `uv`, JDK 21, C toolchain이
필요하지만 완성된 설치본 사용자에게는 필요하지 않다.

macOS에서 전용 native runtime을 먼저 빌드한다. 이 스크립트는
PostgreSQL 16.15, pgvector 0.8.6, Redis 7.2.15를 검증된 버전과
체크섬/commit으로 고정하고, 현재 CPU에 종속되는 pgvector 최적화는
비활성화한다.

```bash
export KNU_BUILD_JAVA_HOME=/path/to/jdk-21
bash server/manager/scripts/build-native-runtime.sh
```

스크립트가 출력한 경로를 번들 명령에 전달한다.

```bash
export KNU_POSTGRES_RUNTIME="$PWD/server/manager/native-runtime/darwin-arm64/postgres"
export KNU_REDIS_RUNTIME="$PWD/server/manager/native-runtime/darwin-arm64/redis"
export KNU_JAVA_RUNTIME="$PWD/server/manager/native-runtime/darwin-arm64/java"
export KNU_NODE_RUNTIME="$PWD/server/manager/native-runtime/darwin-arm64/node"
export KNU_BUILD_JAVA_HOME=/path/to/jdk-21

cd server/manager
npm run bundle
```

`stage:runtime`은 개발 PC의 PostgreSQL/Redis를 자동 탐지하지 않는다.
검증된 재배치 가능 런타임 경로가 하나라도 빠지면 릴리스 빌드를
즉시 실패시켜 불완전한 설치본이 나오지 않게 한다.

설치형 실행 시 Manager는 다음 순서를 자동 관리한다.

1. 전용 PostgreSQL 데이터 디렉터리 초기화 및 127.0.0.1:55433 시작
2. KNU DB 생성
3. 전용 Redis를 127.0.0.1:56379에서 시작
4. pgvector 포함 DB migration 실행
5. FastAPI 준비 후 crawler worker 시작
6. Manager 종료 시 worker, API, Redis, PostgreSQL 역순 종료

영구 데이터는 앱 번들 밖의 OS application-data 디렉터리에 보관한다.
`postgres/`, `redis/`, `assets/`, `config/`, `logs/`가 같은 루트 아래 생기므로
앱 업데이트가 DB와 첨부 자산을 덮어쓰지 않는다. `KNU_DATA_ROOT`로
운영 전용 디스크 경로를 지정할 수도 있다.

### 관심 공지 알림 서버 이전

서버 컴퓨터를 교체해도 기존 Firebase 프로젝트와 Android 앱 등록을 그대로 사용한다.
같은 프로젝트를 쓰는 동안 학생이 앱을 다시 설치할 필요는 없다.

1. 기존 서버의 **전체 PostgreSQL DB**를 백업하고 새 서버에 복원한다. 계정별 알림 카테고리와 키워드, 기기별 푸시 토큰, 중복 발송을 막는 공지 처리 기록이 함께 옮겨진다. 서버매니저의 공지 내보내기 `.knudata`만으로는 이 설정이 옮겨지지 않는다.
2. 기존 프로젝트의 FCM 발송용 서비스 계정 키를 새 서버매니저 데이터 폴더의 `config/notice-push-credentials.json`에 넣는다. 파일은 서버 실행 계정만 읽을 수 있게 보관한다. 새 서버를 시작하면 서버매니저가 키를 읽어 API와 발송 워커를 구성한다.
3. 기존 HTTPS 주소를 유지하려면 DNS를 새 서버로 연결하고 인증서가 유효한지 확인한다. 기존 로그인도 이어가려면 API 세션이 저장된 Redis와 JWT 서명 키를 함께 이전한다.
4. 기존 서버의 발송 워커를 종료하고 새 서버에서 테스트 기기 한 대로 알림 수신과 공지 상세 열기를 확인한다. 두 서버가 동시에 같은 공지를 발송하지 않도록 전환 시 발송 워커는 한 곳에서 실행한다.

**앱의 서버 주소도 바뀌면** 새 주소를 입력하고 다시 로그인한 뒤 **설정 → 공지 알림 설정**에서 푸시를 켠다. 학과와 학년은 학생 정보를 기본값으로 적용하며, 알림 필터에서 바꿀 수 있다. 기존 주소는 유지하지만 DB를 새로 시작하는 경우, 앱에서 공지 푸시를 껐다 켜면 기기가 다시 등록된다. 기존 카테고리와 키워드를 복원하려면 DB 백업이 필요하다.

직접 배포하는 서버의 설정은 [외부 호스팅 가이드](../api/docs/prod-run.md#android-관심-공지-알림fcm)를 참고한다.

## 보안 경계

- 관리자 API는 앱이 기동할 때 만든 임의 토큰으로 보호됩니다.
- 토큰이 없는 서버는 loopback 접속만 관리 API를 허용합니다.
- API key와 수집 설정은 OS의 KNU Server Manager 앱 설정 디렉터리에 0600 권한으로 저장되며 API 응답에 key가 다시 노출되지 않습니다.
- Codex OAuth token은 `server/api/data/codex-auth.json`에 0600 권한으로 별도 저장되며 Manager API는 token을 반환하지 않습니다.
- Codmes의 계정 파일을 공유하지 않으므로 KNU Manager에서 로그아웃해도 Codmes와 ChatGPT에는 영향이 없습니다.
- 독립 실행형 설치본에는 Python/PostgreSQL/Redis/Java/Node를 포함합니다. 자격증명의 OS keychain 이전은 별도 개선 과제이며, 현재는 앱 전용 데이터 디렉터리의 접근 제한 파일과 학생별 암호화를 사용합니다.

## 배포 상태

### 0.4.0

[KNU Server Manager 0.4.0 설치본](https://github.com/knu-uic/knu-ai-assistant/releases/tag/knu-server-v0.4.0)

- 첫 실행에서 KNU용 LibreOffice 25.8.7.2를 검증하고 앱 데이터 폴더에 준비한다.
- BGE-M3, BGE Reranker v2 M3, MinerU 모델을 선택해 설치하고 모델별 다운로드 상태를 확인할 수 있다.
- KNU PICK 0.2.0의 항목별 학사 동기화와 학사 변경 이벤트를 지원한다. 기존 설치에서 서버를 올리면 마이그레이션 049가 적용된다.

### 0.2.3

- `client/`·`server/` 구조에 맞춘 API 탐색과 독립 실행 번들 경로.
- 웹·모바일 공유 대화 저장 및 Codmes 공통 맥락 엔진용 Node.js 포함.
- Ollama 이미지 분석의 기본 출력 상한 8,192토큰, 컨텍스트 16,384토큰,
  추론 OFF, 생성 전체 240초 제한과 잘린 결과 실패 처리.
- 공지 구조화 요청의 Ollama 출력 한도 전달 오류 수정.
- Node 배포본의 상대 링크 보존 및 앱 실행 중 Python 캐시가 서명된 번들에 추가되지 않도록 보호.

앱 교체는 기존 OS application-data 디렉터리의 DB·자산·설정·대화 기록을 유지한다.
로컬 설치와 GitHub 공개 배포는 같은 소스의 서로 다른 전달 단계다. 이 Mac에서는
설치 앱의 서버 시작·종료, 기존 DB 건수·모델 설정 유지, 번들 Node 맥락 엔진과
실행 후 앱 서명 무결성을 검증했다. Apple Developer ID 서명·공증 여부는 릴리스에
명시하며 로컬 검증 통과만으로 공증 완료를 의미하지 않는다.

기존 `.venv`·외부 PostgreSQL·Redis 방식은 `KNU_LEGACY_DEV=1`로 남겨 둔다.
기본 개발 모드는 `setup:dev`로 준비한 실행 도구와 최신 소스/별도 데이터를 쓴다.
`npm run bundle`은 위 도구를 포함하는 독립 실행형이다. `build-native-runtime.sh`는 macOS용이다.

초기 사용자용 배포는 macOS 14 이상을 대상으로 한다.
`knu-server-vX.Y.Z` tag를 push하면 `KNU Server Manager macOS release`
workflow가 독립 런타임을 빌드하고 Cloudflare R2에 `KNU-Server-Manager-latest.dmg` 하나를
게시한다. 최신 KNU Server Manager GitHub 릴리스에는 다운로드 링크와 SHA-256을 기록하고,
이전에 자동으로 붙인 링크는 다음 릴리스 게시 후 정리한다. 다른 릴리스 설명과 첨부 파일은 보존한다.
R2 설정을 전혀 등록하지 않은 저장소에서는 GitHub 릴리스에 DMG를 첨부한다.
GitHub의 파일 크기 제한을 넘는 DMG는 조각과 SHA-256 파일로 게시하며, 릴리스 설명에 합치는 명령을 제공한다.
Apple 자격증명이 모두 있으면 Developer ID 서명과 Apple 공증을 수행하고,
없으면 앱을 ad-hoc 서명·무결성 검증한 뒤 `_unsigned.dmg`로 공개한다.
ad-hoc 서명은 Apple이 개발자 신원을 확인하거나 공증한 정식 서명이 아니다. tag 버전은
`server/manager/package.json`과 `src-tauri/tauri.conf.json`의 버전과
일치해야 한다. workflow를 수동 실행하면 서명하지 않은
개발 검증용 DMG만 artifact로 만든다.

R2 버킷은 공개 HTTPS 다운로드 주소를 연결한 Standard 버킷을 사용한다. GitHub 저장소의
**Settings → Secrets and variables → Actions**에 다음 값을 등록한다.

| 구분 | 이름 | 값 |
| --- | --- | --- |
| Variable | `KNU_R2_ACCOUNT_ID` | Cloudflare 계정 ID |
| Variable | `KNU_R2_BUCKET` | 배포 파일을 담을 R2 버킷 이름 |
| Variable | `KNU_R2_PUBLIC_BASE_URL` | 버킷에 연결된 공개 HTTPS 주소 |
| Secret | `KNU_R2_ACCESS_KEY_ID` | 해당 버킷의 Object Read & Write 액세스 키 ID |
| Secret | `KNU_R2_SECRET_ACCESS_KEY` | 해당 버킷의 Secret Access Key |

공개 주소에서 최신 파일 경로에 `Cache-Control: no-store`가 적용되도록 한다. 해당 경로를
강제로 캐시하는 규칙이 있다면 제외한다. 같은 태그의 워크플로를 다시 실행하면 이미 업로드한
파일로 GitHub 릴리스 링크 게시를 재시도한다.

정식 배포에는 다음 GitHub Actions secret이 필요하다.

- `MACOS_CERTIFICATE`: Developer ID Application `.p12`의 base64 문자열
- `MACOS_CERTIFICATE_PASSWORD`: `.p12` 비밀번호
- `APPLE_SIGNING_IDENTITY`: 인증서의 완전한 Developer ID Application 이름
- `APPLE_ID`, `APPLE_APP_SPECIFIC_PASSWORD`, `APPLE_TEAM_ID`: `notarytool` 공증 자격 증명

## Codex 인증

VLM 모델 화면에서 `OpenAI Codex (ChatGPT 계정)`을 고르고 로그인을 누르면
기본 브라우저의 OpenAI device login 페이지가 열립니다. Manager에 표시된
코드를 입력하면 계정이 등록되고, 해당 계정에 열려 있는 Codex 모델을
서버에서 조회해 선택할 수 있습니다. Codex 선택은 현재 OCR·표·이미지 설명
VLM 추출에 적용되며, 공지 구조화·RAG는 기존 서버 LLM 설정을 유지합니다.

Antigravity는 아직 제공자로 추가하지 않았습니다.

## 모델 선택

macOS 독립 실행형의 기본 로컬 구성은 Ollama
`gemma4:12b-mlx`(질문·답변)와 `bge-m3:latest`(1024차원 임베딩)를 사용합니다.
Ollama에서 두 모델을 먼저 설치하면 별도 환경변수 없이 서버를 시작할 수 있습니다.

임베딩은 제공자·모델·출력 차원별 독립 데이터셋으로 보관한다. Manager가 새
데이터셋을 끝까지 생성한 뒤에만 활성 검색 데이터셋을 원자적으로 바꾸므로 생성
중이거나 실패해도 기존 모델이 계속 검색을 담당한다. 완료된 데이터셋은 다시
생성하지 않고 즉시 선택할 수 있으며, 비활성 데이터셋만 개별 삭제할 수 있다.
새 공지가 들어오면 보관 중인 데이터셋도 수집 완료 뒤 백그라운드에서 동기화한다.

출력 차원은 데이터셋마다 다르게 지정할 수 있다. 2,000차원 이하는 모델별 HNSW
부분 인덱스를 사용하고, 그보다 큰 데이터셋은 정확 검색을 사용한다. Qwen3
Embedding처럼 MRL을 지원하는 모델은 저장공간과 검색 속도를 위해 1024차원
출력을 기본 권장한다. 모델 설정 화면의 데이터셋 목록에서 상태, 공지·청크 수,
용량, 검색 방식과 실시간 생성 진행률을 확인할 수 있다.

모델 이름을 직접 입력하지 않습니다. 제공자 선택 시 Manager가 해당 제공자의
모델 API를 조회해 드롭다운을 채웁니다. LM Studio는 `api/v1/models`, Ollama는
`api/tags`를 사용하며 Base URL을 바꾸거나 `목록 새로고침`을 누르면 다시
조회합니다. 로컬 제공자는 앱이 실행 중이어야 하며, 원격 API 제공자는 API key를
입력한 뒤 목록을 새로고침합니다.

### 공지 메타데이터 확인·수정

`notice-v35`는 교육 단계(학부생/대학원생)를 재학 상태(재학생/휴학생/수료생/졸업생)와 독립적으로 정제·저장한다. 두 항목 모두 복수 선택할 수 있고, 교육 단계만 명시됐다고 재학생으로 추론하지 않는다. SQL 대상 행에도 교육 단계를 별도 종류로 저장한다.

공지 상세에서 대상 학과·학년·교육 단계·재학 상태, 일정과 원문 근거를 확인할 수 있다. 저장된 대상·일정이 없으면 없다고 표시한다.
`문서·표·메타데이터 수정 / 승인`에서 게시일과 메타데이터를 수정하거나 대상·일정을 추가·삭제한다. `초안 저장` 후 `변경 반영`(교육과정은 `확인·승인 후 공개`)하면 문서와 메타데이터가 같은 트랜잭션으로 반영된다. 초안 저장만으로 현재 공지나 검색 필터가 바뀌지 않는다. 기존 편집 기록에는 원본과 수정 이력을 보존하며, 메타데이터 필드를 보내지 않는 이전 편집 요청도 기존 값을 보존한다.


`notice-v35`부터 LLM 대상 출력은 JSON Schema의 정수 학년 배열·고정 학과/재학 상태 코드로 제한한다. 관리자 편집도 체크박스·선택식이며 동일한 서버 검증을 적용한다. `전체 대상`, `지정 대상`을 SQL 조회와 같은 의미로 표시한다. 학과 기준은 현재 수집 중인 3개 학과이며 미등록 학과·단과대·복합 조건은 분류값에서 제외한다. 자유문장 지원자격은 정제·편집 분류 필드에서 제거하고 원문에서만 확인한다. 근거 문장은 검증용으로 보존하며 추천 분류값으로 사용하지 않는다. 기존 데이터와 재정제 방법은 [메타데이터 정규화](../api/docs/notice-metadata-normalization.md)를 참조한다.

`notice-v35`부터 신뢰도 점수는 LLM에 요청하지 않고 계산·저장·표시하지 않는다. 상세 화면은 교육 단계 등 같은 필드의 복수 값을 한 줄로 묶고, 동일 원문 근거는 한 번만 표시한다.

`notice-v35`부터 신청·참여 정보 별도 정제와 편집란을 제거한다. 신청 방법·링크·서류·문의처는 원문·첨부에서 확인하며, 접수 중·예정·마감 조회에 사용하는 신청 기간은 계속 정제한다. 과거 신청 정보 테이블과 수정 이력은 보존하지만 새 추출·게시·조회에서는 사용하지 않는다.

`notice-v35`는 대상 범위를 실제 SQL 동작에 맞춰 전체/지정 두 가지로 통일한다. 학과 게시판 공지는 원문 학과 언급이 없어도 출처 학과를 지정하고 편집에서 잠근다. 교육 단계·재학 상태 필터도 목록·키워드·벡터 검색에 연결하며, 제한 값이 없는 항목은 전체에 포함한다.


## Network settings (2026-11-07)

KNU API binds only to `127.0.0.1` and runs HTTP internally. Caddy is the managed HTTPS entry point for the phone app and external MCP clients. The manager starts/stops Caddy alongside the API, preserves worker/database/Redis during API port changes, and restores the previous API/gateway after a failed change. No direct TLS certificate fields, public URL field, or local/LAN access mode remain.

Caddy and its Apache-2.0 license are bundled in the DMG/app. On first launch the manager automatically initializes gateway settings from detected network addresses; users do not run an installer command or download an executable. Build-time preparation verifies pinned official release checksums. There is no phone/development/Tailscale setup feature. Tailscale remains an independently enabled VPN application.

The screen shows the HTTPS app/MCP URLs (default HTTPS port 8443), gateway state and the development root certificate path. Install **only `root.crt`** on the test phone. Android debug builds trust user-installed CAs; release builds retain system trust only. Never disable certificate validation or copy `root.key`. The internal management URL is shown separately and is not a phone connection URL. Automatically generated hosts refresh when the server starts; explicit operator domain settings are preserved. App relocation updates only the executable path, preserving certificate storage.

Gateway configuration is separate from `config/network.json` (internal API port only). Caddy storage under `caddy/` preserves certificates across restarts. Caddy's own admin API is disabled. External `/api/admin/*` requests are blocked both at the gateway and by the API. Proxy metadata is accepted only from the local sidecar, and the internal MCP token cannot authenticate through the gateway, even if the original client is loopback. App/student JWT auth remains required. Streaming is flushed without buffering; document/image links use the requesting HTTPS origin, including in app tool calls.

For production, configure the domain's DNS/network access first and configure the same bundled gateway with the production host and public certificate automation. See [deployment instructions](../deploy/README.md). This changes the gateway configuration and client server address, not the document/search pipeline. No release deployment or physical-phone test is implied by local checks.
