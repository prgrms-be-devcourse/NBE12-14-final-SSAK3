"""Observe each disposable STT backend with the experiment's loopback-only monitoring stack."""

import json
import math
import re
import subprocess
import time
from contextlib import contextmanager
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import ProxyHandler, build_opener


ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ["docker", "compose", "-f", str(ROOT / "infra/monitoring/local/compose.stt-mixed.yaml")]
TARGETS = ROOT / "backend/build/reports/stt-mixed-monitor/targets"
DASHBOARD = "stt-report-contention"
HTTP = build_opener(ProxyHandler({}))


def read_json(url):
    with HTTP.open(url, timeout=4) as response:
        return json.load(response)


def wait_for(check, description, timeout=45):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if check():
                return
        except HTTPError as error:
            if error.code not in (404, 429) and error.code < 500:
                raise RuntimeError(f"{description} HTTP {error.code}: {error.read(512).decode(errors='replace')}") from error
        except OSError:
            pass
        time.sleep(0.5)
    raise RuntimeError(description)


def published_url(service, container_port):
    binding = subprocess.check_output([*COMPOSE, "port", service, str(container_port)], text=True).strip()
    if not re.fullmatch(r"127\.0\.0\.1:\d+", binding):
        raise RuntimeError(f"Expected a loopback-only {service} port, found {binding!r}")
    return "http://" + binding


class MixedMonitor:
    def __init__(self, experiment):
        self.experiment = experiment
        self.prometheus_url = published_url("prometheus", 9090)
        self.write_url = self.prometheus_url + "/api/v1/write"
        self.grafana = published_url("grafana", 3000)
        self.started_ms = int(time.time() * 1000)

    @property
    def grafana_url(self):
        options = urlencode({"var-experiment": self.experiment, "from": self.started_ms, "to": "now"})
        return f"{self.grafana}/d/{DASHBOARD}?{options}"

    def query(self, expr, at=None):
        params = {"query": expr}
        if at is not None:
            params["time"] = at
        result = read_json(self.prometheus_url + "/api/v1/query?" + urlencode(params))
        return result["data"]["result"]

    def labels(self, variant, round_id):
        if variant not in {"A", "B"} or not re.fullmatch(r"[0-9]+", str(round_id)):
            raise ValueError("Expected variant A/B and a numeric round ID.")
        return {"experiment": self.experiment, "variant": variant, "round_id": str(round_id)}

    def selector(self, variant, round_id):
        return "{" + ",".join(f"{key}={json.dumps(value)}"
                              for key, value in self.labels(variant, round_id).items()) + "}"

    @contextmanager
    def observe(self, env, variant, round_id, *, require_histogram=False):
        labels = self.labels(variant, round_id)
        # Scale tests publish Actuator on its own connector; earlier fixtures share the app port.
        port = int(env.get("REPORT_LOAD_MONITOR_PORT") or env["REPORT_LOAD_BACKEND_PORT"])
        if not 1 <= port <= 65535:
            raise ValueError("Invalid disposable backend port.")
        path = TARGETS / f"{self.experiment}-{variant}-{round_id}.json"
        target = [{"targets": [f"host.docker.internal:{port}"], "labels": labels}]
        temporary = path.with_suffix(".tmp")
        temporary.write_text(json.dumps(target), encoding="utf-8")
        temporary.replace(path)
        selector = self.selector(variant, round_id)
        try:
            # Require samples from the current port, including a counter baseline before release.
            expected_metrics = ["max", "active", "pending", "acquire_seconds_count"]
            if require_histogram:
                expected_metrics += ["usage_seconds_count", "usage_seconds_sum", "usage_seconds_max", "timeout_total"]
            prefix = "hikaricp_connections_"
            names = "|".join(prefix + name for name in expected_metrics)
            selection = selector[:-1] + f',__name__=~"{names}"' + "}"

            def ready():
                # Keep __name__: count_over_time removes it and merges unrelated Hikari gauges.
                rows = self.query(f"{selection}[5s]")
                ready_names = {row["metric"]["__name__"] for row in rows if len(row["values"]) >= 2}
                if ready_names != {prefix + name for name in expected_metrics}:
                    return False
                if require_histogram:
                    bucket = selector[:-1] + ',le="0.01"}'
                    return bool(self.query(f"count_over_time({prefix}acquire_seconds_bucket{bucket}[5s]) >= 2"))
                return True

            wait_for(ready, f"Prometheus did not collect the required Hikari baselines on port {port}. "
                     "Check the Docker host gateway, scrape config and test-only acquire SLO buckets.")
            yield
            def observed(metric):
                return self.query(f"last_over_time(k6_stt_mixed_{metric}{selector}[10m])")

            wait_for(lambda: observed("save_attempts_total"),
                     f"k6 STT attempts missing from Prometheus: {labels}", timeout=12)
            for scope in ("save", "burst"):
                successes = observed(f"{scope}_success_total")
                if any(float(row["value"][1]) > 0 for row in successes):
                    wait_for(lambda: observed(f"{scope}_ms_p95"),
                             f"k6 had successful {scope} samples but no latency series: {labels}", timeout=12)
            if require_histogram and any(float(row["value"][1]) > 0 for row in observed("save_success_total")):
                wait_for(lambda: observed("stt_acquire_ms_p95"),
                         f"STT saves succeeded but no checkout timing reached Prometheus: {labels}", timeout=12)
        finally:
            path.unlink(missing_ok=True)

    def dashboard_window(self, variant, round_id, start, end):
        query = urlencode({"var-experiment": self.experiment, "var-variant": variant,
                           "var-round_id": round_id, "from": start, "to": end})
        return f"{self.grafana}/d/{DASHBOARD}?{query}"

    def measure_lifecycle(self, variant, round_id, start_ms, end_ms):
        """Hikari across any interval, including report preparation, generation and completion."""
        return self._measure(variant, round_id, start_ms, end_ms, burst=False)

    def measure_window(self, variant, round_id, start_ms, end_ms):
        """Hikari over the foreground workload with the 15–20 second poll burst."""
        return self._measure(variant, round_id, start_ms, end_ms, burst=True)

    def _measure(self, variant, round_id, start_ms, end_ms, *, burst):
        duration = int(end_ms - start_ms)
        if duration <= 0:
            raise ValueError("Invalid measurement window.")
        selector = self.selector(variant, round_id)
        # Only in-window scrapes enter the counter deltas, so initialization spikes are excluded.
        match = 'hikaricp_connections_(active|max|pending|acquire_seconds_(max|sum|count|bucket)|usage_seconds_(max|sum|count)|timeout_total)'
        vector = self.query(selector[:-1] + f',__name__=~"{match}"' + "}[" + str(duration) + "ms]", end_ms / 1000)
        samples = {}
        ambiguous = set()
        pools = set()
        for series in vector:
            labels = series["metric"]
            name = labels["__name__"].removeprefix("hikaricp_connections_")
            pools.add(labels.get("pool", ""))
            if "le" in labels:
                name = "bucket:" + labels["le"]
            if name in samples:
                ambiguous.add(name)
            samples[name] = {round(ts * 1000): float(value) for ts, value in series["values"]
                             if math.isfinite(float(value))}
        # The experiment targets one application pool. Never merge a second pool's measurements.
        for name in ambiguous:
            del samples[name]

        required = {"max", "active", "pending", "acquire_seconds_max", "acquire_seconds_sum", "acquire_seconds_count"}
        extended = {"usage_seconds_max", "usage_seconds_sum", "usage_seconds_count", "timeout_total"}
        up = self.query(f"up{selector}[{duration}ms]", end_ms / 1000)
        health = {round(ts * 1000): float(value) for series in up for ts, value in series["values"]}
        successful = {ts for ts, value in health.items() if value == 1}
        complete = successful.intersection(*(samples.get(name, {}) for name in required))
        extended_complete = complete.intersection(*(samples.get(name, {}) for name in extended))
        expected = max(1, duration // 1000)

        def gauge(name):
            return [value for ts, value in samples.get(name, {}).items() if start_ms < ts <= end_ms]

        def peak(name, scale=1):
            values = gauge(name)
            return max(values) * scale if values else None

        def counter_edges(names):
            common = set.intersection(*(set(samples.get(name, {})) for name in names))
            inside = sorted(ts for ts in common if start_ms < ts <= end_ms)
            if len(inside) < 2:
                return None
            # Restarted counters cannot provide a delta for the whole interval.
            if any(any(samples[name][left] > samples[name][right] for left, right in zip(inside, inside[1:]))
                   for name in names):
                return None
            return inside[0], inside[-1]

        def change(name, edges):
            return samples[name][edges[1]] - samples[name][edges[0]] if edges else None

        def timer(prefix):
            count_name, sum_name = prefix + "_count", prefix + "_sum"
            edges = counter_edges([count_name, sum_name])
            count, seconds = change(count_name, edges), change(sum_name, edges)
            return count, seconds * 1000 / count if count else None, edges

        acquire_count, acquire_mean, acquire_edges = timer("acquire_seconds")
        usage_count, usage_mean, _ = timer("usage_seconds")
        active_values = gauge("active")
        pending = [ts for ts in complete if samples["pending"][ts] > 0]
        saturated = [ts for ts in complete if samples["max"][ts] > 0 and samples["active"][ts] >= samples["max"][ts]]

        bucket_keys = sorted((name for name in samples if name.startswith("bucket:")),
                             key=lambda name: float(name[7:]))
        hist_count = None
        p95_upper = None
        above = {}
        if bucket_keys:
            hist_edges = counter_edges(["acquire_seconds_count", *bucket_keys])
            hist_count = change("acquire_seconds_count", hist_edges)
            for name in bucket_keys:
                upper = float(name[7:])
                count = change(name, hist_edges)
                if hist_count is not None and upper in (0.01, 0.1):
                    above[upper] = hist_count - count
                if hist_count and p95_upper is None and math.isfinite(upper) and count >= hist_count * 0.95:
                    p95_upper = upper * 1000

        result = {"measuredDashboard": self.dashboard_window(variant, round_id, start_ms, end_ms),
                  "durationMs": duration, "poolNames": sorted(pools), "poolMax": peak("max"),
                  "peakActive": peak("active"), "meanActive": sum(active_values) / len(active_values) if active_values else None,
                  "peakPending": peak("pending"), "pendingScrapes": len(pending), "saturatedScrapes": len(saturated),
                  "acquireCount": acquire_count, "acquireMeanMs": acquire_mean,
                  "acquireCounterIntervalMs": list(acquire_edges) if acquire_edges else None,
                  "acquireWindowMaxMs": peak("acquire_seconds_max", 1000),
                  "acquireHistogramCount": hist_count, "acquireP95UpperBoundMs": p95_upper,
                  "acquiresOver10ms": above.get(0.01), "acquiresOver100ms": above.get(0.1),
                  "usageCount": usage_count, "usageMeanMs": usage_mean, "usageWindowMaxMs": peak("usage_seconds_max", 1000),
                  "timeouts": change("timeout_total", counter_edges(["timeout_total"])),
                  "scrapes": len(health), "successfulScrapes": len(successful), "expectedScrapes": expected,
                  "completeScrapes": len(complete), "extendedCompleteScrapes": len(extended_complete),
                  "coverageSufficient": len(complete) >= 0.90 * expected,
                  "extendedCoverageSufficient": len(extended_complete) >= 0.90 * expected and hist_count is not None,
                  "missingHikariSeries": sorted(required - samples.keys())}
        if burst:
            burst_start, burst_end = start_ms + 15_000, min(end_ms, start_ms + 20_000)
            complete_burst = sum(burst_start <= ts < burst_end for ts in complete)
            result.update(voteBurstDashboard=self.dashboard_window(variant, round_id, burst_start, burst_end),
                          expectedVoteBurstScrapes=5, completeVoteBurstScrapes=complete_burst)
            result["coverageSufficient"] &= complete_burst >= 4
            result["extendedCoverageSufficient"] &= sum(burst_start <= ts < burst_end for ts in extended_complete) >= 4
        return result


@contextmanager
def mixed_monitor(output, experiment_id):
    if not re.fullmatch(r"[A-Za-z0-9_.-]{1,120}", experiment_id):
        raise ValueError("Invalid monitoring experiment ID.")
    TARGETS.mkdir(parents=True, exist_ok=True)
    subprocess.run([*COMPOSE, "up", "-d"], check=True)
    monitor = MixedMonitor(experiment_id)
    wait_for(lambda: read_json(monitor.prometheus_url + "/api/v1/status/flags")["data"].get(
        "web.enable-remote-write-receiver") == "true", "Prometheus remote-write receiver unavailable.")
    def extended_scrape_config_loaded():
        config = read_json(monitor.prometheus_url + "/api/v1/status/config")["data"]["yaml"]
        return "usage_seconds_" in config and "|bucket)" in config

    # Compose up does not reload bind-mounted configuration in an existing Prometheus process.
    if not extended_scrape_config_loaded():
        subprocess.run([*COMPOSE, "kill", "--signal", "SIGHUP", "prometheus"], check=True)
        wait_for(extended_scrape_config_loaded, "Prometheus did not load the Hikari usage and bucket series.")
    wait_for(lambda: read_json(monitor.grafana + f"/api/dashboards/uid/{DASHBOARD}")["dashboard"]["uid"] == DASHBOARD,
             "Grafana dashboard was not provisioned.")
    print(f"Grafana: {monitor.grafana_url}", flush=True)
    try:
        yield monitor
    finally:
        # Keep the dedicated stack and TSDB volume for reviewing completed and interrupted experiments.
        end_ms = int(time.time() * 1000) + 1000
        link = monitor.grafana_url.replace("to=now", f"to={end_ms}")
        (Path(output) / "monitoring.json").write_text(json.dumps({
            "dashboard": link, "prometheus": monitor.prometheus_url,
            "experiment": experiment_id, "from": monitor.started_ms, "to": end_ms,
        }, indent=2) + "\n", encoding="utf-8")
