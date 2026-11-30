import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
    readQuestionGroups,
    saveQuestionStatus,
} from '../src/room/live/questionGroups.js'

function question(id, answerStatus = 'UNANSWERED') {
    return {
        topicGroupId: id,
        analysisId: 10,
        topic: `질문 ${id}`,
        summary: '청중 질문 요약',
        messageCount: 1,
        windowEndAt: '2026-11-30T01:00:30Z',
        answerStatus,
        answeredAt: answerStatus === 'ANSWERED'
            ? '2026-11-30T01:01:00Z'
            : null,
    }
}

test('미답변 질문 목록을 커서로 끝까지 조회한다', async () => {
    const calls = []

    const api = async path => {
        calls.push(path)

        const query = new URLSearchParams(
            path.split('?')[1],
        )

        return query.has('cursor')
            ? {
                roomId: 10,
                questionGroups: [question(3)],
                nextCursor: null,
            }
            : {
                roomId: 10,
                questionGroups: [question(1), question(2)],
                nextCursor: 2,
            }
    }

    const result = await readQuestionGroups(
        api,
        10,
        'UNANSWERED',
    )

    assert.deepEqual(
        result.map(item => item.topicGroupId),
        [1, 2, 3],
    )

    assert.equal(result[0].category, 'QUESTION')

    assert.deepEqual(calls, [
        '/rooms/10/ai/question-groups?answerStatus=UNANSWERED&limit=50',
        '/rooms/10/ai/question-groups?answerStatus=UNANSWERED&limit=50&cursor=2',
    ])
})

test('답변 완료 질문을 별도로 조회한다', async () => {
    const result = await readQuestionGroups(
        async path => {
            assert.match(path, /answerStatus=ANSWERED/)

            return {
                roomId: 10,
                questionGroups: [
                    question(1, 'ANSWERED'),
                ],
                nextCursor: null,
            }
        },
        10,
        'ANSWERED',
    )

    assert.equal(result[0].answerStatus, 'ANSWERED')
})

test('다른 강연방 응답을 거절한다', async () => {
    await assert.rejects(
        readQuestionGroups(
            async () => ({
                roomId: 11,
                questionGroups: [],
                nextCursor: null,
            }),
            10,
            'UNANSWERED',
        ),
        /INVALID_QUESTION_GROUPS/,
    )
})

test('요청한 답변 상태와 다른 목록을 거절한다', async () => {
    await assert.rejects(
        readQuestionGroups(
            async () => ({
                roomId: 10,
                questionGroups: [
                    question(1, 'ANSWERED'),
                ],
                nextCursor: null,
            }),
            10,
            'UNANSWERED',
        ),
        /INVALID_QUESTION_STATUS/,
    )
})

test('반복되는 페이지 커서를 거절한다', async () => {
    await assert.rejects(
        readQuestionGroups(
            async () => ({
                roomId: 10,
                questionGroups: [question(1)],
                nextCursor: 1,
            }),
            10,
            'UNANSWERED',
        ),
        /INVALID_QUESTION_CURSOR/,
    )
})

test('답변 완료 요청은 PUT과 answered true를 사용한다', async () => {
    const result = await saveQuestionStatus(
        async (path, options) => {
            assert.equal(
                path,
                '/rooms/10/ai/topic-groups/1/answer-status',
            )

            assert.deepEqual(options, {
                method: 'PUT',
                body: { answered: true },
            })

            return question(1, 'ANSWERED')
        },
        10,
        1,
        true,
    )

    assert.equal(result.answerStatus, 'ANSWERED')
})

test('답변 완료 취소는 answered false를 사용한다', async () => {
    const result = await saveQuestionStatus(
        async (path, options) => {
            assert.deepEqual(options, {
                method: 'PUT',
                body: { answered: false },
            })

            return question(1)
        },
        10,
        1,
        false,
    )

    assert.equal(result.answerStatus, 'UNANSWERED')
})

test('다른 질문의 저장 응답을 거절한다', async () => {
    await assert.rejects(
        saveQuestionStatus(
            async () => question(2, 'ANSWERED'),
            10,
            1,
            true,
        ),
        /INVALID_ANSWER_RESPONSE/,
    )
})
