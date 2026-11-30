import React, { useEffect, useRef, useState } from 'react'
import { request } from '../stt/api.js'
import { Icon } from '../ui/Icon.jsx'
import { randomUuid } from '../uuid.js'
import { loginFor } from './state.js'

const endpoint = '/report-exports'
const formatTime = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul', dateStyle: 'medium', timeStyle: 'short',
})

function mutationError(error, retry) {
  if (error.code === 'REPORT_EXPORT_BUSY') return '다른 PDF 신청을 준비하고 있어요. 준비가 끝난 뒤 다시 신청해 주세요.'
  if (error.code === 'REPORT_EXPORT_STORAGE_UNAVAILABLE') return '파일 저장 공간을 사용할 수 없어요. 잠시 후 다시 시도해 주세요.'
  switch (error.status) {
    case 400: return '완료된 보고서를 1개에서 20개까지 선택해 주세요.'
    case 403: return '이 보고서를 내려받을 권한이 없습니다.'
    case 404: return '보고서 또는 신청 내역을 찾을 수 없어요.'
    case 409: return retry ? '다시 시도할 수 있는지 신청 상태를 확인해 주세요.'
      : '진행 중인 신청 또는 선택한 보고서의 완료 여부를 확인해 주세요.'
    case 410: return '보관 기간이 지났어요. 보고서를 새로 선택해 주세요.'
    default: return retry ? '재시도 접수를 확인하지 못했어요. 같은 신청에서 다시 시도해 주세요.'
      : 'PDF 신청을 확인하지 못했어요. 같은 선택으로 다시 신청해 주세요.'
  }
}

// Preserve ambiguous requests across reloads, including a POST committed just before a network failure.
function requestKey(storageKey, signature, fallback) {
  let pending = fallback.current.get(storageKey)
  try { pending ??= JSON.parse(sessionStorage.getItem(storageKey)) } catch { /* Storage is optional. */ }
  if (pending?.signature !== signature) pending = { signature, key: randomUuid() }
  fallback.current.set(storageKey, pending)
  try { sessionStorage.setItem(storageKey, JSON.stringify(pending)) } catch { /* Memory still covers retries. */ }
  return pending.key
}

export function ReportExportControls({ userId, canSelect, selected, onAccepted, onSubmitting }) {
  const [open, setOpen] = useState(false)
  const [page, setPage] = useState(0)
  const [refresh, setRefresh] = useState(0)
  const [list, setList] = useState(null)
  const [loadError, setLoadError] = useState(false)
  const [actionError, setActionError] = useState('')
  const [action, setAction] = useState(null)
  const busy = useRef(false)
  const mounted = useRef(false)
  const fallback = useRef(new Map())
  const downloadFrame = useRef(null)

  useEffect(() => {
    mounted.current = true
    return () => { mounted.current = false }
  }, [])

  useEffect(() => {
    if (!open) return
    let active = true
    let loading = false
    let timer
    let poll = false
    async function load() {
      if (!active || loading || document.hidden) return
      loading = true
      clearTimeout(timer)
      try {
        const data = await request(endpoint + '?page=' + page)
        if (!active) return
        if (!Array.isArray(data?.exports)) throw new Error('INVALID_EXPORT_LIST')
        setList({ ...data, page })
        setLoadError(false)
        poll = data.exports.some(job => job.processing && !job.expired)
        // Once processing ends, refresh again at expiry to remove stale actions.
        const untilExpiry = data.exports.filter(job => !job.expired)
          .map(job => Date.parse(job.expiresAt) - Date.now()).filter(ms => ms > 0)
        const delay = poll ? 5000 : Math.min(...untilExpiry)
        if (!document.hidden && Number.isFinite(delay)) timer = setTimeout(load, Math.min(delay + (poll ? 0 : 100), 2147483647))
      } catch (error) {
        if (!active) return
        if (error.status === 401) { loginFor('/host/rooms/history'); return }
        if (error.status === 403) setList(null)
        setLoadError(true)
        if (poll && !document.hidden) timer = setTimeout(load, 5000)
      } finally { loading = false }
    }
    function visibility() {
      clearTimeout(timer)
      if (!document.hidden) void load()
    }
    document.addEventListener('visibilitychange', visibility)
    void load()
    return () => {
      active = false
      clearTimeout(timer)
      document.removeEventListener('visibilitychange', visibility)
    }
  }, [open, page, refresh])

  async function submit(jobId) {
    if (busy.current || (!jobId && !selected.length)) return
    busy.current = true
    onSubmitting(true)
    setAction(jobId ?? 'create')
    setActionError('')
    const storageKey = 'react:report-export:v1:' + userId + ':' + (jobId ?? 'create')
    const roomIds = [...selected].sort((a, b) => a - b)
    try {
      const key = requestKey(storageKey, jobId ? 'retry' : roomIds.join(','), fallback)
      const body = jobId ? { requestKey: key } : { requestKey: key, roomIds }
      const result = await request(jobId ? endpoint + '/' + jobId + '/retry' : endpoint, { method: 'POST', body })
      if (!mounted.current) return
      if (!result?.id) throw new Error('EXPORT_RECEIPT_MISSING')
      fallback.current.delete(storageKey)
      try { sessionStorage.removeItem(storageKey) } catch { /* Optional storage. */ }
      if (!jobId) {
        onAccepted()
        setPage(0)
      }
      setList(previous => {
        if (!jobId) return { page: 0, exports: [result, ...(previous?.page === 0 ? previous.exports : [])
          .filter(entry => entry.id !== result.id)], hasNext: previous?.hasNext ?? false }
        if (!previous) return previous
        return { ...previous, exports: previous.exports.map(entry => entry.id === result.id ? result : entry) }
      })
    } catch (error) {
      if (!mounted.current) return
      if (error.status === 401) { loginFor('/host/rooms/history'); return }
      setActionError(mutationError(error, Boolean(jobId)))
    } finally {
      busy.current = false
      if (mounted.current) {
        setOpen(true)
        setRefresh(value => value + 1)
        setAction(null)
        onSubmitting(false)
      }
    }
  }

  function changePage(next) {
    setPage(next)
    setLoadError(false)
  }

  function downloadStarted() {
    setActionError('')
  }

  // A successful attachment streams directly to the browser download manager. JSON errors stay on this page.
  function downloadResponse() {
    const frameDocument = downloadFrame.current?.contentDocument
    if (frameDocument?.URL === 'about:blank') return
    let code
    try { code = JSON.parse(frameDocument.body.textContent).code } catch { /* Transport error. */ }
    if (code === 'UNAUTHENTICATED') { loginFor('/host/rooms/history'); return }
    setActionError(code === 'REPORT_EXPORT_EXPIRED' ? '보관 기간이 지났어요. 보고서를 새로 선택해 주세요.'
      : 'ZIP 파일을 받을 수 없어요. 신청 상태를 확인한 뒤 다시 시도해 주세요.')
    setRefresh(value => value + 1)
  }

  const current = list?.page === page ? list : null
  return <section className={'report-exports' + (selected.length > 0 && !open ? ' export-selecting' : '')} aria-label="보고서 PDF 다운로드">
    <div className="export-toolbar">
      {canSelect && <p>PDF로 받을 보고서를 선택하세요. <span>최대 20개</span></p>}
      <div className="export-actions">
        <button type="button" className="room-secondary" aria-expanded={open} aria-controls="export-history"
          onClick={() => setOpen(value => !value)}>다운로드 신청 내역</button>
        {canSelect && <button type="button" className="export-submit" disabled={!selected.length || action !== null}
          onClick={() => submit(null)}><Icon name="download" size={16} />
          {action === 'create' ? '신청 중…' : selected.length ? '선택한 ' + selected.length + '개 PDF 준비' : 'PDF 준비'}</button>}
      </div>
    </div>
    {actionError && <p role="alert" className="export-error">{actionError}</p>}
    <section id="export-history" className="export-history" aria-label="다운로드 신청 내역" hidden={!open}>
      <h2>다운로드 신청 내역</h2>
      {loadError && <p role="alert" className="export-error">신청 내역을 갱신하지 못했어요.{' '}
        <button type="button" className="room-secondary" onClick={() => setRefresh(value => value + 1)}>내역 다시 불러오기</button></p>}
      {!current && !loadError && <p role="status">내역을 불러오고 있어요.</p>}
      {current && (current.exports.length === 0 ? <p>아직 신청한 다운로드가 없어요.</p> : <>
        <ul className="export-jobs">{current.exports.map(job => <li key={job.id}>
          <div className="export-job-info">
            <strong>{job.items[0]?.title || '회고 보고서'}{job.totalCount > 1 && ' 외 ' + (job.totalCount - 1) + '개'}</strong>
            <div><time dateTime={job.createdAt}>{formatTime.format(new Date(job.createdAt))}</time> 신청</div>
          </div>
          <div className="export-job-result">
            <div role="status">{job.expired ? '보관 기간 만료' : <>
              {job.totalCount}개 중 {job.readyCount}개 준비됨{job.failedCount > 0 && ' · ' + job.failedCount + '개 실패'}
            </>}</div>
            {!job.expired && <small><time dateTime={job.expiresAt}>{formatTime.format(new Date(job.expiresAt))}</time>까지 받기</small>}
            {job.failedCount > 0 && !job.expired && <details><summary>실패한 강연 {job.failedCount}개</summary>
              <ul>{job.items.filter(item => item.status === 'FAILED').map(item => <li key={item.roomId}>{item.title}</li>)}</ul>
            </details>}
          </div>
          <div className="export-actions">
            {job.downloadable && !job.expired && <a className="export-download" onClick={downloadStarted}
              href={'/api/v1' + endpoint + '/' + job.id + '/download'} target="report-export-file">
              <Icon name="download" size={16} />{job.readyCount}개 다운로드</a>}
            {job.retryable && !job.expired && <button type="button" className="room-secondary" disabled={action !== null}
              onClick={() => submit(job.id)}>{action === job.id ? '재시도 중…' : '실패한 ' + job.failedCount + '개 다시 시도'}</button>}
          </div>
        </li>)}</ul>
      </>)}
      {(page > 0 || current?.hasNext) && <nav aria-label="다운로드 신청 내역 페이지" className="export-pages">
        {page > 0 && <button type="button" className="room-secondary" onClick={() => changePage(page - 1)}>이전 신청 내역</button>}
        {current?.hasNext && <button type="button" className="room-secondary" onClick={() => changePage(page + 1)}>다음 신청 내역</button>}
      </nav>}
    </section>
    <iframe name="report-export-file" title="신청한 ZIP 파일 받기" ref={downloadFrame} hidden onLoad={downloadResponse} />
  </section>
}
