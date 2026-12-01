import { expect, test } from '@playwright/test'

test.use({ viewport: { width: 375, height: 760 }, reducedMotion: 'reduce' })

test('소개 화면에서 백엔드 없이 질문, 이해도 체크, 회고 보고서를 체험할 수 있다', async ({ page }) => {
  const backendAttempts = []
  const isBackend = url => /^\/(api|ws)(\/|$)/.test(url.pathname)
  await page.route(isBackend, route => {
    backendAttempts.push(route.request().url())
    return route.abort()
  })
  await page.routeWebSocket(isBackend, socket => {
    backendAttempts.push(socket.url())
    return socket.close()
  })

  await page.goto('/preview/home')
  const main = page.getByRole('main')
  await expect(main.getByRole('link', { name: /강연자 스튜디오/ }).first()).toHaveAttribute('href', '/studio')
  await expect(main.getByRole('link', { name: /청중으로 참여하기/ }).first()).toHaveAttribute('href', '/join')
  const open = page.getByRole('article').getByRole('button', { name: '실시간 질문 체험하기' })
  await open.click()
  const dialog = page.getByRole('dialog', { name: '강연 스튜디오 체험' })
  const question = '예시를 직접 만들어 봐도 되나요?'
  await dialog.getByRole('textbox', { name: '익명 질문' }).fill(question)
  await dialog.getByRole('button', { name: '질문 보내기' }).click()
  await expect(dialog.getByRole('log')).toContainText(question)

  await dialog.getByRole('tab', { name: '이해도 체크' }).click()
  const tally = dialog.getByRole('status')
  const understood = dialog.getByRole('button', { name: /이해됨/ })
  const confused = dialog.getByRole('button', { name: /헷갈림/ })
  await expect(tally).toContainText('23/24명 응답')
  await understood.click()
  await expect(understood).toContainText('16명')
  await expect(tally).toContainText('24/24명 응답')
  await confused.click()
  await expect(understood).toContainText('15명')
  await expect(confused).toContainText('7명')
  await expect(tally).toContainText('24/24명 응답')

  await dialog.getByRole('tab', { name: '회고 보고서' }).click()
  await dialog.getByText('요약에 사용한 기록').click()
  await expect(dialog.getByText(/응답 23명 중 6명이/)).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(dialog).toHaveCount(0)
  await expect(open).toBeFocused()

  await page.getByRole('button', { name: '메뉴 열기' }).click()
  const menu = page.getByRole('navigation', { name: '서비스 소개 메뉴' })
  await menu.getByRole('link', { name: '주요 기능' }).click()
  await expect(page).toHaveURL('/preview/home#features')
  await expect(menu).toBeHidden()
  const card = page.getByRole('article').getByRole('button', { name: '이해도 체크 체험하기' })
  await card.click()
  await expect(dialog.getByRole('tab', { name: '이해도 체크', selected: true })).toBeVisible()
  await dialog.getByRole('button', { name: '체험 닫기' }).click()
  await expect(dialog).toHaveCount(0)
  expect(backendAttempts).toEqual([])
})
