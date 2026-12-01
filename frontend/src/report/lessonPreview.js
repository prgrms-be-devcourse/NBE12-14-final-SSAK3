// 강연 회고와 수업 보고서 미리보기의 가상 강연. 실제 응답과 같은 두 본문을 전달한다.
export const lessonRoom = { roomId: 10, title: '트랜잭션 전파와 롤백',
  startedAt: '2026-12-01T05:00:00Z', endedAt: '2026-12-01T05:50:00Z' }
const at = seconds => new Date(Date.parse(lessonRoom.startedAt) + seconds * 1000).toISOString()
const speech = (segmentId, start, transcript) => ({ segmentId, startAt: at(start), endAt: at(start + 10), transcript })
const chat = (messageId, start, text) => ({ messageId, createdAt: at(start), text })
const segments = [
  speech(1, 480, '먼저 주문과 결제가 한 트랜잭션을 공유하는 예제를 보겠습니다.'),
  speech(2, 1200, '이번에는 결제를 별도 트랜잭션으로 실행하고, 예외가 발생하면 어느 쪽이 롤백되는지 보죠.'),
  speech(3, 1740, '첫 예제에서는 결제 예외가 주문까지 전달돼서 둘 다 롤백됐습니다. 두 번째는 주문 쪽에서 예외를 잡아서 결제만 롤백됐습니다.'),
]
const messages = [
  chat(10, 960, '주문과 결제가 같은 트랜잭션에 참여한다는 뜻은 이제 알겠어요.'),
  chat(11, 1320, '결제가 실패하면 주문도 롤백되나요?'),
  chat(12, 1440, '결제만 새 트랜잭션이면 주문은 어떻게 돼요?'),
  chat(13, 1620, '바깥에서 예외를 잡으면 주문은 남나요?'),
]
const polls = [
  { pollId: 20, type: 'GENERAL', question: '어떤 예시를 더 볼까요?', openedAt: at(1800), closedAt: at(1830),
    options: [{ optionId: 1, content: '실행 코드', count: 6 }, { optionId: 2, content: '흐름도', count: 2 }] },
  { pollId: 21, type: 'UNDERSTANDING', question: '지금 설명을 이해하셨나요?', openedAt: at(2100), closedAt: at(2130),
    counts: { UNDERSTOOD: 4, CONFUSED: 3, NOT_UNDERSTOOD: 1 } },
].map(poll => ({ ...poll, status: 'CLOSED', totalParticipants: 10, respondedParticipants: 8, unrespondedParticipants: 2 }))
const summary = '주문과 결제가 하나의 트랜잭션을 공유하는 경우와 결제를 별도 트랜잭션으로 실행하는 경우를 비교했음. 결제 예외를 주문 쪽에서 처리하는 예제를 통해 롤백 범위가 어떻게 달라지는지 설명했음.'
const response = '결제가 실패해도 주문이 유지되는 조건에 관한 질문이 반복되었음. 추가로 보고 싶은 예시를 묻는 투표에서는 흐름도보다 실행 코드를 선택한 응답자가 많았음.'
const understood = '주문과 결제가 같은 트랜잭션에 참여한다는 설명을 이해했다는 반응이 있었음.'
const difficult = '결제 실패가 주문에 미치는 영향에 대해서는 추가 설명을 요청한 수강생이 있었음.'
const plan = '다음 수업에서는 두 호출 경로를 나란히 그린 뒤, 각 경로에서 주문이 유지되는지 예측하고 실행 결과와 비교하는 활동을 제안함.'
const evidence = id => ({ type: 'CHAT_MESSAGE', id })
const review = {
  summary: [{ text: summary, segmentIds: [1, 2, 3] }],
  audienceResponse: { text: response, evidence: [evidence(11), evidence(12), evidence(13), { type: 'POLL_RESULT', id: 20 }] },
  repeatedQuestions: [{ title: '결제가 실패하면 주문도 롤백되나요?', participantCount: 2, requestIds: [11, 12, 13],
    answerSegmentIds: [3], suggestion: '두 호출 경로를 나란히 그리고 예외가 전달되는 지점을 표시해 주세요.' }],
  evaluation: { understood: [{ text: understood, evidence: [evidence(10)] }],
    difficult: [{ text: difficult, evidence: [evidence(11), evidence(12)] }] },
  plans: [{ text: plan, evidence: [evidence(11), evidence(12)] }],
}
const timeline = Array.from({ length: 50 }, (_, i) => {
  const startAt = at(i * 60), endAt = at((i + 1) * 60)
  const inside = time => time >= startAt && time < endAt
  return { startAt, endAt, sttSegments: segments.filter(s => inside(s.startAt)), sttGaps: [],
    chatMessages: messages.filter(m => inside(m.createdAt)), audienceOpinions: [],
    polls: polls.filter(p => p.type === 'GENERAL' && inside(p.openedAt)),
    understandingChecks: polls.filter(p => p.type === 'UNDERSTANDING' && inside(p.openedAt)) }
})

export const lessonPreview = {
  status: 'COMPLETED',
  content: { review, timeline, dataLimitations: [], overview: { mainInterests: [], reviewPoints: [], suggestions: [] },
    followUp: { status: 'ALL_ANSWERED', groups: [] } },
  lessonSheet: { sections: [
    { title: '기본 정보', lines: [`수업명 · ${lessonRoom.title}`, '강사명 · 김지우', '일시 · 2026년 12월 1일 14:00–14:50 (한국 시간)',
      '장소 · 미등록', '수강 대상 인원(예정) · 미등록', '실제 입장 인원 · 10명'] },
    { title: '수업 내용', lines: [summary] },
    { title: '수강생 반응', lines: [response] },
    { title: '수업 평가', lines: [`${understood} ${difficult}`] },
    { title: '향후 지도 계획', lines: [plan] },
  ] },
}
