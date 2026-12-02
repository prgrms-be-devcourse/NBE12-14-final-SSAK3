import http from 'k6/http';
import ws from 'k6/ws';
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Rate } from 'k6/metrics';

// 강연 한 사이클을 방 ROOMS 개에서 동시에 재생하고 방마다 결과를 검증한다.
// 가입 → 방 생성·시작 → 청중 입장·WebSocket 구독 → 발언·채팅·투표·이해도 체크 → 강연 종료
// → 종료 뒤 채팅·투표 응답·발언 저장 거절 → 회고 보고서 생성 → 보고서 본문에 실제 기록이 그대로 있는지 확인한다.
const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:18640';
const WS_URL = BASE_URL.replace(/^http/, 'ws') + '/ws';
const ORIGIN = __ENV.ORIGIN || 'http://localhost:5173';
const ROOMS = Number(__ENV.ROOMS || 3);
const AUDIENCE = Number(__ENV.AUDIENCE || 10);
const REPORT_TIMEOUT_SEC = Number(__ENV.REPORT_TIMEOUT_SEC || 120);
const RUN_ID = __ENV.RUN_ID || String(Date.now()).slice(-7);
const PASSWORD = 'LectureE2E-Password-1!';

// 시나리오 시각(초). 마지막 발언은 종료보다 1초 넘게 앞서 저장한다.
const AT = {
    chatFirst: 12,
    generalOpen: 20, generalRespond: 22, generalClose: 30,
    understandingOpen: 32, understandingRespond: 34, understandingClose: 42,
    chatLast: 44,
    sttLast: 46,
    end: 56,
    lateChecks: 58,
    done: 66,
};

const joinOk = new Rate('e2e_join_ok');
const wsOk = new Rate('e2e_ws_connect_ok');
const lateChatRejected = new Counter('e2e_late_chat_rejected');
const latePollRejected = new Counter('e2e_late_poll_rejected');
const lateSttRejected = new Counter('e2e_late_stt_rejected');
const wsDropped = new Counter('e2e_ws_dropped');
const reportCompleted = new Counter('e2e_report_completed');

export const options = {
    scenarios: {
        host: { executor: 'per-vu-iterations', vus: ROOMS, iterations: 1, exec: 'host', maxDuration: '10m' },
        audience: { executor: 'per-vu-iterations', vus: ROOMS * AUDIENCE, iterations: 1, exec: 'audience', maxDuration: '10m' },
    },
    thresholds: {
        checks: ['rate==1'],
        e2e_join_ok: ['rate==1'],
        e2e_ws_connect_ok: ['rate==1'],
        e2e_ws_dropped: ['count==0'],
    },
};

function csrf(jar) {
    const response = http.get(`${BASE_URL}/api/v1/auth/csrf`, jar ? { jar } : {});
    if (response.status !== 200) throw new Error(`csrf ${response.status}`);
    return response.json('data');
}

function json(token, jar, extraHeaders = {}) {
    return {
        headers: { 'Content-Type': 'application/json', [token.headerName]: token.token, ...extraHeaders },
        ...(jar ? { jar } : {}),
        timeout: '60s',
    };
}

function sleepUntil(ms) {
    const seconds = (ms - Date.now()) / 1000;
    if (seconds > 0) sleep(seconds);
}

function stomp(command, headers, body = '') {
    const lines = Object.keys(headers).map((k) => `${k}:${headers[k]}`);
    return `${command}\n${lines.join('\n')}\n\n${body}\0`;
}

function parseFrame(raw) {
    const text = raw.replace(/^\n+/, '');
    const split = text.indexOf('\n\n');
    if (split < 0) return null;
    const [command, ...headerLines] = text.slice(0, split).split('\n');
    const headers = {};
    for (const line of headerLines) {
        const i = line.indexOf(':');
        if (i > 0) headers[line.slice(0, i)] = line.slice(i + 1);
    }
    return { command, headers, body: text.slice(split + 2).replace(/\0$/, '') };
}

function cookieHeader() {
    const cookies = http.cookieJar().cookiesForURL(BASE_URL + '/');
    return Object.keys(cookies).map((name) => `${name}=${cookies[name][0]}`).join('; ');
}

const tag = (room) => `r${room}`;
const chatText = (room, user, kind) => `${tag(room)}-u${user}-${kind}`;

export function setup() {
    const rooms = [];
    for (let i = 0; i < ROOMS; i++) {
        const jar = new http.CookieJar();
        const email = `e2e-${RUN_ID}-${i}@example.test`;
        let token = csrf(jar);
        let r = http.post(`${BASE_URL}/api/v1/auth/signup`,
            JSON.stringify({ email, password: PASSWORD, name: `E2E 강연자${i}`, verificationToken: `fixture-${email}`,
                termsVersion: '2026-12-02', privacyVersion: '2026-12-02' }), json(token, jar));
        if (r.status !== 201) throw new Error(`signup ${r.status} ${r.body}`);
        token = csrf(jar);
        r = http.post(`${BASE_URL}/api/v1/auth/login`, JSON.stringify({ email, password: PASSWORD }), json(token, jar));
        if (r.status !== 200) throw new Error(`login ${r.status} ${r.body}`);
        token = csrf(jar);
        r = http.post(`${BASE_URL}/api/v1/rooms`,
            JSON.stringify({ title: `E2E ${RUN_ID}-${i}`, description: 'k6 lecture e2e' }), json(token, jar));
        if (r.status !== 201) throw new Error(`room ${r.status} ${r.body}`);
        const room = r.json('data');
        token = csrf(jar);
        r = http.post(`${BASE_URL}/api/v1/rooms/${room.roomId}/start`, '{}', json(token, jar));
        if (r.status !== 200) throw new Error(`start ${r.status} ${r.body}`);
        rooms.push({ roomId: room.roomId, joinCode: room.joinCode, email });
    }
    return { rooms, startAt: Date.now() + 25000 };
}

// 강연자: 발언 기록, 투표·이해도 체크 운영, 강연 종료, 종료 뒤 거절 확인, 보고서 검증
export function host(data) {
    const ri = exec.scenario.iterationInTest;
    const room = data.rooms[ri];
    const at = (seconds) => data.startAt + seconds * 1000;
    const jar = new http.CookieJar();
    let token = csrf(jar);
    const login = http.post(`${BASE_URL}/api/v1/auth/login`, JSON.stringify({ email: room.email, password: PASSWORD }), json(token, jar));
    check(login, { [`방${ri} 강연자 로그인`]: (r) => r.status === 200 });
    const api = (path) => `${BASE_URL}/api/v1/rooms/${room.roomId}${path}`;
    const post = (path, body) => {
        token = csrf(jar);
        const res = http.post(api(path), JSON.stringify(body), json(token, jar));
        // 종료 뒤 거절(409)은 시나리오가 기대하는 응답이라 남기지 않는다.
        if (res.status >= 400 && res.status !== 409) console.error(`방 ${ri} POST ${path} -> ${res.status} ${String(res.body).slice(0, 200)}`);
        return res;
    };

    // 발언 기록
    sleepUntil(at(2));
    const startKey = crypto.randomUUID();
    const session = post('/stt/sessions', { startKey, recordingNoticeVersion: '2026-12-02' });
    check(session, { [`방${ri} STT 세션 시작`]: (r) => r.status === 201 });
    const sessionId = session.json('data.sttSessionId');
    const saveSegment = (text) => {
        const now = new Date().toISOString();
        return post(`/stt/sessions/${sessionId}/segments`, {
            startKey, segmentKey: crypto.randomUUID(), transcript: text, segmentStartAt: now, segmentEndAt: now,
        });
    };
    const firstSpeech = `${tag(ri)} 첫 발언입니다`;
    const lastSpeech = `${tag(ri)} 마지막 발언입니다`;
    sleepUntil(at(5));
    check(saveSegment(firstSpeech), { [`방${ri} 첫 발언 저장`]: (r) => r.status === 201 });

    // 일반 투표
    sleepUntil(at(AT.generalOpen));
    const general = post('/polls', { type: 'GENERAL', question: `${tag(ri)} 일반 투표`, options: ['가', '나'], durationSeconds: 30 });
    check(general, { [`방${ri} 일반 투표 생성`]: (r) => r.status === 201 });
    const generalId = general.json('data.pollId');
    sleepUntil(at(AT.generalClose));
    check(post(`/polls/${generalId}/close`, {}), { [`방${ri} 일반 투표 마감`]: (r) => r.status === 200 });

    // 이해도 체크
    sleepUntil(at(AT.understandingOpen));
    const understanding = post('/polls', { type: 'UNDERSTANDING', question: `${tag(ri)} 이해도 체크`, durationSeconds: 30 });
    check(understanding, { [`방${ri} 이해도 체크 생성`]: (r) => r.status === 201 });
    const understandingId = understanding.json('data.pollId');
    sleepUntil(at(AT.understandingClose));
    check(post(`/polls/${understandingId}/close`, {}), { [`방${ri} 이해도 체크 마감`]: (r) => r.status === 200 });

    // 마지막 발언은 종료 직전 1초 안을 피해 저장하고, 곧 강연을 종료한다.
    sleepUntil(at(AT.sttLast));
    check(saveSegment(lastSpeech), { [`방${ri} 마지막 발언 저장`]: (r) => r.status === 201 });
    sleepUntil(at(AT.end));
    const ended = post('/end', {});
    check(ended, { [`방${ri} 강연 종료`]: (r) => r.status === 200 && r.json('data.status') === 'ENDED' });

    // 종료 뒤 발언 저장은 거절된다.
    sleepUntil(at(AT.lateChecks));
    const late = saveSegment(`${tag(ri)} 종료 뒤 발언`);
    if (check(late, { [`방${ri} 종료 뒤 발언 저장 거절`]: (r) => r.status === 409 })) lateSttRejected.add(1);

    // 보고서가 만들어질 때까지 기다린다. 강연이 끝나면 자동으로 접수된다.
    const deadline = Date.now() + REPORT_TIMEOUT_SEC * 1000;
    let status = null;
    while (Date.now() < deadline) {
        const res = http.get(api('/reports/status'), { jar });
        status = res.status === 200 ? res.json('data.status') : `HTTP ${res.status}`;
        if (status === 'COMPLETED' || status === 'FAILED') break;
        sleep(2);
    }
    if (!check(status, { [`방${ri} 보고서 생성 완료`]: (s) => s === 'COMPLETED' })) {
        console.error(`방 ${ri}: 보고서 상태 ${status}`);
        return;
    }
    reportCompleted.add(1);

    const body = http.get(api('/reports'), { jar });
    check(body, { [`방${ri} 보고서 조회`]: (r) => r.status === 200 });
    const report = body.json('data');
    const windows = report.content.timeline;
    const collect = (field) => windows.flatMap((w) => w[field] || []);
    const segments = collect('sttSegments');
    const speechIds = new Set(segments.map((s) => s.segmentId));
    const speeches = segments.map((s) => s.transcript);
    const chats = collect('chatMessages').map((c) => c.text);
    const understandingChecks = collect('understandingChecks');
    const polls = collect('polls');

    check(report, {
        [`방${ri} 보고서가 이 방의 것`]: (r) => r.roomId === room.roomId,
        [`방${ri} 수업 요약에 이 방의 발언을 인용함`]: () => report.content.review?.summary.length > 0
            && report.content.review.summary.every((item) => item.segmentIds.length > 0 && item.segmentIds.every((id) => speechIds.has(id))),
        [`방${ri} 첫·마지막 발언이 보고서에 있음`]: () => speeches.includes(firstSpeech) && speeches.includes(lastSpeech),
        [`방${ri} 종료 뒤 발언은 보고서에 없음`]: () => !speeches.some((s) => s.includes('종료 뒤')),
        [`방${ri} 다른 방의 발언이 섞이지 않음`]: () => speeches.every((s) => s.startsWith(tag(ri) + ' ')),
        [`방${ri} 청중 채팅이 모두 보고서에 있음`]: () => chats.filter((t) => t.endsWith('-a')).length === AUDIENCE
            && chats.filter((t) => t.endsWith('-last')).length === AUDIENCE,
        [`방${ri} 종료 뒤 채팅은 보고서에 없음`]: () => !chats.some((t) => t.endsWith('-late')),
        [`방${ri} 다른 방의 채팅이 섞이지 않음`]: () => chats.every((t) => t.startsWith(tag(ri) + '-')),
        [`방${ri} 일반 투표 집계(전원 응답)`]: () => polls.some((p) => p.pollId === generalId && p.status === 'CLOSED'
            && p.totalParticipants === AUDIENCE && p.respondedParticipants === AUDIENCE),
        [`방${ri} 이해도 체크 집계(전원 응답)`]: () => understandingChecks.some((p) => p.pollId === understandingId
            && p.totalParticipants === AUDIENCE && p.respondedParticipants === AUDIENCE),
    });
}

// 청중: 입장 → 구독 → 채팅·투표 응답 → 종료 뒤 거절 확인
export function audience(data) {
    const idx = exec.scenario.iterationInTest;
    const ri = Math.floor(idx / AUDIENCE);
    const user = idx % AUDIENCE;
    const room = data.rooms[ri];
    const at = (seconds) => data.startAt + seconds * 1000;
    sleep(Math.random() * 8);

    const token = csrf(null);
    const joined = http.post(`${BASE_URL}/api/v1/public/rooms/${room.joinCode}/participants`,
        JSON.stringify({ nickname: `e2e-${ri}-${user}`, recordingNoticeVersion: '2026-12-02' }), json(token, null, { 'Idempotency-Key': crypto.randomUUID() }));
    const passed = check(joined, { '청중 입장': (r) => r.status === 201 });
    joinOk.add(passed);
    if (!passed) return;
    const participantId = joined.json('data.participantId');
    check(joined, { '올바른 강연방 입장': (r) => r.json('data.roomId') === room.roomId });

    const pending = {};      // attempt -> 종류
    let connected = false;
    let generalId = null;
    let generalOption = null;

    const openPoll = (type) => {
        const list = http.get(`${BASE_URL}/api/v1/rooms/${room.roomId}/polls?status=OPEN`);
        return list.status === 200 ? list.json('data.polls').find((p) => p.type === type) : null;
    };
    const respond = (pollId, optionId) => http.put(
        `${BASE_URL}/api/v1/rooms/${room.roomId}/polls/${pollId}/responses/me`, JSON.stringify({ optionId }), json(token));

    const res = ws.connect(WS_URL, { headers: { Cookie: cookieHeader(), Origin: ORIGIN } }, (socket) => {
        const sendChat = (kind) => {
            const attempt = crypto.randomUUID();
            pending[attempt] = kind;
            socket.send(stomp('SEND', {
                destination: `/app/rooms/${room.roomId}/chat`, 'content-type': 'application/json',
                'X-Chat-Role': 'PARTICIPANT', 'X-Chat-Attempt': attempt,
            }, JSON.stringify({ content: chatText(ri, user, kind) })));
        };
        const when = (seconds, fn) => socket.setTimeout(fn, Math.max(0, at(seconds) - Date.now()));

        socket.on('open', () => socket.send(stomp('CONNECT', {
            'accept-version': '1.2', 'heart-beat': '0,0', 'X-CSRF-TOKEN': token.token, 'X-Chat-Role': 'PARTICIPANT',
        })));

        socket.on('message', (raw) => {
            const frame = parseFrame(String(raw));
            if (!frame) return;
            if (frame.command === 'CONNECTED') {
                connected = true;
                wsOk.add(true);
                socket.send(stomp('SUBSCRIBE', { id: 'chat', destination: `/topic/rooms/${room.roomId}/chat`, 'X-Chat-Role': 'PARTICIPANT' }));
                socket.send(stomp('SUBSCRIBE', { id: 'err', destination: '/user/queue/errors' }));

                when(AT.chatFirst, () => sendChat('a'));
                when(AT.generalRespond, () => {
                    const poll = openPoll('GENERAL');
                    if (!check(poll, { '일반 투표가 청중에게 열림': (p) => p !== null && p !== undefined })) return;
                    generalId = poll.pollId;
                    generalOption = poll.options[user % poll.options.length].optionId;
                    check(respond(generalId, generalOption), { '일반 투표 응답': (r) => r.status === 200 });
                });
                when(AT.understandingRespond, () => {
                    const poll = openPoll('UNDERSTANDING');
                    if (!check(poll, { '이해도 체크가 청중에게 열림': (p) => p !== null && p !== undefined })) return;
                    const option = poll.options[user % poll.options.length].optionId;
                    check(respond(poll.pollId, option), { '이해도 체크 응답': (r) => r.status === 200 });
                });
                when(AT.chatLast, () => sendChat('last'));
                when(AT.lateChecks, () => {
                    sendChat('late');                                     // 종료 뒤 채팅
                    if (generalId !== null) {                              // 종료 뒤 투표 응답 변경
                        const changed = respond(generalId, generalOption);
                        if (check(changed, { '종료 뒤 투표 응답 거절': (r) => r.status === 409 })) latePollRejected.add(1);
                    }
                });
                when(AT.done, () => socket.close());
                return;
            }
            if (frame.command === 'ERROR') {
                check(null, { 'STOMP ERROR 없음': () => false });
                console.error(`STOMP ERROR ${frame.headers.message || ''}`);
                return;
            }
            if (frame.command !== 'MESSAGE') return;
            let event;
            try { event = JSON.parse(frame.body); } catch (e) { return; }

            if (frame.headers.destination === '/user/queue/errors') {
                const kind = pending[event.attempt];
                if (kind === 'late') {
                    if (check(event, { '종료 뒤 채팅 거절 사유 ROOM_ENDED': (e) => e.code === 'ROOM_ENDED' })) lateChatRejected.add(1);
                } else {
                    check(null, { '예상하지 못한 채팅 오류 없음': () => false });
                    console.error(`채팅 오류 ${frame.body.slice(0, 120)}`);
                }
                return;
            }
            // 다른 방의 채팅이 구독에 섞여 들어오면 안 된다.
            for (const item of (event.data && event.data.messages) || []) {
                check(item, { '자기 방 채팅만 수신': (m) => m.roomId === room.roomId && String(m.content).startsWith(tag(ri) + '-') });
            }
        });

        socket.on('close', () => { if (Date.now() < at(AT.done) - 2000) wsDropped.add(1); });
        socket.on('error', (e) => console.error(`ws error ${e.error()}`));
    });

    if (!connected) wsOk.add(false);
    check(res, { 'ws 101': (r) => r && r.status === 101 });
    check(participantId, { '참여자 ID 발급': (p) => p > 0 });
}
