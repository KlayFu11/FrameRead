ARG SOURCE_RUNTIME_IMAGE=frameread-source:2026.10.26
FROM ${SOURCE_RUNTIME_IMAGE}
RUN mv /opt/source_worker.py /opt/source_worker_impl.py
COPY scripts/source-runtime/fixtures/subtitle_worker.py /opt/source_worker.py
