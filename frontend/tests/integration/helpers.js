import { randomUUID } from 'node:crypto'
import { expect } from '@playwright/test'

export async function readTestMail(email, subject) {
  const mailpit = process.env.TEST_MAILPIT_URL || 'http://127.0.0.1:8025'
  let messageId
  await expect.poll(async () => {
    const url = new URL('/api/v1/search', mailpit)
    url.searchParams.set('query', `to:${email}`)
    const search = await fetch(url)
    if (!search.ok) throw new Error(`Mailpit 검색 실패 (HTTP ${search.status})`)
    const { messages } = await search.json()
    messageId = messages.find(message => message.Subject === `[RE:ACT] ${subject}`
      && message.To.some(recipient => recipient.Address === email))?.ID
    return !!messageId
  }, { timeout: 10_000, message: '테스트 수신 주소로 보낸 메일을 확인합니다.' }).toBe(true)
  const message = await fetch(new URL(`/api/v1/message/${encodeURIComponent(messageId)}`, mailpit))
  if (!message.ok) throw new Error(`Mailpit 메일 조회 실패 (HTTP ${message.status})`)
  return (await message.json()).Text
}

async function verifySignupEmail(page, email) {
  await page.getByRole('button', { name: '인증번호 받기' }).click()
  const input = page.getByLabel('인증번호', { exact: true })
  await expect(input).toBeVisible()
  const message = await readTestMail(email, '회원가입 이메일 인증')
  const code = message.match(/\b\d{6}\b/)?.[0]
  expect(!!code, '인증 메일에 6자리 인증번호가 있어야 합니다.').toBe(true)
  await input.fill(code)
  await page.getByRole('button', { name: '인증 확인' }).click()
  await expect(page.getByText('인증 완료', { exact: true })).toBeVisible()
}

export async function signupAndLogin(host, email, password) {
  await host.goto('/signup')
  await host.getByLabel('이름', { exact: true }).fill('테스트 강연자')
  await host.getByLabel('이메일').fill(email)
  await host.getByLabel('비밀번호', { exact: true }).fill(password)
  await host.getByLabel('비밀번호 확인').fill(password)
  await verifySignupEmail(host, email)
  await host.getByRole('checkbox', { name: /서비스 이용약관/ }).check()
  await host.getByRole('checkbox', { name: /개인정보 수집·이용 동의/ }).check()
  await host.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(host).toHaveURL(/\/login$/)
  await host.getByLabel('비밀번호', { exact: true }).fill(password)
  await host.getByRole('button', { name: '로그인', exact: true }).click()
  await expect(host).toHaveURL('/host/rooms')
}

export async function createRoom(host, title, { email = `room-${randomUUID()}@example.test`, password = randomUUID() } = {}) {
  await signupAndLogin(host, email, password)
  await host.getByRole('link', { name: '새 강연방 만들기', exact: true }).click()
  await host.getByLabel('강연 제목').fill(title)
  await host.getByRole('button', { name: '강연방 만들기' }).click()
  await expect(host).toHaveURL(/\/host\/rooms\/\d+$/)
  const roomId = Number(new URL(host.url()).pathname.split('/').pop())
  await expect(host.getByRole('heading', { name: title, exact: true })).toBeVisible()
  if (host.viewportSize().width <= 760) {
    await host.getByRole('button', { name: '메뉴 열기', exact: true }).click()
  }
  await host.getByRole('button', { name: '청중 초대', exact: true }).click()
  const link = host.getByLabel('참여 링크')
  await expect(link).toBeVisible()
  const invitation = await link.inputValue()
  await host.getByRole('button', { name: '청중 초대 닫기' }).click()
  return { roomId, invitation }
}
