"""End-to-end tests against six real node processes and isolated disk state."""

import base64
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
IDS = [f"n{i}" for i in range(1, 7)]
TOKEN = "dynamo-integration-token"


def eventually(check, seconds=10):
    limit = time.monotonic() + seconds
    while time.monotonic() < limit:
        try:
            result = check()
            if result:
                return result
        except OSError:
            pass
        time.sleep(.05)
    raise AssertionError("condition did not converge: " + check.__name__)


def values(result):
    return {base64.b64decode(version["value"] or "") for version in result["versions"]}


class Cluster:
    def __init__(self, binary, directory, **overrides):
        self.binary = binary
        self.directory = directory
        sockets = [socket.socket() for _ in IDS]
        for listener in sockets:
            listener.bind(("127.0.0.1", 0))
        ports = [listener.getsockname()[1] for listener in sockets]
        self.origins = {node: f"http://127.0.0.1:{port}" for node, port in zip(IDS, ports)}
        for listener in sockets:
            listener.close()
        self.env = dict(os.environ, ADMIN_TOKEN=TOKEN, MEMBERS=",".join(
            f"{node}={self.origins[node]}" for node in IDS[:5]
        ), N="3", R="2", W="2", PEER_TIMEOUT="180ms", REQUEST_TIMEOUT="550ms",
            GOSSIP_PERIOD="200ms", HANDOFF_PERIOD="300ms", REPAIR_PERIOD="500ms")
        self.env.update(overrides)
        self.processes = {}

    def start(self, node):
        with (self.directory / f"{node}.log").open("ab") as log:
            self.processes[node] = subprocess.Popen([self.binary], stdout=log, stderr=log, env=dict(
                self.env, NODE_ID=node, DATA_DIR=str(self.directory / node),
                LISTEN=self.origins[node][7:],
            ))
        eventually(lambda: self.request(node, "/healthz")[0] == 200)

    def stop(self, node):
        process = self.processes.pop(node)
        process.kill()
        process.wait(5)

    def close(self):
        for node in list(self.processes):
            self.stop(node)

    def request(self, node, path, method="GET", body=None, *, context=None, auth=True):
        headers = {"Authorization": "Bearer " + TOKEN} if auth else {}
        if context:
            headers["X-Dynamo-Context"] = context
        if isinstance(body, dict):
            body = json.dumps(body).encode()
        request = Request(self.origins[node] + path, data=body, method=method, headers=headers)
        try:
            reply = urlopen(request, timeout=4)
        except HTTPError as exc:
            reply = exc
        with reply:
            content = reply.read()
            return reply.status, json.loads(content) if reply.headers.get_content_type() == "application/json" else content

    def put(self, node, key, value, context=None, code=200):
        status, result = self.request(node, "/kv/" + quote(key, safe=""), "PUT", value, context=context)
        assert status == code, (node, key, status, result)
        return result

    def get(self, node, key, code=200):
        status, result = self.request(node, "/kv/" + quote(key, safe=""))
        assert status == code, (node, key, status, result)
        return result

    def inspect(self, node, key):
        code, result = self.request(node, "/admin/key?key=" + quote(key, safe=""))
        assert code == 200, result
        return result

    def fault(self, node, blocked=(), latency=0):
        code, result = self.request(node, "/admin/fault", "PUT", {"blocked": list(blocked), "latency_ms": latency})
        assert code == 200, result

    def state(self, node):
        code, result = self.request(node, "/admin/state")
        assert code == 200, result
        return result


def exercise(cluster):
    c = cluster
    for node in IDS[:5]:
        c.start(node)
    assert c.request("n1", "/admin/state", auth=False)[0] == 401
    assert c.put("n1", "too-large", b"x" * 4097, code=413)["error"]
    assert c.put("n1", "bad-context", b"x", "???", code=400)["error"]
    assert c.get("n1", "absent", code=404)["versions"] == []
    binary = b"\x00\xff\xfe\n"
    key = "café/cart"
    assert len(c.put("n1", key, binary)["acknowledged"]) >= 2
    assert values(c.get("n2", key)) == {binary}
    assert values(c.get("n3", key)) == {binary}
    c.put("n5", "empty", b"")
    assert values(c.get("n4", "empty")) == {b""}
    print("Binary data, missing keys, validation and peer authentication", flush=True)

    key = "hint-demo"
    primary = c.inspect("n1", key)["owners"]
    target = primary[0]
    coordinator = primary[1]
    c.stop(target)
    ack = c.put(coordinator, key, b"hinted")["acknowledged"]
    holders = [node for node in ack if node not in primary]
    assert len(holders) == 1 and c.inspect(holders[0], key)["hint_targets"] == [target]
    holder = holders[0]
    c.stop(holder)
    c.start(holder)
    assert c.inspect(holder, key)["hint_targets"] == [target]
    assert values(c.get(coordinator, key)) == {b"hinted"}
    c.start(target)
    eventually(lambda: values(c.inspect(target, key)) == {b"hinted"} and not c.inspect(holder, key)["hint_targets"])
    print("Crash availability, durable hinted handoff and drain", flush=True)

    left, right = IDS[:2], IDS[2:5]
    for node in left:
        c.fault(node, right)
    for node in right:
        c.fault(node, left)
    key = "partition-cart"
    assert len(c.put(left[0], key, b"apple")["acknowledged"]) >= 2
    assert len(c.put(right[0], key, b"pear")["acknowledged"]) >= 2
    for node in IDS[:5]:
        c.fault(node)
    owners = c.inspect("n1", key)["owners"]
    eventually(lambda: all(values(c.inspect(node, key)) == {b"apple", b"pear"} for node in owners))
    siblings = c.get("n1", key)
    assert values(siblings) == {b"apple", b"pear"}
    c.put("n5", key, b"apple,pear", siblings["context"])
    assert values(c.get("n2", key)) == {b"apple,pear"}
    print("Partition writes, automatic replica convergence and client conflict resolution", flush=True)

    c.fault("n1", IDS[1:5])
    start = time.monotonic()
    result = c.put("n1", "isolated", b"uncertain", code=503)
    assert result["outcome"] == "unknown" and len(result["acknowledged"]) <= 1
    c.get("n1", "isolated", code=503)
    assert time.monotonic() - start < 1.5
    c.fault("n1", latency=300)
    assert c.put("n1", "slow-links", b"x", code=503)["outcome"] == "unknown"
    c.fault("n1")
    print("Unmet quorums, injected latency and bounded peer deadlines", flush=True)

    key = "repair-empty-db"
    target = c.inspect("n2", key)["owners"][0]
    bulk = [key] + [f"repair-{i}" for i in range(200) if target in c.inspect("n2", f"repair-{i}")["owners"]][:99]
    assert len(bulk) == 100
    with ThreadPoolExecutor(max_workers=12) as pool:
        list(pool.map(lambda item: c.put("n2", item, item.encode()), bulk))
    c.stop(target)
    shutil.rmtree(c.directory / target)
    start = time.monotonic()
    c.start(target)
    eventually(lambda: all(values(c.inspect(target, item)) == {item.encode()} for item in bulk))
    print(f"Digest-based recovery of 100 keys in {time.monotonic() - start:.2f}s without a client GET", flush=True)

    c.start("n6")
    assert c.get("n6", "inactive", code=503)["error"]
    keys = [f"move-{index}" for index in range(30)]
    with ThreadPoolExecutor(max_workers=12) as pool:
        list(pool.map(lambda key: c.put("n1", key, key.encode()), keys))
    status, _ = c.request("n1", "/admin/membership", "PUT", {
        "epoch": 1, "action": "add", "node": "n6", "url": c.origins["n6"],
    })
    assert status == 200
    eventually(lambda: all(c.state(node)["membership"]["epoch"] == 2 for node in IDS))
    moved = [key for key in keys if "n6" in c.inspect("n6", key)["owners"]]
    assert moved
    eventually(lambda: all(values(c.inspect("n6", key)) == {key.encode()} for key in moved))
    removal = {"epoch": 2, "action": "remove", "node": "n6", "confirm": False}
    assert c.request("n1", "/admin/membership", "PUT", removal)[0] == 400
    removal["confirm"] = True
    assert c.request("n1", "/admin/membership", "PUT", removal)[0] == 200
    eventually(lambda: all(c.state(node)["membership"]["epoch"] == 3 for node in IDS))
    assert c.get("n6", moved[0], code=503)["error"]
    assert values(c.get("n4", moved[0])) == {moved[0].encode()}
    code, metrics = c.request("n1", "/metrics")
    assert code == 200 and b"dynamo_request_seconds_bucket" in metrics and b"dynamo_membership_epoch 3" in metrics
    print("Live member addition, data movement, removal and emitted metrics", flush=True)


def exercise_single_ack(cluster):
    c = cluster
    for node in IDS[:5]:
        c.start(node)

    key = "read-repair-check"
    owners = c.inspect("n1", key)["owners"]
    source, *stale = owners
    status, _ = c.request(source, "/peer/value", "PUT", {
        "key": key, "versions": [{"value": "YQ==", "clock": {"test-actor": 1}}],
    })
    assert status == 401
    # The public PUT below is first isolated to one owner. Clearing the fault
    # before a GET leaves just one copy, with periodic anti-entropy disabled
    # for enough time to observe the foreground read-repair queue.
    c.fault(source, [node for node in IDS[:5] if node != source])
    assert c.put(source, key, b"a")["acknowledged"] == [source]
    assert all(not c.inspect(node, key)["versions"] for node in stale)
    c.fault(source)
    assert values(c.get("n1", key)) == {b"a"}
    eventually(lambda: all(values(c.inspect(node, key)) == {b"a"} for node in stale))

    isolated_key = next(f"outside-{i}" for i in range(50) if "n1" not in c.inspect("n1", f"outside-{i}")["owners"])
    c.fault("n1", IDS[1:5])
    assert c.put("n1", isolated_key, b"one-copy")["acknowledged"] == ["n1"]
    assert values(c.get("n1", isolated_key)) == {b"one-copy"}
    print("W=1 single-node operation, fallback quorum and asynchronous read repair", flush=True)


def main():
    with tempfile.TemporaryDirectory(prefix="dynamo-smoke-") as temp:
        directory = Path(temp)
        binary = directory / "dynamo"
        subprocess.run(["go", "build", "-o", binary, "./cmd/dynamo"], cwd=ROOT, check=True)
        c = Cluster(binary, directory)
        try:
            exercise(c)
        except BaseException:
            for log in sorted(directory.glob("*.log")):
                print(log.name, "\n".join(log.read_text().splitlines()[-12:]))
            raise
        finally:
            c.close()
        second = directory / "single_ack"
        second.mkdir()
        single = Cluster(binary, second, R="1", W="1", REPAIR_PERIOD="60s")
        try:
            exercise_single_ack(single)
        finally:
            single.close()
    print("All multi-process checks passed.")


if __name__ == "__main__":
    main()
