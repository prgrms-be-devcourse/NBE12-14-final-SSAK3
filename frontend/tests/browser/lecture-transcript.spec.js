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

async function setup(context) {
  const { room } = await setupHostRoom(context, 'ENDED')
  room.records = { roomId: 10, segments: [segment(1, 1, 0, '트랜잭션을 시작합니다.'), segment(2, 2, 0, '체크 예외는 롤백되지 않아요.'),
    segment(3, 5, 0, '다음 예제로 넘어갈게요.')], gaps: [{ gapId: 7, sessionId: 1, startedAt: at(4, 10), endedAt: at(4, 40), reason: 'ERROR' }] }
  room.messages = [message(11, 1, 10, '범위가 어디까지예요?'), message(12, 2, 10, '예제 다시 보여 주세요'), message(13, 2, 20, '글씨가 작아요')]
  await context.route(url => url.pathname.startsWith('/api/v1/rooms/10/polls') || url.pathname.startsWith('/api/v1/rooms/10/reports'), route => {
    const { pathname, searchParams } = new URL(route.request().url())
    const ok = data => route.fulfill({ json: { data } })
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

test('종료 화면에서 전사 기록의 질문·요청 발언을 강조하고 반응을 옆 패널에서 읽는다', async ({ page, context }) => {
  const room = await setup(context)
  await page.goto('/host/rooms/10')
  const section = page.getByRole('region', { name: '강연 전사 기록' })
  await expect(section).toBeVisible()
  expect(room.events).not.toContain('GET /stt/segments')
  await section.getByRole('button', { name: '저장된 발언 보기' }).click()

  const list = section.getByRole('list', { name: '강연 전사 기록' })
  await expect(list.locator(':scope > li')).toHaveText([/01:00.*트랜잭션을 시작합니다/, /02:00.*체크 예외는 롤백되지 않아요/,
    /이해도 체크.*03:00.*응답 10\/12명.*이해 부족.*60%/, /음성 인식 누락 · 04:10 ~ 04:40/, /05:00.*다음 예제로 넘어갈게요/,
    /투표.*05:30.*어떤 예제를 볼까요.*응답 9\/12명.*전파 5/])
  await expect(section.getByText('질문·요청 분류는 완성된 회고 보고서의 AI 분석 결과를 사용했어요.', { exact: false })).toBeVisible()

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
  await page.getByRole('button', { name: '저장된 발언 보기' }).click()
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
