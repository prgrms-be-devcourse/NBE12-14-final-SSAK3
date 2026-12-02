import http from 'k6/http';
import ws from 'k6/ws';
import { WebSocket } from 'k6/websockets';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

function loopback(name) {
    const url = (__ENV[name] || '').replace(/\/$/, '');
    if (!/^http:\/\/(127\.0\.0\.1|localhost):\d+$/.test(url)) {
        throw new Error(name + ' must be a loopback HTTP origin with a port');
    }
    return url;
}

const origin = loopback('BASE_URL');
const control = loopback('CONTROL_URL');
const api = origin + '/api/v1';
const fixture = JSON.parse(open(__ENV.FIXTURE_FILE));
const rooms = fixture.rooms;
const audience = fixture.audiencePerRoom;
if (!rooms?.length || !Number.isInteger(audience) || audience < 1 || audience > 50) {
    throw new Error('Expected prepared rooms and 1–50 audience members per room');
}
const senders = Math.min(10, audience);
const voters = Math.min(40, audience);
const saves = rooms.length * 12;
const chatWrites = rooms.length * senders * 6;
const votes = rooms.length * voters;
const attempts = new Counter('stt_mixed_save_attempts');
const success = new Counter('stt_mixed_save_success');
const saveMs = new Trend('stt_mixed_save_ms', true);
const burstMs = new Trend('stt_mixed_burst_ms', true);
const burstSuccess = new Counter('stt_mixed_burst_success');
const chatSent = new Counter('stt_mixed_chat_sent');
const chatReceived = new Counter('stt_mixed_chat_received');
const chatDuration = new Trend('stt_mixed_chat_ms', true);
const pollsCreated = new Counter('stt_mixed_polls_created');
const pollNotifications = new Counter('stt_mixed_poll_notifications');
const voteAttempts = new Counter('stt_mixed_vote_attempts');
const voteSuccess = new Counter('stt_mixed_votes_success');
const voteWindow = new Counter('stt_mixed_votes_in_window');
const voteMs = new Trend('stt_mixed_vote_ms', true);
const voteAcquireMs = new Trend('stt_mixed_vote_acquire_ms', true);
const transportErrors = new Counter('stt_mixed_transport_errors');
const dispatchLag = new Trend('stt_mixed_stt_dispatch_lag_ms', true);
const scheduledSave = new Trend('stt_mixed_stt_scheduled_to_ack_ms', true);
const acquireMs = new Trend('stt_mixed_stt_acquire_ms', true);
const voteRejections = new Counter('stt_mixed_vote_rejections');

// Round-robin by room so the same audience index in all four rooms does not arrive at once.
function slot(memberIndex, roomIndex) {
    return memberIndex * rooms.length + roomIndex;
}

export function setup() {
    return { enrollAt: Date.now() + 1000 };
}

const scenario = { executor: 'per-vu-iterations', iterations: 1, maxDuration: '210s', gracefulStop: '2s' };
export const options = {
    scenarios: fixture.scale ? {
        room_clients: { ...scenario, maxDuration: '7m', vus: rooms.length, exec: 'scaledRoom' },
    } : {
        hosts: { ...scenario, vus: rooms.length, exec: 'host' },
        audience_members: { ...scenario, vus: rooms.length * audience, exec: 'participant' },
    },
    summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max', 'count'],
    thresholds: {
        stt_mixed_save_attempts: ['count==' + saves],
        stt_mixed_save_success: ['count==' + saves],
        stt_mixed_burst_success: ['count==' + rooms.length],
        stt_mixed_polls_created: ['count==' + rooms.length],
        stt_mixed_poll_notifications: ['count==' + rooms.length * audience],
        stt_mixed_vote_attempts: ['count==' + votes],
        stt_mixed_votes_success: ['count==' + votes],
        stt_mixed_votes_in_window: ['count==' + votes],
        stt_mixed_chat_sent: ['count==' + chatWrites],
        stt_mixed_chat_received: ['count==' + chatWrites * audience],
        stt_mixed_transport_errors: ['count==0'],
        http_req_failed: ['rate==0'],
    },
    // URL-valued labels would give every room/participant a separate time series.
    systemTags: ['status', 'method', 'name', 'scenario', 'expected_response', 'error_code'],
};

function params(name, csrf) {
    const headers = { 'Content-Type': 'application/json' };
    if (csrf) headers[csrf.headerName] = csrf.token;
    return { headers, tags: { name }, timeout: '10s' };
}

function error(reason) {
    transportErrors.add(1);
    console.error(reason);
}

function data(response, status, name) {
    if (response.status === status) return response.json('data');
    error(name + ' returned HTTP ' + response.status);
    return null;
}

function barrier(role, roomId, index) {
    // Cookies are scoped to hosts, not ports. Keep app sessions away from the local coordinator.
    const jar = new http.CookieJar();
    const ready = http.post(control + '/ready', JSON.stringify({ role, roomId, index }),
        { ...params('control_ready'), jar });
    if (ready.status < 200 || ready.status >= 300) throw new Error('Could not register ready actor');
    const deadline = Date.now() + (fixture.scale ? 180000 : 100000);
    do {
        const clock = http.get(control + '/clock', { ...params('control_clock'), jar });
        if (clock.status !== 200) throw new Error('Measurement clock unavailable');
        const start = clock.json('startAt');
        if (Number.isSafeInteger(start) && start > 0) return start;
        sleep(0.25);
    } while (Date.now() < deadline);
    throw new Error('Readiness barrier timed out');
}

function waitUntil(time) {
    const delay = time - Date.now();
    if (delay > 0) sleep(delay / 1000);
}

async function createPoll(room, roomIndex) {
    const question = roomIndex < Math.ceil(rooms.length / 2)
        ? { type: 'GENERAL', question: '진행 속도는 어떤가요?', options: ['느려요', '적당해요', '빨라요'] }
        : { type: 'UNDERSTANDING' };
    const response = await http.asyncRequest('POST', api + '/rooms/' + room.roomId + '/polls',
        JSON.stringify({ ...question, durationSeconds: 30 }), params('mixed_create_poll', room.csrf));
    const poll = data(response, 201, 'poll creation');
    if (!poll) return;
    if (poll.roomId !== room.roomId || poll.type !== question.type || poll.options?.length !== 3) {
        error('Unexpected poll response');
        return;
    }
    pollsCreated.add(1);
}

async function saveSegment(room, sequence, startAt, dueAt, samples) {
    const key = 'mix-stt-' + room.roomId + '-' + sequence;
    const started = Date.now();
    dispatchLag.add(Math.max(0, started - dueAt));
    const estimated = new Date(started + room.clockOffsetMs).toISOString();
    const body = { startKey: room.startKey, segmentKey: key, transcript: key,
        segmentStartAt: estimated, segmentEndAt: estimated };
    const url = api + '/rooms/' + room.roomId + '/stt/sessions/' + room.sessionId + '/segments';
    attempts.add(1);
    const response = await http.asyncRequest('POST', url, JSON.stringify(body), params('mixed_stt_save', room.csrf));
    const completed = Date.now();
    if (started < startAt || started >= startAt + 60000 || completed > startAt + 60000) {
        error('STT save crossed the 60-second measurement window in room ' + room.roomId);
    }
    const row = data(response, 201, 'STT save');
    if (!row) return;
    if (!row.segmentId || row.sttSessionId !== room.sessionId || row.segmentKey !== key || row.transcript !== key) {
        error('Incorrect STT acknowledgement');
        return;
    }
    success.add(1);
    saveMs.add(response.timings.duration);
    scheduledSave.add(completed - dueAt);
    if (fixture.scale) {
        const checkout = recordAcquireMs(acquireMs, response);
        samples.push([started, response.timings.duration, checkout]);
    }
    if (started >= startAt + 15000 && started < startAt + 20000) {
        burstMs.add(response.timings.duration);
        burstSuccess.add(1);
    }
    return key;
}

function setHostCookies(room) {
    for (const [name, value] of Object.entries(room.cookies)) {
        http.cookieJar().set(origin, name, value, { path: '/' });
    }
}

function recordAcquireMs(trend, response) {
    const nanos = response.headers['X-Load-Stt-Acquire-Nanos'];
    if (nanos == null || !/^\d+$/.test(nanos)) return null;
    const ms = Number(nanos) / 1e6;
    trend.add(ms);
    return ms;
}

export async function host() {
    const index = exec.scenario.iterationInTest;
    const room = rooms[index];
    setHostCookies(room);
    transportErrors.add(0);
    const start = barrier('host', room.roomId, 0);
    for (let seq = 1; seq <= 12; seq++) {
        if (seq === 4) {
            waitUntil(start + 15000);
            await createPoll(room, index);
        }
        const due = start + 1000 + Math.floor(1000 * index / rooms.length) + (seq - 1) * 5000;
        waitUntil(due);
        await saveSegment(room, seq, start, due);
    }
    waitUntil(start + 60000);
}

function stomp(command, headers, body = '') {
    return [command, ...Object.entries(headers).map(([name, value]) => name + ':' + value), '', body]
        .join('\n') + '\0';
}

function vote(room, index, memberId, csrf, poll, start, jar, failures, samples) {
    const optionId = poll.options[index % poll.options.length].optionId;
    const started = Date.now();
    const elapsed = started - start;
    if (elapsed >= 15000 && elapsed < 20000) voteWindow.add(1);
    voteAttempts.add(1);
    const url = api + '/rooms/' + room.roomId + '/polls/' + poll.pollId + '/responses/me';
    function record(response) {
        if (response.status !== 200) {
            voteRejections.add(1, { response_status: String(response.status) });
            if (failures) failures[response.status] = (failures[response.status] || 0) + 1;
        }
        const row = data(response, 200, 'vote');
        if (!row) return;
        if (row.pollId !== poll.pollId || row.optionId !== optionId || row.participantId !== memberId || !row.changed) {
            error('Incorrect vote acknowledgement');
            return;
        }
        voteSuccess.add(1);
        voteMs.add(response.timings.duration);
        const checkout = recordAcquireMs(voteAcquireMs, response);
        if (samples) samples.push([started, response.timings.duration, checkout]);
    }
    const body = JSON.stringify({ optionId });
    const config = params('mixed_vote', csrf);
    if (jar) return http.asyncRequest('PUT', url, body, { ...config, jar }).then(record);
    record(http.put(url, body, config));
}

function receiveChat(batch, roomId, seenKeys, seenIds, samples) {
    if (batch?.roomId !== roomId || !Array.isArray(batch.messages)) {
        error('Incorrect chat batch');
        return;
    }
    for (const msg of batch.messages) {
        const match = /^mix-chat\|(\d+)\|(\d+)\|(\d+)\|(\d+)$/.exec(msg.content);
        if (!match) { error('Unexpected chat content'); continue; }
        const [room, actor, seq, sent] = match.slice(1).map(Number);
        const key = actor + '-' + seq;
        if (room !== roomId || msg.roomId !== roomId || actor >= senders || seq < 1 || seq > 6 ||
            msg.sender?.name !== 'mix-' + actor || !msg.messageId || seenIds.has(msg.messageId) ||
            seenKeys.has(key) || sent > Date.now()) {
            error('Unexpected sender, room or duplicate chat');
            continue;
        }
        seenIds.add(msg.messageId);
        seenKeys.add(key);
        chatReceived.add(1);
        const duration = Date.now() - sent;
        chatDuration.add(duration);
        if (samples) samples.push([sent, duration]);
    }
}

export function participant(preparation) {
    const ordinal = exec.scenario.iterationInTest;
    const roomIndex = Math.floor(ordinal / audience);
    const room = rooms[roomIndex];
    const index = ordinal % audience;
    const arrivalSlot = slot(index, roomIndex);
    waitUntil(preparation.enrollAt + 50 * arrivalSlot);
    const csrf = data(http.get(api + '/auth/csrf', params('mixed_join_csrf')), 200, 'join CSRF');
    if (!csrf) return;
    const joinParams = params('mixed_join', csrf);
    joinParams.headers['Idempotency-Key'] = crypto.randomUUID();
    const nickname = 'mix-' + index;
    const join = http.post(api + '/public/rooms/' + room.joinCode + '/participants',
        JSON.stringify({ nickname, recordingNoticeVersion: '2026-12-02' }), joinParams);
    const member = data(join, 201, 'audience join');
    if (!member) return;
    if (member.roomId !== room.roomId || member.nickname !== nickname) throw new Error('Incorrect participant');
    const token = data(http.get(api + '/auth/csrf', params('mixed_socket_csrf')), 200, 'socket CSRF');
    if (!token) return;
    const base = '/rooms/' + room.roomId;
    const role = { 'X-Chat-Role': 'PARTICIPANT' };
    const handshake = { jar: http.cookieJar(), tags: { name: 'mixed_socket' }, headers: {
        Origin: 'http://localhost:5173', 'Sec-WebSocket-Protocol': 'v12.stomp',
    } };
    const seenKeys = new Set();
    const seenIds = new Set();
    let start = 0;
    let sawPoll = false;
    let finished = false;
    const response = ws.connect(origin.replace(/^http:/, 'ws:') + '/ws', handshake, socket => {
        const at = (time, fn) => socket.setTimeout(fn, Math.max(1, time - Date.now()));
        socket.on('open', () => socket.send(stomp('CONNECT', {
            'accept-version': '1.2', host: 'localhost', 'heart-beat': '0,0', ...role, [token.headerName]: token.token,
        })));
        socket.on('message', message => {
            for (const part of message.split('\0')) {
                const frame = part.trimStart();
                if (!frame) continue;
                const command = frame.split('\n', 1)[0].trim();
                if (command === 'CONNECTED' && !start) {
                    for (const [id, destination] of [['chat', '/topic' + base + '/chat'],
                        ['polls', '/topic' + base + '/polls'], ['errors', '/user/queue/errors']]) {
                        socket.send(stomp('SUBSCRIBE', { id, destination, ack: 'auto', ...role }));
                    }
                    // The simple broker issues no SUBSCRIBE receipt. Every subscriber's actual deliveries are checked below.
                    start = barrier('audience', room.roomId, index);
                    if (index < senders) {
                        for (let seq = 1; seq <= 6; seq++) {
                            const offset = Math.floor(9000 * arrivalSlot / (senders * rooms.length));
                            at(start + 500 + offset + (seq - 1) * 10000, () => {
                                const content = ['mix-chat', room.roomId, index, seq, Date.now()].join('|');
                                socket.send(stomp('SEND', { destination: '/app' + base + '/chat', ...role,
                                    'content-type': 'application/json', 'X-Chat-Attempt': crypto.randomUUID(),
                                }, JSON.stringify({ content })));
                                chatSent.add(1);
                            });
                        }
                    }
                    // The final three seconds are receive-only, to distinguish a late delivery from a missing one.
                    at(start + 63000, () => { finished = true; socket.close(); });
                } else if (command === 'MESSAGE') {
                    const delimiter = /\r?\n\r?\n/.exec(frame);
                    if (!delimiter) { error('Invalid STOMP frame'); continue; }
                    const event = JSON.parse(frame.slice(delimiter.index + delimiter[0].length));
                    if (event.type === 'CHAT_BATCH') receiveChat(event.data, room.roomId, seenKeys, seenIds);
                    else if (event.type === 'ERROR') error('STOMP application error ' + event.code);
                    else if (event.type === 'POLL_CREATED') {
                        const poll = event.data;
                        if (sawPoll || poll?.roomId !== room.roomId || poll.options?.length !== 3) {
                            error('Unexpected poll lifecycle event');
                            continue;
                        }
                        sawPoll = true;
                        pollNotifications.add(1);
                        if (index < voters) {
                            const offset = Math.floor(4250 * arrivalSlot / (voters * rooms.length));
                            at(start + 15250 + offset,
                                () => vote(room, index, member.participantId, token, poll, start));
                        }
                    }
                } else if (command === 'ERROR') {
                    error('STOMP protocol error');
                    socket.close();
                }
            }
        });
        socket.on('error', () => error('WebSocket transport error'));
        socket.setTimeout(() => { if (!start) socket.close(); }, 100000);
    });
    if (response?.status !== 101 || !finished || !sawPoll || seenKeys.size !== senders * 6) {
        error('Incomplete audience session in room ' + room.roomId + ', member ' + index);
    }
}

// One k6 event loop can drive all of a room's independent HTTP sessions and STOMP sockets.
// Absolute times are assigned before the measured run; slow POSTs never postpone the next STT dispatch.
function delayUntil(time) {
    return new Promise(resolve => setTimeout(resolve, Math.max(1, time - Date.now())));
}

async function openScaledMember(room, roomIndex, index, run) {
    const jar = new http.CookieJar();
    const request = (method, path, name, body, config = {}) =>
        http.asyncRequest(method, api + path, body, { ...params(name), ...config, jar });
    const tokenResponse = await request('GET', '/auth/csrf', 'mixed_join_csrf', null);
    const token = data(tokenResponse, 200, 'audience CSRF');
    if (!token) throw new Error('Could not prepare audience CSRF');
    const nickname = 'mix-' + index;
    const join = params('mixed_join', token);
    join.headers['Idempotency-Key'] = crypto.randomUUID();
    const joined = await request('POST', '/public/rooms/' + room.joinCode + '/participants',
        'mixed_join', JSON.stringify({ nickname, recordingNoticeVersion: '2026-12-02' }), join);
    const member = data(joined, 201, 'audience join');
    if (!member || member.roomId !== room.roomId || member.nickname !== nickname) {
        throw new Error('Could not prepare audience identity');
    }
    const csrf = data(await request('GET', '/auth/csrf', 'mixed_socket_csrf', null), 200, 'socket CSRF');
    if (!csrf) throw new Error('Could not prepare socket CSRF');
    const base = '/rooms/' + room.roomId;
    const role = { 'X-Chat-Role': 'PARTICIPANT' };
    const socket = new WebSocket(origin.replace(/^http:/, 'ws:') + '/ws', null, {
        jar, tags: { name: 'mixed_socket' },
        headers: { Origin: 'http://localhost:5173', 'Sec-WebSocket-Protocol': 'v12.stomp' },
    });
    const state = { socket, index, seenKeys: new Set(), seenIds: new Set(), sawPoll: false, voteTask: null };
    run.members.push(state);

    await new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error('STOMP connection timed out')), 15000);
        socket.onopen = () => socket.send(stomp('CONNECT', {
            'accept-version': '1.2', host: 'localhost', 'heart-beat': '0,0', ...role, [csrf.headerName]: csrf.token,
        }));
        socket.onerror = () => {
            error('WebSocket transport error');
            clearTimeout(timer);
            reject(new Error('WebSocket transport error'));
        };
        socket.onclose = () => {
            clearTimeout(timer);
            if (!run.closing) error('Participant socket closed before the receive window ended');
            reject(new Error('WebSocket closed before STOMP connection'));
        };
        socket.onmessage = ({ data: message }) => {
            for (const part of message.split('\0')) {
                const frame = part.trimStart();
                if (!frame) continue;
                const command = frame.split('\n', 1)[0].trim();
                if (command === 'CONNECTED') {
                    for (const [id, destination] of [['chat', '/topic' + base + '/chat'],
                        ['polls', '/topic' + base + '/polls'], ['errors', '/user/queue/errors']]) {
                        socket.send(stomp('SUBSCRIBE', { id, destination, ack: 'auto', ...role }));
                    }
                    clearTimeout(timer);
                    resolve();
                } else if (command === 'MESSAGE') {
                    const delimiter = /\r?\n\r?\n/.exec(frame);
                    if (!delimiter) { error('Invalid STOMP frame'); continue; }
                    const event = JSON.parse(frame.slice(delimiter.index + delimiter[0].length));
                    if (event.type === 'CHAT_BATCH') receiveChat(event.data, room.roomId, state.seenKeys, state.seenIds, run.timings.chat);
                    else if (event.type === 'ERROR') error('STOMP application error ' + event.code);
                    else if (event.type === 'POLL_CREATED') {
                        if (state.sawPoll || event.data?.roomId !== room.roomId || event.data.options?.length !== 3) {
                            error('Unexpected poll lifecycle event');
                            continue;
                        }
                        state.sawPoll = true;
                        pollNotifications.add(1);
                        if (index < voters) {
                            const offset = Math.floor(4250 * slot(index, roomIndex) / (voters * rooms.length));
                            state.voteTask = delayUntil(run.start + 15250 + offset)
                                .then(() => vote(room, index, member.participantId, csrf, event.data, run.start,
                                    jar, run.voteFailures, run.timings.vote));
                        }
                    }
                } else if (command === 'ERROR') {
                    error('STOMP protocol error');
                    socket.close();
                }
            }
        };
    });
}

export async function scaledRoom(preparation) {
    const roomIndex = exec.scenario.iterationInTest;
    const room = rooms[roomIndex];
    const run = { members: [], start: 0, closing: false, voteFailures: {}, sttKeys: [],
        timings: { stt: [], vote: [], chat: [] } };
    setHostCookies(room);
    transportErrors.add(0);
    try {
        const spacing = Math.max(1, Math.min(50, Math.floor(60000 / (audience * rooms.length))));
        for (let index = 0; index < audience; index++) {
            await delayUntil(preparation.enrollAt + spacing * slot(index, roomIndex));
            await openScaledMember(room, roomIndex, index, run);
        }
        run.start = barrier('host', room.roomId, 0);
        const pending = [];
        for (let seq = 1; seq <= 12; seq++) {
            const due = run.start + 1000 + Math.floor(1000 * roomIndex / rooms.length) + (seq - 1) * 5000;
            pending.push(delayUntil(due).then(async () => {
                const key = await saveSegment(room, seq, run.start, due, run.timings.stt);
                if (key) run.sttKeys.push(key);
            }));
        }
        pending.push(delayUntil(run.start + 15000).then(() => createPoll(room, roomIndex)));
        for (const member of run.members.slice(0, senders)) {
            const offset = Math.floor(9000 * slot(member.index, roomIndex) / (senders * rooms.length));
            for (let seq = 1; seq <= 6; seq++) {
                pending.push(delayUntil(run.start + 500 + offset + (seq - 1) * 10000).then(() => {
                    const content = ['mix-chat', room.roomId, member.index, seq, Date.now()].join('|');
                    if (member.socket.readyState !== 1) { error('Chat socket closed'); return; }
                    member.socket.send(stomp('SEND', { destination: '/app/rooms/' + room.roomId + '/chat',
                        'X-Chat-Role': 'PARTICIPANT', 'content-type': 'application/json',
                        'X-Chat-Attempt': crypto.randomUUID() }, JSON.stringify({ content })));
                    chatSent.add(1);
                }));
            }
        }
        await delayUntil(run.start + 63000);
        await Promise.all([...pending, ...run.members.map(member => member.voteTask)]);
        for (const member of run.members) {
            if (!member.sawPoll || member.seenKeys.size !== senders * 6) {
                error('Incomplete audience session in room ' + room.roomId + ', member ' + member.index);
            }
        }
        const result = http.post(control + '/receipts',
            JSON.stringify({ roomId: room.roomId, sttKeys: run.sttKeys, voteFailures: run.voteFailures, timings: run.timings }),
            { ...params('control_receipts'), jar: new http.CookieJar() });
        if (result.status !== 200) error('Could not register room receipts');
    } finally {
        run.closing = true;
        for (const member of run.members) member.socket.close();
    }
}
