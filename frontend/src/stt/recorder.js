import { ApiError, isTemporary } from './api.js'
import { recordingNoticeVersion } from './recordingNoticeVersion.js'

const RETRIES = [1000, 2000, 4000, 8000, 16000]
const MAX_RECOVERY_BATCH = 5
// Speech engines end on silence, a dropped connection or a microphone switch. Restart them without asking,
// and back off only while attempts fail or end almost at once.
const RESTART_DELAYS = [1000, 2000, 4000]
const QUICK_END = 1000
const DEVICE_SETTLE = 500
const TRANSIENT_SPEECH_ERRORS = ['audio-capture', 'network']
const FATAL_SPEECH_ERRORS = ['not-allowed', 'service-not-allowed', 'language-not-supported']
const clockUnavailable = '서버 시각을 확인하지 못했습니다. 녹음을 다시 시작해 주세요.'
const storageUnavailable = '브라우저에 기록을 보관할 수 없어 녹음을 중단했습니다. 저장 공간을 확인한 뒤 저장 재시도를 눌러 주세요.'
const fresh = () => ({ version: 1, startKey: null, session: null, ownsSession: false, queue: [], archived: [],
  gap: null, stopReason: null, retryPaused: false, retryCount: 0, wasListening: false })

// Each size is a contiguous upload at the head of this recording's queue (including single gap events).
// Keep the previous groups intact when another network failure leaves more finals waiting behind them.
function planRecoveryUploads({ queue, startKey, recoveryPlan }) {
  const sizes = []
  let offset = 0
  while (offset < queue.length) {
    const first = queue[offset]
    const previous = recoveryPlan?.[sizes.length]
    const limit = Number.isInteger(previous) && previous > 0
      ? Math.min(previous, MAX_RECOVERY_BATCH) : MAX_RECOVERY_BATCH
    let size = 1
    if (first.kind === 'segment' && first.body.startKey === startKey) {
      while (size < limit && offset + size < queue.length) {
        const next = queue[offset + size]
        if (next.kind !== 'segment' || next.body.startKey !== startKey) break
        size++
      }
    }
    sizes.push(size)
    offset += size
  }
  return sizes
}

export class Recorder {
  constructor({ userId, roomId, api, store, acquire, speechFactory,
    uuid = () => crypto.randomUUID(), monotonicNow = () => performance.now(),
    schedule = (fn, delay) => setTimeout(fn, delay), cancel = id => clearTimeout(id),
    mediaDevices = globalThis.navigator?.mediaDevices }) {
    Object.assign(this, { userId, roomId, api, store, acquire, uuid, monotonicNow, schedule, cancel, mediaDevices })
    this.data = fresh()
    this.listeners = new Set()
    this.saving = Promise.resolve()
    this.phase = 'loading'
    this.message = ''
    this.interim = ''
    this.recent = []
    // Loaded records already have a durable copy. Only newly emitted finals enter this set.
    this.unsecuredSegments = new Set()
    this.storageOk = true
    this.authOk = true
    this.accountRevision = 0
    this.visible = true
    this.eligible = false
    this.speech = speechFactory({ onResult: value => this.result(value), onEnd: error => this.interrupted(error),
      now: () => this.eventTime() })
    this.restartFailures = 0
    this.deviceChanged = () => this.restartAfterDeviceChange()
    this.mediaDevices?.addEventListener?.('devicechange', this.deviceChanged)
    this.publish()
  }

  subscribe = listener => { this.listeners.add(listener); return () => this.listeners.delete(listener) }
  getSnapshot = () => this.view
  publish() {
    this.view = {
      phase: this.phase, message: this.message, interim: this.visible ? this.interim : '',
      recent: this.visible ? [...this.recent] : [],
      pending: this.visible ? this.data.queue.filter(x => x.kind === 'segment').length : 0,
      pendingGaps: this.visible ? this.data.queue.filter(x => x.kind !== 'segment').length : 0,
      archived: this.visible ? this.data.archived.length : 0,
      retryPaused: this.data.retryPaused, retrying: !!this.retryTimer,
      sending: !!this.draining, busy: !!this.busy,
      storageOk: this.storageOk, authOk: this.authOk, visible: this.visible,
      hasSession: !!this.data.session, stopPending: !!this.data.stopReason,
      readyToCloseRoom: this.readyToCloseRoom(),
      unsecuredSegmentCount: this.visible ? this.unsecuredSegments.size : 0,
      hasUnsecuredSegments: this.unsecuredSegments.size > 0,
      awaitingSpeechEnd: !!this.pausing,
      navigationSafe: this.navigationPause === 'paused' && this.unsecuredSegments.size === 0,
      canStart: !!this.release && this.visible && !this.busy && !this.disposed
        && this.navigationPause !== 'pausing'
        && !['listening', 'starting', 'stopping', 'loading', 'blocked'].includes(this.phase),
    }
    for (const listener of this.listeners) listener()
  }

  async persist() {
    const snapshot = structuredClone(this.data)
    const task = this.saving.catch(() => {}).then(() => this.store.save(snapshot))
    this.saving = task
    try {
      await task
      const storageRecovered = !this.storageOk
      this.storageOk = true
      if (storageRecovered || this.unsecuredSegments.size) {
        if (storageRecovered && this.message === storageUnavailable) this.message = '브라우저 저장소를 다시 사용할 수 있습니다.'
        // Another final may have arrived while this particular snapshot was being written.
        for (const item of [...snapshot.queue, ...snapshot.archived]) {
          if (item.kind === 'segment') this.unsecuredSegments.delete(item.body.segmentKey)
        }
        this.publish()
      }
      return true
    } catch {
      if (this.storageOk) {
        this.storageOk = false
        this.message = storageUnavailable
        this.pause('ERROR')
      }
      this.publish()
      return false
    }
  }

  async prepareForNavigation() {
    this.navigationPause = 'pausing'
    const stopped = this.pause('MANUAL_STOP')
    this.publish()
    // The engine can emit further finals after stop() and before its end event.
    await stopped
    if (this.disposed) return
    this.navigationPause = 'paused'
    this.retryNavigationSave()
    this.publish()
  }

  retryNavigationSave() {
    if (!this.loaded || !this.release || this.disposed) return
    this.data.retryCount = 0
    this.data.retryPaused = false
    this.cancel(this.retryTimer)
    this.retryTimer = null
    if (!this.draining) this.captureRecoveryPlan()
    // Either destination is sufficient. An unavailable server must not delay the disk write.
    void this.persist()
    if (this.authOk) this.drain()
    else this.verifyUser().then(() => this.drain()).catch(error => this.fail(error))
  }

  readyToCloseRoom() {
    const { session, queue, stopReason, startKey, archived } = this.data
    return this.loaded && this.visible && this.authOk && !this.disposed && !this.busy
      && this.phase !== 'blocked' && !queue.length && !stopReason
      && (!startKey || !!session) && session?.status !== 'RECORDING'
      && !archived.some(item => item.sessionId === session?.sttSessionId)
  }

  async finishForRoomEnd() {
    await this.init()
    if (this.readyToCloseRoom()) return true
    if (!this.disposed && this.lockUnsupported) {
      // Recording cannot start here. Still check for work left by an earlier visit.
      const saved = await this.store.load()
      return !saved || (saved.version === 1 && Array.isArray(saved.queue) && !saved.queue.length
        && Array.isArray(saved.archived) && !saved.archived.length
        && !saved.stopReason && !saved.gap && (!saved.startKey || !!saved.session)
        && saved.session?.status !== 'RECORDING')
    }
    if (this.disposed || !this.loaded || !this.release || this.busy || this.phase === 'blocked') return false
    // A lost start response may have left a server session even before the microphone opened.
    if (!this.data.session && this.data.startKey) {
      await this.verifyUser()
      const session = await this.api.lookup(this.data.startKey)
      if (session?.status === 'RECORDING' && !session.canRecord) return false
      this.data.session = session
      this.data.ownsSession = !!session?.canRecord
      if (!session) this.data.startKey = null
      await this.persist()
    }
    if (this.data.stopReason) await this.retry()
    else if (this.data.session?.status === 'RECORDING' && this.data.ownsSession) await this.stop()
    else if (this.data.queue.length) await this.retry()
    return this.readyToCloseRoom()
  }

  async verifyUser() {
    const revision = this.accountRevision
    const me = await this.api.me()
    if (this.disposed || revision !== this.accountRevision) throw new ApiError(401, 'ACCOUNT_CHANGED')
    if (String(me.userId) !== String(this.userId)) {
      this.accountRevision++
      this.authOk = false
      this.visible = false
      this.publish()
      throw new ApiError(401, 'ACCOUNT_CHANGED')
    }
    this.authOk = true
    this.visible = true
  }

  syncClock(serverTime) {
    const epoch = typeof serverTime === 'string' && /(?:Z|[+-]\d{2}:\d{2})$/.test(serverTime)
      ? Date.parse(serverTime) : NaN
    // Anchor at receipt so network delay cannot move a gap into the server's future.
    this.clock = Number.isFinite(epoch) ? { epoch, receivedAt: this.monotonicNow() } : null
    return Boolean(this.clock)
  }

  eventTime() {
    const elapsed = Math.floor(this.monotonicNow() - this.clock.receivedAt)
    return new Date(this.clock.epoch + elapsed).toISOString()
  }

  init() {
    if (!this.initializing) this.initializing = this.initialize()
    return this.initializing
  }

  async initialize() {
    if (this.disposed) return
    try {
      this.release = await this.acquire()
      if (this.disposed) { this.release?.(); return }
      if (!this.release) {
        this.phase = 'blocked'
        this.message = '다른 탭에서 녹음 화면을 사용 중입니다. 해당 탭을 닫고 다시 연결해 주세요.'
        return
      }
      await this.verifyUser()
      const records = await this.api.records() // Server ownership check before showing local content.
      const saved = await this.store.load()
      if (saved && (saved.version !== 1 || !Array.isArray(saved.queue) || !Array.isArray(saved.archived))) {
        throw new Error('INVALID_LOCAL_RECORD')
      }
      this.data = saved || fresh()
      this.recoverOnNextFlush = this.data.queue.length > 0
      this.loaded = true
      if (this.disposed) return
      this.phase = 'idle'
      if (this.data.startKey && (!this.data.session || this.data.session.status === 'RECORDING')) {
        const session = await this.api.lookup(this.data.startKey)
        if (!session) {
          this.archiveQueue('서버에서 이전 녹음 세션을 찾을 수 없습니다.')
          this.data = { ...fresh(), archived: this.data.archived }
          await this.persist()
          if (!this.disposed) this.poll()
          return
        }
        if (!session.canRecord && session.status === 'RECORDING' && !this.data.ownsSession) {
          this.phase = 'paused'
          this.message = '다른 녹음 세션이 진행 중입니다. 해당 세션을 종료한 후 다시 시작해 주세요.'
          await this.persist()
          return
        }
        this.data.session = session
        if (session.canRecord) this.data.ownsSession = true
        this.eligible = session.canRecord
        this.phase = session.canRecord ? 'paused' : 'ended'
        if (session.canRecord && !this.data.stopReason) {
          this.syncClock(session.serverTime)
          const existing = records.gaps.find(gap => gap.sessionId === session.sttSessionId && !gap.endedAt)
          const awaitingClose = this.data.queue.some(item => item.kind === 'gapClose')
          if (!this.data.gap && existing && !awaitingClose) {
            this.data.gap = { key: this.uuid(), gapId: existing.gapId, startedAt: existing.startedAt }
          }
          if (!this.clock) this.message = clockUnavailable
          else if (this.data.gap) this.message = '음성 인식이 중단되어 있습니다. 녹음 재개를 눌러 주세요.'
          else if (this.data.everStarted || this.data.wasListening) {
            this.openGap('ERROR')
            this.message = '이전 녹음의 정확한 중단 시각을 확인할 수 없습니다. 녹음 재개를 눌러 주세요.'
          } else this.message = '시작한 녹음 세션이 있습니다. 녹음 재개를 눌러 주세요.'
        } else if (!session.canRecord && session.status === 'RECORDING') {
          this.data.stopReason = 'MANUAL_STOP'
          this.message = '강연이 종료되어 녹음을 재개할 수 없습니다.'
        }
        this.data.wasListening = false
      }
      await this.persist()
      this.drain()
      if (!this.disposed) this.poll()
    } catch (error) {
      this.phase = 'blocked'
      this.lockUnsupported = error.message === 'TAB_LOCK_UNSUPPORTED'
      this.message = this.lockUnsupported
        ? '이 브라우저에서는 안전한 탭 간 녹음 제어를 지원하지 않습니다. Chrome의 HTTPS 화면에서 이용해 주세요.'
        : '녹음 화면을 불러오지 못했습니다. 로그인·강연방 접근 권한과 브라우저 저장소를 확인해 주세요.'
      if (error.status === 401) this.authOk = false
    } finally { this.publish() }
  }

  openGap(reason) {
    if (!this.clock || this.data.gap || !this.data.session || !this.eligible || this.data.stopReason) return
    const key = this.uuid()
    const startedAt = this.eventTime()
    this.data.gap = { key, startedAt, gapId: null }
    this.data.queue.push({ id: this.uuid(), kind: 'gapOpen', gapKey: key,
      body: { startKey: this.data.startKey, eventKey: key, reason, startedAt } })
  }

  closeGap() {
    const gap = this.data.gap
    if (!gap) return
    this.data.queue.push({ id: this.uuid(), kind: 'gapClose', gapKey: gap.key, gapId: gap.gapId,
      body: { startKey: this.data.startKey, endedAt: this.eventTime() } })
    this.data.gap = null
  }

  result({ finals, interim }) {
    if ((this.disposed && !this.collectingLastResults) || !this.data.session) return
    this.interim = interim
    for (const final of finals) {
      const segment = { ...final, startKey: this.data.startKey, segmentKey: this.uuid() }
      this.unsecuredSegments.add(segment.segmentKey)
      this.data.queue.push({ id: this.uuid(), kind: 'segment', body: segment })
      this.recent.push(segment)
      if (this.recent.length > 30) this.recent.shift()
    }
    this.publish()
    if (finals.length) {
      void this.persist()
      void this.drain()
    }
  }

  pause(reason = 'ERROR') {
    this.cancelAutomaticResume()
    if (this.phase === 'listening' || this.phase === 'starting') {
      this.openGap(reason)
      this.data.wasListening = false
      this.phase = 'paused'
      return this.stopSpeech()
    }
    return this.pausing || Promise.resolve()
  }

  stopSpeech() {
    if (!this.pausing) {
      this.pausing = this.speech.stop().finally(() => {
        this.interim = ''
        this.pausing = null
        this.publish()
      })
      this.publish()
    }
    return this.pausing
  }

  async interrupted(error) {
    if (this.disposed || this.phase !== 'listening') return
    const intent = this.recordingIntent
    // Only runs that end right after starting count toward giving up.
    this.restartFailures = this.monotonicNow() - this.listeningSince >= QUICK_END ? 0 : this.restartFailures + 1
    this.openGap(error === 'not-allowed' ? 'PERMISSION_DENIED' : 'ERROR')
    this.phase = 'paused'
    this.data.wasListening = false
    this.interim = ''
    this.message = '음성 인식이 중단되었습니다.'
    await this.persist()
    this.drain()
    // A device change or a manual action may have moved on while the gap was being saved.
    if (this.phase !== 'paused') return
    this.scheduleRestart(intent, error)
    this.publish()
  }

  scheduleRestart(intent, error) {
    if (FATAL_SPEECH_ERRORS.includes(error)) {
      this.cancelAutomaticResume()
      this.message = '마이크 권한·인식 언어를 확인한 후 녹음 재개를 눌러 주세요.'
    } else if (!intent || this.recordingIntent !== intent || this.navigationPause || !this.storageOk || !this.authOk) {
      this.message = '음성 인식이 중단되었습니다. 녹음 재개를 눌러 주세요.'
    } else if (this.restartFailures >= RESTART_DELAYS.length) {
      this.message = '음성 인식이 계속 바로 꺼져 자동 재시작을 멈췄습니다. 마이크를 확인한 후 녹음 재개를 눌러 주세요.'
    } else {
      const delay = this.restartFailures || TRANSIENT_SPEECH_ERRORS.includes(error)
        ? RESTART_DELAYS[this.restartFailures] : 500
      this.message = '음성 인식이 끊겨 다시 시작합니다.'
      this.cancel(this.restartTimer)
      this.restartTimer = this.schedule(() => this.start(intent.version, intent), delay)
    }
  }

  // A Bluetooth headset switching to call mode drops the microphone for a moment. Each change event
  // postpones the restart, so recognition starts again once the new device has settled.
  restartAfterDeviceChange() {
    const intent = this.recordingIntent
    if (this.disposed || this.busy || this.phase !== 'paused' || !intent || this.navigationPause
        || !this.storageOk || !this.authOk || !this.data.session || this.data.stopReason) return
    this.cancel(this.restartTimer)
    this.restartFailures = 0
    this.message = '마이크 장치가 바뀌어 음성 인식을 다시 시작합니다.'
    this.restartTimer = this.schedule(() => this.start(intent.version, intent), DEVICE_SETTLE)
    this.publish()
  }

  cancelAutomaticResume() {
    this.recordingIntent = null
    this.cancel(this.restartTimer)
  }

  async start(version, automaticIntent = null) {
    if (version !== recordingNoticeVersion || (automaticIntent && this.recordingIntent !== automaticIntent)) return
    if (this.busy || this.disposed || !this.loaded || !this.release || this.phase === 'listening') return
    if (this.navigationPause === 'pausing' || (automaticIntent && this.navigationPause)) return
    // This intent exists only for the confirmed run and is never written to browser storage.
    const intent = automaticIntent || { version }
    this.recordingIntent = intent
    this.navigationPause = null
    this.busy = true
    this.phase = 'starting'
    this.message = '녹음 시작 가능 여부를 확인하고 있습니다.'
    this.publish()
    let firstStart = false
    try {
      await this.verifyUser()
      if (this.disposed) return
      await this.pausing
      if (!await this.persist()) throw new Error('STORAGE')
      if (this.disposed || this.navigationPause) return
      this.storageOk = true
      if (this.data.stopReason) {
        this.message = '이전 세션의 종료 처리를 먼저 완료해 주세요.'
        this.phase = 'stopping'
        return
      }
      if (!this.data.startKey || this.data.session?.status !== 'RECORDING' && this.data.session) {
        if (this.data.queue.length) throw new Error('PENDING_RECORDS')
        this.data = { ...fresh(), archived: this.data.archived, startKey: this.uuid() }
        this.clock = null
        this.recent = []
      }
      // Save the key before POST: a lost response must never generate another key.
      if (!this.data.startKey) this.data.startKey = this.uuid()
      if (!await this.persist()) throw new Error('STORAGE')
      if (this.disposed || this.navigationPause) return
      const session = automaticIntent ? await this.api.lookup(this.data.startKey)
          : await this.api.start(this.data.startKey, version)
      if (this.disposed) return
      if (!session) {
        this.phase = 'paused'
        this.message = '이전 녹음 세션을 찾지 못했습니다. 녹음 시작 여부를 다시 확인해 주세요.'
        return
      }
      if (session.canRecord && (session.recordingNoticeVersion !== version
          || automaticIntent && session.sttSessionId !== this.data.session?.sttSessionId)) {
        this.cancelAutomaticResume()
        this.phase = 'paused'
        this.message = '이 녹음 세션의 현장 동의를 다시 확인해 주세요.'
        return
      }
      if (!session.canRecord && session.status === 'RECORDING' && !this.data.ownsSession) {
        this.phase = 'paused'
        this.message = '다른 녹음 세션이 진행 중입니다. 해당 세션을 종료한 후 다시 시작해 주세요.'
        return
      }
      this.data.session = session
      if (session.canRecord) this.data.ownsSession = true
      this.eligible = session.canRecord
      if (!session.canRecord) {
        this.phase = 'ended'
        this.message = '강연·세션이 종료되었거나 다른 녹음 세션이 진행 중입니다.'
        await this.persist()
        return
      }
      if (!this.syncClock(session.serverTime)) {
        this.phase = 'paused'
        this.message = clockUnavailable
        await this.persist()
        return
      }
      firstStart = !this.data.everStarted
      if (!await this.persist()) throw new Error('STORAGE')
      if (this.navigationPause || this.disposed || this.recordingIntent !== intent) return
      await this.speech.start()
      if (this.disposed) { this.speech.abort(); return }
      if (this.navigationPause || this.recordingIntent !== intent) { await this.stopSpeech(); return }
      this.closeGap()
      this.data.everStarted = true
      this.data.wasListening = true
      this.phase = 'listening'
      this.message = ''
      this.listeningSince = this.monotonicNow()
      if (!automaticIntent) this.restartFailures = 0
      await this.persist()
      this.drain()
    } catch (error) {
      this.phase = 'paused'
      this.message = '녹음을 시작하지 못했습니다. 연결·마이크 권한을 확인한 후 다시 시도해 주세요.'
      if (firstStart && !this.navigationPause && this.data.session && this.eligible && !error.status && error.message !== 'STORAGE') {
        this.data.stopReason = 'ERROR'
        this.phase = 'stopping'
        this.message = '처음 마이크를 켜지 못해 세션을 종료합니다. 권한과 장치를 확인해 주세요.'
        await this.persist()
        this.drain()
      } else if (automaticIntent && !error.status && error.message !== 'STORAGE') {
        // The microphone may still be missing while a headset switches modes.
        this.restartFailures++
        this.scheduleRestart(automaticIntent, error.message)
      } else if (error.status === 401) await this.fail(error)
      else if (error.message === 'STORAGE') this.message = '브라우저 저장소를 사용할 수 없어 녹음을 시작하지 않았습니다.'
    } finally { this.busy = false; this.publish() }
  }

  async stop(discard = false) {
    if (this.busy || !this.data.session || this.disposed) return
    this.busy = true
    this.cancelAutomaticResume()
    this.phase = 'stopping'
    this.message = '남은 기록 저장 중입니다.'
    this.publish()
    await this.stopSpeech() // result events received before end are enqueued first.
    this.data.wasListening = false
    this.data.stopReason ||= 'MANUAL_STOP'
    if (discard) {
      // Wait for an in-flight write before moving remaining requests out of the queue.
      if (this.draining) await this.draining
      this.archiveQueue('강연자가 서버 저장 없이 종료를 선택했습니다.')
    }
    this.data.retryPaused = false
    this.data.retryCount = 0
    this.cancel(this.retryTimer)
    this.retryTimer = null
    await this.persist()
    this.busy = false
    this.publish()
    await this.drain()
  }

  archiveQueue(reason) {
    this.data.archived.push(...this.data.queue.map(item => ({ ...item,
      sessionId: this.data.session?.sttSessionId, reason })))
    this.data.queue = []
    delete this.data.recoveryPlan
    this.recoverOnNextFlush = false
  }

  async retry() {
    if (this.disposed || !this.loaded || !this.release || this.busy || this.phase === 'blocked') return
    this.data.retryCount = 0
    this.data.retryPaused = false
    this.cancel(this.retryTimer)
    this.retryTimer = null
    if (!this.draining) this.captureRecoveryPlan()
    // Local recovery uses the existing account/room key even while the network is unavailable.
    const saved = this.persist()
    try {
      await this.verifyUser()
      if (!this.disposed) await this.drain()
    } catch (error) { await this.fail(error) }
    await saved
    this.publish()
  }

  drain() {
    if (this.draining) return this.draining
    if (this.disposed || !this.authOk || !this.release || this.data.retryPaused || this.retryTimer) return Promise.resolve()
    this.draining = this.flush().finally(() => {
      this.draining = null
      this.publish()
      if (this.data.session && (this.data.queue.length || this.data.stopReason)
          && this.authOk && !this.data.retryPaused && !this.retryTimer && !this.disposed) {
        queueMicrotask(() => this.drain())
      }
    })
    this.publish()
    return this.draining
  }

  captureRecoveryPlan() {
    const recovering = this.recoverOnNextFlush
    this.recoverOnNextFlush = false
    if (!recovering || !this.data.queue.length) return false
    // Freeze all group boundaries before verifying the user. Any snapshot that includes later
    // finals also includes this plan, even if the page dies before the first acknowledgement.
    this.data.recoveryPlan = planRecoveryUploads(this.data)
    return true
  }

  async flush() {
    if (this.captureRecoveryPlan()) void this.persist()
    if (!this.data.session || (!this.data.queue.length && !this.data.stopReason)) return
    try {
      await this.verifyUser()
      while (this.data.queue.length && !this.disposed && this.authOk) {
        const count = this.data.recoveryPlan?.[0] ?? 1
        const items = this.data.queue.slice(0, count)
        const [item] = items
        if (item.kind === 'gapClose' && !item.gapId) throw new ApiError(409, 'GAP_DEPENDENCY')
        try {
          if (items.length > 1) {
            await this.api.sendBatch(this.data.session.sttSessionId, items)
          } else {
            const response = await this.api.send(this.data.session.sttSessionId, item)
            if (item.kind === 'gapOpen') {
              if (this.data.gap?.key === item.gapKey) this.data.gap.gapId = response.gapId
              for (const pending of this.data.queue) {
                if (pending.gapKey === item.gapKey && pending.kind === 'gapClose') pending.gapId = response.gapId
              }
            }
          }
          this.data.queue.splice(0, items.length)
          this.data.recoveryPlan?.shift()
          for (const entry of items) {
            if (entry.kind === 'segment') this.unsecuredSegments.delete(entry.body.segmentKey)
          }
          this.data.retryCount = 0
          // Writes are serialized by persist(). A slow disk must not stall the upload queue.
          void this.persist()
          this.publish()
        } catch (error) {
          if (isTemporary(error) || error.status === 401) throw error
          if (items.length > 1 && error.status !== 403) {
            // A rejected group (or a server with only the single route) can still have a valid prefix.
            delete this.data.recoveryPlan
            continue
          }
          await this.pause()
          this.archiveQueue('서버가 저장을 거절했습니다. 강연 종료·권한·요청 충돌을 확인해 주세요.')
          this.data.stopReason ||= this.data.session.status === 'RECORDING' ? 'ERROR' : null
          this.message = '일부 기록을 서버에 저장하지 못했습니다. 남은 기록을 다운로드할 수 있습니다.'
          await this.persist()
          break
        }
      }
      if (this.data.stopReason && !this.disposed && this.authOk) {
        const reason = this.data.stopReason
        const session = await this.api.stop(this.data.session.sttSessionId, this.data.stopReason)
        this.data.session = session
        this.data.stopReason = null
        this.data.gap = null
        this.data.wasListening = false
        this.eligible = false
        this.phase = 'ended'
        this.message = reason === 'ERROR'
          ? '녹음 오류로 세션이 종료되었습니다. 마이크 권한·장치와 저장 안내를 확인한 후 다시 시작해 주세요.'
          : '녹음이 종료되었습니다.'
        await this.persist()
      }
    } catch (error) { void this.fail(error) }
  }

  async fail(error) {
    if (this.disposed) return
    this.recoverOnNextFlush = true
    if (error.status === 401) {
      this.authOk = false
      this.pause()
      this.data.retryPaused = true
      this.message = this.visible ? '로그인이 만료되어 녹음을 중단했습니다. 같은 계정으로 로그인해 주세요.'
        : '다른 계정으로 로그인되어 이전 계정의 기록을 숨겼습니다.'
    } else if (isTemporary(error)) {
      const delay = RETRIES[this.data.retryCount]
      if (delay !== undefined) {
        this.data.retryCount++
        this.retryTimer = this.schedule(() => { this.retryTimer = null; this.drain() }, delay)
        this.message = '연결 문제로 기록 저장을 재시도하고 있습니다.'
      } else {
        this.data.retryPaused = true
        this.message = '미전송 기록이 남아 있습니다. 저장 재시도를 눌러 주세요.'
      }
    } else {
      this.pause()
      this.data.retryPaused = true
      this.message = '요청이 거절되었습니다. 강연 상태와 접근 권한을 확인해 주세요.'
    }
    await this.persist()
    this.publish()
  }

  poll() {
    this.pollTimer = this.schedule(async () => {
      try {
        if (!this.disposed && this.authOk && this.data.session?.status === 'RECORDING' && !this.busy) {
          await this.verifyUser()
          const session = await this.api.lookup(this.data.startKey)
          if (!session?.canRecord) {
            this.eligible = false
            await this.pause()
            this.data.session = session || { ...this.data.session, status: 'STOPPED', canRecord: false }
            this.phase = 'ended'
            this.message = '강연 또는 녹음 세션이 종료되었습니다.'
            if (session?.status === 'RECORDING') this.data.stopReason ||= 'MANUAL_STOP'
            await this.persist()
            this.drain()
          }
        }
      } catch (error) {
        if (error.status === 401 || error.status === 403) await this.fail(error)
      } finally { if (!this.disposed) this.poll(); this.publish() }
    }, 15000)
  }

  async verifyLocalAccess() {
    if (this.disposed || !this.loaded || !this.visible) throw new ApiError(401, 'ACCOUNT_CHANGED')
    try { await this.verifyUser() } catch (error) {
      // Allow recovery downloads during an outage, using this screen's verified account.
      if (isTemporary(error) && this.authOk && this.visible) return
      await this.fail(error)
      throw error
    }
  }

  async exportRecords() {
    const records = [...this.data.archived, ...this.data.queue.map(item => ({ ...item, sessionId: this.data.session?.sttSessionId }))]
    await this.verifyLocalAccess()
    if (this.disposed || !this.visible) throw new ApiError(401, 'ACCOUNT_CHANGED')
    return JSON.stringify({ roomId: this.roomId, exportedAt: new Date().toISOString(),
      notice: '추정 시각입니다. 서버 보고서에 자동 반영되지 않습니다.',
      records }, null, 2)
  }

  async deleteArchived() {
    await this.verifyLocalAccess()
    const previous = this.data.archived
    this.data.archived = []
    if (!await this.persist()) {
      this.data.archived = previous
      this.publish()
      throw new Error('STORAGE')
    }
    for (const item of previous) {
      if (item.kind === 'segment') this.unsecuredSegments.delete(item.body.segmentKey)
    }
    this.publish()
  }

  dispose() {
    if (!this.disposing) this.disposing = this.cleanup()
    return this.disposing
  }

  async cleanup() {
    this.disposed = true
    for (const timer of [this.retryTimer, this.restartTimer, this.pollTimer]) this.cancel(timer)
    this.mediaDevices?.removeEventListener?.('devicechange', this.deviceChanged)
    if (this.data.wasListening) this.openGap('ERROR')
    this.data.wasListening = false
    if (this.phase === 'listening' || this.pausing) {
      // stop() can deliver final words during a room/account change. Keep them in the original store.
      this.phase = 'paused'
      this.collectingLastResults = true
      try { await this.stopSpeech() } finally { this.collectingLastResults = false }
    } else this.speech.abort()
    await this.initializing
    if (this.release) {
      // Keep ownership until outstanding writes finish, preventing stale snapshots in another tab.
      await this.draining
      if (this.loaded) await this.persist()
      this.release()
      this.release = null
    }
  }
}
