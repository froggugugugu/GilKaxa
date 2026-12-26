#!/usr/bin/env python3
"""実サーバーの XCUITest(T55)用の操作口。ホストで動き、シミュレータの中のテストから HTTP で呼ばれる。

  POST /server/new    新しい gilkaxad(一時ボリューム・固定の一時ポート。tailscale なし)を起動し、
                      初代管理者の招待トークンを差し替えて、招待 QR の文字列を返す  {"invite": "gkx://invite?..."}
  POST /server/stop   今のサーバーを止める(ボリュームとポートはそのまま。オフラインの再現)
  POST /server/start  止めたサーバーを同じボリューム・ポートで起動し直す

招待トークンの差し替えは T39(shared/sync の DockerServer.kt)と同じ: 1 回目の起動で SQLite を作らせ、止めて
`invite.token_hash` を SHA-256(テストが決めたトークン)に書き換え、起動し直す。
終了(SIGTERM / SIGINT)で、作ったコンテナとボリュームをすべて消す。名前は gkx-uitest-* 。

使い方: uitest-server-control.py <待ち受けポート> <サーバーのイメージ>
"""
import hashlib
import json
import re
import secrets
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PY_IMAGE = "python:3.13.1-slim-bookworm"
LOCK = threading.Lock()
CREATED = {"containers": [], "volumes": []}
CURRENT = {}


def sh(*cmd, timeout=120):
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    if r.returncode != 0:
        raise RuntimeError(f"失敗({r.returncode}): {' '.join(cmd[:3])}\n{(r.stdout + r.stderr)[:2000]}")
    return r.stdout + r.stderr


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def tcp_open(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.5):
            return True
    except OSError:
        return False


def wait_until(seconds, cond):
    end = time.time() + seconds
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.3)
    return False


def new_server(image):
    suffix = secrets.token_hex(4)
    name = f"gkx-uitest-{suffix}"
    port = free_port()
    sh("docker", "volume", "create", name)
    CREATED["volumes"].append(name)
    sh("docker", "create", "--name", name, "-p", f"127.0.0.1:{port}:8443",
       "-e", "GILKAXA_LISTEN_ADDR=:8443", "-e", "GILKAXA_PUBLIC_HOST=127.0.0.1", "-v", f"{name}:/data", image)
    CREATED["containers"].append(name)
    sh("docker", "start", name)
    logs = {"text": ""}

    def ready():
        logs["text"] = sh("docker", "logs", name)
        return all(k in logs["text"] for k in ("SPKI 指紋", "サーバー ID", "初回接続 QR"))

    if not wait_until(60, ready):
        raise RuntimeError("起動ログが期待どおりにならない:\n" + logs["text"][:2000])
    fp = re.search(r"SPKI 指紋\s*:\s*(\S+)", logs["text"]).group(1)
    sid = re.search(r"サーバー ID\s*:\s*([0-9a-f]{32})", logs["text"]).group(1)
    sh("docker", "stop", "-t", "20", name)
    token = secrets.token_urlsafe(32)
    sh("docker", "run", "--rm", "--user", "65532:65532", "-v", f"{name}:/data", PY_IMAGE, "python", "-c",
       "import sqlite3,sys;c=sqlite3.connect('/data/gilkaxa.db');"
       "n=c.execute(\"UPDATE invite SET token_hash=? WHERE role='admin' AND used_at IS NULL\",(bytes.fromhex(sys.argv[1]),)).rowcount;"
       "c.commit();sys.exit(0 if n==1 else 3)",
       hashlib.sha256(token.encode()).hexdigest())
    start_container(name, port)
    q = urllib.parse.quote
    url = f"https://127.0.0.1:{port}/"
    invite = f"gkx://invite?v=1&u={q(url, safe='')}&fp={q(fp, safe='')}&sid={sid}&t={token}&r=admin"
    CURRENT.update(name=name, port=port)
    return invite


# サーバーが待ち受けを始めたときに出すログ(server/cmd/gilkaxad/main.go)
SERVING_LOG = "待受を開始しました"


def start_container(name, port):
    """コンテナを起こし、サーバーが要求を受け始めるまで待つ。

    ポートが開いたかどうかでは待たない: 公開したポートは、コンテナが起きた時点で Docker が開く(中のサーバーが待ち受ける前)。
    待ち受け開始のログの行が、起こす前より増えたことで待つ(docker start はログを前の起動の分も残す)。
    """
    served_before = sh("docker", "logs", name).count(SERVING_LOG)  # 止まっているあいだに数える
    sh("docker", "start", name)
    last = {"text": ""}

    def serving():
        last["text"] = sh("docker", "logs", name)
        return last["text"].count(SERVING_LOG) > served_before and tcp_open(port)

    if not wait_until(60, serving):
        raise RuntimeError("サーバーが待ち受けを始めない:\n" + last["text"][-2000:])


def cleanup(*_):
    for c in CREATED["containers"]:
        subprocess.run(["docker", "rm", "-f", c], capture_output=True)
    for v in CREATED["volumes"]:
        subprocess.run(["docker", "volume", "rm", "-f", v], capture_output=True)
    CREATED["containers"].clear()
    CREATED["volumes"].clear()


class Handler(BaseHTTPRequestHandler):
    image = ""

    def reply(self, status, body):
        data = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        try:
            with LOCK:
                if self.path == "/server/new":
                    self.reply(200, {"invite": new_server(self.image)})
                elif self.path == "/server/stop":
                    sh("docker", "stop", "-t", "5", CURRENT["name"])
                    self.reply(200, {"stopped": CURRENT["name"]})
                elif self.path == "/server/start":
                    start_container(CURRENT["name"], CURRENT["port"])
                    self.reply(200, {"started": CURRENT["name"]})
                else:
                    self.reply(404, {"error": "not_found"})
        except Exception as e:  # テストに理由を返す
            self.reply(500, {"error": str(e)})

    def log_message(self, fmt, *args):
        sys.stderr.write("uitest-server-control: " + (fmt % args) + "\n")


def main():
    port, Handler.image = int(sys.argv[1]), sys.argv[2]
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)

    def stop(*_):
        threading.Thread(target=server.shutdown).start()

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    try:
        server.serve_forever()
    finally:
        cleanup()


if __name__ == "__main__":
    main()
