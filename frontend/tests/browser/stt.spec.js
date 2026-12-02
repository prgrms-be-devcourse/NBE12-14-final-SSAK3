import { test, expect } from '@playwright/test'
import { confirmRecording, setup } from './stt-fixture.js'
import { readFile } from 'node:fs/promises'

async function connect(page) {
  await page.goto('/dev/stt')
  await page.getByLabel('강연방 ID', { exact: true }).fill('10')
  await page.getByRole('button', { name: '강연방 연결', exact: true }).click()
  await expect(page.getByRole('button', { name: '녹음 시작', exact: true })).toBeEnabled()
}

test('start, interim, final, stop use real UI with server confirmation', async ({ page, context }) => {
  const state = await setup(context)
  const serverTime = '2026-11-18T01:00:00.000Z'
  state.serverTime = () => serverTime
  await page.clock.install({ time: new Date('2026-11-18T00:55:00.000Z') })
  await connect(page)
  await page.getByRole('button', { name: '녹음 시작', exact: true }).click()
  await confirmRecording(page)
  await expect(page.locator('.stt-live')).toHaveText('인식 중')
  await page.evaluate(() => window.testSpeech.emit('트랜잭션은', false))
  await expect(page.locator('.stt-interim')).toContainText('트랜잭션은')
  expect(state.sends).toHaveLength(0)
  // The user changes the wall clock while the same utterance is being recognized.
  await page.clock.setSystemTime(new Date('2026-11-18T03:00:00.000Z'))
  await page.clock.fastForward(1000)
  await page.evaluate(() => window.testSpeech.emit('트랜잭션은 하나의 작업 단위입니다.'))
  await expect.poll(() => state.sends.length).toBe(1)
  expect(state.sends[0].segmentKey).toMatch(/^[0-9a-f-]{36}$/)
  const start = Date.parse(state.sends[0].segmentStartAt)
  const end = Date.parse(state.sends[0].segmentEndAt)
  expect(start).toBeGreaterThanOrEqual(Date.parse(serverTime))
  expect(end - start).toBeGreaterThanOrEqual(1000)
  expect(end).toBeLessThan(Date.parse(serverTime) + 60000)
  await expect(page.locator('.stt-interim')).toHaveCount(0)
  await page.getByRole('button', { name: '녹음 종료', exact: true }).click()
  await expect(page.getByRole('status')).toContainText('녹음이 종료되었습니다')
  expect(state.stopped).toBe(true)
  expect(state.csrfRequests).toBe(1)
  await page.screenshot({ path: 'test-results/stt-desktop.png', fullPage: true })
})

test('IndexedDB survives refresh and retry preserves UUID without automatically opening microphone', async ({ page, context }) => {
  const state = await setup(context)
  state.offline = true
  await connect(page)
  await page.getByRole('button', { name: '녹음 시작', exact: true }).click()
  await confirmRecording(page)
  await expect(page.locator('.stt-live')).toBeVisible()
  await page.evaluate(() => window.testSpeech.emit('복구할 발언'))
  await expect.poll(() => state.sends.length).toBeGreaterThan(0)
  const first = state.sends[0]
  await expect.poll(() => page.evaluate(() => window.dispatchEvent(new Event('beforeunload', { cancelable: true })))).toBe(true)
  state.serverTime = () => '2026-11-25T03:15:00.000Z'
  state.offline = false
  page.on('dialog', dialog => dialog.accept())
  await page.reload()
  await page.getByLabel('강연방 ID', { exact: true }).fill('10')
  await page.getByRole('button', { name: '강연방 연결', exact: true }).click()
  await expect(page.getByRole('button', { name: '녹음 재개', exact: true })).toBeEnabled()
  await expect.poll(() => state.sends.length).toBeGreaterThan(1)
  expect(state.sends[1]).toEqual(first)
  expect(await page.evaluate(() => !!window.testSpeech)).toBe(false)
  await page.getByRole('button', { name: '녹음 재개', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '녹음 전 현장 동의 확인' })
  await expect(dialog.getByRole('checkbox')).not.toBeChecked()
  await expect(dialog.getByRole('button', { name: '확인 후 녹음' })).toBeDisabled()
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  expect(state.keys).toHaveLength(1)
  expect(await page.evaluate(() => !!window.testSpeech)).toBe(false)
})

test('reconnecting from the recorder uploads seven pending finals in batches of five and two, then sends live singles', async ({ page, context }) => {
  const state = await setup(context)
  await connect(page)
  await page.getByRole('button', { name: '녹음 시작', exact: true }).click()
  await confirmRecording(page)
  await expect(page.locator('.stt-live')).toBeVisible()
  state.offline = true
  await page.evaluate(() => {
    for (let i = 1; i <= 7; i++) window.testSpeech.emit(`복구할 발언 ${i}`)
  })
  await expect(page.getByRole('status')).toContainText('연결 문제')
  state.offline = false
  const attemptsBeforeRecovery = state.batches.length
  await page.getByRole('button', { name: '저장 재시도', exact: true }).click()
  await expect(page.getByText('서버 저장 완료', { exact: true })).toBeVisible()
  const recovered = state.batches.slice(attemptsBeforeRecovery)
  expect(recovered.map(body => body.segments.length)).toEqual([5, 2])
  expect(recovered.every(body => body.startKey === state.sends[0].startKey)).toBe(true)
  const items = recovered.flatMap(body => body.segments)
  expect(items.map(item => item.transcript)).toEqual(Array.from({ length: 7 }, (_, i) => `복구할 발언 ${i + 1}`))
  expect(items[0].segmentKey).toBe(state.sends[0].segmentKey)
  expect(items[0].segmentStartAt).toBe(state.sends[0].segmentStartAt)
  expect(new Set(items.map(item => item.segmentKey)).size).toBe(7)
  await page.evaluate(() => window.testSpeech.emit('다음 발언'))
  await expect.poll(() => state.sends.at(-1).transcript).toBe('다음 발언')
})

test('memory-only finals remain downloadable and block unload until the server acknowledges their keys', async ({ page, context }) => {
  await setup(context)
  await page.addInitScript(() => {
    const put = IDBObjectStore.prototype.put
    IDBObjectStore.prototype.put = function (...args) {
      if (window.failSttWrites && this.name === 'recordings') throw new DOMException('Full', 'QuotaExceededError')
      return put.apply(this, args)
    }
  })
  let validAck = false
  let incompleteBatches = 0
  await page.route('**/stt/sessions/7/segments', route => {
    const { segmentKey } = route.request().postDataJSON()
    return route.fulfill({ json: { data: { sttSessionId: 7, segmentId: 8, segmentKey: validAck ? segmentKey : 'other-key' } } })
  })
  await page.route('**/stt/sessions/7/segments/batch', route => {
    const segments = route.request().postDataJSON().segments.map(({ segmentKey }, i) => ({
      sttSessionId: 7, segmentId: i + 8, segmentKey,
    }))
    if (!validAck) {
      segments.pop()
      incompleteBatches++
    }
    return route.fulfill({ json: { data: { segments } } })
  })
  await connect(page)
  await page.getByRole('button', { name: '녹음 시작', exact: true }).click()
  await confirmRecording(page)
  await expect(page.locator('.stt-live')).toBeVisible()
  const canUnload = () => page.evaluate(() => window.dispatchEvent(new Event('beforeunload', { cancelable: true })))
  expect(await canUnload()).toBe(true)
  await page.evaluate(() => {
    window.failSttWrites = true
    window.testSpeech.emit('보관할 발언')
    window.testSpeech.emit('마지막 발언')
  })
  await expect(page.getByText('서버와 브라우저 모두 저장이 확인되지 않은 발언 2건')).toBeVisible()
  await expect(page.getByText('서버 저장 완료', { exact: true })).toHaveCount(0)
  expect(await canUnload()).toBe(false)
  const downloading = page.waitForEvent('download')
  await page.getByRole('button', { name: '미저장 기록 다운로드' }).click()
  const download = await downloading
  const backup = JSON.parse(await readFile(await download.path(), 'utf8'))
  expect(backup.records.filter(item => item.kind === 'segment').map(item => item.body.transcript))
    .toEqual(['보관할 발언', '마지막 발언'])
  expect(await canUnload()).toBe(false)
  await page.getByRole('button', { name: '저장 재시도', exact: true }).click()
  await expect.poll(() => incompleteBatches).toBeGreaterThan(0)
  await expect(page.getByText('서버와 브라우저 모두 저장이 확인되지 않은 발언 2건')).toBeVisible()
  validAck = true
  await page.getByRole('button', { name: '저장 재시도', exact: true }).click()
  await expect(page.getByRole('button', { name: '미저장 기록 다운로드' })).toHaveCount(0)
  await expect(page.getByText('서버 저장 완료', { exact: true })).toBeVisible()
  expect(await canUnload()).toBe(true)
})

test('Web Locks prevent second tab recording and allow acquisition after first tab closes', async ({ page, context }) => {
  await setup(context)
  await connect(page)
  await page.getByRole('button', { name: '녹음 시작', exact: true }).click()
  await confirmRecording(page)
  await expect(page.locator('.stt-live')).toBeVisible()
  const second = await context.newPage()
  await second.goto('/dev/stt')
  await second.getByLabel('강연방 ID', { exact: true }).fill('10')
  await second.getByRole('button', { name: '강연방 연결', exact: true }).click()
  await expect(second.getByRole('status')).toContainText('다른 탭')
  await expect(second.getByRole('button', { name: '녹음 시작', exact: true })).toBeDisabled()
  await page.close({ runBeforeUnload: false })
  await second.getByRole('button', { name: '화면 다시 연결' }).click()
  await expect(second.getByRole('button', { name: '녹음 재개', exact: true })).toBeEnabled()
})

test('mobile layout shows controls without horizontal overflow', async ({ page, context }) => {
  await setup(context)
  await page.setViewportSize({ width: 390, height: 844 })
  await connect(page)
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.screenshot({ path: 'test-results/stt-mobile.png', fullPage: true })
})

test('CSRF token is sent with POST and PATCH and refreshed after 403', async ({ page, context }) => {
  const state = await setup(context)
  await page.goto('/dev/stt')

  const login = await page.evaluate(async () => {
    const { request } = await import('/src/stt/api.js')
    return request('/auth/login', {
      method: 'POST',
      body: {
        email: 'host@example.test',
        password: 'ExamplePassword123!',
      },
    })
  })

  expect(login.authenticated).toBe(true)
  expect(state.csrfRequests).toBe(1)

  const closeGap = () => page.evaluate(async () => {
    const { request } = await import('/src/stt/api.js')
    return request('/rooms/10/stt/sessions/7/gaps/9/close', {
      method: 'PATCH',
      body: { endedAt: '2026-11-18T01:00:12.350Z' },
    })
  })

  await closeGap()

  expect(state.csrfRequests).toBe(1)
  expect(state.csrfWrites.map(item => item.method)).toEqual(['POST', 'PATCH'])
  expect(state.csrfWrites.every(item => item.token === 'test-csrf-token')).toBe(true)

  // 세션이 변경되어 이전 토큰이 더는 유효하지 않은 상황을 모의한다.
  state.csrfToken = 'new-csrf-token'

  const failedStatus = await page.evaluate(async () => {
    const { request } = await import('/src/stt/api.js')

    try {
      await request('/rooms/10/stt/sessions/7/gaps/9/close', {
        method: 'PATCH',
        body: { endedAt: '2026-11-18T01:00:12.350Z' },
      })
      return null
    } catch (error) {
      return error.status
    }
  })

  expect(failedStatus).toBe(403)

  // 403 이후 다음 요청에서는 토큰을 다시 발급받는다.
  await closeGap()

  expect(state.csrfRequests).toBe(2)
  expect(state.csrfWrites.map(item => item.method)).toEqual(['POST', 'PATCH', 'PATCH'])
  expect(state.csrfWrites.at(-1).token).toBe('new-csrf-token')
})
