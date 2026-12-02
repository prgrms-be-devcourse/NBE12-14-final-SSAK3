import { expect, test } from '@playwright/test'
import { confirmRecording, installTestSpeech } from '../browser/stt-fixture.js'
import { createRoom } from './helpers.js'

// 강연 생성 → 청중 입장 → 발언·채팅·투표 → 종료 → 종료 후 차단과 기록 보존을 한 번에 확인한다.
test('강연을 종료하면 새 응답은 막히고 그때까지의 발언·채팅·투표 기록은 남는다', async ({ page: host, context, browser }) => {
  test.setTimeout(90_000)
  await installTestSpeech(context)
  const room = await createRoom(host, '강연부터 보고서까지')
  const audience = await browser.newPage({ viewport: { width: 390, height: 844 } })
  const speech = '트랜잭션은 여러 작업을 하나의 단위로 처리합니다.'
  const question = '트랜잭션 예시가 궁금합니다.'
  try {
    // 청중이 대기실에 입장한 뒤 강연이 시작된다.
    await audience.goto(room.invitation)
    await audience.getByLabel('닉네임').fill('청중 하나')
    await audience.getByRole('checkbox', { name: /음성 전사와 전사문 저장에 동의/ }).check()
    await audience.getByRole('button', { name: '입장', exact: true }).click()
    await expect(audience.getByRole('heading', { name: '강연 시작 대기 중' })).toBeVisible()
    await host.getByRole('button', { name: '강연 시작', exact: true }).click()
    await expect(audience.getByRole('heading', { name: '강연 진행 중' })).toBeVisible()

    // 강연자의 발언이 서버에 저장된다.
    const sttPath = `/api/v1/rooms/${room.roomId}/stt/sessions`
    const segmentSaved = host.waitForResponse(response => response.request().method() === 'POST'
      && new URL(response.url()).pathname.startsWith(sttPath) && response.url().endsWith('/segments'))
    await host.getByRole('button', { name: '녹음 시작', exact: true }).click()
    await confirmRecording(host)
    await expect(host.locator('.stt-live')).toHaveText('인식 중')
    await host.evaluate(text => window.testSpeech.emit(text), speech)
    expect((await segmentSaved).status()).toBe(201)

    // 청중의 질문이 강연자 화면에 전달된다.
    const chat = page => page.getByRole('region', { name: '강연 채팅' })
    await chat(audience).getByRole('textbox', { name: '메시지' }).fill(question)
    await chat(audience).getByRole('button', { name: '보내기', exact: true }).click()
    await expect(chat(host).getByText(question, { exact: true })).toBeVisible()

    // 강연자가 투표를 열고 청중이 응답한다.
    await host.getByRole('button', { name: '투표 만들기', exact: true }).click()
    const hostPoll = host.getByRole('dialog', { name: '투표 및 결과' })
    await hostPoll.getByLabel('투표 질문').fill('어떤 예제가 더 필요한가요?')
    await hostPoll.getByLabel('선택지 1').fill('결제 예제')
    await hostPoll.getByLabel('선택지 2').fill('예약 예제')
    const created = host.waitForResponse(response => response.request().method() === 'POST'
      && new URL(response.url()).pathname === `/api/v1/rooms/${room.roomId}/polls`)
    await hostPoll.getByRole('button', { name: '투표 생성', exact: true }).click()
    const created201 = await created
    expect(created201.status()).toBe(201)
    const { pollId, options } = (await created201.json()).data
    await hostPoll.getByRole('button', { name: '닫기', exact: true }).click()

    const audiencePoll = audience.locator('.participation-poll')
    await audiencePoll.getByRole('radio', { name: '결제 예제' }).check()
    await audiencePoll.getByRole('button', { name: '투표 완료', exact: true }).click()
    await expect(audiencePoll.getByText('응답이 정상적으로 저장되었습니다.', { exact: true })).toBeVisible()

    // 강연을 종료하면 청중은 참여 종료 화면으로 이동하고 채팅 입력은 사라진다.
    await host.getByRole('button', { name: '강연 종료', exact: true }).click()
    await host.getByRole('dialog').getByRole('button', { name: '강연 종료' }).click()
    await expect(audience).toHaveURL(/\/participation-ended\/ended$/)
    await expect(chat(host).getByRole('textbox')).toHaveCount(0)

    // 종료 뒤에는 서버가 청중의 투표 응답 변경을 거절한다.
    const csrf = await audience.request.get('/api/v1/auth/csrf')
    const { headerName, token } = (await csrf.json()).data
    const late = await audience.request.put(`/api/v1/rooms/${room.roomId}/polls/${pollId}/responses/me`, {
      headers: { [headerName]: token }, data: { optionId: options[1].optionId },
    })
    expect(late.status()).toBe(409)

    // 보고서 요약과 별개로 종료 직후에도 실제 기록(채팅·투표·발언)이 강연자 화면에 그대로 남는다.
    // 보고서에 마지막 기록이 반영되는지는 백엔드 LectureFullFlowIntegrationTest 가 확인한다.
    // 종료 화면에서 채팅 원문은 '채팅 전체 보기'를 펼쳐야 보이고, 투표 결과는 전사 기록의 투표 표시에 남는다.
    await host.getByRole('button', { name: '채팅 전체 보기 보기' }).click()
    await expect(chat(host).getByText(question, { exact: true })).toBeVisible()
    const transcript = host.getByRole('list', { name: '강연 전사 기록' })
    await expect(transcript).toContainText(/투표.*응답 1\/1명.*결제 예제 1/)
    await expect(host.getByRole('button', { name: '저장된 발언 접기' })).toHaveAttribute('aria-expanded', 'true')
    await expect(host.getByText(speech, { exact: true })).toBeVisible()
  } finally {
    await audience.close()
  }
})
