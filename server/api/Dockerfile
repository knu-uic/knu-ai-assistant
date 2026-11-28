FROM postgres:16 AS database-tools

FROM rust:1.93.1-slim-bookworm AS rhwp-builder
WORKDIR /opt/rhwp
COPY third_party/rhwp .
RUN echo "3de7f37c13703a5718d02f81790fa710040a7f508c0765e17cacbee54c193519  upstream.tar.gz" | sha256sum -c - \
    && mkdir -p build/upstream \
    && tar -xzf upstream.tar.gz -C build/upstream \
    && cargo build --release --locked

FROM python:3.12-slim AS office-builder
RUN apt-get update && apt-get install -y --no-install-recommends default-jdk-headless \
    && rm -rf /var/lib/apt/lists/*
RUN apt-get update && apt-get install -y --no-install-recommends libreoffice-writer libreoffice-calc libreoffice-impress libreoffice-java-common && rm -rf /var/lib/apt/lists/*
RUN pip install --no-cache-dir psutil olefile
COPY office_engine /opt/office_engine
RUN PYTHONPATH=/opt python -m office_engine.prepare

FROM python:3.12-slim

WORKDIR /app


ENV HF_HOME=/root/.cache/huggingface \
    PADDLE_PDX_MODEL_SOURCE=BOS \
    PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK=True

# 시스템 패키지:
#   - fonts-noto-cjk: PDF 안에 한글 폰트가 임베드 안 돼 있을 때 렌더링 깨짐 방지
#   - default-jre-headless: LibreOffice UNO 어댑터용 Java 런타임
#   - postgresql-client: DB-only 공지 백업/이전 및 기존 파일 자동 마이그레이션
# playwright는 아래에서 --with-deps로 자체 시스템 의존성을 설치하므로 여기서는 PDF 쪽만 챙긴다.
RUN apt-get update && apt-get install -y --no-install-recommends \
        fonts-noto-cjk \
        fonts-carlito \
        fonts-liberation \
        libreoffice-writer \
        libreoffice-impress \
        libreoffice-calc \
        libreoffice-java-common \
        default-jre-headless \
        postgresql-client \
        libgomp1 \
    && rm -rf /var/lib/apt/lists/*

# Match the native manager's PostgreSQL 16 archive reader. A newer pg_dump
# can create custom archives that the bundled older pg_restore cannot read.
COPY --from=database-tools /usr/lib/postgresql/16/bin/pg_dump /usr/local/bin/pg_dump
COPY --from=database-tools /usr/lib/postgresql/16/bin/pg_restore /usr/local/bin/pg_restore

# 파이썬 패키지 설치
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# playwright 브라우저 + 시스템 의존성 설치 (크롬리움만)
RUN python -m playwright install --with-deps chromium

# 앱 소스 복사. 기본 이미지는 Playwright·문서 추출이 필요한 ARQ 워커용이다.
COPY . .
COPY --from=office-builder /opt/office_engine/build /app/office_engine/build
COPY --from=rhwp-builder /opt/rhwp/target/release/knu-hwp-reader /app/third_party/rhwp/build/knu-hwp-reader

# ARQ 워커 실행
CMD ["arq", "workers.arq_worker.WorkerSettings"]
