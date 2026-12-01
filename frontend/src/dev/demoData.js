// 개발용 데모 강연(roomId 9999)의 가짜 기록이다. 실제 사람·강연과 무관하게 지어낸 내용이다.
// 모든 시각은 강연 시작 기준 초(sec)로 적고 아래에서 ISO 문자열로 바꾼다.

export const demoRoomId = 9999
const startMs = Date.parse('2026-11-27T05:00:00Z') // 한국 시간 14:00
const endSec = 25 * 60 + 40
export const iso = sec => new Date(startMs + Math.round(sec * 1000)).toISOString()
const m = (min, s = 0) => min * 60 + s

export const demoRoom = {
  roomId: demoRoomId,
  title: '스프링 트랜잭션: 전파 방식과 롤백 제대로 이해하기',
  description: '백엔드 심화 7주차 · @Transactional 이 실제로 어떻게 동작하는지 예제로 살펴봅니다.',
  status: 'ENDED',
  createdAt: iso(-3600),
  startedAt: iso(0),
  endedAt: iso(endSec),
  joinCode: 'TX7PRO',
}

export const demoUser = { userId: 1, name: '김데모', email: 'demo-host@example.test' }

// [시작(초), 발언, 길이(초)]
const script = [
  [m(0, 15), '안녕하세요, 오늘은 스프링 트랜잭션의 전파 방식과 롤백 규칙을 다뤄 보겠습니다.', 7],
  [m(0, 24), '지난 시간에 트랜잭션이 하나의 작업 단위라는 이야기를 했었죠.', 6],
  [m(0, 33), '오늘은 그 작업 단위가 메서드 호출을 넘어갈 때 어떻게 되는지가 핵심입니다.', 7],
  [m(0, 58), '먼저 @Transactional 애너테이션이 어떻게 동작하는지부터 보겠습니다.', 6],
  [m(1, 8), '스프링은 이 애너테이션이 붙은 빈을 프록시로 감싸서 메서드 앞뒤에 트랜잭션 시작과 커밋을 끼워 넣습니다.', 12],
  [m(1, 24), '그래서 같은 클래스 안에서 자기 메서드를 호출하면 프록시를 거치지 않아 트랜잭션이 적용되지 않아요.', 11],
  [m(1, 40), '이걸 self-invocation 문제라고 부릅니다.', 4],
  [m(2, 20), '자, 코드로 확인해 보겠습니다. OrderService 의 placeOrder 메서드를 보시면요.', 8],
  [m(2, 32), 'placeOrder 안에서 같은 클래스의 saveHistory 를 호출하고 있죠.', 6],
  [m(2, 45), 'saveHistory 에 REQUIRES_NEW 를 붙여도 실제로는 새 트랜잭션이 열리지 않습니다.', 8],
  [m(3, 0), '로그를 보면 트랜잭션 이름이 하나뿐인 걸 확인할 수 있어요.', 6],
  [m(3, 40), '이제 전파 방식으로 넘어가겠습니다.', 3],
  [m(3, 48), '기본값인 REQUIRED 는 이미 진행 중인 트랜잭션이 있으면 거기에 참여하고, 없으면 새로 만듭니다.', 10],
  [m(4, 5), 'REQUIRES_NEW 는 항상 새 트랜잭션을 만들고, 바깥 트랜잭션은 잠시 보류합니다.', 9],
  [m(4, 25), 'NESTED 는 세이브포인트를 만들어서 안쪽만 부분 롤백할 수 있게 해 줍니다.', 8],
  [m(4, 40), '다만 NESTED 는 JDBC 세이브포인트를 지원하는 경우에만 쓸 수 있어요.', 7],
  [m(5, 10), '여기까지 잘 따라오셨는지 이해도 체크를 한 번 보내 볼게요.', 5],
  [m(6, 40), '좋습니다. 대부분 이해하셨네요. 그럼 롤백 규칙으로 가 보겠습니다.', 6],
  [m(6, 55), '스프링의 기본 롤백 규칙은 런타임 예외와 에러가 발생했을 때만 롤백하는 것입니다.', 8],
  [m(7, 10), '체크 예외는 기본적으로 롤백되지 않아요.', 4],
  [m(7, 28), '이건 EJB 시절의 관례를 따른 것인데, 체크 예외는 복구 가능한 상황이라고 본 거죠.', 9],
  [m(7, 45), '그래서 체크 예외에도 롤백하려면 rollbackFor 속성을 지정해야 합니다.', 7],
  [m(8, 2), '반대로 런타임 예외인데 롤백하고 싶지 않다면 noRollbackFor 를 씁니다.', 7],
  [m(8, 30), '여기서 많이들 실수하는 부분이 있는데요.', 3],
  [m(8, 38), '안쪽 메서드에서 예외를 잡아서 삼켜 버려도, 이미 롤백 전용으로 표시된 트랜잭션은 커밋할 수 없습니다.', 12],
  [m(8, 58), '그러면 UnexpectedRollbackException 이 바깥에서 터지게 돼요.', 6],
  [m(9, 20), '이 예외 메시지가 처음 보면 정말 당황스럽습니다.', 5],
  [m(10, 40), '다시 들리시나요? 잠깐 마이크가 끊겼네요.', 4],
  [m(10, 50), '정리하면, 참여한 트랜잭션에서 예외가 밖으로 나가면 전체가 롤백 전용이 됩니다.', 8],
  [m(11, 5), '이 부분이 오늘 가장 중요하니까 다시 한번 체크해 볼게요.', 5],
  [m(12, 40), '헷갈린다는 분이 많네요. 그림으로 다시 설명해 보겠습니다.', 5],
  [m(12, 52), '바깥 트랜잭션 A 가 있고, 안쪽 메서드 B 가 REQUIRED 로 A 에 참여했다고 해 보죠.', 9],
  [m(13, 8), 'B 에서 런타임 예외가 나서 밖으로 던져지면, 트랜잭션 매니저가 A 전체에 롤백 전용 표시를 합니다.', 11],
  [m(13, 25), 'A 가 그 예외를 catch 해서 정상 종료하려고 해도 커밋 시점에 표시를 확인하고 롤백해요.', 10],
  [m(13, 45), '반면 B 가 REQUIRES_NEW 였다면 B 만 롤백되고 A 는 커밋할 수 있습니다.', 8],
  [m(14, 5), '그래서 실패해도 남겨야 하는 감사 로그는 REQUIRES_NEW 로 분리하는 경우가 많아요.', 8],
  [m(14, 30), '다음 실습 예제를 투표로 정해 볼게요.', 4],
  [m(16, 0), '투표 결과 주문-결제 롤백 예제가 가장 많네요. 그걸로 가 보겠습니다.', 6],
  [m(16, 15), '주문을 저장하고 결제를 호출하는데, 결제 서버에서 타임아웃이 났다고 가정해 봅시다.', 9],
  [m(16, 32), '결제 호출을 트랜잭션 안에 두면 외부 API 응답을 기다리는 동안 DB 커넥션을 계속 잡고 있게 됩니다.', 11],
  [m(16, 50), '그래서 외부 호출은 가능하면 트랜잭션 밖으로 빼는 게 좋아요.', 6],
  [m(17, 10), '결제는 성공했는데 주문 저장이 실패하는 경우엔 결제 취소를 보상 작업으로 호출해야 합니다.', 10],
  [m(17, 30), '이 부분은 다음 시간에 사가 패턴과 함께 자세히 다룰게요.', 5],
  [m(18, 20), '이번엔 readOnly 옵션을 보겠습니다.', 3],
  [m(18, 30), 'readOnly 를 켜면 JPA 는 플러시를 생략하고, 일부 드라이버는 읽기 전용 커넥션으로 라우팅합니다.', 11],
  [m(18, 48), '다만 readOnly 라고 해서 쓰기가 무조건 막히는 건 아니에요. 데이터베이스와 드라이버에 따라 다릅니다.', 11],
  [m(19, 15), '여기서 한 번 더 체크해 보겠습니다.', 3],
  [m(20, 45), '마지막으로 격리 수준을 간단히 짚고 마치겠습니다.', 4],
  [m(20, 55), 'isolation 속성으로 READ_COMMITTED, REPEATABLE_READ 같은 격리 수준을 지정할 수 있어요.', 10],
  [m(21, 12), 'MySQL InnoDB 의 기본값은 REPEATABLE_READ 이고, 스프링 기본값은 데이터베이스 기본값을 그대로 따릅니다.', 11],
  [m(21, 30), '격리 수준이 높을수록 일관성은 좋아지지만 동시성은 떨어진다는 트레이드오프가 있어요.', 9],
  [m(22, 30), '팬텀 리드와 갭 락은 질문이 많으니 다음 시간 첫 부분에서 따로 보겠습니다.', 7],
  [m(22, 45), '오늘 마지막 이해도 체크를 보낼게요.', 3],
  [m(24, 10), '오늘 내용을 정리하겠습니다.', 3],
  [m(24, 20), '전파 방식은 REQUIRED, REQUIRES_NEW, NESTED 의 차이를 기억하시고,', 7],
  [m(24, 32), '롤백 규칙은 런타임 예외가 기본이고 체크 예외는 rollbackFor 로 지정한다는 것만 기억하시면 됩니다.', 10],
  [m(24, 50), '격리 수준은 다음 시간에 예제와 함께 이어서 보겠습니다. 수고하셨습니다.', 6],
]

export const segments = script.map(([sec, transcript, len], i) => ({
  segmentId: 5001 + i, sessionId: 71, transcript,
  segmentStartAt: iso(sec), segmentEndAt: iso(sec + len), receivedAt: iso(sec + len + 1),
}))

export const gaps = [
  { gapId: 8101, sessionId: 71, reason: 'ERROR', startedAt: iso(m(9, 35)), endedAt: iso(m(10, 35)) },
  { gapId: 8102, sessionId: 71, reason: 'MANUAL_STOP', startedAt: iso(m(23, 45)), endedAt: iso(m(24, 5)) },
]

const names = ['민지', '준호', '서연', '하늘', '코딩초보', '도윤', '지우', '현우', '소라', '세아', '태민', '나연',
  '은우', '유진', '시온', '다은', '건우', '백엔드꿈나무']
export const participantCount = names.length

// [초, 참여자 번호, 내용, 분류, AI 주제]  분류가 null 이면 AI 가 묶지 않은 채팅이다.
const chatScript = [
  [m(0, 40), 0, '안녕하세요! 오늘도 잘 부탁드려요', null],
  [m(1, 30), 4, '프록시가 정확히 뭔지 한 번만 더 설명해 주실 수 있나요?', 'REQUEST', '프록시 동작 원리'],
  [m(1, 46), 1, 'self-invocation 이면 private 메서드에도 트랜잭션이 안 걸리나요?', 'QUESTION', 'self-invocation 범위'],
  [m(1, 52), 6, '저도 private 메서드가 궁금했어요', 'QUESTION', 'self-invocation 범위'],
  [m(2, 50), 2, '로그는 어떤 레벨로 켜야 트랜잭션 이름이 보이나요?', 'QUESTION', '트랜잭션 로그 확인'],
  [m(4, 12), 7, '보류된 바깥 트랜잭션은 그동안 DB 커넥션을 계속 잡고 있나요?', 'QUESTION', 'REQUIRES_NEW 커넥션 사용'],
  [m(4, 18), 3, 'REQUIRED 랑 REQUIRES_NEW 차이를 그림으로 보여 주세요', 'REQUEST', '전파 방식 비교 그림'],
  [m(4, 50), 9, 'NESTED 는 JPA 에서도 쓸 수 있나요?', 'QUESTION', 'NESTED 지원 범위'],
  [m(7, 14), 5, '체크 예외는 왜 롤백을 안 하는 거예요?', 'QUESTION', '체크 예외 롤백 규칙'],
  [m(7, 18), 0, '그럼 IOException 이 나면 그냥 커밋돼요?', 'QUESTION', '체크 예외 롤백 규칙'],
  [m(7, 22), 10, '체크 예외 롤백 기준이 좀 헷갈려요', 'CONFUSION', '롤백 기준 혼란'],
  [m(7, 50), 11, 'rollbackFor 예시 코드 한 번 보여 주세요', 'REQUEST', 'rollbackFor 예시 요청'],
  [m(9, 2), 12, 'UnexpectedRollbackException 은 정확히 언제 나는 거예요?', 'QUESTION', 'UnexpectedRollbackException'],
  [m(9, 10), 8, '이거 실무에서 진짜 많이 겪었어요 ㅠㅠ', 'OPINION', '실무 경험 공유'],
  [m(9, 50), 13, '소리가 끊겼어요', null],
  [m(10, 5), 14, '롤백 전용 표시는 누가 하는 거예요?', 'QUESTION', '롤백 전용 표시 주체'],
  [m(10, 20), 4, '방금 부분 다시 한번만 설명 부탁드려요', 'REQUEST', '재설명 요청'],
  [m(11, 0), 15, '참여한다는 게 같은 커넥션을 쓴다는 뜻인가요?', 'QUESTION', '트랜잭션 참여 의미'],
  [m(13, 30), 16, '이 그림 슬라이드로 공유해 주실 수 있나요?', 'REQUEST', '자료 공유 요청'],
  [m(13, 52), 2, '그럼 감사 로그 저장은 REQUIRES_NEW 로 하는 게 정답인가요?', 'QUESTION', '감사 로그 분리'],
  [m(14, 12), 17, '이제 좀 이해됐어요!', 'OPINION', '이해 표현'],
  [m(16, 55), 1, '결제 성공 후에 주문 저장이 실패하면 어떻게 해요?', 'QUESTION', '외부 결제와 보상 처리'],
  [m(17, 3), 7, '보상 트랜잭션은 보통 어떻게 짜나요?', 'QUESTION', '외부 결제와 보상 처리'],
  [m(17, 40), 9, '사가 패턴 다음 시간 기대돼요', 'OPINION', '다음 시간 기대'],
  [m(18, 55), 3, 'MySQL 에서는 readOnly 면 쓰기가 막히나요?', 'QUESTION', 'readOnly 쓰기 제한'],
  [m(19, 5), 11, 'readOnly 는 실무에서 조회 서비스에 거의 다 붙여요', 'OPINION', 'readOnly 실무 사용'],
  [m(21, 35), 6, 'InnoDB 에서는 팬텀 리드가 안 생기나요?', 'QUESTION', '팬텀 리드와 갭 락'],
  [m(21, 42), 5, '갭 락이 뭔가요?', 'QUESTION', '팬텀 리드와 갭 락'],
  [m(21, 50), 10, '격리 수준을 표로 정리해 주시면 좋겠어요', 'REQUEST', '격리 수준 정리 요청'],
  [m(21, 58), 13, '슬라이드 글씨가 조금 작아요', 'OPINION', '슬라이드 가독성'],
  [m(23, 55), 0, '마이크 꺼진 것 같아요', null],
  [m(25, 5), 14, '오늘 강의 감사합니다!', 'OPINION', '감사 인사'],
  [m(25, 10), 8, '수고하셨습니다', null],
]

export const messages = chatScript.map(([sec, who, content], i) => ({
  messageId: 7001 + i, sender: { type: 'PARTICIPANT', id: 301 + who, name: names[who] }, content, receivedAt: iso(sec),
}))
messages.push({ messageId: 7100, sender: { type: 'HOST', id: 1, name: demoUser.name },
  content: '마이크가 잠깐 끊겼어요. 바로 다시 켤게요!', receivedAt: iso(m(10, 25)) })
messages.sort((a, b) => Date.parse(a.receivedAt) - Date.parse(b.receivedAt) || a.messageId - b.messageId)

const summaries = {
  '프록시 동작 원리': '프록시가 무엇인지 다시 설명해 달라는 요청이 있었습니다.',
  'self-invocation 범위': 'self-invocation 이 private 메서드에도 해당하는지 묻는 질문이 이어졌습니다.',
  '트랜잭션 로그 확인': '트랜잭션 이름을 로그로 확인하는 방법을 물었습니다.',
  'REQUIRES_NEW 커넥션 사용': '보류된 바깥 트랜잭션이 커넥션을 계속 점유하는지 물었습니다.',
  '전파 방식 비교 그림': 'REQUIRED 와 REQUIRES_NEW 의 차이를 그림으로 보여 달라는 요청이 있었습니다.',
  'NESTED 지원 범위': 'JPA 환경에서 NESTED 를 쓸 수 있는지 물었습니다.',
  '체크 예외 롤백 규칙': '체크 예외가 롤백되지 않는 이유와 그 결과를 묻는 질문이 있었습니다.',
  '롤백 기준 혼란': '롤백 기준이 헷갈린다는 반응이 있었습니다.',
  'rollbackFor 예시 요청': 'rollbackFor 사용 예시를 보여 달라는 요청이 있었습니다.',
  UnexpectedRollbackException: 'UnexpectedRollbackException 이 발생하는 시점을 물었습니다.',
  '실무 경험 공유': '실무에서 같은 문제를 겪었다는 의견이 있었습니다.',
  '롤백 전용 표시 주체': '롤백 전용 표시를 누가 하는지 물었습니다.',
  '재설명 요청': '방금 설명한 부분을 다시 설명해 달라는 요청이 있었습니다.',
  '트랜잭션 참여 의미': '트랜잭션에 참여한다는 것이 같은 커넥션을 쓰는 것인지 물었습니다.',
  '자료 공유 요청': '설명에 쓴 그림을 공유해 달라는 요청이 있었습니다.',
  '감사 로그 분리': '감사 로그를 REQUIRES_NEW 로 분리하는 것이 맞는지 물었습니다.',
  '이해 표현': '이제 이해했다는 반응이 있었습니다.',
  '외부 결제와 보상 처리': '결제 성공 뒤 주문 저장 실패와 보상 트랜잭션 작성법을 물었습니다.',
  '다음 시간 기대': '다음 시간 내용에 대한 기대를 표현했습니다.',
  'readOnly 쓰기 제한': 'MySQL 에서 readOnly 가 쓰기를 막는지 물었습니다.',
  'readOnly 실무 사용': 'readOnly 를 실무 조회 서비스에 널리 쓴다는 의견이 있었습니다.',
  '팬텀 리드와 갭 락': 'InnoDB 의 팬텀 리드와 갭 락의 의미를 묻는 질문이 이어졌습니다.',
  '격리 수준 정리 요청': '격리 수준을 표로 정리해 달라는 요청이 있었습니다.',
  '슬라이드 가독성': '슬라이드 글씨가 작다는 의견이 있었습니다.',
  '감사 인사': '강의에 대한 감사 인사가 있었습니다.',
}

// 30초 분석 구간마다 같은 주제의 채팅을 한 그룹으로 묶는다.
export const analyses = []
{
  let groupId = 9401
  for (let w = 0, n = 0; w * 30 < endSec; w++, n++) {
    const from = w * 30, to = Math.min(endSec, from + 30)
    const inWindow = chatScript.map((row, i) => ({ row, id: 7001 + i }))
      .filter(({ row }) => row[0] >= from && row[0] < to && row[3])
    const byTopic = new Map()
    for (const { row, id } of inWindow) {
      const group = byTopic.get(row[4]) || { topic: row[4], category: row[3], ids: [] }
      group.ids.push(id)
      byTopic.set(row[4], group)
    }
    analyses.push({
      analysisId: 9001 + n, windowStartAt: iso(from), windowEndAt: iso(to), status: 'COMPLETED',
      completedAt: iso(to + 7),
      topicGroups: [...byTopic.values()].map(g => ({ topicGroupId: groupId++, topic: g.topic, category: g.category,
        summary: summaries[g.topic] || `${g.topic} 관련 반응이 있었습니다.`, messageCount: g.ids.length, sourceMessageIds: g.ids })),
    })
  }
  // 한 구간은 분석 실패로 둔다(누락 구간과 별개로 AI 실패 표시를 보기 위함).
  const failed = analyses.find(a => a.windowStartAt === iso(m(20, 0)))
  Object.assign(failed, { status: 'FAILED', topicGroups: [], completedAt: iso(m(20, 40)) })
}
export const topicGroups = analyses.flatMap(a => a.topicGroups.map(g => ({ ...g, analysisId: a.analysisId, windowEndAt: a.windowEndAt })))
export const answered = new Set(topicGroups.filter(g => ['self-invocation 범위', 'REQUIRES_NEW 커넥션 사용', '체크 예외 롤백 규칙']
  .includes(g.topic)).map(g => g.topicGroupId))

const understandingOptions = pollId => [
  { optionId: pollId * 10 + 1, content: '이해됨', displayOrder: 1, understandingStatus: 'UNDERSTOOD' },
  { optionId: pollId * 10 + 2, content: '헷갈림', displayOrder: 2, understandingStatus: 'CONFUSED' },
  { optionId: pollId * 10 + 3, content: '모르겠음', displayOrder: 3, understandingStatus: 'NOT_UNDERSTOOD' },
]
// [pollId, 연 시각, 제한(초), 마감 사유, 이해됨, 헷갈림, 모르겠음]
const checkRows = [
  [601, m(5, 15), 60, 'TIMEOUT', 13, 2, 1],
  [602, m(11, 10), 90, 'HOST', 5, 7, 4],
  [604, m(19, 20), 60, 'TIMEOUT', 10, 4, 1],
  [605, m(22, 50), 60, 'TIMEOUT', 6, 6, 4],
]
// [pollId, 연 시각, 제한(초), 질문, [선택지, 인원]...]
const generalRows = [
  [603, m(14, 35), 75, '다음 실습으로 어떤 예제를 볼까요?', [['주문-결제 롤백', 8], ['감사 로그 분리', 5], ['readOnly 최적화', 2]]],
  [606, m(24, 55), 40, '오늘 진도 속도는 어땠나요?', [['적당해요', 9], ['조금 빨랐어요', 6], ['느렸어요', 1]]],
]

const pct = (part, whole) => whole > 0 ? Math.round(part / whole * 1000) / 10 : 0

export const polls = [
  ...checkRows.map(([pollId, sec, duration, closeReason, u, c, n]) => {
    const responded = u + c + n
    const closed = closeReason === 'HOST' ? sec + duration - 20 : sec + duration
    return {
      pollId, roomId: demoRoomId, type: 'UNDERSTANDING', question: '지금 설명을 이해하셨나요?', status: 'CLOSED',
      options: understandingOptions(pollId), durationSeconds: duration, createdAt: iso(sec), closesAt: iso(sec + duration),
      closedAt: iso(closed), closeReason,
      results: { u, c, n, responded },
    }
  }),
  ...generalRows.map(([pollId, sec, duration, question, choices]) => ({
    pollId, roomId: demoRoomId, type: 'GENERAL', question, status: 'CLOSED', durationSeconds: duration,
    options: choices.map(([content], i) => ({ optionId: pollId * 10 + i + 1, content, displayOrder: i + 1, understandingStatus: null })),
    createdAt: iso(sec), closesAt: iso(sec + duration), closedAt: iso(sec + duration), closeReason: 'TIMEOUT',
    results: { choices },
  })),
].sort((a, b) => Date.parse(a.createdAt) - Date.parse(b.createdAt))

export function pollResults(poll) {
  const total = participantCount
  if (poll.type === 'UNDERSTANDING') {
    const { u, c, n, responded } = poll.results
    const counts = [u, c, n]
    return {
      pollId: poll.pollId, type: poll.type, status: 'CLOSED', closesAt: poll.closesAt, totalParticipants: total,
      respondedParticipants: responded, unrespondedParticipants: total - responded, responseRate: pct(responded, total),
      options: poll.options.map((o, i) => ({ optionId: o.optionId, content: o.content, understandingStatus: o.understandingStatus,
        count: counts[i], percentageOfResponses: pct(counts[i], responded), percentageOfAllParticipants: pct(counts[i], total) })),
      calculatedAt: poll.closedAt,
    }
  }
  const responded = poll.results.choices.reduce((sum, [, count]) => sum + count, 0)
  return {
    pollId: poll.pollId, type: poll.type, status: 'CLOSED', closesAt: poll.closesAt, totalParticipants: total,
    respondedParticipants: responded, unrespondedParticipants: total - responded, responseRate: pct(responded, total),
    options: poll.options.map((o, i) => ({ optionId: o.optionId, content: o.content, understandingStatus: null,
      count: poll.results.choices[i][1], percentageOfResponses: pct(poll.results.choices[i][1], responded),
      percentageOfAllParticipants: pct(poll.results.choices[i][1], total) })),
    calculatedAt: poll.closedAt,
  }
}

export function rounds({ minCount = 3, ratio = 40 } = {}) {
  return polls.filter(p => p.type === 'UNDERSTANDING').map(p => {
    const { u, c, n, responded } = p.results
    const lackCount = c + n
    const lackRatio = pct(lackCount, responded)
    return { pollId: p.pollId, openedAt: p.createdAt, closedAt: p.closedAt, totalParticipants: participantCount,
      respondedParticipants: responded, counts: { UNDERSTOOD: u, CONFUSED: c, NOT_UNDERSTOOD: n },
      lackCount, lackRatio, lowUnderstanding: lackCount >= minCount && lackRatio >= ratio }
  })
}

// 서버가 조립하는 것과 같은 모양의 회고 보고서 본문을 만든다.
export function reportContent() {
  const timeline = []
  const roundById = new Map(rounds().map(r => [r.pollId, r]))
  for (let from = 0; from < endSec; from += 60) {
    const to = Math.min(endSec, from + 60)
    const a = iso(from), b = iso(to)
    const inRange = value => value >= a && value < b
    const overlaps = (s, e) => s < b && (e ?? iso(endSec)) > a
    timeline.push({
      startAt: a, endAt: b,
      sttSegments: segments.filter(s => overlaps(s.segmentStartAt, s.segmentEndAt))
        .map(s => ({ segmentId: s.segmentId, startAt: s.segmentStartAt, endAt: s.segmentEndAt, transcript: s.transcript })),
      sttGaps: gaps.filter(g => overlaps(g.startedAt, g.endedAt)),
      chatMessages: messages.filter(msg => msg.sender.type === 'PARTICIPANT' && inRange(msg.receivedAt))
        .map(msg => ({ messageId: msg.messageId, text: msg.content, createdAt: msg.receivedAt })),
      understandingChecks: polls.filter(p => p.type === 'UNDERSTANDING' && inRange(p.createdAt)).map(p => {
        const r = roundById.get(p.pollId)
        return { ...r, question: p.question, type: 'UNDERSTANDING', unrespondedParticipants: participantCount - r.respondedParticipants,
          responseRate: pct(r.respondedParticipants, participantCount),
          options: pollResults(p).options.map(o => ({ optionId: o.optionId, content: o.content, count: o.count })) }
      }),
      audienceOpinions: analyses.filter(x => inRange(x.windowStartAt)).flatMap(x => x.status === 'FAILED'
        ? [{ analysisId: x.analysisId, status: 'FAILED', startAt: x.windowStartAt, endAt: x.windowEndAt }]
        : x.topicGroups.map(g => ({ analysisId: x.analysisId, status: 'COMPLETED', startAt: x.windowStartAt, endAt: x.windowEndAt,
          topic: g.topic, category: g.category, summary: g.summary, topicGroupIds: [g.topicGroupId],
          sourceMessageIds: g.sourceMessageIds, messageCount: g.messageCount }))),
      polls: polls.filter(p => p.type === 'GENERAL' && inRange(p.createdAt)).map(p => {
        const r = pollResults(p)
        return { pollId: p.pollId, type: 'GENERAL', question: p.question, openedAt: p.createdAt, closedAt: p.closedAt,
          totalParticipants: r.totalParticipants, respondedParticipants: r.respondedParticipants,
          unrespondedParticipants: r.unrespondedParticipants, responseRate: r.responseRate,
          options: r.options.map(o => ({ optionId: o.optionId, content: o.content, count: o.count })) }
      }),
    })
  }
  const win = (min, span = 1) => Array.from({ length: span }, (_, i) => ({ startAt: iso((min + i) * 60), endAt: iso((min + i + 1) * 60) }))
  const chatRef = id => ({ type: 'CHAT_MESSAGE', id })
  const segRef = i => ({ type: 'STT_SEGMENT', id: 5001 + i })
  const pollRef = id => ({ type: 'POLL_RESULT', id })
  const item = (text, relatedWindows, evidence, limitations = []) => ({ text, relatedWindows, evidence, perspectives: [], limitations })
  return {
    review: demoReview(),
    overview: {
      mainInterests: [
        item('체크 예외가 롤백되지 않는 이유와 rollbackFor 사용법에 관심이 모였습니다.', win(7), [chatRef(7009), chatRef(7010), chatRef(7012)]),
        item('외부 결제 호출이 실패하거나 주문 저장이 실패했을 때의 보상 처리 방법을 궁금해했습니다.', win(16, 2), [chatRef(7022), chatRef(7023)]),
        item('격리 수준, 특히 InnoDB 의 팬텀 리드와 갭 락에 대한 질문이 이어졌습니다.', win(21), [chatRef(7027), chatRef(7028), chatRef(7029)]),
      ],
      reviewPoints: [
        item('11:10 이해도 체크에서 응답자 16명 중 11명이 헷갈림·모르겠음을 골랐습니다. 롤백 전용 표시와 UnexpectedRollbackException 설명을 다시 확인해 볼 만합니다.',
          [...win(8, 2), ...win(11)], [pollRef(602), chatRef(7013), chatRef(7016), segRef(24)],
          ['09:35~10:35 음성 인식이 끊겨 이 구간의 설명 내용은 확인할 수 없습니다.']),
        item('22:50 이해도 체크에서 응답자 16명 중 10명이 헷갈림·모르겠음을 골랐습니다. 격리 수준은 다음 시간으로 넘긴 상태라 보충 설명이 필요할 수 있습니다.',
          [...win(21, 2)], [pollRef(605), chatRef(7027), chatRef(7029), segRef(51)]),
      ],
      suggestions: [
        item('REQUIRED 와 REQUIRES_NEW 의 동작을 그림 한 장으로 비교해 미리 공유하는 방안을 검토해 보세요.', [...win(4), ...win(13)],
          [chatRef(7007), chatRef(7019)]),
        item('격리 수준별 발생 가능한 현상을 표로 정리해 다음 시간 첫 부분에 다루는 방안을 검토해 보세요.', win(21), [chatRef(7029)]),
      ],
    },
    followUp: {
      status: 'CANDIDATES',
      groups: [
        { title: '롤백 전용 표시와 UnexpectedRollbackException', kind: 'DRAFT',
          questions: [{ requests: [{ messageId: 7016, quote: '롤백 전용 표시는 누가 하는 거예요?', reexplanation: false },
            { messageId: 7017, quote: '방금 부분 다시 한번만 설명 부탁드려요', reexplanation: true }] },
          { requests: [{ messageId: 7013, quote: 'UnexpectedRollbackException 은 정확히 언제 나는 거예요?', reexplanation: false }] }],
          text: '안쪽 메서드가 REQUIRED 로 참여한 상태에서 런타임 예외를 밖으로 던지면, 트랜잭션 매니저가 바깥 트랜잭션에 롤백 전용 표시를 남깁니다. 바깥에서 예외를 잡아도 커밋 시점에 이 표시를 확인하고 롤백하며, 이때 UnexpectedRollbackException 이 발생합니다.',
          segmentIds: [5025, 5033, 5034] },
        { title: '격리 수준과 InnoDB 갭 락', kind: 'PREPARATION',
          questions: [{ requests: [{ messageId: 7027, quote: 'InnoDB 에서는 팬텀 리드가 안 생기나요?', reexplanation: false }] },
            { requests: [{ messageId: 7028, quote: '갭 락이 뭔가요?', reexplanation: false }] }],
          text: 'REPEATABLE_READ 에서 넥스트 키 락이 팬텀 리드를 어떻게 막는지 두 세션 예제로 준비해 보세요.', segmentIds: [] },
      ],
    },
    timeline,
    dataLimitations: [
      '09:35~10:35 음성 인식이 중단되어 이 구간의 강사 발언은 기록되지 않았습니다.',
      '20:00~20:30 청중 의견 AI 분석에 실패했습니다. 남아 있는 채팅 원문은 시간대별 기록에서 확인할 수 있습니다.',
    ],
    evidencePolicy: '동일 시간대의 관찰은 인과관계를 의미하지 않습니다.',
  }
}

// 데모 강연의 저장된 메시지·발언을 가리키는 회고 예시다.
function demoReview() {
  const chat = id => ({ type: 'CHAT_MESSAGE', id })
  function repeatedQuestion(title, requestIds, answerSegmentIds, suggestion) {
    const people = new Set(messages.filter(msg => requestIds.includes(msg.messageId)).map(msg => msg.sender.id))
    return { title, requestIds, participantCount: people.size, answerSegmentIds, suggestion }
  }
  return {
    summary: [
      { text: '프록시를 거치는 호출과 클래스 내부 호출을 비교한 뒤 REQUIRED와 REQUIRES_NEW의 트랜잭션 범위를 설명했다.',
        segmentIds: [5005, 5006, 5013, 5014] },
      { text: '체크 예외의 롤백 규칙을 살피고, 예외가 바깥 메서드에 전달된 뒤 잡히는 경우를 그림으로 설명했다.',
        segmentIds: [5019, 5020, 5022, 5033, 5034] },
      { text: '주문 저장에 실패했을 때의 보상 작업을 예로 들고, 읽기 전용 옵션과 데이터베이스 격리 수준을 다뤘다.',
        segmentIds: [5042, 5045, 5050] },
    ],
    repeatedQuestions: [
      repeatedQuestion('체크 예외가 발생하면 트랜잭션은 커밋되나요?', [7009, 7010], [5021, 5022],
        'IOException을 던지는 메서드를 준비하고 rollbackFor 설정 전후의 저장 결과를 비교해 보세요.'),
      repeatedQuestion('클래스 내부에서 private 메서드를 호출해도 트랜잭션이 적용되나요?', [7003, 7004], [],
        '프록시를 거치는 호출과 같은 클래스 안에서 호출하는 경우를 예제 코드로 나누어 설명해 보세요.'),
    ],
    evaluation: {
      understood: [{ text: '14시 14분에 한 수강생이 “이제 좀 이해됐어요!”라고 남겼습니다. 어느 설명을 가리키는지는 이 반응만으로 특정하기 어렵습니다.',
        evidence: [chat(7021)] }],
      difficult: [{ text: '체크 예외가 발생했을 때의 커밋 여부를 두 명이 물었고, 한 명은 롤백 기준이 헷갈린다고 남겼습니다.',
        evidence: [chat(7009), chat(7010), chat(7011)] }],
    },
    plans: [
      { text: '체크 예외가 발생하는 호출을 먼저 실행해 결과를 확인하고, rollbackFor를 설정해 같은 예제를 다시 실행한다.',
        evidence: [chat(7009), chat(7010), chat(7012)] },
      { text: '격리 수준별 차이를 정리한 표와 두 세션 예제로 팬텀 리드와 갭 락을 설명한다.',
        evidence: [chat(7027), chat(7028), chat(7029)] },
    ],
  }
}

export function demoLessonSheet(content) {
  const { review } = content
  const clock = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', hourCycle: 'h23', hour: '2-digit', minute: '2-digit', second: '2-digit' })
  const date = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', dateStyle: 'long' })
  const when = value => clock.format(new Date(value))
  const totals = polls.map(poll => {
    const result = pollResults(poll)
    const choices = result.options.map(o => `${o.content} ${o.count}명 (${o.percentageOfResponses}%)`).join(' · ')
    return `${when(poll.createdAt)} · ${poll.question} · 응답 ${result.respondedParticipants}/${result.totalParticipants}명 (${result.responseRate}%) · 미응답 ${result.unrespondedParticipants}명 · ${choices}`
  })
  return { sections: [
    { title: '기본 정보', lines: [`수업명 · ${demoRoom.title}`, `강사명 · ${demoUser.name}`,
      `${date.format(new Date(demoRoom.startedAt))} · ${when(demoRoom.startedAt)}–${when(demoRoom.endedAt)} (한국 시간)`,
      '장소 · 미등록', '수강 대상 인원(예정) · 미등록', `실제 입장 인원 · ${participantCount}명`] },
    { title: '수업 내용', lines: [...review.summary.map(item => item.text), ...content.dataLimitations] },
    { title: '수강생 반응', lines: [...review.repeatedQuestions.map(group =>
      `${group.title} · 질문한 수강생 ${group.participantCount}명 · 관련 질문 ${group.requestIds.length}건`), ...totals] },
    { title: '수업 평가', lines: [...review.evaluation.understood, ...review.evaluation.difficult].map(item => item.text) },
    { title: '향후 지도 계획', lines: review.plans.map(item => item.text) },
  ] }
}
