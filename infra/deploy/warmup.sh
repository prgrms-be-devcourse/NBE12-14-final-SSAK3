#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

DEPLOY_DIR="/opt/react"
RECOVERY_FILE="$DEPLOY_DIR/.warmup-recovery.env"
CONTROL_DIR="/app/.warmup-control"
export DOCKER_CONFIG="/root/.docker"

K6_IMAGE="grafana/k6:1.0.0"

if [[ $# -lt 2 || $# -gt 3 || ! "$1" =~ ^[0-9a-f]{40}$ ]]; then
    echo "사용법: $0 <배포 SHA> <warmup.js 경로> [--recover-only]" >&2
    exit 1
fi

MODE="${3:-}"

if [[ -n "$MODE" && "$MODE" != "--recover-only" ]]; then
    echo "지원하지 않는 실행 옵션입니다." >&2
    exit 1
fi

if [[ $(id -u) -ne 0 ]]; then
    echo "운영 예열은 root 권한으로 실행해야 합니다." >&2
    exit 1
fi

export IMAGE_TAG="$1"
SCRIPT="$(realpath "$2")"

test -f "$SCRIPT"
test -f "$DEPLOY_DIR/.env"
test -f "$DEPLOY_DIR/compose.prod.yaml"
test -f "$DEPLOY_DIR/current-image-tag"

for command in docker curl flock openssl timeout; do
    command -v "$command" >/dev/null
done

# 배포와 예열이 서로 겹치지 않도록 기존 배포 잠금을 사용한다.
exec 9>"$DEPLOY_DIR/.deploy.lock"
flock -n 9 || {
    echo "다른 배포 또는 예열이 진행 중입니다." >&2
    exit 1
}

if [[ "$(cat "$DEPLOY_DIR/current-image-tag")" != "$IMAGE_TAG" ]]; then
    echo "현재 운영 이미지와 예열 대상 이미지가 일치하지 않습니다." >&2
    exit 1
fi

compose() {
    docker compose \
        --env-file "$DEPLOY_DIR/.env" \
        -f "$DEPLOY_DIR/compose.prod.yaml" "$@"
}

mysql_query() {
    compose exec -T mysql sh -c \
        'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" "$MYSQL_DATABASE" --batch --skip-column-names'
}

wait_for_idle() {
    for attempt in $(seq 1 45); do
        if compose exec -T backend sh -c \
            'test ! -e "$1/request"' sh "$CONTROL_DIR" \
            >/dev/null 2>&1; then
            return 0
        fi

        sleep 1
    done

    echo "이전 예열 계정 관리 요청이 완료되지 않았습니다." >&2
    return 1
}

# 백엔드 컨테이너 내부에서만 계정 관리 명령을 전달한다.
run_control() {
    local operation="$1"
    local email="$2"
    local password="$3"
    local request_id response result_id status value extra

    request_id="$(openssl rand -hex 12)" || return 1

    wait_for_idle || return 1

    if ! printf '%s\n%s\n%s\n%s\n' \
        "$request_id" "$operation" "$email" "$password" |
        compose exec -T backend sh -c '
            set -eu
            umask 077

            dir="$1"

            mkdir -p "$dir"
            chmod 700 "$dir"

            test ! -e "$dir/request"

            rm -f "$dir/response"

            cat > "$dir/request.tmp"
            chmod 600 "$dir/request.tmp"

            mv "$dir/request.tmp" "$dir/request"
        ' sh "$CONTROL_DIR"; then

        echo "예열 계정 관리 요청 전달 실패" >&2
        return 1
    fi

    for attempt in $(seq 1 45); do
        if response="$(compose exec -T backend sh -c '
            test ! -e "$1/request" &&
            cat "$1/response"
        ' sh "$CONTROL_DIR" 2>/dev/null)"; then

            read -r result_id status value extra <<< "$response"

            if [[ "$result_id" == "$request_id" ]]; then
                if [[ "$status" == "OK" \
                    && "$value" =~ ^[0-9]+$ \
                    && -z "$extra" ]]; then

                    printf '%s\n' "$value"
                    return 0
                fi

                echo "백엔드 예열 계정 관리 실패: $operation" >&2
                return 1
            fi
        fi

        sleep 1
    done

    echo "백엔드 예열 계정 관리 응답 시간 초과: $operation" >&2
    return 1
}

# 이전 실행의 계정이나 이번 실행에서 남은 계정을 정리한다.
cleanup_account() {
    local email password container_name report_count remaining

    if [[ ! -f "$RECOVERY_FILE" ]]; then
        return 0
    fi

    email="$(sed -n 's/^WARMUP_EMAIL=//p' "$RECOVERY_FILE")"
    password="$(sed -n 's/^WARMUP_PASSWORD=//p' "$RECOVERY_FILE")"

    if [[ ! "$email" =~ ^warmup-[a-f0-9]{24}@example\.test$ \
        || ! "$password" =~ ^[a-f0-9]{48}$ ]]; then

        echo "예열 복구 파일의 형식이 올바르지 않습니다." >&2
        return 1
    fi

    container_name="react-${email%@*}"

    # 예열 컨테이너가 살아 있으면 먼저 종료한다.
    if docker container inspect "$container_name" >/dev/null 2>&1; then
        docker rm -f "$container_name" >/dev/null || return 1
    fi

    if ! report_count="$(run_control cleanup "$email" "$password")"; then
        echo "예열 계정 정리 실패. 복구 파일을 유지합니다." >&2
        return 1
    fi

    # 일반 회원과 다른 예열 계정은 직접 삭제하지 않는다.
    if ! remaining="$(mysql_query <<SQL
SELECT COUNT(*)
FROM users
WHERE warmup_account = TRUE
   OR email = '$email';
SQL
    )"; then
        echo "예열 계정 삭제 검증 실패" >&2
        return 1
    fi

    if [[ "$remaining" != "0" ]]; then
        echo "정리되지 않은 예열 계정이 존재합니다." >&2
        return 1
    fi

    rm -f "$RECOVERY_FILE" || return 1

    echo "운영 예열 데이터 정리 검증 완료"

    if [[ "$report_count" != "0" ]]; then
        echo "예열 강연방에서 보고서가 생성되었습니다. 데이터는 정리했습니다." >&2
        return 1
    fi
}

finish() {
    local result="$1"

    trap - EXIT INT TERM

    if ! cleanup_account; then
        result=1
    fi

    unset WARMUP_PASSWORD

    exit "$result"
}

# 백엔드의 정상 동작 여부를 확인한다.
curl -fsS --max-time 5 \
    http://127.0.0.1:18080/actuator/health \
    | grep -q '"status":"UP"'

WARMUP_BASE_URL="$(compose exec -T backend printenv ROOM_JOIN_BASE_URL)"
WARMUP_BASE_URL="${WARMUP_BASE_URL%/}"

if [[ "$WARMUP_BASE_URL" != "https://www.re-act.site" ]]; then
    echo "운영 예열 대상 주소가 일치하지 않습니다." >&2
    exit 1
fi

# 이전 실행이 비정상 종료됐다면 새 계정 생성 전에 정리한다.
if [[ -e "$RECOVERY_FILE" ]]; then
    echo "이전 예열 데이터 복구 시작"
    cleanup_account || exit 1
fi

remaining="$(mysql_query <<'SQL'
SELECT COUNT(*) FROM users WHERE warmup_account = TRUE;
SQL
)"

if [[ "$remaining" != "0" ]]; then
    echo "복구 정보가 없는 예열 계정이 존재합니다." >&2
    exit 1
fi

if [[ "$MODE" == "--recover-only" ]]; then
    echo "예열 데이터 복구 완료"
    exit 0
fi

# 필요한 이미지는 계정을 만들기 전에 확보한다.
docker image inspect "$K6_IMAGE" >/dev/null 2>&1 \
    || timeout 90s docker pull "$K6_IMAGE"

WARMUP_EMAIL="warmup-$(openssl rand -hex 12)@example.test"
WARMUP_PASSWORD="$(openssl rand -hex 24)"

# 계정 생성보다 먼저 복구 정보를 기록한다.
RECOVERY_TEMP="$(mktemp "$DEPLOY_DIR/.warmup-recovery.XXXXXX")"

printf 'WARMUP_EMAIL=%s\nWARMUP_PASSWORD=%s\n' \
    "$WARMUP_EMAIL" "$WARMUP_PASSWORD" > "$RECOVERY_TEMP"

chmod 600 "$RECOVERY_TEMP"
mv "$RECOVERY_TEMP" "$RECOVERY_FILE"

# 이후 어느 단계에서 실패해도 정리를 시도한다.
trap 'finish "$?"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Spring의 PasswordEncoder와 UserRepository를 통해 계정을 생성한다.
WARMUP_EXPECTED_USER_ID="$(
    run_control create "$WARMUP_EMAIL" "$WARMUP_PASSWORD"
)"

if [[ ! "$WARMUP_EXPECTED_USER_ID" =~ ^[1-9][0-9]*$ ]]; then
    echo "예열 계정 ID 확인에 실패했습니다." >&2
    exit 1
fi

export WARMUP_PRODUCTION=true
export WARMUP_BASE_URL
export WARMUP_EMAIL
export WARMUP_PASSWORD
export WARMUP_EXPECTED_USER_ID

chmod 644 "$SCRIPT"

CONTAINER_NAME="react-${WARMUP_EMAIL%@*}"

echo "운영 JVM 예열 시작: userId=$WARMUP_EXPECTED_USER_ID"

result=0

timeout --kill-after=10s 240s docker run --rm \
    --name "$CONTAINER_NAME" \
    -e WARMUP_PRODUCTION \
    -e WARMUP_BASE_URL \
    -e WARMUP_EMAIL \
    -e WARMUP_PASSWORD \
    -e WARMUP_EXPECTED_USER_ID \
    -v "$SCRIPT:/scripts/warmup.js:ro" \
    "$K6_IMAGE" run /scripts/warmup.js \
    || result=$?

if [[ "$result" != "0" ]]; then
    echo "운영 JVM 예열 실패: 데이터 정리를 시도합니다." >&2
    exit "$result"
fi

echo "운영 JVM 예열 요청 완료: $IMAGE_TAG"
