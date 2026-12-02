import { test, expect } from '@playwright/test'
import { setupHostRoom } from './host-room-fixture.js'

const roomUrl = '/host/rooms/10'

test('새 질문 알림과 서버 답변 완료 상태를 연결하고 새로고침 후에도 유지한다', async ({
                                                            page,
                                                            context,
                                                        }) => {
    const { recording } = await setupHostRoom(context)

    const question = {
        topicGroupId: 401,
        analysisId: 301,
        topic: 'Redis 캐시 만료 방식',
        summary: '청중이 캐시 만료 방식에 대해 질문했습니다.',
        messageCount: 1,
        windowEndAt: '2026-11-19T01:00:30Z',
    category: 'QUESTION',
        answerStatus: 'UNANSWERED',
        answeredAt: null,
    }

    let analyses = []
    let questions = []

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
                    analyses,
                })
            }

            if (path === '/question-groups') {
                const status = url.searchParams.get('answerStatus')

                return ok({
                    roomId: 10,
                    questionGroups: questions.filter(
                        item => item.answerStatus === status,
                    ),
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

    await page.goto(roomUrl)

    const panel = page.getByRole('region', {
    name: 'AI 질문·의견 분석',
    })

    await expect(panel.getByText(
        '현재 확인할 질문, 요청이나 의견이 없습니다.',
    )).toBeVisible()

    // 강연 도중 새로운 질문 분석이 완료된 상황을 만든다.
    questions = [question]

    analyses = [{
        analysisId: 301,
        status: 'COMPLETED',
        windowStartAt: '2026-11-19T01:00:00Z',
        windowEndAt: '2026-11-19T01:00:30Z',
        completedAt: '2026-11-19T01:00:35Z',
        topicGroups: [{
            topicGroupId: 401,
            topic: question.topic,
            summary: question.summary,
            category: 'QUESTION',
            messageCount: 1,
            sourceMessageIds: [1],
        }],
    }]

    await expect(panel.getByText(
        '새로운 질문 또는 요청이 확인되었습니다.',
    )).toBeVisible({
        timeout: 15000,
    })

    await panel.getByRole('button', {
        name: '확인하기 →',
        exact: true,
    }).click()

    const card = panel.locator('.rl-topic').filter({
        has: page.getByRole('heading', {
            name: question.topic,
            exact: true,
        }),
    })

    await expect(card).toBeVisible()

    // 알림을 누르면 그 질문 카드로 이동해 잠시 강조하고 원문을 바로 펼친다.
    await expect(card).toHaveClass(/rl-topic-flash/)
    await expect(card).toBeFocused()

    await expect(card.getByText(
        'Redis 캐시는 언제 만료되나요?',
    )).toBeVisible()

    await card.getByRole('button', {
        name: '답변 완료',
        exact: true,
    }).click()

    await expect(card).toHaveCount(0)

    expect(writes).toEqual([true])

    const tabs = panel.getByRole('navigation', {
        name: '질문 및 요청 확인 상태',
    })

    await tabs.getByRole('button', {
        name: /^확인 완료/,
    }).click()

    await expect(card).toBeVisible()

    await expect(card.getByRole('button', {
        name: '확인 취소',
        exact: true,
    })).toBeVisible()

    // 서버에 저장된 답변 완료 상태가 새로고침 후에도 유지된다.
    await page.reload()

    await expect(panel.getByText(
        '현재 확인할 질문, 요청이나 의견이 없습니다.',
    )).toBeVisible()

    await tabs.getByRole('button', {
        name: /^확인 완료/,
    }).click()

    await expect(card).toBeVisible()

    await card.getByRole('button', {
        name: '확인 취소',
        exact: true,
    }).click()

    await expect(card).toHaveCount(0)

    await tabs.getByRole('button', {
        name: /^확인 필요/,
    }).click()

    await expect(card.getByRole('button', {
        name: '답변 완료',
        exact: true,
    })).toBeVisible()

    expect(writes).toEqual([true, false])
})

test('요청과 혼합 항목도 실제 category로 표시하고 서버 완료 상태를 저장한다', async ({ page, context }) => {
    const { recording } = await setupHostRoom(context)
    const items = [
        { topicGroupId: 501, analysisId: 401, topic: '코드 예제 요청', summary: '예제를 요청했습니다.', category: 'REQUEST' },
        { topicGroupId: 502, analysisId: 401, topic: '질문과 요청', summary: '질문과 요청이 함께 있습니다.', category: 'MIXED' },
    ].map(item => ({ ...item, messageCount: 1, windowEndAt: '2026-11-19T01:00:30Z', answerStatus: 'UNANSWERED', answeredAt: null }))
    const writes = []

    await context.route(url => url.pathname.startsWith('/api/v1/rooms/10/ai/'), async route => {
        const req = route.request()
        const url = new URL(req.url())
        const path = url.pathname.replace('/api/v1/rooms/10/ai', '')
        const ok = data => route.fulfill({ json: { data } })
        if (path === '/analyses') return ok({ roomId: 10, analyses: [{
            analysisId: 401, status: 'COMPLETED', windowStartAt: '2026-11-19T01:00:00Z', windowEndAt: '2026-11-19T01:00:30Z',
            completedAt: '2026-11-19T01:00:35Z', topicGroups: items.map(item => ({ ...item, sourceMessageIds: [] })),
        }] })
        if (path === '/question-groups') return ok({ roomId: 10, nextCursor: null,
            questionGroups: items.filter(item => item.answerStatus === url.searchParams.get('answerStatus')) })
        const match = /^\/topic-groups\/(\d+)\/answer-status$/.exec(path)
        if (match) {
            expect(req.method()).toBe('PUT')
            expect(req.headers()['x-csrf-token']).toBe(recording.csrfToken)
            const item = items.find(candidate => candidate.topicGroupId === Number(match[1]))
            item.answerStatus = req.postDataJSON().answered ? 'ANSWERED' : 'UNANSWERED'
            writes.push({ id: item.topicGroupId, category: item.category })
            return ok(item)
        }
        return route.fallback()
    })

    await page.goto(roomUrl)
    const panel = page.getByRole('region', { name: 'AI 질문·의견 분석' })
    await expect(panel.getByRole('heading', { name: '코드 예제 요청' })).toBeVisible()
    await expect(panel.getByRole('heading', { name: '질문과 요청' })).toBeVisible()
    await expect(panel.locator('.rl-category')).toHaveText(['요청·제안', '혼합'])

    for (const item of items) {
        const card = panel.locator(`#rl-topic-${item.topicGroupId}`)
        await card.getByRole('button', { name: '확인 완료', exact: true }).click()
        await expect(card).toHaveCount(0)
    }

    expect(writes).toEqual([
        { id: 501, category: 'REQUEST' },
        { id: 502, category: 'MIXED' },
    ])
})
