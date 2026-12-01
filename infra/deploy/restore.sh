#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

# RE:ACT MySQL 백업 복원 검증
# 실행: sudo bash /opt/react/restore.sh <버킷> <객체 키> react_restore_test
# 운영 DB에는 복원하지 않는다.

DEPLOY_DIR="/opt/react"
AWS_REGION="ap-northeast-2"

if [[ $# -ne 3 || "$3" != "react_restore_test" ]]; then
  echo "사용법: $0 <S3 버킷 이름> <객체 키> react_restore_test" >&2
  exit 1
fi
if [[ $(id -u) -ne 0 ]]; then
  echo "복원 스크립트는 root 권한으로 실행해야 합니다." >&2
  exit 1
fi

BUCKET="$1"
OBJECT_KEY="$2"
TEST_DATABASE="$3"

if [[ ! "$OBJECT_KEY" =~ ^mysql/react-mysql-[0-9]{8}T[0-9]{6}Z-[0-9a-f-]{36}\.sql\.gz$ ]]; then
  echo "올바른 MySQL 백업 객체 키가 아닙니다." >&2
  exit 1
fi

for command in docker aws gzip sha256sum flock awk df wc; do
  command -v "$command" >/dev/null || {
    echo "필요한 명령이 없습니다: $command" >&2
    exit 1
  }
done

export AWS_PAGER=""

# 운영 환경에서는 배포 및 백업과 동시에 실행하지 않는다.
if [[ -d "$DEPLOY_DIR" ]]; then
  exec 9>"$DEPLOY_DIR/.deploy.lock"
  flock -n 9 || {
    echo "다른 작업이 진행 중입니다." >&2
    exit 1
  }
fi

# 복원 검증에 필요한 메모리 여유를 확인한다.
AVAILABLE_MEMORY="$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)"

if (( AVAILABLE_MEMORY < 1572864 )); then
  echo "복원 검증에 필요한 메모리 여유가 부족합니다." >&2
  exit 1
fi

RESTORE_DIR="$(mktemp -d /var/tmp/react-mysql-restore.XXXXXX)"
RESTORE_FILE="$RESTORE_DIR/backup.sql.gz"
TEST_CONTAINER="react-mysql-restore-$(cat /proc/sys/kernel/random/uuid)"

cleanup() {
  local status=$?

  docker rm -f -v "$TEST_CONTAINER" >/dev/null 2>&1 || true
  rm -rf "$RESTORE_DIR" || true

  if [[ "$status" -ne 0 ]]; then
    echo "MySQL 복원 검증 실패" >&2
  fi

  exit "$status"
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# S3에 저장된 백업 파일의 검증 정보를 확인한다.
REMOTE_METADATA="$(aws s3api head-object \
  --bucket "$BUCKET" \
  --key "$OBJECT_KEY" \
  --region "$AWS_REGION" \
  --query '[ContentLength,Metadata.sha256]' \
  --output text)"

read -r REMOTE_SIZE EXPECTED_CHECKSUM <<< "$REMOTE_METADATA"

if [[ ! "$REMOTE_SIZE" =~ ^[0-9]+$ || ! "$EXPECTED_CHECKSUM" =~ ^[0-9a-f]{64}$ ]]; then
  echo "백업 객체의 검증 정보가 올바르지 않습니다." >&2
  exit 1
fi

FREE_KIB="$(df -Pk "$RESTORE_DIR" | awk 'NR == 2 {print $4}')"
REQUIRED_KIB="$(( (REMOTE_SIZE + 1023) / 1024 + 2097152 ))"

if (( FREE_KIB < REQUIRED_KIB )); then
  echo "백업 파일을 다운로드할 디스크 공간이 부족합니다." >&2
  exit 1
fi

# S3에서 백업 파일을 다운로드한다.
aws s3 cp \
  "s3://$BUCKET/$OBJECT_KEY" \
  "$RESTORE_FILE" \
  --region "$AWS_REGION" \
  --only-show-errors

gzip -t "$RESTORE_FILE"

ACTUAL_CHECKSUM="$(sha256sum "$RESTORE_FILE")"
ACTUAL_CHECKSUM="${ACTUAL_CHECKSUM%% *}"

if [[ "$EXPECTED_CHECKSUM" != "$ACTUAL_CHECKSUM" ]]; then
  echo "다운로드한 백업 파일의 체크섬이 일치하지 않습니다." >&2
  exit 1
fi

# 압축 해제된 SQL 크기를 기준으로 Docker 저장 공간을 확인한다.
SQL_BYTES="$(gzip -dc "$RESTORE_FILE" | wc -c)"
DOCKER_ROOT="$(docker info --format '{{.DockerRootDir}}')"
DOCKER_FREE_KIB="$(df -Pk "$DOCKER_ROOT" | awk 'NR == 2 {print $4}')"
DOCKER_REQUIRED_KIB="$(( ((SQL_BYTES + 1023) / 1024) * 2 + 2097152 ))"

if (( DOCKER_FREE_KIB < DOCKER_REQUIRED_KIB )); then
  echo "복원 검증에 필요한 Docker 저장 공간이 부족합니다." >&2
  exit 1
fi

# 운영 MySQL과 분리된 테스트 컨테이너를 생성한다.
export MYSQL_ROOT_PASSWORD="$(cat /proc/sys/kernel/random/uuid)"
export MYSQL_DATABASE="$TEST_DATABASE"

docker run -d \
  --pull never \
  --name "$TEST_CONTAINER" \
  --network none \
  --memory=1g \
  --memory-swap=1g \
  --cpus=1 \
  -e MYSQL_ROOT_PASSWORD \
  -e MYSQL_DATABASE \
  mysql:8.4 \
  --character-set-server=utf8mb4 \
  --collation-server=utf8mb4_unicode_ci \
  --innodb-buffer-pool-size=128M \
  --event-scheduler=OFF \
  >/dev/null

unset MYSQL_ROOT_PASSWORD
unset MYSQL_DATABASE

# 테스트 MySQL의 초기화 완료를 기다린다.
READY=0

for attempt in $(seq 1 60); do
  if docker exec "$TEST_CONTAINER" sh -c '
    export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"

    mysql --protocol=TCP -h 127.0.0.1 -u root \
      "$MYSQL_DATABASE" -e "SELECT 1"
  ' >/dev/null 2>&1; then
    READY=1
    break
  fi

  sleep 2
done

if [[ "$READY" -ne 1 ]]; then
  echo "테스트 MySQL 초기화에 실패했습니다." >&2
  exit 1
fi

echo "MySQL 복원 시작"

# 운영 DB가 아닌 테스트 컨테이너에만 복원한다.
gzip -dc "$RESTORE_FILE" | docker exec -i "$TEST_CONTAINER" sh -c '
  export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"

  exec mysql \
    --user=root \
    --default-character-set=utf8mb4 \
    "$MYSQL_DATABASE"
'

# 주요 테이블 및 프로필 사진 데이터 복원 여부를 확인한다.
docker exec "$TEST_CONTAINER" sh -c '
  export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"

  exec mysql --user=root "$MYSQL_DATABASE" -e "
    SHOW TABLES;

    SELECT COUNT(*) AS user_count
    FROM users;

    SELECT COUNT(*) AS photo_count,
           COALESCE(SUM(OCTET_LENGTH(thumbnail)), 0) AS photo_bytes
    FROM host_profile_photos;

    SELECT COUNT(*) AS migration_count
    FROM flyway_schema_history;
  "
'

echo "MySQL 백업 파일 복원 및 주요 테이블 조회 성공"
echo "테스트 데이터베이스: $TEST_DATABASE"
echo "운영 DB의 원본 데이터와 조회 결과를 비교하세요."
echo "운영 MySQL에는 변경 사항이 없습니다."
