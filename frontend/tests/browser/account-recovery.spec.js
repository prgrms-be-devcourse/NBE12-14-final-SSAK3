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

test('소셜 신규 가입은 제공자 세션과 이메일 인증, 약관 동의를 함께 제출한다', async ({ page }) => {
  const email = 'social@example.test'
  let completed
  await page.route('**/api/v1/**', async route => {
    const path = new URL(route.request().url()).pathname
    const data = value => route.fulfill({ json: { data: value } })
    if (path.endsWith('/csrf')) return data({ headerName: 'X-CSRF-TOKEN', token: 'test' })
    if (path.endsWith('/social/pending')) return data({ provider: 'google', name: '테스트 강연자', email, pendingToken: 'pending' })
    if (path.endsWith('/email/send')) return route.fulfill({ status: 204 })
    if (path.endsWith('/email/verify')) return data({ verificationToken: 'proof' })
    if (path.endsWith('/social/complete')) {
      completed = route.request().postDataJSON()
      return data({ returnTo: '/host/profile' })
    }
    if (path.endsWith('/me') && completed) return data({ userId: 12, name: '테스트 강연자', email, hasAvatar: false })
    return route.fulfill({ status: 401, json: { code: 'UNAUTHENTICATED' } })
  })
  await page.goto('/social-signup')
  await expect(page.getByLabel('이메일', { exact: true })).toHaveValue(email)
  await expect(page.getByLabel('비밀번호', { exact: true })).toHaveCount(0)
  await page.getByRole('button', { name: '인증번호 받기' }).click()
  await page.getByLabel('인증번호', { exact: true }).fill('123456')
  await page.getByRole('button', { name: '인증 확인' }).click()
  await expect(page.getByText('인증 완료', { exact: true })).toBeVisible()
  await page.getByRole('checkbox', { name: /서비스 이용약관/ }).check()
  await page.getByRole('checkbox', { name: /개인정보 수집/ }).check()
  await page.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(page).toHaveURL(/\/host\/profile$/)
  expect(completed).toEqual({ name: '테스트 강연자', email, pendingToken: 'pending', verificationToken: 'proof',
    termsVersion: '2026-11-30', privacyVersion: '2026-11-30' })
})
