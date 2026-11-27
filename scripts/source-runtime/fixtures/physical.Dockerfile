ARG SOURCE_RUNTIME_IMAGE=frameread-source:s12
FROM ${SOURCE_RUNTIME_IMAGE}
RUN mv /opt/source_worker.py /opt/source_worker_impl.py
COPY scripts/source-runtime/fixtures/physical_worker.py /opt/source_worker.py
COPY scripts/source-runtime/fixtures/physical_origin.py /proof/physical_origin.py
