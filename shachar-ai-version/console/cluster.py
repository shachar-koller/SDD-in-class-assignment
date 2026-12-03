"""Manage the local demo processes. A stopped console leaves nodes running."""

import argparse
import contextlib
import fcntl
import os
from pathlib import Path
import shutil
import secrets
import subprocess
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / ".local"
BINARY = ROOT / "bin" / "dynamo"
IDS = tuple(f"n{i}" for i in range(1, 7))
TOKEN = os.environ.get("ADMIN_TOKEN", "local-demo-token")
BASE_PORT = int(os.environ.get("DYNAMO_LOCAL_BASE_PORT", "8180"))
CONTROL_DIR = LOCAL / f"native-{BASE_PORT}"


def origin(node):
    if node not in IDS:
        raise ValueError("unknown local node")
    return f"http://127.0.0.1:{BASE_PORT + int(node[1:])}"


def ready(node):
    try:
        with urllib.request.urlopen(origin(node) + "/healthz", timeout=0.2):
            return True
    except OSError:
        return False


@contextlib.contextmanager
def cluster_lock():
    LOCAL.mkdir(exist_ok=True)
    with (LOCAL / "process.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def send_control(node, token, method="GET"):
    headers = {"Authorization": "Bearer " + token}
    request = urllib.request.Request(origin(node) + "/_local/control", headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=0.5) as response:
            return response.status == 204
    except OSError:
        return False


def native(action, node):
    origin(node)
    with cluster_lock():
        CONTROL_DIR.mkdir(mode=0o700, exist_ok=True)
        token_file = CONTROL_DIR / f"{node}.control"
        token = token_file.read_text() if token_file.exists() else ""
        if action == "stop":
            if not ready(node):
                return
            if not token or not send_control(node, token, "POST"):
                raise RuntimeError(f"{node} is running outside this local process manager")
            for _ in range(60):
                if not ready(node):
                    token_file.unlink(missing_ok=True)
                    return
                time.sleep(0.1)
            raise RuntimeError(f"{node} did not stop within six seconds")
        if ready(node):
            if token and send_control(node, token):
                return
            raise RuntimeError(f"Port for {node} already has a running service")
        if not BINARY.exists():
            raise RuntimeError("Build the local node with go build -o bin/dynamo ./cmd/dynamo")
        token = secrets.token_hex(32)
        fd = os.open(token_file, os.O_CREAT | os.O_WRONLY | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as file:
            file.write(token)
        log_path = CONTROL_DIR / f"{node}.log"
        env = dict(os.environ, NODE_ID=node, DATA_DIR=str(CONTROL_DIR / node),
                   LISTEN=origin(node)[7:], MEMBERS=",".join(f"{n}={origin(n)}" for n in IDS[:5]),
                   ADMIN_TOKEN=TOKEN, LOCAL_CONTROL_TOKEN=token)
        with log_path.open("ab") as log:
            process = subprocess.Popen([str(BINARY)], stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                                       env=env, start_new_session=True, cwd=ROOT)
        for _ in range(30):
            if send_control(node, token):
                return
            if process.poll() is not None:
                raise RuntimeError(f"{node} failed to start. See {log_path.relative_to(ROOT)}")
            time.sleep(0.1)
        raise RuntimeError(f"{node} did not become ready. See {log_path.relative_to(ROOT)}")


def control(mode, action, node):
    if node not in IDS or action not in {"start", "stop"}:
        raise ValueError("invalid process action")
    if mode == "native":
        native(action, node)
    else:
        docker = shutil.which("docker")
        if not docker:
            raise RuntimeError("Docker CLI is missing from PATH")
        command = [docker, "compose"]
        with cluster_lock():
            args = ["up", "-d", "--no-deps", node] if action == "start" else ["stop", node]
            try:
                result = subprocess.run(command + args, cwd=ROOT, capture_output=True, text=True, timeout=30)
            except subprocess.TimeoutExpired as exc:
                raise RuntimeError("Docker Compose did not finish within 30 seconds") from exc
        if result.returncode:
            raise RuntimeError(result.stderr.strip() or "Docker Compose command failed")
    print(f"admin {action} {node} ({mode})", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("start", "stop", "status"))
    parser.add_argument("nodes", nargs="*", choices=IDS, metavar="NODE")
    parser.add_argument("--mode", choices=("native", "compose"), default="native")
    args = parser.parse_args()
    nodes = args.nodes or (IDS if args.action != "start" else IDS[:5])
    for node in nodes:
        if args.action == "status":
            print(f"{node} {'listening' if ready(node) else 'offline'}")
        else:
            control(args.mode, args.action, node)


if __name__ == "__main__":
    main()
