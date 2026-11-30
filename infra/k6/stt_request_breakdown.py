"""Decompose recorded room drains using the same two rooms that define their p95."""

import argparse
import json
import math
from pathlib import Path

from stt_reconnect_trace import read_traces


def request_parts(request):
    start, end = request["startMs"], request["endMs"]
    parts = {"wallMs": end - start, "firstByteWaitMs": request["waitingMs"],
             "legacyPoolAcquireMs": request["poolAcquireMs"]}
    s = request.get("serverTiming")
    if s is None:
        return parts

    # Server total and first-byte wait are contextual totals, not additive components.
    # Pre/post servlet include clock rounding and transport/queue/serialization overhead.
    pre_servlet = request["servletStartMs"] - start
    jdbc = s["acquire"] + s["sql"] + s["commit"] + s["jdbcOther"]
    components = {
        "beforeServletMs": pre_servlet,
        "afterServletProbeMs": end - start - pre_servlet - s["server"],
        "acquireMs": s["acquire"], "commitMs": s["commit"], "jdbcOtherMs": s["jdbcOther"],
        "roomLockSqlMs": s["roomLock"], "segmentLookupSqlMs": s["segmentLookup"],
        "otherSqlMs": s["sql"] - s["roomLock"] - s["segmentLookup"],
        "preMvcOtherMs": s["preMvc"] - s["preMvcJdbc"],
        "mvcAndLaterOtherMs": s["server"] - s["preMvc"] - (jdbc - s["preMvcJdbc"]),
    }
    if any(not math.isfinite(v) for v in components.values()):
        raise ValueError("Non-finite server timing")
    if any(v < -0.02 for k, v in components.items() if k not in ("beforeServletMs", "afterServletProbeMs")):
        raise ValueError("Overlapping server timing intervals")
    if not math.isclose(sum(components.values()), end - start, abs_tol=0.001):
        raise ValueError("Server timing decomposition does not add up to request wall time")
    return {**parts, "serverMs": s["server"], **components}


def room_phases(trace):
    phases = {"auth": {}, "write": {}, "replay": {}}
    cursor = trace["beginMs"]
    for request in trace["requests"]:
        if not cursor <= request["startMs"] <= request["endMs"] <= trace["endMs"]:
            raise ValueError(f"Non-sequential request in room {trace['roomId']}")
        cursor = request["endMs"]
        phase = phases[request["phase"]]
        for key, value in request_parts(request).items():
            if value is None:
                if key in phase and phase[key] is not None:
                    raise ValueError(f"Incomplete {key} in phase")
                phase[key] = None
            else:
                if key in phase and phase[key] is None:
                    raise ValueError(f"Incomplete {key} in phase")
                phase[key] = phase.get(key, 0) + value
    if not all(phases.values()):
        raise ValueError(f"Missing phase in room {trace['roomId']}")
    return phases


def summarize_breakdown(traces):
    """Interpolate components by drain rank. All-room values are arithmetic means."""
    if not traces:
        raise ValueError("Expected room traces")
    timing_present = {"serverTiming" in request for t in traces for request in t["requests"]}
    if len(timing_present) != 1:
        raise ValueError("Partial server timing coverage")
    rooms = []
    for t in traces:
        drain = t["endMs"] - t["beginMs"]
        phases = room_phases(t)
        rooms.append({"id": t["roomId"], "drain": drain, "phases": phases,
                      "outside": drain - sum(p["wallMs"] for p in phases.values())})
    rooms.sort(key=lambda r: (r["drain"], r["id"]))

    def weighted(selected):
        def summarize(get):
            values = [(get(room), weight) for room, weight in selected]
            if all(value is None for value, _ in values):
                return None
            return round(sum(value * weight for value, weight in values), 4)
        return {"drainMs": summarize(lambda r: r["drain"]), "outsideRequestsMs": summarize(lambda r: r["outside"]),
                "phases": {phase: {key: summarize(lambda room: room["phases"][phase][key]) for key in fields}
                           for phase, fields in rooms[0]["phases"].items()}}

    index = (len(rooms) - 1) * 0.95
    lo, hi = math.floor(index), math.ceil(index)
    tail = [(rooms[lo], 1 - (index - lo))]
    if hi != lo:
        tail.append((rooms[hi], index - lo))
    return {"rooms": len(rooms), "serverTimingAvailable": timing_present.pop(),
            "p95BoundingRooms": [{"rank": rank + 1, "roomId": room["id"], "weight": round(weight, 6)}
                                 for rank, (room, weight) in enumerate(tail, lo)],
            "p95Recovery": weighted(tail), "meanRecovery": weighted([(room, 1 / len(rooms)) for room in rooms])}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path, help="k6 raw output containing stt-room-http records")
    args = parser.parse_args()
    print(json.dumps(summarize_breakdown(read_traces(args.log)), indent=2, allow_nan=False))
