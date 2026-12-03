// 운영 QA 강연자 한 명의 전용 LIVE 방 6개에서 15초 투표를 두 번 연다.
// HOST_PLAN_FILE: {titlePrefix, rooms:[{roomId, runId, firstPollType}, ...]}.
// HOST_MODE=preflight(기본) 또는 run. run은 청중과 같은 START_AT_MS가 필요하다.
// QA_HOST_EMAIL / QA_HOST_PASSWORD는 호스트 프로세스 환경으로만 전달한다.
import http from 'k6/http';
import { check, sleep } from 'k6';

const api = 'https://' + 'www.re-act.site' + '/api/v1';
const mode = __ENV.HOST_MODE || 'preflight';
const planText = __ENV.HOST_PLAN_FILE ? open(__ENV.HOST_PLAN_FILE) : '';
const startAt = Number(__ENV.START_AT_MS);
const types = ['GENERAL', 'UNDERSTANDING'];

export const options = {
    scenarios: { host: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '15m' } },
    maxRedirects: 0, batch: 6, batchPerHost: 6,
    systemTags: ['status', 'method', 'name', 'expected_response', 'error_code'],
    thresholds: { checks: ['rate==1'], http_req_failed: ['rate==0'] },
};

// Only messages built by this script can reach the log. Response bodies may include session details.
class HostError extends Error {}
function requireThat(condition, message) {
    if (!condition) throw new HostError(message);
}
function logEvent(name, value) {
    console.log(name + ' ' + JSON.stringify(value));
}

function readPlan() {
    let plan;
    try { plan = JSON.parse(planText); } catch { throw new HostError('Invalid HOST_PLAN_FILE JSON'); }
    requireThat(mode === 'preflight' || mode === 'run', 'Unknown HOST_MODE');
    requireThat(typeof plan?.titlePrefix === 'string' && plan.titlePrefix.trim() === plan.titlePrefix &&
        plan.titlePrefix.length > 0 && Array.isArray(plan.rooms) && plan.rooms.length === 6, 'Invalid six-room plan');
    const ids = new Set(), runs = new Set();
    for (const room of plan.rooms) {
        requireThat(Number.isSafeInteger(room?.roomId) && room.roomId > 0 &&
            typeof room.runId === 'string' && /^[A-Za-z0-9]{1,10}$/.test(room.runId) &&
            types.includes(room.firstPollType), 'Invalid room ID, run ID or poll type');
        ids.add(room.roomId);
        runs.add(room.runId);
    }
    requireThat(ids.size === 6 && runs.size === 6 &&
        plan.rooms.filter(room => room.firstPollType === 'GENERAL').length === 3, 'Expected six unique rooms/runs and a 3:3 split');
    requireThat(__ENV.QA_HOST_EMAIL && __ENV.QA_HOST_PASSWORD, 'Dedicated QA host login settings missing');
    if (mode === 'run') {
        requireThat(Number.isSafeInteger(startAt) && startAt > Date.now(), 'START_AT_MS must be a future epoch millisecond');
    }
    return plan;
}

function params(name, token) {
    const headers = { 'Content-Type': 'application/json' };
    if (token) headers[token.headerName] = token.token;
    return { headers, tags: { name }, redirects: 0, timeout: '8s' };
}
function data(response, status, operation) {
    requireThat(response?.status === status, operation + ' HTTP ' + (response?.status ?? 0));
    let body;
    try { body = response.json('data'); } catch { /* sanitized below */ }
    requireThat(body && typeof body === 'object', operation + ' invalid response');
    return body;
}
function csrf() {
    const token = data(http.get(api + '/auth/csrf', params('host_csrf')), 200, 'CSRF');
    requireThat(token.headerName === 'X-CSRF-TOKEN' && typeof token.token === 'string' && token.token.length,
        'Invalid CSRF token response');
    return token;
}
function waitUntil(at) {
    const seconds = (at - Date.now()) / 1000;
    if (seconds > 0) sleep(seconds);
}
function marker(room) {
    return '[QA ' + room.runId + '] ';
}
function roomBase(room) {
    return api + '/rooms/' + room.roomId;
}
function readRooms(rooms, path, name) {
    return http.batch(rooms.map(room => ({
        method: 'GET', url: roomBase(room) + path, params: params(name),
    })));
}

function preflight(plan) {
    const details = readRooms(plan.rooms, '', 'host_owned_room');
    const history = readRooms(plan.rooms, '/polls', 'host_existing_polls');
    for (let i = 0; i < plan.rooms.length; i++) {
        const room = plan.rooms[i];
        const detail = data(details[i], 200, 'Owner detail room ' + room.roomId);
        requireThat(detail.roomId === room.roomId && detail.status === 'LIVE' &&
            typeof detail.title === 'string' && detail.title.startsWith(plan.titlePrefix),
            'Owner, LIVE state or test-title mismatch in room ' + room.roomId);
        const polls = data(history[i], 200, 'Poll list room ' + room.roomId).polls;
        requireThat(Array.isArray(polls) && polls.every(p => p.roomId === room.roomId && p.status === 'CLOSED' &&
            typeof p.question === 'string' && !p.question.startsWith(marker(room))),
            'Open/unexpected poll or previously used run ID in room ' + room.roomId);
    }
    if (mode === 'run') requireThat(startAt > Date.now(), 'Start passed during host preflight');
    logEvent('MAIN300_HOST_READY', { mode, rooms: plan.rooms.map(r => r.roomId), readyAtMs: Date.now() });
}

function pollType(room, round) {
    if (round === 1) return room.firstPollType;
    return room.firstPollType === 'GENERAL' ? 'UNDERSTANDING' : 'GENERAL';
}
function createRound(rooms, round, token, records) {
    const dueAtMs = startAt + (round === 1 ? 15000 : 40000);
    const requests = rooms.map(room => {
        const type = pollType(room, round);
        const body = { type, question: marker(room) + (type === 'GENERAL' ? '일반 투표' : '이해도 체크'), durationSeconds: 15 };
        if (type === 'GENERAL') body.options = ['선택 1', '선택 2', '선택 3'];
        return { method: 'POST', url: roomBase(room) + '/polls', body: JSON.stringify(body), params: params('host_create_poll', token) };
    });
    waitUntil(dueAtMs);
    const sentAtMs = Date.now();
    requireThat(sentAtMs < startAt + (round === 1 ? 25000 : 45000), 'Missed scheduled poll window');
    // Creation is non-idempotent. Preserve partial results and do not resend a failed/uncertain POST.
    const responses = http.batch(requests);
    let complete = true;
    for (let i = 0; i < rooms.length; i++) {
        const room = rooms[i], type = pollType(room, round), response = responses[i];
        const record = { roomId: room.roomId, runId: room.runId, type, round, pollId: null, dueAtMs, sentAtMs,
            createStatus: response?.status ?? 0, created: false, verified: false };
        try {
            const poll = data(response, 201, 'Poll creation');
            requireThat(poll.roomId === room.roomId && poll.type === type && poll.status === 'OPEN' &&
                Number.isSafeInteger(poll.pollId) && poll.pollId > 0 && poll.durationSeconds === 15 &&
                Array.isArray(poll.options) && poll.options.length === 3, 'Invalid created poll');
            record.optionIds = poll.options.map(o => o.optionId);
            requireThat(record.optionIds.every(id => Number.isSafeInteger(id) && id > 0) &&
                new Set(record.optionIds).size === 3 && !records.some(r => r.pollId === poll.pollId), 'Invalid or repeated poll ID/options');
            record.pollId = poll.pollId;
            record.created = true;
        } catch { complete = false; }
        records.push(record);
        logEvent('MAIN300_HOST_POLL', { phase: 'create', ...record });
    }
    return complete;
}

function verifyResults(records) {
    const created = records.filter(r => r.created);
    if (!created.length) return;
    waitUntil(Math.max(startAt + 60000, ...created.map(r => r.sentAtMs + 16000)));
    const responses = http.batch(created.map(r => ({ method: 'GET', url: roomBase(r) + '/polls/' + r.pollId + '/results',
        params: params('host_closed_results') })));
    for (let i = 0; i < created.length; i++) {
        const r = created[i], response = responses[i];
        r.resultStatus = response?.status ?? 0;
        try {
            const result = data(response, 200, 'Poll results');
            requireThat(result.pollId === r.pollId && result.type === r.type && Array.isArray(result.options),
                'Invalid aggregate response');
            r.status = result.status;
            r.totalParticipants = result.totalParticipants;
            r.respondedParticipants = result.respondedParticipants;
            r.unrespondedParticipants = result.unrespondedParticipants;
            const counts = new Map(result.options.map(o => [o.optionId, o.count]));
            r.optionCounts = r.optionIds.map(id => counts.get(id) ?? null);
            // combined.js chooses options[(VU - 1) % 3] for 50 VUs.
            r.verified = result.status === 'CLOSED' && r.totalParticipants === 50 &&
                r.respondedParticipants === 50 && r.unrespondedParticipants === 0 &&
                result.options.length === 3 && r.optionCounts.every((n, j) => n === [17, 17, 16][j]);
        } catch { r.verified = false; }
        logEvent('MAIN300_HOST_POLL', { phase: 'results', ...r });
    }
}

export default function () {
    const records = [];
    let sessionActive = false, sessionToken, passed = false, failure = null;
    try {
        const plan = readPlan();
        const email = __ENV.QA_HOST_EMAIL;
        const login = data(http.post(api + '/auth/login', JSON.stringify({ email, password: __ENV.QA_HOST_PASSWORD }),
            params('host_login', csrf())), 200, 'Host login');
        requireThat(login.authenticated === true && String(login.email).toLowerCase() === email.toLowerCase(),
            'Unexpected host login identity');
        sessionActive = true;
        sessionToken = csrf();  // Login rotates the session; the default VU cookie jar receives the new cookies.
        preflight(plan);
        if (mode === 'run') {
            if (createRound(plan.rooms, 1, sessionToken, records)) createRound(plan.rooms, 2, sessionToken, records);
            verifyResults(records);
            requireThat(records.length === 12 && records.every(r => r.verified), 'Poll creation or aggregate checks failed');
        }
        passed = true;
    } catch (e) {
        failure = e instanceof HostError ? e.message : 'Unexpected host runner failure';
    } finally {
        if (sessionActive) {
            try {
                const logout = http.post(api + '/auth/logout', null, params('host_logout', sessionToken || csrf()));
                if (logout.status !== 204) throw new HostError('Logout failed');
            } catch { passed = false; failure = failure || 'Host session cleanup failed'; }
        }
    }
    logEvent('MAIN300_HOST_RESULT', { mode, startAtMs: mode === 'run' ? startAt : null,
        passed, failure, created: records.filter(r => r.created).length, verified: records.filter(r => r.verified).length, polls: records });
    check(passed, { 'host phase completed': value => value });
}
