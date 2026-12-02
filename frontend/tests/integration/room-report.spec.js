import { randomUUID } from 'node:crypto'
import { setTimeout as delay } from 'node:timers/promises'
import { devices, expect, test } from '@playwright/test'
import { createRoom } from './helpers.js'

async function createAndStart(page, title) {
  await createRoom(page, title)
  const roomPath = new URL(page.url()).pathname
  await page.getByRole('button', { name: '강연 시작', exact: true }).click()
  await expect(page.getByRole('button', { name: '강연 종료', exact: true })).toBeVisible()
  return roomPath
}

async function recordSpeech(api, roomId, transcript) {
  const csrf = await api.get('/api/v1/auth/csrf')
  expect(csrf.ok()).toBe(true)
  const { headerName, token } = (await csrf.json()).data
  const headers = { [headerName]: token }
  const startKey = randomUUID()
  const base = `/api/v1/rooms/${roomId}/stt/sessions`
  const started = await api.post(base, { headers, data: { startKey, recordingNoticeVersion: '2026-12-02' } })
  expect(started.status()).toBe(201)
  const { sttSessionId, serverTime } = (await started.json()).data
  const saved = await api.post(`${base}/${sttSessionId}/segments`, {
    headers, data: { startKey, segmentKey: randomUUID(), transcript, segmentStartAt: serverTime, segmentEndAt: serverTime },
  })
  expect(saved.status()).toBe(201)
  const stopped = await api.post(`${base}/${sttSessionId}/stop`, { headers, data: { reason: 'MANUAL_STOP' } })
  expect(stopped.ok()).toBe(true)
}

for (const [kind, options, transcript] of [
  ['PC', { viewport: { width: 1280, height: 900 } }, null],
  ['모바일', devices['Pixel 7'], '수수료 계산에는 실제로 사용한 가스의 양이 반영됩니다.'],
]) {
  test(`${kind}에서 종료한 강연의 자동 생성 보고서를 열고 새로고침한 뒤 강연방으로 돌아간다`, async ({ browser, baseURL }) => {
    test.setTimeout(60_000)
    const context = await browser.newContext({ ...options, baseURL })
    try {
      const page = await context.newPage()
      const title = `${kind} 보고서 통합 확인`
      const roomPath = await createAndStart(page, title)
      const id = roomPath.split('/').pop()
      const reportApi = `/api/v1/rooms/${id}/reports`
      const reportRequests = []
      page.on('request', request => {
        const path = new URL(request.url()).pathname
        if (path === reportApi || path === reportApi + '/status') {
          reportRequests.push(`${request.method()} ${path}`)
        }
      })
      if (transcript) {
        await recordSpeech(context.request, id, transcript)
        // 발언이 끝나고 2초 뒤 강연을 종료하는 시나리오로 두 시각을 구분한다.
        await delay(2_000)
      }
      await page.getByRole('button', { name: '강연 종료', exact: true }).click()
      await page.getByRole('dialog').getByRole('button', { name: '강연 종료', exact: true }).click()
      const open = page.getByRole('link', { name: '회고 보고서 보기', exact: true })
      await expect(open).toBeVisible({ timeout: 35_000 })
      await expect(page).toHaveURL(roomPath)
      expect(reportRequests.length).toBeGreaterThan(0)
      expect(reportRequests.every(entry => entry === `GET ${reportApi}/status`)).toBe(true)

      await open.click()
      const reportPath = roomPath + '/report'
      await expect(page).toHaveURL(reportPath)
      const heading = page.getByRole('heading', { name: title, exact: true })
      await expect(heading).toBeVisible()
      const review = page.getByRole('tabpanel', { name: '강연 회고' })
      await expect(review.getByRole('heading', { name: '강연 내용 요약' })).toBeVisible()
      const transcriptSection = review.getByRole('region', { name: '강연 전사 기록' })
      await expect(transcriptSection).toBeVisible()
      await expect(review.getByText('후속 답변 후보', { exact: true })).toHaveCount(0)
      await expect(review.getByText('시간대별 상세 기록', { exact: true })).toHaveCount(0)
      if (transcript) {
        await expect(transcriptSection.getByText(transcript, { exact: true })).toBeVisible()
        await review.locator('summary').filter({ hasText: '강연자 발언 보기' }).first().click()
        await expect(review.locator('.report-evidence[open] .report-original').first()).toHaveText(transcript)
      } else {
        await review.locator('.report-global-limit summary').click()
        await expect(review.getByText('수집된 기록이 없어 요약할 수 없습니다.', { exact: true })).toBeVisible()
        await expect(review.getByText('강연 시간대에서 확인할 강연자 발언이 없습니다.', { exact: true })).toBeVisible()
      }
      await page.getByRole('tab', { name: /수업 보고서/ }).click()
      const sheet = page.getByRole('tabpanel', { name: /수업 보고서/ })
      await expect(sheet.getByRole('heading', { level: 3 })).toHaveText([
        '기본 정보', '수업 내용', '수강생 반응', '수업 평가', '향후 지도 계획',
      ])
      await expect(sheet.getByRole('button', { name: 'PDF로 저장' })).toBeVisible()
      expect(reportRequests).toContain(`GET ${reportApi}`)
      await page.reload()
      await expect(heading).toBeVisible()
      const back = page.getByRole('link', { name: '강연방으로 돌아가기' })
      await expect(back).toHaveAttribute('href', roomPath)
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(options.viewport.width)
      await back.click()
      await expect(page).toHaveURL(roomPath)
      await expect(open).toBeVisible()

      if (options.isMobile) await page.getByRole('button', { name: '메뉴 열기' }).click()
      await page.getByRole('button', { name: '내 강연 기록', exact: true }).click()
      const historyPath = '/host/rooms/history'
      await expect(page).toHaveURL(historyPath)
      await expect(page.getByText(title, { exact: true })).toBeVisible()
      const record = page.getByRole('link', { name: '강연 기록 열기' })
      await expect(record).toHaveAttribute('href', roomPath)
      await expect(open).toHaveAttribute('href', reportPath)
      await open.click()
      await expect(heading).toBeVisible()
      await page.goBack()
      await expect(page).toHaveURL(historyPath)
      await record.click()
      await expect(page).toHaveURL(roomPath)
      expect(reportRequests).not.toContain(`POST ${reportApi}`)
    } finally {
      await context.close()
    }
  })
}
