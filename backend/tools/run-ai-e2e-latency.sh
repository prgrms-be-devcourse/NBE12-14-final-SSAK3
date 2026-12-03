#!/usr/bin/env bash
set -euo pipefail

# 실제 Gemini 1회 E2E 지연 측정 전용 실행기다. 기존 react/react_test나 운영 Compose를 사용하지 않는다.
if [[ "${RUN_AI_E2E_LATENCY_TEST:-}" != "true" ]]; then
  echo "RUN_AI_E2E_LATENCY_TEST=true일 때만 실행할 수 있습니다." >&2
  exit 2
fi
if [[ -z "${GEMINI_API_KEY:-}" || -z "${GEMINI_MODEL:-}" ]]; then
  echo "GEMINI_API_KEY 및 GEMINI_MODEL 환경변수가 필요합니다." >&2
  exit 2
fi

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
run_id="${AI_E2E_LATENCY_RUN_ID:-$(date +%Y%m%d%H%M%S)-$RANDOM}"
db_name="react_ai_e2e_${run_id//[^a-zA-Z0-9_]/_}"
mysql_name="react-ai-e2e-mysql-$run_id"
redis_name="react-ai-e2e-redis-$run_id"
mailpit_name="react-ai-e2e-mailpit-$run_id"
run_dir="$root/build/ai-e2e-latency/$run_id"
report_dir="$root/build/reports/ai-e2e-latency"
db_password="local-only-ai-e2e-$run_id"
trace_token="${AI_E2E_LATENCY_TOKEN:-$(openssl rand -hex 24)}"
server_pid=""
scenario="${AI_E2E_SCENARIO:-single}"

mkdir -p "$run_dir" "$report_dir"

cleanup() {
  local status=$?
  if [[ -n "$server_pid" ]] && kill -0 "$server_pid" 2>/dev/null; then
    # Gradle의 직접 Java 자식만 먼저 종료한다. 현재 스크립트 process group에는 신호를 보내지 않는다.
    for child in $(pgrep -P "$server_pid" 2>/dev/null || true); do kill "$child" 2>/dev/null || true; done
    kill "$server_pid" 2>/dev/null || true
    wait "$server_pid" 2>/dev/null || true
  fi
  if [[ "${AI_E2E_KEEP_INFRA:-false}" != "true" ]]; then
    docker rm -f "$mysql_name" "$redis_name" "$mailpit_name" >/dev/null 2>&1 || true
  else
    echo "격리 인프라를 유지했습니다: $mysql_name, $redis_name, $mailpit_name" >&2
  fi
  exit "$status"
}
trap cleanup EXIT INT TERM

docker run -d --rm --name "$mysql_name" \
  -e "MYSQL_ROOT_PASSWORD=$db_password" \
  -p 127.0.0.1::3306 mysql:8.4 >/dev/null
docker run -d --rm --name "$redis_name" -p 127.0.0.1::6379 redis:7-alpine >/dev/null
docker run -d --rm --name "$mailpit_name" -p 127.0.0.1::1025 -p 127.0.0.1::8025 axllent/mailpit:v1.21 >/dev/null

for _ in $(seq 1 60); do
  if docker exec -e "MYSQL_PWD=$db_password" "$mysql_name" mysqladmin ping -h 127.0.0.1 -uroot --silent >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
docker exec -e "MYSQL_PWD=$db_password" "$mysql_name" mysql -h 127.0.0.1 -uroot \
  -e "CREATE DATABASE \`$db_name\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"

mysql_port="$(docker port "$mysql_name" 3306/tcp | sed 's/.*://')"
redis_port="$(docker port "$redis_name" 6379/tcp | sed 's/.*://')"
smtp_port="$(docker port "$mailpit_name" 1025/tcp | sed 's/.*://')"
mailpit_port="$(docker port "$mailpit_name" 8025/tcp | sed 's/.*://')"
backend_port="${AI_E2E_BACKEND_PORT:-18080}"
frontend_port="${AI_E2E_FRONTEND_PORT:-15173}"

(
  cd "$root"
  AI_E2E_JDBC_URL="jdbc:mysql://127.0.0.1:$mysql_port/$db_name?serverTimezone=Asia/Seoul&allowPublicKeyRetrieval=true&useSSL=false" \
  AI_E2E_JDBC_USERNAME=root \
  AI_E2E_JDBC_PASSWORD="$db_password" \
  AI_E2E_REDIS_HOST=127.0.0.1 AI_E2E_REDIS_PORT="$redis_port" \
  AI_E2E_SMTP_HOST=127.0.0.1 AI_E2E_SMTP_PORT="$smtp_port" \
  AI_E2E_FRONTEND_ORIGIN="http://127.0.0.1:$frontend_port" \
  ROOM_JOIN_BASE_URL="http://127.0.0.1:$frontend_port" \
  AI_E2E_LATENCY_TOKEN="$trace_token" \
  AI_E2E_BACKEND_PORT="$backend_port" \
  GEMINI_MAX_CALLS_PER_ROOM=2 \
  ./gradlew aiE2eLatencyServer --no-daemon >"$run_dir/backend.log" 2>&1
) &
server_pid=$!

for _ in $(seq 1 90); do
  if curl --fail --silent "http://127.0.0.1:$backend_port/actuator/health" >/dev/null; then
    break
  fi
  sleep 1
done
curl --fail --silent "http://127.0.0.1:$backend_port/actuator/health" >/dev/null || {
  echo "E2E 백엔드가 준비되지 않았습니다. 로그: $run_dir/backend.log" >&2
  exit 1
}

(
  cd "$root/../frontend"
  RUN_AI_E2E_LATENCY_TEST=true \
  AI_E2E_LATENCY_RUN_ID="$run_id" \
  AI_E2E_LATENCY_TOKEN="$trace_token" \
  AI_E2E_LATENCY_REPORT_DIR="$report_dir" \
  AI_E2E_FRONTEND_PORT="$frontend_port" \
  DEV_BACKEND_URL="http://127.0.0.1:$backend_port" \
  TEST_MAILPIT_URL="http://127.0.0.1:$mailpit_port" \
  npx playwright test --config "${AI_E2E_PLAYWRIGHT_CONFIG:-tests/integration/ai-e2e-latency.config.js}"
)

for report in "$report_dir/$run_id.json" "$report_dir/k6-$run_id.json" "$report_dir/k6-two-room-$run_id.json" "$report_dir/k6-three-room-$run_id.json"; do
  if [[ -f "$report" ]]; then
    echo "측정 결과: $report"
  fi
done
