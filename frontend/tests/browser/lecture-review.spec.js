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

test('완료된 회고에서 답변·질문 원문을 확인하고 선택한 시간대로 이동한다', async ({ page }) => {
  const requests = []
  page.on('request', request => { if (request.url().includes('/api/')) requests.push(request.url()) })
  await open(page)
  const review = page.getByRole('tabpanel', { name: '강연 회고' })
  await expect(review.getByRole('heading', { level: 2 })).toHaveText(['강연 내용 요약', '반복 질문과 강연 보완점', '수업 평가'])
  await expect(review.getByText('질문한 수강생 2명 · 관련 질문 3건')).toBeVisible()
  const answer = review.locator('details').filter({ has: page.locator('summary', { hasText: '답변 발언 보기' }) }).first()
  await expect(answer.locator('summary')).toContainText('14:29 답변 발언 보기')
  await answer.locator('summary').click()
  await expect(answer).toContainText('결제만 롤백됐습니다.')
  await answer.getByRole('button', { name: /해당 시간대 기록 보기/ }).click()
  await expect(page.locator('#report-record-29-STT_SEGMENT-3')).toBeFocused()
  const questions = review.locator('.report-evidence').filter({ has: page.locator('summary', { hasText: '질문 원문 보기' }) })
  await questions.locator('summary').click()
  await expect(questions.locator('.report-original')).toHaveCount(3)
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
  await expect(sheet.getByRole('heading', { level: 3 })).toHaveText(lessonPreview.lessonSheet.sections.map(s => s.title))
  for (const { lines } of lessonPreview.lessonSheet.sections) {
    for (const line of lines) await expect(sheet.getByText(line, { exact: true })).toBeVisible()
  }
  await page.evaluate(() => { window.print = () => { window.printCount = (window.printCount || 0) + 1 } })
  await sheet.getByRole('button', { name: 'PDF로 저장' }).click()
  expect(await page.evaluate(() => window.printCount)).toBe(1)
  await page.getByRole('tab', { name: '강연 회고' }).click()
  await expect(page.getByRole('button', { name: 'PDF로 저장' })).toHaveCount(0)
  await page.emulateMedia({ media: 'print' })
  await expect(page.locator('#report-panel-review')).toBeHidden()
  await expect(page.locator('.review-sheet')).toBeVisible()
  await expect(page.locator('.report-header')).toBeHidden()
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
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.getByRole('tab', { name: /PDF 미리보기/ }).click()
  await expect(page.getByRole('heading', { name: '향후 지도 계획' })).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
})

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
  await expect(review.getByRole('region', { name: '일반 투표' })).toContainText('응답 15/18명 (83.3%)')
  await page.getByRole('tab', { name: /PDF 미리보기/ }).click()
  const sheet = page.getByRole('tabpanel', { name: /PDF 미리보기/ })
  await expect(sheet).toContainText('실제 입장 인원 · 18명')
  await expect(sheet).toContainText('14:00:00–14:25:40')
  await expect(sheet).toContainText('강사명 · 김데모')
  await expect(sheet).toContainText('주문-결제 롤백 8명 (53.3%)')
  await expect(sheet).toContainText('14:11:10 · 지금 설명을 이해하셨나요?')
  await expect(sheet).toContainText('헷갈림 7명 (43.8%)')
})
