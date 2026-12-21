# 多阶段构建：使用官方 Maven + Temurin JDK 21 镜像编译，运行时仅保留 JRE 21 与媒体/OCR 工具。
FROM maven:3.9.9-eclipse-temurin-21 AS builder
WORKDIR /build

COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -DskipTests \
        -Daether.connector.requestTimeout=60000 \
        -Daether.transport.http.retryHandler.count=5 \
        package \
    && cp "$(ls target/*.jar | grep -v '\.original$' | head -n 1)" /build/app.jar

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app

RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt,sharing=locked \
    rm -f /etc/apt/apt.conf.d/docker-clean \
    && apt-get -o Acquire::Retries=5 update \
    && (apt-get -o Acquire::Retries=5 install -y --no-install-recommends \
           ffmpeg \
           tesseract-ocr \
           tesseract-ocr-eng \
           tesseract-ocr-chi-sim \
           curl \
           ca-certificates \
        || apt-get -o Acquire::Retries=5 install -y --no-install-recommends --fix-missing \
           ffmpeg \
           tesseract-ocr \
           tesseract-ocr-eng \
           tesseract-ocr-chi-sim \
           curl \
           ca-certificates)

COPY --from=docker:27-cli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=builder /build/app.jar /app/app.jar

ENV SERVER_ADDRESS=0.0.0.0 \
    SERVER_PORT=9090 \
    OCR_COMMAND=tesseract \
    TZ=Asia/Shanghai

EXPOSE 9090

HEALTHCHECK --interval=10s --timeout=5s --start-period=45s --retries=12 \
    CMD curl -fsS "http://127.0.0.1:${SERVER_PORT:-9090}/health" || exit 1

ENTRYPOINT ["java", "-Duser.timezone=Asia/Shanghai", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
