#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

DEPLOY_DIR="/opt/react"
RECOVERY_FILE="$DEPLOY_DIR/.warmup-recovery.env"
export DOCKER_CONFIG="/root/.docker"

K6_IMAGE="grafana/k6:1.0.0"
PASSWORD_IMAGE="httpd:2.4-alpine"

if [[ $# -ne 2 || ! "$1" =~ ^[0-9a-f]{40}$ ]]; then
    echo "사용법: $0 <배포 SHA> <warmup.js 경로>" >&2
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

if [[ -e "$RECOVERY_FILE" ]]; then
    echo "이전 예열의 복구 파일이 남아 있습니다. 수동 확인이 필요합니다." >&2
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

# 기존 예열 계정이 남아 있다면 새로운 계정을 생성하지 않는다.
remaining="$(mysql_query <<'SQL'
SELECT COUNT(*) FROM users WHERE warmup_account = TRUE;
SQL
)"

if [[ "$remaining" != "0" ]]; then
    echo "정리되지 않은 예열 계정이 존재합니다." >&2
    exit 1
fi

# 필요한 이미지는 계정을 만들기 전에 확보한다.
docker image inspect "$K6_IMAGE" >/dev/null 2>&1 \
    || docker pull "$K6_IMAGE"

docker image inspect "$PASSWORD_IMAGE" >/dev/null 2>&1 \
    || docker pull "$PASSWORD_IMAGE"

WARMUP_EMAIL="warmup-$(openssl rand -hex 12)@example.test"
WARMUP_PASSWORD="$(openssl rand -hex 24)"

# Spring Security의 BCryptPasswordEncoder와 호환되는 해시를 생성한다.
PASSWORD_HASH="$(
    printf '%s\n' "$WARMUP_PASSWORD" |
        docker run --rm -i \
            --entrypoint htpasswd \
            "$PASSWORD_IMAGE" -n -i -B -C 10 warmup |
        cut -d ':' -f 2
)"

if [[ ! "$PASSWORD_HASH" =~ ^\$2[aby]\$10\$[./A-Za-z0-9]{53}$ ]]; then
    echo "예열 계정 비밀번호 해시 생성에 실패했습니다." >&2
    exit 1
fi

# 예열 도중 비정상 종료된 경우에만 복구에 사용한다.
# 평문 비밀번호는 운영 서버의 root 전용 파일에만 임시 보관한다.
printf 'WARMUP_EMAIL=%s\nWARMUP_PASSWORD=%s\n' \
    "$WARMUP_EMAIL" "$WARMUP_PASSWORD" > "$RECOVERY_FILE"

chmod 600 "$RECOVERY_FILE"

# 공개 회원가입 인증을 우회하는 API는 만들지 않는다.
# 운영 서버 내부에서 일회용 시스템 계정을 생성한다.
WARMUP_EXPECTED_USER_ID="$(mysql_query <<SQL
INSERT INTO users (
    email,
    password_hash,
    name,
    created_at,
    email_password_setup_required,
    warmup_account
) VALUES (
    '$WARMUP_EMAIL',
    '$PASSWORD_HASH',
    'WARMUP',
    NOW(),
    FALSE,
    TRUE
);
SELECT LAST_INSERT_ID();
SQL
)"

unset PASSWORD_HASH

if [[ ! "$WARMUP_EXPECTED_USER_ID" =~ ^[1-9][0-9]*$ ]]; then
    echo "예열 계정 ID 확인에 실패했습니다." >&2
    exit 1
fi

printf 'WARMUP_EXPECTED_USER_ID=%s\n' \
    "$WARMUP_EXPECTED_USER_ID" >> "$RECOVERY_FILE"

export WARMUP_PRODUCTION=true
export WARMUP_BASE_URL
export WARMUP_EMAIL
export WARMUP_PASSWORD
export WARMUP_EXPECTED_USER_ID

# 읽기 전용으로 스크립트를 마운트한다.
chmod 644 "$SCRIPT"

CONTAINER_NAME="react-warmup-$(openssl rand -hex 6)"

cleanup_container() {
    docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true
    unset WARMUP_PASSWORD
}

trap cleanup_container EXIT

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

# 시간 초과 시 남아 있을 수 있는 컨테이너를 종료한 뒤 DB를 확인한다.
cleanup_container

# 계정 및 소유 강연방이 실제 DB에서 삭제되었는지 확인한다.
remaining="$(mysql_query <<SQL
SELECT
    (SELECT COUNT(*) FROM users
     WHERE id = $WARMUP_EXPECTED_USER_ID
        OR email = '$WARMUP_EMAIL')
    +
    (SELECT COUNT(*) FROM lecture_rooms
     WHERE host_user_id = $WARMUP_EXPECTED_USER_ID);
SQL
)"

if [[ "$remaining" != "0" ]]; then
    echo "예열 데이터가 남아 있습니다. 복구 파일을 확인하세요." >&2
    exit 1
fi

rm -f "$RECOVERY_FILE"

echo "운영 예열 데이터 정리 검증 완료"

if [[ "$result" != "0" ]]; then
    echo "예열은 실패했지만 데이터 정리는 완료됐습니다." >&2
    exit "$result"
fi

echo "운영 JVM 예열 완료: $IMAGE_TAG"
