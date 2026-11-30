import { loginFor, clearDraft } from '../room/state.js'
import { request } from '../stt/api.js'
import { clearAccountRecordings } from '../stt/storage.js'

export function profileRequest(userId, path, options = {}) {
  return request(path, { ...options, headers: { 'X-Expected-User-Id': String(userId) } })
}

export async function handleProfileSessionError(error, userId) {
  if (error.status === 403) {
    // 세션이 만료된 쓰기 요청은 CSRF 필터에서 먼저 거절될 수 있다.
    try { await profileRequest(userId, '/auth/me'); return false } catch (checkError) { error = checkError }
  }
  if (error.code === 'PROFILE_ACCOUNT_CHANGED') {
    window.location.reload()
    return true
  }
  if (error.status !== 401) return false
  loginFor(window.location.pathname)
  return true
}

export async function clearWithdrawnAccount(userId) {
  clearDraft(userId)
  let failed = false
  try {
    for (const key of Object.keys(sessionStorage)) {
      const pendingChat = key.startsWith('react:chat:pending:') && key.endsWith(`:HOST:${userId}`)
      if (pendingChat || key.startsWith(`react:host-end:${userId}:`)) sessionStorage.removeItem(key)
    }
  } catch { failed = true }
  try { await clearAccountRecordings(userId) } catch { failed = true }
  return !failed
}
