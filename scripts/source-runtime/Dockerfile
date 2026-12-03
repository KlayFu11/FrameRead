FROM python:3.12-slim

RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt,sharing=locked \
    --mount=type=cache,target=/root/.cache/pip \
    rm -f /etc/apt/apt.conf.d/docker-clean \
    && apt-get -o Acquire::Retries=5 update \
    && (apt-get -o Acquire::Retries=5 install -y --no-install-recommends \
           iproute2 nftables util-linux ffmpeg ca-certificates nodejs \
        || apt-get -o Acquire::Retries=5 install -y --no-install-recommends --fix-missing \
           iproute2 nftables util-linux ffmpeg ca-certificates nodejs) \
    && pip install --retries 5 --timeout 60 "yt-dlp[default]==2026.10.26" \
    && mkdir -p /etc/netns /task /work

COPY scripts/source-runtime/source_runtime.py /opt/source_runtime.py
COPY scripts/source-runtime/source_worker.py /opt/source_worker.py
COPY scripts/source-runtime/http_budget.py /opt/http_budget.py
COPY scripts/source-runtime/ffmpeg /usr/local/bin/ffmpeg
RUN chmod 755 /usr/local/bin/ffmpeg

ENTRYPOINT ["python", "/opt/source_runtime.py"]
