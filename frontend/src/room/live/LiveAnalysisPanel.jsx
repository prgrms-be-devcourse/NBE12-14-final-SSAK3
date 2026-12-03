import React, { useEffect, useRef, useState } from 'react'
import { Icon } from '../../ui/Icon.jsx'
import { openRoomSocket } from '../../ws/roomSocket.js'
import {
    actionableCategories,
    useQuestionGroups,
} from './questionGroups.js'

const categories = {
    QUESTION: '질문',
    OPINION: '의견',
    REQUEST: '요청·제안',
    CONFUSION: '이해 부족',
    MIXED: '혼합',
}

const timeFormat = new Intl.DateTimeFormat('ko-KR', {
    timeZone: 'Asia/Seoul',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23',
})

function clock(value) {
    if (!value || !Number.isFinite(Date.parse(value))) return '—'

    return timeFormat.format(new Date(value))
}

function completedTime(analysis) {
    return Date.parse(analysis.completedAt || analysis.windowEndAt) || 0
}

function SparkleIcon() {
    return <svg
        width="32"
        height="32"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="1.7"
        strokeLinecap="round"
        strokeLinejoin="round"
        aria-hidden="true"
    >
        <path d="M11 3c-1 5-3 7-8 8 5 1 7 3 8 8 1-5 3-7 8-8-5-1-7-3-8-8Z" />
        <path d="M19 2v6M16 5h6" />
    </svg>
}

function BellIcon() {
    return <svg
        width="20"
        height="20"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="1.7"
        strokeLinecap="round"
        strokeLinejoin="round"
        aria-hidden="true"
    >
        <path d="M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9Z" />
        <path d="M10 21h4" />
    </svg>
}

function useAnalysisSocket(roomId, refresh) {
    const refreshRef = useRef(refresh)

    refreshRef.current = refresh

    useEffect(() => {
        const socket = openRoomSocket({
            role: 'HOST',

            subscriptions: [{
                destination: `/topic/rooms/${roomId}/ai`,
                headers: { 'X-Chat-Role': 'HOST' },

                handler(frame) {
                    try {
                        const event = JSON.parse(frame.body)

                        if (
                            event.type === 'AI_ANALYSIS_COMPLETED' &&
                            String(event.data?.roomId) === String(roomId)
                        ) {
                            refreshRef.current?.()
                        }
                    } catch {
                        // 잘못된 이벤트는 무시한다.
                        // 기존 REST 주기 조회는 계속 유지된다.
                    }
                },
            }],

            onConnect: () => refreshRef.current?.(),
        })

        return () => socket.close()
    }, [roomId])
}

function useQuestionNotifications(state) {
    const [unread, setUnread] = useState(() => new Set())
    const [notice, setNotice] = useState(null)

    const initialized = useRef(false)
    const known = useRef(new Map())
    const latestTime = useRef(0)

    useEffect(() => {
        if (!state.loaded || state.error || state.fatal) return

        const analyses = state.analyses

        // 최초 접속 시 기존 질문은 알림으로 표시하지 않는다.
        if (!initialized.current) {
            analyses.forEach(analysis => {
                known.current.set(analysis.analysisId, analysis.status)

                if (analysis.status === 'COMPLETED') {
                    latestTime.current = Math.max(
                        latestTime.current,
                        completedTime(analysis),
                    )
                }
            })

            latestTime.current = Math.max(
                latestTime.current,
                Date.parse(state.lastCompletedAt) || 0,
            )

            initialized.current = true
            return
        }

        const previousTime = latestTime.current
        const newQuestions = []

        for (const analysis of analyses) {
            const previous = known.current.get(analysis.analysisId)

            known.current.set(analysis.analysisId, analysis.status)

            if (
                analysis.status !== 'COMPLETED' ||
                previous === 'COMPLETED'
            ) continue

            const finishedNow =
                previous === 'PROCESSING' ||
                previous === 'PENDING' ||
                previous === 'FAILED' ||
                completedTime(analysis) > previousTime

            latestTime.current = Math.max(
                latestTime.current,
                completedTime(analysis),
            )

            // 과거 분석 범위를 확장하여 가져온 기록은
            // 신규 질문으로 처리하지 않는다.
            if (!finishedNow) continue

            for (const topic of analysis.topicGroups || []) {
                if (actionableCategories.has(topic.category)) {
                    newQuestions.push(topic)
                }
            }
        }

        latestTime.current = Math.max(
            latestTime.current,
            Date.parse(state.lastCompletedAt) || 0,
        )

        if (!newQuestions.length) return

        const distinct = [
            ...new Map(
                newQuestions.map(topic => [topic.topicGroupId, topic]),
            ).values(),
        ]

        setUnread(previous => {
            const next = new Set(previous)

            distinct.forEach(topic => next.add(topic.topicGroupId))

            return next
        })

        setNotice({
            topic: distinct[0].topic,
            count: distinct.length,
        })

    }, [
        state.loaded,
        state.error,
        state.fatal,
        state.analyses,
        state.lastCompletedAt,
    ])

    useEffect(() => {
        if (!notice) return

        const timer = window.setTimeout(() => setNotice(null), 8000)

        return () => window.clearTimeout(timer)
    }, [notice])

    function markRead(id) {
        setUnread(previous => {
            const next = new Set(previous)
            next.delete(id)
            return next
        })
    }

    function clearUnread() {
        setUnread(new Set())
        setNotice(null)
    }

    return {
        unread,
        notice,
        markRead,
        clearUnread,
        dismiss: () => setNotice(null),
    }
}

function TopicCard({
                       topic,
                       analysisId,
                       state,
                       actions,
                       done,
                       isNew,
                       onToggle,
                       disabled = false,
                       saving = false,
                       flash = false,
                   }) {
    const id = topic.topicGroupId
    const open = state.openIds.includes(id)
    const source = state.sources[id]

    return <article id={`rl-topic-${id}`} data-ai-analysis-id={analysisId ?? undefined} tabIndex={-1}
                    className={`rl-topic${done ? ' rl-topic-done' : ''}${flash ? ' rl-topic-flash' : ''}`}>

        <div className="rl-topic-row">

            <span className="rl-topic-dot" aria-hidden="true" />

            <div className="rl-topic-content">

                <h3>{topic.topic}</h3>

                {/* AI 요약은 토글 없이 제목 아래에 바로 보여 준다. */}
                {topic.summary && <p className="rl-topic-summary">
                    <span className="rl-ai-label">AI 요약</span>
                    {topic.summary}
                </p>}

                <div className="rl-topic-meta">
                    <Icon name="message" size={15} />

                    <span>관련 원문 {topic.messageCount}건</span>

                    <span className="rl-category">
            {categories[topic.category] || '분류 확인 필요'}
          </span>

                    {isNew && <span className="rl-new-tag">NEW</span>}
                </div>

            </div>

            <button
                type="button"
                className="room-secondary rl-button rl-complete-button"
                disabled={disabled}
                onClick={() => onToggle(topic)}
            >
                <Icon name={done ? 'history' : 'check'} size={17} />

                {saving
                    ? '저장 중…'
                    : done
                        ? '확인 취소'
                        : topic.category === 'QUESTION'
                            ? '답변 완료'
                            : '확인 완료'}
            </button>

        </div>

        <div className="rl-topic-tools">

            <button
                type="button"
                className="room-secondary rl-source-button"
                aria-expanded={open}
                aria-controls={open ? `rl-source-${id}` : undefined}
                onClick={() => actions.toggleSource(id)}
            >
                {open ? '원문 접기' : '근거 원문 보기'}
            </button>

        </div>

        {open && <div className="rl-sources" id={`rl-source-${id}`}>

            <strong>근거 원문 · 실제 청중 채팅</strong>

            {(!source || source.status === 'loading') &&
                <p role="status">원문을 불러오고 있습니다.</p>}

            {source?.status === 'missing' &&
                <p role="alert">근거 원문을 찾을 수 없습니다.</p>}

            {source?.status === 'error' &&
                <div role="alert">
                    <p>원문을 불러오지 못했습니다.</p>

                    <button
                        type="button"
                        className="room-secondary rl-button"
                        onClick={() => actions.retrySource(id)}
                    >
                        다시 시도
                    </button>
                </div>}

            {source?.status === 'ready' && (
                source.messages.length
                    ? <ul>{source.messages.map(message =>
                        <li key={message.messageId}>

                            <div>
                                <strong>{message.nickname}</strong>
                                <time dateTime={message.receivedAt}>
                                    {clock(message.receivedAt)}
                                </time>
                            </div>

                            <p>{message.content}</p>

                        </li>,
                    )}</ul>
                    : <p>표시할 근거 원문이 없습니다.</p>
            )}

        </div>}

    </article>
}

export function LiveAnalysisPanel({
                                      roomId,
                                      state,
                                      actions,
                                      overview,
                                  }) {
    const [tab, setTab] = useState('waiting')
    const [completed, setCompleted] = useState(() => new Set())
    const [prioritized, setPrioritized] = useState(() => new Set())

    const notifications = useQuestionNotifications(state)

    const questions = useQuestionGroups(
        roomId,
        state.loaded && !state.fatal,
        state.analyses,
    )

    useAnalysisSocket(roomId, actions.refresh)

    const latest = state.analyses[0]

    const pending = state.candidate &&
        state.candidate.analysisId !== state.current?.analysisId

    // 질문·요청은 서버의 미답변·답변 완료 목록을 사용한다.
    // 그 외 유형은 기존 분석 결과와 화면 확인 상태를 유지한다.
    const topics = [
        ...new Map(
            [state.current, ...state.visibleAnalyses]
                .filter(analysis => analysis?.status === 'COMPLETED')
                .flatMap(analysis =>
                    analysis.topicGroups
                        .filter(topic => !actionableCategories.has(topic.category))
                        .map(topic => [topic.topicGroupId, topic]),
                ),
        ).values(),
    ]

    const waitingQuestions = [...questions.unanswered].sort(
        (a, b) =>
            Number(prioritized.has(b.topicGroupId)) -
            Number(prioritized.has(a.topicGroupId)),
    )

    const waiting = [
        ...waitingQuestions,
        ...topics.filter(
            topic => !completed.has(topic.topicGroupId),
        ),
    ]

    const finished = [
        ...questions.answered,
        ...topics.filter(
            topic => completed.has(topic.topicGroupId),
        ),
    ]

    const selected = tab === 'waiting' ? waiting : finished

    // 유형 칩과 정렬. 최신순은 새 질문을 먼저 두고 분석 구간이 늦은 순, 원문 많은 순은 관련 원문 수가 많은 순이다.
    const [category, setCategory] = useState('ALL')
    const [sort, setSort] = useState('latest')
    const topicTime = new Map()
    const topicAnalysisIds = new Map()
    for (const analysis of state.analyses) {
        for (const topic of analysis.topicGroups || []) {
            topicTime.set(topic.topicGroupId, Date.parse(analysis.windowEndAt) || 0)
            topicAnalysisIds.set(topic.topicGroupId, analysis.analysisId)
        }
    }
    const timeOf = topic => Date.parse(topic.windowEndAt) || topicTime.get(topic.topicGroupId) || 0
    const categoryCounts = selected.reduce((counts, topic) => {
        counts[topic.category] = (counts[topic.category] || 0) + 1
        return counts
    }, {})
    const shown = selected
        .filter(topic => category === 'ALL' || topic.category === category)
        .map((topic, index) => ({ topic, index }))
        .sort((a, b) => sort === 'count'
            ? (b.topic.messageCount ?? 0) - (a.topic.messageCount ?? 0) || a.index - b.index
            : Number(prioritized.has(b.topic.topicGroupId)) - Number(prioritized.has(a.topic.topicGroupId))
            || timeOf(b.topic) - timeOf(a.topic) || a.index - b.index)
        .map(entry => entry.topic)

    const keywords = [...new Set(
        (state.current?.topicGroups || []).map(topic => topic.topic),
    )].slice(0, 3)

    // 새 질문·요청 알림을 누르면 해당 항목을 목록 위로 올리고, 카드로 이동해 강조하고 원문을 펼친다.
    function showNewQuestions() {
        const target = waitingQuestions.find(question => notifications.unread.has(question.topicGroupId))
            ?? [...notifications.unread][0]

        setPrioritized(new Set(notifications.unread))

        actions.showLatest()

        notifications.clearUnread()

        setTab('waiting')

        if (!questions.loaded || questions.error) {
            void questions.refresh()
        }

        if (target !== undefined) {
            jumpTo(typeof target === 'number' ? target : target.topicGroupId)
        }
    }

    // 질문·요청 카드로 이동해 잠시 강조하고 원문을 펼친다. 카드가 아직 목록에 없으면 목록이 갱신될 때 이동한다.
    const [flash, setFlash] = useState(null)
    const jumped = useRef(null)

    function jumpTo(id) {
        setMenuOpen(false)
        setCategory('ALL')
        notifications.markRead(id)
        if (tab !== 'waiting' && !questions.answered.some(question => question.topicGroupId === id)) {
            setTab('waiting')
        }
        jumped.current = null
        setFlash(id)
    }

    useEffect(() => {
        if (flash === null || jumped.current === flash) return
        const card = document.getElementById(`rl-topic-${flash}`)
        if (!card) return
        jumped.current = flash
        card.scrollIntoView({ behavior: 'smooth', block: 'center' })
        card.focus({ preventScroll: true })
        if (!state.openIds.includes(flash)) actions.toggleSource(flash)
    })

    useEffect(() => {
        if (flash === null) return
        // 강조는 잠시만 보여 준다. 카드를 기다리는 동안 목록이 늦게 와도 넉넉하게 둔다.
        const timer = window.setTimeout(() => setFlash(null), 4000)
        return () => window.clearTimeout(timer)
    }, [flash])

    // '새 질문 및 요청' 버튼 아래 드롭다운: 확인할 항목의 제목·AI 한 줄 요약, 새 항목이면 NEW.
    const [menuOpen, setMenuOpen] = useState(false)
    const menuRef = useRef(null)
    useEffect(() => {
        if (!menuOpen) return
        function outside(event) {
            if (!menuRef.current?.contains(event.target)) setMenuOpen(false)
        }
        function escape(event) {
            if (event.key === 'Escape') setMenuOpen(false)
        }
        document.addEventListener('mousedown', outside)
        document.addEventListener('keydown', escape)
        return () => {
            document.removeEventListener('mousedown', outside)
            document.removeEventListener('keydown', escape)
        }
    }, [menuOpen])
    const menuQuestions = [...questions.unanswered].sort((a, b) =>
        Number(notifications.unread.has(b.topicGroupId)) - Number(notifications.unread.has(a.topicGroupId))
        || Date.parse(b.windowEndAt) - Date.parse(a.windowEndAt))

    function changeTab(next) {
        if (tab === next) return

        actions.closeSources(state.openIds)

        setPrioritized(new Set())

        setTab(next)
    }

    async function toggleCompleted(topic) {
        const id = topic.topicGroupId

        if (actionableCategories.has(topic.category)) {
            const answered = topic.answerStatus !== 'ANSWERED'

            const saved = await questions.change(id, answered)

            if (!saved) return
        } else {
            setCompleted(previous => {
                const next = new Set(previous)

                if (next.has(id)) next.delete(id)
                else next.add(id)

                return next
            })
        }

        notifications.markRead(id)

        if (state.openIds.includes(id)) {
            actions.toggleSource(id)
        }
    }

    const analysisStatus = {
        PENDING: '새 청중 의견 분석을 기다리고 있습니다.',
        PROCESSING: 'AI가 청중 의견을 분석하고 있습니다.',
        FAILED: '이번 구간의 AI 분석에 실패했습니다.',
    }[latest?.status]

    return <section className="rl-analysis" aria-label="AI 질문·의견 분석">

        <div className="rl-analysis-head">

            <div>
                <h2>
                    <SparkleIcon />
                    AI 질문·의견 분석
                </h2>

                <p>
                    {state.lastSummaryAt
                        ? `최근 유효 분석 · ${clock(state.lastSummaryAt)} 업데이트`
                        : '청중의 질문과 의견을 실시간으로 정리합니다.'}
                </p>
            </div>

            <div className="rl-new-wrap" ref={menuRef}>
                <button
                    type="button"
                    className="room-secondary rl-new-button"
                    disabled={!state.loaded || state.error}
                    aria-expanded={menuOpen}
                    aria-controls="rl-question-menu"
                    onClick={() => setMenuOpen(open => !open)}
                >
                    <BellIcon />

                    {notifications.unread.size
                        ? `새 질문 및 요청 ${notifications.unread.size}개`
                        : '새 질문 및 요청 없음'}

                    <Icon name="chevron-right" size={17} className={menuOpen ? 'rl-chevron-open' : 'rl-chevron'} />
                </button>

                {menuOpen && <div id="rl-question-menu" className="rl-question-menu" role="region" aria-label="질문 및 요청 목록">
                    <p className="rl-question-menu-head">
                        질문 및 요청 {menuQuestions.length}개
                        {notifications.unread.size > 0 && ` · 새 항목 ${notifications.unread.size}개`}
                    </p>
                    {!questions.loaded ? <p className="rl-question-menu-empty" role="status">질문 및 요청 목록을 불러오고 있습니다.</p>
                        : menuQuestions.length === 0 ? <p className="rl-question-menu-empty">아직 확인할 질문이나 요청이 없어요.</p>
                            : <ul>{menuQuestions.map(question => <li key={question.topicGroupId}>
                                <button type="button" onClick={() => jumpTo(question.topicGroupId)}>
                                    <span className="rl-question-menu-title">
                                        {question.topic}
                                        {notifications.unread.has(question.topicGroupId) &&
                                            <span className="rl-new-tag">NEW</span>}
                                    </span>
                                    <span className="rl-question-menu-summary">{question.summary}</span>
                                </button>
                            </li>)}</ul>}
                </div>}
            </div>

        </div>

        {notifications.notice && !state.error && <div
            className="rl-toast"
            role="status"
        >

            <Icon name="message" size={26} />

            <div>
                <strong>새로운 질문 또는 요청이 확인되었습니다.</strong>

                <p>
                    {notifications.notice.topic}
                    {notifications.notice.count > 1 &&
                        ` 외 ${notifications.notice.count - 1}개 항목`}
                </p>

                <button
                    type="button"
                    className="room-secondary rl-source-button"
                    onClick={showNewQuestions}
                >
                    확인하기 →
                </button>
            </div>

            <button
                type="button"
                className="room-secondary rl-toast-close"
                aria-label="알림 닫기"
                onClick={notifications.dismiss}
            >
                <Icon name="x" size={18} />
            </button>

        </div>}

        {overview}

        {state.error && <div className="room-warning" role="alert">

            <strong>최신 분석 결과를 확인하지 못했습니다.</strong>

            {state.loaded && <p>
                마지막으로 불러온 내용을 표시하고 있습니다.
            </p>}

            <button
                type="button"
                onClick={actions.reconnect}
                disabled={state.busy}
            >
                {state.busy ? '연결 중…' : '다시 연결'}
            </button>

        </div>}

        {questions.error && <div
            className="room-warning"
            role="alert"
        >

            <strong>질문 답변 상태를 불러오지 못했습니다.</strong>

            <p>
                서버의 질문 목록을 확인한 후 다시 시도해 주세요.
            </p>

            <button
                type="button"
                className="room-secondary rl-button"
                onClick={questions.refresh}
            >
                다시 불러오기
            </button>

        </div>}

        {questions.saveError && <div
            className="room-warning"
            role="alert"
        >

            <p>{questions.saveError}</p>

        </div>}

        {analysisStatus && <div
            className={`rl-notice${latest.status === 'FAILED' ? ' rl-warning' : ''}`}
            role="status"
        >
            <div>
                <strong>{analysisStatus}</strong>

                {state.current && <p>
                    마지막 유효 분석 결과를 표시합니다.
                </p>}
            </div>
        </div>}

        {pending && <div className="rl-notice" role="status">

            <span>새 분석이 있습니다. 열어둔 원문을 유지하고 있습니다.</span>

            <button
                type="button"
                className="room-secondary rl-button"
                onClick={showNewQuestions}
            >
                새 요약 보기
            </button>

        </div>}

        <nav className="rl-tabs" aria-label="질문 및 요청 확인 상태">

            <button
                type="button"
                className="room-secondary rl-tab"
                aria-pressed={tab === 'waiting'}
                onClick={() => changeTab('waiting')}
            >
                확인 필요
                <span>{waiting.length}</span>
            </button>

            <button
                type="button"
                className="room-secondary rl-tab"
                aria-pressed={tab === 'completed'}
                onClick={() => changeTab('completed')}
            >
                확인 완료
                <span>{finished.length}</span>
            </button>

        </nav>

        {selected.length > 0 && <div className="rl-filters">
            <div className="rl-filter-chips" role="group" aria-label="유형 필터">
                {[['ALL', '전체', selected.length],
                    ...Object.entries(categories)
                        .filter(([key]) => categoryCounts[key])
                        .map(([key, label]) => [key, label, categoryCounts[key]])]
                    .map(([key, label, count]) => <button
                        key={key}
                        type="button"
                        className="room-secondary rl-filter-chip"
                        aria-pressed={category === key}
                        onClick={() => setCategory(key)}
                    >
                        {label} <span>{count}</span>
                    </button>)}
            </div>
            <label className="rl-sort">
                <span className="rl-visually-hidden">정렬</span>
                <select value={sort} onChange={event => setSort(event.target.value)} aria-label="정렬">
                    <option value="latest">최신순</option>
                    <option value="count">원문 많은 순</option>
                </select>
            </label>
        </div>}

        {keywords.length > 0 && <div className="rl-summary">

            <Icon name="message" size={29} />

            <div>
                <strong>주요 청중 반응</strong>

                <div className="rl-keywords">
                    {keywords.map(keyword =>
                        <span key={keyword}>{keyword}</span>,
                    )}
                </div>

                <p>최근 유효 분석에서 확인된 핵심 주제입니다.</p>
            </div>

        </div>}

        {!state.loaded && !state.error && <div className="rl-empty">

            <SparkleIcon />
            <strong>AI 분석 결과를 확인하고 있습니다.</strong>

        </div>}

        {state.loaded && !questions.loaded && !questions.error &&
            <div className="rl-empty">

                <Icon name="message" size={29} />

                <strong>질문 답변 상태를 불러오고 있습니다.</strong>

            </div>}

        {state.loaded &&
            questions.loaded &&
            !questions.error &&
            selected.length === 0 && <div className="rl-empty">

                <Icon name={tab === 'waiting' ? 'message' : 'check'} size={32} />

                <strong>
                    {tab === 'waiting'
                        ? '현재 확인할 질문, 요청이나 의견이 없습니다.'
                        : '확인 완료한 항목이 없습니다.'}
                </strong>

                <p>
                    {tab === 'waiting'
                        ? '새로운 분석 결과가 도착하면 알려드립니다.'
                        : '확인한 질문, 요청과 의견은 이곳에 표시됩니다.'}
                </p>

            </div>}

        {selected.length > 0 && shown.length === 0 && <p className="rl-filter-empty">
            이 유형의 항목이 없어요.{' '}
            <button type="button" className="room-secondary rl-source-button" onClick={() => setCategory('ALL')}>
                전체 보기
            </button>
        </p>}

        <div className="rl-question-list">

            {shown.map(topic => {
                const question = actionableCategories.has(topic.category)

                const done = question
                    ? topic.answerStatus === 'ANSWERED'
                    : completed.has(topic.topicGroupId)

                return <TopicCard
                    key={topic.topicGroupId}
                    topic={topic}
                    analysisId={topic.analysisId ?? topicAnalysisIds.get(topic.topicGroupId)}
                    state={state}
                    actions={actions}
                    done={done}
                    isNew={notifications.unread.has(topic.topicGroupId)}
                    flash={flash === topic.topicGroupId}
                    onToggle={toggleCompleted}
                    disabled={
                        question && (
                            !questions.loaded ||
                            questions.error ||
                            questions.busyId !== null
                        )
                    }
                    saving={
                        question &&
                        questions.busyId === topic.topicGroupId
                    }
                />
            })}

        </div>

        {state.loaded && <div className="rl-analysis-footer">

      <span>
        질문 및 요청 · 최근 {state.limit}개 분석 구간의 의견
        · 질문 및 요청의 완료 상태는 서버에 저장됩니다.
      </span>

            {state.limit < 50 && <button
                type="button"
                className="room-secondary rl-button"
                onClick={actions.more}
                disabled={state.busy || state.error}
            >
                이전 분석 더 보기
            </button>}

        </div>}

        {state.loaded && <details className="rl-history">

            <summary>분석 상태 및 구간 기록</summary>

            <p>마지막 조회 · {clock(state.checkedAt)} (KST)</p>

            <p>마지막 정상 분석 · {clock(state.lastCompletedAt)} (KST)</p>

            {state.analyses.map(analysis => <div
                className="rl-history-row"
                key={analysis.analysisId}
            >
        <span>
          {clock(analysis.windowStartAt)} ~ {clock(analysis.windowEndAt)}
        </span>

                <span>
          {({
              PENDING: '분석 대기',
              PROCESSING: '분석 중',
              FAILED: '분석 실패',
              COMPLETED: '분석 완료',
          })[analysis.status] || analysis.status}
        </span>
            </div>)}

        </details>}

    </section>
}
