import { test, expect } from '@playwright/test'

test('데모 질문 및 요청 완료 상태는 완료, 취소, 재완료 순서로 갱신된다', async ({ page }) => {
  await page.goto('/host/rooms/9999')
  await expect(page.getByRole('link', { name: '회고 보고서 보기' })).toBeVisible()

  const result = await page.evaluate(async () => {
    const list = await fetch('/api/v1/rooms/9999/ai/question-groups?answerStatus=UNANSWERED')
      .then(response => response.json())
    const group = list.data.questionGroups[0]
    const update = async answered => {
      const response = await fetch(
        `/api/v1/rooms/9999/ai/topic-groups/${group.topicGroupId}/answer-status`,
        {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ answered }),
        },
      )
      return { status: response.status, body: await response.json() }
    }

    return {
      group,
      completed: await update(true),
      cancelled: await update(false),
      completedAgain: await update(true),
      missing: await fetch('/api/v1/rooms/9999/ai/topic-groups/999999/answer-status', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ answered: true }),
      }).then(async response => ({ status: response.status, body: await response.json() })),
    }
  })

  expect(result.completed.status).toBe(200)
  expect(result.completed.body.data).toMatchObject({
    topicGroupId: result.group.topicGroupId,
    category: result.group.category,
    answerStatus: 'ANSWERED',
  })
  expect(result.cancelled.body.data).toMatchObject({
    category: result.group.category,
    answerStatus: 'UNANSWERED',
    answeredAt: null,
  })
  expect(result.completedAgain.body.data).toMatchObject({
    category: result.group.category,
    answerStatus: 'ANSWERED',
  })
  expect(result.missing).toMatchObject({
    status: 404,
    body: { code: 'NOT_FOUND' },
  })
})
