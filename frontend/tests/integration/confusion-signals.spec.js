import { expect, test } from '@playwright/test'
import { createRoom } from './helpers.js'

test('라운드 응답과 별개로 다섯 청중의 동시 신호를 집계하고 두 탭의 중복을 제외한다', async ({ page: host, browser }) => {
  test.setTimeout(150_000)
  const room = await createRoom(host, '청중의 헷갈림 신호')
  const indicator = host.getByRole('status').filter({ hasText: '최근 1분' })
  const signal = page => page.getByRole('button', { name: '헷갈려요', exact: true })
  const audience = []
  try {
    await host.getByRole('button', { name: '강연 시작', exact: true }).click()
    await expect(indicator).toContainText('헷갈려요 0명')
    for (const nickname of ['하나', '둘', '셋', '넷', '다섯']) {
      const guestContext = await browser.newContext({ viewport: { width: 390, height: 844 } })
      const guest = await guestContext.newPage()
      audience.push(guest)
      await guest.goto(room.invitation)
      await guest.getByLabel('닉네임').fill(nickname)
      await guest.getByRole('checkbox', { name: /음성 전사와 전사문 저장에 동의/ }).check()
      await guest.getByRole('button', { name: '입장', exact: true }).click()
      await expect(signal(guest)).toBeEnabled()
    }

    const secondTab = await audience[1].context().newPage()
    await secondTab.goto(room.invitation)
    await expect(signal(secondTab)).toBeEnabled()

    await host.getByRole('navigation', { name: '강연 진행 도구' })
      .getByRole('button', { name: '이해도 체크', exact: true }).click()
    const dialog = host.getByRole('dialog', { name: '이해도 체크', exact: true })
    await dialog.getByRole('button', { name: '이해도 체크 시작' }).click()
    const answer = audience[0].getByRole('button', { name: '헷갈림', exact: true })
    await answer.click()
    await expect(answer).toHaveAttribute('aria-pressed', 'true')
    await dialog.getByRole('button', { name: '닫기', exact: true }).click()
    const countsPath = `/api/v1/rooms/${room.roomId}/confusion-signals`
    const beforeSignals = await host.request.get(countsPath)
    expect((await beforeSignals.json()).data.count).toBe(0)
    await expect(indicator).toContainText('헷갈려요 0명')

    await Promise.all([...audience, secondTab].map(guest => signal(guest).click()))
    await expect(indicator).toContainText('헷갈려요 5명')
    await expect(signal(secondTab)).toBeDisabled()
    await expect(answer).toHaveAttribute('aria-pressed', 'true')
    await expect(indicator).toHaveClass(/is-highlighted/)
    await host.reload()
    await expect(indicator).toContainText('헷갈려요 5명')
    await expect(indicator).not.toHaveClass(/is-highlighted/)
    await expect(indicator).toContainText('헷갈려요 0명', { timeout: 70_000 })
    await expect(signal(audience[0])).toBeEnabled()
    // 서버는 실제로 접수하고, 첫 POST의 응답만 브라우저에 도달하지 않는다.
    let firstExpiry
    await audience[0].route(`**${countsPath}/me`, async route => {
      if (route.request().method() !== 'POST' || firstExpiry) return route.continue()
      const response = await route.fetch()
      expect(response.ok()).toBe(true)
      firstExpiry = (await response.json()).data.expiresAt
      await route.abort()
    })
    await signal(audience[0]).click()
    await expect(audience[0].getByText('전송을 확인하지 못했어요. 다시 눌러 주세요.')).toBeVisible()
    await expect(indicator).toContainText('헷갈려요 1명')
    const [retried] = await Promise.all([
      audience[0].waitForResponse(response => response.url().endsWith(`${countsPath}/me`) &&
        response.request().method() === 'POST'),
      signal(audience[0]).click(),
    ])
    expect(retried.ok()).toBe(true)
    expect((await retried.json()).data.expiresAt).toBe(firstExpiry)
    await expect(signal(audience[0])).toBeDisabled()
    const afterRetry = await host.request.get(countsPath)
    expect((await afterRetry.json()).data.count).toBe(1)
    await host.getByRole('button', { name: '강연 종료', exact: true }).click()
    await host.getByRole('dialog').getByRole('button', { name: '강연 종료', exact: true }).click()
    await expect(indicator).toHaveCount(0)
    await expect(audience[0]).toHaveURL(/\/participation-ended\/ended$/)
  } finally {
    await Promise.all(audience.map(guest => guest.context().close()))
  }
})
