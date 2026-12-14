<h1 align="center">KNU PICK · KNU AI Assistant</h1>

<p align="center"><strong>국립공주대학교의 공지, 시간표, 강의와 과제를 한곳에서.</strong></p>

<p align="center">
  <a href="#다운로드">다운로드</a> ·
  <a href="#실행-화면">실행 화면</a> ·
  <a href="#주요-기능">주요 기능</a> ·
  <a href="#구현-흐름">구현 흐름</a> ·
  <a href="#개발-상태">개발 상태</a> ·
  <a href="#로컬에서-실행하기">로컬 실행</a>
</p>

학교 홈페이지와 학과 사이트에서는 공지를, 통합정보시스템에서는 시간표와 성적을, LearningX에서는 강의와 과제를 확인해야 합니다. KNU PICK은 이 자료를 한 앱에 모아 마감이 가까운 할 일을 보여주고, 공지나 교과과정에 관한 질문에는 확인할 수 있는 원본을 함께 제공합니다.

**KNU PICK**은 학생이 사용하는 Android 앱입니다. **KNU Server Manager**는 운영자가 서버, 공지 수집, 검색 모델과 저장 데이터를 관리하는 데스크톱 앱입니다.

## 다운로드

| 앱 | 설치 파일 | 사용 환경 |
| --- | --- | --- |
| KNU PICK | [Android 0.2.0 릴리스](https://github.com/knu-uic/knu-ai-assistant/releases/tag/knu-pick-v0.2.0) | Android 8.0 이상. 설치 후 운영자가 제공한 HTTPS KNU 서버 주소를 입력합니다. |
| KNU Server Manager | [macOS 0.4.0 릴리스](https://github.com/knu-uic/knu-ai-assistant/releases/tag/knu-server-v0.4.0) | Apple Silicon · macOS 14 이상. 설치 파일과 SHA-256 확인 방법은 릴리스 설명에 있습니다. |

## 실행 화면

### KNU PICK · Android

<table>
  <tr>
    <td align="center"><strong>홈 · 맞춤 공지와 할 일</strong></td>
    <td align="center"><strong>메뉴 · 시간표부터 상담까지</strong></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/readme-media/knu-pick-home.webp" width="300" alt="KNU PICK 홈의 AI 열기, 맞춤 공지, 과제와 강의 마감"></td>
    <td align="center"><img src="docs/readme-media/knu-pick-menu.webp" width="300" alt="KNU PICK의 공지, 대학생활, 시간표, 강의, 성적, 취득학점, 상담 메뉴"></td>
  </tr>
</table>

<table>
  <tr>
    <td align="center"><strong>과제 상세와 파일 제출</strong></td>
    <td align="center"><strong>LMS 쪽지함과 읽지 않은 쪽지</strong></td>
    <td align="center"><strong>수업 마감과 개인 일정 캘린더</strong></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/release-media/android-assignment.png" width="250" alt="과제 마감과 제출 상태, 과제 안내, 파일 첨부 및 제출 버튼"></td>
    <td align="center"><img src="docs/release-media/android-inbox.png" width="250" alt="과목별 쪽지와 안 읽은 메시지 개수가 표시된 LMS 쪽지함"></td>
    <td align="center"><img src="docs/release-media/android-calendar.png" width="250" alt="월간 캘린더에 함께 표시된 개인 일정과 LMS 과제 마감"></td>
  </tr>
</table>

[▶ Android 앱 시연 영상 · MP4](docs/readme-media/knu-pick-demo.mp4) · 장학 공지를 골라 상세 화면을 엽니다.

[모바일 프로그래밍 발표 슬라이드 · HTML](docs/knu-pick-mobile-class-slide.html) · HTML 파일을 내려받아 브라우저에서 열면 발표 자료와 시연을 볼 수 있습니다.

<details>
<summary>영상 미리보기</summary>

<img src="docs/readme-media/knu-pick-preview.gif" width="290" alt="장학 카테고리로 공지 목록을 좁히고 신청 안내를 여는 영상">

</details>

### KNU Server Manager · macOS

<table>
  <tr>
    <td align="center"><strong>서버 대시보드</strong></td>
    <td align="center"><strong>MCP 및 하네스 도구 카탈로그</strong></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/readme-media/server-manager-dashboard.webp" width="430" alt="API, Worker, PostgreSQL, Redis 실행 상태를 보여주는 서버 대시보드"></td>
    <td align="center"><img src="docs/readme-media/server-manager-tools.webp" width="430" alt="KNU MCP와 KNU PICK 하네스 도구 목록 및 문서 검색 도구의 입력 스키마"></td>
  </tr>
</table>

<img src="docs/release-media/manager-model-setup.png" width="560" alt="임베딩, 리랭커, 문서 인식 모델을 선택하고 설치 상태를 확인하는 서버매니저의 AI 모델 준비 화면">

[▶ 서버매니저 시연 영상 · MP4](docs/readme-media/server-manager-demo.mp4) · 서버 상태를 확인하고 문서 검색 도구의 입력 스키마를 엽니다.

<details>
<summary>영상 미리보기</summary>

<img src="docs/readme-media/server-manager-preview.gif" width="700" alt="서버 대시보드에서 도구 카탈로그로 이동해 문서 검색의 JSON 입력 스키마를 여는 영상">

</details>

## 주요 기능

| 화면 | 할 수 있는 일 |
| --- | --- |
| **홈과 공지** | 학교·학과 공지를 검색하고 장학, 수강, 취업, 공모전 등으로 좁혀 봅니다. 관심 키워드와 학과·학년에 맞는 공지를 모아 보고, 마감일과 원문·첨부파일을 확인합니다. 관심 공지 알림도 설정할 수 있습니다. |
| **강의와 과제** | 수강 과목의 주차 자료·과제·공지와 포털 리포트를 확인합니다. Canvas에서 허용한 과제는 파일을 제출하고 제출 코멘트를 남길 수 있습니다. 지원되는 클래식 퀴즈는 답안 저장과 제출까지 앱에서 할 수 있습니다. |
| **LMS 쪽지** | 받은 쪽지와 보낸 쪽지, 읽지 않은 메시지를 확인합니다. 수강 과목에서 수신자를 찾아 쪽지를 작성하거나 답장하고 첨부를 엽니다. |
| **학사와 일정** | 학기별 시간표·성적·취득학점을 확인합니다. 월간 캘린더에는 강의·과제 마감과 포털 리포트, 기기에 저장한 개인 일정 및 할 일이 함께 표시됩니다. 대학생활 메뉴에서 교과과정·학사 안내 원본을 열 수 있습니다. |
| **상담** | 학과·지도/멘토 교수에게 상담을 신청하거나 교수 이름으로 검색합니다. 기간별 내역에서 신청 내용·답변을 확인하고 취소 가능한 신청은 학교 포털에서 취소할 수 있습니다. |
| **AI 채팅** | 서버에서 제공하는 학교 모델이나 개인 Codex 계정, OpenAI·Gemini API 키로 질문합니다. 공지·과제·강의 제목을 누르면 해당 상세 화면으로 이동할 수 있습니다. 답변이 완성되면 도구 사용 기록은 접혀서 표시되며, 대화를 다시 열어도 조회 과정과 답변을 확인할 수 있습니다. |
| **서버 운영** | macOS 매니저에서 API와 작업 워커를 실행하고 게시판별 수집 범위·주기를 설정합니다. 관리형 LibreOffice를 준비하고 임베딩·리랭커·문서 인식 모델의 설치 상태와 다운로드 진행률을 확인할 수 있습니다. |

AI 채팅에서는 **“장학금 신청에 필요한 서류가 뭐야?”**, **“이번 주에 남은 과제랑 강의 알려줘”**, **“내 입학년도 기준 전공필수 과목이 뭐야?”**처럼 물어볼 수 있습니다.

## 구현 흐름

### 공지와 첨부파일을 수집하고 검색합니다

1. **수집** — Python의 Playwright와 Beautiful Soup으로 학교·학과 게시판에서 공지 본문과 첨부를 가져옵니다. Redis와 ARQ가 예약 및 수동 수집 작업을 워커에 전달합니다.
2. **구조화** — HWP/HWPX는 rhwp, PDF는 PyMuPDF, Office 문서는 LibreOffice UNO 등을 사용해 본문·표를 추출합니다. 공지 메타데이터와 원문 근거, 의미 검색용 벡터를 PostgreSQL과 pgvector에 저장합니다.
3. **제공** — FastAPI가 필터와 마감일을 적용해 목록을 제공합니다. 조건에 맞는 새 관심 공지는 Firebase Cloud Messaging(FCM)으로 Android에 알립니다.

[수집 구조와 문서 처리 상세](server/api/docs/architecture.md)

### 포털과 LMS를 연결하고 마지막 조회 결과를 보여줍니다

Android 화면은 Kotlin과 Compose Multiplatform으로 만들었습니다. 앱을 열면 저장된 홈을 먼저 보여주고, 통합정보시스템은 백그라운드 WebView에서 연결을 준비합니다. 시간표·성적·상담처럼 포털을 사용하는 메뉴는 같은 로그인 세션의 Webcrea 탭을 필요한 시점에 재사용합니다.

앱은 포털과 LMS를 백그라운드에서 함께 조회하고 준비된 자료부터 표시합니다. 학적·시간표·성적·취득학점은 데이터 항목별 조회 시각으로 KNU 서버와 맞춥니다. Android WorkManager는 LMS의 주기 갱신을 15분 간격으로 예약하며 실제 실행 시점은 기기의 네트워크와 절전 상태에 따라 달라집니다. 상담은 사용자가 조회할 때 가져오고 마지막 조회 결과를 학생별 기기 캐시에 저장합니다.

기기에서 자동 재연결에 쓰는 인증 정보와 학사 캐시는 Android Keystore 키로 암호화합니다. 웹·앱 채팅의 서버 재인증에는 학번별로 암호화하고 보관 기한을 둔 별도의 학교 자격 증명을 사용할 수 있습니다.

[Android 실행 및 학교 연동 상세](client/mobile/README.md)

### AI가 질문에 필요한 자료를 찾습니다

| 질문 | 조회 방식 |
| --- | --- |
| 최근 공지, 장학 공지 건수, 교과과정 원본 | `knu_documents_lookup`에서 공지는 날짜·분류·상태로 좁히고, 교과과정은 학과·입학연도로 조회합니다. |
| 장학 신청 서류, 전공필수·학점 요건 | `knu_documents_search`에서 키워드와 벡터 검색으로 후보를 찾고 리랭커로 관련성 순서를 조정합니다. 첨부의 원본 페이지나 표가 필요하면 공통 `documents_read` 도구를 사용합니다. |
| 남은 과제·강의, 이번 학기 수강 정보 | `knu_tasks_list`와 `knu_student_data_get`에서 로그인한 학생의 할 일과 학사 자료를 조회합니다. 할 일 조회는 LMS와 포털 리포트의 갱신 시각을 따로 확인하고, 필요한 출처를 갱신합니다. |

학교 전용 기능은 FastMCP를 통해 공개합니다. KNU PICK의 채팅 엔진은 MCP 도구와 범용 문서·이미지 도구를 함께 사용할 수 있습니다. FastAPI는 진행 상태와 답변을 SSE로 전달하고, 도구 시작·완료와 답변을 발생한 순서대로 저장합니다. 답변에 연결된 공지·과제·강의는 Android 내부 상세 화면에서 열 수 있습니다.

[대화 저장과 컨텍스트 관리](docs/chat-context.md) · [외부 MCP 연결](server/api/docs/prod-run.md#외부-mcp-연결)

### 서버매니저에서 실행과 수집을 관리합니다

Tauri·Rust와 TypeScript로 만든 데스크톱 앱이 PostgreSQL·Redis·FastAPI·ARQ Worker의 실행 상태를 관리합니다. **도구** 화면에는 서버가 공개한 **KNU MCP**와 KNU PICK 채팅 엔진이 사용하는 **하네스 전용 도구**가 각각 표시됩니다. 도구를 선택하면 설명과 JSON 입력 스키마를 확인할 수 있습니다.

[서버매니저 개발 및 운영 안내](server/manager/README.md)

## 개발 상태

| 대상 | 상태 |
| --- | --- |
| **KNU PICK Android** | 공개 배포 · Android 8.0(API 26) 이상 |
| **KNU Server Manager macOS** | 공개 배포 · Apple Silicon · macOS 14 이상 |
| **KNU Server Manager Windows** | **개발 중** · 네이티브 실행과 패키징 작업 진행 |
| **KNU Server Manager Linux** | **개발 중** |
| **KNU PICK 웹** | **개발 중** · React/Vite 기반 개발 화면 |

외부 데스크톱 클라이언트에서는 [Codmes KNU 플러그인](https://github.com/knu-uic/codmes-plugin-knu)으로 같은 KNU MCP에 연결할 수 있습니다.

## 로컬에서 실행하기

### 1. 서버매니저 · macOS

Node.js 22 이상, Rust/Cargo, Xcode Command Line Tools가 필요합니다. 첨부 문서 처리에는 LibreOffice를 사용합니다. 저장소 루트에서 아래 명령을 실행한 뒤, 매니저 대시보드에서 **서버 실행**을 누릅니다.

```sh
cd server/manager
npm run setup:dev
npm run tauri dev
```

API와 워커를 별도로 실행하려면 [서버 개발 가이드](server/api/docs/dev-run.md)를 참고하세요. 운영 환경은 [서버 배포 가이드](server/api/docs/prod-run.md)에 설명되어 있습니다.

### 2. KNU PICK · Android

Android Studio에서 `client/mobile`을 열고 `androidApp`을 기기 또는 에뮬레이터에서 실행합니다. 앱 설정에서 기기에서 접근 가능한 KNU 서버 주소를 지정합니다. 디버그 APK만 빌드할 수도 있습니다.

```sh
cd client/mobile
./gradlew :androidApp:assembleDebug
```

[Android 상세 설정과 서버 연결](client/mobile/README.md#실행)

## 저장소 구조

```text
client/
└── mobile/        KNU PICK Android 앱과 Kotlin·Compose 공유 코드
server/
├── api/           인증, API·MCP, 공지 수집·검색, 포털·LMS 연동
├── manager/       KNU Server Manager 데스크톱 앱과 실행 환경
└── deploy/        서버 배포 설정
docs/              프로젝트 문서와 README 시연 자료
```
