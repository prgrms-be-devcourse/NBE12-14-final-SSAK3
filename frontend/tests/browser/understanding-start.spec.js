import { expect, test } from '@playwright/test'
import { setup as setupRecording } from './stt-fixture.js'

const roomId = 10
const base = `/api/v1/rooms/${roomId}`
const options = [
  { optionId: 1, content: '이해됨', displayOrder: 1, understandingStatus: 'UNDERSTOOD' },
  { optionId: 2, content: '헷갈림', displayOrder: 2, understandingStatus: 'CONFUSED' },
  { optionId: 3, content: '모르겠음', displayOrder: 3, understandingStatus: 'NOT_UNDERSTOOD' },
]
const panel = page => page.getByRole('dialog').locator('.room-poll')

async function openUnderstanding(page) {
  await page.getByRole('navigation', { name: '강연 진행 도구' })
      .getByRole('button', { name: '이해도 체크', exact: true }).click()
  await expect(page.getByRole('dialog', { name: '이해도 체크', exact: true })).toBeVisible()
}

async function openGeneralPoll(page) {
  await page.getByRole('navigation', { name: '강연 진행 도구' })
      .getByRole('button', { name: '투표 만들기', exact: true }).click()
  await expect(page.getByRole('dialog', { name: '투표 및 결과', exact: true })).toBeVisible()
}

async function closeDialog(page) {
  await page.getByRole('dialog').getByRole('button', { name: '닫기', exact: true }).click()
  await expect(page.getByRole('dialog')).toBeHidden()
}

async function setup(page, context, { open = null } = {}) {
  const recording = await setupRecording(context)
  await context.routeWebSocket('**/ws', socket => {
    socket.onMessage(frame => {
      if (frame.toString().startsWith('CONNECT\n')) socket.send('CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0')
    })
  })

  const state = { open, creates: [], closes: [], createStatus: 0, createCode: 'ROOM_NOT_LIVE' }

  await page.route('**/api/v1/**', route => {
    const request = route.request()
    const url = new URL(request.url())
    const method = request.method()
    const ok = (data, status = 200) => route.fulfill({ status, json: { data } })

    if (url.pathname === base) {
      return ok({ roomId, title: '이해도 시작 강연', description: '', status: 'LIVE',
        createdAt: '2026-11-21T00:00:00Z', startedAt: '2026-11-21T01:00:00Z', endedAt: null })
    }

    if (url.pathname === `${base}/invitation`) {
      return ok({ joinCode: 'WORKSHOP', joinUrl: 'http://127.0.0.1:5174/join/WORKSHOP', qrText: 'http://127.0.0.1:5174/join/WORKSHOP' })
    }

    if (url.pathname === `${base}/polls` && method === 'GET') {
      const polls = url.searchParams.get('status') === 'OPEN' && state.open ? [state.open] : []
      return ok({ polls, serverTime: new Date().toISOString() })
    }

    if (url.pathname === `${base}/polls/understanding-rounds`) {
      return ok({ roomId, ratio: 40, minCount: 3, rounds: [] })
    }

    if (url.pathname === `${base}/polls` && method === 'POST') {
      expect(request.headers()['x-csrf-token']).toBe(recording.csrfToken)
      const body = request.postDataJSON()
      state.creates.push(body)

      if (state.createStatus) return route.fulfill({
        status: state.createStatus,
        json: { code: state.createCode },
      })

      const now = new Date()
      state.open = { pollId: 700, roomId, type: body.type, question: '지금 설명을 이해하셨나요?', status: 'OPEN',
        options, createdAt: now.toISOString(), closesAt: new Date(now.getTime() + body.durationSeconds * 1000).toISOString() }
      return ok(state.open, 201)
    }

    if (url.pathname === `${base}/polls/700/close` && method === 'POST') {
      expect(request.headers()['x-csrf-token']).toBe(recording.csrfToken)
      state.closes.push(700)
      state.open = null
      return ok({ pollId: 700, status: 'CLOSED', closedAt: new Date().toISOString(), closeReason: 'HOST' })
    }

    if (url.pathname === `${base}/polls/700/results`) {
      return ok({ pollId: 700, type: 'UNDERSTANDING', status: state.open ? 'OPEN' : 'CLOSED', closesAt: '2026-11-21T03:01:00Z',
        totalParticipants: 0, respondedParticipants: 0, unrespondedParticipants: 0, responseRate: 0,
        options: options.map(option => ({ ...option, count: 0, percentageOfResponses: 0, percentageOfAllParticipants: 0 })),
        calculatedAt: '2026-11-21T03:00:30Z' })
    }

    if (url.pathname === `${base}/messages`) return ok({ messages: [], nextCursor: null, hasNext: false })
    if (url.pathname === `${base}/ai/analyses`) return ok({ roomId, analyses: [] })

    return route.fallback()
  })

  return state
}

test('강연자는 이해도 체크를 제한 시간과 함께 시작하고 직접 마감할 수 있다', async ({ page, context }) => {
  const state = await setup(page, context)
  await page.goto(`/host/rooms/${roomId}`)
  await openUnderstanding(page)

  await expect(panel(page).getByRole('button', { name: '이해도 체크 시작' })).toBeVisible()
  await panel(page).getByLabel('체크 시간 (초)').fill('90')
  await panel(page).getByRole('button', { name: '이해도 체크 시작' }).click()

  await expect(panel(page).getByText('이해도 체크 진행 중', { exact: true })).toBeVisible()
  expect(state.creates).toEqual([{ type: 'UNDERSTANDING', durationSeconds: 90 }])

  // 진행 중에는 시작 버튼 대신 마감 버튼이 보인다.
  await expect(panel(page).getByRole('button', { name: '이해도 체크 시작' })).toHaveCount(0)

  // 하단 '이해도 체크' 버튼에 진행 중과 남은 시간을 표시한다. 버튼 이름은 그대로다.
  const toolbar = page.getByRole('navigation', { name: '강연 진행 도구' })
  await expect(toolbar.getByRole('button', { name: '이해도 체크', exact: true }).locator('.rl-running-tag'))
    .toHaveText(/진행 중 · 1:[23]\d/)

  await panel(page).getByRole('button', { name: '이해도 체크 마감' }).click()
  await expect.poll(() => state.closes).toEqual([700])
  // 진행 중이던 체크가 마감되면 창이 닫히고, 다시 열면 새 체크를 시작할 수 있다.
  await expect(page.getByRole('dialog')).toBeHidden()
  await expect(toolbar.locator('.rl-running-tag')).toHaveCount(0)
  await openUnderstanding(page)
  await expect(panel(page).getByRole('button', { name: '이해도 체크 시작' })).toBeVisible()
})

test('제한 시간이 범위를 벗어나면 요청하지 않고 안내한다', async ({ page, context }) => {
  const state = await setup(page, context)
  await page.goto(`/host/rooms/${roomId}`)
  await openUnderstanding(page)

  for (const value of ['5', '301', '']) {
    await panel(page).getByLabel('체크 시간 (초)').fill(value)
    await panel(page).getByRole('button', { name: '이해도 체크 시작' }).click()
    await expect(panel(page).getByText('체크 시간은 10~300초로 설정해 주세요.')).toBeVisible()
  }

  expect(state.creates).toEqual([])
})

test('서버가 시작을 거부하면 안내하고 요청은 한 번만 보낸다', async ({ page, context }) => {
  const state = await setup(page, context)
  state.createStatus = 409

  await page.goto(`/host/rooms/${roomId}`)
  await openUnderstanding(page)

  await panel(page).getByRole('button', { name: '이해도 체크 시작' }).click()
  await expect(panel(page).getByText('진행 중인 강연에서만 사용할 수 있습니다.')).toBeVisible()

  expect(state.creates).toHaveLength(1)
})

test('진행 중인 이해도 체크가 있으면 새로고침해도 마감 버튼이 보인다', async ({ page, context }) => {
  const now = new Date()

  await setup(page, context, { open: {
      pollId: 700, roomId, type: 'UNDERSTANDING', question: '지금 설명을 이해하셨나요?',
      status: 'OPEN', options, createdAt: now.toISOString(),
      closesAt: new Date(now.getTime() + 60000).toISOString(),
    } })

  await page.goto(`/host/rooms/${roomId}`)
  await openUnderstanding(page)

  await expect(panel(page).getByText('이해도 체크 진행 중', { exact: true })).toBeVisible()
  await expect(panel(page).getByRole('button', { name: '이해도 체크 마감' })).toBeEnabled()

  await page.reload()
  await openUnderstanding(page)

  await expect(panel(page).getByText('이해도 체크 진행 중', { exact: true })).toBeVisible()
  await expect(panel(page).getByRole('button', { name: '이해도 체크 마감' })).toBeEnabled()
})

test('이해도 체크를 시작해도 작성 중이던 일반 투표 입력은 지워지지 않는다', async ({ page, context }) => {
  const state = await setup(page, context)
  await page.goto(`/host/rooms/${roomId}`)

  await openGeneralPoll(page)

  await panel(page).getByLabel('투표 질문').fill('Redis를 쓰는 이유는?')
  await panel(page).getByLabel('선택지 1').fill('캐시')

  await closeDialog(page)
  await openUnderstanding(page)

  await panel(page).getByRole('button', { name: '이해도 체크 시작' }).click()
  await expect(panel(page).getByText('이해도 체크 진행 중', { exact: true })).toBeVisible()

  // 일반 투표 모달에서는 진행 중인 이해도 체크를 안내한다.
  await closeDialog(page)
  await openGeneralPoll(page)

  await expect(panel(page).getByText(/현재 이해도 체크가 진행 중입니다/)).toBeVisible()
  await expect(panel(page).getByRole('button', { name: '투표 생성', exact: true })).toHaveCount(0)

  // 진행 중인 체크를 다시 열어 마감한다.
  await panel(page).getByRole('button', { name: '진행 중인 이해도 체크 보기' }).click()
  await panel(page).getByRole('button', { name: '이해도 체크 마감' }).click()

  await expect.poll(() => state.closes).toEqual([700])
  // 체크가 마감되면 창이 저절로 닫힌다.
  await expect(page.getByRole('dialog')).toBeHidden()

  await openGeneralPoll(page)

  // 기존 작성값이 보존되어야 한다.
  await expect(panel(page).getByLabel('투표 질문')).toHaveValue('Redis를 쓰는 이유는?')
  await expect(panel(page).getByLabel('선택지 1')).toHaveValue('캐시')
})

test('서버가 이해도 체크 입력을 거부하면 체크 시간 기준으로 안내한다', async ({ page, context }) => {
  const state = await setup(page, context)
  state.createStatus = 400
  state.createCode = 'INVALID_INPUT'

  await page.goto(`/host/rooms/${roomId}`)
  await openUnderstanding(page)

  await panel(page).getByRole('button', { name: '이해도 체크 시작' }).click()

  await expect(panel(page).getByText('체크 시간을 10~300초로 확인해 주세요.')).toBeVisible()
  await expect(panel(page).getByText('질문과 선택지')).toHaveCount(0)
})
