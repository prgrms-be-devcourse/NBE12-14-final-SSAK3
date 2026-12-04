# 운영 복합 부하 테스트에서 느린 DB 요청 찾기

이 절차는 채팅·투표 부하를 만드는 기존 k6 실행기와 함께 사용한다. EC2에서 커넥션 대여 기록, MySQL 8.4의 InnoDB 잠금 대기 관계, 호스트와 컨테이너 CPU를 수집하고 같은 회차의 15초·40초 투표 구간을 대조한다.

## 회차 준비

1. 이 변경이 포함된 백엔드 이미지와 `infra/deploy/compose.prod.yaml`을 프로젝트의 배포 절차로 반영한다. 같은 리비전의 이 디렉터리를 EC2의 `/opt/react/connection-diagnostics/`에 둔다. 수집기는 Linux Docker 호스트에서 Python 3.9 이상과 Docker CLI를 사용한다. [운영 배포 및 백엔드 환경변수 적용 절차](../../../docs/aws/deployment.md#backend-전용-변수-수정)
2. 테스트 회차 동안 운영 `/opt/react/.env`에 아래 값을 적용한다. 기본 동작은 꺼짐이다. 환경변수를 바꾸면 위 배포 절차에 따라 컨테이너를 재생성해야 한다. 예열 후 본 측정을 시작하고 비교할 회차끼리는 같은 이미지, 설정, 방 상태, 예열 시간을 사용한다. 이 브랜치의 기반에는 12월 3일 측정 이후의 STOMP 인증 변경도 포함돼 있다.

   ```dotenv
   REACT_DIAGNOSTICS_ENABLED=true
   REACT_DIAGNOSTICS_SLOW_MS=50
   REACT_DIAGNOSTICS_MAX_PER_SECOND=200
   REACT_DIAGNOSTICS_SCHED_EVERY=16
   ```

3. 수집기는 Docker Compose 프로젝트 `react-app`의 실행 중인 `backend`와 `mysql`을 찾는다. 기존 배포의 로컬 Actuator 포트는 `127.0.0.1:18080`이다. MySQL 수집기는 컨테이너 내부 소켓에서 읽기 쿼리를 실행한다. 이미 마련한 관측 계정이 있으면 `--mysql-defaults-file /컨테이너/내부/옵션파일`을 전달한다. 기본값은 MySQL 컨테이너에 설정된 기존 root 인증을 내부에서 사용한다. 필요한 테이블은 `performance_schema`의 `setup_consumers`, `data_lock_waits`, `data_locks`, `threads`, `events_statements_current`, `events_statements_history`다. statement 계측 범위는 `locks.jsonl` 첫 행에 남는다.

## 실행

**EC2 셸**에서 운영 측정 약 5분 전부터 아래 명령을 실행한다. `READY`는 백엔드 계측과 Hikari 지표, 실제 MySQL 조회, 호스트·두 컨테이너의 CPU 표본까지 확인했다는 뜻이다. 이 명령은 부하를 발생시키지 않는다.

```sh
RUN_ID="load-$(date -u +%Y%m%dT%H%M%SZ)"
echo "$RUN_ID"
sudo python3 /opt/react/connection-diagnostics/capture.py \
  --run-id "$RUN_ID" --output-root /var/tmp/react-load --duration 540
```

**기존 k6 부하 발생기**에서 같은 RUN_ID를 넣고 평소처럼 실행한다. 아래는 PowerShell 예시다. 기존 운영 주소·강연자 로그인 환경변수와 테스트용 방 준비는 평소 시나리오를 따른다. 수집을 시작하고 약 5분이 지난 뒤 k6를 실행한다. 준비에 오래 걸리는 환경에서는 처음부터 `--duration`을 늘려 측정 종료 2분 뒤까지 확보한다.

```powershell
$env:DIAGNOSTICS_RUN_ID = Read-Host 'EC2에서 출력된 RUN_ID'
$env:ROOM_IDS = Read-Host '테스트용 방 ID 6개를 쉼표로 구분해 입력'
node infra/k6/production-runner.mjs
```

예를 들어 기존 테스트용 방을 그대로 사용하면 `83,84,85,86,87,88`을 입력한다. 기존 k6 스크립트는 강연자 계정 ID 5와 `LOAD-300-RETEST-`로 시작하는 READY 또는 LIVE 방을 확인한다. 앞 세 방이 A그룹, 뒤 세 방이 B그룹이다. 새 방(READY)과 재사용 방(LIVE)은 회차별로 구분한다. k6 실행기는 `load-results/<RUN_ID>/result.json`에 실제 측정 시작 밀리초를 기록한다. EC2 수집기는 `/var/tmp/react-load/<RUN_ID>/diagnostics/`에 결과를 기록한다. 두 장비의 시간을 동기화한다. 기존 실행 결과가 있는 RUN_ID는 재사용할 수 없다.

**분석할 PC**에 EC2의 `diagnostics/` 디렉터리만 복사해 같은 회차의 `result.json` 옆에 둔다. 다음은 위 PowerShell 세션에서 실행하는 예시다.

```powershell
$runDir = Join-Path load-results $env:DIAGNOSTICS_RUN_ID
python infra/k6/connection-diagnostics/analyze.py "$runDir/diagnostics" --result "$runDir/result.json"
```

`--result`를 생략하면 전체 수집 시간을 분석한다. 회차 종료 후 `REACT_DIAGNOSTICS_ENABLED=false`로 복원하고 같은 변경 적용 절차를 따른다.

## 결과 읽기

| 확인할 파일 | 확인할 내용 |
| --- | --- |
| `summary.json` | 먼저 `captureComplete`, `coversRequestedMonitoringWindow`, CPU 유효 표본 수, 잠금 누락·잘림, 로그 제한으로 빠진 건수를 확인한다. `voteWindows`는 실제 측정 시작 후 15~25초와 40~50초의 관측 대기 수와 가장 오래 점유한 기록을 보여준다. 순위는 기록된 대여만 대상으로 한다. |
| `lease-evidence.csv` | `request`에서 HTTP 메서드·경로 템플릿, STOMP 단계, 느린 반납 시점에 확인한 애플리케이션 메서드를 본다. `acquire_us`는 빌리기까지 기다린 시간, `held_us`는 빌려서 반납하기까지의 시간이다. `held_cpu_us`는 해당 JVM 스레드가 실제 CPU에서 실행된 시간이고 `held_runqueue_us`는 실행 준비 상태로 CPU 배정을 기다린 시간이다. 단위는 마이크로초다. `-1` 또는 빈칸은 측정 불가·미표본이다. |
| `lock-pairs.csv` | 같은 시각의 대기자와 차단자에 대해 MySQL 연결 ID, 양쪽 요청·대여 번호, 테이블·인덱스, 잠금 모드, SQL 종류와 다이제스트를 비교한다. `WAITING_TO_GRANTED`는 이미 잠금을 받은 연결에 막힌 경우다. `WAITING_TO_WAITING`은 앞에서 차례를 기다리는 연결에 막힌 경우다. 같은 관계가 여러 표본에 걸치면 여러 줄에 나타난다. |
| `cpu.jsonl`, `pool.jsonl` | 1초 단위 호스트 실행·I/O 대기·steal, 실행 대기 작업 수·CPU pressure, JVM 컨테이너와 MySQL 컨테이너의 사용 코어 수·스로틀링, Hikari active·idle·pending과 최근 최대 시간을 대조한다. CPU 1.0코어는 코어 하나를 전부 쓴 양이다. 대여 CSV의 CPU 열은 대여와 겹친 표본의 최댓값이다. |
| `locks.jsonl`, `leases.jsonl`, `capture.json` | 가공 전 관측 기록과 이미지 ID·컨테이너 시작 시각, 수집 범위를 확인한다. MySQL 기본 표본 간격은 250ms다. |

- **행 잠금이 관측된 경우**에는 `waiter_request`와 `blocker_request`를 따라간다. 예를 들어 투표 PUT 대여가 `lecture_participants / PRIMARY`에서 기다리고 같은 순간 채팅 대여가 차단자로 잡히면 두 요청 간 경합을 확인할 수 있다. 차단자의 최근 SQL과 최초로 잠금을 획득한 SQL은 다를 수 있다. 정확한 대조에는 DB 연결 ID와 대여 시간 구간이 모두 일치해야 한다.
- **CPU 기여를 볼 때**는 같은 대여의 `held_cpu_us`, `held_runqueue_us`, `held_us`를 비교한다. 첫 값이 점유 시간에 가까우면 스레드가 CPU를 오래 사용했다. 두 번째 값이 크면 실행할 준비가 된 스레드가 CPU 배정을 오래 기다렸다. Linux 커널의 스케줄러 통계가 이미 활성화된 경우에만 대여 약 16건당 1건에서 이 값을 측정한다. `REACT_DIAGNOSTICS_SCHED_EVERY=0`이면 비활성화하고 `1`이면 모든 대여를 표본으로 삼는다. CPU 시간도 짧고 스케줄러 통계도 없으면 호스트 CPU pressure·실행 대기 수, backend/mysql 사용 코어를 참고하되 직접 원인은 미확인으로 둔다. SQL이 사용하는 CPU는 MySQL 쪽에 잡힌다. 호스트 CPU 포화와 DB 잠금은 함께 발생할 수 있다.
- **확정하기 어려운 경우**에는 미확인으로 남긴다. 250ms보다 짧은 잠금, 미반납 대여, 임계값 미만·기록 제한 초과 대여, 관측 대상 외 클라이언트에는 요청명이 비어 있을 수 있다. 관측한 잠금의 전체 지속 시간은 표본 개수로 정확히 환산할 수 없다. 각 요청의 서버 코드 경로를 기록하되 사용자 식별자, SQL 원문·바인드 값, 요청 본문과 쿠키는 진단 산출물에 담지 않는다. CPU 비용 비교 시 동일 조건에서 계측을 끈 회차를 함께 보면 관측 자체의 영향을 확인할 수 있다.
