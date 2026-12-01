import { expect, test } from '@playwright/test'
import { lessonPreview, lessonRoom } from '../../src/report/lessonPreview.js'

async function open(page, report = lessonPreview) {
  await page.route('**/api/v1/rooms/10', route => route.fulfill({ json: { data: lessonRoom } }))
  await page.route('**/api/v1/rooms/10/reports', route => route.fulfill({
    json: { data: { ...report, roomId: lessonRoom.roomId } },
  }))
  await page.goto('/host/rooms/10/report')
  await expect(page.getByRole('tab', { name: '강연 회고' })).toHaveAttribute('aria-selected', 'true')
}

test('완료된 회고에서 질문을 받은 시점과 답변 발언으로 이동하고 다섯 항목을 인쇄한다', async ({ page }) => {
  const requests = []
  page.on('request', request => { if (request.url().includes('/api/')) requests.push(request.url()) })
  await open(page)
  const review = page.getByRole('tabpanel', { name: '강연 회고' })
  const transcript = review.getByRole('region', { name: '강연 전사 기록' })
  await expect(review.getByRole('heading', { level: 2 }).filter({ hasText: /^(강연 내용 요약|반복 질문과 강연 보완점|수업 평가|강연 전사 기록)$/ }))
    .toHaveText(['강연 내용 요약', '반복 질문과 강연 보완점', '수업 평가', '강연 전사 기록'])
  await expect(review.getByText('시간대별 상세 기록', { exact: true })).toHaveCount(0)
  await expect(review.getByText('후속 답변 후보', { exact: true })).toHaveCount(0)
  await expect(review.getByText('질문한 수강생 2명 · 관련 질문 3건')).toBeVisible()
  await review.getByRole('button', { name: '전사에서 질문 보기' }).click()
  const firstQuestion = transcript.locator('#lt-chat-11')
  await expect(firstQuestion).toBeFocused()
  await expect(firstQuestion.locator('time')).toContainText('22:00')
  await expect(firstQuestion.locator('time')).toHaveAttribute('datetime', '2026-12-01T05:22:00.000Z')
  await expect(firstQuestion).toContainText('결제가 실패하면 주문도 롤백되나요?')
  await expect(transcript.getByRole('complementary', { name: '질문 반응' }).locator('blockquote'))
    .toContainText('이번에는 결제를 별도 트랜잭션으로 실행하고')
  const answer = review.locator('details').filter({ has: page.locator('summary', { hasText: '답변 발언 보기' }) }).first()
  await expect(answer.locator('summary')).toContainText('14:29 답변 발언 보기')
  await answer.locator('summary').click()
  await expect(answer).toContainText('결제만 롤백됐습니다.')
  await answer.getByRole('button', { name: /전사에서 보기/ }).click()
  await expect(transcript.locator('#lt-s3')).toBeFocused()
  await expect(transcript.locator('#lt-s3')).toContainText('결제만 롤백됐습니다.')
  const questions = review.locator('.report-evidence').filter({ has: page.locator('summary', { hasText: '질문 원문 보기' }) })
  await questions.locator('summary').click()
  await expect(questions.locator('.report-original')).toHaveCount(3)
  await questions.getByRole('button', { name: /전사에서 보기.*24:00/ }).click()
  const secondQuestion = transcript.locator('#lt-chat-12')
  await expect(secondQuestion).toBeFocused()
  await expect(secondQuestion.locator('time')).toHaveAttribute('datetime', '2026-12-01T05:24:00.000Z')
  await expect(secondQuestion).toContainText('결제만 새 트랜잭션이면 주문은 어떻게 돼요?')
  await expect(review.getByRole('region', { name: '이해도 체크', exact: true })).toContainText('응답 8/10명 (80%) · 미응답 2명')
  await expect(review.getByRole('region', { name: '이해도 체크', exact: true }).getByRole('listitem')).toHaveText([
    '이해됨4명 · 50%', '헷갈림3명 · 37.5%', '모르겠음1명 · 12.5%'])
  await expect(review.getByRole('region', { name: '일반 투표' })).toContainText('실행 코드6명 · 75%')
  const sheetTab = page.getByRole('tab', { name: /PDF 미리보기/ })
  await page.getByRole('tab', { name: '강연 회고' }).focus()
  await page.keyboard.press('ArrowRight')
  await expect(sheetTab).toBeFocused()
  await expect(sheetTab).toHaveAttribute('aria-selected', 'true')
  const sheet = page.getByRole('tabpanel', { name: /PDF 미리보기/ })
  await expect(sheet.getByText('수업 기록을 바탕으로 AI가 작성한 초안')).toBeVisible()
  await expect(sheet.getByRole('heading', { level: 3 })).toHaveText(lessonPreview.lessonSheet.sections.map(s => s.title))
  for (const { lines } of lessonPreview.lessonSheet.sections) {
    for (const line of lines) await expect(sheet.getByText(line, { exact: true })).toBeVisible()
  }
  await expect(sheet.getByRole('complementary', { name: '기록 참고' })).toHaveCount(0)
  await page.evaluate(() => { window.print = () => { window.printCount = (window.printCount || 0) + 1 } })
  await sheet.getByRole('button', { name: 'PDF로 저장' }).click()
  expect(await page.evaluate(() => window.printCount)).toBe(1)
  await page.getByRole('tab', { name: '강연 회고' }).click()
  await expect(page.getByRole('button', { name: 'PDF로 저장' })).toHaveCount(0)
  await page.emulateMedia({ media: 'print' })
  await expect(page.locator('#report-panel-review')).toBeHidden()
  await expect(transcript).toBeHidden()
  await expect(page.locator('.review-sheet')).toBeVisible()
  await expect(page.locator('.report-header')).toBeHidden()
  await expect(page.getByRole('banner')).toHaveCount(0)
  await expect(page.getByRole('navigation', { name: '강연자 메뉴' })).toHaveCount(0)
  await page.emulateMedia({ media: 'screen' })
  await page.reload()
  await expect(page.getByRole('tab', { name: '강연 회고' })).toHaveAttribute('aria-selected', 'true')
  expect(requests.map(url => new URL(url).pathname).sort()).toEqual(['/api/v1/rooms/10', '/api/v1/rooms/10', '/api/v1/rooms/10/reports', '/api/v1/rooms/10/reports'])
})

test('무응답과 미실시, 발언 누락과 반복 질문 분석 실패를 구분한다', async ({ page }) => {
  const report = structuredClone(lessonPreview)
  const emptyPoll = { ...report.content.timeline[35].understandingChecks[0], totalParticipants: 0,
    respondedParticipants: 0, unrespondedParticipants: 0, counts: { UNDERSTOOD: 0, CONFUSED: 0, NOT_UNDERSTOOD: 0 } }
  report.content.timeline = [{ ...report.content.timeline[0], sttSegments: [], chatMessages: [],
    polls: [], understandingChecks: [emptyPoll] }]
  report.content.review = { summary: [], repeatedQuestions: [], evaluation: { understood: [], difficult: [] }, plans: [] }
  report.content.followUp = { status: 'UNAVAILABLE', groups: [] }
  await open(page, report)
  await expect(page.getByText('강연 시간대에서 확인할 강연자 발언이 없습니다.')).toBeVisible()
  await expect(page.getByText('반복 질문을 확인할 수 없습니다.')).toBeVisible()
  await expect(page.getByText('확인할 청중 반응이 없습니다.', { exact: true })).toBeVisible()
  await expect(page.getByRole('region', { name: '일반 투표' })).toContainText('미실시')
  await expect(page.getByRole('region', { name: '이해도 체크', exact: true })).toContainText('응답 없음 · 응답 0/0명 (—)')
  await expect(page.getByRole('list', { name: '응답자 기준 선택지 분포' })).toContainText('모르겠음0명 · —')
})

test('모바일 샘플에서 회고와 미리보기를 가로 넘침 없이 읽을 수 있다', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 })
  await page.goto('/preview/reports')
  await expect(page.getByRole('tab', { name: '강연 회고' })).toBeVisible()
  await page.getByRole('button', { name: '전사에서 질문 보기' }).click()
  const highlightedQuestion = page.getByRole('region', { name: '강연 전사 기록' }).locator('#lt-chat-11')
  await expect(highlightedQuestion).toBeFocused()
  await expect(highlightedQuestion).toBeInViewport()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.getByRole('tab', { name: /PDF 미리보기/ }).click()
  await expect(page.getByRole('heading', { name: '향후 지도 계획' })).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
})

for (const [source, width] of [['/host/rooms/9999/report', 1280], ['/preview/reports', 390]]) {
  test(`${source}의 강연자 메뉴에서 홈·새 강연방·내 강연 기록을 열고 돌아온다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 850 })
    await page.route('**/api/v1/auth/me', route => route.fulfill({ json: { data: { userId: 1, name: '강연자' } } }))
    await page.route('**/api/v1/rooms/home*', route => route.fulfill({ json: {
      data: { liveRooms: [], readyRooms: { rooms: [], nextCursor: null } },
    } }))
    await page.route('**/api/v1/rooms/history', route => route.fulfill({ json: {
      data: { rooms: [], nextCursor: null, totalCount: 0, serverTime: '2026-12-01T05:50:00Z' },
    } }))
    await page.goto(source)
    const destinations = [
      ['홈', '/host/rooms', '강연자 홈'],
      ['새 강연방', '/host/rooms/new', '새 강연방'],
      ['내 강연 기록', '/host/rooms/history', '내 강연 기록'],
    ]
    for (const [label, path, title] of destinations) {
      await expect(page.getByRole('tab', { name: '강연 회고' })).toBeVisible()
      const menu = page.getByRole('navigation', { name: '강연자 메뉴' })
      if (width === 390) {
        await expect(menu).toHaveCount(0)
        await page.getByRole('button', { name: '메뉴 열기' }).click()
        await expect(page.getByRole('dialog', { name: '메뉴' })).toBeVisible()
      }
      await expect(menu.getByRole('button')).toHaveText(['홈', '새 강연방', '내 강연 기록'])
      await expect(menu.getByRole('button', { name: '내 강연 기록' })).toHaveAttribute('aria-current', 'location')
      await menu.getByRole('button', { name: label, exact: true }).click()
      await expect(page).toHaveURL(path)
      await expect(page.getByRole('heading', { name: title, level: 1 })).toBeVisible()
      await page.goBack()
      await expect(page).toHaveURL(source)
    }
  })
}

test('발언만 남은 회고에서 발언을 읽고 청중 반응이 비어 있음을 확인한다', async ({ page }) => {
  const report = structuredClone(lessonPreview)
  report.content.timeline = report.content.timeline.map(window => ({ ...window, polls: [], understandingChecks: [], chatMessages: [] }))
  report.content.review.repeatedQuestions = []
  report.content.review.evaluation = { understood: [], difficult: [] }
  report.content.review.plans = []
  report.content.followUp = { status: 'NO_QUESTIONS', groups: [] }
  await open(page, report)
  await expect(page.getByText(report.content.review.summary[0].text, { exact: true }).first()).toBeVisible()
  await expect(page.getByText('확인할 청중 반응이 없습니다.', { exact: true })).toHaveCount(2)
  await expect(page.getByRole('region', { name: '이해도 체크', exact: true })).toContainText('미실시')
})

test('발언이 없어도 분류된 단일 질문은 작성 시각에 남고 미분류 채팅은 질문으로 세지 않는다', async ({ page }) => {
  const report = structuredClone(lessonPreview)
  const knownQuestion = '정리 자료는 언제 받을 수 있나요?'
  const otherChat = '다음 시간에 봬요?'
  const firstWindow = report.content.timeline[0]
  firstWindow.chatMessages = [
    { messageId: 44, createdAt: '2026-12-01T05:00:12Z', text: knownQuestion },
    { messageId: 45, createdAt: '2026-12-01T05:00:18Z', text: otherChat },
  ]
  firstWindow.audienceOpinions = [
    { status: 'COMPLETED', category: 'QUESTION', topic: '강의 자료', sourceMessageIds: [44] },
  ]
  report.content.timeline = [firstWindow]
  report.content.review = { summary: [], repeatedQuestions: [], evaluation: { understood: [], difficult: [] }, plans: [] }
  report.content.followUp = { status: 'UNAVAILABLE', groups: [] }
  await open(page, report)
  const transcript = page.getByRole('region', { name: '강연 전사 기록' })
  await expect(transcript.locator('#lt-chat-44')).toContainText(knownQuestion)
  await expect(transcript.locator('#lt-chat-44')).toContainText('00:12')
  await expect(transcript.locator('#lt-chat-45')).toHaveCount(0)
  await expect(transcript.locator('.lt-sentence')).toHaveCount(0)
})

test('9999 종료 화면에서 해당 강연의 질문·답변과 동일한 수업 보고서를 연다', async ({ page }) => {
  await page.goto('/host/rooms/9999')
  await page.getByRole('link', { name: '회고 보고서 보기' }).click()
  await expect(page).toHaveURL(/\/host\/rooms\/9999\/report$/)
  await expect(page.getByRole('heading', { name: '스프링 트랜잭션: 전파 방식과 롤백 제대로 이해하기' })).toBeVisible()
  const review = page.getByRole('tabpanel', { name: '강연 회고' })
  const question = review.getByRole('article').filter({ has: page.getByRole('heading', { name: '체크 예외가 발생하면 트랜잭션은 커밋되나요?' }) })
  await question.locator('summary').filter({ hasText: '14:07 답변 발언 보기' }).click()
  await expect(question.locator('.report-original').filter({ hasText: '체크 예외에도 롤백하려면 rollbackFor 속성을 지정해야 합니다.' })).toBeVisible()
  const privateMethod = review.getByRole('article').filter({ has: page.getByRole('heading', { name: /private 메서드/ }) })
  await expect(privateMethod.getByText('답변 확인 필요', { exact: true })).toBeVisible()
  const transcript = review.getByRole('region', { name: '강연 전사 기록' })
  // 이 누락 구간은 두 개의 1분 구간에 걸쳐 저장된다.
  await expect(transcript.locator('.lt-gap').filter({ hasText: '09:35 ~ 10:35' })).toHaveCount(1)
  await expect(review.getByRole('region', { name: '일반 투표' })).toContainText('응답 15/18명 (83.3%)')
  await page.getByRole('tab', { name: /PDF 미리보기/ }).click()
  const sheet = page.getByRole('tabpanel', { name: /PDF 미리보기/ })
  await expect(sheet).toContainText('실제 입장 인원 · 18명')
  await expect(sheet).toContainText('14:00:00–14:25:40')
  await expect(sheet).toContainText('강사명 · 김데모')
  const content = sheet.locator('section').filter({ has: page.getByRole('heading', { name: '수업 내용', exact: true }) })
  await expect(content.locator('p')).toHaveCount(1)
  await expect(content).toContainText('REQUIRED와 REQUIRES_NEW의 트랜잭션 범위를 설명했음.')
  const reactions = sheet.locator('section').filter({ has: page.getByRole('heading', { name: '수강생 반응', exact: true }) })
  await expect(reactions.locator('p')).toHaveCount(1)
  await expect(reactions).toContainText('주문과 결제의 롤백 예시가 가장 많은 응답을 받았음.')
  await expect(sheet).not.toContainText(/%|AI 분석에 실패|음성 인식이 중단/)
  const note = sheet.getByRole('complementary', { name: '기록 참고' })
  await expect(note).toContainText('수업 내용은 음성 기록이 남아 있는 구간을 바탕으로 작성했음.')
  await page.emulateMedia({ media: 'print' })
  await expect(note).toBeVisible()
})
