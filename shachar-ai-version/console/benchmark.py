"""Generate a seeded, fixed-rate GET/PUT workload against the local cluster."""

import argparse
from concurrent.futures import ThreadPoolExecutor, wait, FIRST_COMPLETED
import http.client
import json
import math
import random
import secrets
import threading
import time
from urllib.parse import urlsplit

from cluster import IDS, origin

_thread = threading.local()


def request(node, method, key, payload=None):
    if not hasattr(_thread, "connections"):
        _thread.connections = {}
    connections = _thread.connections
    if node not in connections:
        address = urlsplit(origin(node))
        connections[node] = http.client.HTTPConnection(address.hostname, address.port, timeout=2)
    connection = connections[node]
    start = time.perf_counter()
    try:
        connection.request(method, f"/kv/{key}", body=payload)
        response = connection.getresponse()
        response.read()
        status = response.status
    except (OSError, http.client.HTTPException):
        connection.close()
        status = 0
    return method, status, (time.perf_counter() - start) * 1000


def percentile(values, q):
    return round(values[math.ceil(len(values) * q) - 1], 3) if values else None


def run(*, nodes, rate=500, seconds=30, warmup=5, keys=128, size=1024, reads=80, concurrency=32):
    if (not nodes or any(node not in IDS for node in nodes) or not 1 <= rate <= 5000
            or not 1 <= seconds <= 600 or not 0 <= warmup <= 60 or not 1 <= keys <= 4096
            or not 0 <= size <= 4096 or not 0 <= reads <= 100 or not 1 <= concurrency <= 128):
        raise ValueError("workload parameters are outside demo limits")

    rng = random.Random(42)
    prefix = "load-" + secrets.token_hex(4)
    workload_keys = [f"{prefix}-{i}" for i in range(keys)]
    payload = b"x" * size
    seed = {}
    results = []
    unsent = {"GET": 0, "PUT": 0}

    def collect(done):
        results.extend(future.result() for future in done)

    def drive(pool, duration, measured):
        since = time.perf_counter()
        pending = set()
        for i in range(duration * rate):
            delay = since + i / rate - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
            done = {future for future in pending if future.done()}
            pending.difference_update(done)
            if measured:
                collect(done)
            method = "GET" if rng.randrange(100) < reads else "PUT"
            node, key = rng.choice(nodes), rng.choice(workload_keys)
            if len(pending) >= concurrency and measured:
                unsent[method] += 1
                continue
            if len(pending) >= concurrency:
                wait(pending, return_when=FIRST_COMPLETED)
            pending.add(pool.submit(request, node, method, key, payload if method == "PUT" else None))
        if pending:
            done, _ = wait(pending)
            if measured:
                collect(done)
        return time.perf_counter() - since

    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        for i, key in enumerate(workload_keys):
            seed_status = request(nodes[i % len(nodes)], "PUT", key, payload)[1]
            seed[seed_status] = seed.get(seed_status, 0) + 1
        drive(pool, warmup, False)
        elapsed = drive(pool, seconds, True)

    stats = {}
    for method in ("GET", "PUT"):
        rows = [(status, latency) for operation, status, latency in results if operation == method]
        statuses = {}
        for status, _ in rows:
            statuses[status] = statuses.get(status, 0) + 1
        latencies = sorted(latency for _, latency in rows)
        attempts = len(rows) + unsent[method]
        stats[method] = {
            "scheduled": attempts, "sent": len(rows), "unsent": unsent[method], "status_codes": statuses,
            "success_percent": round(100 * statuses.get(200, 0) / attempts, 3) if attempts else None,
            "p95_ms": percentile(latencies, .95), "p99_ms": percentile(latencies, .99),
        }
    combined = sorted(latency for _, _, latency in results)
    return {
        "requested_rate": rate, "completed_per_second": round(len(results) / elapsed, 2),
        "seconds": round(elapsed, 3), "nodes": list(nodes), "read_percent": reads, "keys": keys,
        "value_bytes": size, "seed_status_codes": seed, "p99_ms": percentile(combined, .99), **stats,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--nodes", choices=IDS, nargs="+", default=IDS[:5])
    parser.add_argument("--rate", type=int, default=500)
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--warmup", type=int, default=5)
    parser.add_argument("--keys", type=int, default=128)
    parser.add_argument("--size", type=int, default=1024)
    parser.add_argument("--reads", type=int, default=80)
    parser.add_argument("--concurrency", type=int, default=32)
    print(json.dumps(run(**vars(parser.parse_args())), indent=2))


if __name__ == "__main__":
    main()
