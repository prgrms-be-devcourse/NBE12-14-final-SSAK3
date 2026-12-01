# 공통 규약

## 개요

### 서비스 목적

강연자의 실제 발언(STT)과 청중의 채팅·이해도 반응·투표 결과를 실시간으로 수집하고, AI 가 청중 의견을 주제별로 요약한다. 강연 종료 후에는 STT 발언과 청중 반응을 시간대별로 연결한 AI 회고 보고서를 제공한다.

### 주요 설계 원칙

- 강연자와 청중 모두 채팅할 수 있다.
- AI 청중 의견 요약에는 청중이 작성한 채팅만 포함한다.
- AI 는 대표 질문을 생성하지 않고, 질문·의견·요청·이해 부족 표현을 주제별로 요약한다.
- STT 는 강연자의 발언을 강연 중 지속적으로 텍스트로 변환해 저장한다.
- 강연 발언과 청중 반응은 공통 시간 구간을 기준으로 연결한다.
- 같은 시간대에 발생했다는 이유만으로 특정 발언이 이해 부족의 원인이라고 단정하지 않는다.
- 분석 결과에는 실제 원문 메시지를 연결한다.
- AI 실패가 채팅·이해도·투표 기능에 영향을 주지 않아야 한다.
- 강연 종료 후 새 채팅·이해도·투표 응답은 차단한다.
- 강연방 운영 제한은 클라이언트가 아닌 서버에서 검증한다.

---

## 공통 API 규약

### 1-1. 기본 정보

| 항목 | 규격 |
| --- | --- |
| Base URL | `/api/v1` |
| WebSocket Endpoint | `/ws` |
| 데이터 형식 | JSON |
| 요청·응답 필드 | camelCase |
| DB 컬럼 | snake_case |
| 날짜·시간 | ISO-8601, UTC 오프셋 포함 |
| 강연자 역할 | HOST |
| 청중 역할 | PARTICIPANT |
| 강연 상태 | READY / LIVE / ENDED |
| 인증 방식 | 강연자 세션 쿠키 + 청중 참여 쿠키 |
| 실시간 메시지 | WebSocket + STOMP |

> 실시간 통신은 STOMP 기반이며, 강연자·청중의 세션 쿠키 인증과 강연방별 권한 검증이 적용되어 있다. 자세한 정책은 §1-5를 따른다.

### 1-2. 공통 성공 응답

본문이 있는 REST 성공 응답은 `data` 필드로 감싼다. 상태 코드는 각 API 항목의 `Response — <상태>` 를 따른다.

```json
{
  "data": {
    "roomId": 10,
    "status": "READY"
  }
}
```

- 목록 응답도 같은 규칙이다. `data` 안에 `messages`, `polls` 같은 배열 필드를 둔다.
- 본문이 없는 성공은 `204 No Content` 이며 본문을 보내지 않는다.
- 오류 응답은 `data` 로 감싸지 않고 §1-3 형식을 쓴다.
- STOMP 이벤트는 REST 응답과 별개로 `{ "type": "...", "data": { ... } }` 형식을 쓴다.
- 이 문서의 `Response` 예시는 모두 `data` 안쪽까지 포함해 적는다. 요청(Request) 본문은 감싸지 않는다.

### 1-3. 공통 오류 응답

```json
{
  "code": "ROOM_NOT_LIVE",
  "message": "진행 중인 강연이 아닙니다.",
  "details": null,
  "timestamp": "2026-11-17T01:00:00Z"
}
```

| HTTP 상태 코드 | 의미 |
| --- | --- |
| 400 | 입력값 오류 |
| 401 | 인증 정보 없음 또는 인증 실패 |
| 403 | 접근 권한 없음 |
| 404 | 리소스 없음 |
| 405 | 지원하지 않는 HTTP 메서드 |
| 409 | 중복 요청, 상태 충돌 또는 강연방 운영 제한 초과 |
| 415 | 지원하지 않는 Content-Type |
| 429 | 요청 횟수 제한 |
| 500 | 서버 내부 오류 |
| 503 | 외부 서비스 장애 |

**강연방 운영 제한 오류**

| HTTP 상태 | 오류 코드 | 메시지 |
| --- | --- | --- |
| 409 | `LIVE_ROOM_LIMIT_EXCEEDED` | 동시에 진행할 수 있는 강연방 수를 초과했습니다. |
| 409 | `HOST_LIVE_ROOM_LIMIT_EXCEEDED` | 이미 진행 중인 강연이 있습니다. |
| 409 | `ROOM_PARTICIPANT_LIMIT_EXCEEDED` | 강연방의 최대 청중 인원을 초과했습니다. |

응답 예시:

```json
{
  "code": "ROOM_PARTICIPANT_LIMIT_EXCEEDED",
  "message": "강연방의 최대 청중 인원을 초과했습니다.",
  "details": null,
  "timestamp": "2026-11-27T05:00:00Z"
}
```

강연방 운영 제한 초과는 현재 강연방 상태 및 등록 인원에 따른 충돌이므로 `409 Conflict`를 반환한다. 단위 시간당 요청 횟수 제한에 사용하는 `429 Too Many Requests`와 구분한다.

기존 청중의 유효한 재입장 및 동일 입장 키 재요청에는 신규 청중 정원 제한을 적용하지 않는다. 자세한 운영 제한 규칙은 [강연방 API](room.md)를 따른다.

### 1-4. 인증·접근 권한

**HOST**

- 회원가입 및 로그인한 강연자
- 자신의 강연방 생성·조회·시작·종료
- STT 관리, 투표(이해도 체크 포함) 생성·마감, 투표 결과 조회
- 강연자 대시보드 조회, AI 요약 및 회고 보고서 조회
- 채팅 송수신

**PARTICIPANT**

- 참여 코드로 비회원 입장
- 해당 강연방 채팅 송수신
- 투표 응답(이해도 체크 포함, 마감 전까지 변경 가능)
- 허용된 채팅·투표 정보 조회

강연자와 청중 모두 클라이언트에서 임의로 `userId`, `participantId`, `senderType` 을 지정해 권한을 획득할 수 없다.

REST의 POST·PUT·PATCH·DELETE 요청은 인증 필요 여부와 관계없이 `GET /api/v1/auth/csrf`에서 발급받은 토큰을 같은 세션의 `X-CSRF-TOKEN` 헤더로 보내야 한다. 강연자 회원가입·로그인과 청중 입장에도 적용한다. OpenAI 웹훅 요청은 CSRF 검증에서 제외한다. [강연자 인증 API](auth.md)

### 1-5. STOMP 인증·인가 및 연결 수명

| 항목 | 설정 |
| --- | --- |
| WebSocket 연결 | `/ws` |
| 클라이언트 메시지 전송 | `/app` |
| 메시지 구독 | `/topic`, `/queue` |
| 사용자별 메시지 | `/user` |
| 허용 Origin | `app.cors.allowed-origins` |
| 운영 환경 | 모든 프로파일에서 활성화. 운영 도메인은 `CORS_ALLOWED_ORIGINS` 로 허용해야 연결된다 |

**연결 인증**

- 연결(`/ws`)은 허용된 Origin 에서만 받는다. 핸드셰이크에서 HTTP 세션과 강연자 인증 정보의 일치 여부를 확인하고, 방별 `PARTICIPANT_SESSION_{roomId}` 쿠키를 WebSocket 세션 속성에 보관한다.
- 클라이언트는 `GET /api/v1/auth/csrf`로 발급받은 토큰을 STOMP `CONNECT`의 `X-CSRF-TOKEN` 헤더에 전달한다. 유효한 CSRF 토큰이 없으면 연결을 거절한다.
- `CONNECT`에서 `X-Chat-Role: HOST` 또는 `PARTICIPANT`를 지정한다. 역할을 생략한 경우 기존 클라이언트 호환을 위해 `AUTO`로 처리한다.
- 명시적 `HOST` 연결은 유효한 강연자 로그인 세션이 필요하며, 해당 소켓의 청중 인증 토큰을 제거하여 다른 방의 청중 권한으로 접근하지 못하도록 한다.
- `PARTICIPANT` 연결은 유효한 청중 참여 쿠키가 필요하다. `AUTO`는 기존 요청별 역할 선택 규칙을 유지한다.
- 로그아웃·재로그인·HTTP 세션 무효화 시 해당 HTTP 세션에 연결된 WebSocket을 종료한다. 청중 인증을 사용할 수 있는 연결은 인증 TTL 만료 시 종료한다. 명시적 `HOST` 연결은 청중 쿠키 만료만으로 종료되지 않는다.
- STOMP `SUBSCRIBE`와 `SEND`에서도 연결 인증, HTTP 세션 및 선택한 역할의 유효성을 검증한다.
- 클라이언트는 최초 연결·재연결 전에 CSRF 발급이 네트워크 오류·시간 초과·HTTP 429·5xx로 실패하면 약 3초 후 다시 요청한다. HTTP 401·403 등 영구 오류는 자동 재시도하지 않는다.

**구독 및 전송 권한**

- 해당 강연방의 강연자 또는 유효한 청중은 `/topic/rooms/{roomId}/chat`, `/topic/rooms/{roomId}/status`, `/topic/rooms/{roomId}/polls`를 구독할 수 있다.
- `/topic/rooms/{roomId}/polls/results`, `/topic/rooms/{roomId}/ai`, `/topic/rooms/{roomId}/confusion-signals`는 해당 강연방의 소유자 강연자만 구독할 수 있다.
- `/user/queue/*` 및 개발용 `/topic/_dev/*` 구독을 허용한다. 그 외 주소는 거절한다. 구독이 거절되면 서버가 STOMP `ERROR`를 보내고 연결을 닫는다.
- `/app/rooms/{roomId}/chat` 전송은 해당 방의 권한을 확인한다. `/topic/`, `/queue/`, `/user/`로 직접 SEND하는 요청은 차단한다.
- 로컬 테스트용 `/app/_dev/ping` → `/topic/_dev/pong`을 지원한다.
- 작성자는 서버가 쿠키·로그인으로 확인한다. 본문의 `userId`, `participantId`, `sender` 등은 읽지 않는다.
- 전송 오류는 연결을 유지한 채 보낸 사람의 `/user/queue/errors` 로만 전달한다(`{ "type": "ERROR", "code", "message" }`).
