import http from 'k6/http';
import { check, sleep } from 'k6';
import { SharedArray } from 'k6/data';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

if (!__ENV.BASE_URL) throw new Error('Set BASE_URL to the prepared backend API root.');
const api = __ENV.BASE_URL.replace(/\/$/, '');
const fixture = new SharedArray('STT reconnect fixture', () => {
    if (!__ENV.STT_FIXTURE) throw new Error('Set STT_FIXTURE to the prepared room fixture.');
    const { rooms, backlog, offlineSeconds } = JSON.parse(open(__ENV.STT_FIXTURE));
    if (!Array.isArray(rooms) || !rooms.length || !Number.isInteger(backlog) || backlog < 1 ||
        !Number.isFinite(offlineSeconds) || offlineSeconds <= 0) throw new Error('Invalid STT fixture dimensions.');
    for (const room of rooms) {
        if (!Number.isSafeInteger(room.roomId) || !Number.isSafeInteger(room.sessionId) ||
            !room.startKey || !Number.isFinite(Date.parse(room.serverTime)) || !Number.isFinite(room.clockOffsetMs) ||
            !room.email || !room.csrf?.headerName || !room.csrf.token || !Object.keys(room.cookies || {}).length) {
            throw new Error('STT fixture contains an incomplete recording session.');
        }
    }
    if (new Set(rooms.map(room => room.roomId)).size !== rooms.length) throw new Error('Duplicate fixture room.');
    return [{ backlog, offlineSeconds }, ...rooms];
});
const { backlog, offlineSeconds } = fixture[0];
const roomCount = fixture.length - 1;
const offlineMs = Math.round(offlineSeconds * 1000);
const batchSize = Number(__ENV.STT_BATCH_SIZE || 1);
if (![1, 5].includes(batchSize)) throw new Error('STT_BATCH_SIZE must be 1 or 5.');
const diagnostics = __ENV.STT_DIAGNOSTICS === 'true';
const requestTiming = __ENV.STT_REQUEST_TIMING === 'true';
if (requestTiming && !diagnostics) throw new Error('STT_REQUEST_TIMING requires STT_DIAGNOSTICS.');
const liveSaveTime = new Trend('stt_live_save_ms', true);
const saveTime = new Trend(batchSize === 1 ? 'stt_segment_save_ms' : 'stt_batch_save_ms', true);
const drainTime = new Trend('stt_backlog_drain_ms', true);
const reconnectOffset = new Trend('stt_reconnect_offset_ms', true);
const created = new Counter('stt_segments_created');
const writes = new Counter('stt_backlog_write_requests');
const replays = new Counter('stt_backlog_replays');
const drained = new Counter('stt_rooms_drained');
const endVerified = new Counter('stt_end_race_verified');
const conflict = http.expectedStatuses(409);
const raceSuccess = batchSize === 1 ? 201 : 200;
const savedOrConflict = http.expectedStatuses(raceSuccess, 409);

export const options = {
    setupTimeout: (roomCount * 10 + 30) + 's',
    scenarios: {
        stt_reconnect: {
            executor: 'per-vu-iterations', vus: roomCount, iterations: 1,
            maxDuration: Math.ceil(offlineSeconds + (backlog + 4) * 10 + 30) + 's',
        },
    },
    summaryTrendStats: ['min', 'med', 'p(95)', 'p(99)', 'max'],
    thresholds: {
        checks: ['rate==1'], http_req_failed: ['rate==0'],
        stt_segments_created: ['count==' + roomCount * (backlog + 1)],
        stt_backlog_write_requests: ['count==' + roomCount * Math.ceil(backlog / batchSize)],
        stt_backlog_replays: ['count==' + roomCount],
        stt_rooms_drained: ['count==' + roomCount],
        stt_end_race_verified: ['count==1'],
    },
};

function assert(ok, name) {
    if (!check(Boolean(ok), { [name]: value => value })) throw new Error(name);
}

function client(room) {
    const jar = new http.CookieJar();
    for (const [name, value] of Object.entries(room.cookies)) jar.set(api, name, value, { path: '/' });
    const headers = { 'Content-Type': 'application/json', [room.csrf.headerName]: room.csrf.token };
    const roomUrl = api + '/rooms/' + room.roomId;
    const sessions = roomUrl + '/stt/sessions';
    return {
        roomUrl, sessions, session: sessions + '/' + room.sessionId,
        params: name => ({ jar, headers, timeout: '10s', tags: { name } }),
    };
}

function segment(room, key, start, end) {
    return { startKey: room.startKey, segmentKey: key, transcript: 'room ' + room.roomId + ' / ' + key,
        segmentStartAt: new Date(start).toISOString(), segmentEndAt: new Date(end).toISOString() };
}

function baseline(room) {
    return segment(room, 'live-1', room.serverTime, room.serverTime);
}

function checkRow(row, room, body, original) {
    assert(row && Number.isSafeInteger(row.segmentId) && row.segmentId > 0 &&
        Number.isFinite(Date.parse(row.receivedAt)) &&
        (!original || (row.segmentId === original.segmentId && Date.parse(row.receivedAt) === Date.parse(original.receivedAt))) &&
        row.sttSessionId === room.sessionId && row.segmentKey === body.segmentKey && row.transcript === body.transcript &&
        Date.parse(row.segmentStartAt) === Date.parse(body.segmentStartAt) &&
        Date.parse(row.segmentEndAt) === Date.parse(body.segmentEndAt), 'segment acknowledgement matches original');
    return row;
}

function ack(response, status, room, body, original) {
    return checkRow(response.status === status && response.json('data'), room, body, original);
}

function writeRequest(c, room, bodies, params, useBatch) {
    if (!useBatch) return ['POST', c.session + '/segments', JSON.stringify(bodies[0]), params];
    const segments = bodies.map(({ segmentKey, transcript, segmentStartAt, segmentEndAt }) =>
        ({ segmentKey, transcript, segmentStartAt, segmentEndAt }));
    return ['POST', c.session + '/segments/batch', JSON.stringify({ startKey: room.startKey, segments }), params];
}

function ackWrite(response, room, bodies, useBatch, originals) {
    if (!useBatch) return [ack(response, originals ? 200 : 201, room, bodies[0], originals?.[0])];
    const rows = response.status === 200 && response.json('data.segments');
    assert(Array.isArray(rows) && rows.length === bodies.length, 'batch acknowledges every submitted item');
    return bodies.map((body, index) => checkRow(rows[index], room, body, originals?.[index]));
}

const timingNames = ['server', 'preMvc', 'preMvcJdbc', 'acquire', 'sql', 'commit', 'jdbcOther', 'roomLock', 'segmentLookup'];

function parseServerTiming(header) {
    const values = {};
    for (const metric of (header || '').split(',')) {
        const match = /^\s*(\w+);\s*dur=(\d+(?:\.\d+)?(?:[Ee][+-]?\d+)?)\s*$/.exec(metric);
        if (match && timingNames.includes(match[1])) {
            if (values[match[1]] !== undefined) throw new Error('Duplicate server timing metric');
            values[match[1]] = Number(match[2]);
        }
    }
    if (!timingNames.every(name => Number.isFinite(values[name]))) throw new Error('Incomplete server timing metrics');
    return values;
}

function reconnectRequest(timeline, phase, firstSegment, request) {
    if (!timeline) return http.request(...request);
    const startMs = Date.now();
    const response = http.request(...request);
    const endMs = Date.now();
    const timings = response.timings;
    const acquireNanos = response.headers['X-Load-Stt-Acquire-Nanos'];
    timeline.push({
        phase, firstSegment, startMs, endMs, status: response.status,
        poolAcquireMs: acquireNanos != null && /^\d+$/.test(acquireNanos) ? Number(acquireNanos) / 1e6 : null,
        blockedMs: timings.blocked, connectingMs: timings.connecting, tlsMs: timings.tls_handshaking,
        sendingMs: timings.sending, waitingMs: timings.waiting, receivingMs: timings.receiving,
        durationMs: timings.duration,
        ...(requestTiming ? {
            servletStartMs: Number(response.headers['X-Load-Servlet-Start-Ms']),
            serverTimingHeader: response.headers['Server-Timing'],
        } : {}),
    });
    return response;
}

export function setup() {
    let firstBaseline;
    for (let index = 1; index < fixture.length; index++) {
        const room = fixture[index];
        const c = client(room);
        const live = baseline(room);
        const response = http.post(c.session + '/segments', JSON.stringify(live), c.params('stt_live_write'));
        liveSaveTime.add(response.timings.duration);
        const row = ack(response, 201, room, live);
        if (index === 1) firstBaseline = row;
        created.add(1);
    }
    // Give both variants the same untimed replay of both write paths on a fresh server.
    if (__ENV.STT_COMPARE === 'true') {
        const room = fixture[1];
        const c = client(room);
        const body = [baseline(room)];
        for (const useBatch of [false, true]) {
            const request = writeRequest(c, room, body, c.params('stt_warmup_replay'), useBatch);
            ackWrite(http.request(...request), room, body, useBatch, [firstBaseline]);
        }
    }
    if (__ENV.STT_WARM_PROFILE === 'true') {
        const room = fixture[1];
        const me = http.get(api + '/auth/me', client(room).params('stt_warmup_host'));
        assert(me.status === 200 && me.json('data.email') === room.email, 'profile warmup verified');
    }
    return firstBaseline;
}

export default function () {
    const room = fixture[exec.scenario.iterationInTest + 1];
    const c = client(room);

    // Keep the original capture times while every host waits for the same reconnect instant.
    const anchor = Math.max(Date.parse(room.serverTime), exec.scenario.startTime + Math.round(room.clockOffsetMs));
    const queue = Array.from({ length: backlog }, (_, i) => segment(room, 'backlog-' + (i + 1),
        anchor + Math.floor(i * offlineMs / backlog), anchor + Math.floor((i + 1) * offlineMs / backlog)));
    const resumeAt = exec.scenario.startTime + offlineMs;
    const timeline = diagnostics ? [] : null;
    sleep(Math.max(0, resumeAt - Date.now()) / 1000);
    const begin = Date.now();
    reconnectOffset.add(begin - resumeAt);
    const me = reconnectRequest(timeline, 'auth', 0,
        ['GET', api + '/auth/me', null, c.params('stt_verify_host')]);
    assert(me.status === 200 && me.json('data.email') === room.email, 'reconnected host identity matches');
    for (let i = 0; i < queue.length; i += batchSize) {
        const bodies = queue.slice(i, i + batchSize);
        const useBatch = bodies.length > 1;
        const request = writeRequest(c, room, bodies, c.params('stt_backlog_write'), useBatch);
        writes.add(1);
        const response = reconnectRequest(timeline, 'write', i + 1, request);
        saveTime.add(response.timings.duration);
        const rows = ackWrite(response, room, bodies, useBatch);
        created.add(bodies.length);
        if (i === 0) {
            // Simulate losing the first whole HTTP acknowledgement, including all five rows in B.
            const replay = writeRequest(c, room, bodies, c.params('stt_backlog_replay'), useBatch);
            replays.add(1);
            ackWrite(reconnectRequest(timeline, 'replay', i + 1, replay), room, bodies, useBatch, rows);
        }
    }
    const endMs = Date.now();
    const duration = endMs - begin;
    if (requestTiming) {
        // Parse after stopping the drain clock; retain only the allowlisted numeric fields.
        for (const request of timeline) {
            if (!Number.isSafeInteger(request.servletStartMs) || request.servletStartMs <= 0) {
                throw new Error('Missing servlet start timestamp');
            }
            request.serverTiming = parseServerTiming(request.serverTimingHeader);
            delete request.serverTimingHeader;
        }
    }
    drainTime.add(duration);
    drained.add(1);
    // Emit only synthetic room IDs, intended capture times and durations, after stopping the clock.
    console.log('stt-room-drained ' + room.roomId + ' ' + anchor + ' ' + duration);
    if (timeline) {
        console.log('stt-room-http ' + JSON.stringify({
            roomId: room.roomId, resumeAtMs: resumeAt, beginMs: begin, endMs, requests: timeline,
        }));
    }
}

function records(c, room) {
    const response = http.get(c.roomUrl + '/stt/segments', c.params('stt_records'));
    const data = response.status === 200 && response.json('data');
    assert(data && data.roomId === room.roomId && Array.isArray(data.segments) && Array.isArray(data.gaps),
        'room records are readable');
    return data;
}

export function teardown(firstBaseline) {
    const room = fixture[1];
    const c = client(room);
    const live = baseline(room);

    // After timing the normal flush, race a final write against room closure in just this room.
    const probe = http.post(c.sessions + '/lookup', JSON.stringify({ startKey: room.startKey }), c.params('stt_session_probe'));
    assert(probe.status === 200 && probe.json('data.sttSessionId') === room.sessionId && probe.json('data.canRecord'),
        'existing recording session is active');
    const gapBody = { startKey: room.startKey, eventKey: 'end-gap', reason: 'ERROR', startedAt: probe.json('data.serverTime') };
    const openGap = http.post(c.session + '/gaps', JSON.stringify(gapBody), c.params('stt_recognition_gap'));
    const gap = openGap.status === 201 && openGap.json('data');
    assert(gap && gap.sttSessionId === room.sessionId && gap.eventKey === gapBody.eventKey && gap.reason === 'ERROR' &&
        gap.endedAt === null && Date.parse(gap.startedAt) === Math.floor(Date.parse(gapBody.startedAt) / 1000) * 1000,
        'recognition gap is open');
    const race = Array.from({ length: batchSize }, (_, i) =>
        segment(room, i === 0 ? 'end-race' : 'end-race-' + (i + 1), gap.startedAt, gap.startedAt));
    const useBatch = batchSize > 1;
    const url = c.session + '/segments';
    const [write, end] = http.batch([
        writeRequest(c, room, race, { ...c.params('stt_end_race_write'), responseCallback: savedOrConflict }, useBatch),
        ['POST', c.roomUrl + '/end', null, c.params('stt_room_end')],
    ]);
    assert(end.status === 200 && end.json('data.status') === 'ENDED' && end.json('data.roomId') === room.roomId,
        'room ended during race');
    const accepted = write.status === raceSuccess;
    const acceptedRows = accepted ? ackWrite(write, room, race, useBatch) : [];
    if (accepted && useBatch) {
        const replay = writeRequest(c, room, race, c.params('stt_batch_replay_after_end'), useBatch);
        ackWrite(http.request(...replay), room, race, useBatch, acceptedRows);
    }
    if (!accepted) assert(write.status === 409 && write.json('code') === 'CONFLICT', 'racing write refused after closure');

    ack(http.post(url, JSON.stringify(live), c.params('stt_replay_after_end')), 200, room, live, firstBaseline);
    const late = segment(room, 'after-end', gap.startedAt, gap.startedAt);
    const lateRequest = writeRequest(c, room, useBatch ? [live, late] : [late],
        { ...c.params('stt_write_after_end'), responseCallback: conflict }, useBatch);
    const rejected = http.request(...lateRequest);
    assert(rejected.status === 409 && rejected.json('code') === 'CONFLICT', 'new write after end is rejected');
    const after = records(c, room);
    const raceRows = after.segments.filter(row =>
        row.sessionId === room.sessionId && race.some(body => body.transcript === row.transcript));
    assert(raceRows.length === acceptedRows.length && acceptedRows.every(saved =>
        raceRows.some(row => row.segmentId === saved.segmentId)), 'race stored the entire accepted unit or none');
    assert(!after.segments.some(row => row.transcript === late.transcript), 'rejected late segment is absent');
    const closed = after.gaps.find(row => row.gapId === gap.gapId);
    assert(closed && closed.sessionId === room.sessionId && closed.endedAt &&
        Date.parse(closed.endedAt) === Date.parse(end.json('data.endedAt')), 'room closure ends the recognition gap');
    endVerified.add(1);
}
