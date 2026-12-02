# AWS 운영 모니터링 가이드

## 1. 개요

RE:ACT 운영 환경의 서버 자원 및 애플리케이션 성능을 관측하기 위해 Prometheus, Grafana, Node Exporter를 구성한다.

기존 운영 EC2를 활용하며 별도의 모니터링 서버를 생성하지 않는다.

운영 애플리케이션과 모니터링 환경은 별도의 Docker Compose 프로젝트로 관리한다.

### 구축 목적

- EC2 CPU, 메모리, 디스크 사용량 확인
- Spring Boot 애플리케이션 상태 확인
- HTTP 요청량, 응답 시간 및 오류율 확인
- JVM 메모리 및 GC 상태 확인
- HikariCP DB 커넥션 풀 상태 확인
- 운영 환경의 성능 저하 및 자원 부족 여부 파악

## 2. 구성

### 모니터링 아키텍처

```text
관리자 PC
    |
    | AWS SSM Port Forwarding
    |
    v
EC2
    |
    +-- Grafana (127.0.0.1:3000)
    |       |
    |       v
    +-- Prometheus (127.0.0.1:9090)
            |
            +-- Spring Boot Actuator
            |   (127.0.0.1:18080/actuator/prometheus)
            |
            +-- Node Exporter
            |   (127.0.0.1:9100/metrics)
            |
            +-- Prometheus 자체 메트릭
```

### 구성 요소

| 구성 요소 | 버전 | 역할 |
|---|---|---|
| Prometheus | v3.5.0 | 메트릭 수집 및 저장 |
| Grafana | 13.3.0-ubuntu | 메트릭 시각화 |
| Node Exporter | v1.9.1 | EC2 시스템 메트릭 제공 |
| Spring Boot Actuator | 기존 의존성 사용 | 애플리케이션 메트릭 제공 |
| Micrometer | 기존 의존성 사용 | Prometheus 메트릭 변환 |

기존 Spring Boot Actuator 및 Micrometer 설정을 재사용한다.

기존 애플리케이션의 Java 코드, 운영 Docker Compose, Terraform 및 CI/CD 워크플로는 변경하지 않는다.

## 3. 디렉터리 구조

```text
infra/
  monitoring/
    local/
      compose.monitoring.yaml
      compose.stt-mixed.yaml
      prometheus.yml
      stt-mixed-prometheus.yml
      mysqld-exporter.my.cnf.example
      report_results.py
      grafana/

    production/
      compose.monitoring.prod.yaml
      prometheus.yml
      grafana/
        datasource.yaml
        dashboard.yaml
        dashboards/
          react-production.json
          react-load-test.json
```

기존 로컬 모니터링 설정은 `local/` 디렉터리로 이동하였다.

운영 모니터링 설정은 `production/` 디렉터리에서 별도로 관리한다.

### 환경별 구성

| 항목 | 로컬 | 운영 |
|---|---|---|
| 목적 | 개발 및 부하 테스트 | 운영 상태 관측 |
| Prometheus | 사용 | 사용 |
| Grafana | 사용 | 사용 |
| MySQL Exporter | 사용 | 미사용 |
| Node Exporter | 미사용 | 사용 |
| k6 메트릭 | 수집 | 미수집 |
| 기본 수집 주기 | 15초 | 30초 |
| 주요 메트릭 수집 주기 | 5초 | 30초 |
| 기본 데이터 보관 기간 | 3일 | 24시간 |

별도의 STT 혼합 부하 테스트 모니터링은 기존 설정을 유지한다.

기존 로컬 Compose 프로젝트 이름과 Docker Volume 이름을 유지한다.

기존 `mysqld-exporter.my.cnf` 파일을 사용하는 경우 해당 파일을 `infra/monitoring/local/`로 이동해야 한다.

기존 경로에서 실행 중인 로컬 모니터링 컨테이너는 변경된 경로의 Compose 설정으로 다시 적용한다.

## 4. 운영 설정

### 4.1 메트릭 수집 대상

| Job | 수집 대상 | 수집 주기 |
|---|---|---|
| re-act-backend | 127.0.0.1:18080/actuator/prometheus | 30초 |
| re-act-ec2 | 127.0.0.1:9100/metrics | 30초 |
| prometheus | 127.0.0.1:9090/metrics | 30초 |

Prometheus의 수집 제한 시간은 10초로 설정한다.

### 4.2 데이터 보관

Prometheus의 데이터 보관 설정은 다음과 같다.

- 보관 기간: 24시간
- TSDB 보관 크기 설정: 512MB
- 저장 위치: prometheus-data Docker Volume

기간 및 크기 기반 보관 정책을 함께 적용한다.

크기 설정은 전체 디스크 사용량에 대한 강제 제한이 아니므로 실제 디스크 사용량을 별도로 확인한다.

Grafana의 계정 및 내부 설정은 grafana-data Docker Volume에 저장한다.

### 4.3 컨테이너 자원 제한

기존 EC2의 운영 서비스에 미치는 영향을 줄이기 위해 모니터링 컨테이너별 자원 사용량을 제한한다.

| 컨테이너 | 메모리 제한 | CPU 제한 |
|---|---:|---:|
| Prometheus | 384 MiB | 0.5 |
| Grafana | 512 MiB | 1.0 |
| Node Exporter | 64 MiB | 0.15 |
| 합계 | 960 MiB | 1.65 |

위 설정은 실제 자원 사용량 또는 예약량이 아닌 최대 사용 제한이다.

### 4.4 보안 설정

- 모니터링 서비스는 EC2의 루프백 주소에만 바인딩한다.
- AWS Security Group에 모니터링 포트를 추가하지 않는다.
- Grafana 접근은 AWS SSM 포트 포워딩을 사용한다.
- Grafana 관리자 비밀번호는 EC2의 .env 파일에 저장한다.
- .env 파일은 Git에 포함하지 않는다.
- Grafana 회원가입 및 익명 접근을 비활성화한다.
- Node Exporter의 호스트 파일시스템은 읽기 전용으로 마운트한다.
- Node Exporter에 Docker Socket 및 privileged 권한을 부여하지 않는다.
- Node Exporter의 수집기를 CPU, 메모리, 파일시스템, 시스템 부하 및 네트워크로 제한한다. 네트워크는 루프백과 Docker 가상 인터페이스(`veth*`, `docker*`, `br-*`)를 제외한다.

Node Exporter는 호스트 시스템 메트릭 수집을 위해 호스트 PID 및 파일시스템에 접근한다.

## 5. 운영 환경 설치

운영 모니터링은 기존 애플리케이션 CD와 분리하여 수동으로 설치한다.

### 5.1 설치 경로

```text
/opt/
  react/
  react-monitoring/
    .env
    compose.monitoring.prod.yaml
    prometheus.yml
    grafana/
      datasource.yaml
      dashboard.yaml
      dashboards/
        react-production.json
        react-load-test.json
```

| 경로 | 역할 |
|---|---|
| /opt/react | 기존 운영 애플리케이션 |
| /opt/react-monitoring | 운영 모니터링 |

### 5.2 EC2 사전 확인

EC2에 AWS Session Manager로 접속한 후 실행한다.

```bash
sudo -i

free -h
df -h /
docker ps
docker stats --no-stream

curl -fsS http://127.0.0.1:18080/actuator/health

curl -fsS http://127.0.0.1:18080/actuator/prometheus \
  | sed -n '1,15p'

ss -lntp | grep -E ':(3000|9090|9100)\b' || true
```

Backend Health Check 및 Actuator 메트릭 응답을 확인한다.

모니터링 설치에 필요한 메모리와 디스크 여유 공간 및 포트 충돌 여부를 확인한다.

### 5.3 운영 설정 파일 전달

로컬 Git Bash의 프로젝트 루트에서 실행한다.

```bash
bundle=$(mktemp)

tar -czf "$bundle" \
  -C infra/monitoring/production \
  compose.monitoring.prod.yaml \
  prometheus.yml \
  grafana

sha256sum "$bundle"

base64 -w 76 "$bundle"

rm -f "$bundle"
```

SHA-256 체크섬을 기록하고 Base64 문자열을 복사한다.

EC2에서 다음 명령어를 실행한다.

```bash
umask 077

bundle=$(mktemp)

cat > "${bundle}.b64"
```

Base64 문자열 전체를 붙여넣은 후 Enter 및 Ctrl+D를 입력한다.

```bash
base64 -d "${bundle}.b64" > "$bundle"

sha256sum "$bundle"
```

로컬에서 확인한 SHA-256 값과 일치하는지 확인한다.

체크섬이 일치할 때만 압축 해제를 진행한다.

```bash
install -d -m 700 /opt/react-monitoring

tar -xzf "$bundle" \
  -C /opt/react-monitoring \
  --no-same-owner \
  --no-same-permissions

rm -f "$bundle" "${bundle}.b64"

cd /opt/react-monitoring

find grafana -type d -exec chmod 755 {} +
find grafana -type f -exec chmod 644 {} +

chmod 644 compose.monitoring.prod.yaml prometheus.yml

find . -type f
```

### 5.4 Grafana 관리자 인증 설정

최초 설치 시 EC2에서 관리자 비밀번호를 생성한다.

```bash
cd /opt/react-monitoring

umask 077

GRAFANA_PASSWORD=$(openssl rand -hex 16)
```

생성된 비밀번호를 관리자가 안전한 장소에 별도로 보관한다.

필요한 경우 개인 터미널에서 다음 명령어로 생성된 비밀번호를 확인한다.

```bash
echo "$GRAFANA_PASSWORD"
```

비밀번호는 공유 로그, GitHub 및 공개 문서에 포함하지 않는다.

```bash
printf 'GRAFANA_ADMIN_PASSWORD=%s\n' "$GRAFANA_PASSWORD" > .env

chmod 600 .env

unset GRAFANA_PASSWORD
```

파일 권한과 Compose 설정을 확인한다.

```bash
ls -l .env

docker compose -f compose.monitoring.prod.yaml config --quiet
```

Grafana 관리자 계정은 최초 실행 시 초기화된다.

최초 실행 이후에는 .env의 비밀번호를 변경하는 것만으로 기존 관리자 계정의 비밀번호가 변경되지 않는다.

### 5.5 Docker 이미지 다운로드

```bash
docker compose -f compose.monitoring.prod.yaml pull

df -h /
```

### 5.6 Prometheus 설정 검증

```bash
docker compose -f compose.monitoring.prod.yaml \
  run --rm --no-deps --entrypoint /bin/promtool \
  prometheus check config /etc/prometheus/prometheus.yml
```

설정 검증에 성공한 경우 모니터링 환경을 실행한다.

### 5.7 모니터링 실행

```bash
docker compose -f compose.monitoring.prod.yaml up -d

docker compose -f compose.monitoring.prod.yaml ps

docker ps
```

기존 운영 애플리케이션과 별도의 Compose 프로젝트로 실행한다.

## 6. 모니터링 상태 확인

### 6.1 서비스 상태 확인

```bash
curl -fsS http://127.0.0.1:9090/-/ready

curl -fsS http://127.0.0.1:3000/api/health

curl -fsS http://127.0.0.1:9100/metrics \
  | sed -n '1,10p'
```

### 6.2 Prometheus 수집 상태 확인

```bash
curl -fsS http://127.0.0.1:9090/api/v1/targets \
  | python3 -c 'import json,sys; [print(t["labels"]["job"], t["health"], t["lastError"]) for t in json.load(sys.stdin)["data"]["activeTargets"]]'
```

정상 상태:

```text
prometheus up
re-act-backend up
re-act-ec2 up
```

### 6.3 포트 바인딩 확인

```bash
ss -lntp | grep -E ':(3000|9090|9100)\b'
```

정상 상태:

```text
127.0.0.1:3000
127.0.0.1:9090
127.0.0.1:9100
```

모니터링 서비스가 외부 인터페이스에 바인딩되지 않았는지 확인한다.

## 7. Grafana 접속

### 7.1 SSM 포트 포워딩

로컬 PC에 AWS CLI 및 Session Manager Plugin이 설치되어 있어야 한다.

Grafana 접속에 필요한 SSM 세션 실행 권한이 필요하다.

로컬 Git Bash에서 실행한다.

```bash
aws ssm start-session \
  --profile react \
  --region ap-northeast-2 \
  --target i-0ee8e414fbadab01a \
  --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["3000"],"localPortNumber":["13000"]}'
```

포트 포워딩 터미널을 유지한 상태에서 브라우저로 접속한다.

```text
http://127.0.0.1:13000
```

- 사용자 이름: admin
- 비밀번호: 최초 설치 시 설정한 관리자 비밀번호

SSM 포트 포워딩 세션을 종료해도 EC2의 모니터링 컨테이너 및 메트릭 수집은 계속 실행된다.

### 7.2 운영 대시보드

Grafana 데이터 소스 및 대시보드는 설정 파일을 통해 자동 등록한다.

```text
Dashboards
  RE-ACT Production
    RE:ACT Production Monitoring
    RE:ACT Production Load Test
```

### 7.3 대시보드 지표

| 구분 | 지표 |
|---|---|
| 수집 상태 | Prometheus Scrape Target Status |
| EC2 | CPU Usage |
| EC2 | Memory Usage |
| EC2 | Root Disk Usage |
| EC2 | CPU and Memory Usage |
| EC2 | System Load |
| Application | HTTP Request Rate |
| Application | HTTP Response Time (Average, P95, P99) |
| Application | HTTP Error Rate (4xx, 5xx) |
| JVM | Heap 및 Non-Heap Memory |
| JVM | GC Pause Time |
| Database | HikariCP Connection Pool |

운영 대시보드는 기본 시스템 및 애플리케이션 지표를 대상으로 한다.

WebSocket, 채팅, LLM 지표는 부하테스트 대시보드(7.4)에서 확인한다. k6 및 MySQL Exporter 기반 지표는 운영 구성 범위에 포함하지 않는다.

### 7.4 부하테스트 대시보드

`RE:ACT Production Load Test` 는 운영 환경 부하테스트(채팅·투표) 동안 보는 대시보드다. 채팅 한 건이 지나가는 순서대로 패널을 묶었다.

| 구분 | 패널 | 메트릭 |
|---|---|---|
| 0. 입장 | 입장 API 응답 시간(p95, p99), 상태코드별 요청량 | `http_server_requests_seconds` (`POST /api/v1/public/rooms/{joinCode}/participants`). 409 는 정원 초과 등 충돌 |
| 0. 입장 | 전체 API 오류율(4xx, 5xx) | `http_server_requests_seconds` (`/api/` 전체) |
| 1. 연결·수신 | WebSocket 연결 수 | `react_websocket_sessions_active` |
| 1. 연결·수신 | 수신 대기열·스레드 | `executor_queued_tasks`, `executor_active_threads`, `executor_pool_size_threads` (`clientInboundChannelExecutor`) |
| 2. 저장 | 초당 채팅 저장 | `react_chat_messages_saved_total` |
| 2. 저장 | DB 커넥션 풀, 커넥션 획득 시간 | `hikaricp_connections_*`, `hikaricp_connections_acquire_seconds_max` |
| 3. 방송 | 방송 대기열·스레드 | `executor_*` (`clientOutboundChannelExecutor`) |
| 3. 방송 | 초당 채팅 방송 실패 | `react_chat_broadcast_failures_total` |
| 4. 투표 응답 | 응답 API 응답 시간(p95, p99), 요청량·오류 | `http_server_requests_seconds` (`PUT /api/v1/rooms/{roomId}/polls/{pollId}/responses/me`) |
| 5. 자원 | CPU (EC2 전체 / 백엔드) | `node_cpu_seconds_total`, `process_cpu_usage` |
| 5. 자원 | 네트워크 송수신 | `node_network_transmit_bytes_total`, `node_network_receive_bytes_total` |
| 5. 자원 | JVM 힙·스레드·GC | `jvm_memory_*`, `jvm_threads_live_threads`, `jvm_gc_pause_seconds_max` |
| 6. AI | LLM 호출, 추정 비용 | `react_llm_calls_total`, `react_llm_cost_estimated_microusd_total` |

패널은 수집 주기 5초를 기준으로 한다. 평소 30초 수집에서는 rate 기반 패널이 비어 보일 수 있으므로 부하테스트 동안에만 수집 주기를 낮춘다(9.7).

k6 결과는 운영 Prometheus 로 보내지 않는다. 부하테스트를 실행한 PC 에 따로 저장하고 시각을 맞춰 비교한다.

## 8. HTTP 메트릭 검증

HTTP 대시보드는 `/api/` 경로의 요청을 집계한다.

Actuator Health Check 요청은 HTTP 대시보드 집계 대상에서 제외된다.

API 요청이 없거나 충분한 수집 샘플이 없는 경우 일부 그래프에 No data가 표시될 수 있다.

### 8.1 API 요청 발생

인증 없이 호출 가능한 CSRF 토큰 발급 API를 이용하여 HTTP 메트릭 수집 여부를 확인한다.

```bash
for i in {1..60}; do
  curl -s -o /dev/null \
    -w "%{http_code}\n" \
    http://127.0.0.1:18080/api/v1/auth/csrf
  sleep 1
done
```

위 요청은 모니터링 기능 검증을 위한 소량의 요청이며 성능 측정을 위한 부하 테스트가 아니다.

### 8.2 Actuator 메트릭 확인

```bash
curl -fsS http://127.0.0.1:18080/actuator/prometheus \
  | grep '^http_server_requests_seconds_count' \
  | grep '/api/'
```

### 8.3 Prometheus 메트릭 확인

```bash
curl -fsSG http://127.0.0.1:9090/api/v1/query \
  --data-urlencode 'query=http_server_requests_seconds_count{job="re-act-backend",uri="/api/v1/auth/csrf"}' \
  | python3 -m json.tool
```

초당 요청량을 확인한다.

```bash
curl -fsSG http://127.0.0.1:9090/api/v1/query \
  --data-urlencode 'query=sum(rate(http_server_requests_seconds_count{job="re-act-backend",uri=~"/api/.*"}[2m]))' \
  | python3 -m json.tool
```

### 8.4 Grafana 시각화 확인

Grafana 조회 범위를 Last 5 minutes로 설정한다.

HTTP Request Rate, HTTP Response Time 및 HTTP Error Rate가 표시되는지 확인한다.

HTTP 요청이 없는 구간에서는 응답 시간 및 오류율을 계산할 수 없으므로 그래프에 빈 구간이 발생할 수 있다.

## 9. 운영 관리

### 9.1 로그 확인

```bash
cd /opt/react-monitoring

docker compose -f compose.monitoring.prod.yaml logs --tail=100
```

### 9.2 자원 사용량 확인

```bash
free -h

df -h /

docker stats --no-stream
```

### 9.3 컨테이너 재시작 및 OOM 상태 확인

```bash
docker compose -f compose.monitoring.prod.yaml ps -q \
  | xargs -r docker inspect \
    --format '{{.Name}} RestartCount={{.RestartCount}} OOMKilled={{.State.OOMKilled}}'
```

### 9.4 설정 변경 적용

저장소의 운영 모니터링 설정과 EC2의 설정을 동일하게 유지한다.

설정 변경 시 EC2에 변경 파일을 반영하고 검증한다.

```bash
docker compose -f compose.monitoring.prod.yaml config --quiet

docker compose -f compose.monitoring.prod.yaml up -d
```

특정 서비스의 설정만 변경한 경우 해당 서비스만 적용할 수 있다.

```bash
docker compose -f compose.monitoring.prod.yaml \
  up -d --no-deps prometheus grafana
```

컨테이너 재생성 과정에서 모니터링 접속 또는 메트릭 수집이 일시적으로 중단될 수 있다.

### 9.5 모니터링 중지

운영 서버의 자원이 부족하거나 모니터링 환경에 문제가 발생한 경우 모니터링 서비스만 중지할 수 있다.

```bash
cd /opt/react-monitoring

docker compose -f compose.monitoring.prod.yaml stop
```

기존 운영 애플리케이션 컨테이너에는 영향을 주지 않는다.

재실행:

```bash
docker compose -f compose.monitoring.prod.yaml up -d
```

수집 데이터 및 Grafana 설정을 유지하기 위해 `docker compose down -v`를 사용하지 않는다.

### 9.6 기존 운영 서비스 확인

```bash
docker ps

curl -fsS http://127.0.0.1:18080/actuator/health
```

### 9.7 부하테스트 동안 수집 주기 변경

부하테스트 시작 전에 수집 주기를 30초에서 5초로 낮추고, 끝나면 되돌린다. 저장소의 `prometheus.yml` 은 30초로 유지하므로 테스트 동안에만 EC2 설정이 저장소와 다르다.

```bash
cd /opt/react-monitoring

# 5초로 변경
sed -i 's/^  scrape_interval: 30s/  scrape_interval: 5s/' prometheus.yml
grep -n 'scrape_interval' prometheus.yml

docker compose -f compose.monitoring.prod.yaml \
  run --rm --no-deps --entrypoint /bin/promtool \
  prometheus check config /etc/prometheus/prometheus.yml

docker compose -f compose.monitoring.prod.yaml \
  up -d --no-deps --force-recreate prometheus
```

`sed -i` 는 파일을 새로 만들기 때문에, 파일 하나만 마운트한 컨테이너는 다시 만들어야 바뀐 설정을 읽는다. 수집 데이터는 `prometheus-data` Volume 에 남는다.

테스트가 끝나면 같은 방법으로 되돌린다.

```bash
sed -i 's/^  scrape_interval: 5s/  scrape_interval: 30s/' prometheus.yml

docker compose -f compose.monitoring.prod.yaml \
  up -d --no-deps --force-recreate prometheus
```

5초 수집 동안 Prometheus 메모리 사용량을 `docker stats --no-stream` 으로 확인한다. 메모리 제한은 384 MiB 다.

## 10. 운영 검증 기록

2026-12-01 ~ 2026-12-02 KST 기준으로 운영 EC2에서 모니터링 구축 및 검증을 수행하였다.

### 10.1 설정 및 설치 검증

- 로컬 및 운영 모니터링 디렉터리 분리 완료
- 로컬 모니터링 Compose 설정 검증 성공
- STT 혼합 부하 테스트 Compose 설정 검증 성공
- 운영 모니터링 Compose 설정 검증 성공
- MySQL Exporter 인증 설정 Git 제외 확인
- 운영 설정 파일 전송 및 SHA-256 무결성 검증 성공
- Prometheus 설정 파일 promtool 검증 성공
- 운영 모니터링 컨테이너 3개 실행 성공
- 최종 로컬 및 EC2 Compose 설정 일치 확인

### 10.2 메트릭 수집 검증

| 수집 대상 | 검증 결과 |
|---|---|
| prometheus | UP |
| re-act-backend | UP |
| re-act-ec2 | UP |

- Spring Boot Actuator 메트릭 응답 확인
- Node Exporter 시스템 메트릭 응답 확인
- Prometheus HTTP 요청 메트릭 수집 확인
- PromQL 조회 성공
- API 요청에 따른 HTTP 요청량 및 응답 시간 변화 확인

### 10.3 Grafana 검증

- AWS SSM 포트 포워딩 접속 성공
- Grafana 관리자 로그인 성공
- Grafana 내부 데이터베이스 정상 확인
- Prometheus 데이터 소스 자동 등록 확인
- 운영 대시보드 자동 등록 확인
- EC2 CPU, 메모리, 디스크 및 시스템 부하 시각화 확인
- JVM 메모리 및 GC 지표 시각화 확인
- HikariCP 커넥션 풀 시각화 확인
- HTTP 요청량 및 평균, P95, P99 응답 시간 시각화 확인
- HTTP 오류율 시각화 확인

### 10.4 컨테이너 자원 제한 조정

초기 적용된 Grafana 메모리 제한이 384 MiB인 상태에서 메모리 상한 대비 사용률이 90.71%까지 확인되었다.

Prometheus와 Grafana의 자원 제한을 의도한 설정으로 수정하였다.

| 컨테이너 | 수정 전 메모리 제한 | 수정 후 메모리 제한 |
|---|---:|---:|
| Prometheus | 512 MiB | 384 MiB |
| Grafana | 384 MiB | 512 MiB |
| Node Exporter | 64 MiB | 64 MiB |

전체 메모리 제한 합계는 960 MiB로 유지하였다.

자원 제한 변경을 위해 Prometheus와 Grafana 컨테이너를 재생성하였다.

재생성 이후 기존 Prometheus 수집 데이터 및 Grafana 대시보드가 유지됨을 확인하였다.

### 10.5 운영 서버 자원 비교

| 항목 | 설치 전 | 최종 검증 |
|---|---:|---:|
| 전체 메모리 | 3.7 GiB | 3.7 GiB |
| 사용 메모리 | 1.4 GiB | 1.7 GiB |
| 가용 메모리 | 2.2 GiB | 1.8 GiB |
| Swap 사용량 | 0 B | 0 B |
| 디스크 사용량 | 8.3G | 11G |
| 디스크 여유 공간 | 12G | 9.4G |
| 디스크 사용률 | 42% | 54% |
| 실행 컨테이너 | 5개 | 8개 |

### 10.6 모니터링 컨테이너 최종 자원 사용량

| 컨테이너 | CPU 사용률 | 메모리 사용량 | 메모리 제한 대비 사용률 |
|---|---:|---:|---:|
| Grafana | 1.15% | 385.4 MiB / 512 MiB | 75.28% |
| Prometheus | 0.25% | 33.98 MiB / 384 MiB | 8.85% |
| Node Exporter | 0.00% | 16.79 MiB / 64 MiB | 26.24% |

모니터링 컨테이너의 메모리 사용량 합계는 약 436 MiB로 확인되었다.

### 10.7 기존 운영 서비스 및 보안 검증

- 기존 운영 컨테이너 5개 유지 확인
- 기존 운영 컨테이너 재생성 없음
- MySQL 및 Redis healthy 상태 확인
- Backend Health Check UP 확인
- Grafana 내부 데이터베이스 정상 확인
- 모니터링 포트 3개 루프백 바인딩 확인
- 현재 모니터링 컨테이너 RestartCount 모두 0 확인
- 현재 모니터링 컨테이너 OOMKilled 모두 false 확인

### 10.8 검증 범위 및 제한 사항

이번 검증은 운영 서버의 저부하 상태에서 기본 모니터링 기능이 정상적으로 동작하는지 확인하는 것을 목적으로 한다.

장시간 운영 안정성 및 실제 고부하 상황에서의 자원 사용량까지 검증한 것은 아니다.

운영 모니터링은 수동 설치 방식이며 기존 애플리케이션 CI/CD와 독립적으로 관리한다.

장애 알림, 로그 통합 수집, 컨테이너별 상세 메트릭 수집 및 별도 모니터링 서버는 이번 구축 범위에 포함하지 않는다.