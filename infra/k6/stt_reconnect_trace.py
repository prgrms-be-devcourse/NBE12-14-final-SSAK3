"""Summarize the opt-in, payload-free HTTP timelines from stt-reconnect.js."""

import json
import math


def read_traces(log_path):
    """Read k6 --log-format raw output and verify traces against the room drain records."""
    traces = {}
    drained = {}
    for line in log_path.read_text(encoding="utf-8").splitlines():
        if line.startswith("stt-room-drained "):
            _, room, _, duration = line.split()
            if int(room) in drained:
                raise ValueError(f"Duplicate drain for room {room}")
            drained[int(room)] = int(duration)
        elif line.startswith("stt-room-http "):
            trace = json.loads(line.removeprefix("stt-room-http "))
            room = trace["roomId"]
            if room in traces:
                raise ValueError(f"Duplicate HTTP trace for room {room}")
            traces[room] = trace
    durations = {room: trace["endMs"] - trace["beginMs"] for room, trace in traces.items()}
    if not durations or durations != drained:
        raise ValueError("Missing HTTP traces or mismatched room durations. Use k6 --log-format raw.")
    return list(traces.values())


def distribution(values):
    ordered = sorted(value for value in values if value is not None)
    if not ordered:
        return {"count": 0, "p50": None, "p95": None, "max": None}

    def percentile(q):
        index = (len(ordered) - 1) * q
        low = math.floor(index)
        return round(ordered[low] + (ordered[math.ceil(index)] - ordered[low]) * (index - low), 3)

    return {"count": len(ordered), "p50": percentile(0.5), "p95": percentile(0.95), "max": round(ordered[-1], 3)}


def describe_tail_room(trace, rank):
    requests = trace["requests"]
    drain = trace["endMs"] - trace["beginMs"]
    phases = {}
    for phase in ("auth", "write", "replay"):
        items = [request for request in requests if request["phase"] == phase]
        checkout = [request["poolAcquireMs"] for request in items if request["poolAcquireMs"] is not None]
        phases[phase] = {
            "requests": len(items), "wallMs": sum(item["endMs"] - item["startMs"] for item in items),
            "waitingMs": round(sum(item["waitingMs"] for item in items), 3),
            "poolAcquireMs": round(sum(checkout), 3) if checkout else None,
            "poolAcquireSamples": len(checkout),
        }
    return {"rank": rank, "roomId": trace["roomId"], "drainMs": drain, "phases": phases,
            "outsideRequestMs": drain - sum(phase["wallMs"] for phase in phases.values())}


def summarize_requests(traces):
    """Use linear p95 interpolation, retaining the two bounding rooms and the slowest."""
    if not traces:
        raise ValueError("Expected at least one HTTP trace")
    by_phase = {"auth": [], "write": [], "replay": []}
    by_segment = {}
    for trace in traces:
        cursor = trace["beginMs"]
        for request in trace["requests"]:
            if not cursor <= request["startMs"] <= request["endMs"] <= trace["endMs"]:
                raise ValueError(f"Out-of-order HTTP trace for room {trace['roomId']}")
            cursor = request["endMs"]
            by_phase[request["phase"]].append(request)
            if request["phase"] == "write":
                by_segment.setdefault(request["firstSegment"], []).append(request)
    ordered = sorted(traces, key=lambda trace: (trace["endMs"] - trace["beginMs"], trace["roomId"]))
    p95_index = (len(ordered) - 1) * 0.95
    tail = sorted({math.floor(p95_index), math.ceil(p95_index), len(ordered) - 1})
    phase_fields = ("durationMs", "waitingMs", "poolAcquireMs", "blockedMs", "connectingMs", "tlsMs",
                    "sendingMs", "receivingMs")
    return {
        "rooms": len(traces), "startMs": min(t["beginMs"] for t in traces), "endMs": max(t["endMs"] for t in traces),
        "drainMs": distribution(t["endMs"] - t["beginMs"] for t in traces),
        "phases": {phase: {field: distribution(item[field] for item in items) for field in phase_fields}
                   for phase, items in by_phase.items()},
        "writesByFirstSegment": {str(first): {"requests": len(items),
                                              "waitingP95Ms": distribution(i["waitingMs"] for i in items)["p95"],
                                              "poolAcquireP95Ms": distribution(i["poolAcquireMs"] for i in items)["p95"]}
                                 for first, items in sorted(by_segment.items())},
        "tailRooms": [describe_tail_room(ordered[index], index + 1) for index in tail],
    }
