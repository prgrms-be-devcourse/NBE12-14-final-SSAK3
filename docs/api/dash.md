# DASH — 실시간 대시보드


별도 대시보드 엔터티는 없다. 기존 API 의 조회 결과와 WebSocket 이벤트를 조합해 화면을 구성한다.

### 9-1. 기능 매핑

| 기능 ID | 기능 | 데이터 조회 API | 실시간 이벤트 |
| --- | --- | --- | --- |
| DASH-01 | 실시간 채팅 | GET `/rooms/{roomId}/messages` | CHAT_BATCH |
| DASH-02 | 이해도 체크 현황 | GET `/rooms/{roomId}/polls?status=OPEN` 및 `/polls/{pollId}/results`(`type=UNDERSTANDING`) | POLL_CREATED / POLL_RESULTS_UPDATED / POLL_CLOSED |
| DASH-03 | 투표 현황 | GET `/rooms/{roomId}/polls` 및 결과 조회 | POLL_CREATED / POLL_RESULTS_UPDATED / POLL_CLOSED |
| DASH-04 | AI 주제별 의견 요약 | GET `/rooms/{roomId}/ai/analyses` | AI_ANALYSIS_COMPLETED |
| DASH-05 | 관련 채팅 원문 | GET `/rooms/{roomId}/ai/topic-groups/{topicGroupId}/messages` | 별도 이벤트 불필요 |
| DASH-09 | 질문 답변 완료 관리 | GET `/rooms/{roomId}/ai/question-groups`, PUT `/rooms/{roomId}/ai/topic-groups/{topicGroupId}/answer-status` | 별도 이벤트 없음 |
| DASH-11 | 최근 1분간 ‘헷갈려요’를 누른 인원 | GET `/rooms/{roomId}/confusion-signals` | CONFUSION_SIGNALS_UPDATED |

표의 REST 경로는 공통 Base URL `/api/v1` 을 생략했다.

### 9-1-1. DASH-09 질문 답변 완료

소유 강연자(`ROLE_HOST`)만 이용한다. 강연 종료 후에도 변경할 수 있다. 답변 완료는 강연자의 수동 표시이며 실제 발언의 답변 근거나 청중의 이해를 검증한 결과가 아니다. `QUESTION` 주제 그룹만 대상이다. `MIXED`, `OPINION`, `REQUEST`, `CONFUSION`은 완료 처리를 거부한다.

**GET** `/api/v1/rooms/{roomId}/ai/question-groups?answerStatus=UNANSWERED&limit=20&cursor={topicGroupId}`

`answerStatus`는 `UNANSWERED`(기본값) 또는 `ANSWERED`, `limit`은 기본 20·최대 50이다. 목록은 분석 구간 종료 시각, 그룹 ID 오름차순이다. `nextCursor`가 있으면 다음 요청의 `cursor`로 사용한다. 답변 상태를 변경하는 동안 목록의 구성이 바뀌면 페이지 간 중복·누락 가능성이 있으므로 재조회로 동기화한다. 기존 분석 조회 API의 응답은 변경하지 않는다.

```json
{"data":{"roomId":10,"questionGroups":[{"topicGroupId":401,"analysisId":301,"topic":"캐시 만료","summary":"캐시 데이터가 오래되면 어떻게 처리하는지 질문했습니다.","messageCount":2,"windowEndAt":"2026-11-17T01:02:00Z","answerStatus":"UNANSWERED","answeredAt":null}],"nextCursor":null}}
```

**PUT** `/api/v1/rooms/{roomId}/ai/topic-groups/{topicGroupId}/answer-status` — 본문 `{"answered":true}` 또는 `{"answered":false}`. 응답 `data`는 위 목록의 단일 질문 그룹 객체와 같다. 중복 요청은 현재 상태를 반환한다. 미인증 401, 다른 강연방 소유자 403, 없는 강연방·그룹 404, 질문 외 그룹 409, 잘못된 필터·limit·cursor·본문 400. 상태 변경에는 기존 세션 CSRF 보호가 적용된다. AI 분석 완료 이벤트의 형식은 변경하지 않는다.

### 9-2. 투표 생성 이벤트 — SUBSCRIBE `/topic/rooms/{roomId}/polls`

청중과 강연자가 모두 구독한다. 이해도 체크(`type=UNDERSTANDING`)도 같은 이벤트로 전달한다.

```json
{
  "type": "POLL_CREATED",
  "data": {
    "pollId": 501,
    "roomId": 10,
    "type": "UNDERSTANDING",
    "question": "지금 설명을 이해하셨나요?",
    "status": "OPEN",
    "options": [
      { "optionId": 1, "content": "이해됨", "understandingStatus": "UNDERSTOOD" },
      { "optionId": 2, "content": "헷갈림", "understandingStatus": "CONFUSED" },
      { "optionId": 3, "content": "모르겠음", "understandingStatus": "NOT_UNDERSTOOD" }
    ],
    "closesAt": "2026-11-17T01:21:00Z",
    "serverTime": "2026-11-17T01:20:00Z"
  }
}
```

### 9-3. 투표 마감 이벤트 — SUBSCRIBE `/topic/rooms/{roomId}/polls`

청중과 강연자가 모두 구독한다. 강연자가 직접 마감하거나, `closesAt` 이 지나 서버 스케줄러가 자동 마감하거나, 강연이 종료될 때 전파한다. 결과 수치는 담지 않는다.

```json
{
  "type": "POLL_CLOSED",
  "data": { "pollId": 501, "roomId": 10, "closedAt": "2026-11-17T01:21:00Z", "closeReason": "TIMEOUT" }
}
```

### 9-4. 투표 결과 갱신 이벤트 — SUBSCRIBE `/topic/rooms/{roomId}/polls/results`

강연방 소유자에게만 허용한다. 응답이 들어오거나 바뀔 때 전파하며 청중에게는 보내지 않는다.

```json
{
  "type": "POLL_RESULTS_UPDATED",
  "data": {
    "pollId": 501,
    "totalParticipants": 20,
    "respondedParticipants": 12,
    "unrespondedParticipants": 8,
    "counts": { "1": 6, "2": 4, "3": 2 }
  }
}
```

### 9-5. AI 분석 완료 이벤트 — SUBSCRIBE `/topic/rooms/{roomId}/ai`

```json
{
  "type": "AI_ANALYSIS_COMPLETED",
  "data": {
    "analysisId": 301,
    "roomId": 10,
    "completedAt": "2026-11-17T01:02:08Z",
    "topicGroups": [
      { "topicGroupId": 401, "topic": "Redis 사용 이유", "category": "MIXED", "summary": "Redis 사용 이유와 실제 사례에 대한 의견이 있었습니다.", "messageCount": 2 }
    ]
  }
}
```

### 9-6. 강연 상태 변경 이벤트 — SUBSCRIBE `/topic/rooms/{roomId}/status`

```json
{ "type": "ROOM_STATUS_CHANGED", "data": { "roomId": 10, "status": "ENDED", "changedAt": "2026-11-17T02:00:00Z" } }
```

강연 시작, 강연자의 수동 종료, 최대 강연 시간에 도달한 방의 자동 종료는 기존 `ROOM_STATUS_CHANGED` 이벤트를 사용한다.

자동 종료 시에도 상태 변경을 DB에 커밋한 뒤 `status=ENDED`인 이벤트를 발행한다. 이벤트의 형식은 수동 종료와 동일하며, 자동 종료 전용 이벤트 타입이나 종료 사유 필드를 추가하지 않는다.

준비 중인 방이 삭제되면 서버는 삭제 커밋 후 같은 채널에 다음 이벤트를 발행한다.

```json
{ "type": "ROOM_DELETED", "data": { "roomId": 10 } }
```

청중 화면은 `LIVE`에서 진행 화면으로 전환한다. `ENDED`이면 정상 종료, `ROOM_DELETED`이면 삭제 사유를 표시하는 공개 참여 종료 화면으로 이동한다. 연결이 복구되면 초대 코드로 현재 상태를 다시 조회해 연결이 끊긴 동안의 변경도 반영한다.

최대 강연 시간에 따른 자동 종료도 동일한 `ENDED` 상태로 처리한다. 만료 전 안내와 강연자 화면의 자동 종료 대응은 후속 프론트엔드 작업에서 검증한다. 자세한 종료 정책은 [강연방 API](room.md)를 따른다.

같은 채널로 지금 접속 중인 청중 수도 보낸다.

```json
{ "type": "AUDIENCE_COUNT_UPDATED", "data": { "roomId": 10, "count": 12 } }
```

- `count`는 그 강연방 채널(`chat`·`status`·`polls`)을 구독 중인 청중 수다. 한 청중이 여러 연결로 접속해도 한 번만 세고, 강연자는 세지 않는다. 연결이 끊긴 청중은 다시 연결할 수 있도록 30초 동안 접속 중으로 센 뒤 뺀다(그때 바뀐 인원을 다시 보낸다). 정원 계산의 접속 중인 청중, 투표 분모의 접속 중인 청중과 같은 기준이다([강연방 API](room.md), [투표 API](poll.md)).
- 서버는 1초마다 구독이 바뀐 강연방에만 보낸다. 누가 새로 구독하면 인원이 같아도 보내므로, 구독한 화면은 1초 안에 현재 인원을 받는다. 별도 조회 API 는 두지 않는다.
- 접속 상태는 서버 메모리에서 관리한다. 서버를 재시작하면 청중이 다시 연결할 때까지 0명부터 센다.
- 강연자 화면은 진행 중에 상단에 표시하고, 청중 화면은 입장 안내 옆에 표시한다. 연결이 끊긴 동안에는 오래된 값일 수 있어 숨긴다.

### 9-7. 청중의 ‘헷갈려요’ 신호

진행 중인 강연에서 청중이 버튼을 누르면 서버는 그 방의 참여 세션으로 보낸 사람을 식별한다. 신호는 서버 메모리에 60초간 유지하고, 투표 응답과 회고 보고서에는 합산하지 않는다. 서버를 재시작하면 집계는 0명부터 다시 시작한다.

| 요청 | 권한과 응답 |
| --- | --- |
| POST `/api/v1/rooms/{roomId}/confusion-signals/me` | 청중, CSRF 필요. 본문 없이 전송한다. `data`의 `expiresAt`과 `serverTime`은 Unix 시각(밀리초)이다. 60초 내 재전송은 최초 만료 시각을 반환한다. |
| GET `/api/v1/rooms/{roomId}/confusion-signals/me` | 청중이 자신의 신호를 조회한다. 응답 형식은 POST와 같고 유효한 신호가 없으면 `expiresAt`은 `null`이다. |
| GET `/api/v1/rooms/{roomId}/confusion-signals` | 방 소유자에게 `data: {roomId, count, revision}`을 반환한다. |

새 신호를 접수하거나 신호가 만료되면 서버는 소유자의 구독 채널 `/topic/rooms/{roomId}/confusion-signals`에 최신 집계를 보낸다. 새 신호로 유효 인원이 2명에서 3명이 되면 이벤트에 `thresholdReached: true`를 담는다. 강연자 화면은 재연결 시 집계를 다시 조회하고, 같은 연결에서는 최신 `revision`의 인원을 표시한다. 4명 집계 뒤에 3명 도달 이벤트가 늦게 와도 숫자는 4명을 유지하며, 아직 표시하지 않은 해당 강조를 한 번만 보여준다.

```json
{"type":"CONFUSION_SIGNALS_UPDATED","thresholdReached":true,"data":{"roomId":10,"count":3,"revision":3}}
```

### WebSocket 보안 규칙

- 강연방별 채널을 분리한다.
- 청중은 본인이 참여한 강연의 허용된 채널만 구독할 수 있다.
- 강연자 전용 `ai`, `polls/results`, `confusion-signals` 채널은 강연방 소유자에게만 허용한다.
- 구독 시에도 서버에서 권한을 검증하고, 청중에게 비공개 집계 데이터가 노출되지 않게 한다.
- 순수 WebSocket 을 사용하면 경로 대신 메시지 `type` 으로 구분하는 방식으로 바꾼다.
