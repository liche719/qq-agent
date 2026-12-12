#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""统计系统提示词的体量（只读源码，不改任何东西）。

用法：python tools/measure-prompt.py

它数的是 `AgentPromptBuilder.build()` 里拼出来的**固定提示词**（不含人设、不含记忆块）：
字符数、行数、以及"还有没有编号规则"。改提示词前后各跑一次，就知道瘦了多少。
"""
import io
import os
import sys

PATH = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                    'src/main/java/com/liche/qqagent/agent/AgentPromptBuilder.java')


def java_literals(text):
    """从 Java 源码里抽出字符串字面量（够用的近似实现）。"""
    out = []
    i = 0
    while i < len(text):
        if text[i] == '"':
            i += 1
            buf = []
            while i < len(text):
                ch = text[i]
                if ch == '\\' and i + 1 < len(text):
                    nxt = text[i + 1]
                    buf.append({'n': '\n', 't': '\t', 'r': '\r'}.get(nxt, nxt))
                    i += 2
                    continue
                if ch == '"':
                    i += 1
                    break
                buf.append(ch)
                i += 1
            out.append(''.join(buf))
            continue
        i += 1
    return out


def main():
    source = io.open(PATH, encoding='utf-8').read()
    body = source[source.index('static String build('):source.index('static String memoryBlock(')]
    prompt = ''.join(java_literals(body))
    lines = [line for line in prompt.splitlines() if line.strip()]
    numbered = [line for line in lines if line.lstrip().split('.')[0].isdigit()]
    print('固定提示词字符数：', len(prompt))
    print('非空行数：', len(lines))
    print('编号规则条数：', len(numbered))
    print('分组标题：', [line for line in lines if line.startswith('##')])


if __name__ == '__main__':
    main()
    sys.exit(0)
