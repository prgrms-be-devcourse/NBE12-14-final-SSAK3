import React, { useCallback, useEffect, useId, useRef, useState } from 'react'
import { request } from '../stt/api.js'
import { Icon } from '../ui/Icon.jsx'

function signalWindow({ expiresAt, serverTime }, requestedAt, verifying) {
  if (expiresAt === null) return null
  if (!Number.isFinite(expiresAt) || !Number.isFinite(serverTime)) throw new Error('INVALID_SIGNAL_TIME')
  const receivedAt = performance.now()
  const remaining = expiresAt - serverTime
  if (remaining <= 0) return null
  // The server took its snapshot between request and receipt. Check once at the
  // earliest possible expiry, and release by the latest even if that read fails.
  const latest = receivedAt + remaining
  if (verifying?.expiresAt === expiresAt) {
    const unlockAt = Math.min(verifying.unlockAt, latest)
    return unlockAt > receivedAt ? { expiresAt, unlockAt, checkAt: null } : null
  }
  return { expiresAt, unlockAt: latest, checkAt: requestedAt + remaining }
}

export function ConfusionSignal({ roomId, connected, onAccessError }) {
  const path = `/rooms/${roomId}/confusion-signals/me`
  const hintId = useId()
  const [cooldown, setCooldown] = useState(null)
  const [sending, setSending] = useState(false)
  const [failed, setFailed] = useState(false)
  const posting = useRef(false)
  const syncAfterPost = useRef(false)
  const connectedBefore = useRef(false)
  const version = useRef(0)

  const sync = useCallback(async verifying => {
    if (document.hidden) return
    if (posting.current) {
      syncAfterPost.current = true
      return
    }
    const revision = ++version.current
    const requestedAt = performance.now()
    try {
      const result = await request(path)
      if (revision !== version.current) return
      const confirmed = signalWindow(result, requestedAt, verifying)
      setCooldown(confirmed)
      if (confirmed) setFailed(false)
    } catch {
      // A failed read can still be followed by an idempotent send.
    }
  }, [path])

  useEffect(() => {
    let active = true
    queueMicrotask(() => { if (active) void sync() })
    const onVisible = () => void sync()
    document.addEventListener('visibilitychange', onVisible)
    return () => {
      active = false
      version.current++
      document.removeEventListener('visibilitychange', onVisible)
    }
  }, [sync])

  useEffect(() => {
    if (!connected) return
    if (connectedBefore.current) void sync()
    connectedBefore.current = true
  }, [connected, sync])

  useEffect(() => {
    if (!cooldown) return
    const now = performance.now()
    const unlock = window.setTimeout(() => {
      setCooldown(current => current === cooldown ? null : current)
    }, Math.max(0, cooldown.unlockAt - now))
    let check
    if (cooldown.checkAt !== null && cooldown.checkAt < cooldown.unlockAt) {
      check = window.setTimeout(() => {
        if (performance.now() < cooldown.unlockAt) void sync(cooldown)
      }, Math.max(0, cooldown.checkAt - now))
    }
    return () => { window.clearTimeout(check); window.clearTimeout(unlock) }
  }, [cooldown, sync])

  async function send() {
    if (posting.current || cooldown) return
    const revision = ++version.current
    posting.current = true
    setSending(true)
    setFailed(false)
    const requestedAt = performance.now()
    try {
      const result = await request(path, { method: 'POST' })
      if (!Number.isFinite(result?.expiresAt)) throw new Error('SIGNAL_ACK_MISSING')
      if (revision === version.current) setCooldown(signalWindow(result, requestedAt))
    } catch (error) {
      if (revision !== version.current) return
      setFailed(true)
      if ([401, 403, 404, 409].includes(error.status)) onAccessError()
    } finally {
      posting.current = false
      if (revision === version.current) {
        setSending(false)
        if (syncAfterPost.current) {
          syncAfterPost.current = false
          void sync()
        }
      }
    }
  }

  let hint = '지금 설명이 헷갈리면 강연자에게 알려 주세요.'
  if (sending) hint = '신호를 보내고 있어요.'
  else if (cooldown) hint = '1분에 한 번 보낼 수 있어요.'
  else if (failed) hint = '전송을 확인하지 못했어요. 다시 눌러 주세요.'
  // 채팅 보내기 줄에 들어가므로 평소 안내는 화면 낭독기에만 읽히고, 보낸 뒤의 대기 안내와 실패만 화면에 보여 준다.
  const failedNow = failed && !sending && !cooldown
  let hintClass = 'participation-visually-hidden'
  if (failedNow) hintClass = 'participation-signal-error'
  else if (cooldown && !sending) hintClass = undefined

  return <div className="participation-signal">
    <button type="button" onClick={send} disabled={sending || Boolean(cooldown)} aria-describedby={hintId}>
      <Icon name={cooldown ? 'check' : 'radio'} size={18} />{cooldown ? '보냈어요' : '헷갈려요'}
    </button>
    <p id={hintId} role="status" className={hintClass}>{hint}</p>
  </div>
}
