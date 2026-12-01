#!/usr/bin/env bash
# 강연 E2E(k6)를 일회용 인프라에서 실행한다. Docker, JDK 25, k6 가 필요하다. Python 은 필요 없다(모의 서버는 컨테이너에서 실행).
#
#   bash infra/k6/lecture-e2e.sh            # 방 1·3·6개를 차례로 실행
#   bash infra/k6/lecture-e2e.sh "3"        # 방 3개만
#   AUDIENCE=20 bash infra/k6/lecture-e2e.sh "6"
#
# 전용 MySQL·Redis 컨테이너와 모의 OpenAI 서버, 그리고 ReportLoadServer(실제 앱 + 모의 OpenAI 클라이언트)를 띄운다.
# 개발용 DB 와 포트(3306·6379·8080)는 건드리지 않는다. 끝나면 모두 정리한다.
set -u
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ROOM_COUNTS=${1:-"1 3 6"}
AUDIENCE=${AUDIENCE:-10}
RUN="e2e$(date +%H%M%S)"
MYSQL_PORT=18643; REDIS_PORT=18644; MOCK_PORT=18641; APP_PORT=18640
MYSQL=react-e2e-mysql-$RUN; REDIS=react-e2e-redis-$RUN; MOCK=react-e2e-mock-$RUN
LOG_DIR="$ROOT/backend/build/reports/lecture-e2e/$RUN"; mkdir -p "$LOG_DIR"
APP_PID=""

cleanup() {
  echo "정리 중…"
  if [ -n "$APP_PID" ]; then
    if command -v taskkill >/dev/null 2>&1; then
      for pid in $(netstat -ano 2>/dev/null | grep ":$APP_PORT .*LISTENING" | awk '{print $5}' | sort -u); do taskkill //PID "$pid" //F //T >/dev/null 2>&1; done
      taskkill //PID "$APP_PID" //F //T >/dev/null 2>&1
    else
      pkill -P "$APP_PID" 2>/dev/null; kill "$APP_PID" 2>/dev/null
    fi
  fi
  docker rm -fv "$MYSQL" "$REDIS" "$MOCK" >/dev/null 2>&1
}
trap cleanup EXIT

for tool in docker k6; do command -v $tool >/dev/null || { echo "$tool 실행 파일을 찾을 수 없습니다."; exit 2; }; done
docker info >/dev/null 2>&1 || { echo "Docker 엔진에 연결할 수 없습니다."; exit 2; }

echo "전용 MySQL·Redis·모의 OpenAI 시작 중…"
docker run -d --name "$MYSQL" -p 127.0.0.1:$MYSQL_PORT:3306 -e MYSQL_ROOT_PASSWORD=local-only-report -e MYSQL_DATABASE=report_load -e TZ=Asia/Seoul \
  mysql:8.4 --default-time-zone=+09:00 --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci >/dev/null
docker run -d --name "$REDIS" -p 127.0.0.1:$REDIS_PORT:6379 redis:7.4-alpine >/dev/null
# 팀의 모의 서버(report_mock.py)를 그대로 쓴다. 컨테이너 밖에서 접속할 수 있도록 바인딩 주소만 바꾼다.
MSYS_NO_PATHCONV=1 docker run -d --name "$MOCK" -p 127.0.0.1:$MOCK_PORT:$MOCK_PORT -v "$ROOT/infra/k6:/mock:ro" -w /mock python:3.12-slim \
  python -c "
import http.server, report_mock
orig = http.server.ThreadingHTTPServer.__init__
def patched(self, address, *args, **kwargs):
    orig(self, ('0.0.0.0', address[1]), *args, **kwargs)
http.server.ThreadingHTTPServer.__init__ = patched
report_mock.ReportMock($MOCK_PORT, 1000, quiet=True).serve_forever()
" >/dev/null

for _ in $(seq 1 120); do
  MSYS_NO_PATHCONV=1 docker exec -e MYSQL_PWD=local-only-report "$MYSQL" mysql --protocol=TCP -h127.0.0.1 -uroot -N report_load -e "SELECT 1" 2>/dev/null | grep -q 1 && break
  sleep 1
done

echo "테스트 서버 시작 중… (처음에는 빌드 때문에 몇 분 걸린다)"
(
  cd "$ROOT/backend" && REPORT_LOAD_MYSQL_PORT=$MYSQL_PORT REPORT_LOAD_REDIS_PORT=$REDIS_PORT REPORT_LOAD_MOCK_PORT=$MOCK_PORT \
    ./gradlew reportLoadServer --console=plain > "$LOG_DIR/backend.log" 2>&1
) &
APP_PID=$!
for _ in $(seq 1 240); do
  curl -s -m 2 "http://127.0.0.1:$APP_PORT/actuator/health" | grep -q UP && break
  kill -0 "$APP_PID" 2>/dev/null || { echo "테스트 서버가 종료되었습니다. $LOG_DIR/backend.log"; exit 3; }
  sleep 2
done
curl -s -m 2 "http://127.0.0.1:$APP_PORT/actuator/health" | grep -q UP || { echo "테스트 서버가 준비되지 않았습니다. $LOG_DIR/backend.log"; exit 3; }

STATUS=0
for ROOMS in $ROOM_COUNTS; do
  [[ "$ROOMS" =~ ^[1-9][0-9]*$ ]] || { echo "방 개수는 양의 정수여야 합니다."; exit 2; }
  # 일회용 DB에 이 실행에서 사용할 이메일 인증 증명만 준비한다.
  for ((i = 0; i < ROOMS; i++)); do
    address="e2e-$RUN-$ROOMS-$i@example.test"
    echo "INSERT INTO auth_mail_challenges(subject_key, token_hash, expires_at)
          VALUES (SHA2('signup/$address', 256), SHA2('fixture-$address', 256), UTC_TIMESTAMP(6) + INTERVAL 10 MINUTE);"
  done | MSYS_NO_PATHCONV=1 docker exec -i -e MYSQL_PWD=local-only-report "$MYSQL" mysql -uroot report_load || exit 3
  echo; echo "=== 방 ${ROOMS}개 x 청중 ${AUDIENCE}명"
  k6 run --quiet --no-color -e BASE_URL="http://127.0.0.1:$APP_PORT" -e ROOMS="$ROOMS" -e AUDIENCE="$AUDIENCE" -e RUN_ID="$RUN-$ROOMS" \
     "$ROOT/infra/k6/lecture-e2e.js" 2>&1 | tee "$LOG_DIR/k6-$ROOMS.txt" \
     | grep -E "✓|✗|checks_|e2e_|level=error|thresholds|ERRO" | grep -vE "^\s*✓ "
  [ "${PIPESTATUS[0]}" -eq 0 ] || STATUS=1
done
echo; echo "로그: $LOG_DIR"
exit $STATUS
