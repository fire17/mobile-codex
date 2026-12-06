#!/usr/bin/env python3
"""CI probe for code mode on the app's runtime: one `codex exec` turn as codex<N> inside proot, against a local mock
Responses API whose model calls the code-mode `exec` tool (a custom_tool_call, like the device's gpt-6.2-sol),
which runs `tools.exec_command({cmd:"pwd"})` through `codex-code-mode-host`.

  C1: the tool result sent back to the model contains the real cwd (/home/codex<N>/work)
  C2: it does not contain "code-mode host is disabled" / "Code Mode is unavailable"

Usage: codemode-probe.py <asuser.sh> <n> <port>. Prints `C<k> (...): pass|fail` lines; never raises.
"""
import json
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ASUSER, N, PORT = sys.argv[1], sys.argv[2], int(sys.argv[3])
CWD = "/home/codex%s/work" % N
CODE = 'text((await tools.exec_command({cmd: "pwd"})).output)'
BODIES = []


def sse(events):
    return "".join("event: %s\ndata: %s\n\n" % (e["type"], json.dumps(e)) for e in events).encode()


def completed(rid):
    return {"type": "response.completed", "response": {"id": rid, "usage": {
        "input_tokens": 10, "input_tokens_details": None, "output_tokens": 5,
        "output_tokens_details": None, "total_tokens": 15}}}


class Mock(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        self.send_response(404)
        self.end_headers()

    def do_POST(self):
        n = int(self.headers.get("content-length") or 0)
        raw = self.rfile.read(n)
        try:
            BODIES.append(json.loads(raw))
        except Exception:
            BODIES.append({"raw": raw.decode(errors="replace")[:2000]})
        k = len(BODIES)
        rid = "resp_%d" % k
        if k == 1:   # the model calls the code-mode tool
            evs = [{"type": "response.created", "response": {"id": rid}},
                   {"type": "response.output_item.done",
                    "item": {"type": "custom_tool_call", "call_id": "call-cm-1", "name": "exec", "input": CODE}},
                   completed(rid)]
        else:
            evs = [{"type": "response.created", "response": {"id": rid}},
                   {"type": "response.output_item.done",
                    "item": {"type": "message", "role": "assistant", "id": "msg_%d" % k,
                             "content": [{"type": "output_text", "text": "done"}]}},
                   completed(rid)]
        body = sse(evs)
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def res(name, ok, detail=""):
    print("%s: %s%s" % (name, "pass" if ok else "fail", ("  (" + detail + ")") if detail else ""))
    sys.stdout.flush()


srv = ThreadingHTTPServer(("127.0.0.1", PORT), Mock)
threading.Thread(target=srv.serve_forever, daemon=True).start()
try:
    cmd = "cd $HOME/work && timeout 60 /usr/local/bin/codex exec --skip-git-repo-check -s danger-full-access 'print the working directory' </dev/null"
    p = subprocess.run(["bash", ASUSER, N, cmd], stdin=subprocess.DEVNULL, capture_output=True, timeout=75)
    out = (p.stdout + p.stderr).decode(errors="replace")
    print("codex exec rc=%s; output tail:" % p.returncode)
    print("\n".join(out.strip().splitlines()[-12:]))
    print("mock requests: %d" % len(BODIES))
    # the tool result the model got back: custom_tool_call_output for call-cm-1 in the 2nd request's input
    result = ""
    for b in BODIES[1:]:
        for it in b.get("input", []) if isinstance(b, dict) else []:
            if isinstance(it, dict) and it.get("type") == "custom_tool_call_output" and it.get("call_id") == "call-cm-1":
                o = it.get("output")
                result += o if isinstance(o, str) else json.dumps(o)
    print("tool result seen by the model: %r" % result[:400])
    tools = []
    if BODIES and isinstance(BODIES[0], dict):
        tools = [t.get("name") or t.get("type") for t in BODIES[0].get("tools", []) if isinstance(t, dict)]
    print("tools offered: %s" % tools[:20])
    res("C1 (code-mode exec -> tools.exec_command pwd returns the real cwd %s)" % CWD, CWD in result, result[:160])
    bad = "host is disabled" in (result + out) or "Code Mode is unavailable" in (result + out)
    res("C2 (no 'code-mode host is disabled' / 'Code Mode is unavailable')", bool(result) and not bad)
except Exception as e:
    print("probe error: %s" % str(e)[:400])
    res("C1 (code-mode exec -> tools.exec_command pwd returns the real cwd %s)" % CWD, False, "probe error")
finally:
    srv.shutdown()
