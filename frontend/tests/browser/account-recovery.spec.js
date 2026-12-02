import { expect, test } from '@playwright/test'

test('같은 탭에서 사용한 재설정 링크를 다시 열면 새 링크를 요청할 수 있다', async ({ page }) => {
  let used = false
  await page.route('**/api/v1/auth/csrf', route => route.fulfill({ json: { data: { headerName: 'X-CSRF-TOKEN', token: 'test' } } }))
  await page.route('**/api/v1/auth/password/reset', route => {
    expect(route.request().postDataJSON()).toEqual({ token: 'once', password: 'ReplaceMe123!' })
    if (!used) {
      used = true
      return route.fulfill({ status: 204 })
    }
    return route.fulfill({ status: 400, json: { code: 'INVALID_RESET_TOKEN' } })
  })
  await page.goto('/reset-password#token=once')
  await expect(page).toHaveURL(/\/reset-password$/)
  await page.getByLabel('새 비밀번호', { exact: true }).fill('ReplaceMe123!')
  await page.getByLabel('새 비밀번호 확인').fill('ReplaceMe123!')
  await page.getByRole('button', { name: '비밀번호 변경' }).click()
  await expect(page.getByRole('status')).toContainText('비밀번호를 변경했습니다.')
  await page.evaluate(() => { window.location.hash = 'token=once' })
  await expect(page.getByLabel('새 비밀번호', { exact: true })).toHaveValue('')
  await page.getByLabel('새 비밀번호', { exact: true }).fill('ReplaceMe123!')
  await page.getByLabel('새 비밀번호 확인').fill('ReplaceMe123!')
  await page.getByRole('button', { name: '비밀번호 변경' }).click()
  await expect(page.getByRole('alert')).toContainText('새 링크를 요청')
  await page.getByRole('link', { name: '재설정 링크 다시 받기' }).click()
  await expect(page.getByRole('heading', { name: '비밀번호 찾기', exact: true })).toBeVisible()
})

async function startSocialSignup(page, provider, email, duplicate = false) {
  const state = { mailRequests: [], submissions: [], authenticated: false }
  await page.route('**/api/v1/**', async route => {
    const path = new URL(route.request().url()).pathname
    const data = value => route.fulfill({ json: { data: value } })
    if (path.endsWith('/csrf')) return data({ headerName: 'X-CSRF-TOKEN', token: 'test' })
    if (path.endsWith('/social/pending')) return data({ provider, name: '테스트 강연자', email, pendingToken: 'pending' })
    if (path.includes('/email/')) {
      state.mailRequests.push({ path, body: route.request().postDataJSON() })
      return path.endsWith('/verify') ? data({ verificationToken: 'proof' }) : route.fulfill({ status: 204 })
    }
    if (path.endsWith('/social/complete')) {
      const body = route.request().postDataJSON()
      state.submissions.push(body)
      if (duplicate && !body.email) return route.fulfill({ status: 409, json: { code: 'EMAIL_ALREADY_EXISTS' } })
      state.authenticated = true
      return data({ returnTo: '/host/profile' })
    }
    if (state.authenticated) {
      if (path.endsWith('/auth/me')) return data({ userId: 12, name: '테스트 강연자', email, hasAvatar: false })
      if (path.endsWith('/rooms/home')) return data({ liveRooms: [], readyRooms: { rooms: [], nextCursor: null } })
      if (path.endsWith('/rooms/history')) return data({ rooms: [], nextCursor: null, totalCount: 0, serverTime: '2026-12-02T00:00:00Z' })
    }
    return route.fulfill({ status: 401, json: { code: 'UNAUTHENTICATED' } })
  })
  await page.goto('/social-signup')
  return state
}

const socialSignupBody = { name: '테스트 강연자', pendingToken: 'pending', termsVersion: '2026-12-02', privacyVersion: '2026-12-02' }

async function acceptTerms(page) {
  await page.getByRole('checkbox', { name: /서비스 이용약관/ }).check()
  await page.getByRole('checkbox', { name: /개인정보 수집/ }).check()
}

for (const provider of ['google', 'naver']) test(`${provider}에서 받은 이메일로 약관에 동의하면 바로 가입할 수 있다`, async ({ page }) => {
  const email = 'social@example.test'
  const state = await startSocialSignup(page, provider, email)
  const address = page.getByLabel('이메일', { exact: true })
  await expect(address).toHaveValue(email)
  await expect(address).not.toBeEditable()
  await expect(page.getByRole('button', { name: '인증번호 받기' })).toHaveCount(0)
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveCount(0)
  await page.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(page.getByRole('checkbox', { name: /서비스 이용약관/ })).toBeFocused()
  expect(state.submissions).toHaveLength(0)
  await acceptTerms(page)
  await page.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(page.getByRole('heading', { name: '나의 강연 활동', exact: true })).toBeVisible()
  await expect(page).toHaveURL(/\/host\/profile$/)
  expect(state.submissions).toEqual([socialSignupBody])
  expect(state.mailRequests).toEqual([])
})

for (const duplicate of [false, true]) test(`제공자 이메일 ${duplicate ? '중복' : '누락'} 시 직접 입력한 주소는 인증 후 가입한다`, async ({ page }) => {
  const state = await startSocialSignup(page, 'naver', duplicate ? 'taken@example.test' : '', duplicate)
  await acceptTerms(page)
  const signup = page.getByRole('button', { name: '회원가입', exact: true })
  if (duplicate) {
    await signup.click()
    await expect(page.getByRole('button', { name: '기존 가입 방법으로 로그인' })).toBeVisible()
    await page.getByRole('button', { name: '다른 이메일로 가입' }).click()
  } else await expect(page.getByText(/소셜 계정에서 사용할 수 있는 이메일/)).toBeVisible()
  const email = 'alternate@example.test'
  await page.getByLabel('이메일', { exact: true }).fill(email)
  await signup.click()
  await expect(page.getByText('이메일 인증을 먼저 진행해 주세요.')).toBeVisible()
  expect(state.submissions).toHaveLength(duplicate ? 1 : 0)
  await page.getByRole('button', { name: '인증번호 받기' }).click()
  await page.getByLabel('인증번호', { exact: true }).fill('123456')
  await page.getByRole('button', { name: '인증 확인' }).click()
  await expect(page.getByText('인증 완료', { exact: true })).toBeVisible()
  await signup.click()
  await expect(page.getByRole('heading', { name: '나의 강연 활동', exact: true })).toBeVisible()
  await expect(page).toHaveURL(/\/host\/profile$/)
  expect(state.submissions.at(-1)).toEqual({ ...socialSignupBody, email, verificationToken: 'proof' })
  expect(state.mailRequests).toEqual([
    { path: '/api/v1/auth/email/send', body: { email } },
    { path: '/api/v1/auth/email/verify', body: { email, code: '123456' } },
  ])
})
