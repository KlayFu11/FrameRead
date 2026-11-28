#!/usr/bin/env bash
set -euo pipefail

action="${1:-}"
case "$action" in preflight|build|up|status|stop|restart|identity) ;; *)
  echo 'Usage: bash scripts/s12-instance.sh preflight|build|up|status|stop|restart|identity' >&2; exit 2;; esac
[[ "${WSL_DISTRO_NAME:-}" == FrameRead-S12 ]] || { echo 'Run only inside FrameRead-S12' >&2; exit 1; }
grep -qi microsoft /proc/sys/kernel/osrelease || { echo 'A WSL2 Linux kernel is required' >&2; exit 1; }
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
[[ "$ROOT" != /mnt/* ]] || { echo 'Checkout must be on the dedicated Linux filesystem' >&2; exit 1; }
cd "$ROOT"
STATE="$ROOT/runtime/s12"
JAR="$ROOT/server/target/server-0.0.1-SNAPSHOT.jar"

load_config() {
  [[ -f .env ]] || { echo 'Prepare local .env using scripts/acceptance/s12.env.example' >&2; return 1; }
  set -a
  source .env
  set +a
  [[ "${SERVER_PORT:-}" == 19190 && "${SERVER_ADDRESS:-}" == 127.0.0.1 &&
     "${MYSQL_HOST_PORT:-}" == 13307 && "${DB_URL:-}" =~ ^jdbc:mysql://127\.0\.0\.1:13307/media_db(\?.*)?$ &&
     "${REDIS_HOST_PORT:-}" == 16379 && "${REDIS_HOST:-}" == 127.0.0.1 && "${REDIS_PORT:-}" == 16379 &&
     "${QDRANT_HOST_PORT:-}" == 16333 && "${QDRANT_URL:-}" == http://127.0.0.1:16333 &&
     "${MINIO_API_PORT:-}" == 19000 && "${MINIO_CONSOLE_PORT:-}" == 19001 &&
     "${MINIO_ENDPOINT:-}" == http://127.0.0.1:19000 &&
     "${RMQ_NAMESRV_PORT:-}" == 19876 && "${ROCKETMQ_NAME_SERVER:-}" == 127.0.0.1:19876 &&
     "${RMQ_BROKER_PORT:-}" == 11911 && "${RMQ_BROKER_VIP_PORT:-}" == 11909 &&
     "${VITE_DEV_PROXY_TARGET:-}" == http://127.0.0.1:19190 && -z "${VITE_API_BASE_URL:-}" &&
     "${SOURCE_DOCKER_EXECUTABLE:-}" == docker ]] || {
    echo 'S12 infrastructure and clients must use the dedicated loopback endpoints and local Docker executable' >&2; return 1;
  }
  export DOCKER_HOST=unix:///var/run/docker.sock
  unset DOCKER_CONTEXT DOCKER_TLS_VERIFY DOCKER_CERT_PATH
  export DOCKER_CONFIG="$STATE/docker-config"
  export COMPOSE_PROJECT_NAME=frameread-s12
  mkdir -p "$DOCKER_CONFIG"
  chmod 700 "$STATE" "$DOCKER_CONFIG"
}

preflight() {
  for command in docker java node npm curl ffmpeg ffprobe tesseract python3 ss setsid ps; do
    command -v "$command" >/dev/null || { echo "Missing required command: $command" >&2; return 1; }
  done
  local engine socket
  [[ -S /var/run/docker.sock ]] || { echo 'Dedicated local Docker socket is absent' >&2; return 1; }
  socket="$(readlink -f /var/run/docker.sock)"
  [[ "$socket" != /mnt/* ]] || { echo 'Docker Desktop shared sockets are not allowed' >&2; return 1; }
  engine="$(docker info --format '{{.ID}} {{.Name}} {{.DockerRootDir}}')"
  [[ -n "$engine" && "$engine" != *'/mnt/'* && "$engine" != *'docker-desktop'* ]] || {
    echo 'Engine must belong to this distribution and store data on its Linux filesystem' >&2; return 1;
  }
  # 直接校验展开后的绑定，避免 YAML 变化后仅检查环境变量仍误报就绪。
  docker compose --env-file .env config --format json | python3 -c '
import json,sys
services=json.load(sys.stdin)["services"]
expected={
    "mysql":[(13307,3306)], "redis":[(16379,6379)], "qdrant":[(16333,6333)],
    "minio":[(19000,9000),(19001,9001)], "rmqnamesrv":[(19876,9876)],
    "rmqbroker":[(11909,11909),(11911,11911)]
}
actual={name:sorted((int(p["published"]),int(p["target"])) for p in service.get("ports",[]))
        for name,service in services.items() if service.get("ports")}
if actual != expected or any(p.get("host_ip") != "127.0.0.1" or p.get("protocol","tcp") != "tcp"
                             for service in services.values() for p in service.get("ports",[])):
    raise SystemExit("S12 Compose ports must match the dedicated loopback endpoints")'
  [[ -n "${SOURCE_RUNTIME_IMAGE:-}" ]] || { echo 'SOURCE_RUNTIME_IMAGE is required' >&2; return 1; }
  docker image inspect "$SOURCE_RUNTIME_IMAGE" --format '{{.Id}}' >/dev/null
  echo 'S12 deployment preflight passed; business and network acceptance are separate.'
}

process_identity() {
  local pid="$1" stat
  local -a fields
  [[ "$pid" =~ ^[0-9]+$ ]] || return 1
  IFS= read -r stat 2>/dev/null < "/proc/$pid/stat" || return 1
  # comm 可含空格和括号；从最后一个右括号后解析，不能按整行空白计列。
  read -r -a fields <<< "${stat##*) }"
  [[ "${#fields[@]}" -ge 20 && "${fields[0]}" != Z && "${fields[0]}" != X ]] || return 1
  printf '%s %s %s\n' "${fields[19]}" "${fields[2]}" "${fields[3]}"
}

# pid、启动时钟、cwd 及独占进程组共同约束停止范围。
matches() {
  local name="$1" pid started current group session identity
  [[ -f "$STATE/$name.pid" ]] || return 1
  read -r pid started < "$STATE/$name.pid" || return 1
  [[ "$started" =~ ^[0-9]+$ ]] || return 1
  identity="$(process_identity "$pid")" || return 1
  read -r current group session <<< "$identity"
  [[ "$current" == "$started" && "$group" == "$pid" && "$session" == "$pid" &&
     "$(readlink -f "/proc/$pid/cwd")" == "$ROOT" ]]
}

record() {
  local name="$1" pid="$2" started group session identity
  for _ in $(seq 1 20); do
    identity="$(process_identity "$pid")" || break
    read -r started group session <<< "$identity"
    if [[ "$group" == "$pid" && "$session" == "$pid" ]]; then
      printf '%s %s\n' "$pid" "$started" > "$STATE/$name.pid"
      return 0
    fi
    sleep 0.05
  done
  echo "$name exited or failed to create its dedicated process group" >&2
  return 1
}

group_running() {
  ps -eo pgid=,stat= | awk -v group="$1" '$1 == group && $2 !~ /^[ZX]/ { active=1 } END { exit !active }'
}

stop_apps() {
  local name pid started result=0
  for name in web backend; do
    if matches "$name"; then
      read -r pid started < "$STATE/$name.pid"
      if ! kill -TERM -- "-$pid" 2>/dev/null && group_running "$pid"; then
        echo "$name could not be signalled; retained its identity record" >&2
        result=1
        continue
      fi
      for _ in $(seq 1 40); do group_running "$pid" || break; sleep 1; done
      if group_running "$pid"; then
        echo "$name did not stop; retained its identity record" >&2
        result=1
        continue
      fi
      wait "$pid" 2>/dev/null || true
    elif [[ -f "$STATE/$name.pid" ]]; then
      echo "$name identity no longer matches; no signal sent" >&2
    fi
    rm -f "$STATE/$name.pid"
  done
  return "$result"
}

cleanup_startup() {
  local result="$1"
  trap - EXIT INT TERM
  if [[ "$result" != 0 ]]; then stop_apps || true; fi
  exit "$result"
}

wait_ready() {
  local ready=false
  for _ in $(seq 1 90); do
    matches backend && matches web || { echo 'An application exited; inspect local runtime/s12 logs' >&2; return 1; }
    if curl --fail --silent --max-time 3 http://127.0.0.1:19190/health > "$STATE/health.json" &&
       python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); assert r.get("code")==0 and r.get("data")=="UP"' "$STATE/health.json" &&
       curl --fail --silent --max-time 3 http://127.0.0.1:15173/ > /dev/null; then ready=true; break; fi
    sleep 2
  done
  $ready || { echo 'Application readiness deadline expired' >&2; return 1; }
}

start_apps() {
  preflight
  [[ -f "$JAR" && -f client/node_modules/vite/bin/vite.js ]] || { echo 'Run the build action first' >&2; return 1; }
  if matches backend || matches web; then echo 'An S12 application is already running; use status or restart' >&2; return 1; fi
  # 不接管其他进程占用的专属入口，不尝试回落到开发端口。
  if ss -ltnH | awk '{print $4}' | grep -Eq ':(19190|15173)$'; then echo 'S12 application port is occupied' >&2; return 1; fi
  bash scripts/dev-up.sh --s12
  trap 'cleanup_startup "$?"' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  set +m
  # WSL 的 Windows localhost 转发需要实际 IPv4 socket，而非 IPv4-mapped IPv6 监听。
  nohup setsid java -Djava.net.preferIPv4Stack=true -jar "$JAR" > "$STATE/backend.log" 2>&1 < /dev/null &
  record backend "$!"
  nohup setsid node client/node_modules/vite/bin/vite.js client --host 127.0.0.1 --port 15173 --strictPort > "$STATE/web.log" 2>&1 < /dev/null &
  record web "$!"
  wait_ready
  sha256sum "$JAR" > "$STATE/application.sha256"
  trap - EXIT INT TERM
  echo 'S12 API and Web are ready; verify target identity with the acceptance account and sample.'
}

case "$action" in
  preflight) load_config; preflight ;;
  build)
    load_config
    if matches backend || matches web; then
      echo 'Stop S12 applications before rebuilding their artifacts' >&2; exit 1;
    fi
    preflight
    (cd server && ./mvnw -DskipTests package)
    (cd client && npm ci && npm run build) ;;
  up) load_config; start_apps ;;
  stop) stop_apps ;;
  restart) load_config; stop_apps; start_apps ;;
  status)
    result=0
    for name in backend web; do
      if matches "$name"; then echo "$name identity matches"; else echo "$name is not running with the recorded identity"; result=1; fi
    done
    exit "$result" ;;
  identity)
    load_config
    preflight
    {
      printf 'distribution=%s\ncheckout=%s\n' "$WSL_DISTRO_NAME" "$ROOT"
      git rev-parse HEAD
      git status --short
      uname -a
      nproc
      cat /proc/meminfo
      df -B1 "$ROOT"
      docker info --format 'engine={{.ID}} root={{.DockerRootDir}} version={{.ServerVersion}}'
      docker compose ps --format json
      sha256sum client/package-lock.json server/pom.xml server/src/main/resources/db/migration/*.sql
      [[ ! -f "$JAR" ]] || sha256sum "$JAR"
      if [[ -f "$STATE/application.sha256" ]]; then
        echo 'startup-application-sha256:'
        cat "$STATE/application.sha256"
        sha256sum --check "$STATE/application.sha256"
      fi
      java -version 2>&1
      node --version
      ffmpeg -version | head -n 1
      tesseract --version 2>&1 | head -n 1
    } > "$STATE/identity.txt"
    echo 'Identity recorded in runtime/s12/identity.txt; correlate it with API/DB/browser evidence.' ;;
esac
