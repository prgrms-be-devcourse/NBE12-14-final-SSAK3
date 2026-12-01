import React, { useCallback, useEffect, useRef, useState } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { clearWithdrawnAccount, handleProfileSessionError, profileRequest } from './session.js'

const endpoint = '/auth/me/withdrawal'
const providerNames = { google: 'Google', naver: '네이버' }
const returnMessages = {
  verified: '계정 확인 유효 시간이 지났습니다. 다시 인증해 주세요.',
  mismatch: '다른 계정을 선택했습니다. 가입할 때 사용한 계정으로 다시 인증해 주세요.',
  cancelled: '계정 확인을 취소했습니다.',
  expired: '계정 확인 유효 시간이 지났습니다. 다시 인증해 주세요.',
  failed: '계정을 확인하지 못했습니다. 다시 시도해 주세요.',
  unavailable: '현재 소셜 계정 확인을 이용할 수 없습니다. 잠시 후 다시 시도해 주세요.',
}

export function withdrawalReturnStatus(search) {
  const value = new URLSearchParams(search).get('withdrawal')
  return Object.hasOwn(returnMessages, value) ? value : null
}

export function WithdrawalDialog({ userId, returnStatus, onClose }) {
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
  const provider = summary?.socialProvider
  const providerName = Object.hasOwn(providerNames, provider) ? providerNames[provider] : null
  const socialVerified = summary?.socialReauthenticated === true
  const canConfirm = summary?.liveCount === 0 && !!summary.confirmationToken
    && (provider ? !!providerName && socialVerified : !!password)
  const refresh = useCallback(() => {
    setError(''); setPassword(''); setSummary(null); setRevision(value => value + 1)
  }, [])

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
  useEffect(() => {
    function restore(event) {
      if (event.persisted && !uncertain && !submitting.current) refresh()
    }
    window.addEventListener('pageshow', restore)
    return () => window.removeEventListener('pageshow', restore)
  }, [refresh, uncertain])
  async function submit(event) {
    event.preventDefault()
    if (submitting.current || !canConfirm || uncertain) return
    submitting.current = true
    setBusy(true); setError(''); setNotice('')
    try {
      const body = { confirmationToken: summary.confirmationToken }
      if (!provider) body.password = password
      await profileRequest(userId, endpoint, { method: 'POST', body })
    } catch (e) {
      setPassword('')
      const sessionHandled = await handleProfileSessionError(e, userId)
      setBusy(false); submitting.current = false
      if (sessionHandled) return
      if (e.code === 'INVALID_PASSWORD') {
        setError('현재 비밀번호가 일치하지 않습니다.')
        requestAnimationFrame(() => passwordInput.current?.focus())
      } else if (e.code === 'SOCIAL_REAUTHENTICATION_REQUIRED') {
        setNotice('탈퇴하려면 소셜 계정을 다시 확인해 주세요.')
        refresh()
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
            {providerName && socialVerified && <p className="profile-status" role="status">{providerName} 계정 확인을 마쳤습니다. 삭제할 기록을 확인한 뒤 탈퇴를 확정해 주세요.</p>}
            {providerName && !socialVerified && <>
              {returnStatus && !notice && <p className="profile-error" role="alert">{returnMessages[returnStatus]}</p>}
              <p className="profile-hint">탈퇴를 진행하려면 가입할 때 사용한 {providerName} 계정을 확인해 주세요.</p>
            </>}
            {provider && !providerName && <p role="alert">계정 인증 방법을 확인할 수 없습니다. 잠시 후 다시 시도해 주세요.</p>}
            {!provider && <>
              <label htmlFor="withdrawal-password">현재 비밀번호</label>
              <input ref={passwordInput} id="withdrawal-password" type="password" autoComplete="current-password"
                value={password} onChange={event => { setPassword(event.target.value); setError('') }} required disabled={busy} />
            </>}
          </>}
      </>}
      {error && <p className="profile-error" role="alert">{error}</p>}
      <div className="profile-actions">
        <button className="room-secondary" type="button" autoFocus onClick={onClose} disabled={busy}>취소</button>
        {uncertain ? <Link to="/login?returnTo=%2Fhost%2Fprofile" replace>로그인 상태 확인</Link>
          : !summary && error ? <button type="button" onClick={refresh}>다시 불러오기</button>
          : summary?.liveCount === 0 && providerName && !socialVerified
            ? <a className="withdrawal-verify" href={`/api/v1/auth/social/${provider}/withdrawal/start`}>{providerName} 계정 확인</a>
          : summary?.liveCount === 0 && <button className="profile-danger" disabled={busy || !canConfirm}>
            {busy ? '접수 중…' : '계정과 강연 기록 영구 삭제'}</button>}
      </div>
    </form>
  </dialog>
}
