// Read-only reconciliation of a completed six-room test from the owner's history APIs.
// The injected client returns {status, data}. No session data or raw chat is returned.
const validId = id => Number.isSafeInteger(id) && id > 0;

async function read(client, path) {
    const response = await client('GET', path);
    if (response?.status !== 200 || !response.data || typeof response.data !== 'object') {
        throw new Error('History API unavailable');
    }
    return response.data;
}

async function chatHistory(client, base, runId) {
    const sequences = new Set();
    const ids = new Set();
    const authors = new Map();
    const cursors = new Set();
    let cursor = null;
    let rows = 0;
    let invalidRows = 0;
    let duplicateSequences = 0;
    const pattern = new RegExp('^k6-' + runId + '\\|([1-9][0-9]?)\\|([1-9][0-9]?)\\|([1-9][0-9]{12})$');
    for (;;) {
        const page = await read(client, base + '/messages?size=100' + (cursor === null ? '' : '&cursor=' + cursor));
        if (!Array.isArray(page.messages) || page.messages.length > 100 || typeof page.hasNext !== 'boolean') {
            throw new Error('Invalid history page');
        }
        for (const message of page.messages) {
            rows++;
            const match = typeof message.content === 'string' && pattern.exec(message.content);
            const id = message.messageId;
            const sender = message.sender;
            const validMessageId = validId(id) && !ids.has(id);
            ids.add(id);
            if (!match) {
                invalidRows++;
                continue;
            }
            const vu = Number(match[1]), seq = Number(match[2]);
            if (vu > 50 || seq > 12 || !validMessageId || !validId(sender?.id)
                || sender.type !== 'PARTICIPANT' || sender.name !== 'k6-' + runId + '-' + vu
                || (authors.has(vu) && authors.get(vu) !== sender.id)) {
                invalidRows++;
                continue;
            }
            const key = vu + '-' + seq;
            if (sequences.has(key)) duplicateSequences++;
            sequences.add(key);
            authors.set(vu, sender.id);
        }
        if (!page.hasNext) break;
        if (!page.messages.length || !validId(page.nextCursor) || cursors.has(page.nextCursor)
            || (cursor !== null && page.nextCursor >= cursor)) {
            throw new Error('Invalid history pagination');
        }
        cursor = page.nextCursor;
        cursors.add(cursor);
    }
    const uniqueSenders = new Set(authors.values()).size;
    return { rows, uniqueMessageIds: ids.size, uniqueSenders, missingSequences: 600 - sequences.size,
        duplicateSequences, invalidRows, ok: rows === 600 && ids.size === 600 && sequences.size === 600
            && uniqueSenders === 50 && duplicateSequences === 0 && invalidRows === 0 };
}

async function votingHistory(client, base, room, recorded) {
    const { polls } = await read(client, base + '/polls');
    if (!Array.isArray(polls)) throw new Error('Invalid poll list');
    const marker = '[QA ' + room.runId + '] ';
    const results = [];
    for (const poll of polls) {
        if (!validId(poll.pollId) || poll.roomId !== room.roomId || !Array.isArray(poll.options)) {
            throw new Error('Invalid poll identity');
        }
        const result = await read(client, base + '/polls/' + poll.pollId + '/results');
        if (!Array.isArray(result.options)) throw new Error('Invalid poll results');
        const options = [...poll.options].sort((a, b) => a.displayOrder - b.displayOrder);
        const counts = new Map(result.options.map(option => [option.optionId, option.count]));
        const optionCounts = options.map(option => counts.get(option.optionId) ?? null);
        const sameEvent = !recorded || recorded.some(r => r.roomId === room.roomId
            && r.pollId === poll.pollId && r.type === poll.type);
        const ok = sameEvent && typeof poll.question === 'string' && poll.question.startsWith(marker)
            && result.pollId === poll.pollId && result.type === poll.type
            && poll.status === 'CLOSED' && result.status === 'CLOSED' && result.totalParticipants === 50
            && result.respondedParticipants === 50 && result.unrespondedParticipants === 0
            && options.length === 3 && result.options.length === 3 && counts.size === 3
            && options.every(o => validId(o.optionId)) && new Set(options.map(o => o.optionId)).size === 3
            && optionCounts.every((count, idx) => count === [17, 17, 16][idx]);
        results.push({ pollId: poll.pollId, type: poll.type, status: result.status,
            totalParticipants: result.totalParticipants, responded: result.respondedParticipants,
            createdAt: poll.createdAt, closedAt: poll.closedAt, optionCounts, ok });
    }
    results.sort((a, b) => a.pollId - b.pollId);
    const secondType = room.firstPollType === 'GENERAL' ? 'UNDERSTANDING' : 'GENERAL';
    return { polls: results, ok: results.length === 2 && results[0].type === room.firstPollType
        && results[1].type === secondType && results.every(p => p.ok) };
}

export async function audit(client, rooms, recordedPolls) {
    if (!Array.isArray(rooms) || rooms.length !== 6 || !rooms.every(r => validId(r?.roomId)
        && typeof r.runId === 'string' && /^[a-zA-Z0-9]{1,10}$/.test(r.runId)
        && ['GENERAL', 'UNDERSTANDING'].includes(r.firstPollType))
        || new Set(rooms.map(r => r.roomId)).size !== 6 || new Set(rooms.map(r => r.runId)).size !== 6) {
        throw new Error('Expected six distinct rooms and run IDs');
    }
    const results = [];
    for (const room of rooms) {
        const base = '/rooms/' + room.roomId;
        const item = { roomId: room.roomId, runId: room.runId, ok: false };
        try {
            const detail = await read(client, base);
            if (detail.roomId !== room.roomId || (room.title && room.title !== detail.title)) {
                throw new Error('Room identity mismatch');
            }
            item.status = detail.status;
            item.startedAt = detail.startedAt;
            item.endedAt = detail.endedAt;
            item.chat = await chatHistory(client, base, room.runId);
            item.voting = await votingHistory(client, base, room, recordedPolls);
            item.ok = item.chat.ok && item.voting.ok;
        } catch {
            item.error = 'Could not verify owner history';
        }
        results.push(item);
    }
    return { rooms: results, ok: results.every(room => room.ok) };
}
