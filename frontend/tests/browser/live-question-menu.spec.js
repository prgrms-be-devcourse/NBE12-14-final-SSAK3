import { test, expect } from '@playwright/test'
import { setupHostRoom } from './host-room-fixture.js'

const older = { topicGroupId: 401, analysisId: 301, topic: 'Redis 캐시 만료 방식', summary: '캐시가 언제 만료되는지 물었습니다.', category: 'QUESTION',
  messageCount: 1, windowEndAt: '2026-11-19T01:00:30Z', answerStatus: 'UNANSWERED', answeredAt: null }
const newer = { topicGroupId: 402, analysisId: 302, topic: '세션 저장소 선택', summary: '세션을 어디에 저장하는지 물었습니다.', category: 'QUESTION',
  messageCount: 1, windowEndAt: '2026-11-19T01:01:00Z', answerStatus: 'UNANSWERED', answeredAt: null }
const analysis = (id, question, at) => ({ analysisId: id, status: 'COMPLETED', windowStartAt: at.start, windowEndAt: at.end,
  completedAt: at.end, topicGroups: [{ topicGroupId: question.topicGroupId, topic: question.topic, summary: question.summary,
    category: 'QUESTION', messageCount: 1, sourceMessageIds: [question.topicGroupId * 10] }] })

test('새 질문 버튼을 누르면 확인할 질문의 제목·요약 목록이 열리고, 새 질문에는 NEW 가 붙으며 누르면 그 카드로 이동한다', async ({ page, context }) => {
  await setupHostRoom(context)
  let analyses = [analysis(301, older, { start: '2026-11-19T01:00:00Z', end: '2026-11-19T01:00:30Z' })]
  let questions = [older]
  await context.route(url => url.pathname.startsWith('/api/v1/rooms/10/ai/'), route => {
    const url = new URL(route.request().url())
    const path = url.pathname.replace('/api/v1/rooms/10/ai', '')
    const ok = data => route.fulfill({ json: { data } })
    if (path === '/analyses') return ok({ roomId: 10, analyses })
    if (path === '/question-groups') {
      return ok({ roomId: 10, nextCursor: null,
        questionGroups: questions.filter(item => item.answerStatus === url.searchParams.get('answerStatus')) })
    }
    const source = /^\/topic-groups\/(\d+)\/messages$/.exec(path)
    if (source) {
      const id = Number(source[1])
      return ok({ topicGroupId: id, topic: '', messages: [{ messageId: id * 10, nickname: '청중A', content: `원문 ${id}`,
        receivedAt: '2026-11-19T01:00:20Z' }] })
    }
    return route.fallback()
  })
  await page.goto('/host/rooms/10')
  const panel = page.getByRole('region', { name: 'AI 질문·의견 분석' })
  const button = panel.getByRole('button', { name: /새 질문 및 요청/ })
  await expect(button).toHaveText(/새 질문 및 요청 없음/)
  // 첫 조회가 끝난 뒤에 새 질문이 와야 '새 질문'으로 센다.
  await expect(panel.locator('#rl-topic-401')).toBeVisible()
  await expect(button).toBeEnabled()

  // 강연 중 새 질문이 분석된다.
  questions = [older, newer]
  analyses = [analysis(302, newer, { start: '2026-11-19T01:00:30Z', end: '2026-11-19T01:01:00Z' }), ...analyses]
  await expect(button).toHaveText(/새 질문 및 요청 1개/, { timeout: 15000 })

  await button.click()
  const menu = page.getByRole('region', { name: '질문 및 요청 목록' })
  await expect(menu.getByRole('listitem')).toHaveText([
    /세션 저장소 선택NEW세션을 어디에 저장하는지 물었습니다\./,
    /Redis 캐시 만료 방식캐시가 언제 만료되는지 물었습니다\./,
  ])

  // 목록에서 질문을 누르면 목록이 닫히고 그 카드로 이동해 강조하고 원문을 펼친다.
  await menu.getByRole('button', { name: /세션 저장소 선택/ }).click()
  await expect(menu).toHaveCount(0)
  const card = panel.locator('#rl-topic-402')
  await expect(card).toHaveClass(/rl-topic-flash/)
  await expect(card.getByText('원문 402')).toBeVisible()
  await expect(button).toHaveText(/새 질문 및 요청 없음/)

  // Esc 로 닫힌다.
  await button.click()
  await expect(menu).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(menu).toHaveCount(0)
})

test('질문·요청 목록은 실제 category로 유형 칩을 표시하고, 의견과 구분해 정렬한다', async ({ page, context }) => {
  await setupHostRoom(context)
  const topic = (id, category, name, count) => ({ topicGroupId: id, topic: name, summary: `${name} 요약`, category,
    messageCount: count, sourceMessageIds: [id] })
  const analyses = [
    { analysisId: 2, status: 'COMPLETED', windowStartAt: '2026-11-19T01:00:30Z', windowEndAt: '2026-11-19T01:01:00Z',
      completedAt: '2026-11-19T01:01:05Z', topicGroups: [topic(501, 'OPINION', '글씨 크기', 4), topic(601, 'REQUEST', '예제 요청', 1), topic(701, 'MIXED', '예제와 질문', 3)] },
    { analysisId: 1, status: 'COMPLETED', windowStartAt: '2026-11-19T01:00:00Z', windowEndAt: '2026-11-19T01:00:30Z',
      completedAt: '2026-11-19T01:00:35Z', topicGroups: [topic(401, 'QUESTION', '캐시 만료', 2)] },
  ]
  const question = { ...older, topic: '캐시 만료', summary: '캐시 만료 요약', messageCount: 2 }
  const request = { topicGroupId: 601, analysisId: 2, topic: '예제 요청', summary: '예제 요청 요약', category: 'REQUEST', messageCount: 1,
    windowEndAt: '2026-11-19T01:01:00Z', answerStatus: 'UNANSWERED', answeredAt: null }
  const mixed = { topicGroupId: 701, analysisId: 2, topic: '예제와 질문', summary: '예제와 질문 요약', category: 'MIXED', messageCount: 3,
    windowEndAt: '2026-11-19T01:01:00Z', answerStatus: 'UNANSWERED', answeredAt: null }
  await context.route(url => url.pathname.startsWith('/api/v1/rooms/10/ai/'), route => {
    const url = new URL(route.request().url())
    const path = url.pathname.replace('/api/v1/rooms/10/ai', '')
    const ok = data => route.fulfill({ json: { data } })
    if (path === '/analyses') return ok({ roomId: 10, analyses })
    if (path === '/question-groups') {
      return ok({ roomId: 10, nextCursor: null, questionGroups: url.searchParams.get('answerStatus') === 'UNANSWERED' ? [question, request, mixed] : [] })
    }
    return route.fallback()
  })
  await page.goto('/host/rooms/10')
  const panel = page.getByRole('region', { name: 'AI 질문·의견 분석' })
  const titles = panel.locator('.rl-question-list .rl-topic h3')
  await expect(titles).toHaveText(['예제 요청', '예제와 질문', '글씨 크기', '캐시 만료'])
  await expect(panel.locator('#rl-topic-401 .rl-topic-summary')).toHaveText('AI 요약캐시 만료 요약')

  const chips = panel.getByRole('group', { name: '유형 필터' })
  await expect(chips.getByRole('button')).toHaveText(['전체 4', '질문 1', '의견 1', '요청·제안 1', '혼합 1'])
  await chips.getByRole('button', { name: /^질문/ }).click()
  await expect(titles).toHaveText(['캐시 만료'])
  await chips.getByRole('button', { name: /^전체/ }).click()

  await panel.getByRole('combobox', { name: '정렬' }).selectOption('count')
  await expect(titles).toHaveText(['글씨 크기', '예제와 질문', '캐시 만료', '예제 요청'])
})
