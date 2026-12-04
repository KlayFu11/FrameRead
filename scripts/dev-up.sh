#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

if [[ ! -f .env ]]; then
  cp .env.example .env
  echo "Created .env. Configure model credentials and replace example passwords before startup."
  exit 1
fi

set -a
# shellcheck disable=SC1091
source .env
set +a

# 配置加载后再固定 S12 目标，避免 .env 覆盖父入口已核对的 Engine/project。
if [[ "${1:-}" == --s12 ]]; then
  [[ "${WSL_DISTRO_NAME:-}" == FrameRead-S12 && "$ROOT_DIR" != /mnt/* ]] || {
    echo 'S12 requires its dedicated Linux checkout' >&2; exit 1;
  }
  export DOCKER_HOST=unix:///var/run/docker.sock
  unset DOCKER_CONTEXT DOCKER_TLS_VERIFY DOCKER_CERT_PATH
  export DOCKER_CONFIG="$ROOT_DIR/runtime/s12/docker-config"
  export COMPOSE_PROJECT_NAME=frameread-s12
fi

if [[ -n "${FFMPEG_DIR:-}" ]]; then export PATH="$FFMPEG_DIR:$PATH"; fi
for command in docker curl java node ffmpeg ffprobe "${OCR_COMMAND:-tesseract}"; do
  command -v "$command" >/dev/null || { echo "Missing required command: $command" >&2; exit 1; }
done
ocr_languages="$("${OCR_COMMAND:-tesseract}" --list-langs)"
for language in eng chi_sim; do
  grep -Fxq "$language" <<<"$ocr_languages" || { echo "Missing OCR language: $language" >&2; exit 1; }
done

for variable in \
  DB_PASSWORD MYSQL_ROOT_PASSWORD REDIS_PASSWORD MINIO_SECRET_KEY QDRANT_API_KEY; do
  value="${!variable:-}"
  if [[ -z "$value" || "$value" == change-* ]]; then
    echo "Set a non-example value for $variable in .env" >&2
    exit 1
  fi
done

# 显式空值与 Spring 配置一致，不回退到旧供应商。
llm_key="${LLM_API_KEY-${SILICONFLOW_API_KEY:-}}"
[[ -n "${llm_key//[[:space:]]/}" ]] || { echo 'Configure LLM_API_KEY or SILICONFLOW_API_KEY' >&2; exit 1; }
asr_key="${ASR_API_KEY-${SILICONFLOW_API_KEY:-}}"
if [[ -z "${asr_key//[[:space:]]/}" ]]; then echo 'ASR is disabled: no effective ASR credential.' >&2; fi

if [[ ! -d mysql/data/mysql && "${DB_USERNAME:-}" != "${MYSQL_APP_USER:-dovideo}" ]]; then
  echo "DB_USERNAME and MYSQL_APP_USER must match for a fresh database." >&2
  exit 1
fi

java_version="$(java -version 2>&1 | awk -F '"' '/version/ { print $2; exit }')"
java_major="${java_version%%.*}"
[[ "$java_major" == "1" ]] && java_major="$(cut -d. -f2 <<<"$java_version")"
node_major="$(node --version | sed 's/^v//' | cut -d. -f1)"
(( java_major >= 21 )) || { echo "JDK 21+ is required; found $java_version" >&2; exit 1; }
(( node_major >= 22 )) || { echo "Node.js 22+ is required; found $(node --version)" >&2; exit 1; }

docker info >/dev/null
docker compose --env-file .env config --quiet

# RocketMQ 镜像以 uid 3000 运行，而 Docker 首次创建的命名卷属于 root，
# broker 会因写不了 commitlog 与日志而立即退出（exit 253）。首次启动前先修正属主。
docker compose --env-file .env run --rm --no-deps --user root --entrypoint sh rmqbroker -c \
  "mkdir -p /home/rocketmq/store /home/rocketmq/logs && chown -R 3000:3000 /home/rocketmq/store /home/rocketmq/logs"

docker compose --env-file .env up --wait --wait-timeout 120

qdrant_url="${QDRANT_URL:-http://127.0.0.1:6333}"
minio_url="${MINIO_ENDPOINT:-http://127.0.0.1:9000}"
curl --fail --silent --show-error --retry 20 --retry-connrefused --retry-delay 1 \
  --header "api-key: ${QDRANT_API_KEY}" \
  "${qdrant_url%/}/healthz" >/dev/null
curl --fail --silent --show-error --retry 20 --retry-connrefused --retry-delay 1 \
  "${minio_url%/}/minio/health/live" >/dev/null

echo "Waiting for RocketMQ broker to register..."
broker_ready=false
for _ in $(seq 1 30); do
  if routing="$(docker compose --env-file .env exec -T rmqbroker sh -c \
    '$ROCKETMQ_HOME/bin/mqadmin clusterList -n rmqnamesrv:9876' 2>/dev/null)" && grep -qw 'broker-a' <<<"$routing"; then
    broker_ready=true
    break
  fi
  sleep 2
done
$broker_ready || { echo 'RocketMQ broker registration did not complete' >&2; exit 1; }

# 显式创建分析主题：消费者订阅的主题不存在时拿不到路由，会一直空转，
# 不能依赖 RocketMQ 的自动建主题。updateTopic 对已存在的主题是幂等的。
for topic in "${ROCKETMQ_ANALYSIS_TOPIC:-video-analysis-topic}" \
             "${ROCKETMQ_ANALYSIS_DEAD_TOPIC:-video-analysis-dead-topic}"; do
  docker compose --env-file .env exec -T rmqbroker sh -c \
    '$ROCKETMQ_HOME/bin/mqadmin updateTopic -n rmqnamesrv:9876 -c DefaultCluster -t "$1"' sh "$topic" >/dev/null || {
    echo "Failed to create RocketMQ topic: $topic" >&2
    exit 1
  }
  echo "RocketMQ topic ready: $topic"
done

docker compose --env-file .env ps
echo
echo "Infrastructure is ready. Start the backend with:"
echo "  set -a; source .env; set +a; cd server && ./mvnw spring-boot:run"
