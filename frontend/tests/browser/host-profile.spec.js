import { confirmRecording } from './stt-fixture.js'
import { expect, test } from '@playwright/test'
import { setupHostRoom } from './host-room-fixture.js'

const button = (page, name) => page.getByRole('button', { name, exact: true })
const accountUrl = '/host/profile?tab=account'

async function openAccount(page, name) {
  await button(page, `마이페이지 · ${name}`).click()
  await button(page, '계정 설정').click()
}

async function setup(context) {
  const { recording } = await setupHostRoom(context)
  const state = { user: { userId: 1, name: '김강연', email: 'host@example.test', hasAvatar: false },
    avatar: null, loseNameResponse: false, posts: 0, withdrawal: 'accepted', checkedUsers: [],
    withdrawalBodies: [], previewReads: 0,
    summary: { readyCount: 2, liveCount: 0, endedCount: 3, reportCount: 1, confirmationToken: 'snapshot' } }
  await context.route(/\/api\/v1\/auth\/me(?:\/|\?|$)/, async route => {
    const req = route.request()
    const url = new URL(req.url())
    const path = url.pathname.replace('/api/v1/auth/me', '')
    const ok = data => route.fulfill({ json: { data } })
    if (req.method() !== 'GET') expect(req.headers()['x-csrf-token']).toBe(recording.csrfToken)
    if (!state.user) return route.fulfill({ status: 401, json: { code: 'UNAUTHENTICATED' } })
    const expectedUser = path === '/avatar' && req.method() === 'GET'
        ? url.searchParams.get('expectedUserId') : req.headers()['x-expected-user-id']
    if (path || req.method() !== 'GET') expect(expectedUser).toBeTruthy()
    if (path === '' && req.method() === 'GET' && expectedUser) state.checkedUsers.push(expectedUser)
    if (expectedUser && expectedUser !== String(state.user.userId)) {
      return route.fulfill({ status: 409, json: { code: 'PROFILE_ACCOUNT_CHANGED' } })
    }
    if (path === '') {
      if (req.method() === 'PATCH') {
        state.user.name = req.postDataJSON().name
        if (state.loseNameResponse) return route.abort()
      }
      return ok(state.user)
    }
    if (path === '/avatar') {
      if (req.method() === 'GET') return route.fulfill({ contentType: 'image/png', body: state.avatar })
      if (req.method() === 'PUT') expect(req.headers()['content-type']).toBe('image/png')
      state.avatar = req.method() === 'PUT' ? req.postDataBuffer() : null
      state.user.hasAvatar = !!state.avatar
      return route.fulfill({ status: 204 })
    }
    if (req.method() === 'GET') {
      state.previewReads++
      return ok(state.summary)
    }
    state.posts++
    const body = req.postDataJSON()
    state.withdrawalBodies.push(body)
    expect(body.confirmationToken).toBe(state.summary.confirmationToken)
    if (state.summary.socialProvider) {
      expect(body).not.toHaveProperty('password')
      if (state.withdrawal === 'proof-expired' || !state.summary.socialReauthenticated) {
        state.summary.socialReauthenticated = false
        return route.fulfill({ status: 403, json: { code: 'SOCIAL_REAUTHENTICATION_REQUIRED' } })
      }
    } else if (body.password !== 'correct') return route.fulfill({ status: 400, json: { code: 'INVALID_PASSWORD' } })
    if (state.withdrawal === 'changed') {
      state.summary = { ...state.summary, liveCount: 1, liveRoomId: 10, liveRoomTitle: '오전 강연' }
      return route.fulfill({ status: 409, json: { code: 'LIVE_ROOM_EXISTS' } })
    }
    state.user = null
    if (state.withdrawal === 'lost') return route.abort()
    return route.fulfill({ status: 202 })
  })
  return state
}

test('모바일에서 강연방 초안을 보존하고 이름 저장 응답이 유실돼도 새 이름을 확인한다', async ({ page, context }) => {
  const state = await setup(context)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/host/rooms/new')
  await page.getByLabel(/강연 제목/).fill('작성 중인 강연방')
  await button(page, '메뉴 열기').click()
  await openAccount(page, '김강연')
  await expect(page).toHaveURL(accountUrl)
  await button(page, '이름 수정').click()
  const name = page.getByRole('textbox', { name: '이름', exact: true })
  await expect(name).toBeFocused()
  await name.fill('   ')
  await expect(button(page, '저장')).toBeDisabled()
  await name.fill('이'.repeat(101))
  await expect(button(page, '저장')).toBeDisabled()
  await name.fill('  이강연  ')
  state.loseNameResponse = true
  await button(page, '저장').click()
  await expect(page.getByText('이름을 저장했습니다.')).toBeVisible()
  expect(state.checkedUsers).toContain('1')
  await button(page, '메뉴 열기').click()
  await expect(button(page, '마이페이지 · 이강연')).toBeVisible()
  await button(page, '메뉴 닫기').click()
  await button(page, '돌아가기').click()
  await expect(page.getByLabel(/강연 제목/)).toHaveValue('작성 중인 강연방')
  await page.reload()
  await button(page, '메뉴 열기').click()
  await expect(button(page, '마이페이지 · 이강연')).toBeVisible()
})

test('사진을 미리 확인하고 저장한 뒤 취소와 제거를 구분한다', async ({ page, context }) => {
  const state = await setup(context)
  await page.goto(accountUrl)
  const account = button(page, '마이페이지 · 김강연')
  const input = page.getByLabel('프로필 사진 파일')
  await input.setInputFiles({ name: 'bad.png', mimeType: 'image/png', buffer: Buffer.from('invalid') })
  await expect(page.getByText(/사진을 읽을 수 없습니다/)).toBeVisible()
  const png = await page.evaluate(() => document.createElement('canvas').toDataURL().split(',')[1])
  await input.setInputFiles({ name: 'picture.png', mimeType: 'image/png', buffer: Buffer.from(png, 'base64') })
  await expect(page.locator('.profile-photo img')).toBeVisible()
  await expect(account.locator('img')).toHaveCount(0)
  await button(page, '사진 저장').click()
  await expect(page.getByText('사진을 저장했습니다.')).toBeVisible()
  expect(state.avatar.equals(Buffer.from(png, 'base64'))).toBe(true)
  await expect(account.locator('img')).toBeVisible()
  await button(page, '사진 제거').click()
  await expect(page.locator('.profile-photo')).toHaveText('김')
  await button(page, '취소').click()
  await expect(page.locator('.profile-photo img')).toBeVisible()
  await button(page, '사진 제거').click()
  await button(page, '사진 저장').click()
  await expect(account.locator('.host-avatar')).toHaveText('김')
  expect(state.avatar).toBeNull()
  await button(page, '돌아가기').click()
  await expect(page).toHaveURL('/host/rooms')
})

test('녹음 중 프로필로 이동하기 전에 확인하고 원래 강연방으로 복귀한다', async ({ page, context }) => {
  await setup(context)
  await page.goto('/host/rooms/10')
  await button(page, '녹음 시작').click()
  await confirmRecording(page)
  await expect(page.locator('.rl-record-status')).toHaveText('녹음 중')
  await openAccount(page, '김강연')
  await button(page.getByRole('dialog'), '계속 녹음하기').click()
  await expect(page.locator('.rl-record-status')).toHaveText('녹음 중')
  await openAccount(page, '김강연')
  await button(page.getByRole('dialog'), '이동하기').click()
  await expect(page).toHaveURL(accountUrl)
  await button(page, '돌아가기').click()
  await expect(page).toHaveURL('/host/rooms/10')
})

test('탈퇴 확인 중 다른 탭에서 시작한 강연을 안내하고 이전 비밀번호로 재전송하지 않는다', async ({ page, context }) => {
  const state = await setup(context)
  state.withdrawal = 'changed'
  await page.goto(accountUrl)
  await button(page, '탈퇴 안내 보기').click()
  const dialog = page.getByRole('dialog')
  await expect(button(dialog, '취소')).toBeFocused()
  await dialog.getByLabel('현재 비밀번호').fill('correct')
  await button(dialog, '계정과 강연 기록 영구 삭제').click()
  await expect(dialog.getByRole('link', { name: '오전 강연 강연방으로 이동' })).toHaveAttribute('href', '/host/rooms/10')
  await expect(dialog.getByLabel('현재 비밀번호')).toHaveCount(0)
  expect(state.posts).toBe(1)
})

for (const [provider, label] of [['google', 'Google'], ['naver', '네이버']]) {
  test(`${label} 본인 확인 후 최신 삭제 범위를 표시하고 명시적인 최종 확인을 기다린다`, async ({ page, context }) => {
    const state = await setup(context)
    Object.assign(state.summary, { socialProvider: provider, socialReauthenticated: false })
    const startPath = `/api/v1/auth/social/${provider}/withdrawal/start`
    await context.route(url => url.pathname === startPath, route => {
      Object.assign(state.summary, { socialReauthenticated: true, readyCount: 4, confirmationToken: 'after-reauth' })
      return route.fulfill({ status: 302, headers: { Location: accountUrl + '&withdrawal=verified' } })
    })
    await page.goto(accountUrl)
    await button(page, '탈퇴 안내 보기').click()
    const dialog = page.getByRole('dialog', { name: '회원 탈퇴' })
    const verify = dialog.getByRole('link', { name: `${label} 계정 확인`, exact: true })
    await expect(verify).toHaveAttribute('href', startPath)
    await expect(dialog.getByLabel('현재 비밀번호')).toHaveCount(0)
    await expect(button(dialog, '계정과 강연 기록 영구 삭제')).toHaveCount(0)
    await verify.click()
    await expect(dialog.getByText(/계정 확인을 마쳤습니다/)).toBeVisible()
    await expect(dialog.getByText(/준비 중인 강연방 4개/)).toBeVisible()
    expect(state.posts).toBe(0)
    await button(dialog, '계정과 강연 기록 영구 삭제').click()
    await expect(page.getByText('회원 탈퇴가 접수되었습니다.')).toBeVisible()
    expect(state.withdrawalBodies).toEqual([{ confirmationToken: 'after-reauth' }])
  })
}

for (const [status, message] of [
  ['verified', '유효 시간이 지났습니다'], ['mismatch', '다른 계정을 선택했습니다'],
  ['cancelled', '취소했습니다'], ['expired', '유효 시간이 지났습니다'],
  ['failed', '계정을 확인하지 못했습니다'], ['unavailable', '이용할 수 없습니다'],
]) test(`소셜 탈퇴 콜백 ${status} 자체는 삭제를 허가하지 않으며 취소 시 계정 설정으로 돌아간다`, async ({ page, context }) => {
  const state = await setup(context)
  Object.assign(state.summary, { socialProvider: 'naver', socialReauthenticated: false })
  await page.goto(accountUrl + '&withdrawal=' + status)
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByRole('alert')).toContainText(message)
  await expect(dialog.getByRole('link', { name: '네이버 계정 확인' })).toBeVisible()
  await expect(button(dialog, '계정과 강연 기록 영구 삭제')).toHaveCount(0)
  await dialog.press('Escape')
  await expect(page).toHaveURL(accountUrl)
  await expect(page.getByRole('heading', { name: '계정 설정', exact: true })).toBeFocused()
  await page.reload()
  await expect(button(page, '탈퇴 안내 보기')).toBeVisible()
  await expect(dialog).toHaveCount(0)
  expect(state.posts).toBe(0)
})

test('소셜 증명이 만료되면 삭제를 재전송하지 않고 다시 인증할 수 있다', async ({ page, context }) => {
  const state = await setup(context)
  Object.assign(state.summary, { socialProvider: 'google', socialReauthenticated: true })
  state.withdrawal = 'proof-expired'
  await page.goto(accountUrl + '&withdrawal=verified')
  const dialog = page.getByRole('dialog')
  await button(dialog, '계정과 강연 기록 영구 삭제').click()
  await expect(dialog.getByText('탈퇴하려면 소셜 계정을 다시 확인해 주세요.')).toBeVisible()
  await expect(dialog.getByRole('link', { name: 'Google 계정 확인' })).toBeVisible()
  await expect(button(dialog, '계정과 강연 기록 영구 삭제')).toHaveCount(0)
  expect(state.posts).toBe(1)
})

test('브라우저 뒤로 가기 캐시 복원 시 소셜 인증과 진행 중인 강연을 다시 확인한다', async ({ page, context }) => {
  const state = await setup(context)
  Object.assign(state.summary, { socialProvider: 'google', socialReauthenticated: true })
  await page.goto(accountUrl + '&withdrawal=verified')
  const dialog = page.getByRole('dialog')
  await expect(button(dialog, '계정과 강연 기록 영구 삭제')).toBeEnabled()
  Object.assign(state.summary, { liveCount: 1, liveRoomId: 10, liveRoomTitle: '오전 강연' })
  const before = state.previewReads
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })))
  await expect(dialog.getByRole('link', { name: '오전 강연 강연방으로 이동' })).toBeVisible()
  await expect(button(dialog, '계정과 강연 기록 영구 삭제')).toHaveCount(0)
  expect(state.previewReads).toBeGreaterThan(before)
  expect(state.posts).toBe(0)
})

test('탈퇴를 확정한 계정의 초안과 녹음만 지우고 접수 결과를 안내한다', async ({ page, context }) => {
  await setup(context)
  await page.goto(accountUrl)
  await page.evaluate(async () => {
    sessionStorage.setItem('react:room-draft:v1', JSON.stringify({ userId: 1, title: '내 초안' }))
    for (const key of ['react:chat:pending:5:HOST:1', 'react:chat:pending:5:HOST:11', 'react:chat:pending:5:PARTICIPANT:1', 'react:host-end:1:5']) {
      sessionStorage.setItem(key, 'draft')
    }
    const { createStore } = await import('/src/stt/storage.js')
    await createStore('1:5').save('내 발언')
    await createStore('11:5').save('다른 계정 발언')
  })
  await button(page, '탈퇴 안내 보기').click()
  const dialog = page.getByRole('dialog')
  await dialog.getByLabel('현재 비밀번호').fill('wrong')
  await button(dialog, '계정과 강연 기록 영구 삭제').click()
  await expect(dialog.getByText('현재 비밀번호가 일치하지 않습니다.')).toBeVisible()
  await dialog.getByLabel('현재 비밀번호').fill('correct')
  await button(dialog, '계정과 강연 기록 영구 삭제').click()
  await expect(page.getByText('회원 탈퇴가 접수되었습니다.')).toBeVisible()
  expect(await page.evaluate(async () => {
    const { createStore } = await import('/src/stt/storage.js')
    return [sessionStorage.getItem('react:room-draft:v1'), await createStore('1:5').load(), await createStore('11:5').load()]
  })).toEqual([null, undefined, '다른 계정 발언'])
  expect(await page.evaluate(() => Object.keys(sessionStorage).sort())).toEqual(['react:chat:pending:5:HOST:11', 'react:chat:pending:5:PARTICIPANT:1'])
})

test('탈퇴 응답 유실과 일반 세션 만료를 구분한다', async ({ page, context }) => {
  const state = await setup(context)
  state.withdrawal = 'lost'
  await page.goto(accountUrl)
  await button(page, '탈퇴 안내 보기').click()
  await page.getByLabel('현재 비밀번호').fill('correct')
  await button(page, '계정과 강연 기록 영구 삭제').click()
  await expect(page.getByText(/탈퇴 접수 여부를 확인할 수 없습니다/)).toBeVisible()
  await expect(button(page, '계정과 강연 기록 영구 삭제')).toHaveCount(0)
  await page.goto(accountUrl)
  await expect(page).toHaveURL('/login?returnTo=%2Fhost%2Fprofile')
  await expect(page.getByText('회원 탈퇴가 접수되었습니다.')).toHaveCount(0)
  expect(state.posts).toBe(1)
})

test('CSRF 거절 후 세션을 확인해 실제로 만료된 경우만 로그인 화면으로 이동한다', async ({ page, context }) => {
  const state = await setup(context)
  await context.route(url => url.pathname === '/api/v1/auth/me', route => (
      route.request().method() === 'PATCH'
          ? route.fulfill({ status: 403, json: { code: 'FORBIDDEN' } }) : route.fallback()
  ))
  await page.goto(accountUrl)
  await button(page, '이름 수정').click()
  await page.getByLabel('이름', { exact: true }).fill('강연자')
  await button(page, '저장').click()
  await expect(page.getByText(/이름을 저장하지 못했습니다/)).toBeVisible()
  await expect(page).toHaveURL(accountUrl)
  state.user = null
  await button(page, '저장').click()
  await expect(page).toHaveURL('/login?returnTo=%2Fhost%2Fprofile')
})

for (const action of ['이름 저장', '탈퇴 안내', '탈퇴 확정']) {
  test(`다른 탭에서 계정이 바뀌면 ${action} 요청을 중단하고 새 계정 프로필을 읽는다`, async ({ page, context }) => {
    const state = await setup(context)
    await page.goto(accountUrl)
    await expect(button(page, '마이페이지 · 김강연')).toBeVisible()
    await page.evaluate(() => sessionStorage.setItem('react:room-draft:v1', JSON.stringify({ userId: 1, title: '이전 계정 초안' })))
    if (action === '이름 저장') {
      await button(page, '이름 수정').click()
      await page.getByLabel('이름', { exact: true }).fill('이전 계정이 입력한 이름')
    } else if (action === '탈퇴 확정') {
      await button(page, '탈퇴 안내 보기').click()
      await page.getByLabel('현재 비밀번호').fill('correct')
    }
    state.user = { userId: 2, name: '다른 강연자', email: 'other@example.test', hasAvatar: false }
    await button(page, { '이름 저장': '저장', '탈퇴 안내': '탈퇴 안내 보기', '탈퇴 확정': '계정과 강연 기록 영구 삭제' }[action]).click()
    await expect(button(page, '마이페이지 · 다른 강연자')).toBeVisible()
    await expect(page.getByText('other@example.test')).toBeVisible()
    await expect(page.getByRole('dialog')).toHaveCount(0)
    await expect(page.getByRole('textbox')).toHaveCount(0)
    expect(state.posts).toBe(0)
    expect(await page.evaluate(() => JSON.parse(sessionStorage.getItem('react:room-draft:v1')).title)).toBe('이전 계정 초안')
  })
}
