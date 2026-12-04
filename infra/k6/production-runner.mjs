import http from 'node:http';
import fs from 'node:fs';
import { spawn } from 'node:child_process';

const smoke = process.argv.includes('--smoke');
const defaultRooms = smoke ? '83' : '83,84,85,86,87,88';
const roomIds = (process.env.ROOM_IDS ?? defaultRooms).split(',').map(token => {
    const id = token.trim();
    return /^[1-9][0-9]*$/.test(id) ? Number(id) : NaN;
});
if (roomIds.length !== (smoke ? 1 : 6) || roomIds.some(id => !Number.isSafeInteger(id)) ||
    new Set(roomIds).size !== roomIds.length) {
    throw new Error('ROOM_IDS에는 중복 없는 양의 정수 방 ID를 입력하세요. 본 측정은 6개, smoke는 1개입니다.');
}
const audience = smoke ? 2 : 50;

if (!process.env.BASE_URL ||
    !process.env.HOST_EMAIL ||
    !process.env.HOST_PASSWORD) {
    throw new Error('운영 주소와 강연자 로그인 환경변수가 필요합니다.');
}

const runId = process.env.DIAGNOSTICS_RUN_ID ?? ('load-' + Date.now());
if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,79}$/.test(runId)) {
    throw new Error('DIAGNOSTICS_RUN_ID에는 영문, 숫자, 밑줄, 하이픈만 사용할 수 있습니다.');
}
const out = 'load-results/' + runId;
fs.mkdirSync(out, { recursive: true });
if (fs.readdirSync(out).some(name => name !== 'diagnostics')) {
    throw new Error('이미 결과가 있는 RUN_ID입니다: ' + runId);
}
// A collector on the same host may already have created out/diagnostics.
fs.closeSync(fs.openSync(out + '/.runner', 'wx'));

const rooms = Object.fromEntries(roomIds.map(id => [
    id, {
        attached: new Set(),
        probeChat: new Set(),
        probePoll: new Set(),
        hostReady: false,
        reports: [],
        hostReport: null
    }
]));

let startAt = 0;
let aborted = false;
const failures = [];

function state(room) {
    return {
        attached: room.attached.size,
        probeChat: room.probeChat.size,
        probePoll: room.probePoll.size,
        hostReady: room.hostReady,
        startAt,
        aborted
    };
}

function checkReady() {
    if (startAt || aborted) return;

    const ready = Object.values(rooms).every(r =>
        r.attached.size === audience &&
        r.probeChat.size === audience &&
        r.probePoll.size === audience &&
        r.hostReady
    );

    if (ready) {
        startAt = Date.now() + 5000;
        console.log('모든 방 준비 완료');
        console.log('측정 시작:', kst(startAt));
    }
}

function kst(ms) {
    return new Date(ms).toLocaleString('sv-SE', {
        timeZone: 'Asia/Seoul'
    });
}

const server = http.createServer(async (req, res) => {
    try {
        const url = new URL(req.url, 'http://localhost');
        let result;

        if (req.method === 'GET' && url.pathname === '/state') {
            const room = rooms[url.searchParams.get('room')];
            result = state(room);
        } else if (req.method === 'POST' && url.pathname === '/event') {
            let body = '';
            for await (const chunk of req) body += chunk;
            const e = JSON.parse(body);
            const room = rooms[e.roomId];

            switch (e.type) {
                case 'attached':
                    room.attached.add(e.index);
                    break;
                case 'probeChat':
                    room.probeChat.add(e.index);
                    break;
                case 'probePoll':
                    room.probePoll.add(e.index);
                    break;
                case 'hostReady':
                    room.hostReady = true;
                    console.log('방 준비 완료:', e.roomId);
                    break;
                case 'report':
                    room.reports.push(e.data);
                    break;
                case 'hostReport':
                    room.hostReport = e.data;
                    break;
                case 'failure':
                    failures.push(e);
                    if (!startAt) aborted = true;
                    console.error('실패:', e.roomId, e.reason);
                    break;
            }

            checkReady();
            result = state(room);
        } else {
            res.writeHead(404);
            return res.end();
        }

        res.writeHead(200, {
            'Content-Type': 'application/json'
        });
        res.end(JSON.stringify(result));
    } catch {
        res.writeHead(500);
        res.end('{}');
    }
});

await new Promise(resolve =>
    server.listen(0, '127.0.0.1', resolve)
);

const control = 'http://127.0.0.1:' + server.address().port;

console.log('RUN_ID:', runId);
console.log('대상 강연방:', roomIds);
console.log('방당 청중:', audience);

const child = spawn('k6', [
    'run', 'infra/k6/production-mixed.js'
], {
    stdio: 'inherit',
    env: {
        ...process.env,
        CONTROL_URL: control,
        RUN_ID: runId,
        OUTPUT_DIR: out,
        ROOM_IDS: roomIds.join(','),
        AUDIENCE: String(audience)
    }
});

const exitCode = await new Promise(resolve => {
    child.on('error', () => resolve(1));
    child.on('close', resolve);
});

const expectedChats = [];
const expectedVotes = [];
const results = [];

for (const [id, room] of Object.entries(rooms)) {
    const chats = room.reports.flatMap(r => r.sent);
    const votes = room.reports.flatMap(r => r.votes);

    expectedChats.push(...chats);
    expectedVotes.push(...votes);

    const expected = new Map(chats.map(c => [c.uuid, c]));
    const messageIds = new Map();
    let mismatches = 0;
    let missing = 0;

    for (const member of room.reports) {
        const seen = new Set();

        for (const row of member.received) {
            const [uuid, messageId, content] = row;
            const wanted = expected.get(uuid);

            if (!wanted || wanted.content !== content ||
                seen.has(uuid)) {
                mismatches++;
                continue;
            }

            seen.add(uuid);

            if (messageIds.has(uuid) &&
                messageIds.get(uuid) !== messageId) {
                mismatches++;
            }

            messageIds.set(uuid, messageId);
        }

        missing += Math.max(0, expected.size - seen.size);
    }

    if (new Set(messageIds.values()).size !== messageIds.size) {
        mismatches++;
    }

    const polls = (room.hostReport?.polls || []).map(p => {
        const selected = votes.filter(v => v.pollId === p.pollId);
        const counts = {};
        for (const v of selected) {
            counts[v.optionId] = (counts[v.optionId] || 0) + 1;
        }

        const result = p.result;
        const exact = result?.options?.every(o =>
            o.count === (counts[o.optionId] || 0)
        );

        const lastVoteStart = Math.max(
            0, ...selected.map(v => v.startedAt)
        );

        return {
            pollId: p.pollId,
            type: p.type,
            expectedResponses: selected.length,
            actualResponses: result?.respondedParticipants,
            totalParticipants: result?.totalParticipants,
            closed: result?.status === 'CLOSED',
            choicesMatch: !!exact,
            broadcastLagMs: p.finalAt && lastVoteStart
                ? p.finalAt - lastVoteStart : null
        };
    });

    const summary = {
        roomId: Number(id),
        participants: room.reports.length,
        sent: chats.length,
        received: room.reports.reduce(
            (n, r) => n + r.received.length, 0
        ),
        missing,
        mismatches,
        generalVotes: votes.filter(
            v => v.type === 'GENERAL' && v.ok
        ).length,
        understandingVotes: votes.filter(
            v => v.type === 'UNDERSTANDING' && v.ok
        ).length,
        polls
    };

    summary.pass =
        summary.participants === audience &&
        summary.sent === audience * 12 &&
        expected.size === audience * 12 &&
        summary.received === audience * audience * 12 &&
        missing === 0 &&
        mismatches === 0 &&
        summary.generalVotes === audience &&
        summary.understandingVotes === audience &&
        polls.length === 2 &&
        polls.every(p =>
            p.expectedResponses === audience &&
            p.actualResponses === audience &&
            p.totalParticipants === audience &&
            p.closed && p.choicesMatch
        );

    results.push(summary);
}

const pass = exitCode === 0 &&
    startAt > 0 &&
    failures.length === 0 &&
    results.every(r => r.pass);

fs.writeFileSync(
    out + '/result.json',
    JSON.stringify({
        runId,
        startEpochMs: startAt || null,
        startKst: startAt ? kst(startAt) : null,
        endKst: startAt ? kst(startAt + 60000) : null,
        k6AndApiPass: pass,
        dbVerified: false,
        results,
        failures
    }, null, 2)
);

fs.writeFileSync(
    out + '/expected-chats.json',
    JSON.stringify(expectedChats, null, 2)
);

fs.writeFileSync(
    out + '/expected-votes.json',
    JSON.stringify(expectedVotes, null, 2)
);

console.table(results.map(({ polls, ...r }) => r));
console.log('k6 및 API 검증:', pass ? 'PASS' : 'FAIL');
console.log('DB 직접 대조: 아직 미실행');
console.log('결과 위치:', out);

server.close();
process.exitCode = pass ? 0 : 1;
