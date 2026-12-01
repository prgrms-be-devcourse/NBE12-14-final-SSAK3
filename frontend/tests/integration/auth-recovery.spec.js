import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import { readTestMail, signupAndLogin } from './helpers.js'

test('메일로 아이디를 확인하고 비밀번호를 한 번 변경하면 기존 세션이 종료된다', async ({ page: signedIn, browser, baseURL }) => {
  test.setTimeout(60_000)
  const email = `auth-${randomUUID()}@example.test`
  const originalPassword = randomUUID()
  const newPassword = randomUUID()
  await signupAndLogin(signedIn, email, originalPassword)
  expect((await signedIn.request.get('/api/v1/auth/me')).status()).toBe(200)

  const guest = await browser.newContext({ baseURL })
  try {
    const page = await guest.newPage()
    await page.goto('/login')
    await page.getByRole('link', { name: '아이디 찾기' }).click()
    await page.getByLabel('이메일', { exact: true }).fill(email)
    await page.getByRole('button', { name: '가입 안내 메일 받기' }).click()
    await expect(page.getByRole('status')).toContainText('가입한 주소라면')
    expect((await readTestMail(email, '가입 이메일 안내')).includes(email)).toBe(true)

    await page.getByRole('link', { name: '로그인으로 돌아가기' }).click()
    await page.getByRole('link', { name: '비밀번호 찾기' }).click()
    await page.getByLabel('이메일', { exact: true }).fill(email)
    await page.getByRole('button', { name: '재설정 링크 받기' }).click()
    await expect(page.getByRole('status')).toContainText('재설정 링크가 도착합니다')
    const message = await readTestMail(email, '비밀번호 재설정')
    const link = message.match(/https?:\/\/[^\s]+/)?.[0]
    expect(!!link, '메일에 비밀번호 재설정 링크가 있어야 합니다.').toBe(true)
    expect(new URL(link).origin, 'AUTH_PUBLIC_URL이 테스트 프론트를 가리켜야 합니다.').toBe(new URL(baseURL).origin)

    async function submitNewPassword(tab, password) {
      await tab.goto(link)
      await tab.getByLabel('새 비밀번호', { exact: true }).fill(password)
      await tab.getByLabel('새 비밀번호 확인').fill(password)
      await tab.getByRole('button', { name: '비밀번호 변경' }).click()
    }
    await submitNewPassword(page, newPassword)
    await expect(page.getByRole('status')).toContainText('비밀번호를 변경했습니다.')
    await expect.poll(async () => (await signedIn.request.get('/api/v1/auth/me')).status()).toBe(401)
    const replay = await guest.newPage()
    await submitNewPassword(replay, randomUUID())
    await expect(replay.getByRole('alert')).toContainText('재설정 링크를 사용할 수 없습니다.')

    await page.getByRole('link', { name: '로그인으로 돌아가기' }).click()
    await page.getByLabel('이메일', { exact: true }).fill(email)
    const password = page.getByLabel('비밀번호', { exact: true })
    const login = page.getByRole('button', { name: '로그인', exact: true })
    await password.fill(originalPassword)
    await login.click()
    await expect(page.getByRole('alert')).toContainText('이메일 또는 비밀번호를 확인해 주세요.')
    await password.fill(newPassword)
    await login.click()
    await expect(page).toHaveURL('/host/rooms')
    expect((await page.request.get('/api/v1/auth/me')).status()).toBe(200)
  } finally { await guest.close() }
})
