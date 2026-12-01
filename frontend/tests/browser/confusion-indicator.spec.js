import { expect, test } from '@playwright/test'
import { roomId, setupUnderstanding } from './understanding-fixture.js'

const path = `/rooms/${roomId}/confusion-signals`
const topic = `/topic${path}`
const roomUrl = `/host/rooms/${roomId}`

function push(room, count, revision, thresholdReached = false) {
  room.push[topic]({
    type: 'CONFUSION_SIGNALS_UPDATED', data: { roomId, count, revision }, thresholdReached,
  })
}

test('첫 신호부터 집계하고 세 명에 도달할 때만 잠시 강조한다', async ({ page, context }) => {
  const room = await setupUnderstanding(page, context)
  await page.route(`**/api/v1${path}`, route =>
    route.fulfill({ json: { data: { roomId, count: 0, revision: 0 } } }))
  await page.goto(roomUrl)
  const indicator = page.getByRole('banner').getByRole('status')
  await expect(indicator).toContainText('헷갈려요 0명')
  await expect.poll(() => room.subscribed.has(topic)).toBe(true)
  push(room, 1, 1)
  await expect(indicator).toContainText('헷갈려요 1명')
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  push(room, 3, 3)
  await expect(indicator).toHaveClass(/is-highlighted/)
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  // 지난 신호가 만료된 직후 새 청중이 누르면 화면 숫자는 3명이지만 다시 기준에 도달한다.
  push(room, 3, 4, true)
  await expect(indicator).toHaveClass(/is-highlighted/)
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  push(room, 4, 5)
  await expect(indicator).toContainText('헷갈려요 4명')
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  push(room, 3, 6)
  await expect(indicator).toContainText('헷갈려요 3명')
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  push(room, 0, 7)
  await expect(indicator).toContainText('헷갈려요 0명')
  push(room, 3, 8)
  await expect(indicator).toHaveClass(/is-highlighted/)
})

test('늦은 초기 조회는 새 이벤트를 덮어쓰지 않고 재접속 때 서버 집계를 복구한다', async ({ page, context }) => {
  const room = await setupUnderstanding(page, context)
  let finishInitial
  let reconnect = false
  await page.route(`**/api/v1${path}`, async route => {
    const data = reconnect ? { roomId, count: 3, revision: 0 } : { roomId, count: 0, revision: 1 }
    if (!reconnect) await new Promise(resolve => { finishInitial = resolve })
    await route.fulfill({ json: { data } })
  })
  await page.setViewportSize({ width: 320, height: 568 })
  await page.goto(roomUrl)
  const indicator = page.getByRole('banner').getByRole('status')
  await expect.poll(() => room.subscribed.has(topic) && !!finishInitial).toBe(true)
  push(room, 1, 2)
  await expect(indicator).toContainText('헷갈려요 1명')
  const initialResponse = page.waitForResponse(response => response.url().endsWith(path))
  finishInitial()
  await initialResponse
  await expect(indicator).toContainText('헷갈려요 1명')
  await context.setOffline(true)
  await expect(indicator).toContainText('연결 확인 중')
  reconnect = true
  await context.setOffline(false)
  await expect(indicator).toContainText('헷갈려요 3명', { timeout: 15000 })
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight))
  await expect(indicator).toBeInViewport({ ratio: 1 })
})

test('처음 도착한 3명 도달 이벤트는 뒤따르는 4명 조회와 중복 강조하지 않는다', async ({ page, context }) => {
  const room = await setupUnderstanding(page, context)
  let finish
  await page.route(`**/api/v1${path}`, async route => {
    await new Promise(resolve => { finish = resolve })
    await route.fulfill({ json: { data: { roomId, count: 4, revision: 4 } } })
  })
  await page.goto(roomUrl)
  await expect.poll(() => room.subscribed.has(topic) && !!finish).toBe(true)
  const indicator = page.getByRole('banner').getByRole('status')
  push(room, 3, 3, true)
  await expect(indicator).toContainText('헷갈려요 3명')
  await expect(indicator).toHaveClass(/is-highlighted/)
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  finish()
  await expect(indicator).toContainText('헷갈려요 4명')
  await expect(indicator).not.toHaveClass(/is-highlighted/)
})

test('4명 조회 뒤에 도착한 3명 도달 이벤트는 숫자를 되돌리지 않고 한 번만 강조한다', async ({ page, context }) => {
  const room = await setupUnderstanding(page, context)
  await page.route(`**/api/v1${path}`, route =>
    route.fulfill({ json: { data: { roomId, count: 4, revision: 4 } } }))
  await page.goto(roomUrl)
  const indicator = page.getByRole('banner').getByRole('status')
  await expect(indicator).toContainText('헷갈려요 4명')
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  await expect.poll(() => room.subscribed.has(topic)).toBe(true)
  push(room, 3, 3, true)
  await expect(indicator).toHaveClass(/is-highlighted/)
  await expect(indicator).toContainText('헷갈려요 4명')
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  push(room, 3, 3, true)
  push(room, 5, 5)
  await expect(indicator).toContainText('헷갈려요 5명')
  await expect(indicator).not.toHaveClass(/is-highlighted/)
  push(room, 2, 10)
  await expect(indicator).toContainText('헷갈려요 2명')
  push(room, 3, 8, true)
  push(room, 1, 11)
  await expect(indicator).toContainText('헷갈려요 1명')
  await expect(indicator).not.toHaveClass(/is-highlighted/)
})

test('방송을 놓치고 조회도 실패하면 지난 집계를 숨기고 새 이벤트로 복구한다', async ({ page, context }) => {
  const room = await setupUnderstanding(page, context)
  let respond = route => route.fulfill({ json: { data: { roomId, count: 2, revision: 1 } } })
  await page.route(`**/api/v1${path}`, route => respond(route))
  await page.goto(roomUrl)
  const indicator = page.getByRole('banner').getByRole('status')
  await expect(indicator).toContainText('헷갈려요 2명')
  await expect.poll(() => room.subscribed.has(topic)).toBe(true)

  const refresh = () => page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
  const fail = route => route.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } })
  respond = fail
  await refresh()
  await expect(indicator).toContainText('확인 불가')

  let finish
  respond = async route => {
    await new Promise(resolve => { finish = resolve })
    await fail(route)
  }
  await refresh()
  await expect.poll(() => !!finish).toBe(true)
  push(room, 1, 3)
  await expect(indicator).toContainText('헷갈려요 1명')
  const lateResponse = page.waitForResponse(response => response.url().endsWith(path))
  finish()
  await lateResponse
  await expect(indicator).toContainText('헷갈려요 1명')
})
