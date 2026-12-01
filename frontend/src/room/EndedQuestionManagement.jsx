import React, { useState } from 'react'
import { AudienceAnalysisPanel } from '../ai/AudienceAnalysisPanel.jsx'
import { useQuestionGroups } from './live/questionGroups.js'

const timestamp = new Intl.DateTimeFormat('ko-KR', {
    timeZone: 'Asia/Seoul',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23',
})

function formatTime(value) {
    return value && Number.isFinite(Date.parse(value))
        ? timestamp.format(new Date(value))
        : '—'
}

function QuestionCard({
                          question,
                          state,
                          actions,
                          questions,
                      }) {
    const id = question.topicGroupId
    const answered = question.answerStatus === 'ANSWERED'
    const open = state.openIds.includes(id)
    const source = state.sources[id]
    const saving = questions.busyId === id

    async function toggleAnswered() {
        const saved = await questions.change(id, !answered)

        if (saved) {
            actions.closeSources([id])
        }
    }

    return (
        <article
            className="ai-topic"
            aria-label={question.topic}
        >
            <div className="ai-topic-meta">
                <span className="ai-category">질문</span>

                <span>
                    관련 원문 {question.messageCount}건
                </span>

                <span>
                    {formatTime(question.windowEndAt)}
                </span>
            </div>

            <h4>{question.topic}</h4>

            <p className="ai-summary">
                <strong>AI 요약</strong>
                {question.summary}
            </p>

            {answered && question.answeredAt && (
                <p className="ai-meta">
                    답변 완료 · {formatTime(question.answeredAt)}
                </p>
            )}

            <div className="ended-question-actions">
                <button
                    type="button"
                    className="room-secondary"
                    aria-expanded={open}
                    aria-controls={
                        open ? `ended-question-source-${id}` : undefined
                    }
                    onClick={() => actions.toggleSource(id)}
                >
                    {open ? '원문 접기' : '원문 보기'}
                </button>

                <button
                    type="button"
                    className="room-secondary"
                    disabled={
                        !questions.loaded ||
                        questions.error ||
                        questions.busyId !== null
                    }
                    onClick={toggleAnswered}
                >
                    {saving
                        ? '저장 중…'
                        : answered
                            ? '확인 취소'
                            : '답변 완료'}
                </button>
            </div>

            {open && (
                <div
                    className="ai-sources"
                    id={`ended-question-source-${id}`}
                >
                    <h5>근거 원문 · 실제 청중 채팅</h5>

                    {(!source || source.status === 'loading') && (
                        <p role="status">
                            원문을 불러오고 있습니다.
                        </p>
                    )}

                    {source?.status === 'missing' && (
                        <p role="alert">
                            근거 원문을 찾을 수 없습니다.
                        </p>
                    )}

                    {source?.status === 'error' && (
                        <div role="alert">
                            <p>
                                원문을 불러오지 못했습니다.
                            </p>

                            <button
                                type="button"
                                className="room-secondary"
                                onClick={() => actions.retrySource(id)}
                            >
                                다시 시도
                            </button>
                        </div>
                    )}

                    {source?.status === 'ready' && (
                        source.messages.length > 0
                            ? (
                                <ul>
                                    {source.messages.map(message => (
                                        <li key={message.messageId}>
                                            <div>
                                                <strong>
                                                    {message.nickname}
                                                </strong>

                                                <time
                                                    dateTime={message.receivedAt}
                                                >
                                                    {formatTime(
                                                        message.receivedAt,
                                                    )}
                                                </time>
                                            </div>

                                            <p>{message.content}</p>
                                        </li>
                                    ))}
                                </ul>
                            )
                            : <p>표시할 근거 원문이 없습니다.</p>
                    )}
                </div>
            )}
        </article>
    )
}

function QuestionManagement({
                                roomId,
                                state,
                                actions,
                            }) {
    const [tab, setTab] = useState('waiting')

    const questions = useQuestionGroups(
        roomId,
        state.loaded && !state.fatal,
        state.analyses,
    )

    const selected = tab === 'waiting'
        ? questions.unanswered
        : questions.answered

    function changeTab(next) {
        if (next === tab) return

        actions.closeSources(state.openIds)

        setTab(next)
    }

    return (
        <section
            className="ai-panel"
            aria-label="종료된 강연 질문 답변 관리"
        >
            <div className="ai-panel-heading">
                <div>
                    <h2>질문 답변 관리</h2>

                    <p>
                        종료된 강연의 질문을 확인하고 답변 상태를 관리하세요.
                    </p>
                </div>
            </div>

            <p className="ai-meta">
                답변 완료 상태는 서버에 저장됩니다.
                실제 답변 여부는 강연자가 직접 확인합니다.
            </p>

            {state.error && (
                <div className="room-warning" role="alert">
                    <p>
                        최신 분석 결과를 확인하지 못했습니다.
                    </p>

                    <button
                        type="button"
                        className="room-secondary"
                        disabled={state.busy}
                        onClick={actions.reconnect}
                    >
                        다시 연결
                    </button>
                </div>
            )}

            {questions.error && (
                <div className="room-warning" role="alert">
                    <p>
                        질문 목록을 불러오지 못했습니다.
                    </p>

                    <button
                        type="button"
                        className="room-secondary"
                        onClick={questions.refresh}
                    >
                        다시 불러오기
                    </button>
                </div>
            )}

            {questions.saveError && (
                <div className="room-warning" role="alert">
                    <p>{questions.saveError}</p>
                </div>
            )}

            <nav
                className="ended-question-tabs"
                aria-label="종료 강연 질문 상태"
            >
                <button
                    type="button"
                    className="room-secondary"
                    aria-pressed={tab === 'waiting'}
                    onClick={() => changeTab('waiting')}
                >
                    미답변 {questions.loaded
                    ? questions.unanswered.length
                    : '—'}
                </button>

                <button
                    type="button"
                    className="room-secondary"
                    aria-pressed={tab === 'answered'}
                    onClick={() => changeTab('answered')}
                >
                    답변 완료 {questions.loaded
                    ? questions.answered.length
                    : '—'}
                </button>
            </nav>

            {!questions.loaded &&
                !questions.error &&
                !state.error && (
                    <p className="ai-empty" role="status">
                        질문 목록을 불러오고 있습니다.
                    </p>
                )}

            {questions.loaded &&
                !questions.error &&
                selected.length === 0 && (
                    <p className="ai-empty">
                        {tab === 'waiting'
                            ? '미답변 질문이 없습니다.'
                            : '답변 완료한 질문이 없습니다.'}
                    </p>
                )}

            {selected.map(question => (
                <QuestionCard
                    key={question.topicGroupId}
                    question={question}
                    state={state}
                    actions={actions}
                    questions={questions}
                />
            ))}
        </section>
    )
}

export function EndedQuestionManagement({
                                            roomId,
                                            state,
                                            actions,
                                            initialView = 'analysis',
                                        }) {
    const [view, setView] = useState(initialView)

    function changeView(next) {
        if (next === view) return

        actions.closeSources(state.openIds)

        setView(next)
    }

    return (
        <>
            <nav
                className="ended-question-tabs"
                aria-label="종료 강연 AI 관리"
            >
                <button
                    type="button"
                    className="room-secondary"
                    aria-pressed={view === 'analysis'}
                    onClick={() => changeView('analysis')}
                >
                    AI 분석 보기
                </button>

                <button
                    type="button"
                    className="room-secondary"
                    aria-pressed={view === 'questions'}
                    onClick={() => changeView('questions')}
                >
                    질문 답변 관리
                </button>
            </nav>

            {view === 'analysis'
                ? (
                    <AudienceAnalysisPanel
                        state={state}
                        actions={actions}
                    />
                )
                : (
                    <QuestionManagement
                        roomId={roomId}
                        state={state}
                        actions={actions}
                    />
                )}
        </>
    )
}