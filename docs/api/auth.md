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
{ "email": "host@example.com", "password": "ExamplePassword123!", "name": "김강연" }
```

Response — 201 Created

```json
{ "data": { "userId": 1, "email": "host@example.com", "name": "김강연", "createdAt": "2026-11-17T00:00:00Z" } }
```

규칙: 이메일 형식 검증, 중복 가입 차단, 비밀번호 정책 검증, 비밀번호 해시 저장, 비밀번호·해시는 응답에 포함하지 않음, 가입 후 자동 로그인하지 않음.
오류: `400 INVALID_INPUT`, `409 EMAIL_ALREADY_EXISTS` · 엔터티: `users`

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
규칙: 이메일로 사용자 조회, 암호화된 비밀번호 검증, 성공 시 세션 생성, 실패 시 인증 정보 미발급.
오류: `401 INVALID_CREDENTIALS` · 엔터티: `users`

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

`GET /api/v1/auth/me/withdrawal`은 현재 계정에 속한 강연방과 보고서를 조회한다. `data`의 필드는 `readyCount`, `liveCount`, `endedCount`, `reportCount`, `liveRoomId`, `liveRoomTitle`, `confirmationToken`이다. 진행 중인 강연이 없으면 방 ID와 제목은 null이다.

`POST /api/v1/auth/me/withdrawal`은 현재 `password`와 안내에서 받은 `confirmationToken`을 JSON으로 받는다. 비밀번호 오류는 `400 INVALID_PASSWORD`, 진행 중인 강연은 `409 LIVE_ROOM_EXISTS`, 삭제 범위 변경은 `409 WITHDRAWAL_CHANGED`다. 충돌 시 안내를 다시 조회한다.

서버는 본인 계정·사진과 소유 강연방·채팅·투표·발언·분석·보고서를 함께 삭제한다. 커밋 후 세션과 관련 실시간 연결을 무효화하고 202를 반환한다. 이전 계정으로 생성한 외부 보고서 응답은 기존 작업자가 정리하며 뒤늦게 도착해도 기록을 복구하지 않는다. 같은 이메일로 재가입하면 새 계정 ID가 부여된다.

