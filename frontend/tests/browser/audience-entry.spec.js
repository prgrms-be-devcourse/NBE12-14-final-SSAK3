import { expect, test } from '@playwright/test'

const invitation = '/join/WORKSHOP'
const roomId = 42
const participant = { roomId, participantId: 7, nickname: '다은', joinedAt: '2026-11-21T01:00:00Z' }
const waiting = page => page.getByRole('heading', { name: '강연 시작 대기 중' })
const live = page => page.getByRole('heading', { name: '강연 진행 중' })
const retryJoin = page => page.getByRole('button', { name: '입장 다시 시도' })

async function setup(page, room = { id: roomId, code: 'WORKSHOP' }) {
  const base = `/api/v1/rooms/${room.id}`
  const publicRoom = `/api/v1/public/rooms/${room.code}`
  const topic = `/topic/rooms/${room.id}/status`
  const state = { status: 'READY', hasSession: false, participant: { ...participant, roomId: room.id }, messages: [], joinResult: 'created', posts: [], subscriptions: [],
    csrfReads: 0, csrfFailures: 0 }
  await page.route('**/api/v1/**', route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    const ok = (data, status = 200) => route.fulfill({ status, json: { data } })
    const fail = (status, code) => route.fulfill({ status, json: { code } })
    if (path === '/api/v1/auth/csrf') {
      state.csrfReads++
      if (state.csrfFailures > 0) {
        state.csrfFailures--
        return fail(503, 'INTERNAL_ERROR')
      }
      return ok({ headerName: 'X-CSRF-TOKEN', token: 'public-token' })
    }
    if (path === publicRoom) {
      if (state.status === 'deleted') return fail(404, 'INVALID_JOIN_CODE')
      return ok({ roomId: room.id, title: '오후 워크숍', status: state.status, canJoin: state.status !== 'ENDED' })
    }
    if (path === `${base}/participants/me`) {
      return state.hasSession ? ok(state.participant) : fail(401, 'UNAUTHENTICATED')
    }
    if (path === `${base}/confusion-signals/me` && request.method() === 'GET') {
      return ok({ expiresAt: null, serverTime: Date.now() })
    }
    if (path === `${base}/messages` && request.method() === 'GET') {
      return ok({ messages: state.messages, nextCursor: null, hasNext: false })
    }
    if (path === `${base}/polls` && request.method() === 'GET') {
      return ok({ polls: [], serverTime: '2026-11-21T03:00:00Z' })
    }
    if (path === `${publicRoom}/participants` && request.method() === 'POST') {
      expect(request.headers()['x-csrf-token']).toBe('public-token')
      state.posts.push({ key: request.headers()['idempotency-key'], ...request.postDataJSON() })
      if (state.joinResult === 'lost') return route.abort()
      if (state.joinResult === 'expired') return fail(409, 'CONFLICT')
      state.hasSession = true
      return ok({ ...state.participant, roomStatus: state.status }, 201)
    }
    throw new Error(`예상하지 않은 청중 API 호출: ${request.method()} ${path}`)
  })
  await page.routeWebSocket('**/ws', socket => {
    socket.onMessage(frame => {
      const message = frame.toString()
      if (message.startsWith('CONNECT\n')) socket.send('CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0')
      if (message.startsWith('SUBSCRIBE\n')) {
        const destination = /^destination:(.+)$/m.exec(message)[1]
        if (destination !== topic) {
          expect([`/topic/rooms/${room.id}/chat`, `/topic/rooms/${room.id}/polls`, '/user/queue/errors']).toContain(destination)
          return
        }
        const id = /^id:(.+)$/m.exec(message)[1]
        state.subscriptions.push({
          close: () => socket.close({ code: 4001, reason: 'test disconnect' }),
          send: event => socket.send(`MESSAGE\ndestination:${topic}\nsubscription:${id}\nmessage-id:${crypto.randomUUID()}\n\n${JSON.stringify(event)}\0`),
        })
      }
    })
  })
  return state
}

async function submitNickname(page) {
  await page.getByLabel('닉네임').fill(participant.nickname)
  await page.getByRole('button', { name: '입장', exact: true }).click()
}

test('서비스 홈에서 청중으로 참여하고 코드를 다시 입력해 로그인 없이 닉네임 화면으로 이동한다', async ({ page }) => {
  const state = await setup(page)
  state.status = 'deleted'
  await page.goto('/')
  await page.getByRole('main').getByRole('link', { name: /청중으로 참여하기/ }).first().click()
  await expect(page).toHaveURL('/join')
  const code = page.getByLabel('참여 코드', { exact: true })
  const join = page.getByRole('button', { name: '강연방 입장' })
  await join.click()
  await expect(code).toBeFocused()
  await expect(code).toHaveAttribute('aria-invalid', 'true')
  await code.fill('workshop')
  await join.click()
  await expect(page).toHaveURL(/\/participation-ended\/unavailable$/)
  await page.getByRole('link', { name: '참여 코드 다시 입력' }).click()
  state.status = 'READY'
  await code.fill(' workshop ')
  await code.press('Enter')
  await expect(page).toHaveURL(/\/join\/WORKSHOP$/)
  await expect(page.getByLabel('닉네임')).toBeVisible()
  expect(state.posts).toHaveLength(0)
})

async function waitForConnection(page, state) {
  await expect.poll(() => state.subscriptions.length).toBeGreaterThan(0)
  await expect(page.getByText('연결 확인 중', { exact: true })).toHaveCount(0)
  return state.subscriptions.at(-1)
}

test('입장 응답 유실 시 새로고침 후 같은 키로 재시도하고, 키가 만료되면 새로 입장할 때만 교체한다', async ({ page }) => {
  const state = await setup(page)
  state.joinResult = 'lost'
  await page.goto(invitation)
  await submitNickname(page)
  await expect(retryJoin(page)).toBeVisible()
  const first = state.posts[0]
  expect(first.key).toMatch(/^[0-9a-f-]{36}$/i)
  expect(first.nickname).toBe('다은')

  await page.reload()
  await expect(retryJoin(page)).toBeVisible()
  await expect(page.getByLabel('닉네임')).toHaveValue('다은')
  expect(state.posts).toHaveLength(1)
  state.joinResult = 'expired'
  await retryJoin(page).click()
  const joinAgain = page.getByRole('button', { name: '새로 입장' })
  await expect(joinAgain).toBeVisible()
  expect(state.posts[1]).toEqual(first)

  await page.reload()
  await expect(joinAgain).toBeVisible()
  await expect(page.getByLabel('닉네임')).toHaveValue('다은')
  expect(state.posts).toHaveLength(2)
  state.status = 'LIVE'
  state.joinResult = 'created'
  await joinAgain.click()
  await expect(live(page)).toBeVisible()
  expect(state.posts).toHaveLength(3)
  expect(state.posts[2].key).toMatch(/^[0-9a-f-]{36}$/i)
  expect(state.posts[2].key).not.toBe(first.key)
})

test('응답을 놓친 뒤 유효한 입장 세션이 확인되면 새 요청 없이 대기 화면으로 복귀한다', async ({ page }) => {
  const state = await setup(page)
  state.joinResult = 'lost'
  await page.goto(invitation)
  await submitNickname(page)
  await expect(retryJoin(page)).toBeVisible()
  state.hasSession = true
  await page.reload()
  await expect(waiting(page)).toBeVisible()
  await expect(page.getByText('다은님으로 입장했습니다.')).toBeVisible()
  await expect(page.getByLabel('닉네임')).toHaveCount(0)
  expect(state.posts).toHaveLength(1)
})

test('다른 방 이벤트는 건너뛰고 내 방의 시작·정상 종료 알림만 화면에 반영한다', async ({ page }) => {
  const state = await setup(page)
  await page.goto(invitation)
  await submitNickname(page)
  await expect(waiting(page)).toBeVisible()
  await expect(page.getByRole('region', { name: '강연 채팅' })).toHaveCount(0)
  const signal = page.getByRole('button', { name: '헷갈려요', exact: true })
  await expect(signal).toHaveCount(0)
  const socket = await waitForConnection(page, state)
  socket.send({ type: 'ROOM_DELETED', data: { roomId: roomId + 1 } })
  socket.send({ type: 'ROOM_STATUS_CHANGED', data: { roomId, status: 'LIVE' } })
  await expect(live(page)).toBeVisible()
  await expect(page.getByRole('region', { name: '강연 채팅' })).toBeVisible()
  await expect(signal).toBeEnabled()
  await expect(page).toHaveURL(/\/join\/WORKSHOP$/)
  socket.send({ type: 'ROOM_STATUS_CHANGED', data: { roomId, status: 'ENDED' } })
  await expect(page).toHaveURL(/\/participation-ended\/ended$/)
  await expect(page.getByRole('alert')).toHaveText('강연이 종료되었습니다')
  await expect(page.getByRole('region', { name: '강연 채팅' })).toHaveCount(0)
  await expect(signal).toHaveCount(0)
})

test('청중은 모바일 채팅에서도 신호를 보내고, 재시도와 새로고침 후 서버의 남은 대기 시간을 따른다', async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 640 })
  await page.clock.install()
  const state = await setup(page)
  state.status = 'LIVE'
  state.hasSession = true
  const acceptedAt = 1760000000000
  let receipt = { expiresAt: null, serverTime: acceptedAt }
  let posts = 0
  await page.route('**/rooms/42/confusion-signals/me', route => {
    if (route.request().method() === 'POST') {
      expect(route.request().headers()['x-csrf-token']).toBe('public-token')
      expect(route.request().postData()).toBeNull()
      posts++
      if (posts === 1) {
        receipt = { expiresAt: acceptedAt + 60000, serverTime: acceptedAt }
        return route.abort()
      }
      receipt = { ...receipt, serverTime: acceptedAt + 55000 }
    }
    return route.fulfill({ json: { data: receipt } })
  })

  await page.goto(invitation)
  await page.getByRole('link', { name: '채팅', exact: true }).click()
  // 헷갈려요 버튼은 채팅 보내기 버튼 줄의 왼쪽 끝에 있다.
  const chat = page.getByRole('region', { name: '강연 채팅' })
  const button = signalButton(chat)
  const send = chat.getByRole('button', { name: '보내기', exact: true })
  await button.scrollIntoViewIfNeeded()
  await expect(button).toBeInViewport()
  const [signalBox, sendBox] = [await button.boundingBox(), await send.boundingBox()]
  expect(signalBox.x).toBeLessThan(sendBox.x)
  expect(Math.abs(signalBox.y + signalBox.height / 2 - (sendBox.y + sendBox.height / 2))).toBeLessThan(4)
  await expect(button).toHaveText('헷갈려요')
  await button.focus()
  await button.press('Enter')
  await expect(page.getByText('전송을 확인하지 못했어요. 다시 눌러 주세요.')).toBeVisible()
  await button.click()
  await expect(button).toBeDisabled()
  await expect(button).toHaveText('보냈어요')
  // 보낸 뒤에는 다시 보낼 수 있는 간격을 버튼 옆에 알려 준다.
  await expect(chat.getByText('1분에 한 번 보낼 수 있어요.')).toBeVisible()
  await expect(page.getByText('전송을 확인하지 못했어요. 다시 눌러 주세요.')).toHaveCount(0)
  await page.reload()
  await expect(button).toBeDisabled()
  await page.clock.fastForward(5100)
  await expect(button).toBeEnabled()
  await expect(button).toHaveText('헷갈려요')
  expect(posts).toBe(2)
})

async function prepareMobileSignalRoom(page) {
  await page.setViewportSize({ width: 360, height: 640 })
  await page.clock.install()
  const state = await setup(page)
  state.status = 'LIVE'
  state.hasSession = true
  return state
}

// 보낸 뒤에는 버튼 글자가 '보냈어요'로 바뀐다.
function signalButton(page) {
  return page.getByRole('button', { name: /^(헷갈려요|보냈어요)$/ })
}

test('같은 탭에서 소켓이 재연결되면 서버 재시작으로 사라진 헷갈림 신호를 확인한다', async ({ page }) => {
  const state = await prepareMobileSignalRoom(page)
  let expiresAt = 160000
  await page.route('**/rooms/42/confusion-signals/me', route =>
    route.fulfill({ json: { data: { expiresAt, serverTime: 100000 } } }))
  await page.goto(invitation)
  const socket = await waitForConnection(page, state)
  await expect(signalButton(page)).toBeDisabled()
  expiresAt = null
  await socket.close()
  await expect(page.getByRole('status').filter({ hasText: '연결 확인 중' })).toBeVisible()
  await page.clock.fastForward(3100)
  await expect.poll(() => state.subscriptions.length).toBeGreaterThan(1)
  await expect(signalButton(page)).toBeEnabled({ timeout: 1000 })
})

test('서버가 보낸 신호 상태가 뒤늦게 도착해도 이미 지난 대기 시간이 다시 시작되지 않는다', async ({ page }) => {
  const state = await prepareMobileSignalRoom(page)
  let post
  await page.route('**/rooms/42/confusion-signals/me', route => {
    if (route.request().method() === 'POST') { post = route; return }
    return route.fulfill({ json: { data: { expiresAt: null, serverTime: 100000 } } })
  })
  await page.goto(invitation)
  await waitForConnection(page, state)
  const button = signalButton(page)
  await button.click()
  await expect.poll(() => Boolean(post)).toBe(true)
  await page.clock.fastForward(4500)
  await post.fulfill({ json: { data: { expiresAt: 104000, serverTime: 100000 } } })
  await expect(button).toBeEnabled({ timeout: 1000 })
})

test('요청이 서버에 늦게 도착했다면 만료 경계에서 실제 남은 시간만 유지한다', async ({ page }) => {
  const state = await prepareMobileSignalRoom(page)
  let post
  let readsAtBoundary = 0
  await page.route('**/rooms/42/confusion-signals/me', route => {
    if (route.request().method() === 'POST') { post = route; return }
    if (!post) return route.fulfill({ json: { data: { expiresAt: null, serverTime: 100000 } } })
    readsAtBoundary++
    return route.fulfill({ json: { data: { expiresAt: 108000, serverTime: 104500 } } })
  })
  await page.goto(invitation)
  await waitForConnection(page, state)
  const button = signalButton(page)
  await button.click()
  await expect.poll(() => Boolean(post)).toBe(true)
  await page.clock.fastForward(4500)
  await post.fulfill({ json: { data: { expiresAt: 108000, serverTime: 104000 } } })
  await expect.poll(() => readsAtBoundary).toBe(1)
  await page.clock.fastForward(2500)
  await expect(button).toBeDisabled()
  await page.clock.fastForward(1400)
  await expect(button).toBeEnabled()
  expect(readsAtBoundary).toBe(1)
})

test('연속 입력과 오래된 GET 응답이 새 신호를 덮어쓰지 않으며 종료 후 다른 방에는 신호가 남지 않는다', async ({ page }) => {
  const state = await prepareMobileSignalRoom(page)
  let holdReads = false
  let pendingRead
  const posts = []
  await page.route('**/rooms/42/confusion-signals/me', route => {
    if (route.request().method() === 'POST') { posts.push(route); return }
    if (holdReads) { pendingRead = route; return }
    return route.fulfill({ json: { data: { expiresAt: null, serverTime: 100000 } } })
  })
  await page.goto(invitation)
  const socket = await waitForConnection(page, state)
  holdReads = true
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
  await expect.poll(() => Boolean(pendingRead)).toBe(true)
  const button = signalButton(page)
  await button.evaluate(node => { node.click(); node.click() })
  await expect.poll(() => posts.length).toBe(1)
  await expect(button).toBeDisabled()
  await posts[0].fulfill({ json: { data: { expiresAt: 160000, serverTime: 100000 } } })
  await expect(button).toHaveText('보냈어요')
  const read = page.waitForResponse(response => response.request().method() === 'GET' && response.url().endsWith('/confusion-signals/me'))
  await pendingRead.fulfill({ json: { data: { expiresAt: null, serverTime: 100000 } } })
  await (await read).finished()
  await expect(button).toBeDisabled()
  expect(posts).toHaveLength(1)
  socket.send({ type: 'ROOM_STATUS_CHANGED', data: { roomId, status: 'ENDED' } })
  await expect(page).toHaveURL(/\/participation-ended\/ended$/)
  await expect(button).toHaveCount(0)

  const next = await setup(page, { id: 73, code: 'NEXT' })
  next.status = 'LIVE'
  next.hasSession = true
  const readNextRoom = page.waitForResponse('**/rooms/73/confusion-signals/me')
  await page.goto('/join/NEXT')
  await (await readNextRoom).finished()
  await expect(button).toBeEnabled()
})

test('재연결 시 참여 세션이 교체되면 새 참여자의 입장 시각과 채팅 내역으로 복귀한다', async ({ page }) => {
  const state = await setup(page)
  state.status = 'LIVE'
  state.hasSession = true
  state.messages = [{ messageId: 1, sender: { type: 'HOST', id: 1, name: '강연자' },
    content: '처음 시작할 때의 안내', receivedAt: '2026-11-21T01:01:10Z' }]
  await page.goto(invitation)
  const chat = page.getByRole('region', { name: '강연 채팅' })
  await expect(chat.getByText('처음 시작할 때의 안내')).toBeVisible()
  state.participant = { ...participant, participantId: 8, nickname: '서진', joinedAt: '2026-11-21T01:05:25Z' }
  state.messages = []
  await page.evaluate(() => window.dispatchEvent(new Event('online')))
  await expect(page.getByText('서진님으로 입장했습니다.')).toBeVisible()
  await expect(chat.getByText('처음 시작할 때의 안내')).toHaveCount(0)
  await expect(chat.getByText('아직 메시지가 없어요.')).toBeVisible()
})

for (const [status, reason, notice] of [
  ['deleted', 'unavailable', '더 이상 참여할 수 없는 강연방입니다'],
  ['ENDED', 'ended', '강연이 종료되었습니다'],
]) {
  test(`대기 중 연결이 끊기면 화면을 유지하고 재연결 후 서버의 ${status} 상태로 퇴장한다`, async ({ page }) => {
    const state = await setup(page)
    state.hasSession = true
    await page.goto(invitation)
    await expect(waiting(page)).toBeVisible()
    const socket = await waitForConnection(page, state)
    await socket.close()
    await expect(page.getByRole('status')).toHaveText('연결 확인 중')
    await expect(waiting(page)).toBeVisible()
    state.status = status
    await expect(page).toHaveURL(new RegExp(`/participation-ended/${reason}$`), { timeout: 10000 })
    await expect(page.getByRole('alert')).toHaveText(notice)
    await page.reload()
    await expect(page.getByRole('heading', { name: '참여 종료' })).toBeVisible()
    await expect(page.getByRole('alert')).toHaveText(notice)
    expect(state.posts).toHaveLength(0)
  })
}

// SCRUM-164: 청중 상태 감시 연결의 CSRF 발급 실패 복구 검증
test('청중 대기 상태 감시는 첫 CSRF 503 뒤 연결을 복구하고 강연 시작을 받는다', async ({ page }) => {
  const state = await setup(page)
  state.hasSession = true
  state.csrfFailures = 1
  await page.goto(invitation)
  await expect(waiting(page)).toBeVisible()
  await expect.poll(() => state.subscriptions.length, { timeout: 15000 }).toBeGreaterThan(0)
  expect(state.csrfReads).toBe(2)
  state.subscriptions.at(-1).send({ type: 'ROOM_STATUS_CHANGED', data: { roomId, status: 'LIVE' } })
  await expect(live(page)).toBeVisible()
})

test('청중 화면에 지금 참여 중인 청중 수를 표시하고 다른 방 인원은 건너뛴다', async ({ page }) => {
  const state = await setup(page)
  await page.goto(invitation)
  await submitNickname(page)
  const socket = await waitForConnection(page, state)
  const identity = page.getByText('다은님으로 입장했습니다.')
  await expect(identity).toHaveText('다은님으로 입장했습니다.')
  socket.send({ type: 'AUDIENCE_COUNT_UPDATED', data: { roomId: roomId + 1, count: 9 } })
  socket.send({ type: 'AUDIENCE_COUNT_UPDATED', data: { roomId, count: 3 } })
  await expect(identity).toHaveText('다은님으로 입장했습니다. · 지금 3명 참여 중')
  await expect(waiting(page)).toBeVisible()
})
