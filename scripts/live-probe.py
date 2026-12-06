#!/usr/bin/env python3
"""CI probe for live streaming (notes: live-stream design): two clients on ONE `codex app-server --listen unix://`.

Runs on the CI host. Every Codex process runs inside the app's proot as the account user (via the asuser.sh
wrapper that the repro script writes). A local mock Responses API makes a real turn produce real streamed
deltas without any credentials.

  client A: initialize -> thread/start -> (later) turn/start
  client B: initialize -> thread/loaded/list -> thread/resume {threadId} -> must receive item/agentMessage/delta

Clients reach the socket through `codex app-server proxy` (stdio <-> control socket, cli/src/app_server_proxy.rs),
then do the WebSocket upgrade to ws://localhost/ themselves (RFC 6455 client framing, masked).
Prints `L<n> (...): pass|fail` lines; never raises.
"""
import base64
import json
import os
import queue
import struct
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ASUSER, N, PORT = sys.argv[1], sys.argv[2], int(sys.argv[3])
DELTAS = ["Hel", "lo from ", "the mock"]
REQUESTS = []


# ---------------------------------------------------------------- mock Responses API (SSE)
def sse(events):
    out = []
    for ev in events:  # same framing as core/tests/common/responses.rs sse()
        out.append("event: %s\ndata: %s\n\n" % (ev["type"], json.dumps(ev)))
    return "".join(out).encode()


class Mock(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        REQUESTS.append("GET " + self.path)
        self.send_response(404)
        self.end_headers()

    def do_POST(self):
        n = int(self.headers.get("content-length") or 0)
        self.rfile.read(n)
        REQUESTS.append("POST " + self.path)
        rid = "resp_%d" % len(REQUESTS)
        text = "".join(DELTAS)
        evs = [{"type": "response.created", "response": {"id": rid}},
               {"type": "response.output_item.added",
                "item": {"type": "message", "role": "assistant", "id": "msg_1", "content": [{"type": "output_text", "text": ""}]}}]
        evs += [{"type": "response.output_text.delta", "delta": d} for d in DELTAS]
        evs += [{"type": "response.output_item.done",
                 "item": {"type": "message", "role": "assistant", "id": "msg_1", "content": [{"type": "output_text", "text": text}]}},
                {"type": "response.completed", "response": {"id": rid, "usage": {
                    "input_tokens": 10, "input_tokens_details": None, "output_tokens": 5,
                    "output_tokens_details": None, "total_tokens": 15}}}]
        body = sse(evs)
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


srv = ThreadingHTTPServer(("127.0.0.1", PORT), Mock)
threading.Thread(target=srv.serve_forever, daemon=True).start()


# ---------------------------------------------------------------- WebSocket client over `codex app-server proxy`
class Client:
    def __init__(self, name):
        self.name = name
        cmd = "exec /usr/local/bin/codex app-server proxy"
        self.p = subprocess.Popen(["bash", ASUSER, N, cmd],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.q = queue.Queue()
        self.methods = []
        self.next_id = 0
        self.err = ""
        threading.Thread(target=self._stderr, daemon=True).start()

    def _stderr(self):
        for l in self.p.stderr:
            self.err += l.decode(errors="replace")

    def _read(self, n):
        b = b""
        while len(b) < n:
            c = self.p.stdout.read(n - len(b))
            if not c:
                raise EOFError("proxy closed")
            b += c
        return b

    def handshake(self):
        key = base64.b64encode(os.urandom(16)).decode()
        req = ("GET / HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
               "Sec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n" % key)
        self.p.stdin.write(req.encode())
        self.p.stdin.flush()
        head = b""
        while b"\r\n\r\n" not in head:
            c = self.p.stdout.read(1)
            if not c:
                raise EOFError("no upgrade response; proxy stderr: " + self.err.strip()[-300:])
            head += c
        status = head.split(b"\r\n", 1)[0].decode(errors="replace")
        if " 101 " not in status + " ":
            raise RuntimeError("upgrade refused: " + status)
        threading.Thread(target=self._frames, daemon=True).start()
        return status

    def _send_frame(self, op, payload):
        mask = os.urandom(4)
        n = len(payload)
        hdr = bytes([0x80 | op])
        if n < 126:
            hdr += bytes([0x80 | n])
        elif n < 65536:
            hdr += bytes([0x80 | 126]) + struct.pack(">H", n)
        else:
            hdr += bytes([0x80 | 127]) + struct.pack(">Q", n)
        body = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.p.stdin.write(hdr + mask + body)
        self.p.stdin.flush()

    def _frames(self):
        buf = b""
        try:
            while True:
                b0, b1 = self._read(2)
                op, n = b0 & 0x0F, b1 & 0x7F
                if n == 126:
                    n = struct.unpack(">H", self._read(2))[0]
                elif n == 127:
                    n = struct.unpack(">Q", self._read(8))[0]
                mask = self._read(4) if b1 & 0x80 else None
                data = self._read(n)
                if mask:
                    data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
                if op == 0x9:
                    self._send_frame(0xA, data)
                    continue
                if op == 0x8:
                    self.q.put(("closed", None))
                    return
                buf += data
                if not (b0 & 0x80):
                    continue
                msg, buf = buf, b""
                try:
                    j = json.loads(msg.decode())
                except Exception:
                    continue
                if "method" in j and "id" not in j:
                    self.methods.append(j["method"])
                self.q.put(("msg", j))
        except Exception as e:
            self.q.put(("closed", str(e)))

    def send(self, obj):
        self._send_frame(0x1, json.dumps(obj).encode())

    def call(self, method, params, timeout=30):
        self.next_id += 1
        rid = self.next_id
        self.send({"jsonrpc": "2.0", "id": rid, "method": method, "params": params})
        end = time.time() + timeout
        while time.time() < end:
            try:
                kind, j = self.q.get(timeout=end - time.time())
            except queue.Empty:
                break
            if kind == "closed":
                raise EOFError("closed: %s" % j)
            if j.get("id") == rid and ("result" in j or "error" in j):
                if "error" in j:
                    raise RuntimeError("%s: %s" % (method, j["error"]))
                return j["result"]
            if "id" in j and "method" in j:  # server -> client request (approvals): accept
                self.send({"jsonrpc": "2.0", "id": j["id"], "result": {"decision": "accept"}})
            self.pending.append(j)
        raise TimeoutError(method)

    pending = None

    def init(self):
        self.pending = []
        self.handshake()
        self.call("initialize", {"clientInfo": {"name": "mobile_codex", "title": "Mobile Codex", "version": "1"},
                                 "capabilities": {"experimentalApi": True}})
        self.send({"jsonrpc": "2.0", "method": "initialized"})

    def drain(self, until_method, timeout):
        """Collects notifications until one named until_method (or timeout)."""
        got = list(self.pending)
        self.pending = []
        end = time.time() + timeout
        if any(m.get("method") == until_method for m in got):
            return got
        while time.time() < end:
            try:
                kind, j = self.q.get(timeout=max(0.1, end - time.time()))
            except queue.Empty:
                break
            if kind == "closed":
                break
            got.append(j)
            if j.get("method") == until_method:
                break
        return got

    def close(self):
        try:
            self.p.kill()
        except Exception:
            pass


def res(name, ok, detail=""):
    print("%s: %s%s" % (name, "pass" if ok else "fail", ("  (" + detail + ")") if detail else ""))
    sys.stdout.flush()


results = {}
A = B = None
try:
    A = Client("A")
    try:
        A.init()
        results["L2"] = True
        res("L2 (codex%s connects to its own app-server socket through proot: WS upgrade + initialize)" % N, True)
    except Exception as e:
        res("L2 (codex%s connects to its own app-server socket through proot: WS upgrade + initialize)" % N, False, str(e)[:300])
        raise
    start = A.call("thread/start", {"cwd": "/home/codex%s/work" % N, "approvalPolicy": "never", "sandbox": "danger-full-access"})
    tid = (start.get("thread") or {}).get("id")
    print("client A thread/start -> %s" % tid)

    # a thread has no rollout until its first turn: a 2nd subscriber can only thread/resume after that
    # (0.174.0: "no rollout found for thread id"), so A runs turn 1 first, B joins, then A runs turn 2.
    A.call("turn/start", {"threadId": tid, "input": [{"type": "text", "text": "first"}]})
    A.drain("turn/completed", 60)
    B = Client("B")
    B.init()
    loaded = B.call("thread/loaded/list", {})
    print("client B thread/loaded/list -> %s" % json.dumps(loaded)[:300])
    B.call("thread/resume", {"threadId": tid})
    print("client B thread/resume ok")

    A.call("turn/start", {"threadId": tid, "input": [{"type": "text", "text": "say hello"}]})
    gotB = B.drain("turn/completed", 60)
    gotA = A.drain("turn/completed", 10)
    deltas = "".join((m.get("params") or {}).get("delta", "") for m in gotB if m.get("method") == "item/agentMessage/delta")
    methodsB = sorted(set(m.get("method") for m in gotB if m.get("method")))
    print("mock requests: %s" % REQUESTS)
    print("client B methods: %s" % methodsB)
    print("client A methods: %s" % sorted(set(m.get("method") for m in gotA if m.get("method"))))
    print("client B streamed text: %r" % deltas)
    res("L3 (second client B receives the live item/agentMessage/delta stream of A's turn)",
        "item/agentMessage/delta" in methodsB and deltas == "".join(DELTAS), "deltas=%r" % deltas)
    res("L3b (B sees the turn complete: turn/completed)", "turn/completed" in methodsB)
    res("L3c (B's thread/loaded/list includes A's thread)", tid is not None and tid in json.dumps(loaded))

    # L6: the Terminal shares the thread. The real TUI joins as `codex resume <tid> --remote unix://` in tmux (as the
    # app's TmuxEngine launches it); a turn TYPED in that TUI must stream into the chat client B.
    def sh(cmd, t=20):
        r = subprocess.run(["bash", ASUSER, N, cmd], stdin=subprocess.DEVNULL, capture_output=True, timeout=t)
        return (r.stdout + r.stderr).decode(errors="replace")
    TS = "/tmp/mc-tmux-%sp.sock" % N
    holder = subprocess.Popen(["bash", ASUSER, N, "exec tmux -S %s -f /dev/null -D" % TS],
                              stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(30):
            if "ok" in sh("tmux -S %s display -p ok 2>/dev/null || tmux -S %s list-sessions >/dev/null 2>&1 && echo ok" % (TS, TS), 10):
                break
            time.sleep(0.3)
        sh("tmux -S %s new-session -d -s tui -x 120 -y 40 \"/usr/local/bin/codex resume %s --remote unix:// 2>&1; echo TUI-EXITED rc=\\$?; sleep 30\"" % (TS, tid))
        pane = ""
        for _ in range(40):
            time.sleep(0.5)
            pane = sh("tmux -S %s capture-pane -p -t tui 2>&1" % TS, 10)
            low = pane.lower()
            if "trust" in low and "folder" in low:
                sh("tmux -S %s send-keys -t tui Enter" % TS, 10)
                continue
            if "TUI-EXITED" in pane or "Ask Codex" in pane or "for shortcuts" in pane or "\u203a " in pane:
                break
        typed = "typed in the terminal"
        sh("tmux -S %s send-keys -t tui -l '%s' && sleep 0.4 && tmux -S %s send-keys -t tui Enter" % (TS, typed, TS), 15)
        gotT = B.drain("turn/completed", 45)
        users = [((m.get("params") or {}).get("item") or {}) for m in gotT if m.get("method") in ("item/started", "item/completed")]
        users = [u for u in users if u.get("type") == "userMessage"]
        utext = " ".join(c.get("text", "") for u in users for c in (u.get("content") or []) if isinstance(c, dict))
        tdeltas = "".join((m.get("params") or {}).get("delta", "") for m in gotT if m.get("method") == "item/agentMessage/delta")
        print("TUI pane tail: %r" % "\n".join(pane.strip().splitlines()[-4:])[:300])
        print("B after TUI turn: user=%r deltas=%r methods=%s" % (utext[:80], tdeltas[:80], sorted(set(m.get("method") for m in gotT if m.get("method")))[:14]))
        res("L6 (a turn typed in the TUI --remote streams into the chat client: its user message + live deltas)",
            typed in utext and tdeltas == "".join(DELTAS), "user=%r deltas=%r" % (utext[:60], tdeltas[:40]))
        # L7/L8 (lock repro, Tami AC296512): while the server holds the thread, a 2nd owner -- the in-process TUI the
        # app used to start after returning from the background (`codex resume <tid>` without --remote) -- must get
        # Codex's "This conversation is open in another app" screen (= what LockScreen.shows detects), and the
        # HOLDERS scan (keep identical to LockScreen.HOLDERS) must name the server as the lock's holder.
        sh("tmux -S %s new-session -d -s dup -x 120 -y 40 \"/usr/local/bin/codex resume %s --no-daemon 2>&1; echo TUI-EXITED rc=\\$?; sleep 30\"" % (TS, tid))
        dpane = ""
        for _ in range(40):
            time.sleep(0.5)
            dpane = sh("tmux -S %s capture-pane -p -t dup 2>&1" % TS, 10)
            low = dpane.lower()
            if "trust" in low and "folder" in low:
                sh("tmux -S %s send-keys -t dup Enter" % TS, 10)
                continue
            if "open in another app" in low or "TUI-EXITED" in dpane:
                break
        print("dup TUI pane tail: %r" % "\n".join(dpane.strip().splitlines()[-5:])[:400])
        res("L7 (a 2nd in-process `codex resume` of a thread the server holds shows the lock screen)",
            "This conversation is open in another app" in dpane)
        HOLDERS = ("for p in /proc/[0-9]*; do q=${p#/proc/}; [ \"$q\" = \"$2\" ] && continue; "
                   "s=$(cat $p/stat 2>/dev/null); s=${s##*) }; set -- \"$1\" \"$2\" $s; sid=$6; set -- \"$1\" \"$2\"; [ \"$sid\" = \"$2\" ] && continue; "
                   "for f in $p/fd/*; do case \"$(readlink \"$f\" 2>/dev/null)\" in *thread-writer-locks/\"$1\".lock*) "
                   "echo \"$q $(tr '\\000' ' ' < $p/cmdline 2>/dev/null)\"; break;; esac; done; done 2>/dev/null")
        dpid = sh("tmux -S %s display -p -t dup '#{pane_pid}' 2>/dev/null" % TS, 10).strip()
        holders = sh("set -- '%s' '%s'; %s" % (tid, dpid, HOLDERS), 30)
        print("lock holders (skipping dup pane %s): %r" % (dpid, holders.strip()[:400]))
        res("L8 (HOLDERS names the app-server as the holder of the thread's writer lock)", "app-server" in holders)
    finally:
        try:
            sh("tmux -S %s kill-server 2>/dev/null" % TS, 10)
        except Exception:
            pass
        holder.kill()
except Exception as e:
    print("probe error: %s" % str(e)[:400])
    for c in (A, B):
        if c is not None and c.err:
            print("proxy %s stderr: %s" % (c.name, c.err.strip()[-400:]))
finally:
    for c in (A, B):
        if c is not None:
            c.close()
    srv.shutdown()
