import { test, expect } from '@playwright/test'
import { setupHostRoom } from './host-room-fixture.js'

test('종료된 강연에서도 질문 답변 완료 및 취소 상태를 저장한다', async ({
                                                    page,
                                                    context,
                                                }) => {
    const { recording } = await setupHostRoom(context, 'ENDED')

    const question = {
        topicGroupId: 401,
        analysisId: 301,
        topic: 'Redis 캐시 만료 방식',
        summary: '캐시 만료 방식에 대한 질문입니다.',
        messageCount: 1,
        windowEndAt: '2026-11-19T01:00:30Z',
        answerStatus: 'UNANSWERED',
        answeredAt: null,
    }

    const writes = []

    await context.route(
        url => url.pathname.startsWith('/api/v1/rooms/10/ai/'),
        async route => {
            const req = route.request()
            const url = new URL(req.url())

            const path = url.pathname.replace(
                '/api/v1/rooms/10/ai',
                '',
            )

            const ok = data => route.fulfill({
                json: { data },
            })

            if (path === '/analyses') {
                return ok({
                    roomId: 10,
                    analyses: [{
                        analysisId: 301,
                        status: 'COMPLETED',
                        windowStartAt: '2026-11-19T01:00:00Z',
                        windowEndAt: question.windowEndAt,
                        completedAt: '2026-11-19T01:00:35Z',
                        topicGroups: [{
                            topicGroupId: 401,
                            topic: question.topic,
                            summary: question.summary,
                            category: 'QUESTION',
                            messageCount: 1,
                            sourceMessageIds: [1],
                        }],
                    }],
                })
            }

            if (path === '/question-groups') {
                const status = url.searchParams.get('answerStatus')

                return ok({
                    roomId: 10,
                    questionGroups:
                        question.answerStatus === status
                            ? [question]
                            : [],
                    nextCursor: null,
                })
            }

            if (path === '/topic-groups/401/messages') {
                return ok({
                    topicGroupId: 401,
                    messages: [{
                        messageId: 1,
                        nickname: '청중',
                        content: 'Redis 캐시는 언제 만료되나요?',
                        receivedAt: '2026-11-19T01:00:10Z',
                    }],
                })
            }

            if (path === '/topic-groups/401/answer-status') {
                expect(req.method()).toBe('PUT')

                expect(
                    req.headers()['x-csrf-token'],
                ).toBe(recording.csrfToken)

                const { answered } = req.postDataJSON()

                writes.push(answered)

                question.answerStatus = answered
                    ? 'ANSWERED'
                    : 'UNANSWERED'

                question.answeredAt = answered
                    ? '2026-11-19T01:01:00Z'
                    : null

                return ok(question)
            }

            return route.fallback()
        },
    )

    await page.goto('/host/rooms/10')

    // 종료 화면은 질문 답변 관리 탭부터 연다.
    await expect(page.getByRole('heading', {
        name: '질문 답변 관리',
        exact: true,
    })).toBeVisible()

    const navigation = page.getByRole('navigation', {
        name: '종료 강연 AI 관리',
    })

    await navigation.getByRole('button', {
        name: '질문 답변 관리',
        exact: true,
    }).click()

    const panel = page.getByRole('region', {
        name: '종료된 강연 질문 답변 관리',
    })

    const card = panel.getByRole('article', {
        name: question.topic,
        exact: true,
    })

    await expect(card).toBeVisible()

    await card.getByRole('button', {
        name: '원문 보기',
        exact: true,
    }).click()

    await expect(card.getByText(
        'Redis 캐시는 언제 만료되나요?',
    )).toBeVisible()

    await card.getByRole('button', {
        name: '답변 완료',
        exact: true,
    }).click()

    await expect(panel.getByText(
        '미답변 질문이 없습니다.',
    )).toBeVisible()

    expect(writes).toEqual([true])

    await panel.getByRole('button', {
        name: '답변 완료 1',
        exact: true,
    }).click()

    await expect(card).toBeVisible()

    await page.reload()

    await navigation.getByRole('button', {
        name: '질문 답변 관리',
        exact: true,
    }).click()

    await panel.getByRole('button', {
        name: '답변 완료 1',
        exact: true,
    }).click()

    await card.getByRole('button', {
        name: '확인 취소',
        exact: true,
    }).click()

    await expect(panel.getByText(
        '답변 완료한 질문이 없습니다.',
    )).toBeVisible()

    await panel.getByRole('button', {
        name: '미답변 1',
        exact: true,
    }).click()

    await expect(card).toBeVisible()

    expect(writes).toEqual([true, false])

    await navigation.getByRole('button', {
        name: 'AI 분석 보기',
        exact: true,
    }).click()

    await expect(page.getByRole('heading', {
        name: 'AI 질문·의견 분석',
        exact: true,
    })).toBeVisible()
})