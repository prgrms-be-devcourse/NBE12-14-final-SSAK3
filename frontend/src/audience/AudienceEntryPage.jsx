import React, { useCallback, useEffect, useRef, useState } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { ChatPanel } from '../chat/ChatPanel.jsx'
import { PollVotePanel } from '../poll/PollVotePanel.jsx'
import { UnderstandingCheck } from '../poll/UnderstandingCheck.jsx'
import { RecordingNotice, recordingNoticeVersion } from '../stt/RecordingNotice.jsx'
import { Brand } from '../ui/Brand.jsx'
import { Icon } from '../ui/Icon.jsx'
import { randomUuid } from '../uuid.js'
import { ConfusionSignal } from './ConfusionSignal.jsx'
import { clearAttempt, endReason, joinRoom, loadAttempt, readParticipation, saveAttempt } from './participation.js'
import { watchRoom } from './watchRoom.js'
import './participation.css'

function AudienceLayout({ children, live = false }) {
  return <div className={live ? 'participation participation-live' : 'participation'}>
    <header className="participation-bar">
      <div className="participation-bar-inner">
        <Brand />
        <span className="participation-role">
          <Icon name="users" size={16} />청중 참여
        </span>
      </div>
    </header>
    <main>{children}</main>
  </div>
}

export function ParticipationEndedPage({ reason }) {
  const title = useRef(null)

  useEffect(() => { title.current.focus() }, [])

  return <AudienceLayout>
    <div className="participation-state">
      <span className="participation-state-icon">
        <Icon name={reason === 'ended' ? 'check' : 'log-out'} size={26} />
      </span>

      <h1 ref={title} tabIndex={-1} aria-describedby="participation-end-reason">
        참여 종료
      </h1>

      <p id="participation-end-reason" role="alert">
        {reason === 'ended' ? '강연이 종료되었습니다' : '더 이상 참여할 수 없는 강연방입니다'}
      </p>

      <p className="participation-next">
        {reason === 'ended' ? '이제 이 창을 닫아도 됩니다.' : '강연자에게 초대 링크를 다시 확인해 주세요.'}
      </p>

      {reason === 'unavailable' &&
          <Link className="participation-code-link" to="/join">
            참여 코드 다시 입력<Icon name="arrow-right" size={16} />
          </Link>}
    </div>
  </AudienceLayout>
}

export function AudienceEntryPage() {
  const { joinCode } = useParams()
  return <JoinRoomPage key={joinCode} code={joinCode} />
}

function JoinRoomPage({ code }) {
  const navigate = useNavigate()
  const [room, setRoom] = useState(null)
  const [participant, setParticipant] = useState(null)
  const [lookupFailed, setLookupFailed] = useState(false)
  const [lookup, setLookup] = useState(0)
  const admitted = participant?.recordingNoticeVersion === recordingNoticeVersion

  useEffect(() => {
    function recheck(event) {
      if (!event.persisted) return
      setRoom(null)
      setParticipant(null)
      setLookupFailed(false)
      setLookup(n => n + 1)
    }
    window.addEventListener('pageshow', recheck)
    return () => window.removeEventListener('pageshow', recheck)
  }, [])

  const finish = useCallback(reason => {
    clearAttempt(code)
    navigate(`/participation-ended/${reason}`, { replace: true })
  }, [code, navigate])

  useEffect(() => {
    let active = true

    async function load() {
      if (!active) return

      try {
        const result = await readParticipation(code)

        if (!active) return

        if (result.room.status === 'ENDED') {
          finish('ended')
          return
        }

        if (result.participant?.recordingNoticeVersion === recordingNoticeVersion) clearAttempt(code)

        setParticipant(result.participant)
        setRoom(result.room)
      } catch (error) {
        if (!active) return

        const reason = endReason(error)

        if (reason) finish(reason)
        else setLookupFailed(true)
      }
    }

    queueMicrotask(load)

    return () => { active = false }
  }, [code, finish, lookup])

  const updateStatus = useCallback(status => {
    // A REST request that began before the LIVE event can still return READY.
    setRoom(current =>
        current.status === 'READY' && status === 'LIVE'
            ? { ...current, status }
            : current,
    )
  }, [])

  function joined(result) {
    clearAttempt(code)

    if (result.roomStatus === 'ENDED') {
      finish('ended')
      return
    }

    updateStatus(result.roomStatus)
    setParticipant(result)
  }

  const restoreParticipant = useCallback((next, snapshot) => {
    setParticipant(next)
    if (next?.recordingNoticeVersion !== recordingNoticeVersion) setRoom(snapshot)
  }, [])

  if (!room) return <AudienceLayout>
    <div className="participation-state">
      <span className="participation-state-icon">
        <Icon name="radio" size={26} />
      </span>

      <h1>강연방 입장</h1>

      {lookupFailed ? <>
        <p role="alert">강연방 정보를 불러오지 못했습니다.</p>

        <button className="participation-action" onClick={() => {
          setLookupFailed(false)
          setLookup(n => n + 1)
        }}>
          다시 불러오기
        </button>
      </> : <p role="status">강연방 확인 중</p>}
    </div>
  </AudienceLayout>

  return <AudienceLayout live={admitted && room.status === 'LIVE'}>
    {admitted ? <JoinedRoom
        code={code}
        room={room}
        participant={participant}
        finish={finish}
        onStatus={updateStatus}
        setParticipant={restoreParticipant}
    /> : <>
      <div className="participation-cover">
        <span className="participation-status">
          <Icon name={room.status === 'LIVE' ? 'radio' : 'clock'} size={14} />
          {room.status === 'LIVE' ? '진행 중인 강연' : '시작 전 강연'}
        </span>

        <h1 className="participation-title">{room.title}</h1>
      </div>

      {room.description && <details className="participation-description">
        <summary>강연 소개</summary>
        <p>{room.description}</p>
      </details>}

      <JoinForm
          key={`${room.roomId}-${participant?.participantId ?? 'new'}`}
          code={code}
          roomId={room.roomId}
          recordingActive={room.recordingActive}
          existing={participant}
          onJoined={joined}
          finish={finish}
      />
    </>}
  </AudienceLayout>
}

function JoinedRoom({ code, room, participant, finish, onStatus, setParticipant }) {
  const [connected, setConnected] = useState(false)
  const [audienceCount, setAudienceCount] = useState(null)
  const watcher = useRef(null)
  const heading = useRef(null)

  useEffect(() => {
    heading.current?.focus({ preventScroll: true })
  }, [])

  useEffect(() => {
    const subscription = watchRoom({
      code,
      roomId: room.roomId,
      onStatus,
      onEnded: finish,
      onParticipant: setParticipant,
      onConnection: setConnected,
      onAudienceCount: setAudienceCount,
    })

    watcher.current = subscription

    return () => {
      watcher.current = null
      subscription.close()
    }
  }, [code, room.roomId, finish, onStatus, setParticipant])

  const live = room.status === 'LIVE'

  return <>
    <div className="participation-cover">
      <h1 className="participation-room-heading" ref={heading} tabIndex={-1}>
        <span className="participation-status" aria-live="polite">
          <Icon name={live ? 'radio' : 'clock'} size={14} />
          {live ? '강연 진행 중' : '강연 시작 대기 중'}
        </span>

        <span className="participation-title">{room.title}</span>
      </h1>

      <p className="participation-identity">
        <Icon name="users" size={16} />
        {participant.nickname}님으로 입장했습니다.
        {/* 연결이 끊긴 동안의 인원은 오래된 값일 수 있어 숨긴다. */}
        {connected && audienceCount !== null && ` · 지금 ${audienceCount}명 참여 중`}
      </p>
    </div>

    {!connected && <p role="status" className="participation-notice">
      연결 확인 중
    </p>}

    {live ? <>
      <nav className="participation-jumps" aria-label="청중 참여 도구">
        <a href="#audience-votes">
          <Icon name="chart" size={16} />투표
        </a>
        <a href="#audience-chat">
          <Icon name="message" size={16} />채팅
        </a>
      </nav>

      <div className="participation-tools">
        <div id="audience-votes" className="participation-votes" tabIndex={-1}>
          <PollVotePanel
              roomId={room.roomId}
              onAccessError={() => watcher.current?.reconcile()}
          />

          <UnderstandingCheck roomId={room.roomId} />
        </div>

        <div id="audience-chat" tabIndex={-1}>
          <ChatPanel
              roomId={room.roomId}
              live
              viewer={{ type: 'PARTICIPANT', id: participant.participantId }}
              since={participant.joinedAt}
              onAccessError={() => watcher.current?.reconcile()}
              composerStart={<ConfusionSignal
                  key={participant.participantId}
                  roomId={room.roomId}
                  connected={connected}
                  onAccessError={() => watcher.current?.reconcile()}
              />}
          />
        </div>
      </div>
    </> : <div className="participation-wait">
      <span className="participation-state-icon">
        <Icon name="radio" size={24} />
      </span>

      <p>강연자가 시작하면 이 화면에서 바로 참여할 수 있습니다.</p>
    </div>}
  </>
}

function JoinForm({ code, roomId, recordingActive, existing, onJoined, finish }) {
  const [attempt, setAttempt] = useState(() => {
    const saved = loadAttempt(code, roomId)
    return existing && existing.nickname !== saved?.nickname ? null : saved
  })
  const [nickname, setNickname] = useState(existing?.nickname ?? attempt?.nickname ?? '')
  const [accepted, setAccepted] = useState(false)
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)

  const submitting = useRef(false)
  const mounted = useRef(false)

  useEffect(() => {
    mounted.current = true
    return () => { mounted.current = false }
  }, [])

  async function submit(event) {
    event.preventDefault()

    if (submitting.current || !nickname.trim() || !accepted) return

    submitting.current = true

    setBusy(true)
    setError('')

    let next

    try {
      next = {
        roomId,
        nickname: nickname.trim(),
        key: attempt?.key ?? randomUuid(),
      }

      saveAttempt(code, next)
    } catch {
      setError('입장 정보를 임시 저장할 수 없습니다. 브라우저의 사이트 저장 설정을 확인해 주세요.')
      setBusy(false)
      submitting.current = false
      return
    }

    try {
      const result = await joinRoom(code, next, recordingNoticeVersion)

      if (!mounted.current) return
      if (result.recordingNoticeVersion === recordingNoticeVersion) onJoined(result)
      else {
        setAccepted(false)
        setAttempt(next)
        setError('서버에서 동의 기록을 확인하지 못했습니다. 화면을 새로고침해 주세요.')
      }
    } catch (error) {
      if (!mounted.current) return
      setAccepted(false)

      const reason = endReason(error)

      if (reason) {
        finish(reason)
        return
      }

      if (error.status === 409 && error.code === 'ROOM_PARTICIPANT_LIMIT_EXCEEDED') {
        // 서버에서 신규 등록을 명확하게 거절한 경우다.
        // 입장 결과가 불확실한 요청으로 처리하지 않는다.
        clearAttempt(code)
        setAttempt(null)
        setNickname(next.nickname)
        setError('강연방 정원이 가득 찼습니다. 현재 새로운 청중은 입장할 수 없습니다.')
      } else if (error.status === 409 && error.code === 'CONFLICT') {
        const expired = { ...next, key: null }

        setAttempt(expired)

        try {
          saveAttempt(code, expired)
        } catch {
          clearAttempt(code)
        }
      } else if (error.code === 'INVALID_NICKNAME') {
        clearAttempt(code)
        setAttempt(null)
        setError('닉네임은 공백을 제외하고 1자 이상, 50자 이내로 입력해 주세요.')
      } else if (error.code === 'INVALID_INPUT') {
        clearAttempt(code)
        setAttempt(null)
        setError('현재 안내로 입장할 수 없습니다. 새로고침 후 안내를 다시 확인해 주세요.')
      } else {
        // 요청 결과가 불확실한 경우 기존 입장 키를 유지한다.
        setNickname(next.nickname)
        setAttempt(next)
      }
    } finally {
      submitting.current = false

      if (mounted.current) setBusy(false)
    }
  }

  let label = '입장'

  if (attempt) label = attempt.key ? '입장 다시 시도' : '새로 입장'
  else if (existing) label = '동의하고 다시 참여'

  return <form className="participation-join" onSubmit={submit}>
    <label htmlFor="audience-nickname">닉네임</label>

    <input
        id="audience-nickname"
        type="text"
        autoComplete="nickname"
        maxLength={50}
        placeholder="강연에서 사용할 이름"
        aria-describedby="nickname-hint"
        value={nickname}
        readOnly={Boolean(existing || attempt?.key) || busy}
        onChange={event => {
          setNickname(event.target.value)
          setError('')
        }}
        required
    />

    <p id="nickname-hint" className="participation-hint">
      {existing ? '이 닉네임으로 다시 참여하려면 아래 안내를 확인해 주세요.' : '채팅에 이 이름이 표시됩니다.'}
    </p>

    <section className="participation-consent" aria-labelledby="recording-check-title">
      <h2 id="recording-check-title">강연 음성 전사</h2>
      <p id="participation-recording-state" className="participation-recording-state">
        {recordingActive === true ? '조회 시점에 음성을 전사하고 있습니다.'
            : recordingActive === false ? '조회 시점에 음성을 전사하고 있지 않습니다.'
            : '현재 음성 전사 여부를 확인할 수 없습니다.'}
      </p>
      <p id="participation-recording-scope">강연자가 전사를 시작하면 강연자 기기의 마이크에 들리는 현장 발언이 텍스트로 저장됩니다. 청중 기기의 마이크는 사용하지 않습니다.</p>
      <RecordingNotice />
      <label className="participation-consent-check">
        <input type="checkbox" checked={accepted} disabled={busy} required autoComplete="off"
            aria-describedby="participation-recording-state participation-recording-scope"
            onChange={event => setAccepted(event.target.checked)} />
        음성 전사와 전사문 저장에 동의합니다.
      </label>
      <p className="participation-hint">동의하지 않으면 이 강연방의 채팅과 투표에 참여할 수 없습니다. 현장에 있다면 강연자에게 전사 중지를 요청해 주세요.</p>
    </section>

    {attempt && <p role="status">
      {attempt.key
          ? '이전 입장 결과를 확인하지 못했습니다. 같은 닉네임으로 다시 시도해 주세요.'
          : '이전 입장 요청이 만료되었습니다. 새로 입장해 주세요.'}
    </p>}

    {error && <p role="alert">{error}</p>}

    <button
        className="participation-action"
        type="submit"
        disabled={busy || !nickname.trim() || !accepted}
    >
      {busy ? '입장 중' : label}
      <Icon name="arrow-right" size={18} />
    </button>
    {!busy && <Link className="participation-decline" to="/join">동의하지 않고 나가기</Link>}
  </form>
}
