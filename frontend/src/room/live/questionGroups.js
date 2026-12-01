import { useEffect, useRef, useState } from 'react'
import { request } from '../../stt/api.js'
import { loginFor } from '../state.js'

const UNANSWERED = 'UNANSWERED'
const ANSWERED = 'ANSWERED'
const REFRESH_INTERVAL = 30000
export const QUESTION_STATUS_EVENT = 'react:question-status'

function initialState() {
    return {
        unanswered: [],
        answered: [],
        loaded: false,
        error: false,
        saveError: '',
        busyId: null,
    }
}

function validQuestion(question, status) {
    return Number.isSafeInteger(question?.topicGroupId) &&
        question.topicGroupId > 0 &&
        question.answerStatus === status
}

// 기존 질문 목록 API의 커서를 사용하여
// 오래된 질문도 누락되지 않도록 조회한다.
export async function readQuestionGroups(
    api,
    roomId,
    answerStatus,
) {
    const base = `/rooms/${encodeURIComponent(roomId)}/ai/question-groups`
    const groups = new Map()
    const visited = new Set()

    let cursor = null

    do {
        const query = new URLSearchParams({
            answerStatus,
            limit: '50',
        })

        if (cursor !== null) {
            query.set('cursor', String(cursor))
        }

        const data = await api(`${base}?${query}`)

        if (
            String(data?.roomId) !== String(roomId) ||
            !Array.isArray(data?.questionGroups)
        ) {
            throw new Error('INVALID_QUESTION_GROUPS')
        }

        for (const question of data.questionGroups) {
            if (!validQuestion(question, answerStatus)) {
                throw new Error('INVALID_QUESTION_STATUS')
            }

            groups.set(question.topicGroupId, {
                ...question,
                category: 'QUESTION',
            })
        }

        cursor = data.nextCursor ?? null

        if (cursor !== null) {
            if (
                !Number.isSafeInteger(cursor) ||
                cursor < 1 ||
                visited.has(cursor)
            ) {
                throw new Error('INVALID_QUESTION_CURSOR')
            }

            visited.add(cursor)
        }
    } while (cursor !== null)

    return [...groups.values()]
}

export async function saveQuestionStatus(
    api,
    roomId,
    topicGroupId,
    answered,
) {
    const base = `/rooms/${encodeURIComponent(roomId)}/ai`

    const result = await api(
        `${base}/topic-groups/${topicGroupId}/answer-status`,
        {
            method: 'PUT',
            body: { answered },
        },
    )

    if (
        result?.topicGroupId !== topicGroupId ||
        ![UNANSWERED, ANSWERED].includes(result?.answerStatus)
    ) {
        throw new Error('INVALID_ANSWER_RESPONSE')
    }

    const saved = {
        ...result,
        category: 'QUESTION',
    }

    // 같은 화면의 다른 질문 목록(종료 화면의 '확인할 것' 등)이 바로 맞춰지도록 알린다.
    if (typeof window !== 'undefined') {
        window.dispatchEvent(new CustomEvent(QUESTION_STATUS_EVENT, {
            detail: { roomId: String(roomId), question: saved },
        }))
    }

    return saved
}

function sortQuestions(questions) {
    return [...questions].sort((a, b) =>
        Date.parse(a.windowEndAt) - Date.parse(b.windowEndAt) ||
        a.topicGroupId - b.topicGroupId,
    )
}

export function useQuestionGroups(roomId, enabled, analyses) {
    const [state, setState] = useState(initialState)
    const controls = useRef(null)

    // 질문이 포함된 분석 결과가 변경된 경우에만
    // 분석 조회와 별도로 질문 목록을 즉시 갱신한다.
    const signature = analyses
        .filter(analysis => analysis.status === 'COMPLETED')
        .flatMap(analysis =>
            (analysis.topicGroups || [])
                .filter(topic => topic.category === 'QUESTION')
                .map(topic => topic.topicGroupId),
        )
        .sort((a, b) => a - b)
        .join(',')

    useEffect(() => {
        setState(initialState())

        if (!enabled) return

        let active = true
        let running = false
        let writing = false
        let queued = false
        let available = false
        let version = 0

        function handleUnauthenticated(error) {
            if (error.status !== 401) return false

            available = false

            setState({
                ...initialState(),
                error: true,
            })

            loginFor(window.location.pathname)

            return true
        }

        async function refresh() {
            if (!active || document.hidden) return

            if (running || writing) {
                queued = true
                return
            }

            running = true
            queued = false

            const currentVersion = version

            try {
                const [unanswered, answered] = await Promise.all([
                    readQuestionGroups(request, roomId, UNANSWERED),
                    readQuestionGroups(request, roomId, ANSWERED),
                ])

                if (!active || currentVersion !== version) return

                const answeredIds = new Set(
                    answered.map(question => question.topicGroupId),
                )

                // 두 목록을 조회하는 사이에 상태가 바뀐 경우
                // 서로 다른 상태의 중복 질문을 반영하지 않는다.
                if (unanswered.some(question =>
                    answeredIds.has(question.topicGroupId),
                )) {
                    throw new Error('QUESTION_LIST_CHANGED')
                }

                available = true

                setState(previous => ({
                    ...previous,
                    unanswered,
                    answered,
                    loaded: true,
                    error: false,
                }))
            } catch (error) {
                if (!active || currentVersion !== version) return

                available = false

                if (handleUnauthenticated(error)) return

                if (error.status === 403 || error.status === 404) {
                    setState({
                        ...initialState(),
                        error: true,
                    })
                } else {
                    setState(previous => ({
                        ...previous,
                        error: true,
                    }))
                }
            } finally {
                running = false

                if (active && queued && !writing) {
                    queued = false
                    void refresh()
                }
            }
        }

        async function change(topicGroupId, answered) {
            if (!active || !available || writing) return false

            writing = true

            // 저장 전에 시작된 조회가 이후 도착하더라도
            // 저장 결과를 덮어쓰지 않도록 한다.
            version++

            setState(previous => ({
                ...previous,
                busyId: topicGroupId,
                saveError: '',
            }))

            try {
                const question = await saveQuestionStatus(
                    request,
                    roomId,
                    topicGroupId,
                    answered,
                )

                if (!active) return false

                const expected = answered ? ANSWERED : UNANSWERED
                const matched = question.answerStatus === expected

                setState(previous => {
                    const unanswered = previous.unanswered.filter(
                        item => item.topicGroupId !== topicGroupId,
                    )

                    const answeredQuestions = previous.answered.filter(
                        item => item.topicGroupId !== topicGroupId,
                    )

                    if (question.answerStatus === ANSWERED) {
                        answeredQuestions.push(question)
                    } else {
                        unanswered.push(question)
                    }

                    return {
                        ...previous,
                        unanswered: sortQuestions(unanswered),
                        answered: sortQuestions(answeredQuestions),
                        saveError: matched
                            ? ''
                            : '질문 상태가 변경되었습니다. 다시 확인해 주세요.',
                    }
                })

                return matched
            } catch (error) {
                if (!active) return false

                if (handleUnauthenticated(error)) return false

                setState(previous => ({
                    ...previous,
                    saveError: '저장 결과를 확인하지 못했습니다. 질문 상태를 다시 조회합니다.',
                }))

                return false
            } finally {
                writing = false

                if (active) {
                    setState(previous => ({
                        ...previous,
                        busyId: null,
                    }))

                    // 응답 유실과 다른 탭의 상태 변경을 고려해
                    // 저장 성공 여부와 관계없이 서버 상태를 재조회한다.
                    void refresh()
                }
            }
        }

        function visibilityChanged() {
            if (!document.hidden) {
                void refresh()
            }
        }

        // 같은 화면의 다른 곳에서 답변 상태를 바꾸면 서버 상태를 다시 읽는다.
        function statusChanged(event) {
            if (event.detail?.roomId === String(roomId)) {
                void refresh()
            }
        }

        controls.current = {
            refresh,
            change,
        }

        const timer = window.setInterval(
            refresh,
            REFRESH_INTERVAL,
        )

        document.addEventListener(
            'visibilitychange',
            visibilityChanged,
        )

        window.addEventListener(
            QUESTION_STATUS_EVENT,
            statusChanged,
        )

        return () => {
            active = false
            version++

            window.clearInterval(timer)

            document.removeEventListener(
                'visibilitychange',
                visibilityChanged,
            )

            window.removeEventListener(
                QUESTION_STATUS_EVENT,
                statusChanged,
            )

            controls.current = null
        }
    }, [roomId, enabled])

    useEffect(() => {
        if (enabled) {
            void controls.current?.refresh()
        }
    }, [roomId, enabled, signature])

    return {
        ...state,
        refresh: () => controls.current?.refresh(),
        change: (id, answered) =>
            controls.current?.change(id, answered),
    }
}
