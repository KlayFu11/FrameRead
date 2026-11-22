FROM python:3.12-slim

RUN apt-get update && apt-get install -y --no-install-recommends \
    iproute2 nftables util-linux ffmpeg ca-certificates nodejs \
    && rm -rf /var/lib/apt/lists/* \
    && pip install --no-cache-dir "yt-dlp[default]==2026.10.26" \
    && mkdir -p /etc/netns /task /work

COPY scripts/source-runtime/source_runtime.py /opt/source_runtime.py
COPY scripts/source-runtime/source_worker.py /opt/source_worker.py
COPY scripts/source-runtime/http_budget.py /opt/http_budget.py
COPY scripts/source-runtime/ffmpeg /usr/local/bin/ffmpeg
RUN chmod 755 /usr/local/bin/ffmpeg

ENTRYPOINT ["python", "/opt/source_runtime.py"]
