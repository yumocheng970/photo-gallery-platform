#!/usr/bin/env python3
"""Closed-loop HTTP load used by scripts/rollout-test.sh (stdlib only).

Logs in once as the demo photographer, creates one album, then N worker threads loop until a stop file appears,
alternating:
  GET  /api/albums/{id}                    (read: JWT check + per-album authorization + DB read)
  POST /api/albums/{id}/photos/uploads     (write: DB insert + presigned URL; no S3 call)
Every request goes through the gateway on a NEW TCP connection (urllib sends Connection: close), so the host ->
gateway hop is re-routed per request; the gateway -> gallery-service hop uses the gateway's pooled keep-alive
connections. Results (one line per request) are written as JSON for the summary.

Env: API (default http://localhost:8080), DEMO_PASSWORD (required).
Args: <results.json> <stop-file> [threads]
"""
import json
import os
import sys
import threading
import time
import urllib.error
import urllib.request

API = os.environ.get("API", "http://localhost:8080")
TIMEOUT_S = 10


def request(method, path, token=None, body=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(API + path, data=data, method=method)
    if token:
        req.add_header("Authorization", "Bearer " + token)
    if body is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT_S) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def main():
    out_path, stop_file = sys.argv[1], sys.argv[2]
    threads = int(sys.argv[3]) if len(sys.argv) > 3 else 4
    status, body = request("POST", "/api/auth/login",
                           body={"username": "alice", "password": os.environ["DEMO_PASSWORD"]})
    if status != 200:
        sys.exit(f"login failed: HTTP {status}")
    token = json.loads(body)["accessToken"]
    status, body = request("POST", "/api/albums", token, {"title": "rollout test"})
    if status != 201:
        sys.exit(f"create album failed: HTTP {status}")
    album = json.loads(body)["id"]

    results = []
    lock = threading.Lock()

    def worker(n):
        i = 0
        while not os.path.exists(stop_file):
            i += 1
            if i % 2:
                op, method, path, payload = "read", "GET", f"/api/albums/{album}", None
            else:
                op, method, path = "write", "POST", f"/api/albums/{album}/photos/uploads"
                payload = {"filename": f"r{n}-{i}.jpg", "contentType": "image/jpeg", "sizeBytes": 1000}
            start = time.time()
            try:
                status, _ = request(method, path, token, payload)
                outcome = str(status)
            except Exception as e:  # connection refused/reset, timeout: the client saw a failure
                outcome = type(e).__name__ + ":" + str(getattr(e, "reason", e))[:80]
            with lock:
                results.append({"t": start, "ms": (time.time() - start) * 1000, "op": op, "outcome": outcome})

    pool = [threading.Thread(target=worker, args=(n,), daemon=True) for n in range(threads)]
    for t in pool:
        t.start()
    for t in pool:
        t.join()
    with open(out_path, "w") as f:
        json.dump({"album": album, "threads": threads, "results": results}, f)


if __name__ == "__main__":
    main()
