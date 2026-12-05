# RE:ACT 운영 배포 가이드 (SCRUM-87, SCRUM-88)

> 이 문서는 RE:ACT의 현재 CI/CD 구성과 EC2 운영 배포 절차, 도메인 및 HTTPS 설정을 설명한다.
>
> 최초 Terraform 인프라 구축과 Hello World 공개 검증 과정은 [SCRUM-86 과거 기록](./deployment-scrum86-history.md)에 보관했다. 당시 사용한 `infra/preview/` 파일은 SCRUM-88에서 삭제했으며, 현재 운영에 사용하지 않는다.

## 1. 배포 구성

- 운영 주소: https://www.re-act.site
- AWS 리전: `ap-northeast-2` (서울)
- 서버: EC2 `react-ec2`, Amazon Linux 2023
- Terraform 기본 인스턴스 타입: `t3.medium`(2 vCPU, 4GiB RAM)
- Terraform 기본 Root EBS 용량: 20GiB
- 실행 서비스: Nginx Proxy Manager 2.17.1, Spring Boot Backend, Nginx 기반 Frontend, MySQL 8.4, Redis 7.4
- DNS: 가비아 A 레코드와 EC2 탄력적 IP 연결
- HTTPS: Nginx Proxy Manager 및 Let's Encrypt 인증서
- 배포 경로: GitHub Actions → GHCR 이미지 게시 → AWS Systems Manager(SSM) → EC2 Docker Compose
- 이미지 버전: Git 커밋의 전체 SHA(40자리)를 Backend·Frontend 이미지 태그로 사용
- EC2 운영 경로: `/opt/react`

최초 인프라 구성은 `t3.small`을 기준으로 진행했으며, 현재 Terraform의 기본 인스턴스 타입은 `t3.medium`이다. 실제 운영 인스턴스의 타입과 디스크 용량은 AWS 콘솔에서 확인한다.

Backend, Frontend, MySQL, Redis, Nginx Proxy Manager는 동일한 EC2에서 실행한다. MySQL은 별도의 RDS가 아닌 Docker 컨테이너를 사용한다.

Prometheus·Grafana 모니터링 구성은 운영 Docker Compose와 분리하여 관리한다. 로컬 개발 및 부하 테스트 환경과 EC2 운영 모니터링 환경은 별도로 구성한다.

- [로컬 모니터링 구성](../../infra/monitoring/local/)
- [AWS 운영 모니터링 가이드](monitoring.md)

### 요청 처리 구조

```text
사용자 → Nginx Proxy Manager (80/443)
              ↓
         Frontend Nginx (web:80)
              ├── /     → React 정적 파일
              ├── /api/ → Spring Boot (backend:8080)
              └── /ws   → Spring Boot (backend:8080)
```

Frontend, REST API, WebSocket은 동일한 도메인을 사용한다. 별도의 API 서브도메인을 사용하지 않으며, Frontend Nginx에서 요청 경로에 따라 Backend로 전달한다.

### WebSocket 연결 제한

반복적인 연결 요청과 과도한 동시 연결로 인한 Backend 자원 소모를 줄이기 위해 `frontend/nginx.conf`에서 IP별 제한을 적용한다.

| 항목 | 설정값 |
|---|---|
| 적용 경로 | `location /ws` |
| 제한 기준 | `$client_ip` |
| 요청 빈도 | `20r/s` |
| 순간 초과 요청 허용 | `burst=400 nodelay` |
| 동시 연결 수 | IP당 400개 |
| 요청 빈도 관리 zone | `ws_rate:10m` |
| 동시 연결 관리 zone | `ws_conn:10m` |
| 제한 초과 응답 | HTTP 429 |

- NPM이 전달한 `X-Real-IP`를 클라이언트 IP로 사용하며, 헤더가 없으면 `$remote_addr`를 사용한다.
- 운영 환경에서는 신뢰할 수 있는 프록시만 Frontend 컨테이너에 접근할 수 있어야 한다. 외부 요청이 전달 IP 헤더를 임의로 지정할 수 없도록 NPM의 설정과 네트워크 접근 범위를 유지한다.
- 동일한 공인 IP를 공유하는 학교·강의실 등의 동시 접속과 재연결을 고려하여 초기 제한값을 설정한다.
- IP별 제한은 전체 서버의 동시 연결 수 제한이 아니다. 운영 서버의 처리 용량을 보장하지 않으며, 정상 사용자 차단 여부와 서버 자원 사용량을 확인하여 조정한다.
- 기존 WebSocket 인증·인가 및 채팅 전송 제한은 그대로 유지한다.

### 운영 포트

| 서비스 | EC2 호스트 포트 | 외부 접근 |
|---|---|---|
| NPM HTTP | `80` | 허용 |
| NPM HTTPS | `443` | 허용 |
| NPM 관리자 페이지 | `81` | 보안 그룹에서 차단 |
| Frontend | `127.0.0.1:18081` | EC2 내부에서만 접근 |
| Backend | `127.0.0.1:18080` | EC2 내부에서만 접근 |
| MySQL | 미공개 | Docker 내부 네트워크 |
| Redis | 미공개 | Docker 내부 네트워크 |

### 관련 파일

| 경로 | 역할 |
|---|---|
| `.github/workflows/ci.yml` | 빌드·테스트, 빌드 결과물 저장 및 Docker Compose Smoke Test |
| `.github/workflows/cd.yml` | CI 호출, 검증된 이미지 GHCR 게시, SSM 배포 |
| `backend/Dockerfile` | 로컬 개발용 Backend 이미지 빌드 |
| `backend/Dockerfile.prod` | CI에서 생성한 실행용 JAR를 사용하여 Backend 이미지 생성 |
| `frontend/Dockerfile` | 로컬 개발용 Frontend 이미지 빌드 |
| `frontend/Dockerfile.prod` | CI에서 생성한 정적 파일을 사용하여 Frontend 이미지 생성 |
| `frontend/nginx.conf` | 정적 파일 서비스 및 `/api`, `/ws` 프록시 |
| `infra/deploy/compose.prod.yaml` | EC2 운영용 Docker Compose |
| `infra/deploy/deploy.sh` | 이미지 교체, 상태 확인 및 실패 시 롤백 시도 |
| `infra/terraform/` | AWS 네트워크·보안 그룹·EC2 등 인프라 정의 |
| `docker-compose.yml` | 로컬 개발 및 CI 검증용 구성(EC2 운영 배포에는 사용하지 않음) |
| `docker-compose.ci.yml` | CI에서 미리 생성한 이미지를 사용하는 Docker Compose 추가 구성 |
| `infra/k6/` | 강연방 입장·WebSocket·채팅·투표·보고서 부하 테스트 |
| `backend/src/main/resources/application.yml` | 공통 설정 및 서비스 운영 제한 |
| `infra/monitoring/local/` | 로컬 Prometheus·Grafana·MySQL exporter 구성 |
| `infra/monitoring/production/` | 운영 Prometheus·Grafana·Node Exporter 구성 |
| `docs/aws/monitoring.md` | 운영 모니터링 설치 및 관리 가이드 |

## 2. 배포 검증 기록

### GitHub Actions에서 검증한 내용

- **최초 자동배포 성공:** 2026-11-23, 커밋 `9689fce0e1bf4cd6a2c2759eab894daee0c278ee`
- [해당 GitHub Actions 실행 기록](https://github.com/prgrms-be-devcourse/NBE12-14-final-SSAK3/actions/runs/45122700448)
- Backend 테스트, Frontend 테스트·빌드 및 Docker Compose Smoke Test 통과
- Backend·Frontend GHCR 이미지 SHA 태그 게시 성공
- AWS SSM을 이용한 운영 Compose·배포 스크립트 전달 및 EC2 자동배포 성공

### EC2에서 별도로 확인한 내용

- MySQL, Redis, Backend, Frontend 컨테이너 4개 실행
- MySQL·Redis `healthy` 상태 및 Spring Boot `/actuator/health` 응답 `{"status":"UP"}` 확인
- 최초 배포 당시 외부 공인 IP의 HTTP 주소에서 RE:ACT 웹 화면 표시 확인
- **최초 배포 당시** 운영 MySQL `users` 테이블 데이터 수 0명 확인(로컬 개발 DB 데이터는 자동 이전되지 않음)
- Gemini·OpenAI 관련 운영 환경변수 입력 및 Backend 컨테이너 재생성 후 Health Check `UP` 확인

### SCRUM-87 도메인 및 HTTPS 적용 검증

- **HTTPS 적용:** 2026-11-24
- 가비아 DNS A 레코드와 EC2 탄력적 IP 연결
- Nginx Proxy Manager를 포함한 운영 컨테이너 5개 실행 확인
- Let's Encrypt 인증서 발급 및 HTTPS 접속 확인
- HTTP 요청의 HTTPS 리디렉션 확인(`301 Moved Permanently`)
- 공개 HTTPS 주소 응답 확인(`HTTP/2 200`)
- 운영 환경변수를 HTTPS 도메인 기준으로 변경
- Backend·Frontend 컨테이너 재생성 후 Health Check `UP` 확인
- `/api/v1/auth/csrf` 응답 `HTTP/2 200` 확인
- `HOST_SESSION` 쿠키의 `Secure`, `HttpOnly`, `SameSite=Lax` 속성 확인
- 브라우저에서 로그인, 강연방 및 청중 채팅 등 주요 기능 동작 확인
- NPM 관리자 포트(81) 인바운드 규칙 삭제 및 외부 TCP 연결 차단 확인

### 강연방 운영 제한 검증

- 전체 LIVE 강연방 수 제한 없음
- 강연자별 동시 LIVE 강연방 최대 1개 제한 구현
- 강연방별 활성 청중 정원 50명 제한 구현
- 최대 강연 시간 180분 및 자동 종료 구현
- 신규 운영 제한 테스트 및 전체 백엔드 회귀 테스트 로컬 실행 성공
- V18 Flyway 마이그레이션 검증 추가

위 내용은 로컬 백엔드 구현 및 테스트 결과이며, 실제 운영 EC2에 해당 변경사항이 배포되었거나 목표 규모의 성능 검증이 완료되었음을 의미하지 않는다.

### 별도 검증이 필요한 내용

- 여러 사용자의 동시 강연방 입장·채팅·투표·WebSocket 기능
- 성능 검증 목표 규모인 6개 LIVE 강연방 × 50명 등록 청중의 실제 동시 사용 성능
- 최대 강연 시간에 따른 자동 종료 및 장시간 강연 안정성
- Gemini 및 OpenAI 분석·보고서 내용의 정확성과 예외 상황
- 실제 사용량에서의 메모리·성능·안정성
- Let's Encrypt 인증서의 실제 자동 갱신
- **배포 실패를 의도적으로 발생시킨 롤백 시나리오**(현재는 복구 로직 구현 상태)

## 3. GitHub Actions 실행 조건

### 기본 동작

| 이벤트 | CI | CD |
|---|---|---|
| develop 대상 PR | 실행 | 실행하지 않음 |
| main 대상 PR | 실행 | 실행하지 않음 |
| 작업 브랜치 일반 Push | 실행하지 않음 | 실행하지 않음 |
| develop Push | 실행하지 않음 | 실행하지 않음 |
| main Push | CD에서 CI 재검증 | GHCR 게시 및 EC2 자동배포 |
| 수동 실행 (`deploy=false`) | CD에서 CI 실행 | 배포하지 않음 |
| main 수동 실행 (`deploy=true`) | CD에서 CI 재검증 | GHCR 게시 및 EC2 배포 |

- **SCRUM-88:** GitHub Actions CI/CD, GHCR 이미지 게시, AWS SSM 자동배포 구현 및 최초 배포 검증 완료.
- 작업 브랜치의 임시 배포 조건은 제거했으며, 운영 자동배포는 `main` Push를 기준으로 실행한다.
- `workflow_dispatch` UI의 사용 가능 여부는 기본 브랜치에 있는 워크플로 정의를 따른다.

`develop`에 PR을 Merge하더라도 EC2 자동배포가 바로 실행되지는 않는다. 운영 자동배포 트리거는 `main` Push이다.

### 빌드 결과물 및 Docker 이미지 재사용

CI에서 생성한 Backend·Frontend 빌드 결과물을 재사용하여 Docker 이미지 생성 과정에서 중복 빌드를 수행하지 않는다.

1. Backend Build & Test에서 Gradle 빌드·테스트를 수행하고 실행용 JAR를 `backend-jar` Artifact로 저장한다.
2. Frontend Build에서 npm 테스트·빌드를 수행하고 정적 파일을 `frontend-dist` Artifact로 저장한다.
3. Docker Compose Smoke Test에서 각 Artifact를 다운로드하고 배포용 Dockerfile을 사용하여 이미지를 생성한다.
4. `docker-compose.ci.yml`과 `--no-build` 옵션을 사용하여 생성된 이미지로 서비스 실행 및 상태 확인을 수행한다.
5. 실제 배포가 필요한 경우 Smoke Test를 통과한 이미지를 `verified-images` Artifact로 저장한다.
6. CD에서 검증된 이미지를 불러와 Git 커밋 SHA를 태그로 지정하고 GHCR에 게시한다.
7. AWS SSM을 이용하여 EC2에 배포한다.

- Backend·Frontend 의존성 설치 및 애플리케이션 빌드는 각 CI Job에서 수행한다.
- Docker 이미지 생성 과정에서는 Gradle 및 npm 빌드를 다시 실행하지 않는다.
- PR 및 검증 전용 수동 실행(`deploy=false`)에서는 배포용 이미지 Artifact를 저장하지 않는다.
- 기존 Gradle·npm 캐시를 유지하여 외부 의존성의 중복 다운로드를 줄인다.
- Artifact 보관 기간은 7일이다.
- 최초 의존성 다운로드 시 외부 저장소 장애 및 요청 제한이 발생할 수 있다.
- 기존 로컬 개발용 Dockerfile과 EC2 운영 Compose 및 배포 스크립트는 유지한다.

## 4. 사전 준비 및 비밀값 관리

### GitHub 설정

- Repository Secrets: `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`
- GHCR 쓰기 인증: GitHub Actions의 `GITHUB_TOKEN`
- AWS IAM 권한: 필요한 SSM 명령 전송 및 실행 상태 조회 권한

현재 배포는 **AWS Access Key 방식**을 사용한다. AWS OIDC 전환은 아직 적용하지 않았다.

### EC2 설정

- Docker·Docker Compose 및 SSM Agent 구동
- `/opt/react/.env`: 운영 환경변수 파일(root 소유, 권한 `600`)
- `/root/.docker/config.json`: root 계정의 GHCR 이미지 읽기 인증 파일(권한 `600`)

운영 `.env`의 주요 변수 예시(실제 비밀값은 문서에 기록하지 않음):

```dotenv
MYSQL_ROOT_PASSWORD=<EC2에만 저장하는 비밀번호>
MYSQL_DATABASE=react
MYSQL_USER=react
MYSQL_PASSWORD=<EC2에만 저장하는 비밀번호>
PARTICIPANT_JOIN_SECRET=<Base64로 인코딩한 충분히 긴 비밀키>
ROOM_JOIN_BASE_URL=https://www.re-act.site
CORS_ALLOWED_ORIGINS=https://www.re-act.site
SESSION_COOKIE_SECURE=true
GEMINI_API_KEY=<Gemini API 키>
GEMINI_MODEL=<실제로 사용 가능한 모델명>
OPENAI_API_KEY=<OpenAI API 키>
OPENAI_REPORT_MODEL=gpt-6-luna
OPENAI_REPORT_BACKGROUND_ENABLED=false
OPENAI_REPORT_WEBHOOK_SECRET=
REPORT_ALERT_WEBHOOK_URL=
```

- `ROOM_JOIN_BASE_URL`은 강연방 QR 코드 및 청중 참여 링크의 기준 주소로 사용한다.
- `CORS_ALLOWED_ORIGINS`는 운영 HTTPS 도메인과 일치하도록 설정한다.
- `SESSION_COOKIE_SECURE=true`로 설정하여 HTTPS에서만 세션 쿠키가 전송되도록 한다.
- `PARTICIPANT_JOIN_SECRET`는 **Base64 디코딩 결과 최소 32바이트**여야 한다. 형식이나 길이가 올바르지 않으면 Backend가 시작되지 않을 수 있다.
- 위의 꺾쇠괄호 값은 설명을 위한 자리표시자이며, 그대로 사용하면 안 된다.
- 실제 비밀번호·API 키·GHCR 토큰은 Git, 문서, Docker 이미지나 공개 로그에 포함하지 않는다.
- CI 테스트용 값이나 `.env.example`의 예시 비밀값을 운영에서 재사용하지 않는다.
- OpenAI 및 Gemini 외부 API 호출에는 별도의 사용량·요금·모델 지원 여부 확인이 필요하다.

### 서비스 운영 제한

Backend의 `application.yml`에는 다음 서비스 운영 제한을 설정한다.

| 환경변수 | Spring 설정 | 기본값 |
|---|---|---|
| `MAX_LIVE_ROOMS_PER_HOST` | `app.limits.max-live-rooms-per-host` | `1` |
| `MAX_PARTICIPANTS_PER_ROOM` | `app.limits.max-participants-per-room` | `50` |
| `MAX_LECTURE_DURATION` | `app.limits.max-lecture-duration` | `180m` |
| `ROOM_EXPIRY_CHECK_INTERVAL_MS` | `app.limits.expiry-check-interval-ms` | `1000` |

### 실시간 처리 용량

채팅처럼 DB 응답을 기다리는 STOMP 수신 처리의 스레드 수와 DB 커넥션 풀 크기를 설정한다.

| 환경변수 | Spring 설정 | 기본값 |
|---|---|---|
| `WS_INBOUND_THREADS` | `app.websocket.inbound-threads` | `16` |
| `DB_POOL_SIZE` | `spring.datasource.hikari.maximum-pool-size` | `30` |

수신 스레드는 커넥션 풀보다 크게 두지 않는다. 스레드만 늘리면 병목이 커넥션 대기로 옮겨 간다. 풀을 키우면 MySQL `max_connections`(기본 151)와 단일 EC2의 메모리 여유를 함께 확인한다. 로컬 측정에서 방 6개 × 청중 50명이 초당 1건씩 채팅할 때, 기본 스레드 수(2 vCPU 기준 4개)와 풀 10에서는 전달 p95가 10~16초였고 스레드 16개·풀 30에서는 0.14초였다.

전체 LIVE 강연방 수와 전체 청중 수에는 별도의 상한을 두지 않는다. 성능 검증 목표는 6개 강연방 × 50명이다.

청중 정원은 현재 구독 중인 청중과 최근 60초 이내 입장한 청중의 고유 ID를 기준으로 한다. READY 상태의 청중도 해당 강연방의 정원에 포함한다.

최대 강연 시간은 시작 시각을 기준으로 계산하고 서버 스케줄러가 만료된 LIVE 강연방을 자동 종료한다. 스케줄러 실행 간격과 실제 처리 시간에 따라 종료 시점이 늦어질 수 있다.

현재 운영 Compose에는 위 환경변수를 Backend 컨테이너에 전달하는 항목이 별도로 정의되어 있지 않다. 따라서 별도 전달 설정이 없다면 `application.yml`의 기본값이 적용되며, EC2의 `.env`에 값을 추가하는 것만으로는 컨테이너의 운영 제한이 변경되지 않는다.

운영 제한값을 변경할 필요가 있는 경우 `infra/deploy/compose.prod.yaml`의 Backend 환경변수 전달 설정을 먼저 반영한다. 이후 운영 `.env` 변경 및 컨테이너 재생성 절차를 수행한다.

운영 제한은 서버 자원 사용량을 제어하기 위한 정책이다. 해당 인원을 실제로 동시에 처리할 수 있는지는 부하 테스트를 통해 별도로 검증한다. [기능 정의서](../feature-spec.md)

### OpenAI 보고서 완료 웹훅

기본 설정은 동기 호출이다. 백그라운드 생성을 켜면 서버가 응답 ID를 저장하고 같은 결과를 조회할 수 있다. OpenAI에 `background=true`, `store=true`를 보내므로 프로젝트의 모델 이용 권한과 데이터 보관 정책을 먼저 확인한다. `OPENAI_REPORT_MODEL`의 기본값은 `gpt-6-luna`이며 실제 운영 프로젝트에서 접근 가능한 모델을 지정한다. [OpenAI 백그라운드 모드](https://developers.openai.com/api/docs/guides/background)

1. 보고서 API 키와 같은 OpenAI 프로젝트의 **Settings → Webhooks**에서 공개 HTTPS 주소 `https://www.re-act.site/api/v1/webhooks/openai`를 등록한다. 이벤트는 `response.completed`, `response.failed`, `response.incomplete`, `response.cancelled`를 선택한다. [OpenAI 웹훅 설정](https://developers.openai.com/api/docs/guides/webhooks) · [지원 이벤트](https://developers.openai.com/api/reference/resources/webhooks/methods/create)
2. 발급된 서명 키(`whsec_…`)를 운영 서버 `/opt/react/.env`의 `OPENAI_REPORT_WEBHOOK_SECRET`에 보관하고 `OPENAI_REPORT_BACKGROUND_ENABLED=true`를 설정한다. [Backend 전용 변수 수정](#backend-전용-변수-수정) 절차로 `backend`와 `web`을 함께 재생성한다.
3. 프록시가 원본 본문과 `webhook-id`, `webhook-timestamp`, `webhook-signature`를 백엔드까지 전달하고 서버 시계가 동기화되어야 한다. 서명이 유효한 지원 이벤트에 대한 `204`는 이벤트 접수만 확인한다. 실제 생성부터 확인하려면 테스트용 강연 보고서의 결과가 종료 화면의 ‘회고 보고서 보기’까지 이어지는지 확인한다. `401`이면 서명 키·프록시·시계(허용 오차 5분)를, `503`이면 DB 접수 가능 여부와 키 설정을 확인한다. 백그라운드 모드를 켠 서버는 유효한 서명 키를 설정해야 기동한다.

응답 ID가 이미 DB에 있으면 웹훅을 받지 못해도 서버가 같은 ID를 조회한다. 생성 요청의 응답을 잃어 ID가 없으면 웹훅으로 그 요청을 식별해야 한다. 기능을 다시 끌 때도 처리 중인 기존 시도에는 API 키와 웹훅 설정을 유지한다. [상태별 처리 및 검증 범위](../experiments/report-background-recovery.md)

### 보고서 AI 오류 알림

1. Discord의 **서버 설정 → 연동 → 웹훅**에서 웹훅을 만들고 개발자 알림을 받을 텍스트 채널을 선택한다. [Discord 웹훅 설정 안내](https://support.discord.com/hc/en-us/articles/228383668-Intro-to-Webhooks)
2. 웹훅 URL을 복사해 운영 서버 `/opt/react/.env`의 `REPORT_ALERT_WEBHOOK_URL`에 설정한다. 주소에 비밀 토큰이 들어 있으므로 서버에만 보관한다.
3. 아래 ‘Backend 전용 변수 수정’ 절차로 새 값을 적용한다.

보고서의 AI 요청이나 결과 검증이 실패하면 보고서 상태와 알림을 MySQL에 함께 저장한다. 서버는 30초 간격으로 최대 20건을 묶어 보고서 ID, 최초 생성·재시도 구분, UTC 발생 시간 범위와 진단 코드를 Discord로 보낸다. 예를 들어 `OPENAI_HTTP_503`은 OpenAI 서버 오류, `OPENAI_HTTP_429_QUOTA`는 이용 한도, `INVALID_REPORT_EVIDENCE`는 보고서의 근거 검증 실패를 뜻한다.

Discord가 생성한 메시지 ID를 회신하면 해당 알림을 대기 목록에서 지운다. 전송이 실패하거나 확인 응답을 받지 못하면 5분 뒤부터 다시 시도한다. 전송 도중 프로세스가 중단되면 다른 작업자가 2분 뒤부터 이어받으므로 같은 알림이 다시 도착할 수 있다.

주소가 비어 있으면 알림은 DB에서 대기한다. 설정 전에 쌓인 새 알림도 주소를 연결하면 전송한다. 현재 대기 건수와 가장 오래된 오류 시각은 다음 쿼리로 확인한다.

```sql
SELECT COUNT(*) AS pending_alerts, MIN(created_at) AS oldest_failure_utc
FROM report_alert_outbox;
```

### 도메인 및 HTTPS 설정 (SCRUM-87)

가비아 DNS에서 다음과 같이 A 레코드를 설정한다.

| 타입 | 호스트 | 값 |
|---|---|---|
| A | `www` | EC2 탄력적 IP |

Frontend와 Backend는 동일한 도메인을 사용하므로 별도의 `api` 레코드는 필요하지 않다.

Nginx Proxy Manager는 운영 Docker Compose에 포함되어 있으며, 별도로 EC2에 설치하지 않는다.

최초 설정 또는 관리자 접근이 필요한 경우 다음 절차를 수행한다.

1. AWS EC2 보안 그룹에서 TCP 81번 포트를 관리자 공인 IP(`/32`)에만 임시 허용한다.
2. `main` Push에 따른 자동배포가 완료되면 NPM 컨테이너 실행 상태를 확인한다.
3. 브라우저에서 `http://<EC2 탄력적 IP>:81`로 접속한다.
4. 최초 접속 시 관리자 계정을 생성한다.
5. Proxy Hosts에서 다음과 같이 설정한다.

| 항목 | 설정값 |
|---|---|
| Domain Names | `www.re-act.site` |
| Scheme | `http` |
| Forward Hostname / IP | `web` |
| Forward Port | `80` |
| Access List | Publicly Accessible |
| Cache Assets | OFF |
| Block Common Exploits | ON |
| Websockets Support | ON |
| SSL Certificate | Let's Encrypt |
| Force SSL | ON |
| HTTP/2 Support | ON |
| HSTS Enabled | OFF |
| HSTS Sub-domains | OFF |
| Use DNS Challenge | OFF |

6. 인증서 발급 후 공개 HTTPS 주소에 접속하여 정상 동작을 확인한다.
7. 운영 `.env`의 도메인 및 세션 쿠키 설정을 변경하고 Backend·Frontend 컨테이너에 반영한다.
8. 서비스 검증을 완료한 후 AWS 보안 그룹의 TCP 81번 인바운드 규칙을 삭제한다.

NPM과 Frontend는 동일한 Docker 네트워크를 사용하므로 `web:80`으로 연결한다. EC2의 공인 IP나 호스트 Health Check 포트인 `18081`을 사용하지 않는다.

NPM에서 HTTPS를 처리하며, Frontend Nginx는 `X-Forwarded-Proto` 등의 전달 헤더를 Backend로 전달한다. Backend는 `SERVER_FORWARD_HEADERS_STRATEGY=framework` 설정을 사용한다.

NPM 설정 및 인증서는 다음 Docker Volume에 저장한다.

- `npm-data`: NPM 설정 및 관리자 계정
- `npm-letsencrypt`: Let's Encrypt 인증서 및 관련 데이터

해당 볼륨을 유지하면 NPM 컨테이너 재생성 시 기존 설정과 인증서를 재사용할 수 있다. 인증서 자동 갱신을 위해 관리자 포트(81)를 공개할 필요는 없다.

**주의:** 최초 NPM 적용 시 기존 80번 포트를 NPM으로 전환하므로 Proxy Host 설정이 완료되기 전까지 서비스 접속이 일시적으로 중단될 수 있다.

## 5. 실제 배포 흐름과 복구 범위

1. GitHub Actions에서 Backend·Frontend 테스트와 Docker Compose Smoke Test를 통과한다.
2. Git SHA를 태그로 하는 Backend·Frontend 이미지를 GHCR에 게시한다.
3. 배포 실행 직전에 원격 브랜치의 최신 SHA와 현재 실행 SHA가 일치하는지 확인한다.
4. AWS SSM으로 운영 Compose와 배포 스크립트를 `/opt/react/.staging`에 전달하고 SHA-256 체크섬을 검증한다.
5. EC2에 기존 운영 Compose·배포 스크립트를 백업한 후, 서버의 `.env`와 GHCR 읽기 인증으로 이미지를 내려받는다. NPM이 포함된 구성에서는 NPM 이미지도 내려받는다.
6. NPM 최초 도입 또는 제거 시 기존 서비스가 사용 중인 80번 포트를 반환한다.
7. `docker compose up -d --no-build --wait --wait-timeout 180`으로 서비스를 실행한다.
8. Spring Boot `/actuator/health`, Frontend HTTP 응답 및 NPM 관리자 페이지 응답을 확인한다.
9. 성공 시 운영 Compose·배포 스크립트를 확정하고 SHA를 `/opt/react/current-image-tag`에 기록한다.

현재 운영 구성의 Health Check 주소는 다음과 같다.

| 대상 | 주소 |
|---|---|
| Backend | `http://127.0.0.1:18080/actuator/health` |
| Frontend | `http://127.0.0.1:18081/` |
| NPM | `http://127.0.0.1:81/` |

배포 스크립트는 최대 30회 재시도하며, 실패한 검사 이후 3초간 대기한다.

내부 Health Check 성공이 공개 HTTPS 및 WebSocket의 정상 동작까지 보장하는 것은 아니므로 배포 완료 후 운영 도메인에서 별도로 확인한다.

배포 실패 시 이전 이미지 태그와 운영 Compose·배포 스크립트로 **복구를 시도**한다. NPM 도입 전 구성으로 복구할 경우 NPM이 사용 중인 80번 포트를 반환한다. 최초 배포에서는 이전 버전이 없으므로 자동 롤백할 수 없다.

**주의:** 이미지·설정 롤백이 데이터베이스의 이전 상태나 운영 `.env` 값을 복원하지는 않는다. Flyway 마이그레이션과 데이터 변경은 별도 백업·호환성 검토가 필요하다.

### DB 마이그레이션

Backend 기동 시 Flyway가 적용되지 않은 마이그레이션을 순서대로 실행한다.

V18 마이그레이션은 전체 강연방 시작 요청의 동시성 제어를 위한 `lecture_room_start_lock` 테이블과 초기 잠금 행(id=1), `lecture_rooms(status, started_at)` 인덱스를 추가한다.

V18을 포함한 Backend 배포 전에는 운영 MySQL 데이터 백업과 이전 이미지의 스키마 호환성을 확인한다.

배포 후에는 Flyway 마이그레이션 성공 여부와 공통 잠금 행의 존재 여부를 확인한다. 공통 잠금 행은 강연 시작 처리에 필요하므로 운영 중 임의로 삭제하지 않는다.

기존 LIVE 강연방과 등록 청중이 새로운 운영 제한을 이미 초과하고 있는 경우, 신규 제한 적용만으로 기존 데이터가 자동 제거되지는 않는다. 제한 변경 전 현재 운영 상태를 확인한다.

## 6. EC2 배포 상태 확인

AWS 콘솔의 EC2 **Session Manager**에서 접속한 후 다음을 실행한다.

```bash
sudo docker ps
sudo docker stats --no-stream
curl --retry 20 --retry-all-errors --retry-delay 3 -fsS \
  http://127.0.0.1:18080/actuator/health
free -h
df -h /
sudo cat /opt/react/current-image-tag
```

확인 기준:

- NPM·Backend·Frontend 컨테이너 실행
- MySQL·Redis 컨테이너 `healthy`
- Health Check 결과 `{"status":"UP"}`
- 브라우저에서 HTTPS 웹 화면 표시(이 결과만으로 로그인·AI 기능 정상 동작을 보장하지 않음)
- 서버 메모리·디스크 여유 확인. Terraform 기본 타입인 `t3.medium`은 4GiB RAM이며, 실제 인스턴스 사양과 Swap 사용 여부는 운영 서버에서 확인한다.
- 부하 테스트 시 JVM Heap, GC, DB 커넥션 사용량, WebSocket 처리 대기열 및 서버 자원 사용량을 함께 확인한다.

### 공개 HTTP 및 HTTPS 확인

```bash
curl -I http://www.re-act.site
curl -I https://www.re-act.site
```

확인 기준:

- HTTP 요청: `301 Moved Permanently`
- 리디렉션 주소: `https://www.re-act.site/`
- HTTPS 요청: `HTTP/2 200`
- TLS 인증서 검증 오류 없음

### API 및 세션 쿠키 확인

```bash
curl -sS -o /dev/null -D - \
  https://www.re-act.site/api/v1/auth/csrf \
  | sed -E 's/(Set-Cookie: [^=]+=)[^;]*/\1[REDACTED]/I'
```

확인 기준:

- `HTTP/2 200`
- `HOST_SESSION` 쿠키 발급
- `Secure`, `HttpOnly`, `SameSite=Lax` 속성 확인

### NPM 관리자 포트 외부 접근 차단 확인

관리자 설정 완료 후 AWS 보안 그룹의 81번 인바운드 규칙을 삭제한다.

로컬 Windows PowerShell에서 다음을 실행한다.

```powershell
Test-NetConnection www.re-act.site -Port 81
```

`TcpTestSucceeded : False`로 외부 연결 차단 여부를 확인한다. EC2 내부에서는 배포 Health Check를 위해 81번 포트에 접근할 수 있어야 한다.

## 7. 운영 환경변수 변경

운영 `.env`는 EC2에만 보관하며 GitHub Actions로 덮어쓰지 않는다.

환경변수 변경 전 기존 파일을 백업한다.

```bash
sudo cp -p /opt/react/.env \
  "/opt/react/.env.backup-$(date +%Y%m%d-%H%M%S)"

sudo vi /opt/react/.env
```

백업 파일에도 운영 비밀값이 포함되므로 접근 권한을 제한하고 Git에 커밋하지 않는다.

### Backend 전용 변수 수정

`CORS_ALLOWED_ORIGINS`, `ROOM_JOIN_BASE_URL`, `SESSION_COOKIE_SECURE`, `GEMINI_API_KEY`, `GEMINI_MODEL`, `OPENAI_API_KEY`, `OPENAI_REPORT_MODEL`, `OPENAI_REPORT_BACKGROUND_ENABLED`, `OPENAI_REPORT_WEBHOOK_SECRET`, `REPORT_ALERT_WEBHOOK_URL`처럼 **Backend 컨테이너에만 주입되는 변수**는 현재 이미지 태그를 유지한 채 컨테이너를 재생성하여 반영할 수 있다.

Backend 재생성 시 Docker 내부 IP가 변경될 수 있으므로 Frontend Nginx도 함께 재생성한다.

```bash
sudo bash -c '
set -euo pipefail
export IMAGE_TAG="$(cat /opt/react/current-image-tag)"
docker compose \
  --env-file /opt/react/.env \
  -f /opt/react/compose.prod.yaml \
  up -d --no-deps --force-recreate --no-build backend web
'

curl --retry 20 --retry-all-errors --retry-delay 3 -fsS \
  http://127.0.0.1:18080/actuator/health
```

HTTPS 관련 환경변수가 실제 컨테이너에 반영되었는지 확인한다.

```bash
sudo docker exec react-app-backend-1 printenv \
  | grep -E '^(ROOM_JOIN_BASE_URL|CORS_ALLOWED_ORIGINS|SESSION_COOKIE_SECURE)='
```

재생성 중에는 서비스 연결이 잠시 중단될 수 있다. 자동배포가 진행 중인 경우에는 위 명령어를 실행하지 않는다.

Health Check가 `UP`이어도 Gemini·OpenAI 키의 유효성과 실제 AI 호출 성공까지 검증된 것은 아니다. 재생성 이후 공개 HTTPS 및 API 응답도 함께 확인한다.

### 서비스 운영 제한 변경 시 주의

운영 제한 설정은 Backend 시작 시 적용된다.

운영 환경에서 기본값 이외의 값을 사용하려면 Compose의 Backend 컨테이너 환경변수 전달 설정을 반영한 뒤 운영 `.env` 값을 변경하고 컨테이너를 재생성한다.

예시:

```dotenv
MAX_LIVE_ROOMS_PER_HOST=1
MAX_PARTICIPANTS_PER_ROOM=50
MAX_LECTURE_DURATION=180m
ROOM_EXPIRY_CHECK_INTERVAL_MS=1000
```

위 값은 현재 Backend의 기본값과 동일하다. Compose 전달 설정이 없는 상태에서는 운영 `.env`를 변경하더라도 해당 값이 Backend 컨테이너에 자동 전달되지 않는다.

환경변수 전달 설정을 반영한 경우 다음 명령으로 컨테이너에 전달된 값을 확인할 수 있다.

```bash
sudo docker exec react-app-backend-1 printenv \
  | grep -E '^(MAX_LIVE_ROOMS_PER_HOST|MAX_PARTICIPANTS_PER_ROOM|MAX_LECTURE_DURATION|ROOM_EXPIRY_CHECK_INTERVAL_MS)='
```

환경변수가 표시되지 않는 경우 Backend의 기본값 적용 여부와 Compose 설정을 확인한다.

운영 제한을 늘릴 경우 기존 서버 사양에서 감당 가능한지 부하 테스트를 수행한다. 제한을 줄일 경우 기존 LIVE 강연방 및 등록 청중에 미치는 영향을 확인한다.

### MySQL 계정·비밀번호 변경 시 주의

`MYSQL_ROOT_PASSWORD`, `MYSQL_USER`, `MYSQL_PASSWORD` 같은 **DB 계정 관련 변수는 위의 Backend 재생성 절차로 변경할 수 없다.**

MySQL은 이미 초기화된 데이터 볼륨의 계정 정보를 사용하므로, `.env` 값만 바꾸거나 컨테이너를 재생성해도 기존 계정·비밀번호는 자동 변경되지 않는다. 운영 DB 백업 후 별도의 계정 변경 절차를 수행해야 한다.

**운영 데이터 초기화를 위해 Docker 볼륨을 삭제하지 않는다.**

## 8. 보안 및 운영 주의 사항

- MySQL·Redis는 인터넷에 직접 공개하지 않는다. Backend Health Check 포트 `18080` 및 Frontend Health Check 포트 `18081`은 `127.0.0.1`에만 바인딩한다.
- 서버 접근은 AWS SSM을 사용하며 SSH 22번 포트는 개방하지 않는다.
- AWS 보안 그룹은 HTTP 80번과 HTTPS 443번 포트만 외부에 공개한다.
- NPM 관리자 포트(81)는 기본적으로 AWS 보안 그룹에서 차단한다. 관리가 필요한 경우에만 관리자 공인 IP에 임시 허용하고 설정 완료 후 삭제한다.
- NPM 관리자 페이지에 직접 접속하는 HTTP 통신은 암호화되지 않으므로 관리자 접근 및 비밀번호 관리에 주의한다.
- `SESSION_COOKIE_SECURE=true`를 유지하고 운영 서비스는 HTTPS 주소를 사용한다.
- HTTP 요청은 NPM에서 HTTPS로 리디렉션한다.
- Let's Encrypt 인증서 자동 갱신을 위해 도메인 DNS 및 인증서 검증에 필요한 외부 접근 설정을 유지한다.
- GitHub Actions 배포 실패 로그에 SSM의 `StandardErrorContent` 전체를 출력하지 않는다. SSM 로그 접근 권한도 제한한다.
- `docker compose down -v`는 운영 MySQL·Redis 데이터 및 NPM 설정·인증서 볼륨을 삭제할 수 있으므로 운영 EC2에서 실행하지 않는다.
- Terraform State, AWS Access Key, GHCR 토큰 및 운영 `.env`는 Git에 커밋하지 않는다.
- 배포 스크립트의 롤백은 이미지·설정 복구이며 DB 백업과 복원을 대체하지 않는다.
- LIVE 강연방이 있는 동안에는 백엔드를 재시작·배포하지 않는다. 접속 중인 청중 목록은 서버 메모리에만 있어서 재시작하면 청중이 다시 연결할 때까지 비어 있고, 그 사이 마감되는 투표의 분모가 응답자만으로 저장되며 정원·접속 인원 표시도 잠시 틀린다.
- 운영 제한 검증과 실제 최대 동시 사용자 처리 성능 검증은 구분한다.
- 운영 서버에서 부하 테스트를 진행할 경우 실제 사용자 영향과 외부 AI API 호출 비용을 사전에 확인한다.
- 모니터링 관리 페이지 및 내부 메트릭 수집 엔드포인트는 불필요하게 외부에 공개하지 않는다.

## 9. 관련 이슈 및 후속 작업

- **SCRUM-86:** Terraform을 이용한 AWS 인프라 구축 및 Hello World 검증. 당시 절차는 별도 역사 문서에 보관
- **SCRUM-88:** GitHub Actions CI/CD, GHCR 이미지 게시, AWS SSM 자동배포 구현 및 최초 배포 검증 완료
- **SCRUM-87:** 도메인 연결, Nginx Proxy Manager 기반 HTTPS/TLS 적용, HTTP → HTTPS 리디렉션, 운영 환경변수 변경 및 서비스 동작 검증 완료
- **통합 테스트:** 다중 사용자 환경에서 로그인·강연방·채팅·투표·Gemini 분석·OpenAI 보고서 생성 검증
- **운영 제한:** 강연자별 동시 강연방 수, 활성 청중 정원, 최대 강연 시간 제한 구현 및 로컬 테스트
- **부하 테스트:** 초기 성능 검증 목표인 6개 LIVE 강연방 × 50명 환경에서 성능 및 안정성 검증
- **운영 설정:** 필요 시 운영 제한 환경변수의 Compose 전달 설정 추가
- **운영 검증:** 실제 사용량에서의 성능·안정성, 배포 실패 시 롤백 및 인증서 자동 갱신 검증

운영 서비스 주소는 https://www.re-act.site 이며, 운영 자동배포 트리거는 `main` Push이다.

## 10. 운영 MySQL 백업 및 복원

### 백업 구성

- 운영 MySQL 8.4 Docker Volume의 데이터를 S3에 백업한다.
- 기존 EC2 IAM Role을 사용하며 별도의 AWS Access Key는 생성하지 않는다.
- Terraform으로 S3 버킷 및 백업용 IAM 정책을 관리한다.
- S3 Public Access Block 및 AES256 서버 측 암호화를 적용한다.
- 백업 파일은 `mysql/` 경로에 저장하며 30일간 보관한다.
- Terraform에서 태그를 지원하는 AWS 리소스에 `Team: devcos-team03` 태그를 적용한다.
- 백업과 운영 배포는 동일한 `.deploy.lock`을 사용하여 동시에 실행하지 않는다.

### 관련 파일

| 경로 | 역할 |
|---|---|
| `infra/terraform/providers.tf` | AWS 리소스 공통 태그 설정 |
| `infra/terraform/s3.tf` | S3 백업 버킷 및 IAM 정책 |
| `infra/terraform/outputs.tf` | S3 백업 버킷 이름 출력 |
| `infra/deploy/backup.sh` | MySQL 덤프, 압축 및 S3 업로드 |
| `infra/deploy/restore.sh` | S3 백업 파일 복원 검증 |
| `infra/deploy/react-mysql-backup.service` | systemd 백업 실행 설정 |
| `infra/deploy/react-mysql-backup.timer` | 매일 17:00 KST 백업 실행 설정 |

### 백업 및 복원 구조

```text
운영 MySQL
    ↓ mysqldump
SQL 덤프 압축 및 SHA-256 확인
    ↓ EC2 IAM Role
S3 Backup Bucket
    ↓ 다운로드 및 무결성 확인
격리된 MySQL 테스트 컨테이너
    ↓
SQL 복원 및 주요 데이터 비교
```

- 운영 애플리케이션 DB 전체를 mysqldump로 백업한다.
- `--single-transaction`을 사용하며 백업 중 DDL 변경을 피한다.
- `--hex-blob`을 사용하여 프로필 사진 등의 바이너리 데이터를 보존한다.
- 압축 파일의 무결성과 SHA-256 체크섬을 확인한다.
- S3에서 백업 파일을 내려받아 격리된 MySQL 컨테이너에서 복원한다.
- 복원 검증 과정에서 운영 MySQL 및 기존 Docker Volume을 수정하지 않는다.
- 복원된 주요 테이블과 데이터 수를 원본과 비교한다.
- EC2 자원이 부족한 경우 허용된 별도 환경에서 복원 검증을 진행한다.

### Terraform 적용

로컬 환경의 `infra/terraform/`에서 실행한다.

```bash
export AWS_PROFILE=react

terraform fmt
terraform validate
terraform state list
terraform plan -out=s3-backup.tfplan
```

기존 리소스에 대한 변경 사항과 신규 리소스 생성 계획을 확인한다.
기존 운영 리소스의 삭제 또는 재생성이 포함된 경우 적용하지 않는다.

```bash
terraform apply s3-backup.tfplan
terraform output -raw mysql_backup_bucket_name
```

2026-12-01 Terraform 적용 결과:

```text
Apply complete! Resources: 5 added, 12 changed, 0 destroyed.
```

- S3 백업 버킷 1개 생성
- S3 공개 접근 차단 설정
- S3 서버 측 암호화 설정
- S3 백업 보관 및 미완료 업로드 정리 정책 설정
- 기존 EC2 IAM Role에 S3 백업 정책 추가
- 기존 AWS 리소스 12개에 Team 태그 추가
- 기존 운영 인프라 삭제 및 재생성 없음

### EC2 설치 및 실행

백업 및 복원 스크립트는 기존 애플리케이션 CD와 분리하여 관리한다.
최초 설치 및 스크립트 변경 시 EC2에 수동으로 반영한다.

#### 사전 준비

- Terraform으로 S3 백업 버킷 및 IAM 정책 생성
- EC2 호스트의 AWS CLI 설치 및 실행 여부 확인
- EC2 IAM Role 사용 여부 확인
- EC2 메모리 및 디스크 여유 공간 확인
- 복원 검증 환경에 MySQL 8.4 이미지 준비

AWS Session Manager로 EC2에 접속한 후 다음을 실행한다.

```bash
aws --version
sudo aws sts get-caller-identity

free -h
df -h
sudo docker ps
sudo docker stats --no-stream
```

복원 검증 환경의 MySQL 이미지를 확인한다.

```bash
sudo docker image inspect mysql:8.4 --format '{{.Id}}'
```

복원 검증 환경에 MySQL 이미지가 없는 경우 다음 명령어로 준비한다.

```bash
sudo docker pull mysql:8.4
```

#### 파일 설치 경로

| 저장소 파일 | EC2 설치 경로 |
|---|---|
| `infra/deploy/backup.sh` | `/opt/react/backup.sh` |
| `infra/deploy/restore.sh` | `/opt/react/restore.sh` |
| `infra/deploy/react-mysql-backup.service` | `/etc/systemd/system/react-mysql-backup.service` |
| `infra/deploy/react-mysql-backup.timer` | `/etc/systemd/system/react-mysql-backup.timer` |

AWS SSM으로 EC2에 접속하여 각 파일을 지정된 경로에 배치한다.

```bash
sudo vi /opt/react/backup.sh
sudo vi /opt/react/restore.sh
sudo vi /etc/systemd/system/react-mysql-backup.service
sudo vi /etc/systemd/system/react-mysql-backup.timer
```

파일 소유자 및 접근 권한을 설정한다.

```bash
sudo chown root:root \
  /opt/react/backup.sh \
  /opt/react/restore.sh \
  /etc/systemd/system/react-mysql-backup.service \
  /etc/systemd/system/react-mysql-backup.timer

sudo chmod 700 /opt/react/backup.sh
sudo chmod 700 /opt/react/restore.sh
sudo chmod 644 /etc/systemd/system/react-mysql-backup.service
sudo chmod 644 /etc/systemd/system/react-mysql-backup.timer

sudo bash -n /opt/react/backup.sh
sudo bash -n /opt/react/restore.sh
```

모든 스크립트와 systemd 설정 파일은 LF 줄바꿈을 사용한다.

#### 수동 백업

로컬 Terraform 출력값에서 S3 버킷 이름을 확인한다.

```bash
terraform output -raw mysql_backup_bucket_name
```

EC2에서 백업 대상 버킷 이름을 설정한다.

```bash
BACKUP_BUCKET="실제-S3-버킷-이름"
```

원본 DB와 복원 DB의 데이터를 비교할 수 있도록 백업 전후에
운영 데이터가 변경되지 않는 시간에 검증을 진행한다.

운영 MySQL의 주요 테이블 및 데이터 수를 확인한다.

```bash
sudo docker exec react-app-mysql-1 sh -c '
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
```

운영 MySQL 백업을 실행한다.

```bash
sudo bash /opt/react/backup.sh "$BACKUP_BUCKET"
```

백업 성공 시 다음 항목을 확인한다.

- MySQL 덤프 및 압축 성공
- gzip 파일 무결성 확인
- S3 업로드 성공
- S3 객체 크기 및 SHA-256 메타데이터 확인
- 백업 파일의 S3 저장 위치

AWS 콘솔의 S3 버킷에서 `mysql/` 경로에 백업 파일이 생성되었는지 확인한다.

#### 수동 복원 검증

백업 결과에 출력된 S3 객체 키를 사용하여 복원을 수행한다.

```bash
OBJECT_KEY="mysql/실제-백업-파일명.sql.gz"

sudo bash /opt/react/restore.sh \
  "$BACKUP_BUCKET" \
  "$OBJECT_KEY" \
  react_restore_test
```

복원 검증 과정에서 다음 항목을 확인한다.

- S3 백업 파일 다운로드 성공
- gzip 파일 무결성 확인
- 다운로드한 파일의 SHA-256 체크섬 일치
- 격리된 MySQL 테스트 컨테이너에서 SQL 복원 성공
- 원본 및 복원 DB의 테이블 목록 비교
- 회원 수 비교
- 프로필 사진 수 및 전체 바이너리 크기 비교
- Flyway 마이그레이션 기록 수 비교
- 테스트 컨테이너 및 임시 파일 정리

SQL 복원 성공과 주요 데이터 일치 검증은 구분하여 기록한다.
주요 테이블 건수 비교만으로 전체 데이터의 완전한 일치를 보장하지는 않는다.

복원 과정에서 운영 MySQL 및 기존 Docker Volume은 변경하지 않는다.

### 자동 백업

- 실행 시각: 매일 17:00 KST
- 실행 방식: systemd timer
- 실행 기록: systemd journal
- 실패 시 재시도: systemd service
- 백업 파일 보관 기간: 30일
- 기존 운영 배포와 백업 실행 시각이 겹치지 않도록 관리한다.

EC2 중지로 실행하지 못한 백업은 Persistent 설정을 통해
타이머가 다시 활성화된 이후 실행한다.
해당 설정은 중지된 EC2를 직접 시작하지 않는다.

#### 자동 백업 활성화

수동 백업 및 복원 검증이 완료된 이후 자동 백업을 활성화한다.

EC2의 `/opt/react/backup.env` 파일을 생성한다.

```bash
printf 'BACKUP_BUCKET=%s\n' "$BACKUP_BUCKET" \
  | sudo tee /opt/react/backup.env

sudo chown root:root /opt/react/backup.env
sudo chmod 600 /opt/react/backup.env
```

systemd 설정을 반영하고 검증한다.

```bash
sudo systemctl daemon-reload

sudo systemd-analyze verify \
  /etc/systemd/system/react-mysql-backup.service \
  /etc/systemd/system/react-mysql-backup.timer
```

백업 서비스를 수동으로 실행한다.

```bash
sudo systemctl start react-mysql-backup.service

sudo journalctl \
  -u react-mysql-backup.service \
  -n 50 \
  --no-pager
```

수동 서비스 실행 및 S3 백업 객체 생성을 확인한 후 타이머를 활성화한다.

```bash
sudo systemctl enable --now react-mysql-backup.timer
sudo systemctl list-timers --all react-mysql-backup.timer
```

#### 자동 백업 상태 확인

```bash
sudo systemctl status react-mysql-backup.timer --no-pager

sudo systemctl list-timers --all react-mysql-backup.timer

sudo journalctl \
  -u react-mysql-backup.service \
  -n 50 \
  --no-pager
```

타이머 활성화 및 다음 실행 시각을 확인한다.
실제 예약 백업의 성공 여부는 실행 기록과 S3 객체를 통해 별도로 검증한다.

#### 자동 백업 중지

자동 백업을 중지해야 하는 경우 다음 명령어를 사용한다.

```bash
sudo systemctl disable --now react-mysql-backup.timer
```

타이머 비활성화는 이미 실행 중인 백업 작업을 중단하지 않는다.

### 백업 범위 및 제한 사항

이번 백업의 대상은 RE:ACT 애플리케이션 MySQL 데이터베이스이다.

다음 항목은 백업 범위에 포함하지 않는다.

- Redis 데이터
- 임시 PDF 파일
- Nginx Proxy Manager 설정
- SSL 인증서
- 운영 환경변수 및 비밀값
- Terraform State

교육용 AWS 계정 지원 종료일인 2026년 12월 21일 이전에
필요한 백업 데이터를 허용된 계정으로 이전하고 복원 검증을 수행해야 한다.

S3 백업은 현재 교육용 AWS 계정에 저장되므로 계정 지원 종료 이후의
데이터 보존을 자동으로 보장하지 않는다.

### 검증 기록

2026-12-01 운영 환경에서 MySQL 백업 및 복원 검증을 수행하였다.

#### Terraform 인프라 검증

- Terraform Validate 성공
- Terraform Plan 검증 완료
- Terraform Apply 성공 (5 added, 12 changed, 0 destroyed)
- S3 백업 버킷 및 IAM 정책 생성 완료
- 기존 Terraform 관리 리소스 12개에 Team 태그 적용
- 기존 운영 인프라 삭제 및 재생성 없음
- 기존 Root EBS 볼륨에 Team 태그 적용 및 AWS CLI 검증 완료
- 기존 Root EBS 20GiB 용량 및 기존 태그 유지 확인

#### MySQL 백업 및 복원 검증

- EC2 IAM Role을 이용한 S3 백업 성공
- MySQL 전체 애플리케이션 DB 덤프 및 압축 성공
- 백업 파일 크기: 656,920 bytes
- S3 백업 파일 다운로드 성공
- gzip 무결성 및 SHA-256 체크섬 검증 성공
- 격리된 MySQL 8.4 테스트 컨테이너에서 SQL 복원 성공
- 복원 검증 이후 테스트 컨테이너 정리 확인

| 검증 항목 | 원본 DB | 복원 DB | 결과 |
|---|---:|---:|---|
| 테이블 수 | 30 | 30 | 일치 |
| 사용자 수 | 7 | 7 | 일치 |
| 프로필 사진 수 | 1 | 1 | 일치 |
| 프로필 사진 데이터 크기 | 7,906 bytes | 7,906 bytes | 일치 |
| Flyway 마이그레이션 기록 수 | 24 | 24 | 일치 |

원본 및 복원 DB의 주요 데이터 조회 결과가 일치함을 확인하였다.
전체 행의 데이터 일치 여부까지 검증한 것은 아니다.

#### 자동 백업 검증

- systemd service 및 timer 설치 완료
- systemd 백업 서비스 수동 실행 성공
- systemd 백업 서비스 실행 시간: 약 3초
- 자동 백업 타이머 활성화 완료
- 매일 17:00 KST 백업 예약 확인
- S3 백업 파일 30일 보관 정책 적용

#### 운영 서비스 검증

- 기존 운영 컨테이너 5개 정상 실행 확인
- MySQL 및 Redis healthy 상태 확인
- Backend Health Check UP 확인
- 백업 및 복원 이후 운영 서비스 정상 동작 확인

| 서버 자원 | 작업 전 | 작업 후 |
|---|---:|---:|
| 메모리 사용량 | 1.3 GiB | 1.4 GiB |
| 가용 메모리 | 2.2 GiB | 2.2 GiB |
| Swap 사용량 | 0 B | 0 B |
| 디스크 사용량 | 8.3 GiB | 8.3 GiB |
| 디스크 사용률 | 42% | 42% |

#### 후속 검증 사항

- 실제 예약 시각의 자동 백업 실행 결과 확인

## 배포 후 JVM 자동 예열

GitHub Actions Repository Variable `ENABLE_DEPLOY_WARMUP`을 `true`로 설정하면 EC2 배포 및 Health Check 성공 후 JVM 예열을 실행한다.

### 실행 방식

- 일회용 예열 계정을 Spring Security PasswordEncoder를 사용하여 생성한다.
- 인증, 청중 입장, STOMP 연결, 채팅, 투표 기능을 순차적으로 실행한다.
- 예열 계정은 AI 분석 및 보고서 생성 대상에서 제외한다.
- 예열 종료 후 기존 회원 탈퇴 서비스를 재사용하여 계정 및 소유 강연방을 삭제한다.
- 강연방 종료와 회원 탈퇴는 별도의 트랜잭션으로 처리한다.
- 예열 실패 시에도 서버 내부에서 데이터 정리를 시도한다.
- 예열 실패는 CD 실패로 표시하며 정상 배포된 애플리케이션은 롤백하지 않는다.

### 비정상 종료 및 복구

예열 실행 도중 비정상 종료된 경우 `/opt/react/.warmup-recovery.env`에 복구 정보가 남는다.

복구 파일은 root 권한으로만 접근하며 내용을 로그, GitHub, 메신저에 공유하지 않는다.

다음 예열 실행에서는 새 계정을 생성하기 전에 기존 예열 계정의 정리를 시도한다.

복구만 필요한 경우 현재 배포 SHA에 대응하는 warmup.sh와 warmup.js를 EC2에 전달한 후 root 권한으로 실행한다.

```bash
bash /path/to/warmup.sh "$(cat /opt/react/current-image-tag)" /path/to/warmup.js --recover-only
```

위 명령어의 `/path/to/`는 실제 스크립트가 위치한 경로로 변경한다.

복구 정보가 없거나 계정 검증에 실패하면 자동 삭제하지 않는다. 운영 DB와 SSM 실행 결과를 확인한 뒤 별도 복구 절차를 진행한다.

운영 예열 기능은 실제 배포 환경에서 검증한 뒤 활성화한다.
