import React, { useRef, useState } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { handleProfileSessionError, profileRequest } from './session.js'
import { PhotoEditor } from './PhotoEditor.jsx'
import { WithdrawalDialog, withdrawalReturnStatus } from './WithdrawalDialog.jsx'
import './profile.css'

export function HostProfile({user, setUser, onBack, embedded = false,}) {
  const [editing, setEditing] = useState(false)
  const [name, setName] = useState(user.name)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const [withdrawing, setWithdrawing] = useState(false)
  const editButton = useRef(null)
  const withdrawalButton = useRef(null)
  const location = useLocation()
  const navigate = useNavigate()
  const returnStatus = withdrawalReturnStatus(location.search)
  const cleanName = name.trim()
  const invalid = !cleanName || name.length > 100

  function closeWithdrawal() {
    setWithdrawing(false)
    if (returnStatus) {
      const query = new URLSearchParams(location.search)
      query.delete('withdrawal')
      navigate({ pathname: location.pathname, search: query.toString() }, { replace: true, state: location.state })
    } else requestAnimationFrame(() => withdrawalButton.current?.focus())
  }

  function finishEdit(message) {
    setEditing(false)
    setNotice(message)
    setError('')
    requestAnimationFrame(() => editButton.current?.focus())
  }
  function updateName(me) {
    setUser(current => ({ ...current, name: me.name }))
    finishEdit('이름을 저장했습니다.')
  }
  async function saveName(event) {
    event.preventDefault()
    if (busy || invalid || cleanName === user.name) return
    setError('')
    setBusy(true)
    try {
      updateName(await profileRequest(user.userId, '/auth/me', { method: 'PATCH', body: { name: cleanName } }))
    } catch (e) {
      if (await handleProfileSessionError(e, user.userId)) return
      if (e.status && e.status < 500) {
        setError('이름을 저장하지 못했습니다. 입력 내용을 확인하고 다시 시도해 주세요.')
        return
      }
      try {
        const me = await profileRequest(user.userId, '/auth/me')
        if (me.userId !== user.userId) { window.location.reload(); return }
        if (me.name === cleanName) updateName(me)
        else {
          setUser(current => ({ ...current, name: me.name }))
          setError('입력한 이름이 저장되지 않았습니다. 다시 저장해 주세요.')
        }
      } catch (checkError) {
        if (!(await handleProfileSessionError(checkError, user.userId))) setError('저장 여부를 확인하지 못했습니다. 연결을 확인한 후 다시 저장해 주세요.')
      }
    } finally { setBusy(false) }
  }
  return <section className="host-profile" aria-labelledby="profile-title">
    {embedded ? (
        <h2 id="profile-title" className="profile-section-title">기본 정보
        </h2>
    ) : (
        <header className="profile-heading">
          <h1 id="profile-title">내 프로필</h1>
          <button type="button" className="room-secondary" onClick={onBack}>돌아가기
          </button>
        </header>
    )}
    <div className="room-card profile-details">
      <PhotoEditor user={user} setUser={setUser} nameBusy={busy} />
      <div className="profile-row">
        <h2>이름</h2>
        {editing ? <form onSubmit={saveName}>
          <label className="profile-sr-only" htmlFor="profile-name">이름</label>
          <input id="profile-name" value={name} onChange={e => { setName(e.target.value); setError('') }}
            autoFocus autoComplete="name" disabled={busy} aria-invalid={invalid}
            aria-describedby="profile-name-hint profile-name-error" />
          <p id="profile-name-hint" className="profile-hint">강연방 채팅에 표시되는 이름입니다. 이전 메시지도 다시 불러오면 새 이름으로 표시됩니다.</p>
          <p id="profile-name-error" className="profile-error" aria-live="polite">{invalid ? '이름을 1~100자로 입력해 주세요.' : error}</p>
          <div className="profile-actions"><button type="button" className="room-secondary" disabled={busy} onClick={() => finishEdit('')}>취소</button>
            <button disabled={busy || invalid || cleanName === user.name}>{busy ? '저장 중…' : '저장'}</button>
          </div>
        </form> : <div className="profile-value"><span>{user.name}</span>
          <button ref={editButton} className="room-secondary" type="button" onClick={() => {
            setName(user.name); setNotice(''); setEditing(true)
          }}>이름 수정</button></div>}
      </div>
      <div className="profile-row"><h2>로그인 이메일</h2><div>{user.email}</div></div>
      <p role="status" className="profile-status">{notice}</p>
    </div>
    <h2 className="profile-section-title">계정 관리</h2>
    <div className="room-card profile-row"><h3>회원 탈퇴</h3><div className="profile-actions">
      <button type="button" ref={withdrawalButton} className="room-secondary room-end" onClick={() => setWithdrawing(true)}>탈퇴 안내 보기</button>
    </div></div>
    {(withdrawing || returnStatus) && <WithdrawalDialog key={`${user.userId}-${returnStatus || 'open'}`}
      userId={user.userId} returnStatus={returnStatus} onClose={closeWithdrawal} />}
  </section>
}
