import React, { useEffect, useRef, useState } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { clearWithdrawnAccount, handleProfileSessionError, profileRequest } from './session.js'

const endpoint = '/auth/me/withdrawal'

export function WithdrawalDialog({ userId, onClose }) {
  const dialog = useRef(null)
  const passwordInput = useRef(null)
  const submitting = useRef(false)
  const navigate = useNavigate()
  const [summary, setSummary] = useState(null)
  const [revision, setRevision] = useState(0)
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [uncertain, setUncertain] = useState(false)

  useEffect(() => {
    const element = dialog.current
    element.showModal()
    return () => element.close()
  }, [])
  useEffect(() => {
    let active = true
    profileRequest(userId, endpoint).then(result => {
      if (active) setSummary(result)
    }).catch(async e => {
      if (active && !(await handleProfileSessionError(e, userId))) setError('삭제할 기록을 확인하지 못했습니다.')
    })
    return () => { active = false }
  }, [revision, userId])
  function refresh() {
    setError(''); setPassword(''); setSummary(null); setRevision(value => value + 1)
  }
  async function submit(event) {
    event.preventDefault()
    if (submitting.current || !password || !summary?.confirmationToken || summary.liveCount || uncertain) return
    submitting.current = true
    setBusy(true); setError(''); setNotice('')
    try {
      await profileRequest(userId, endpoint, { method: 'POST', body: { password, confirmationToken: summary.confirmationToken } })
    } catch (e) {
      setPassword(''); setBusy(false); submitting.current = false
      if (await handleProfileSessionError(e, userId)) return
      if (e.code === 'INVALID_PASSWORD') {
        setError('현재 비밀번호가 일치하지 않습니다.')
        requestAnimationFrame(() => passwordInput.current?.focus())
      } else if (e.code === 'WITHDRAWAL_CHANGED' || e.code === 'LIVE_ROOM_EXISTS') {
        setNotice('강연 기록이 변경되었습니다. 최신 내역을 다시 확인해 주세요.')
        refresh()
      } else if (!e.status || e.status >= 500) {
        setUncertain(true); setSummary(null)
        setError('응답을 받지 못해 탈퇴 접수 여부를 확인할 수 없습니다. 로그인 상태를 다시 확인해 주세요.')
      } else setError('탈퇴가 접수되지 않았습니다. 입력과 로그인 상태를 확인해 주세요.')
      return
    }
    setPassword('')
    const cleanupFailed = !(await clearWithdrawnAccount(userId))
    navigate('/login', { replace: true, state: { withdrawalAccepted: true, cleanupFailed } })
  }
  return <dialog ref={dialog} className="room-dialog profile-dialog" aria-labelledby="withdrawal-title"
    onCancel={event => { event.preventDefault(); if (!busy) onClose() }}>
    <form onSubmit={submit}><h2 id="withdrawal-title">회원 탈퇴</h2>
      <p role="status">{notice}</p>
      {!summary && !error && <p role="status">삭제할 기록을 확인하고 있습니다.</p>}
      {summary && <><p>준비 중인 강연방 <strong>{summary.readyCount}개</strong>, 진행 중인 강연방 <strong>{summary.liveCount}개</strong>,
        종료된 강연방 <strong>{summary.endedCount}개</strong>, 회고 보고서 <strong>{summary.reportCount}개</strong>가 있습니다.</p>
        {summary.liveCount > 0 ? <p>진행 중인 강연을 직접 종료한 뒤 탈퇴할 수 있습니다.
          {' '}{summary.liveRoomId && <Link to={`/host/rooms/${summary.liveRoomId}`}>{summary.liveRoomTitle} 강연방으로 이동</Link>}</p>
          : <><p>계정과 위 기록을 영구 삭제합니다. 참여했던 청중도 채팅과 투표 기록을 다시 볼 수 없습니다. 탈퇴 후에는 복구할 수 없습니다.</p>
            <p className="profile-hint">개인 기기에 내려받은 파일은 각 기기에 남습니다.</p>
            <label htmlFor="withdrawal-password">현재 비밀번호</label>
            <p className="profile-hint">소셜 가입 후 RE:ACT 비밀번호를 설정한 적이 없다면
              {' '}<Link to="/forgot-password?returnTo=%2Fhost%2Fprofile">가입 이메일로 비밀번호 설정</Link>을 이용해 주세요.
              메일의 링크는 소셜 로그인한 이 브라우저에서 열어 주세요.</p>
            <input ref={passwordInput} id="withdrawal-password" type="password" autoComplete="current-password"
              value={password} onChange={event => { setPassword(event.target.value); setError('') }} required disabled={busy} />
          </>}
      </>}
      {error && <p className="profile-error" role="alert">{error}</p>}
      <div className="profile-actions">
        <button className="room-secondary" type="button" autoFocus onClick={onClose} disabled={busy}>취소</button>
        {uncertain ? <Link to="/login?returnTo=%2Fhost%2Fprofile" replace>로그인 상태 확인</Link>
          : !summary && error ? <button type="button" onClick={refresh}>다시 불러오기</button>
          : summary?.liveCount === 0 && <button className="profile-danger" disabled={busy || !password || !summary.confirmationToken}>
            {busy ? '접수 중…' : '계정과 강연 기록 영구 삭제'}</button>}
      </div>
    </form>
  </dialog>
}
