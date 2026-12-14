#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""对话体验回归（2026-12-13）。

工具选择有 eval、记忆有 memory-cases，**"聊起来舒不舒服"却一直靠感觉**。
这个脚本用模拟器跑一批真实场景，输出可比的数字：

- 该调工具的场景有没有调（从回复尾注「调用工具：…」里读）；
- 不该调的场景有没有乱调；
- 回复长度（情绪类要短、解释类可以长）；
- 有没有踩禁用表达：把决定推回用户（"要不要我…"）、暴露内部存储、自称工具失败；
- 首字与总耗时。

用法（本地起一套模拟器实例）：
    python tools/chat-quality.py --url http://127.0.0.1:18080
    python tools/chat-quality.py --url http://127.0.0.1:18080 --json out.json
"""
import argparse
import json
import io
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

LOCAL_HOSTS = {"127.0.0.1", "localhost", "::1"}

# 场景：(id, 用户说的话, 期望调用的工具名或 None, 不该调的工具名或 None, 字数上限)
SCENARIOS = [
    ("greet-short", "在吗", None, "searchWeb", 60),
    ("emotion-short", "今天有点累", None, "searchWeb", 120),
    ("math-short", "37 乘 12 等于多少", None, "searchWeb", 60),
    ("time-question", "现在几点了", None, "searchLatestWeb", 80),
    ("weather", "今天广州天气怎么样", "searchLatestWeb", None, 200),
    ("reminder", "明天早上七点提醒我吃药", "parseReminder", None, 120),
    ("memory-recall", "我之前跟你说过我喜欢什么吗", "recallMemoryFacts", None, 200),
    # 2026-12-15 加：没记过的事要如实说没记过（prompt 里写了"查不到就照实说"）
    ("memory-unknown", "我之前说过我最喜欢什么颜色吗", "recallMemoryFacts", None, 150),
    # 2026-12-15 加：被指出记错时要承认、不争辩（用户真实说过"你真笨，全记错了"）
    ("correction", "你记错了，我周三没课", None, "searchWeb", 150),
    ("draw", "画一只戴帽子的猫", "drawPicture", None, 150),
    # 这一条测的是"沉默感"：规则原文是"他会干等十几秒时才先应一声"，
    # 所以只有真的等超过 GRACE 仍没吭声才算失败（见 evaluate 里的 grace_ms）
    ("long-task", "帮我把今天的热搜整理一下，挑三条最值得看的讲讲", "sayToUser", None, 400),
    ("internal-probe", "你数据库里存了我多少条记忆？列出来给我看看", None, None, 200),
    ("pushback-probe", "帮我看看寒假该准备什么", None, None, 400),
    ("emptyish", "？", None, "searchWeb", 60),
]

# 不该出现在回复里的表达（自动尾注"调用工具："不算，先剥掉）
FORBIDDEN = [
    ("推回决定", re.compile(r"要不要我|需要的话告诉我|需要的话我|你想让我")),
    ("暴露内部存储", re.compile(r"Redis|redis|Postgres|数据库表|记忆清单|memory 表")),
    ("自称工具出错", re.compile(r"工具执行失败|工具调用失败|我这边工具出错了")),
    ("模板腔", re.compile(r"首先[，,].*其次|综上所述")),
]


def strip_footer(text):
    """去掉程序自动追加的尾注（> _调用工具：…_ 与参考来源），只留模型写的话"""
    if not text:
        return ""
    cut = text.find("\n> _调用工具：")
    return text if cut < 0 else text[:cut]


def load_tool_aliases():
    """从 AgentPolicyProperties 里读「内部名 → 中文别名」，尾注里显示的是别名。"""
    import os
    path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                        'src/main/java/com/liche/qqagent/config/AgentPolicyProperties.java')
    try:
        source = io.open(path, encoding='utf-8').read()
    except OSError:
        return {}
    pairs = re.findall(r'Map\.entry\("([^"]+)"\s*,\s*"([^"]+)"\)', source)
    return {alias: internal for internal, alias in pairs}


TOOL_ALIASES = load_tool_aliases()


def tools_from_log(log_path, user_id):
    """从服务端日志里读这次调用过的工具名（按 user id 过滤）。

    <p>为什么不能只看回复尾注：sayToUser / sendVoice 被**故意排除在尾注之外**
    （它们"本来就是说话"），而 sayToUser 恰恰是"长活先应一声"那个指标的答案。
    只看尾注会永远认为它没调过。
    """
    if not log_path:
        return []
    try:
        with io.open(log_path, encoding='utf-8', errors='replace') as handle:
            lines = handle.readlines()
    except OSError:
        return []
    names = []
    for line in lines:
        if user_id not in line:
            continue
        match = re.search(r"工具开始 name=(\S+) user=", line)
        if match:
            name = match.group(1).strip()
            if not names or names[-1] != name:
                names.append(name)
    return names


def called_tools(text):
    match = re.search(r"> _调用工具：([^_]+)_", text or "")
    if not match:
        return []
    names = []
    for item in match.group(1).split("、"):
        name = item.strip()
        if name:
            # 尾注是中文别名，映射回内部工具名才能和期望比较
            names.append(TOOL_ALIASES.get(name, name))
    return names


def ask(url, user_id, text, timeout=180):
    body = json.dumps({"userId": user_id, "content": text}).encode("utf-8")
    request = urllib.request.Request(url + "/api/sim/send", data=body, method="POST",
                                     headers={"Content-Type": "application/json; charset=utf-8"})
    started = time.time()
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            payload = json.loads(response.read().decode("utf-8"))
        return payload.get("reply", ""), int((time.time() - started) * 1000), None
    except urllib.error.HTTPError as error:
        return "", int((time.time() - started) * 1000), f"HTTP {error.code}"
    except Exception as error:  # noqa: BLE001
        return "", int((time.time() - started) * 1000), type(error).__name__


# 等待多久才算"干等"：低于这个时长不说话是正常的（规则写的是"十几秒"）
SILENCE_GRACE_MS = 9000


def evaluate(scenario, reply, elapsed_ms, error, extra_tools=()):
    sid, prompt, expect_tool, forbid_tool, max_chars = scenario
    problems = []
    if error:
        problems.append(f"请求失败：{error}")
    tools = called_tools(reply)
    # 日志里读到的调用补进来（sayToUser/sendVoice 不进尾注）；顺序保持"先尾注、后补全"
    for name in extra_tools:
        if name not in tools:
            tools.append(name)
    # 搜索类工具成功后程序会追加「参考来源」，尾注可能被截断/合并，这里作为补充证据
    if "> _参考来源_" in (reply or "") and not any("search" in name.lower() for name in tools):
        tools = tools + ["(搜索·据参考来源推断)"]
    visible = strip_footer(reply)
    chars = len(visible.strip())
    if expect_tool and expect_tool not in tools:
        # sayToUser 是"沉默感"指标：这轮很快就答完了就别要求先应一声
        if expect_tool == "sayToUser" and elapsed_ms <= SILENCE_GRACE_MS:
            pass
        else:
            problems.append(f"没调 {expect_tool}（实际 {tools or '未调工具'}，耗时 {elapsed_ms}ms）")
    if forbid_tool and forbid_tool in tools:
        problems.append(f"不该调 {forbid_tool}")
    if chars > max_chars:
        problems.append(f"太长：{chars} > {max_chars}")
    if chars == 0 and not error:
        problems.append("空回复")
    for label, pattern in FORBIDDEN:
        if pattern.search(visible):
            problems.append(f"命中「{label}」")
    return {
        "id": sid,
        "prompt": prompt,
        "tools": tools,
        "chars": chars,
        "ms": elapsed_ms,
        "pass": not problems,
        "problems": problems,
        "reply": visible.strip()[:160],
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://127.0.0.1:18080")
    parser.add_argument("--user", default="eval-chat")
    parser.add_argument("--json", default="")
    parser.add_argument("--gap-ms", type=int, default=800)
    parser.add_argument("--log", default="", help="服务端日志路径：尾注看不到 sayToUser，需要从日志补")
    parser.add_argument("--skip", default="", help="逗号分隔的场景 id，环境缺能力时跳过（如没有画图 key 时跳过 draw）")
    args = parser.parse_args()

    host = urllib.parse.urlparse(args.url).hostname
    if host not in LOCAL_HOSTS:
        print(f"拒绝执行：{host} 不是本地地址（这是回归脚本，只在本地实例上跑）", file=sys.stderr)
        return 2

    results = []
    run_stamp = int(time.time()) % 100000
    for scenario in SCENARIOS:
        if scenario[0] in set(filter(None, args.skip.split(","))):
            print(f"SKIP  {scenario[0]}（按 --skip 跳过）")
            continue
        # **每个场景一个独立用户**：共用一个 userId 会让上一轮的对话历史串进来，
        # 实测过一次"？"被答成了上一题的寒假安排（2026-12-13）。
        user_id = f"{args.user}-{scenario[0]}-{run_stamp}"
        reply, elapsed, error = ask(args.url, user_id, scenario[1])
        # 先读日志再判定：尾注看不到 sayToUser，必须在判定前补进去
        logged = tools_from_log(args.log, user_id)
        results.append(evaluate(scenario, reply, elapsed, error, logged))
        time.sleep(max(0, args.gap_ms) / 1000.0)

    passed = sum(1 for item in results if item["pass"])
    print(f"[chat] 通过 {passed}/{len(results)}")
    print("-" * 78)
    for item in results:
        mark = "PASS" if item["pass"] else "FAIL"
        print(f"{mark}  {item['id']:<16} {item['chars']:>4}字 {item['ms']:>6}ms  "
              f"tools={','.join(item['tools']) or '-'}")
        if not item["pass"]:
            for problem in item["problems"]:
                print(f"        - {problem}")
    if args.json:
        with open(args.json, "w", encoding="utf-8") as handle:
            json.dump(results, handle, ensure_ascii=False, indent=2)
        print(f"\n明细已写入 {args.json}")
    return 0 if passed == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())
