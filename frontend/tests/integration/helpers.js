import { randomUUID } from 'node:crypto'
import { expect } from '@playwright/test'

export async function createRoom(host, title, { email = `room-${randomUUID()}@example.test`, password = randomUUID() } = {}) {
  await host.goto('/signup')
  await host.getByLabel('이름', { exact: true }).fill('테스트 강연자')
  await host.getByLabel('이메일').fill(email)
  await host.getByLabel('비밀번호', { exact: true }).fill(password)
  await host.getByLabel('비밀번호 확인').fill(password)
  await host.getByRole('button', { name: '회원가입', exact: true }).click()
  await expect(host).toHaveURL(/\/login$/)
  await host.getByLabel('비밀번호', { exact: true }).fill(password)
  await host.getByRole('button', { name: '로그인', exact: true }).click()
  await expect(host).toHaveURL('/host/rooms')
  await host.getByRole('link', { name: '새 강연방 만들기', exact: true }).click()
  await host.getByLabel('강연 제목').fill(title)
  await host.getByRole('button', { name: '강연방 만들기' }).click()
  await expect(host).toHaveURL(/\/host\/rooms\/\d+$/)
  const roomId = Number(new URL(host.url()).pathname.split('/').pop())
  await host.getByRole('button', { name: '청중 초대', exact: true }).click()
  const link = host.getByLabel('참여 링크')
  await expect(link).toBeVisible()
  const invitation = await link.inputValue()
  await host.getByRole('button', { name: '청중 초대 닫기' }).click()
  return { roomId, invitation }
}
