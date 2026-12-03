// Headed Naver login and host-only actions on six existing QA rooms. Browser cookies stay in Chromium.
// HOST_MODE=preflight (default) verifies the historical owner's room, then signs out.
// run: HOST_PLAN_FILE {titlePrefix,rooms:[{roomId,title,runId,firstPollType}, ...]}, plus START_AT_MS
// or a private loopback QA_CONTROL_URL returning {state:"wait"|"run"|"stop",startAtMs}.
import { browser } from 'k6/browser';
import http from 'k6/http';
import { check } from 'k6';

const origin = 'https://' + 'www.re-act.site';
const anchor = { roomId: 34, title: '[운영 QA 12/02] 채팅·투표 300명 점검 1번 방', status: 'ENDED' };
const minute = 60000;
const mode = __ENV.HOST_MODE || 'preflight';
const planText = __ENV.HOST_PLAN_FILE ? open(__ENV.HOST_PLAN_FILE) : '';
const controlUrl = __ENV.QA_CONTROL_URL || '';
export const options = {
    scenarios: { host: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '65m',
        options: { browser: { type: 'chromium' } } } },
    systemTags: ['status', 'method', 'name', 'scenario', 'expected_response', 'error_code'],
    thresholds: { checks: ['rate==1'] },
};

class HostError extends Error {}
function requireThat(condition, message) {
    if (!condition) throw new HostError(message);
}
function emit(name, data) { console.log(name + ' ' + JSON.stringify(data)); }
function delay(ms) { return new Promise(resolve => setTimeout(resolve, Math.max(0, ms))); }

function planForRun() {
    let plan;
    try { plan = JSON.parse(planText); } catch { throw new HostError('Invalid HOST_PLAN_FILE'); }
    requireThat(typeof plan?.titlePrefix === 'string' && plan.titlePrefix.trim().length > 0 &&
        Array.isArray(plan.rooms) && plan.rooms.length === 6, 'Expected six existing QA rooms and a title prefix');
    const ids = new Set(), runs = new Set();
    const rooms = plan.rooms.map(room => {
        requireThat(Number.isSafeInteger(room?.roomId) && room.roomId > 0 && room.roomId !== anchor.roomId &&
            typeof room.title === 'string' && room.title.startsWith(plan.titlePrefix) &&
            typeof room.runId === 'string' && /^[A-Za-z0-9]{1,10}$/.test(room.runId) &&
            ['GENERAL', 'UNDERSTANDING'].includes(room.firstPollType), 'Invalid existing-room plan');
        ids.add(room.roomId);
        runs.add(room.runId);
        return { roomId: room.roomId, title: room.title, runId: room.runId, firstPollType: room.firstPollType };
    });
    requireThat(ids.size === 6 && runs.size === 6 && rooms.filter(r => r.firstPollType === 'GENERAL').length === 3,
        'Expected a 3:3 split across six distinct room and run IDs');
    if (controlUrl) {
        const endpoint = /^http:\/\/127\.0\.0\.1:(\d{1,5})\/[A-Za-z0-9_-]{16,160}$/.exec(controlUrl);
        requireThat(endpoint && Number(endpoint[1]) >= 1 && Number(endpoint[1]) <= 65535 && !__ENV.START_AT_MS,
            'Expected one private loopback scheduling endpoint or START_AT_MS');
    } else {
        requireThat(Number.isSafeInteger(Number(__ENV.START_AT_MS)) && Number(__ENV.START_AT_MS) > 0,
            'START_AT_MS or a private loopback schedule is required');
    }
    return rooms;
}

function localSchedule() {
    const result = http.get(controlUrl, { jar: new http.CookieJar(), redirects: 0, timeout: '3s',
        tags: { name: 'local_host_schedule' } });
    requireThat(result.status === 200, 'Local host scheduler unavailable');
    let state;
    try { state = result.json(); } catch { /* handled below */ }
    requireThat(state && ['wait', 'run', 'stop', 'done'].includes(state.state), 'Invalid local host schedule');
    requireThat(state.state !== 'stop', 'Host schedule stopped');
    return state;
}

async function scheduledStart() {
    const deadline = Date.now() + 30 * minute;
    do {
        const schedule = controlUrl ? localSchedule() : { state: 'run', startAtMs: Number(__ENV.START_AT_MS) };
        if (schedule.state === 'run') {
            requireThat(Number.isSafeInteger(schedule.startAtMs) && schedule.startAtMs > Date.now() &&
                schedule.startAtMs <= deadline, 'Expected a future start within the scheduling window');
            return schedule.startAtMs;
        }
        requireThat(schedule.state === 'wait', 'No pending host run');
        await delay(1000);
    } while (Date.now() < deadline);
    throw new HostError('Host schedule timed out');
}

async function waitUntil(at, checkControl) {
    while (Date.now() < at) {
        if (controlUrl && checkControl) localSchedule();
        await delay(Math.min(at - Date.now(), controlUrl && checkControl ? 1000 : 60000));
    }
}

// No cookie API, password input, page HTML, OAuth callback URL, or auth response leaves Chromium.
function readLoginState(host) {
    if (location.origin !== host) return 'pending';
    const path = location.pathname;
    if (path === '/host/rooms' || path.startsWith('/host/rooms/')) return 'signed-in';
    if (path === '/social-signup') return 'signup';
    if (path === '/login') return 'login';
    return 'pending';
}

async function verifyLogin(page) {
    const deadline = Date.now() + 30 * minute;
    await page.goto(origin + '/api/v1/auth/social/naver/start?returnTo=%2Fhost%2Frooms',
        { waitUntil: 'domcontentloaded', timeout: 30000 });
    emit('MAIN300_BROWSER_LOGIN', { provider: 'naver', waitingForUser: true });
    let consecutiveErrors = 0;
    while (Date.now() < deadline) {
        let state = 'pending';
        try {
            state = await page.evaluate(readLoginState, origin);
            consecutiveErrors = 0;
        } catch {
            // Navigation can briefly destroy the current evaluation context.
            consecutiveErrors++;
            requireThat(consecutiveErrors < 12, 'Could not read browser sign-in state after repeated attempts');
        }
        if (state === 'signed-in') return;
        requireThat(state !== 'signup', 'Naver account requires sign-up and is not the existing QA host');
        requireThat(state !== 'login', 'Returned to application login before host sign-in completed');
        await delay(750);
    }
    throw new HostError('Timed out awaiting sign-in');
}

// The browser parses the owner-only response locally, including potentially sensitive invitation metadata.
// Keep only the expected identity, room ID, state and title match as booleans.
async function verifyRoom(page, room) {
    return page.evaluate(async ({ host, room }) => {
        if (location.origin !== host) return { status: 0, matches: false };
        const response = await fetch('/api/v1/rooms/' + room.roomId, {
            mode: 'same-origin', credentials: 'same-origin', redirect: 'error', cache: 'no-store', signal: AbortSignal.timeout(8000),
        });
        if (response.status !== 200) return { status: response.status, matches: false };
        const { data } = await response.json();
        return { status: 200, matches: data?.roomId === room.roomId && data.status === room.status && data.title === room.title };
    }, { host: origin, room });
}

async function verifyPlan(page, rooms, requireLive) {
    const valid = await page.evaluate(async ({ origin, rooms, requireLive }) => {
        if (location.origin !== origin) return false;
        const opts = { mode: 'same-origin', credentials: 'same-origin', cache: 'no-store', redirect: 'error', signal: AbortSignal.timeout(8000) };
        const matched = await Promise.all(rooms.map(async room => {
            const path = '/api/v1/rooms/' + room.roomId;
            const detail = await fetch(path, opts);
            if (!detail.ok) return false;
            const { data } = await detail.json();
            if (!data || data.roomId !== room.roomId || data.title !== room.title) return false;
            if (!requireLive) return data.status === 'READY' || data.status === 'LIVE';
            if (data.status !== 'LIVE') return false;
            const previous = await fetch(path + '/polls', opts);
            if (!previous.ok) return false;
            const polls = (await previous.json()).data?.polls;
            return Array.isArray(polls) && polls.every(p => p.roomId === room.roomId && p.status === 'CLOSED' &&
                typeof p.question === 'string' && !p.question.startsWith('[QA ' + room.runId + '] '));
        }));
        return matched.every(Boolean);
    }, { origin, rooms, requireLive });
    requireThat(valid, requireLive ? 'One or more existing rooms failed ownership, title, LIVE state or unused run validation' :
        'One or more existing rooms failed ownership, exact title or READY/LIVE state validation');
}

// The CSRF token and full server responses are kept inside this evaluate call.
async function openRound(page, rooms, round) {
    const result = await page.evaluate(async ({ origin, rooms, round }) => {
        if (location.origin !== origin) return [];
        const opts = { mode: 'same-origin', credentials: 'same-origin', redirect: 'error', cache: 'no-store' };
        const issued = await fetch('/api/v1/auth/csrf', { ...opts, signal: AbortSignal.timeout(5000) });
        if (!issued.ok) return [];
        const token = (await issued.json()).data;
        if (token?.headerName !== 'X-CSRF-TOKEN' || !token.token) return [];
        return Promise.all(rooms.map(async room => {
            const type = round === 1 ? room.firstPollType : room.firstPollType === 'GENERAL' ? 'UNDERSTANDING' : 'GENERAL';
            const question = '[QA ' + room.runId + '] ' + (type === 'GENERAL' ? '일반 투표' : '이해도 체크');
            const body = { type, question, durationSeconds: 15 };
            if (type === 'GENERAL') body.options = ['선택 1', '선택 2', '선택 3'];
            const rec = { roomId: room.roomId, runId: room.runId, type, round, sentAtMs: Date.now(),
                createStatus: 0, pollId: null, created: false, verified: false };
            try {
                const response = await fetch('/api/v1/rooms/' + room.roomId + '/polls', {
                    ...opts, method: 'POST', signal: AbortSignal.timeout(8000),
                    headers: { 'Content-Type': 'application/json', [token.headerName]: token.token },
                    body: JSON.stringify(body),
                });
                rec.createStatus = response.status;
                if (response.status !== 201) return rec;
                const p = (await response.json()).data;
                if (p?.roomId !== room.roomId || p.type !== type || p.question !== question || p.status !== 'OPEN' ||
                    p.durationSeconds !== 15 || !Number.isSafeInteger(p.pollId) || p.pollId < 1 ||
                    !Array.isArray(p.options) || p.options.length !== 3) return rec;
                const ids = p.options.map(option => option.optionId);
                if (!ids.every(id => Number.isSafeInteger(id) && id > 0) || new Set(ids).size !== 3) return rec;
                rec.pollId = p.pollId;
                rec.optionIds = ids;
                rec.created = true;
            } catch { /* ambiguous POST is recorded and never resent */ }
            return rec;
        }));
    }, { origin, rooms, round });
    requireThat(result.length === rooms.length, 'Unable to open scheduled round');
    return result;
}

async function verifyResults(page, polls) {
    return page.evaluate(async ({ origin, polls }) => {
        if (location.origin !== origin) return [];
        const opts = { mode: 'same-origin', credentials: 'same-origin', redirect: 'error', cache: 'no-store' };
        return Promise.all(polls.map(async rec => {
            if (!rec.created) return rec;
            try {
                const response = await fetch('/api/v1/rooms/' + rec.roomId + '/polls/' + rec.pollId + '/results',
                    { ...opts, signal: AbortSignal.timeout(8000) });
                rec.resultStatus = response.status;
                if (!response.ok) return rec;
                const p = (await response.json()).data;
                if (p?.pollId !== rec.pollId || p.type !== rec.type || !Array.isArray(p.options)) return rec;
                rec.status = p.status;
                rec.totalParticipants = p.totalParticipants;
                rec.respondedParticipants = p.respondedParticipants;
                rec.unrespondedParticipants = p.unrespondedParticipants;
                const counts = new Map(p.options.map(o => [o.optionId, o.count]));
                rec.optionCounts = rec.optionIds.map(id => counts.get(id) ?? null);
                rec.verified = p.status === 'CLOSED' && rec.totalParticipants === 50 &&
                    rec.respondedParticipants === 50 && rec.unrespondedParticipants === 0 && p.options.length === 3 &&
                    rec.optionCounts.every((n, i) => n === [17, 17, 16][i]);
            } catch { rec.verified = false; }
            return rec;
        }));
    }, { origin, polls });
}

async function logout(page) {
    return page.evaluate(async host => {
        if (location.origin !== host) return false;
        const opts = { mode: 'same-origin', credentials: 'same-origin', redirect: 'error', cache: 'no-store', signal: AbortSignal.timeout(8000) };
        const issued = await fetch('/api/v1/auth/csrf', opts);
        if (!issued.ok) return false;
        const token = (await issued.json()).data;
        if (token?.headerName !== 'X-CSRF-TOKEN' || !token.token) return false;
        return (await fetch('/api/v1/auth/logout', { ...opts, method: 'POST',
            headers: { [token.headerName]: token.token } })).status === 204;
    }, origin);
}

export default async function () {
    let context, page, signedIn = false, passed = false, failure = null;
    let startAtMs = null, polls = [];
    try {
        requireThat(__ENV.K6_BROWSER_HEADLESS === 'false', 'A visible browser is required');
        requireThat(mode === 'preflight' || mode === 'run', 'Unsupported host mode');
        const rooms = mode === 'run' ? planForRun() : [];
        context = await browser.newContext();
        page = await context.newPage();
        await verifyLogin(page);
        signedIn = true;
        const proof = await verifyRoom(page, anchor);
        emit('MAIN300_BROWSER_OWNER', { roomId: anchor.roomId, status: proof.status, matches: proof.matches });
        requireThat(proof.matches, 'Historical QA room owner/title/state mismatch');
        if (mode === 'run') {
            await verifyPlan(page, rooms, false);
            startAtMs = await scheduledStart();
            await verifyPlan(page, rooms, true);
            emit('MAIN300_HOST_READY', { mode, rooms: rooms.map(r => r.roomId), readyAtMs: Date.now(), startAtMs });
            for (const round of [1, 2]) {
                const due = startAtMs + (round === 1 ? 15000 : 40000);
                await waitUntil(due, true);
                if (controlUrl) requireThat(localSchedule().state === 'run', 'Host run is no longer active');
                requireThat(Date.now() < due + (round === 1 ? 10000 : 5000), 'Missed scheduled round');
                const batch = await openRound(page, rooms, round);
                for (const rec of batch) emit('MAIN300_HOST_POLL', { phase: 'create', ...rec });
                polls.push(...batch);
                if (batch.some(rec => !rec.created)) break;
            }
            await waitUntil(Math.max(startAtMs + 60000, ...polls.map(p => p.sentAtMs + 16000)), false);
            polls = await verifyResults(page, polls);
            for (const rec of polls) emit('MAIN300_HOST_POLL', { phase: 'results', ...rec });
            requireThat(polls.length === 12 && new Set(polls.map(p => p.pollId)).size === 12 &&
                polls.every(rec => rec.verified), 'Poll creation or 50-person aggregate checks failed');
        }
        passed = true;
    } catch (e) {
        failure = e instanceof HostError ? e.message : 'Browser host operation failed';
    } finally {
        if (signedIn) {
            try { if (!await logout(page)) throw new Error(); }
            catch { passed = false; failure = failure || 'Session cleanup failed'; }
        }
        try { if (context) await context.close(); }
        catch { passed = false; failure = failure || 'Could not close the QA browser'; }
    }
    emit('MAIN300_HOST_RESULT', { mode, startAtMs, passed, failure, created: polls.filter(p => p.created).length,
        verified: polls.filter(p => p.verified).length, polls });
    check(passed, { 'host phase completed': value => value });
}
