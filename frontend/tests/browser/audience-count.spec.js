import { expect, test } from '@playwright/test'
import { roomId, setupUnderstanding } from './understanding-fixture.js'

const topic = `/topic/rooms/${roomId}/status`

test('강연자 화면 상단에 지금 접속 중인 청중 수를 표시한다', async ({ page, context }) => {
  const room = await setupUnderstanding(page, context)
  await page.route(`**/api/v1/rooms/${roomId}/confusion-signals`, route =>
    route.fulfill({ json: { data: { roomId, count: 0, revision: 0 } } }))
  await page.goto(`/host/rooms/${roomId}`)
  const indicator = page.getByRole('banner').getByText(/^청중 /)
  await expect(indicator).toHaveText('청중 확인 중')
  await expect.poll(() => room.subscribed.has(topic)).toBe(true)

  // 다른 방 인원과 형식이 잘못된 값은 건너뛴다.
  room.push[topic]({ type: 'AUDIENCE_COUNT_UPDATED', data: { roomId: roomId + 1, count: 9 } })
  room.push[topic]({ type: 'AUDIENCE_COUNT_UPDATED', data: { roomId, count: -1 } })
  room.push[topic]({ type: 'AUDIENCE_COUNT_UPDATED', data: { roomId, count: 12 } })
  await expect(indicator).toHaveText('청중 12명')
  room.push[topic]({ type: 'AUDIENCE_COUNT_UPDATED', data: { roomId, count: 0 } })
  await expect(indicator).toHaveText('청중 0명')

  // 연결이 끊긴 동안에는 오래된 인원을 보여 주지 않는다.
  await context.setOffline(true)
  await expect(indicator).toHaveText('청중 연결 확인 중')
})
