"""用假的服务器把真实节点进程跑一遍：验证 poll → 执行 → 回传，以及越界路径被拒。

不依赖 MySQL/Redis/Spring，也不需要 LLM：只测节点这一个进程的行为。
"""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.stdout.reconfigure(encoding="utf-8", errors="replace")


def safe(text):
    """Windows 控制台是 GBK，节点日志里可能有 UTF-8 的替换字符——打印前先降到能显示的字符集。"""
    return str(text).encode(sys.stdout.encoding or "utf-8", "replace").decode(sys.stdout.encoding or "utf-8",
                                                                            "replace")

TOKEN = "smoke-token"
ROOT = tempfile.mkdtemp(prefix="dn_root_")
with open(os.path.join(ROOT, "note.txt"), "w", encoding="utf-8") as f:
    f.write("第一行\n第二行\n")
os.makedirs(os.path.join(ROOT, "sub"), exist_ok=True)

TASKS = [
    {"capability": "list_dir", "arguments": {"path": ROOT, "maxEntries": "50"}},
    {"capability": "read_text_file", "arguments": {"path": os.path.join(ROOT, "note.txt"), "maxBytes": "4096"}},
    # 越界：必须被节点自己拒绝，而不是执行
    {"capability": "list_dir", "arguments": {"path": os.path.dirname(ROOT)}},
]

results = []
state = {"index": 0}
done = threading.Event()
lock = threading.Lock()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _json(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.headers.get("X-Agent-Device-Token") != TOKEN:
            self._json(401, {"message": "bad token"})
            return
        length = int(self.headers.get("Content-Length") or 0)
        body = json.loads(self.rfile.read(length) or b"{}")
        if self.path == "/api/device/poll":
            with lock:
                index = state["index"]
                state["index"] += 1
            if index < len(TASKS):
                task = dict(TASKS[index])
                task["requestId"] = f"req-{index}"
                task["deadlineMillis"] = int(time.time() * 1000) + 20000
                self._json(200, task)
            else:
                self.send_response(204)
                self.end_headers()
            return
        if self.path == "/api/device/result":
            with lock:
                results.append(body)
                if len(results) >= len(TASKS):
                    done.set()
            self._json(200, {"accepted": True})
            return
        self._json(404, {"message": "unknown"})


server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
port = server.server_address[1]
threading.Thread(target=server.serve_forever, daemon=True).start()

env = dict(os.environ)
env.update({
    "SERVER_URL": f"http://127.0.0.1:{port}",
    "DEVICE_TOKEN": TOKEN,
    "DEVICE_ROOTS": ROOT,
})
node = subprocess.Popen(
    ["java", "tools/device-node/DeviceNode.java"],
    cwd=os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
    env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")

ok = done.wait(90)
node.terminate()
try:
    out = node.communicate(timeout=10)[0]
except subprocess.TimeoutExpired:
    node.kill()
    out = ""

print("=" * 60)
print("节点输出：")
print(safe(out.strip()[:2000]))
print("=" * 60)

problems = []
if not ok:
    problems.append(f"90 秒内没收到全部 {len(TASKS)} 条结果")

by_id = {r.get("requestId"): r for r in results}
listing = by_id.get("req-0", {})
reading = by_id.get("req-1", {})
escape = by_id.get("req-2", {})

if listing.get("ok") is not True:
    problems.append(f"list_dir 失败：{listing}")
elif "note.txt" not in (listing.get("content") or ""):
    problems.append("list_dir 结果里没有 note.txt")
if reading.get("ok") is not True:
    problems.append(f"read_text_file 失败：{reading}")
elif "第二行" not in (reading.get("content") or ""):
    problems.append("read_text_file 没读到文件内容")
if escape.get("ok") is not False:
    problems.append(f"越界路径没有被拒绝：{escape}")
elif "不在允许访问的目录内" not in (escape.get("error") or ""):
    problems.append(f"越界错误的文案不对：{escape.get('error')}")

print("逐条结果：")
for item in results:
    status = "OK  " if item.get("ok") else "拒绝"
    detail = (item.get("content") or item.get("error") or "").replace("\n", " ⏎ ")[:90]
    print(safe(f"  {item.get('requestId')}  {status}  {detail}"))

print()
if problems:
    print("失败：")
    for p in problems:
        print(safe("  - " + p))
else:
    print("全部通过：列目录 / 读文件 / 越界拒绝")

shutil.rmtree(ROOT, ignore_errors=True)
server.shutdown()
raise SystemExit(1 if problems else 0)
