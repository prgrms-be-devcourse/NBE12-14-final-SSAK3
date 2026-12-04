import http from 'k6/http';
import exec from 'k6/execution';
import { WebSocket } from 'k6/websockets';
import { Counter, Trend } from 'k6/metrics';

const BASE = (__ENV.BASE_URL || '').replace(/\/$/, '');
const API = BASE + '/api/v1';
const CONTROL = __ENV.CONTROL_URL;
const RUN = __ENV.RUN_ID;
const ROOMS = __ENV.ROOM_IDS.split(',').map(Number);
const N = Number(__ENV.AUDIENCE);
const WS_URL = BASE.replace(/^http/, 'ws') + '/ws';

const sent = new Counter('chat_sent');
const received = new Counter('chat_received');
const chatMs = new Trend('chat_delivery_ms', true);
const general = new Counter('general_votes');
const understanding = new Counter('understanding_votes');
const voteMs = new Trend('vote_response_ms', true);
const errors = new Counter('test_errors');
const duplicates = new Counter('chat_duplicates');

const thresholds = {
    chat_sent: ['count==' + ROOMS.length * N * 12],
    chat_received: ['count==' + ROOMS.length * N * N * 12],
    general_votes: ['count==' + ROOMS.length * N],
    understanding_votes: ['count==' + ROOMS.length * N],
    test_errors: ['count==0'],
    chat_duplicates: ['count==0'],
    http_req_failed: ['rate==0']
};

for (const room of ROOMS) {
    thresholds[`chat_sent{room:${room}}`] =
        ['count==' + N * 12];

    thresholds[`chat_received{room:${room}}`] =
        ['count==' + N * N * 12];

    thresholds[`chat_delivery_ms{room:${room}}`] =
        ['p(95)<=2500'];

    for (const type of ['GENERAL', 'UNDERSTANDING']) {
        thresholds[
            `vote_response_ms{room:${room},type:${type}}`
        ] = ['p(95)<=1000'];
    }

    thresholds[`general_votes{room:${room}}`] =
        ['count==' + N];

    thresholds[`understanding_votes{room:${room}}`] =
        ['count==' + N];
}

const scenario = {
    executor: 'per-vu-iterations',
    iterations: 1,
    maxDuration: '5m'
};

export const options = {
    setupTimeout: '120s',
    scenarios: {
        hosts: {
            ...scenario,
            vus: ROOMS.length,
            exec: 'host'
        },
        participants: {
            ...scenario,
            vus: ROOMS.length * N,
            exec: 'participant'
        }
    },
    thresholds,
    summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max', 'count'],
    systemTags: [
        'status', 'method', 'name',
        'scenario', 'expected_response', 'error_code'
    ]
};

const delay = ms => new Promise(resolve =>
    setTimeout(resolve, Math.max(1, ms))
);

const until = time => delay(time - Date.now());

function params(jar, role, token, name) {
    const headers = {
        'Content-Type': 'application/json'
    };

    if (role) headers['X-Chat-Role'] = role;
    if (token) headers[token.headerName] = token.token;

    return {
        jar,
        headers,
        tags: { name: name || "unnamed_request" },
        timeout: '10s'
    };
}

function data(res, status, name) {
    if (res.status !== status) {
        throw new Error(name + ': HTTP ' + res.status);
    }
    return res.json('data');
}

async function request(
    jar, role, token, method, path, body, status, name
) {
    const res = await http.asyncRequest(
        method,
        API + path,
        body === null ? null : JSON.stringify(body),
        params(jar, role, token, name)
    );

    return data(res, status, name);
}

async function csrf(jar) {
    return request(
        jar, null, null, 'GET', '/auth/csrf',
        null, 200, 'csrf'
    );
}

export function setup() {
    const jar = http.cookieJar();

    const token = data(
        http.get(API + '/auth/csrf', params(jar)),
        200, 'host csrf'
    );

    const user = data(http.post(
        API + '/auth/login',
        JSON.stringify({
            email: __ENV.HOST_EMAIL,
            password: __ENV.HOST_PASSWORD
        }),
        params(jar, 'HOST', token, 'host_login')
    ), 200, 'host login');

    if (user.userId !== 5) {
        throw new Error('강연방 소유자 ID 5와 일치하지 않습니다.');
    }

    const fresh = data(
        http.get(API + '/auth/csrf', params(jar)),
        200, 'host csrf refresh'
    );

    const rooms = [];

    // 모든 방의 소유권과 상태를 먼저 검증한다.
    for (const id of ROOMS) {
        const room = data(http.get(
            API + '/rooms/' + id,
            params(jar, 'HOST', null, 'room_detail')
        ), 200, 'room detail');

        if (!room.title.startsWith('LOAD-300-RETEST-') ||
            !['READY', 'LIVE'].includes(room.status)) {
            throw new Error('테스트 대상 방 확인 실패: ' + id);
        }

        const open = data(http.get(
            API + '/rooms/' + id + '/polls?status=OPEN',
            params(jar, 'HOST', null, 'open_polls')
        ), 200, 'open polls');

        if (open.polls.length !== 0) {
            throw new Error('이미 열린 투표 존재: ' + id);
        }

        rooms.push(room);
    }

    // 검증된 테스트 방만 시작한다.
    for (const room of rooms) {
        if (room.status === 'READY') {
            const result = data(http.post(
                API + '/rooms/' + room.roomId + '/start',
                '{}',
                params(jar, 'HOST', fresh, 'room_start')
            ), 200, 'room start');

            if (result.status !== 'LIVE') {
                throw new Error('강연 시작 실패');
            }
        }
    }

    return {
        rooms,
        cookies: jar.cookiesForURL(BASE),
        enrollAt: Date.now() + 1000
    };
}

function stomp(command, headers, body = '') {
    return [
        command,
        ...Object.entries(headers).map(
            ([k, v]) => k + ':' + v
        ),
        '',
        body
    ].join('\n') + '\0';
}

async function event(roomId, type, extra = {}) {
    const res = await http.asyncRequest(
        'POST',
        CONTROL + '/event',
        JSON.stringify({ roomId, type, ...extra }),
        {
            headers: { 'Content-Type': 'application/json' },
            tags: { name: 'local_control' },
            timeout: '10s'
        }
    );
    if (res.status !== 200) {
        throw new Error('준비 제어기 요청 실패');
    }
    return res.json();
}

async function waitFor(roomId, predicate, timeout = 100000) {
    const deadline = Date.now() + timeout;

    while (Date.now() < deadline) {
        const res = await http.asyncRequest(
            'GET',
            CONTROL + '/state?room=' + roomId,
            null,
            {
                tags: { name: 'local_state' },
                timeout: '5s'
            }
        );

        const state = res.json();

        if (state.aborted) {
            throw new Error('다른 참여자의 준비 실패');
        }

        if (predicate(state)) return state;
        await delay(500);
    }

    throw new Error('준비 장벽 시간 초과');
}

async function fail(roomId, error) {
    errors.add(1);
    console.error('room=' + roomId + ': ' + error.message);

    await event(roomId, 'failure', {
        reason: error.message
    });
}

function connect(
    jar, role, token, roomId, topics, onEvent
) {
    const socket = new WebSocket(WS_URL, null, {
        jar,
        headers: {
            Origin: BASE,
            'Sec-WebSocket-Protocol': 'v12.stomp'
        },
        tags: { name: 'production_ws' }
    });

    let closing = false;

    const ready = new Promise((resolve, reject) => {
        const timer = setTimeout(
            () => reject(new Error('STOMP 연결 시간 초과')),
            20000
        );

        socket.onopen = () => socket.send(stomp('CONNECT', {
            'accept-version': '1.2',
            host: BASE.replace(/^https?:\/\//, ''),
            'heart-beat': '0,0',
            'X-Chat-Role': role,
            [token.headerName]: token.token
        }));

        socket.onmessage = ({ data: message }) => {
            for (const part of String(message).split('\0')) {
                const frame = part.trimStart();
                if (!frame) continue;

                const command = frame.split('\n', 1)[0].trim();

                if (command === 'CONNECTED') {
                    for (const [id, destination] of topics) {
                        socket.send(stomp('SUBSCRIBE', {
                            id,
                            destination,
                            ack: 'auto',
                            'X-Chat-Role': role
                        }));
                    }

                    clearTimeout(timer);
                    resolve();
                } else if (command === 'MESSAGE') {
                    const delimiter = /\r?\n\r?\n/.exec(frame);
                    if (!delimiter) continue;

                    try {
                        const body = JSON.parse(frame.slice(
                            delimiter.index + delimiter[0].length
                        ));

                        Promise.resolve(onEvent(body)).catch(
                            e => fail(roomId, e)
                        );
                    } catch (e) {
                        fail(roomId, e);
                    }
                } else if (command === 'ERROR') {
                    const e = new Error('STOMP protocol ERROR');
                    reject(e);
                    fail(roomId, e);
                }
            }
        };

        socket.onerror = () => {
            clearTimeout(timer);
            const e = new Error('WebSocket 연결 오류');
            reject(e);
            if (!closing) fail(roomId, e);
        };

        socket.onclose = () => {
            clearTimeout(timer);
            if (!closing) {
                const e = new Error('WebSocket 비정상 종료');
                reject(e);
                fail(roomId, e);
            }
        };
    });

    return {
        socket,
        ready,
        close() {
            closing = true;
            socket.close();
        }
    };
}

function sendChat(conn, roomId, role, uuid, content) {
    if (conn.socket.readyState !== 1) {
        throw new Error('채팅 소켓 연결 종료');
    }

    conn.socket.send(stomp('SEND', {
        destination: '/app/rooms/' + roomId + '/chat',
        'X-Chat-Role': role,
        'X-Chat-Attempt': uuid,
        'content-type': 'application/json'
    }, JSON.stringify({ content })));
}

export async function host(prep) {
    const ri = exec.scenario.iterationInTest;
    const room = prep.rooms[ri];
    const id = room.roomId;
    const jar = new http.CookieJar();
    const path = '/rooms/' + id;

    let conn;
    let probeId;
    let probeResult = false;
    const resultEvents = new Map();
    const polls = [];

    errors.add(0);
    duplicates.add(0);

    try {
        for (const [name, values] of Object.entries(prep.cookies)) {
            jar.set(BASE, name, values[0], { path: '/' });
        }

        const token = await csrf(jar);

        const post = (suffix, body, status) =>
            request(jar, 'HOST', token, 'POST',
                path + suffix, body, status, 'host_poll');

        conn = connect(jar, 'HOST', token, id, [
            ['polls', '/topic' + path + '/polls'],
            ['results', '/topic' + path + '/polls/results'],
            ['errors', '/user/queue/errors']
        ], e => {
            if (e.type === 'ERROR') {
                throw new Error('HOST STOMP ERROR');
            }

            if (e.type === 'POLL_RESULTS_UPDATED') {
                const p = e.data;

                if (p.pollId === probeId &&
                    p.respondedParticipants >= 1) {
                    probeResult = true;
                }

                if (p.respondedParticipants === N &&
                    !resultEvents.has(p.pollId)) {
                    resultEvents.set(p.pollId, {
                        at: Date.now(),
                        counts: p.counts
                    });
                }
            }
        });

        await conn.ready;

        // 실제 구독 이후 수신 여부를 검증한다.
        await waitFor(id, s => s.attached === N);
        await delay(1000);

        sendChat(
            conn, id, 'HOST',
            crypto.randomUUID(), RUN + '|PROBE|' + id
        );

        await waitFor(id, s => s.probeChat === N, 15000);

        const probe = await post('/polls', {
            type: 'GENERAL',
            question: RUN + '-probe',
            options: ['A', 'B'],
            durationSeconds: 30
        }, 201);

        probeId = probe.pollId;

        await waitFor(id, s => s.probePoll === N, 15000);

        const probeDeadline = Date.now() + 5000;
        while (!probeResult && Date.now() < probeDeadline) {
            await delay(100);
        }

        if (!probeResult) {
            throw new Error('사전 투표 집계 방송 미수신');
        }

        const closed = await post(
            '/polls/' + probeId + '/close', {}, 200
        );

        if (closed.status !== 'CLOSED') {
            throw new Error('사전 투표 마감 실패');
        }

        await event(id, 'hostReady');

        const state = await waitFor(id, s => s.startAt > 0);
        const start = state.startAt;

        for (let round = 0; round < 2; round++) {
            const first = ri < Math.ceil(ROOMS.length / 2)
                ? 'GENERAL' : 'UNDERSTANDING';

            const type = round === 0 ? first :
                first === 'GENERAL'
                    ? 'UNDERSTANDING' : 'GENERAL';

            await until(start + (round === 0 ? 15000 : 40000));

            const body = {
                type,
                question: RUN + '-round-' + round,
                durationSeconds: 30
            };

            if (type === 'GENERAL') {
                body.options = ['A', 'B', 'C'];
            }

            const poll = await post('/polls', body, 201);

            if (poll.type !== type || poll.roomId !== id) {
                throw new Error('투표 생성 결과 불일치');
            }

            polls.push({
                pollId: poll.pollId,
                type,
                openedAt: Date.now()
            });

            await until(start + (round === 0 ? 30000 : 55000));

            const close = await post(
                '/polls/' + poll.pollId + '/close', {}, 200
            );

            if (close.status !== 'CLOSED') {
                throw new Error('본 투표 마감 실패');
            }
        }

        await until(start + 65000);

        // 60초 측정 및 5초 수신 유예 이후 집계 확인.
        conn.close();
        conn = null;

        for (const poll of polls) {
            poll.finalAt = resultEvents.get(poll.pollId)?.at || null;
            poll.broadcastCounts =
                resultEvents.get(poll.pollId)?.counts || null;

            poll.result = await request(
                jar, 'HOST', null, 'GET',
                path + '/polls/' + poll.pollId + '/results',
                null, 200, 'final_poll_results'
            );

            if (poll.result.respondedParticipants !== N) {
                throw new Error('최종 투표 응답 수 불일치');
            }

            console.log(
                'room=' + id,
                poll.type,
                'responses=' + poll.result.respondedParticipants
            );
        }

        await event(id, 'hostReport', {
            data: { polls }
        });
    } catch (e) {
        await fail(id, e);
    } finally {
        if (conn) conn.close();
    }
}

export async function participant(prep) {
    const ordinal = exec.scenario.iterationInTest;
    const ri = Math.floor(ordinal / N);
    const index = ordinal % N;
    const room = prep.rooms[ri];
    const id = room.roomId;
    const path = '/rooms/' + id;
    const jar = new http.CookieJar();
    const tags = { room: String(id) };

    const mySent = [];
    const myVotes = [];
    const seen = new Map();
    const seenIds = new Set();
    const pollIds = new Set();
    const pendingVotes = [];

    let conn;
    let start = 0;
    let memberId;
    let token;

    errors.add(0);
    duplicates.add(0);

    try {
        // 입장 자체가 순간 부하가 되지 않도록 분산한다.
        await until(prep.enrollAt + (index * ROOMS.length + ri) * 50);

        token = await csrf(jar);

        const join = params(
            jar, 'PARTICIPANT', token, 'audience_join'
        );

        join.headers['Idempotency-Key'] = crypto.randomUUID();

        const member = data(await http.asyncRequest(
            'POST',
            API + '/public/rooms/' + room.joinCode + '/participants',
            JSON.stringify({
                nickname: 'load-' + index + '-' + RUN.slice(-6),
                recordingNoticeVersion: '2026-12-02'
            }),
            join
        ), 201, 'audience join');

        if (member.roomId !== id) {
            throw new Error('잘못된 강연방 입장');
        }

        memberId = member.participantId;
        token = await csrf(jar);

        async function vote(poll, probe = false) {
            const optionId =
                poll.options[index % poll.options.length].optionId;

            const record = {
                roomId: id,
                pollId: poll.pollId,
                participantId: memberId,
                optionId,
                type: poll.type,
                startedAt: Date.now(),
                ok: false
            };

            if (!probe) myVotes.push(record);

            const res = await http.asyncRequest(
                'PUT',
                API + path + '/polls/' +
                    poll.pollId + '/responses/me',
                JSON.stringify({ optionId }),
                params(jar, 'PARTICIPANT', token, 'vote')
            );

            const result = data(res, 200, 'vote');

            if (result.participantId !== memberId ||
                result.pollId !== poll.pollId ||
                result.optionId !== optionId ||
                result.changed !== true) {
                throw new Error('투표 응답 데이터 불일치');
            }

            record.ok = true;

            if (!probe) {
                voteMs.add(res.timings.duration, {
                    ...tags, type: poll.type
                });

                if (poll.type === 'GENERAL') {
                    general.add(1, tags);
                } else {
                    understanding.add(1, tags);
                }
            }
        }

        conn = connect(jar, 'PARTICIPANT', token, id, [
            ['chat', '/topic' + path + '/chat'],
            ['polls', '/topic' + path + '/polls'],
            ['errors', '/user/queue/errors']
        ], async e => {
            if (e.type === 'ERROR') {
                throw new Error('PARTICIPANT STOMP ERROR');
            }

            if (e.type === 'CHAT_BATCH') {
                for (const m of e.data.messages) {
                    if (m.content === RUN + '|PROBE|' + id) {
                        await event(id, 'probeChat', { index });
                        continue;
                    }

                    if (!m.content.startsWith(RUN + '|')) continue;

                    const [
                        run, roomId, senderId, seq, timestamp, uuid
                    ] = m.content.split('|');

                    if (Number(roomId) !== id ||
                        m.roomId !== id ||
                        Number(senderId) !== m.sender.id ||
                        m.attempt !== uuid ||
                        Number(seq) < 1 ||
                        Number(seq) > 12 ||
                        !uuid) {
                        throw new Error('채팅 데이터 불일치');
                    }

                    if (seen.has(uuid) ||
                        seenIds.has(m.messageId)) {
                        duplicates.add(1, tags);
                        continue;
                    }

                    seen.set(uuid, [
                        uuid, m.messageId, m.content
                    ]);

                    seenIds.add(m.messageId);

                    received.add(1, tags);
                    chatMs.add(
                        Date.now() - Number(timestamp), tags
                    );
                }
            }

            if (e.type === 'POLL_CREATED') {
                const poll = e.data;

                if (poll.roomId !== id ||
                    !poll.question.startsWith(RUN)) return;

                if (pollIds.has(poll.pollId)) {
                    throw new Error('중복 투표 생성 이벤트');
                }

                pollIds.add(poll.pollId);

                if (poll.question === RUN + '-probe') {
                    await event(id, 'probePoll', { index });

                    if (index === 0) {
                        await vote(poll, true);
                    }
                    return;
                }

                if (!start) {
                    throw new Error('측정 시작 전 본 투표 수신');
                }

                const round = poll.question.endsWith('-0')
                    ? 0 : 1;

                const slot = index * ROOMS.length + ri;
                const offset = Math.floor(
                    3500 * slot / (N * ROOMS.length)
                );

                const due = start +
                    (round === 0 ? 15000 : 40000) +
                    250 + offset;

                const task = until(due).then(async () => {
                    const deadline = start +
                        (round === 0 ? 30000 : 55000);

                    if (Date.now() >= deadline) {
                        throw new Error('투표 응답 시간 초과');
                    }

                    await vote(poll);
                });

                pendingVotes.push(
                    task.catch(e => fail(id, e))
                );
            }
        });

        await conn.ready;
        await event(id, 'attached', { index });

        const state = await waitFor(id, s => s.startAt > 0);
        start = state.startAt;

        const slot = index * ROOMS.length + ri;
        const offset = 250 + Math.floor(
            4000 * slot / (N * ROOMS.length)
        );

        for (let seq = 1; seq <= 12; seq++) {
            await until(start + offset + (seq - 1) * 5000);

            if (Date.now() >= start + 60000) {
                throw new Error('60초 채팅 측정 범위 초과');
            }

            const uuid = crypto.randomUUID();
            const timestamp = Date.now();

            const content = [
                RUN, id, memberId, seq, timestamp, uuid
            ].join('|');

            sendChat(
                conn, id, 'PARTICIPANT', uuid, content
            );

            mySent.push({
                roomId: id,
                participantId: memberId,
                seq,
                uuid,
                content
            });

            sent.add(1, tags);
        }

        await until(start + 65000);
        await Promise.all(pendingVotes);

        if (seen.size !== N * 12 ||
            myVotes.length !== 2 ||
            myVotes.some(v => !v.ok)) {
            throw new Error(
                '청중별 수신 또는 투표 수 불일치: ' + index
            );
        }
    } catch (e) {
        await fail(id, e);
    } finally {
        if (conn) conn.close();

        await event(id, 'report', {
            data: {
                participantId: memberId,
                sent: mySent,
                votes: myVotes,
                received: Array.from(seen.values())
            }
        });
    }
}

export function handleSummary(data) {
    return {
        [__ENV.OUTPUT_DIR + '/k6-summary.json']:
            JSON.stringify(data, null, 2)
    };
}
