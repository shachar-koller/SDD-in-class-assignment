"""Authenticated browser console for the loopback Dynamo demo."""

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hmac
import json
from pathlib import Path
import threading
from urllib.error import HTTPError
from urllib.parse import parse_qs, quote, urlsplit
from urllib.request import Request, urlopen

import benchmark
from cluster import IDS, TOKEN, control, origin

STATIC = Path(__file__).parent
ASSETS = {"/": ("index.html", "text/html"), "/styles.css": ("styles.css", "text/css"),
          "/console.js": ("console.js", "text/javascript")}
NODE_ROUTES = {
    ("GET", "state"): ("GET", "/admin/state"),
    ("GET", "inspect"): ("GET", "/admin/key"),
    ("GET", "value"): ("GET", "/kv"),
    ("PUT", "value"): ("PUT", "/kv"),
    ("PUT", "fault"): ("PUT", "/admin/fault"),
    ("PUT", "membership"): ("PUT", "/admin/membership"),
    ("POST", "handoff"): ("POST", "/admin/handoff"),
    ("POST", "repair"): ("POST", "/admin/repair"),
}
WORKLOAD_FIELDS = {"rate", "seconds", "warmup", "keys", "size", "reads", "concurrency"}


class Console(ThreadingHTTPServer):
    workload = {"state": "idle"}
    workload_lock = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def reply(self, code, content, kind="application/json"):
        if not isinstance(content, bytes):
            content = json.dumps(content).encode()
        self.send_response(code)
        self.send_header("Content-Type", kind + "; charset=utf-8")
        self.send_header("Content-Length", str(len(content)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'")
        self.end_headers()
        self.wfile.write(content)

    def body(self):
        if self.headers.get("Transfer-Encoding"):
            raise ValueError("Transfer-Encoding is unsupported")
        size = int(self.headers.get("Content-Length", "0"))
        if not 0 <= size <= 65_536:
            raise ValueError("request body exceeds console limit")
        raw = self.rfile.read(size)
        data = json.loads(raw) if raw else {}
        if not isinstance(data, dict):
            raise ValueError("request body must be a JSON object")
        return data

    def do_GET(self):
        self.route()

    def do_POST(self):
        self.route()

    def do_PUT(self):
        self.route()

    def route(self):
        target = urlsplit(self.path)
        if self.command == "GET" and target.path in ASSETS:
            name, mime = ASSETS[target.path]
            self.reply(200, (STATIC / name).read_bytes(), mime)
            return
        auth = self.headers.get("Authorization", "").encode()
        if not hmac.compare_digest(auth, ("Bearer " + TOKEN).encode()):
            self.reply(401, {"error": "console token required"})
            return
        try:
            if self.command == "GET" and target.path == "/api/session":
                self.reply(200, {"nodes": IDS, "mode": self.server.mode, "origins": {node: origin(node) for node in IDS}})
            elif target.path == "/api/workload":
                self.workload()
            elif target.path.startswith("/api/node/"):
                self.node(target)
            else:
                self.reply(404, {"error": "unknown console endpoint"})
        except (ValueError, TypeError, KeyError) as exc:
            self.reply(400, {"error": str(exc)})
        except (OSError, RuntimeError) as exc:
            self.reply(502, {"error": str(exc)})

    def node(self, target):
        parts = target.path.split("/")
        if len(parts) != 5 or parts[3] not in IDS:
            self.reply(404, {"error": "unknown local node"})
            return
        node, action = parts[3:]
        if (self.command, action) == ("POST", "process"):
            args = self.body()
            if args.get("action") == "stop" and args.get("confirm") is not True:
                self.reply(400, {"error": "stopping a node requires confirmation"})
                return
            control(self.server.mode, args["action"], node)
            self.reply(200, {"node": node, "action": args["action"]})
            return
        if (self.command, action) not in NODE_ROUTES:
            self.reply(404, {"error": "unknown node operation"})
            return
        method, path = NODE_ROUTES[(self.command, action)]
        args = parse_qs(target.query)
        headers = {"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"}
        data = None
        if action == "state" and args.get("ring") == ["1"]:
            path += "?ring=1"
        if action == "inspect":
            path += "?key=" + quote(args["key"][0], safe="")
        if action == "value":
            path += "/" + quote(args["key"][0], safe="")
            if method == "PUT":
                body = self.body()
                data = body["value"].encode()
                headers["X-Dynamo-Context"] = body.get("context", "")
        elif method == "PUT":
            data = json.dumps(self.body()).encode()
        request = Request(origin(node) + path, data=data, headers=headers, method=method)
        try:
            response = urlopen(request, timeout=2)
        except HTTPError as exc:
            response = exc
        with response:
            self.reply(response.code, response.read(8 * 1024 * 1024))

    def workload(self):
        if self.command == "GET":
            with self.server.workload_lock:
                self.reply(200, self.server.workload)
            return
        if self.command != "POST":
            self.reply(405, {"error": "use GET or POST for workloads"})
            return
        options = self.body()
        nodes = options.pop("nodes", list(IDS[:5]))
        if (not isinstance(nodes, list) or not nodes or any(node not in IDS for node in nodes)
                or any(key not in WORKLOAD_FIELDS or type(value) is not int for key, value in options.items())):
            raise ValueError("invalid workload parameters")

        def execute():
            try:
                result = {"state": "complete", "result": benchmark.run(nodes=nodes, **options)}
            except (ValueError, OSError) as exc:
                result = {"state": "error", "error": str(exc)}
            with self.server.workload_lock:
                self.server.workload = result

        with self.server.workload_lock:
            if self.server.workload["state"] == "running":
                self.reply(409, {"error": "a workload is already running"})
                return
            self.server.workload = {"state": "running"}
        threading.Thread(target=execute, daemon=True).start()
        self.reply(202, {"state": "running"})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("native", "compose"), default="native")
    parser.add_argument("--port", type=int, default=8190)
    args = parser.parse_args()
    with Console(("127.0.0.1", args.port), Handler) as server:
        server.mode = args.mode
        print(f"Console listening on http://127.0.0.1:{args.port}", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
