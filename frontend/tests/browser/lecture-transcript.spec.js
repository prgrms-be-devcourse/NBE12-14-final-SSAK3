import { test, expect } from '@playwright/test'
import { setupHostRoom } from './host-room-fixture.js'

const at = (m, s = 0) => `2026-11-19T01:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}Z`
const minute = m => ({ startAt: at(m), endAt: at(m + 1) })
const message = (id, m, s, content) => ({ messageId: id, receivedAt: at(m, s), content,
  sender: { type: 'PARTICIPANT', id: 100 + id, name: '청중' + id } })
const segment = (id, m, s, transcript) => ({ segmentId: id, sessionId: 1, segmentStartAt: at(m, s), segmentEndAt: at(m, s + 5), transcript })
const round = { pollId: 50, openedAt: at(3), closedAt: at(4), totalParticipants: 12, respondedParticipants: 10,
  counts: { UNDERSTOOD: 4, CONFUSED: 4, NOT_UNDERSTOOD: 2 }, lackCount: 6, lackRatio: 60, lowUnderstanding: true }
const content = {
  overview: { mainInterests: [], reviewPoints: [], suggestions: [] },
  followUp: { status: 'NO_QUESTIONS', groups: [] },
  timeline: [
    { ...minute(1), sttSegments: [{ segmentId: 1, startAt: at(1), endAt: at(1, 5), transcript: '트랜잭션을 시작합니다.' }],
      sttGaps: [], chatMessages: [{ messageId: 11, text: '범위가 어디까지예요?', createdAt: at(1, 10) }], understandingChecks: [],
      audienceOpinions: [{ analysisId: 1, status: 'COMPLETED', ...minute(1), topic: '트랜잭션 범위', category: 'QUESTION',
        summary: '범위 질문', topicGroupIds: [401], sourceMessageIds: [11], messageCount: 1 }], polls: [] },
    { ...minute(2), sttSegments: [{ segmentId: 2, startAt: at(2), endAt: at(2, 5), transcript: '체크 예외는 롤백되지 않아요.' }],
      sttGaps: [], chatMessages: [{ messageId: 12, text: '예제 다시 보여 주세요', createdAt: at(2, 10) },
        { messageId: 13, text: '글씨가 작아요', createdAt: at(2, 20) }],
      understandingChecks: [round],
      audienceOpinions: [
        { analysisId: 2, status: 'COMPLETED', ...minute(2), topic: '예제 요청', category: 'REQUEST', summary: '예제', topicGroupIds: [402], sourceMessageIds: [12], messageCount: 1 },
        { analysisId: 2, status: 'COMPLETED', ...minute(2), topic: '글씨 크기', category: 'OPINION', summary: '글씨', topicGroupIds: [403], sourceMessageIds: [13], messageCount: 1 }],
      polls: [] },
  ],
  dataLimitations: [],
  evidencePolicy: '동일 시간대의 관찰은 인과관계를 의미하지 않습니다.',
}

const analyses = [
  { analysisId: 1, windowStartAt: at(1), windowEndAt: at(1, 30), status: 'COMPLETED', completedAt: at(1, 38),
    topicGroups: [{ topicGroupId: 401, topic: '트랜잭션 범위', category: 'QUESTION', summary: '범위 질문', messageCount: 1, sourceMessageIds: [11] }] },
  { analysisId: 2, windowStartAt: at(2), windowEndAt: at(2, 30), status: 'COMPLETED', completedAt: at(2, 38),
    topicGroups: [
      { topicGroupId: 402, topic: '예제 요청', category: 'REQUEST', summary: '예제', messageCount: 1, sourceMessageIds: [12] },
      { topicGroupId: 403, topic: '글씨 크기', category: 'OPINION', summary: '글씨', messageCount: 1, sourceMessageIds: [13] }] },
]

async function setup(context) {
  const { room } = await setupHostRoom(context, 'ENDED')
  room.records = { roomId: 10, segments: [segment(1, 1, 0, '트랜잭션을 시작합니다.'), segment(2, 2, 0, '체크 예외는 롤백되지 않아요.'),
    segment(3, 5, 0, '다음 예제로 넘어갈게요.')], gaps: [{ gapId: 7, sessionId: 1, startedAt: at(4, 10), endedAt: at(4, 40), reason: 'ERROR' }] }
  room.messages = [message(11, 1, 10, '범위가 어디까지예요?'), message(12, 2, 10, '예제 다시 보여 주세요'), message(13, 2, 20, '글씨가 작아요')]
  room.reportCalls = []
  await context.route(url => ['polls', 'reports', 'ai'].some(part => url.pathname.startsWith(`/api/v1/rooms/10/${part}`)), route => {
    const { pathname, searchParams } = new URL(route.request().url())
    const ok = data => route.fulfill({ json: { data } })
    if (pathname.includes('/reports')) room.reportCalls.push(pathname.replace('/api/v1/rooms/10', ''))
    if (pathname.endsWith('/ai/analyses')) return ok({ roomId: 10, analyses: analyses.toReversed(), lastCompletedAt: at(3) })
    if (pathname.endsWith('/ai/question-groups')) {
      return ok({ roomId: 10, nextCursor: null, questionGroups: searchParams.get('answerStatus') === 'ANSWERED' ? []
        : [{ topicGroupId: 401, analysisId: 1, topic: '트랜잭션 범위', summary: '범위 질문', messageCount: 1,
          windowEndAt: at(1, 30), answerStatus: 'UNANSWERED', answeredAt: null },
        // 저장된 분석 목록(최근 구간)에 없는 오래된 질문 그룹이다. 원문은 따로 불러온다.
        { topicGroupId: 399, analysisId: 0, topic: '이전 질문', summary: '이전 질문', messageCount: 1,
          windowEndAt: at(0, 30), answerStatus: 'UNANSWERED', answeredAt: null }] })
    }
    if (pathname.endsWith('/ai/topic-groups/399/messages')) {
      return ok({ topicGroupId: 399, topic: '이전 질문', messages: [
        { messageId: 9, participantId: 109, nickname: '청중9', content: '시작 전에 질문 하나 있어요', receivedAt: at(0, 20) }] })
    }
    if (pathname.endsWith('/understanding-rounds')) return ok({ roomId: 10, ratio: 40, minCount: 3, rounds: [round] })
    if (pathname.endsWith('/polls') && searchParams.get('status') === 'CLOSED') {
      return ok({ polls: [{ pollId: 60, type: 'GENERAL', question: '어떤 예제를 볼까요?', status: 'CLOSED', options: [],
        createdAt: at(5, 30), closedAt: at(6, 30) }], serverTime: at(30) })
    }
    if (pathname.endsWith('/polls/60/results')) {
      return ok({ pollId: 60, totalParticipants: 12, respondedParticipants: 9,
        options: [{ optionId: 1, content: '전파', count: 5 }, { optionId: 2, content: '롤백', count: 4 }] })
    }
    if (pathname.endsWith('/reports/status')) return ok({ status: 'COMPLETED', retryAvailable: false, delayed: false, failureCategory: null })
    if (pathname.endsWith('/reports')) return ok({ reportId: 1, roomId: 10, status: 'COMPLETED', createdAt: at(30), generatedAt: at(31), content })
    return route.fallback()
  })
  return room
}

test('종료 화면 위에서부터 수치 요약, 확인할 것, 전사 기록을 보여 주고 확인할 것에서 전사로 이동한다', async ({ page, context }) => {
  const room = await setup(context)
  await page.goto('/host/rooms/10')
  const summary = page.getByRole('region', { name: '강연 수치 요약' })
  const todo = page.getByRole('region', { name: /^확인할 것/ })
  const section = page.getByRole('region', { name: '강연 전사 기록' })
  const headings = page.locator('.ended-overview h2')
  await expect(headings).toHaveText(['강연 수치 요약', '확인할 것 5', '강연 전사 기록'])

  await expect(summary.locator('.ended-tiles > li')).toHaveText([/강연 시간1시간 0분/, /참여12명/, /청중 채팅3건/, /질문·요청2건/,
    /이해도 체크1회이해 부족 1회/, /투표1회/])
  await expect(summary.locator('.ended-flow')).toContainText('40%03:00 · 이해 부족')

  const rows = todo.locator('.ended-todo > li')
  await expect(rows).toHaveText([/이해 부족03:00 이해도 체크에서 이해 부족.*60%/,
    /남은 질문트랜잭션 범위강연 중 답변 완료로 표시하지 않은 질문 1건.*다음 강연이나 보충 자료/, /남은 질문이전 질문/,
    /요청예제 요청요청 1건/, /기록 누락04:10 음성 인식 누락 \(30초\)/])
  // 각 항목 아래에 청중이 실제로 쓴 질문 원문을 보여 준다.
  await expect(todo.getByRole('list', { name: '03:00 이해도 체크에서 이해 부족 청중 원문' }).getByRole('listitem'))
    .toHaveText([/범위가 어디까지예요\?청중11 · 01:10/, /예제 다시 보여 주세요청중12 · 02:10/])
  await expect(todo.getByRole('list', { name: '트랜잭션 범위 청중 원문' })).toContainText('범위가 어디까지예요?')
  await expect(todo.getByRole('list', { name: '예제 요청 청중 원문' })).toContainText('예제 다시 보여 주세요')
  // 분석 목록에 없는 오래된 질문은 눌렀을 때 원문을 불러온다.
  await rows.nth(2).getByRole('button', { name: '질문 원문 불러오기' }).click()
  await expect(todo.getByRole('list', { name: '이전 질문 청중 원문' })).toContainText('시작 전에 질문 하나 있어요')
  await todo.getByRole('button', { name: '트랜잭션 범위 전사에서 보기' }).click()
  const panel = section.getByRole('complementary', { name: '질문 반응' })
  await expect(panel.getByRole('heading', { name: '선택한 발언의 반응' })).toBeVisible()
  await expect(panel).toContainText('범위가 어디까지예요?')
  await panel.getByRole('button', { name: '선택 해제' }).click()

  // 끝난 강연에서는 청중에게 답할 통로가 없으므로 답변 완료 버튼과 질문 답변 관리를 두지 않는다.
  await expect(page.getByRole('button', { name: /답변 완료/ })).toHaveCount(0)
  await expect(page.getByRole('heading', { name: '질문 답변 관리' })).toHaveCount(0)

  // 분당 채팅 막대를 누르면 그 분의 발언으로 이동한다.
  await summary.getByRole('button', { name: '02:00 채팅 2건 · 이해 부족 구간' }).click()
  await expect(panel.getByRole('heading', { name: '선택한 발언의 반응' })).toBeVisible()
  await expect(panel).toContainText('체크 예외는 롤백되지 않아요.')
  await panel.getByRole('button', { name: '선택 해제' }).click()

  // 접힌 상태는 새로고침해도 유지한다.
  await page.getByRole('button', { name: '강연 수치 요약 접기' }).click()
  await expect(summary.locator('.ended-tiles')).toBeHidden()
  await page.reload()
  await expect(page.getByRole('button', { name: '강연 수치 요약 보기' })).toHaveAttribute('aria-expanded', 'false')
  await expect(page.getByRole('region', { name: '강연 수치 요약' }).locator('.ended-tiles')).toBeHidden()
  await expect(page.getByRole('region', { name: '강연 전사 기록' }).getByRole('list', { name: '강연 전사 기록' })).toBeVisible()
  // 종료 화면은 보고서 상태만 조회하고 본문은 읽지 않는다.
  expect(room.reportCalls.every(call => call === '/reports/status')).toBe(true)
})

test('종료 화면에서 전사 기록의 질문·요청 발언을 강조하고 반응을 옆 패널에서 읽는다', async ({ page, context }) => {
  const room = await setup(context)
  await page.goto('/host/rooms/10')
  const section = page.getByRole('region', { name: '강연 전사 기록' })
  await expect(section).toBeVisible()
  await expect(section.getByRole('button', { name: '저장된 발언 접기' })).toHaveAttribute('aria-expanded', 'true')

  const list = section.getByRole('list', { name: '강연 전사 기록' })
  await expect(list.locator(':scope > li')).toHaveText([/01:00.*트랜잭션을 시작합니다/, /02:00.*체크 예외는 롤백되지 않아요/,
    /이해도 체크.*03:00.*응답 10\/12명.*이해 부족.*60%/, /음성 인식 누락 · 04:10 ~ 04:40/, /05:00.*다음 예제로 넘어갈게요/,
    /투표.*05:30.*어떤 예제를 볼까요.*응답 9\/12명.*전파 5/])
  await expect(section.getByText('질문·요청 분류는 저장된 AI 분석 중 최근 50개 구간(약 25분)까지만 반영돼요.', { exact: false })).toBeVisible()

  // 의견(글씨 크기)은 세지 않고 요청 한 건만 배지에 남는다.
  await section.getByRole('button', { name: '02:00 발언의 질문·요청 1건 보기' }).click()
  const panel = section.getByRole('complementary', { name: '질문 반응' })
  await expect(panel.getByRole('heading', { name: '선택한 발언의 반응' })).toBeVisible()
  await expect(panel).toContainText('질문·요청 1건')
  await expect(panel).toContainText('예제 다시 보여 주세요')
  await expect(panel).toContainText('그 밖의 채팅 1건')
  await expect(panel).toContainText('헷갈림·모르겠음 6명 (응답자의 60%)')
  await panel.getByRole('button', { name: '선택 해제' }).click()
  await expect(panel.getByRole('heading', { name: '질문 반응' })).toBeVisible()

  await section.getByRole('button', { name: '질문·요청 있는 발언' }).click()
  await expect(list.locator(':scope > li')).toHaveText([/트랜잭션을 시작합니다/, /체크 예외는 롤백되지 않아요/])
  await section.getByRole('button', { name: '전체', exact: true }).click()
  await section.getByRole('searchbox', { name: '발언 검색' }).fill('예제로')
  await expect(list.locator(':scope > li')).toHaveText([/다음 예제로 넘어갈게요/])
  await expect(list.locator('mark')).toHaveText('예제로')

  const download = page.waitForEvent('download')
  await section.getByRole('button', { name: '.txt 다운로드' }).click()
  expect((await download).suggestedFilename()).toBe('강연 진행 실습_전사기록.txt')
  expect(room.events.filter(event => event === 'GET /stt/segments')).toHaveLength(1)
})

test('모바일에서도 전사 기록이 가로로 넘치지 않는다', async ({ page, context }) => {
  await setup(context)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/host/rooms/10')
  await page.getByRole('button', { name: '01:00 발언의 질문·요청 1건 보기' }).click()
  await expect(page.getByRole('complementary', { name: '질문 반응' })).toContainText('범위가 어디까지예요?')
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
})

test('보고서에 강연 수치를 보여 주고 PDF로 저장할 때 접힌 기록을 펼쳐 인쇄한다', async ({ page, context }) => {
  await setup(context)
  await page.addInitScript(() => {
    window.__printed = []
    window.print = () => {
      window.__printed.push([...document.querySelectorAll('.report-page details')].every(node => node.open))
      window.dispatchEvent(new Event('afterprint'))
    }
  })
  await page.goto('/host/rooms/10/report')
  const metrics = page.getByRole('region', { name: '강연 수치' })
  await expect(metrics).toContainText('강연 시간')
  await expect(metrics).toContainText('1시간')
  await expect(metrics).toContainText('청중 채팅3건')
  await expect(metrics).toContainText('이해도 체크1회')
  await expect(metrics).toContainText('평균 응답률 83.3% · 이해 부족 1회')
  await expect(metrics.getByRole('region', { name: '이해도 체크별 이해됨 비율' })).toContainText('1회차 · 03:0040% 이해 부족')
  await expect(metrics).toContainText('질문 1')
  await page.getByRole('button', { name: 'PDF로 저장' }).click()
  expect(await page.evaluate(() => window.__printed)).toEqual([true])
  expect(await page.locator('.report-page details[open]').count()).toBe(0)
})
