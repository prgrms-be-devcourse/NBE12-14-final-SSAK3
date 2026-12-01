import React, { useCallback, useEffect, useRef, useState } from 'react'
import { useLocation, useNavigate, useParams } from 'react-router-dom'
import { RoomWorkspace } from './RoomWorkspace.jsx'
import { ConfusionIndicator } from './live/ConfusionIndicator.jsx'
import { RoomControls } from './RoomControls.jsx'
import { RoomReportStatus } from './RoomReportStatus.jsx'
import { EndedOverview } from './ended/EndedOverview.jsx'
import { RoomHistory } from './RoomHistory.jsx'
import { HostHome } from './HostHome.jsx'
import { RoomShell } from './RoomShell.jsx'
import { RoomInvitation } from './RoomInvitation.jsx'
import { LeaveRoomDialog } from './LeaveRoomDialog.jsx'
import { HostMyPage } from '../profile/HostMyPage.jsx'
import { Icon } from '../ui/Icon.jsx'
import { request } from '../stt/api.js'
import {draftKey, emptyDraft, readDraft, writeDraft, clearDraft, loginFor, terminal, errorText,} from './state.js'

import '@fontsource/pretendard/400.css'
import '@fontsource/pretendard/600.css'
import '@fontsource/pretendard/700.css'
import './room.css'

const statusNames = {
  READY: '준비 중',
  LIVE: '진행 중',
  ENDED: '종료',
}

const time = value => value
    ? new Date(value).toLocaleString('ko-KR', {
      timeZone: 'Asia/Seoul',
    })
    : ''

const periodDate = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const periodClock = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', hour: '2-digit', minute: '2-digit',
  hourCycle: 'h23' })

// 종료된 강연의 '11월 27일 14:00–14:25 · 25분 40초' 한 줄. 시각이 없으면 아는 부분만 보여 준다.
function endedPeriod(room) {
  const start = Date.parse(room.startedAt), end = Date.parse(room.endedAt)
  if (!Number.isFinite(start)) return Number.isFinite(end) ? `${periodDate.format(end)} 종료` : '진행 시각 확인 필요'
  if (!Number.isFinite(end) || end < start) return `${periodDate.format(start)} 시작`
  const seconds = Math.round((end - start) / 1000)
  const length = seconds >= 3600 ? `${Math.floor(seconds / 3600)}시간 ${Math.floor(seconds / 60) % 60}분`
    : `${Math.floor(seconds / 60)}분 ${seconds % 60}초`
  return `${periodDate.format(start)}–${periodClock.format(end)} · ${length} (한국 시간)`
}

export function RoomApp({
                          homePage = false,
                          historyPage = false,
                          profilePage = false,
                        }) {
  const [user, setUser] = useState(null)
  const [error, setError] = useState(null)
  const [revision, setRevision] = useState(0)
  const [loggingOut, setLoggingOut] = useState(false)
  const [logoutError, setLogoutError] = useState('')
  const [creating, setCreating] = useState(false)

  const logoutLock = useRef(false)

  const { roomId: id } = useParams()
  const navigate = useNavigate()
  const route = useLocation()

  const createPage = id === 'new'

  function goToSection(section) {
    const paths = {
      home: '/host/rooms',
      new: '/host/rooms/new',
      history: '/host/rooms/history',
      profile: '/host/profile',
      'profile-rooms': '/host/profile?tab=rooms',
      'profile-account': '/host/profile?tab=account',
    }

    const target = paths[section]

    if (!target) return

    const samePage = route.pathname + route.search === target

    const isProfile = target.startsWith('/host/profile')
    const alreadyProfile = route.pathname === '/host/profile'

    if (!samePage || section === 'history') {
      navigate(target, {
        replace: samePage || (isProfile && alreadyProfile),
        state: isProfile
            ? alreadyProfile
                ? route.state
                : { fromWorkspace: true }
            : { section },
      })
    }
  }

  useEffect(() => {
    let active = true

    request('/auth/me')
        .then(value => {
          if (active) setUser(value)
        })
        .catch(e => {
          if (!active) return

          if (e.status === 401) {
            loginFor(location.pathname)
          } else {
            setError(e)
          }
        })

    return () => {
      active = false
    }
  }, [revision])

  // 메뉴 이동 후 새 화면의 주요 작업 영역에 포커스를 둔다.
  useEffect(() => {
    if (!user || error || loggingOut) return

    const section = route.state?.section
    const targetId = profilePage
        ? 'mypage-title'
        : section === 'new' && createPage
            ? 'room-title'
            : section === 'home' && homePage
                ? 'host-live-rooms'
                : null

    if (!targetId) return

    const target = document.getElementById(targetId)
    target?.focus({ preventScroll: true })
    target?.scrollIntoView({ block: 'nearest' })
  }, [route.key, route.state, user, error, loggingOut, createPage, homePage, profilePage])

  async function logout() {
    if (logoutLock.current || creating) return

    const draft = readDraft(user.userId)

    if (
        (draft.title || draft.description || draft.uncertain) &&
        !window.confirm(
            '로그아웃하면 작성 중인 강연방 초안이 삭제됩니다. 로그아웃할까요?',
        )
    ) return

    logoutLock.current = true
    setLoggingOut(true)
    setLogoutError('')

    try {
      try {
        await request('/auth/logout', {
          method: 'POST',
        })
      } catch (e) {
        // 이미 세션이 없으면 로그아웃 목적을 달성한 상태다.
        if (e.status !== 401) throw e
      }

      clearDraft(user.userId)
      location.replace('/login')
    } catch {
      setLogoutError(
          '로그아웃 결과를 확인하지 못했습니다. 연결 상태를 확인하고 다시 시도해 주세요.',
      )

      setLoggingOut(false)
      logoutLock.current = false
    }
  }

  const section = historyPage
      ? 'history'
      : homePage
          ? 'home'
          : createPage
              ? 'new'
              : null

  const shell = {
    user,
    logout,
    logoutDisabled: loggingOut || creating,
    section: profilePage ? 'profile' : section,
    onNavigate: goToSection,
    navigationDisabled: !user || creating || loggingOut,
  }

  const logoutNotice = logoutError &&
      <p className="room-warning" role="alert">
        {logoutError}
      </p>

  if (profilePage && user && !error && !loggingOut) {
    return <RoomShell {...shell}>
      {logoutNotice}

      <HostMyPage
          key={`${user.userId}:${route.key}`}
          user={user}
          setUser={setUser}
          onBack={() =>
              route.state?.fromWorkspace
                  ? navigate(-1)
                  : navigate('/host/rooms', { replace: true })
          }
      />
    </RoomShell>
  }

  if (
      user &&
      !error &&
      !loggingOut &&
      !homePage &&
      !createPage &&
      !historyPage
  ) {
    return <RoomDetail
        key={`${user.userId}:${id}`}
        id={id}
        userId={user.userId}
        shell={shell}
        logoutNotice={logoutNotice}
    />
  }

  return <RoomShell {...shell}>
    {logoutNotice}

    {loggingOut
        ? <p role="status">로그아웃하고 있습니다.</p>
        : error
            ? <section className="room-card">
              <p role="alert">{profilePage ? '내 프로필을 불러오지 못했습니다.' : errorText(error)}</p>

              <button onClick={() => {
                setError(null)
                setRevision(v => v + 1)
              }}>
                {profilePage ? '다시 불러오기' : '다시 확인'}
              </button>
            </section>
            : !user
                ? <p role="status">
                  로그인 정보를 확인하고 있습니다.
                </p>
                : historyPage
                    ? <RoomHistory
                        key={`${user.userId}:${route.key}`}
                        userId={user.userId}
                    />
                    : homePage
                        ? <HostHome key={user.userId} />
                        : <CreateRoom
                            key={user.userId}
                            user={user}
                            onBusy={setCreating}
                        />}
  </RoomShell>
}

function CreateRoom({ user, onBusy }) {
  const [draft, setDraft] = useState(
      () => readDraft(user.userId),
  )

  const [restored] = useState(
      () => !!(draft.title || draft.description || draft.uncertain),
  )

  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [storageError, setStorageError] = useState(false)

  const lock = useRef(false)

  function update(value) {
    setDraft(value)
    setStorageError(!writeDraft(user.userId, value))
  }

  async function submit(event) {
    event.preventDefault()

    if (lock.current) return

    if (!draft.title.trim()) {
      setError('강연 제목을 입력해 주세요.')
      return
    }

    if (
        draft.uncertain &&
        !window.confirm(
            '이전 요청으로 이미 강연방이 생성됐을 수 있습니다. 중복 방이 생길 수 있는데 다시 생성할까요?',
        )
    ) return

    lock.current = true
    onBusy(true)

    setBusy(true)
    setError('')

    // 요청 도중 새로고침되더라도 생성 결과를 확정된 실패로 취급하지 않는다.
    update({
      ...draft,
      uncertain: true,
    })

    try {
      const room = await request('/rooms', {
        method: 'POST',
        body: {
          title: draft.title.trim(),
          description: draft.description,
        },
      })

      if (!room?.roomId) {
        throw new Error('MISSING_ROOM_ID')
      }

      try {
        sessionStorage.removeItem(draftKey)
      } catch {
        /* unavailable storage already reported */
      }

      location.replace(`/host/rooms/${room.roomId}`)
    } catch (e) {
      const definite = [
        400, 401, 403, 404, 422, 429,
      ].includes(e.status)

      update({
        ...draft,
        uncertain: !definite || draft.uncertain,
      })

      if (e.status === 401) {
        loginFor('/host/rooms/new')
        return
      }

      setError(
          e.status === 400 || e.status === 422
              ? '입력 내용을 확인해 주세요.'
              : e.status === 403
                  ? '강연방을 생성할 권한이 없습니다.'
                  : e.status === 429
                      ? '요청이 많습니다. 잠시 후 다시 시도해 주세요.'
                      : definite
                          ? '강연방을 생성하지 못했습니다. 다시 확인해 주세요.'
                          : '',
      )

      setBusy(false)
      onBusy(false)
      lock.current = false
    }
  }

  return <div className="room-create host-create-page">

    <div className="host-room-heading-row">
      <div className="room-heading">
        <h1>새 강연방</h1>
        <p>새로운 강연을 준비하고 청중을 초대하세요.</p>
      </div>
    </div>

    <form
        className="room-card"
        onSubmit={submit}
        aria-labelledby="host-create-title"
    >
      <div className="room-form-heading">
                <span className="room-heading-icon">
                    <Icon name="mic" />
                </span>

        <div>
          <h2 id="host-create-title">
            강연 정보
          </h2>

          <p className="room-caption">
            강연방을 만든 뒤 청중을 초대하고 강연을 시작할 수 있어요.
          </p>
        </div>
      </div>

      {restored && <p className="room-note" role="status">
        작성 중이던 내용을 불러왔습니다.
      </p>}

      {storageError && <p role="alert">
        임시 저장을 사용할 수 없습니다.
        새로고침하거나 로그인 화면으로 이동하면 작성 내용이 사라질 수 있습니다.
      </p>}

      <label htmlFor="room-title">
        강연 제목 <span className="room-required">필수</span>
      </label>

      <input
          id="room-title"
          maxLength={200}
          value={draft.title}
          required
          disabled={busy}
          placeholder="예: Redis로 시작하는 캐시 이야기"
          onChange={e => update({
            ...draft,
            title: e.target.value,
          })}
          aria-describedby="title-count create-error"
      />

      <small id="title-count" className="room-count">
        {draft.title.length} / 200
      </small>

      <p id="create-error" role={error ? 'alert' : undefined}>
        {error}
      </p>

      <label htmlFor="room-description">
        강연 설명 <span className="room-optional">선택</span>
      </label>

      <textarea
          id="room-description"
          maxLength={10000}
          rows={5}
          value={draft.description}
          disabled={busy}
          placeholder="청중에게 전하고 싶은 강연 소개를 적어주세요."
          onChange={e => update({
            ...draft,
            description: e.target.value,
          })}
          aria-describedby="description-count"
      />

      <small id="description-count" className="room-count">
        {draft.description.length.toLocaleString()} / 10,000
      </small>

      {!busy && draft.uncertain &&
          <div className="room-warning" role="alert">
            <strong>생성 여부를 확인하지 못했습니다.</strong>

            <p>
              서버에서 이미 방을 만들었을 수 있습니다.
              다시 생성하면 중복 방이 생길 수 있습니다.
            </p>
          </div>}

      <div className="room-form-actions">
        <button
            type="button"
            className="room-secondary"
            disabled={busy}
            onClick={() => {
              if (window.confirm(
                  '작성 내용과 임시 저장 내용을 지울까요? 이미 생성된 강연방은 삭제되지 않습니다.',
              )) {
                update({ ...emptyDraft })
                setError('')
              }
            }}
        >
          입력 초기화
        </button>

        <button disabled={busy}>
          {busy ? '강연방 생성 중…' : '강연방 만들기'}
          <Icon name="arrow-right" size={16} />
        </button>
      </div>
    </form>
  </div>
}

function RoomInformation({ room }) {
  return <>
    <p className="room-description">
      {room.description || '등록된 강연 설명이 없습니다.'}
    </p>

    <dl>
      <dt>생성 시각</dt>
      <dd>{time(room.createdAt)}</dd>

      {room.startedAt && <>
        <dt>시작 시각</dt>
        <dd>{time(room.startedAt)}</dd>
      </>}

      {room.endedAt && <>
        <dt>종료 시각</dt>
        <dd>{time(room.endedAt)}</dd>
      </>}
    </dl>

    <p className="room-caption">
      모든 시각은 한국 시간(KST) 기준입니다.
    </p>
  </>
}

function RoomDetail({ id, userId, shell, logoutNotice }) {
  const [room, setRoom] = useState(null)
  const [error, setError] = useState(null)
  const [revision, setRevision] = useState(0)
  const [inviteOpen, setInviteOpen] = useState(false)
  const [leave, setLeave] = useState(null)
  const [accessError, setAccessError] = useState(null)
  const [recorder, setRecorder] = useState(null)
  const [ending, setEnding] = useState(false)

  const version = useRef(0)

  function selectMenu(target) {
    setInviteOpen(false)

    const view = recorder?.getSnapshot()

    const recording =
        view?.phase === 'listening' ||
        view?.phase === 'starting'

    if (
        !recording &&
        !view?.awaitingSpeechEnd &&
        !view?.hasUnsecuredSegments
    ) {
      shell.onNavigate(target)
      return
    }

    if (!recording) recorder.prepareForNavigation()

    setLeave({
      target,
      confirm: recording,
    })
  }

  function acceptTransition(value) {
    version.current++

    setRoom(previous => ({
      ...previous,
      ...value,
    }))

    if (value.status === 'ENDED') {
      setInviteOpen(false)
    }

    setError(null)
    setRevision(v => v + 1)
  }

  const deny = useCallback(e => {
    setInviteOpen(false)
    setRoom(null)
    setAccessError(e)

    if (e.status === 401) {
      loginFor(location.pathname)
    }
  }, [])

  useEffect(() => {
    if (accessError || room?.status === 'ENDED') return

    let cancelled = false
    let timer
    let running = false
    let stopped = false

    async function load() {
      if (
          cancelled ||
          running ||
          stopped ||
          document.hidden
      ) return

      running = true

      const before = version.current

      clearTimeout(timer)

      try {
        const value = await request(
            `/rooms/${encodeURIComponent(id)}`,
        )

        if (
            cancelled ||
            before !== version.current
        ) return

        setRoom(value)
        setError(null)

        if (value.status === 'ENDED') {
          stopped = true
          setInviteOpen(false)
        }
      } catch (e) {
        if (
            cancelled ||
            before !== version.current
        ) return

        stopped = true
        setInviteOpen(false)
        setError(e)

        if (terminal(e)) setRoom(null)

        if (e.status === 401) {
          loginFor(location.pathname)
        }
      } finally {
        running = false

        if (
            !cancelled &&
            !stopped &&
            !document.hidden
        ) {
          timer = setTimeout(load, 5000)
        }
      }
    }

    function visibility() {
      clearTimeout(timer)

      if (!document.hidden) load()
    }

    load()

    document.addEventListener(
        'visibilitychange',
        visibility,
    )

    return () => {
      cancelled = true
      clearTimeout(timer)

      document.removeEventListener(
          'visibilitychange',
          visibility,
      )
    }
  }, [id, revision, accessError])

  const fatal =
      accessError ||
      (terminal(error || {}) ? error : null)

  if (fatal) return <RoomShell {...shell}>
    <section className="room-card">
      <h1>강연방을 표시할 수 없습니다</h1>
      <p role="alert">{errorText(fatal)}</p>
    </section>
  </RoomShell>

  const live = room?.status === 'LIVE'

  const canInvite =
      !error &&
      ['READY', 'LIVE'].includes(room?.status)

  return <RoomShell
      {...shell}
      headerStatus={live && <ConfusionIndicator roomId={room.roomId} />}
      onNavigate={selectMenu}
      canInvite={canInvite}
      inviteOpen={canInvite && inviteOpen}
      onToggleInvite={() => setInviteOpen(open => !open)}
  >
    {logoutNotice}

    {error && <div className="room-warning" role="alert">
      최신 상태를 확인하지 못했습니다.
      참여 안내를 잠시 숨겼습니다.

      <button
          className="room-secondary"
          onClick={() => setRevision(v => v + 1)}
      >
        다시 확인
      </button>
    </div>}

    {!room
        ? !error && <p role="status">
      강연 정보를 불러오고 있습니다.
    </p>
        : <>
          <div className="host-room-heading-row">
            <div className="room-heading">

                        <span className={`room-badge room-${room.status}`}>
                            {statusNames[room.status] || '상태 확인 필요'}
                        </span>

              <h1>{room.title}</h1>

              {(live || room.status === 'ENDED') && <details className="rl-room-information">
                <summary>
                  <Icon name="info" size={15} />

                  강연 정보 더보기

                  <Icon name="chevron-right" size={15} />
                </summary>

                <div className="rl-room-information-body">
                  <RoomInformation room={room} />
                </div>
              </details>}

              {room.status === 'ENDED' && <>
                <p className="room-ended-period">{endedPeriod(room)}</p>
                <p className="room-ended-note">
                  종료된 강연입니다.
                  새로운 참여는 불가능합니다.
                </p>
              </>}
            </div>

            <div className="host-room-tools">
              <RoomControls
                  room={room}
                  userId={userId}
                  recorder={recorder}
                  onRoom={acceptTransition}
                  onAccessError={deny}
                  onEnding={setEnding}
                  offline={!!error}
              />
            </div>
          </div>

          {room.status === 'ENDED' &&
              <RoomReportStatus
                  roomId={id}
                  endedAt={room.endedAt}
                  onAccessError={deny}
              />}

          {room.status === 'ENDED' &&
              <EndedOverview room={room} onAccessError={deny} />}

          {['LIVE', 'ENDED'].includes(room.status) &&
              <RoomWorkspace
                  room={room}
                  userId={userId}
                  user={shell.user}
                  onRecorder={setRecorder}
                  ending={ending}
                  offline={!!error}
                  onAccessError={deny}
              />}

          {room.status === 'READY' &&
              <section className="room-card host-room-info">
                <h2>강연 정보</h2>
                <RoomInformation room={room} />
              </section>}

          {import.meta.env.DEV && room.status === 'READY' &&
              <p className="room-caption">
                <a href={`/dev/rooms/${id}/ai`}>
                  AI 요약 확인
                </a>
              </p>}

          {canInvite && <RoomInvitation
              key={id}
              id={id}
              open={inviteOpen}
              onClose={() => setInviteOpen(false)}
              onAccessError={deny}
          />}

          {leave && recorder && <LeaveRoomDialog
              recorder={recorder}
              intent={leave}
              onStay={() => setLeave(null)}
              onReady={shell.onNavigate}
          />}
        </>}
  </RoomShell>
}
