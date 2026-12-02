#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

# RE:ACT 운영 MySQL 백업
# 실행: sudo bash /opt/react/backup.sh <S3 버킷 이름>
# 운영 MySQL 데이터를 압축하여 S3에 저장한다.

DEPLOY_DIR="/opt/react"
COMPOSE_FILE="$DEPLOY_DIR/compose.prod.yaml"
ENV_FILE="$DEPLOY_DIR/.env"
STATE_FILE="$DEPLOY_DIR/current-image-tag"
AWS_REGION="ap-northeast-2"

if [[ $# -ne 1 || -z "$1" ]]; then
  echo "사용법: $0 <S3 버킷 이름>" >&2
  exit 1
fi
if [[ $(id -u) -ne 0 ]]; then
  echo "백업 스크립트는 root 권한으로 실행해야 합니다." >&2
  exit 1
fi

BUCKET="$1"

for command in docker aws gzip flock sha256sum df awk stat; do
  command -v "$command" >/dev/null || {
    echo "필요한 명령이 없습니다: $command" >&2
    exit 1
  }
done

for file in "$COMPOSE_FILE" "$ENV_FILE" "$STATE_FILE"; do
  if [[ ! -s "$file" ]]; then
    echo "필요한 운영 파일이 없습니다: $file" >&2
    exit 1
  fi
done

# 배포 및 다른 백업 작업과 동시에 실행하지 않는다.
exec 9>"$DEPLOY_DIR/.deploy.lock"
flock -w 60 9 || {
  echo "배포 또는 백업이 진행 중입니다." >&2
  exit 1
}

IMAGE_TAG="$(cat "$STATE_FILE")"

if [[ ! "$IMAGE_TAG" =~ ^[0-9a-f]{40}$ ]]; then
  echo "운영 이미지 태그가 올바르지 않습니다." >&2
  exit 1
fi

export IMAGE_TAG
export AWS_PAGER=""

compose() {
  docker compose \
    --env-file "$ENV_FILE" \
    -f "$COMPOSE_FILE" \
    "$@"
}

# MySQL이 정상적으로 요청을 처리할 수 있는지 확인한다.
compose exec -T mysql sh -c '
  export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"

  mysql --user=root "$MYSQL_DATABASE" -e "SELECT 1"
' >/dev/null

# 백업 임시 파일을 저장할 디스크 여유를 확인한다.
FREE_KIB="$(df -Pk "$DEPLOY_DIR" | awk 'NR == 2 {print $4}')"
RESERVE_KIB=1048576

if (( FREE_KIB < RESERVE_KIB + 131072 )); then
  echo "백업에 필요한 디스크 여유 공간이 부족합니다." >&2
  exit 1
fi

BACKUP_DIR="$(mktemp -d "$DEPLOY_DIR/.mysql-backup.XXXXXX")"
TIMESTAMP="$(date -u +%Y%m%dT%H%M%SZ)"
BACKUP_ID="$(cat /proc/sys/kernel/random/uuid)"
BACKUP_NAME="react-mysql-$TIMESTAMP-$BACKUP_ID.sql.gz"
BACKUP_FILE="$BACKUP_DIR/$BACKUP_NAME"
OBJECT_KEY="mysql/$BACKUP_NAME"

cleanup() {
  local status=$?

  rm -rf "$BACKUP_DIR" || true

  if [[ "$status" -ne 0 ]]; then
    echo "MySQL 백업 실패" >&2
  fi

  exit "$status"
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "MySQL 백업 시작: $TIMESTAMP"

# 운영 DB 전체 테이블 및 BLOB 데이터를 백업한다.
# 압축 파일의 최대 크기를 제한하여 디스크 공간을 확보한다.
compose exec -T mysql sh -c '
  export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"

  exec mysqldump \
    --user=root \
    --single-transaction \
    --quick \
    --hex-blob \
    --no-tablespaces \
    --set-gtid-purged=OFF \
    --routines \
    --events \
    --triggers \
    "$MYSQL_DATABASE"
' | (
  ulimit -f "$(( FREE_KIB - RESERVE_KIB ))"
  gzip -c
) > "$BACKUP_FILE"

# 압축 파일의 무결성을 확인한다.
if [[ ! -s "$BACKUP_FILE" ]]; then
  echo "백업 파일이 비어 있습니다." >&2
  exit 1
fi

gzip -t "$BACKUP_FILE"

CHECKSUM="$(sha256sum "$BACKUP_FILE")"
CHECKSUM="${CHECKSUM%% *}"
FILE_SIZE="$(stat -c %s "$BACKUP_FILE")"

# 기존 EC2 IAM Role을 이용해 S3에 업로드한다.
aws s3 cp \
  "$BACKUP_FILE" \
  "s3://$BUCKET/$OBJECT_KEY" \
  --region "$AWS_REGION" \
  --metadata "sha256=$CHECKSUM" \
  --only-show-errors

# S3 객체 크기와 체크섬 메타데이터를 확인한다.
REMOTE_METADATA="$(aws s3api head-object \
  --bucket "$BUCKET" \
  --key "$OBJECT_KEY" \
  --region "$AWS_REGION" \
  --query '[ContentLength,Metadata.sha256]' \
  --output text)"

read -r REMOTE_SIZE REMOTE_CHECKSUM <<< "$REMOTE_METADATA"

if [[ "$FILE_SIZE" != "$REMOTE_SIZE" || "$CHECKSUM" != "$REMOTE_CHECKSUM" ]]; then
  echo "S3 백업 객체 검증에 실패했습니다." >&2
  exit 1
fi

echo "MySQL 백업 업로드 성공"
echo "백업 위치: s3://$BUCKET/$OBJECT_KEY"
echo "파일 크기: $FILE_SIZE bytes"
echo "SHA-256: $CHECKSUM"
