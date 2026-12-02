# AUTH — 강연자 인증

### CSRF 토큰 발급

**GET** `/api/v1/auth/csrf` — 인증 불필요

Response — 200 OK

```json
{ "data": { "headerName": "X-CSRF-TOKEN", "token": "..." } }
```

응답은 캐시하지 않는다(`Cache-Control: no-store`). 회원가입·로그인·로그아웃 요청에도 발급받은 토큰을 `X-CSRF-TOKEN` 헤더로 보낸다.


### [AUTH-01] 강연자 회원가입

**POST** `/api/v1/auth/signup` — 인증 불필요

Request

```json
{
  "email": "host@example.com", "password": "ExamplePassword123!", "name": "김강연",
  "verificationToken": "인증번호 확인 응답값", "termsVersion": "2026-12-02", "privacyVersion": "2026-12-02"
}
```

Response — 201 Created

```json
{ "data": { "userId": 1, "email": "host@example.com", "name": "김강연", "createdAt": "2026-11-17T00:00:00Z" } }
```

규칙: 이메일 형식 검증, 중복 가입 차단, 비밀번호 정책 검증, 비밀번호 해시 저장, 비밀번호·해시는 응답에 포함하지 않음, 가입 후 자동 로그인하지 않음.
오류: `400 INVALID_INPUT`, `409 EMAIL_ALREADY_EXISTS` · 엔터티: `users`

가입 시 현재 버전의 서비스 이용약관과 개인정보 수집·이용에 각각 동의한다. 서버는 인증한 주소에 발급한 일회용 증명을 사용하고 두 버전과 동의 시각을 저장한다. 기존 회원은 원래 자격 증명으로 로그인한다.

2026-12-02 약관에는 강연자의 현장 고지 절차와 전사 자료의 이용·보관·삭제 방식을 안내한다. 가입 동의는 개별 강연방의 청중 동의 또는 녹음 시작 시 강연자의 확인을 대신하지 않는다.

### 이메일 인증과 계정 복구

아래 경로는 `/api/v1/auth` 기준이며 POST에는 CSRF 토큰이 필요하다.

| 경로 | 요청 본문 필드 | 결과 |
| --- | --- | --- |
| `POST /email/send` | `email` | 중복 주소는 409, 발송 성공은 204. 인증번호 6자리는 10분간 유효하며 같은 주소에는 1분 후 재발송 가능 |
| `POST /email/verify` | `email, code` | 성공 시 200과 `data.verificationToken`. 틀린 코드는 최대 5회까지 확인. 새 가입 증명은 10분간 유효 |
| `POST /account/find` | `email` | 202. 가입된 주소로만 로그인 이메일 안내 발송 |
| `POST /password/forgot` | `email` | 202. 가입된 주소로만 15분간 유효한 링크 발송 |
| `POST /password/reset` | `token, password` | 204. 한 번만 사용할 수 있고 비밀번호 변경 시 기존 로그인 세션 해제 |

잘못된 가입 증명은 `INVALID_EMAIL_VERIFICATION`, 무효한 재설정 링크는 `INVALID_RESET_TOKEN`, 오래된 동의 버전은 `TERMS_VERSION_CHANGED`로 응답한다. 발송 제한은 429, 메일을 사용할 수 없을 때는 503이다.

제공자의 이메일로 가입한 소셜 회원이 처음 RE:ACT 비밀번호를 설정할 때는 같은 소셜 계정으로 로그인한 상태에서 링크를 요청하고 연다. 이때 메일함과 소셜 계정을 함께 확인한다. 비밀번호를 설정한 뒤에는 일반 비밀번호 재설정 절차를 따른다.

### 네이버·구글 로그인

1. 브라우저에서 `GET /api/v1/auth/social/{provider}/start`로 이동한다. 제공자는 `naver`, `google`이며 `returnTo`에 허용된 서비스 내부 경로를 전달할 수 있다.
2. 제공자의 콜백은 `GET /api/v1/auth/social/{provider}/callback`이다. 서버에서 로그인 요청의 세션을 확인하고 인가 코드를 교환한다. 기존 소셜 회원은 강연자 세션을 받고 원래 경로로 돌아간다.
3. 신규 회원은 `/social-signup`으로 이동한다. `GET /api/v1/auth/social/pending`은 `provider, name, email, pendingToken`을 반환한다. 구글은 확인된 이메일을, 네이버는 제공에 동의한 연락처 이메일을 사용한다. 사용할 수 있는 주소가 있으면 이름과 필수 약관 두 항목을 확인한다.
4. `POST /api/v1/auth/social/complete`에 `name, termsVersion, privacyVersion, pendingToken`을 전송한다. 서버가 진행 중인 OAuth 세션에서 이메일을 가져온다. 주소를 제공받지 못했거나 사용자가 다른 주소를 선택한 경우에는 그 주소로 인증번호를 확인한 뒤 `email, verificationToken`을 함께 보낸다.
5. 가입이 완료되면 강연자 세션과 `data.returnTo`를 받는다. 중복 이메일은 `EMAIL_ALREADY_EXISTS`로 응답하고 기존 로그인 방법을 안내한다. 신청 중인 세션이 만료되면 소셜 로그인을 다시 시작한다.

로컬에서는 `docker compose up -d mysql redis mailpit`으로 메일함을 준비하고 개발 서버의 `/login` 또는 `/signup`에서 검토한다. `http://localhost:8025`에서 실제 로컬 SMTP 메시지를 열 수 있다. 제공자 콘솔에는 `AUTH_PUBLIC_URL/api/v1/auth/social/{provider}/callback`을 등록한다. 운영에서는 `.env.example`의 SMTP 발신 설정과 두 제공자의 자격 증명을 서버에 설정한다.

### [AUTH-02] 강연자 로그인

**POST** `/api/v1/auth/login` — 인증 불필요

Request

```json
{ "email": "host@example.com", "password": "ExamplePassword123!" }
```

Response — 200 OK

```json
{ "data": { "userId": 1, "email": "host@example.com", "name": "김강연", "authenticated": true } }
```

응답 헤더 예시: `Set-Cookie: HOST_SESSION=...; HttpOnly; Secure; SameSite=Lax`

규칙:
- 이메일로 사용자 조회, BCrypt 비밀번호 검증, 성공 시 세션 생성, 실패 시 인증 정보 미발급
- 이메일 최대 255자, 비밀번호 최대 UTF-8 기준 72바이트로 제한
- DB 조회 및 비밀번호 검증 이전에 Redis 기반 로그인 요청 제한 검사

#### IP 기반 요청 제한

- Token Bucket 알고리즘 적용
- IP별 최대 토큰 15개
- 2초당 토큰 1개 충전
- IP 상태 TTL 60초
- 토큰 소진 시 429 반환
- 로그인 성공 여부와 관계없이 유효한 로그인 요청에 토큰 사용
- 로그인 성공 시에도 IP 토큰은 초기화하지 않음

#### 이메일 + IP 기반 로그인 실패 제한

| 단계 | 조건 | 잠금 시간 |
| --- | --- | --- |
| 1단계 | 5회 인증 실패 | 5분 |
| 2단계 | 추가 5회 인증 실패 | 10분 |
| 3단계 | 추가 5회 인증 실패 | 1시간 |
| 최대 단계 | 이후 추가 5회 인증 실패마다 | 1시간 |

- 잠금 중에는 올바른 비밀번호를 입력하더라도 429 반환
- 잠금 중 반복 요청은 잠금 시간을 연장하지 않음
- 마지막으로 기록된 인증 실패로부터 30일간 실패 상태 유지
- 로그인 성공 시 해당 이메일 및 IP의 실패 상태 초기화
- 단, 인증 처리 도중 다른 요청에 의해 새로운 잠금 상태가 생성된 경우 이전 요청의 성공 결과로 잠금을 해제하지 않음
- Redis Lua Script를 활용하여 토큰 차감 및 실패 상태 변경을 원자적으로 처리

#### Redis 장애 대응

- 로그인 제한 검사에 실패하면 인증을 진행하지 않고 503 반환
- 인증 실패 이후 Redis 실패 기록에 실패하면 503 반환
- 로그인 성공 이후 Redis 상태 초기화에 실패하더라도 기존 인증 성공은 유지

#### 오류 응답

| HTTP 상태 코드 | 오류 코드 | 발생 조건 |
| --- | --- | --- |
| 400 | `INVALID_INPUT` | 잘못된 요청 데이터 |
| 401 | `INVALID_CREDENTIALS` | 인증 실패 |
| 429 | `TOO_MANY_REQUESTS` | IP 토큰 소진 또는 로그인 잠금 |
| 503 | `LOGIN_RATE_LIMIT_UNAVAILABLE` | Redis 로그인 제한 검사 또는 실패 기록 처리 불가 |

엔터티: `users`

로그인 제한 상태는 Redis에서 관리하며 별도의 DB 테이블은 사용하지 않는다.

로그인 제한 정책의 기본값은 `application.yml`의 `app.auth.login-rate-limit`에서 관리한다.

### [AUTH-03] 현재 로그인 사용자 조회

**GET** `/api/v1/auth/me` — HOST

Response — 200 OK

```json
{ "data": { "userId": 1, "email": "host@example.com", "name": "김강연", "hasAvatar": false } }
```

규칙: 서버 인증 정보로 현재 사용자 식별(클라이언트가 보낸 userId 를 신뢰하지 않음), 비밀번호 정보 노출 금지.
오류: `401 UNAUTHENTICATED`

### [AUTH-04] 강연자 로그아웃

**POST** `/api/v1/auth/logout` — HOST — Response 204 No Content

규칙: 서버 세션 무효화, 인증 쿠키 만료, 로그아웃과 강연 종료는 별개이며 기존 강연 기록은 삭제하지 않음.

### [AUTH-05] 내 이름 수정

`PATCH /api/v1/auth/me`에 `{"name":"이강연"}`을 보낸다. 공백만 있는 이름이나 100자를 넘는 값은 `400 INVALID_INPUT`으로 거절한다. 앞뒤 공백을 제거해 저장하고 현재 사용자 조회와 같은 형태로 응답한다. 이름·사진·탈퇴 변경에는 강연자 세션과 CSRF 토큰이 필요하다.

프로필 화면에서는 조회한 계정 ID를 후속 요청의 `X-Expected-User-Id`에 담는다. 사진을 표시하는 GET은 `expectedUserId` 쿼리를 사용한다. 서버는 세션으로 본인을 식별하고, 화면이 기대한 계정과 다르면 변경을 적용하기 전에 `409 PROFILE_ACCOUNT_CHANGED`를 반환한다. 이때 화면은 열린 편집과 탈퇴 확인을 닫고 현재 계정을 다시 조회한다.

### [AUTH-06] 내 프로필 사진

| 요청 | 성공 응답 |
| --- | --- |
| `PUT /api/v1/auth/me/avatar` | 요청 본문은 최대 2 MiB의 JPEG 또는 PNG 바이트이며 Content-Type은 실제 형식과 일치해야 한다. 중앙을 정사각형으로 맞추고 방향을 반영해 256×256으로 재인코딩한 뒤 204를 반환한다. |
| `GET /api/v1/auth/me/avatar` | 본인의 JPEG 바이트와 private, no-store 캐시 정책을 반환한다. 사진이 없으면 404이다. |
| `DELETE /api/v1/auth/me/avatar` | 등록된 사진을 지우고 204를 반환한다. |

### [AUTH-07] 회원 탈퇴

`GET /api/v1/auth/me/withdrawal`은 현재 계정의 삭제 범위(`readyCount`, `liveCount`, `endedCount`, `reportCount`, `liveRoomId`, `liveRoomTitle`, `confirmationToken`)와 인증 상태(`socialProvider`, `socialReauthenticated`)를 반환한다. 진행 중인 강연이 없으면 방 ID와 제목은 null이다.

| 가입 방식 | 본인 확인 | 최종 요청 본문 |
| --- | --- | --- |
| 이메일 (`socialProvider: null`) | 현재 RE:ACT 비밀번호 입력 | `{"confirmationToken":"…","password":"…"}` |
| 소셜 (`socialProvider: "naver"` 또는 `"google"`) | 로그인된 브라우저에서 `GET /api/v1/auth/social/{provider}/withdrawal/start`로 이동 | `{"confirmationToken":"…"}` |

소셜 탈퇴는 기존 로그인 콜백 URL을 사용한다. 서버는 해당 요청을 시작한 세션과 가입 시 연결한 제공자·계정 식별자를 확인한다. 네이버는 재인증을 요청하고 구글은 계정 선택을 요청한다. 콜백은 결과를 표시할 프로필 화면으로 돌려보낸다. 화면은 안내를 다시 조회해 서버의 `socialReauthenticated` 값을 확인한다. 성공한 확인은 같은 세션에서 5분 동안 한 번의 탈퇴에 사용할 수 있다.

사용자가 최종 확인하면 `POST /api/v1/auth/me/withdrawal`에 위 본문과 CSRF 토큰을 보낸다. 비밀번호 오류는 `400 INVALID_PASSWORD`, 소셜 재인증이 필요하면 `403 SOCIAL_REAUTHENTICATION_REQUIRED`, 진행 중인 강연은 `409 LIVE_ROOM_EXISTS`, 삭제 범위 변경은 `409 WITHDRAWAL_CHANGED`다. 충돌 시 안내를 다시 조회한다.

서버는 본인 계정·사진과 소유 강연방·채팅·투표·발언·분석·보고서를 함께 삭제한다. 커밋 후 세션과 관련 실시간 연결을 무효화하고 202를 반환한다. 이전 계정으로 생성한 외부 보고서 응답은 기존 작업자가 정리하며 뒤늦게 도착해도 기록을 복구하지 않는다. 같은 이메일로 재가입하면 새 계정 ID가 부여된다.

