# 내장 문서 인식 모델

Codmes와 KNU는 MinerU Pro를 내장 문서 추출 엔진으로 제공한다.
모델은 `opendatalab/MinerU2.5-Pro-2605-1.2B`, 리비전은
`08aaea840498d49ce16247b6263196cf02814885`로 고정한다.

## 설치와 실행

- 배포 패키지를 만들 때 OCR 실행 라이브러리와 모델 가중치를 함께 준비한다.
  모델 준비에 실패하면 패키징을 중단한다.
- 모델은 추출 실행기 옆의 `models/mineru/<revision>/`에 포함한다.
  Hub 캐시의 심볼릭 링크는 실제 파일로 복사하므로 다른 컴퓨터로 옮겨도 동작한다.
- 모델·처리기·토크나이저·원본 모델 설명 파일을 포함하며 파일별 크기와 SHA256을
  `model-manifest.json`에 기록한다. 패키징 중에는 전체 체크섬을 검증한다.
- 실행 시 동봉된 모델을 우선 사용한다. 동봉 디렉터리가 손상되면 오류를 보고하고
  다른 캐시를 찾아 정상 설치처럼 표시하지 않는다. 일반 조회는 크기·리비전을 확인한다.
- OCR 중 모델·의존 라이브러리를 다운로드하거나 pip로 설치하지 않는다.
  모델 로딩에도 `local_files_only=True`를 사용한다.
- 모델 파일은 설치되어 있어도 RAM/GPU에는 OCR 작업 시에만 올린다.
  작업 종료 후 모델·캐시를 해제하고 자식 프로세스를 종료한다.

## 개발 환경

- Codmes: `npm run runtime:bootstrap`에서 문서 라이브러리와 모델 캐시를 준비한다.
- KNU: `server/manager`의 `npm run setup:dev`에서 모델 캐시까지 자동 준비한다.
- 개발 환경은 완료된 고정 리비전 캐시를 재사용한다. 처음 준비할 때는 네트워크가 필요하다.
- `scripts/prepare-document-model.mjs`가 공통 준비 호출을 담당한다.
  실제 복사·검증은 양쪽의 동일한 `mineru_runtime.py`가 수행한다.

## 관리자 화면과 API

KNU 모델 설정에는 사용자가 변경할 항목이 없는 내장 문서 추출 안내 카드를 표시하지 않는다.
문서 추출 상태 API는 진단용으로 유지하고, 추출 실패는 기존 수집 결과와 로그에 보고한다.
별도 OCR 모델 준비 버튼과 `/api/admin/settings/document-model/prepare`는 제거한다.
상태 조회·종료 시 메모리 해제는 유지한다. 일반 채팅 provider 선택과 분리한다.

## 실행 엔진

- Apple Silicon macOS는 공식 `mlx-engine`을 사용한다. `mlx==0.32.4`,
  `mlx-vlm==0.7.12`를 macOS arm64에서만 설치한다.
- Intel macOS와 Windows/Linux는 기존 PyTorch/Transformers 실행을 유지한다.
- Apple Silicon용 설치에는 Torch·Torchvision·Accelerate를 포함하지 않는다.
  기존 Codmes 관리 Python 환경도 bootstrap 시 이 패키지를 제거하고 의존성을 검사한다.
  PDF 본문·표와 Office/HWP 구조 추출기는 그대로 유지하며, 이 파서들은 Torch를 요구하지 않는다.
- KNU의 로컬 BGE 리랭커도 Apple Silicon에서는 MLX로 실행한다. 기존 원본 가중치와
  토크나이저를 사용하며 다른 OS와 Intel Mac에서는 기존 CrossEncoder를 사용한다.
- MLX의 연산용 메모리 재사용 캐시는 256MiB로 제한한다. 이는 OCR 답변 캐시나
  프로세스 전체 RAM 상한이 아니다. 페이지 작업 프로세스가 종료되면 캐시도 해제된다.
- 같은 고정 리비전의 원본 BF16 가중치를 사용한다. MLX용 양자화 모델이나
  별도 변환 가중치를 받지 않는다. 공식 호환 로더는 임시 설정만 준비한다.
- 양쪽 엔진은 같은 영역별 추출·표 후처리와 시간 제한·반복 생성 감지를 사용한다.
  끝나지 않은 응답은 성공으로 저장하지 않는다. MLX 설치 누락 시 Torch로 몰래 전환하지 않는다.
- 설치·개발 준비 과정은 `--check-runtime`으로 선택된 엔진의 라이브러리 import까지 확인한다.

## 메모리 확인

Apple Silicon Mac은 CPU와 GPU가 통합 메모리를 공유한다. MLX에서는 원본 BF16을 사용한다.
기존 PyTorch 경로는 CUDA → MPS → CPU 순으로 선택하며 CPU에서는 FP32,
지원되는 MPS/CUDA에서는 BF16을 사용하므로 사용량이 같지 않다.
모델 파일 약 2.33GB는 실행 RAM 사용량과 다르다.

2026-11-16의 작은 문서 OCR 시험에서 MPS 프로세스의 최대 footprint는 약 4.07GB였다.
같은 Mac에서 GPU 선택을 끄고 기존 CPU/FP32 경로로 실행한 시험도 성공했다.
CPU 최대 RSS는 약 7.34GB, 최대 footprint는 약 5.94GB였다. 두 지표는 합산하지 않는다.
동일한 Python 3.11 환경에서 모델 로딩을 포함한 시간은 MPS 24.7초, CPU 27.5초였다.
다만 이 전체 시간에는 프로세스·라이브러리 초기화와 종료도 포함된다.
실제 `model.generate` 호출 시간 합계는 MPS 3.9초, CPU 20.7초로 약 5.3배 차이였다.
준비 비용과 캐시 상태가 다른 단발 전체 시간만으로 CPU/GPU 속도를 비교하지 않는다.
짧은 글자를 읽는 시험이므로 전체 PDF의 속도나 복잡한 문서의 최소 RAM 사양을 뜻하지 않는다.
배포 경로를 옮기고 빈 Hub 캐시·네트워크 차단 상태에서 양쪽 추출기를 시험했다.
시험 결과는 KNU `output/mineru-bundled-20261116/`에 저장한다.

이후 같은 세 자료를 설정별 3회씩 비교한 36회 시험에서, MLX 256MiB 제한은
세 페이지 처리 시간 38.7초·최대 footprint 4.19GB, PyTorch MPS는 50.1초·4.10GB였다.
시간은 페이지별 평균을 합산한 모델 로딩 포함 값이며 캐시 끄기는 39.6초·4.18GB였다.
실측 원자료는 KNU `output/pdf/mineru-mps-mlx-20261116/cache-benchmark/`에 있다.
