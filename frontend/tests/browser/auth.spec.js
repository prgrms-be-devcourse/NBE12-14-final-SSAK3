import { test, expect } from '@playwright/test'

async function setup(page) {
  const state = { authenticated: false, meError: 0, meCalls: 0, signup: 'ok', send: 'ok', login: 'ok', logout: 'ok', posts: [] }
  await page.route('**/api/v1/**', async route => {
    const req = route.request(), path = new URL(req.url()).pathname
    const ok = data => route.fulfill({ json: { data } })
    const fail = (status, code) => route.fulfill({ status, json: { code } })
    if (path.endsWith('/csrf')) return ok({ headerName: 'X-CSRF-TOKEN', token: 'test' })
    if (path.endsWith('/me')) {
      state.meCalls++
      return state.meError ? fail(state.meError, 'ERROR')
        : state.authenticated ? ok({ userId: 1, name: '강연자' }) : fail(401, 'UNAUTHENTICATED')
    }
    if (req.method() === 'POST') {
      expect(req.headers()['x-csrf-token']).toBe('test')
      state.posts.push({ path, body: req.postDataJSON() })
    }
    if (path.endsWith('/email/send')) {
      if (state.send === 'duplicate') return fail(409, 'EMAIL_ALREADY_EXISTS')
      if (state.send === 'unavailable') return fail(503, 'MAIL_UNAVAILABLE')
      return ok({})
    }
    if (path.endsWith('/email/verify')) {
      return req.postDataJSON().code === '123456' ? ok({ verificationToken: 'email-proof' }) : fail(400, 'INVALID_EMAIL_VERIFICATION')
    }
    if (path.endsWith('/signup')) {
      if (state.signup === 'lost') return route.abort()
      if (state.signup === 'duplicate') return fail(409, 'EMAIL_ALREADY_EXISTS')
      if (state.signup === 'expired') return fail(400, 'INVALID_EMAIL_VERIFICATION')
      return ok({ userId: 1 })
    }
    if (path.endsWith('/login')) {
      if (state.login === 'wrong') return fail(401, 'INVALID_CREDENTIALS')
      state.authenticated = true; return ok({ authenticated: true })
    }
    if (path.endsWith('/logout')) {
      if (state.logout === 'lost') return route.abort()
      state.authenticated = false; return route.fulfill({ status: 204 })
    }
    if (path.endsWith('/rooms/home')) return ok({ liveRooms: [], readyRooms: { rooms: [], nextCursor: null } })
    if (path.endsWith('/rooms/10')) return ok({ roomId: 10, title: '내 강연', status: 'ENDED', createdAt: '2026-11-19T01:00:00Z' })
    if (path.endsWith('/ai/analyses')) return ok({ roomId: 10, analyses: [] })
    if (path === '/api/v1/rooms/10/messages') return ok({ messages: [], nextCursor: null, hasNext: false })
    return fail(404, 'NOT_FOUND')
  })
  return state
}
async function fillSignup(page) {
  await page.getByLabel('이름', { exact: true }).fill('강연자')
  await page.getByLabel('이메일', { exact: true }).fill('host@example.com')
  await page.getByLabel('비밀번호', { exact: true }).fill('password123')
  await page.getByLabel('비밀번호 확인').fill('password123')
}
async function verifyEmail(page) {
  await page.getByRole('button', { name: '인증번호 받기' }).click()
  await page.getByLabel('인증번호', { exact: true }).fill('123456')
  await page.getByRole('button', { name: '인증 확인' }).click()
  await expect(page.getByText('인증 완료', { exact: true })).toBeVisible()
}
async function consent(page) {
  await page.getByRole('checkbox', { name: /서비스 이용약관/ }).check()
  await page.getByRole('checkbox', { name: /개인정보 수집·이용 동의/ }).check()
}
async function submitLogin(page) {
  await page.getByLabel('이메일', { exact: true }).fill('host@example.com')
  await page.getByLabel('비밀번호', { exact: true }).fill('password123')
  await page.getByRole('button', { name: '로그인', exact: true }).click()
}

test('signup hands only email to login and retains return target without automatic login', async ({ page }) => {
  const state = await setup(page)
  await page.goto('/signup?returnTo=%2Fhost%2Frooms%2F10')
  await fillSignup(page)
  await verifyEmail(page)
  await consent(page)
  await page.getByRole('button', { name: '회원가입', exact: true }).dblclick()
  await expect(page).toHaveURL(/\/login\?returnTo=/)
  await expect(page.getByText('가입이 완료되었습니다. 로그인해 주세요.')).toBeVisible()
  await expect(page.getByLabel('이메일')).toHaveValue('host@example.com')
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue('')
  expect(state.posts).toHaveLength(3)
  expect(state.posts[0]).toEqual({ path: '/api/v1/auth/email/send', body: { email: 'host@example.com' } })
  expect(state.posts[1]).toEqual({ path: '/api/v1/auth/email/verify', body: { email: 'host@example.com', code: '123456' } })
  expect(state.posts[2].body).toEqual({ email: 'host@example.com', name: '강연자', password: 'password123',
    verificationToken: 'email-proof', termsVersion: '2026-12-02', privacyVersion: '2026-12-02' })
  const persisted = await page.evaluate(() => JSON.stringify({ history: history.state, local: { ...localStorage }, session: { ...sessionStorage } }))
  expect(persisted).not.toContain('password123')
  expect(persisted).not.toContain('email-proof')
  await submitLogin(page)
  await expect(page).toHaveURL(/\/host\/rooms\/10$/)
  await expect(page.getByRole('heading', { name: '내 강연' })).toBeVisible()
})

test('blur validation, correction and submit focus do not send invalid inputs', async ({ page }) => {
  const state = await setup(page)
  await page.goto('/signup')
  await expect(page.locator('[aria-invalid=true]')).toHaveCount(0)
  await page.getByLabel('이메일').fill('abc')
  await page.getByLabel('비밀번호', { exact: true }).focus()
  await expect(page.getByText('이메일 형식을 확인해 주세요.')).toBeVisible()
  await page.getByLabel('이메일').fill('host@example.com')
  await expect(page.getByText('이메일 형식을 확인해 주세요.')).toHaveCount(0)
  await page.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(page.getByLabel('이름')).toBeFocused()
  expect(state.posts).toHaveLength(0)
})

test('requesting a verification code checks for duplicate email and offers login', async ({ page }) => {
  const state = await setup(page); state.send = 'duplicate'
  await page.goto('/signup'); await fillSignup(page)
  await page.getByRole('button', { name: '인증번호 받기' }).click()
  await expect(page.getByText('이미 가입된 이메일입니다.')).toBeVisible()
  await page.getByRole('button', { name: '이 이메일로 로그인' }).click()
  await expect(page.getByLabel('이메일')).toHaveValue('host@example.com')
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue('')
})

test('lost signup response retains inputs, warns and never automatically resends', async ({ page }) => {
  const state = await setup(page); state.signup = 'lost'
  await page.goto('/signup'); await fillSignup(page)
  await verifyEmail(page)
  await consent(page)
  await page.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(page.getByText('가입 여부를 확인하지 못했습니다.')).toBeVisible()
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue('password123')
  expect(state.posts).toHaveLength(3)
  await page.getByRole('button', { name: '로그인으로 확인' }).click()
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue('')
  expect(state.posts).toHaveLength(3)
})

test('signup requires verification for the current email and both agreements', async ({ page }) => {
  const state = await setup(page)
  await page.goto('/signup'); await fillSignup(page)
  const submit = page.getByRole('button', { name: '회원가입', exact: true })
  await submit.click()
  await expect(page.getByText('이메일 인증을 먼저 진행해 주세요.')).toBeVisible()
  await verifyEmail(page)
  await page.getByLabel('이메일', { exact: true }).fill('other@example.com')
  await expect(page.getByText('인증 완료', { exact: true })).toHaveCount(0)
  await verifyEmail(page)
  await page.getByRole('button', { name: '서비스 이용약관 내용 보기' }).click()
  await expect(page.getByText(/강연자는 RE:ACT에서 강연방/)).toBeVisible()
  await page.getByRole('button', { name: '개인정보 수집·이용 동의 내용 보기' }).click()
  await page.getByText('음성 전사·저장 안내', { exact: true }).click()
  await expect(page.getByText(/RE:ACT 서버는 원음 파일을 저장하지 않습니다/)).toBeVisible()
  await expect(page.getByText(/서버의 전사 기록은 강연 종료 후에도 보관/)).toBeVisible()
  await page.getByRole('checkbox', { name: /서비스 이용약관/ }).check()
  await submit.click()
  await expect(page.getByRole('checkbox', { name: /개인정보/ })).toBeFocused()
  expect(state.posts.filter(post => post.path.endsWith('/signup'))).toHaveLength(0)
})

test('failed delivery, incorrect code and expired proof can be retried', async ({ page }) => {
  const state = await setup(page); state.send = 'unavailable'
  await page.goto('/signup'); await fillSignup(page)
  const send = page.getByRole('button', { name: '인증번호 받기' })
  await send.click()
  await expect(page.getByText(/현재 인증 메일을 보낼 수 없습니다/)).toBeVisible()
  state.send = 'ok'
  await send.click()
  await page.getByLabel('인증번호', { exact: true }).fill('999999')
  await page.getByRole('button', { name: '인증 확인' }).click()
  await expect(page.getByText(/인증번호가 일치하지 않거나 만료/)).toBeVisible()
  await page.getByLabel('인증번호', { exact: true }).fill('123456')
  await page.getByRole('button', { name: '인증 확인' }).click()
  await expect(page.getByText('인증 완료', { exact: true })).toBeVisible()
  await consent(page)
  state.signup = 'expired'
  await page.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(page.getByText(/이메일 인증이 만료/)).toBeVisible()
  await expect(send).toBeFocused()
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue('password123')
})

test('incorrect credentials retain form, successful retry uses default destination', async ({ page }) => {
  const state = await setup(page); state.login = 'wrong'
  await page.goto('/login'); await submitLogin(page)
  await expect(page.getByText('이메일 또는 비밀번호를 확인해 주세요.')).toBeVisible()
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveValue('password123')
  state.login = 'ok'
  await page.getByRole('button', { name: '로그인', exact: true }).click()
  await expect(page).toHaveURL(/\/host\/rooms$/)
})

test('password visibility toggle preserves input without submitting the form', async ({ page }) => {
  const state = await setup(page)
  await page.goto('/login')
  const input = page.getByLabel('비밀번호', { exact: true })
  const toggle = page.getByRole('button', { name: '입력한 암호 표시' })
  await input.fill('password123')
  await toggle.click()
  await expect(input).toHaveAttribute('type', 'text')
  await toggle.click()
  await expect(input).toHaveAttribute('type', 'password')
  await expect(input).toHaveValue('password123')
  expect(state.posts).toHaveLength(0)
})

test('session check connection failure is not treated as signed-out; retry can redirect signed-in user', async ({ page }) => {
  const state = await setup(page); state.meError = 500
  await page.goto('/login?returnTo=https://example.com')
  await expect(page.getByText('로그인 상태를 확인하지 못했습니다. 서버 연결을 확인해 주세요.')).toBeVisible()
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveCount(0)
  state.meError = 0; state.authenticated = true
  await page.getByRole('button', { name: '다시 확인' }).click()
  await expect(page).toHaveURL(/\/host\/rooms$/)
})

test('logout confirmation and connection failure preserve draft until logout succeeds', async ({ page }) => {
  const state = await setup(page); state.authenticated = true
  await page.goto('/host/rooms/new')
  await page.getByLabel('강연 제목').fill('초안')
  page.once('dialog', dialog => dialog.dismiss())
  await page.getByRole('button', { name: '로그아웃' }).click()
  expect(state.posts).toHaveLength(0)
  state.logout = 'lost'
  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '로그아웃' }).click()
  await expect(page.getByText('로그아웃 결과를 확인하지 못했습니다. 연결 상태를 확인하고 다시 시도해 주세요.')).toBeVisible()
  await expect(page.getByLabel('강연 제목')).toHaveValue('초안')
  state.logout = 'ok'
  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: '로그아웃' }).click()
  await expect(page).toHaveURL(/\/login$/)
  expect(await page.evaluate(() => sessionStorage.getItem('react:room-draft:v1'))).toBeNull()
})

test('auth pages fit mobile and use the agreed font', async ({ page }, testInfo) => {
  await setup(page)
  await page.goto('/login')
  await expect(page.getByLabel('이메일')).toBeVisible()
  await page.evaluate(() => document.fonts.ready)
  expect(await page.locator('.auth-app').evaluate(node => getComputedStyle(node).fontFamily)).toContain('Pretendard')
  await page.screenshot({ path: testInfo.outputPath('login-desktop.png'), fullPage: true })
  await page.setViewportSize({ width: 390, height: 844 })
  await page.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(page.getByLabel('비밀번호 확인')).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.screenshot({ path: testInfo.outputPath('signup-mobile.png'), fullPage: true })
})

for (const signedIn of [false, true]) test(`home is public and the studio opens for the current session: ${signedIn}`, async ({ page }) => {
  const state = await setup(page); state.authenticated = signedIn
  await page.goto('/')
  await expect(page.getByRole('heading', { level: 1, name: /대화로 바꾸다/ })).toBeVisible()
  await expect(page).toHaveURL('/')
  const studio = page.getByRole('main').getByRole('link', { name: /강연자 스튜디오/ }).first()
  await expect(studio).toHaveAttribute('href', '/studio')
  expect(state.meCalls).toBe(0)
  await studio.click()
  await expect(page).toHaveURL(signedIn ? /\/host\/rooms$/ : /\/login$/)
  await expect(page.getByText('강연자 STT 연결 확인')).toHaveCount(0)
  if (signedIn) await expect(page.getByRole('heading', { name: '강연자 홈', exact: true })).toBeVisible()
  else await expect(page.getByLabel('이메일')).toBeVisible()
})

test('studio connection failure stays on entry and retries without assuming signed-out', async ({ page }) => {
  const state = await setup(page); state.meError = 500
  await page.goto('/studio')
  await expect(page.getByText('로그인 상태를 확인하지 못했습니다. 서버 연결을 확인해 주세요.')).toBeVisible()
  await expect(page).toHaveURL('/studio')
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveCount(0)
  state.meError = 0; state.authenticated = true
  await page.getByRole('button', { name: '다시 확인' }).click()
  await expect(page).toHaveURL(/\/host\/rooms$/)
})

test('unknown route returns to the public home', async ({ page }) => {
  const state = await setup(page)
  await page.goto('/not-a-page')
  await expect(page).toHaveURL('/')
  await expect(page.getByRole('heading', { level: 1, name: /대화로 바꾸다/ })).toBeVisible()
  expect(state.meCalls).toBe(0)
  await expect(page.getByText('강연자 STT 연결 확인')).toHaveCount(0)
})
