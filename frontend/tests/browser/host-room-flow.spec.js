import { confirmRecording } from './stt-fixture.js'
import { test, expect } from '@playwright/test'
import { setupHostRoom as setup } from './host-room-fixture.js'

const roomUrl = '/host/rooms/10'
const button = (page, name) => page.getByRole('button', { name, exact: true })
const ended = page => page.getByText('종료된 강연입니다. 새로운 참여는 불가능합니다.')
const recordingPanel = page => page.getByRole('region', { name: '강연 발언 기록' })

async function openRecording(page) {
  await page.getByRole('navigation', { name: '강연 진행 도구' })
      .getByRole('button', { name: /^발언 기록/ }).click()
  await expect(recordingPanel(page)).toBeVisible()
}

async function closeRecording(page) {
  await page.getByRole('dialog', { name: '발언 기록', exact: true })
      .getByRole('button', { name: '닫기', exact: true }).click()
  await expect(recordingPanel(page)).toBeHidden()
}

async function record(page) {
  await button(page, '녹음 시작').click()
  await confirmRecording(page)
  await expect(button(page, '녹음 중지')).toBeEnabled()
  await expect(page.locator('.rl-record-status')).toHaveText('녹음 중')
}

async function confirmEnd(page) {
  await button(page, '강연 종료').click()
  await button(page.getByRole('dialog'), '강연 종료').click()
}

test('현장 동의 확인을 취소하면 마이크와 서버 세션이 시작되지 않고 다음 확인도 선택 해제 상태다', async ({ page, context }) => {
  const { recording } = await setup(context)
  await page.goto(roomUrl)
  await button(page, '녹음 시작').click()
  const dialog = page.getByRole('dialog', { name: '녹음 전 현장 동의 확인' })
  await expect(dialog.getByRole('checkbox')).not.toBeChecked()
  await expect(button(dialog, '확인 후 녹음')).toBeDisabled()
  await dialog.getByText('음성 전사·저장 안내', { exact: true }).click()
  await expect(dialog.getByText(/브라우저에 따라 음성 인식 제공자/)).toBeVisible()
  await dialog.getByRole('checkbox').check()
  await button(dialog, '취소').click()
  expect(recording.keys).toEqual([])
  expect(await page.evaluate(() => !!window.testSpeech)).toBe(false)
  await button(page, '녹음 시작').click()
  await expect(dialog.getByRole('checkbox')).not.toBeChecked()
  await confirmRecording(page)
  await expect(button(page, '녹음 중지')).toBeEnabled()
  expect(recording.keys).toHaveLength(1)
})

test('모바일에서 채팅을 접었다 열어도 녹음과 입력이 유지되고 PC에서는 두 패널을 나란히 표시한다', async ({ page, context }) => {
  const { room, recording } = await setup(context)
  room.messages = Array.from({ length: 24 }, (_, index) => ({
    messageId: index + 1, sender: { type: 'PARTICIPANT', id: 3, name: '수강생' },
    content: `질문 ${index + 1}`, receivedAt: '2026-11-19T01:10:00Z',
  }))
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto(roomUrl)

  const ai = page.getByRole('heading', { name: 'AI 질문·의견 분석' })
  const chat = page.getByRole('region', { name: '강연 채팅' })
  const toggle = page.locator('.rl-chat-toggle')

  await expect(toggle).toHaveAttribute('aria-expanded', 'true')
  await expect(ai).toBeVisible()
  await expect(chat).toBeVisible()
  await record(page)

  const message = chat.getByRole('textbox', { name: '메시지', exact: true })
  await message.fill('작성 중인 질문')
  const log = chat.getByRole('log')
  await expect(log.getByText('질문 24', { exact: true })).toBeVisible()
  await expect.poll(() => log.evaluate(el => el.scrollHeight - el.clientHeight - el.scrollTop)).toBeLessThan(10)

  // scroll 이벤트가 전달되기 전에 채팅을 숨긴다.
  await log.evaluate(el => {
    el.scrollTop = 120
    document.querySelector('.rl-chat-toggle').click()
  })

  await expect(ai).toBeVisible()
  await expect(chat).toBeHidden()
  await expect(toggle).toHaveAttribute('aria-expanded', 'false')
  await expect(button(page, '녹음 중지')).toBeVisible()

  await toggle.press('Enter')

  // 다시 보인 채팅의 ResizeObserver까지 실행된 뒤 읽던 위치를 확인한다.
  const restored = await log.evaluate(el => new Promise(resolve => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve(el.scrollTop)))
  }))
  expect(restored).toBe(120)
  await expect(toggle).toBeFocused()

  await toggle.press('Enter')
  await expect(chat).toBeHidden()
  await expect(ai).toBeVisible()

  room.messages.push({ ...room.messages.at(-1), messageId: 25, content: '새로 도착한 질문' })
  await page.evaluate(() => window.dispatchEvent(new Event('online')))
  await expect(page.locator('#rl-chat-area').getByText('새로 도착한 질문')).toHaveCount(1)

  await toggle.press('Enter')
  await expect(chat).toBeVisible()
  await expect(toggle).toHaveAttribute('aria-expanded', 'true')
  await expect(chat.getByRole('button', { name: '새 메시지 1개 ↓' })).toBeVisible()
  await expect(toggle).toBeFocused()
  await expect(message).toHaveValue('작성 중인 질문')
  await expect.poll(() => log.evaluate(el => el.scrollTop)).toBe(120)

  await page.evaluate(() => window.testSpeech.emit('채팅을 접어도 저장되는 발언'))
  await expect.poll(() => recording.sends.map(s => s.transcript)).toContain('채팅을 접어도 저장되는 발언')
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)

  await page.setViewportSize({ width: 1280, height: 900 })
  await expect(ai).toBeVisible()
  await expect(chat).toBeVisible()
  await expect(message).toHaveValue('작성 중인 질문')

  const analysisBounds = await page.locator('.rl-main').boundingBox()
  const chatBounds = await page.locator('#rl-chat-area').boundingBox()
  expect(Math.abs(analysisBounds.y - chatBounds.y)).toBeLessThan(2)
  expect(analysisBounds.x + analysisBounds.width).toBeLessThan(chatBounds.x)
})

test('lost start response reads room before retry; confirmed LIVE never restarts or opens mic', async ({ page, context }) => {
  const { room, recording } = await setup(context, 'READY')
  await page.goto(roomUrl)
  await expect(button(page, '강연 시작')).toBeEnabled()
  room.start = 'lost-before'
  room.failDetail = true
  await button(page, '강연 시작').click()
  await expect(button(page, '상태 다시 확인')).toBeVisible()
  await expect(button(page, '강연 시작 다시 시도')).toHaveCount(0)
  room.failDetail = false
  await button(page, '상태 다시 확인').click()
  await expect(button(page, '강연 시작 다시 시도')).toBeEnabled()
  room.start = 'lost-after'
  await button(page, '강연 시작 다시 시도').click()
  await expect(button(page, '녹음 시작')).toBeEnabled()
  await expect(page.getByRole('heading', { name: 'AI 질문·의견 분석' })).toBeVisible()
  expect(room.events.filter(e => e === 'POST /start')).toHaveLength(2)
  expect(recording.keys).toHaveLength(0)
  await expect(page).toHaveURL(/\/host\/rooms\/10$/)
})

test('dialog keeps recording; final emitted on microphone stop is saved before STT and room end', async ({ page, context }) => {
  const { room, recording } = await setup(context)
  await page.goto(roomUrl)
  await record(page)
  await button(page, '강연 종료').click()
  await page.evaluate(() => window.testSpeech.emit('확인 중에도 기록합니다.'))
  await expect.poll(() => recording.sends.length).toBe(1)
  await button(page, '계속 진행').click()
  await expect(page.locator('.rl-record-status')).toHaveText('녹음 중')
  await page.evaluate(() => {
    const speech = window.testSpeech
    const stop = speech.stop.bind(speech)
    speech.stop = () => { speech.emit('마지막으로 확정된 발언입니다.'); stop() }
  })
  await confirmEnd(page)
  await expect(ended(page)).toBeVisible()
  expect(recording.sends.map(s => s.transcript)).toEqual(['확인 중에도 기록합니다.', '마지막으로 확정된 발언입니다.'])
  expect(room.events.filter(e => e.startsWith('POST') && !e.endsWith('/sessions') && !e.endsWith('/sessions/lookup'))).toEqual([
    'POST /stt/sessions/7/segments', 'POST /stt/sessions/7/segments', 'POST /stt/sessions/7/stop', 'POST /end',
  ])
})

for (const intent of ['녹음 중지', '강연 종료']) {
  test(intent + ' 저장 실패 후 같은 발언을 재전송하고 선택한 범위만 종료', async ({ page, context }) => {
    const { room, recording } = await setup(context)
    await page.clock.install()
    await page.goto(roomUrl)
    await record(page)
    recording.offline = true
    await page.evaluate(() => window.testSpeech.emit('저장할 마지막 발언'))
    await expect.poll(() => recording.sends.length).toBeGreaterThan(0)

    if (intent === '강연 종료') {
      await confirmEnd(page)
      await expect(button(page, '재시도 후 강연 종료')).toBeEnabled()
    } else {
      await button(page, intent).click()
    }

    // 저장 상태는 발언 기록 모달에서 확인한다.
    await openRecording(page)

    // Keep the API offline through the automatic attempts. Only the manual retry can succeed.
    await expect.poll(async () => {
      await page.clock.fastForward(17000)
      return recordingPanel(page).getByText('저장 재시도 필요', { exact: true }).isVisible()
    }, { timeout: 12000, intervals: [100, 200] }).toBe(true)

    expect(room.status).toBe('LIVE')
    expect(recording.stopped).toBe(false)

    recording.offline = false

    if (intent === '강연 종료') {
      await closeRecording(page)
      const retry = button(page, '재시도 후 강연 종료')
      await expect(retry).toBeEnabled()
      await retry.click()
    } else {
      const retry = button(recordingPanel(page), '저장 재시도')
      await expect(retry).toBeEnabled()
      await retry.click()
    }

    await expect.poll(() => recording.stopped).toBe(true)
    expect(new Set(recording.sends.map(s => s.segmentKey)).size).toBe(1)

    if (intent === '강연 종료') await expect(ended(page)).toBeVisible()
    else {
      await expect(page.getByText('녹음이 종료되었습니다.')).toBeVisible()
      expect(room.events).not.toContain('POST /end')
    }
  })
}

test('reload recovers pending speech without closing LIVE until host continues', async ({ page, context }) => {
  const { room, recording } = await setup(context)
  await page.goto(roomUrl)
  await record(page)
  recording.offline = true
  await page.evaluate(() => window.testSpeech.emit('다시 연결 후 복구할 발언'))
  await expect.poll(() => recording.sends.length).toBeGreaterThan(0)
  await confirmEnd(page)
  await expect(button(page, '재시도 후 강연 종료')).toBeEnabled()
  const pending = recording.sends[0]
  page.on('dialog', dialog => dialog.accept())
  recording.offline = false
  await page.reload()
  await expect(button(page, '강연 종료 계속하기')).toBeEnabled()
  await expect.poll(() => recording.stopped).toBe(true)
  expect(room.events).not.toContain('POST /end')
  expect(recording.sends.at(-1)).toEqual(pending)
  expect(await page.evaluate(() => !!window.testSpeech)).toBe(false)
  await button(page, '강연 종료 계속하기').click()
  await expect(ended(page)).toBeVisible()
  expect(room.events.filter(e => e === 'POST /stt/sessions/7/stop')).toHaveLength(1)
})

test('uncertain end checks status; only room end is retried and committed response loss is recovered', async ({ page, context }) => {
  const { room } = await setup(context)
  await page.goto(roomUrl)
  await record(page)
  room.end = 'lost-before'
  room.failDetail = true
  await confirmEnd(page)
  await expect(button(page, '상태 다시 확인')).toBeVisible()
  room.failDetail = false
  await button(page, '상태 다시 확인').click()
  await expect(button(page, '강연 종료 다시 시도')).toBeVisible()
  room.end = 'lost-after'
  await button(page, '강연 종료 다시 시도').click()
  await expect(ended(page)).toBeVisible()
  expect(room.events.filter(e => e === 'POST /end')).toHaveLength(2)
  expect(room.events.filter(e => e === 'POST /stt/sessions/7/stop')).toHaveLength(1)
})

test('unused microphone stays off and an unsupported recording browser can close an empty room', async ({ page, context }) => {
  const { room } = await setup(context)
  await page.addInitScript(() => Object.defineProperty(navigator, 'locks', { value: undefined }))
  await page.goto(roomUrl)
  await expect(button(page, '녹음 시작')).toBeDisabled()
  await confirmEnd(page)
  await expect(ended(page)).toBeVisible()
  expect(room.events.filter(e => e.startsWith('POST'))).toEqual(['POST /end'])
})

test('mobile and desktop LIVE show recording status and AI while recent speech stays folded', async ({ page, context }, testInfo) => {
  await setup(context)
  await page.goto(roomUrl)
  await record(page)
  await page.evaluate(() => window.testSpeech.emit('어떤 설명을 더 듣고 싶으신가요?'))
  const transcript = page.getByText('어떤 설명을 더 듣고 싶으신가요?')

  for (const [width, height] of [[1440, 1000], [390, 844]]) {
    await page.setViewportSize({ width, height })
    await expect(transcript).toBeHidden()
    await expect(page.getByRole('heading', { name: 'AI 질문·의견 분석' })).toBeVisible()
    await expect(button(page, '녹음 중지')).toBeEnabled()
    await expect(page.locator('.rl-record-status')).toHaveText('녹음 중')
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
    await page.screenshot({ path: testInfo.outputPath('room-live-' + width + '.png'), fullPage: true })

    await openRecording(page)
    await expect(recordingPanel(page).getByText('서버 저장 완료', { exact: true })).toBeVisible()
    await expect(transcript).toBeHidden()
    await recordingPanel(page).getByText('최근 발언 보기', { exact: true }).click()
    await expect(transcript).toBeVisible()
    await recordingPanel(page).getByText('최근 발언 보기', { exact: true }).click()
    await expect(transcript).toBeHidden()
    await closeRecording(page)
  }
})

test('ended reload shows room-scoped chronological records on demand and keeps AI available', async ({ page, context }) => {
  const { room } = await setup(context, 'ENDED')
  await page.addInitScript(() => sessionStorage.setItem('react:host-end:1:10', 'end'))
  const at = min => '2026-11-19T01:' + min + ':00Z'
  room.records = { roomId: 10, segments: [
      { segmentId: 2, sessionId: 8, segmentStartAt: at('12'), transcript: '두 번째 세션' },
      { segmentId: 1, sessionId: 7, segmentStartAt: at('03'), transcript: '첫 발언' },
    ], gaps: [{ gapId: 1, sessionId: 7, startedAt: at('05'), endedAt: at('06'), reason: 'ERROR' }] }
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto(roomUrl)
  await expect(page.getByRole('heading', { name: '강연 수치 요약', exact: true })).toBeVisible()
  await expect(button(page, '녹음 시작')).toHaveCount(0)
  await expect(page.getByLabel('참여 링크')).toHaveCount(0)
  const rows = page.getByRole('list', { name: '강연 전사 기록' }).locator(':scope > li')
  await expect(rows).toHaveText([/03:00 · 10:03:00.*첫 발언/, /음성 인식 누락 · 05:00 ~ 06:00 · 음성 인식 중단/,
    /12:00 · 10:12:00.*두 번째 세션/])
  await button(page, '저장된 발언 접기').click()
  await button(page, '저장된 발언 보기').click()
  expect(room.events.filter(e => e === 'GET /stt/segments')).toHaveLength(1)
  expect(room.events).not.toContain('POST /end')
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
})

async function selectHostMenu(page, name) {
  if (page.viewportSize().width <= 760) await button(page, '메뉴 열기').click()
  await button(page, name).click()
}

async function emitFinalWhileStopping(page, transcript) {
  await page.evaluate(text => {
    const speech = window.testSpeech
    const stop = speech.stop.bind(speech)
    speech.stop = () => setTimeout(() => { speech.emit(text); stop() }, 0)
  }, transcript)
}

// Simulate a quota error only for snapshots containing a pending final.
async function rejectPendingWrites(page) {
  await page.evaluate(() => {
    window.rejectSttWrites = true
    const put = IDBObjectStore.prototype.put
    IDBObjectStore.prototype.put = function (snapshot, key) {
      if (this.name === 'recordings' && window.rejectSttWrites && snapshot.queue.some(item => item.kind === 'segment')) {
        throw new DOMException('Storage quota exceeded', 'QuotaExceededError')
      }
      return put.call(this, snapshot, key)
    }
  })
}

async function pendingTranscripts(page) {
  return page.evaluate(async () => {
    const db = await new Promise((resolve, reject) => {
      const request = indexedDB.open('react-stt')
      request.onsuccess = () => resolve(request.result)
      request.onerror = () => reject(request.error)
    })
    try {
      const snapshot = await new Promise((resolve, reject) => {
        const request = db.transaction('recordings').objectStore('recordings').get('1:10')
        request.onsuccess = () => resolve(request.result)
        request.onerror = () => reject(request.error)
      })
      return snapshot.queue.filter(item => item.kind === 'segment').map(item => item.body.transcript)
    } finally { db.close() }
  })
}

for (const [width, height, destination] of [[1440, 1000, '홈'], [390, 844, '새 강연방']]) {
  test(width + 'px 초대·이동 확인 중에도 녹음하고 마지막 발언을 로컬에 남긴 뒤 선택한 메뉴로 이동', async ({ page, context }) => {
    const { room, recording } = await setup(context)
    await page.setViewportSize({ width, height })
    await page.goto(roomUrl)
    await record(page)

    await selectHostMenu(page, '청중 초대')
    await expect(page.getByRole('dialog', { name: '청중 초대' })).toBeVisible()
    await page.evaluate(() => window.testSpeech.emit('초대 메뉴에서도 들리는 발언'))
    await expect.poll(() => recording.sends.map(s => s.transcript)).toContain('초대 메뉴에서도 들리는 발언')
    await button(page, '청중 초대 닫기').click()

    await selectHostMenu(page, destination)
    const confirm = page.getByRole('dialog', { name: '녹음 중인 강연에서 나갈까요?' })
    await expect(confirm).toBeVisible()
    await page.evaluate(() => window.testSpeech.emit('이동 확인 중에도 들리는 발언'))
    await expect.poll(() => recording.sends.map(s => s.transcript)).toContain('이동 확인 중에도 들리는 발언')
    await button(confirm, '계속 녹음하기').click()
    await expect(page.locator('.rl-record-status')).toHaveText('녹음 중')

    const last = '이동 직전에 늦게 확정된 발언'
    recording.offline = true
    await emitFinalWhileStopping(page, last)
    await selectHostMenu(page, destination)
    await button(confirm, '이동하기').click()

    await expect(page).toHaveURL(destination === '홈' ? '/host/rooms' : '/host/rooms/new')
    const focusTarget = destination === '홈' ? page.getByRole('region', { name: '진행 중인 내 강연' }) : page.getByLabel(/강연 제목/)
    await expect(focusTarget).toBeFocused()

    expect(await page.evaluate(() => !!window.testSpeech)).toBe(true) // Same document after navigation.
    expect(await pendingTranscripts(page)).toContain(last)
    expect(recording.stopped).toBe(false)
    expect(room.events).not.toContain('POST /end')
  })
}

test('서버 저장을 기다리다가 머무르면 늦은 성공 이후에도 방에 머물고 수동으로 녹음을 재개', async ({ page, context }) => {
  const { room, recording } = await setup(context)
  let allowResponse
  const gate = new Promise(resolve => { allowResponse = resolve })
  await page.route('**/stt/sessions/*/segments', async route => { await gate; await route.fallback() })
  await page.goto(roomUrl)
  await record(page)
  await rejectPendingWrites(page)
  await emitFinalWhileStopping(page, '서버 저장이 늦는 발언')
  await selectHostMenu(page, '홈')
  const sending = page.waitForRequest(req => req.method() === 'POST' && new URL(req.url()).pathname.endsWith('/segments'))
  await button(page, '이동하기').click()

  try {
    await sending
    const waiting = page.getByRole('dialog', { name: '마지막 발언 저장 확인 중' })
    await button(waiting, '강연에 머무르기').click()
    await expect(waiting).toHaveCount(0)
  } finally { allowResponse() }

  await expect.poll(() => recording.sends.map(s => s.transcript)).toContain('서버 저장이 늦는 발언')

  await openRecording(page)
  await expect(recordingPanel(page).getByText('서버 저장 완료', { exact: true })).toBeVisible()
  await expect(page).toHaveURL(/\/host\/rooms\/10$/)
  await expect(recordingPanel(page).getByText('인식 중단', { exact: true })).toBeVisible()
  await closeRecording(page)

  await button(page, '녹음 재개').click()
  await confirmRecording(page)
  await expect(page.locator('.rl-record-status')).toHaveText('녹음 중')
  expect(recording.stopped).toBe(false)
  expect(room.events).not.toContain('POST /end')
})

for (const destination of ['새 강연방', '내 강연 기록']) {
  test('두 저장소가 모두 실패하면 재시도 후 선택한 메뉴로 이동한다 · ' + destination, async ({ page, context }) => {
    const { room, recording } = await setup(context)
    if (destination === '내 강연 기록') {
      await page.route('**/api/v1/rooms/history', route => route.fulfill({ json: {
          data: { rooms: [], nextCursor: null, totalCount: 0, serverTime: new Date().toISOString() },
        } }))
    }
    await page.goto(roomUrl)
    await record(page)
    await rejectPendingWrites(page)
    recording.offline = true
    const last = '두 저장소 모두 실패한 발언'
    await emitFinalWhileStopping(page, last)
    await selectHostMenu(page, destination)
    await button(page, '이동하기').click()
    await expect.poll(() => recording.sends.map(s => s.transcript)).toContain(last)

    const waiting = page.getByRole('dialog', { name: '마지막 발언 저장 확인 중' })
    await expect(waiting).toBeVisible()
    await expect(page).toHaveURL(/\/host\/rooms\/10$/)
    const retry = button(waiting, '저장 재시도')
    await retry.evaluate(el => el.addEventListener('click', () => { window.rejectSttWrites = false }, { capture: true, once: true }))
    await retry.click()

    if (destination === '내 강연 기록') {
      await expect(page).toHaveURL('/host/rooms/history')
      await expect(page.getByRole('heading', { name: destination })).toBeVisible()
    } else {
      await expect(page).toHaveURL(/\/host\/rooms\/new$/)
      await expect(page.getByLabel(/강연 제목/)).toBeFocused()
    }

    expect(await pendingTranscripts(page)).toContain(last)
    expect(recording.stopped).toBe(false)
    expect(room.events).not.toContain('POST /end')
  })
}
