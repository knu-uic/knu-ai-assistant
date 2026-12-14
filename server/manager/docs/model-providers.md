# 모델 제공자 관리

Codmes와 KNU 서버매니저의 기존 provider 선택란에서 모델 실행 프로그램을 관리한다.
KNU에서 기본 모델 파일은 **AI 모델 준비** 팝업에서 따로 선택해 받는다.

## 화면과 동작

- Codmes: 서버 설정 → 프로필별 로컬 모델 설정 → 제공자.
- KNU: 모델 설정의 기존 채팅·공지 정제·임베딩 제공자 선택란.
- Ollama·LM Studio·vLLM을 선택하면 해당 프로그램의 설치·연결 상태를 확인한다.
  미설치일 때만 그 선택란 옆에 `다운로드` 버튼을 표시한다. 설치된 서버가 중지되어
  있으면 작은 실행 버튼을 표시한다. vLLM 실행에는 기존 모델 필드의 값을 사용한다.
- 연결 상태는 선택란과 펼친 목록의 각 항목 오른쪽에 얇은 세로 막대로 표시한다.
  연결됨은 초록, 연결 안 됨은 빨강, 확인 중은 회색이다. 목록을 열면 로컬 제공자들을
  조회하며 프로그램 설치·실행이나 설정 저장은 하지 않는다. 키보드 탐색과 Escape 닫기를 지원한다.
  선택한 제공자는 입력된 서버 주소·키를 확인하고, 다른 로컬 제공자는 기본 주소를 확인한다.
- KNU는 모델 설정을 보는 동안 선택한 로컬 제공자를 4초마다 확인한다. 목록을 펼쳐 둔 동안에는 지원하는 로컬 제공자의 상태도 갱신한다.
- KNU의 외부 API와 Codex Auth는 선택 시 모델 목록 조회 결과로 연결 상태를 표시한다. 연결 정보를 바꾸거나 모델 목록을 새로고침하면 다시 확인한다.
- KNU의 **모델 설정**에는 임베딩, 리랭커, 문서 인식, 공지 정제, 학생 대화 탭이 있다. 임베딩, 리랭커, 문서 인식 탭에서 해당 모델을 다운로드할 수 있다. 서버 주소·API 키·문서 분할 설정은 고급 설정에서 열 수 있다.
- 별도의 프로그램 목록이나 모델 관리 펼침 화면은 없다. 기존 주소·API 키·모델 입력을 재사용한다.
- 조회만으로 프로그램 설치·서버 시작·작업별 설정 저장을 수행하지 않는다.
  다운로드의 진행률·취소·오류는 해당 필드 아래에 표시한다.
- 프로그램 다운로드 후 KNU의 해당 제공자를 사용하는 기존 모델 선택 목록을 새로 읽는다.
  모델 다운로드 자체가 채팅·정제·임베딩 설정을 바꾸지는 않는다.

## 설치가 필요한 제공자

| 제공자 | 설치 또는 연결 |
|---|---|
| Ollama | 직접 모델을 실행할 컴퓨터에 공식 CLI 설치 |
| LM Studio | 직접 모델을 실행할 컴퓨터에 공식 llmster 설치 |
| vLLM | 지원되는 GPU 환경에 전용 Python 환경과 추론 엔진 설치 |
| Codex Auth | 앱에 포함된 연결 모듈로 계정 로그인, 별도 모델 엔진 설치 없음 |
| OpenAI·Gemini API | 기존 API 키·모델 설정, 별도 모델 엔진 설치 없음 |

세 프로그램을 모두 설치할 필요는 없다. KNU의 기존 Codex 로그인·API 설정을 유지한다.
Codmes의 Codex Auth·API 설정은 기존 클라이언트 모델 설정을 사용한다.

## 자동 설치 범위

| 프로그램 | macOS | Windows | Linux |
|---|---|---|---|
| Ollama | x64/ARM64 공식 CLI 압축 파일 | x64/ARM64 공식 포터블 압축 파일 | x64/ARM64 공식 CLI 압축 파일 |
| LM Studio / llmster | Apple Silicon 공식 스크립트 | x64/ARM64 공식 PowerShell 스크립트 | x64/ARM64 공식 스크립트 |
| vLLM | Apple Silicon·macOS 15 이상: vLLM-Metal | 네이티브 자동 설치 미지원 | NVIDIA 드라이버가 있는 x64/ARM64: CUDA |

지원 요건은 [Ollama](https://docs.ollama.com/quickstart),
[LM Studio](https://lmstudio.ai/docs/app/system-requirements),
[vLLM](https://docs.vllm.ai/en/latest/getting_started/installation/gpu/),
[vLLM-Metal](https://docs.vllm.ai/projects/vllm-metal/en/latest/installation/)을 따른다.
드라이버·WSL 설치나 재부팅은 자동 수행하지 않는다.

실행 파일은 관리형 설치 기록·PATH·공식 사용자별 설치 경로에서 찾는다.
기존 설치는 재사용한다. 새 Ollama·vLLM은 양쪽 앱이 공유하는 사용자 전용 폴더에
설치하며 시스템 Python·기존 프로그램을 덮어쓰지 않는다.

- macOS: `~/Library/Application Support/LocalModelRuntimes`
- Windows: `%LOCALAPPDATA%/LocalModelRuntimes`
- Linux: `${XDG_DATA_HOME:-~/.local/share}/local-model-runtimes`

LM Studio는 공식 스크립트의 `.lmstudio` 경로를 사용한다. Ollama·uv·vLLM의 GitHub
파일은 공식 릴리스의 SHA256과 대조한다. 제공자별 설치 잠금을 사용하며 검증된
설치만 기록한다. 실패 시 이번 설치의 미완료 폴더를 정리한다. 공유 캐시는 재사용한다.
vLLM-Metal은 릴리스가 지정한 코어 휠·Torch 요구사항과 Metal 활성화를 확인한다.
Linux vLLM은 NVIDIA 드라이버와 설치 후 CUDA를 확인한다.

프로그램 관리는 로컬 루프백 주소를 대상으로 한다. 기존 KNU 채팅 API의
Ollama/LM Studio 주소 제한도 유지한다. 원격 지원은 별도의 검증 확장이 필요하다.

## 기존 설정과 안전장치

Codmes 프로필 PIN은 기존 프로필 인증으로 확인하며 관리자 권한으로 우회하지 않는다.
설정 요청 후 임시 세션을 해제한다. 채팅과 검색 설정 API를 재사용하고 임베딩은
현재 저장소의 1024차원을 검사한다. 선택한 작업만 검사 후 저장한다.

KNU의 기존 임베딩 데이터셋 생성·교체 절차를 유지한다. 새 데이터셋이 준비되기 전에는
기존 검색 모델을 사용한다. KNU에서 지원하지 않는 vLLM 임베딩 선택지는 추가하지 않는다.
압축 요약은 현재 채팅 모델을 공유하며, 별도 그림 설명용 VLM 설정을 추가하지 않는다.

MinerU Pro는 사용자 선택 provider와 별개인 내장 문서 인식 엔진이다.
OCR 모델은 앱의 **모델 설정**에서 다운로드할 수 있다. 자세한 내용은 [문서 모델](document-model.md)을 참고한다.

## 공통 코드·검증

`packages/model-providers`는 Node 표준 라이브러리 기반 설치·조회 실행기, 선택란 연결부,
Codmes 설정 바인딩, 취소 가능한 Rust 연결부를 제공한다.
`node scripts/sync-model-providers.mjs <KNU root>`로 KNU 복사본과 해시를 갱신한다.
KNU 설치 패키지는 `server/api/shared/model_providers/`에 실행기를 포함한다.
추가 npm 런타임 의존성은 없다.

검증에는 공식 파일을 이용한 Mac의 Ollama 설치·서버 응답 및 vLLM-Metal 설치·GPU
인식 시험을 기반으로, 선택란의 무설치 조회·다운로드 상태·메뉴 이동·취소·실패 복구,
실제 격리된 Codmes HTTP 설정 저장, 양쪽 빌드·네이티브 검사·KNU 패키징 검사를 포함한다.
Windows/Linux 실기기 설치 및 vLLM 모델 추론은 설치 시험 범위에 포함하지 않았다.
전체 저장소의 모든 검사 통과를 의미하지 않는다.
