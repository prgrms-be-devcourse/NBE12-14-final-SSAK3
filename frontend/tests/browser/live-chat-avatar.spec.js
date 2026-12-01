import { test, expect } from '@playwright/test'
import { setupHostRoom } from './host-room-fixture.js'

const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkqPz/HwAEgQJ/lUgx3AAAAABJRU5ErkJggg==', 'base64')

async function setup(context, hasAvatar) {
  const { room } = await setupHostRoom(context, 'LIVE')
  room.messages = [
    { messageId: 1, sender: { type: 'HOST', id: 1, name: '문강사' }, content: '안녕하세요', receivedAt: '2026-11-19T01:10:00Z' },
    { messageId: 2, sender: { type: 'PARTICIPANT', id: 3, name: '청중3' }, content: '질문', receivedAt: '2026-11-19T01:11:00Z' },
  ]
  await context.route('**/api/v1/auth/me', route => route.fulfill({ json: { data: { userId: 1, name: '문강사', email: 'host@example.test', hasAvatar } } }))
  await context.route('**/api/v1/auth/me/avatar**', route => route.fulfill({ status: 200, contentType: 'image/png', body: png }))
}

test('강연 중 채팅에서 강연자 본인 메시지에 등록한 프로필 사진을 보여 준다', async ({ page, context }) => {
  await setup(context, true)
  await page.goto('/host/rooms/10')
  const log = page.getByRole('log', { name: '채팅 메시지' })
  await expect(log.locator('.chat-own .rl-chat-avatar img')).toHaveCount(1)
  // 청중 메시지는 사진 없이 이름 첫 글자를 쓴다.
  await expect(log.locator('li:not(.chat-own) .rl-chat-avatar')).toHaveText('청')
})

test('사진이 없으면 강연자 메시지도 이름 첫 글자를 보여 준다', async ({ page, context }) => {
  await setup(context, false)
  await page.goto('/host/rooms/10')
  const own = page.getByRole('log', { name: '채팅 메시지' }).locator('.chat-own .rl-chat-avatar')
  await expect(own).toHaveText('문')
  await expect(own.locator('img')).toHaveCount(0)
})
