#!/usr/bin/env python3
"""给本地 dsh-qqbot 插件打「群聊节奏」补丁（本地补丁，2026-12-15/16 v7）。

背景：@tencent-connect/dsh-qqbot 0.5.6 原生只有 requireMention / 提示词 / 队列，没有：
  - 群聊发送节奏：随机延迟 3~10s、两条之间 6s、回小汐之间 45s（只推迟发送，不丢消息）
  - 「回不回由 LLM 决定」的提示注入：每条群消息都带 [提示]/[自主额度]/[在线]；不想回只输出 [不回]，出站识别后不发
  - 名字命中表（知夏/小夏/夏夏/同音/姐姐/你姐姐，排除 我姐姐…）只喂提示，真叫/只是提到由 LLM 判断
  - 40% 顺口叫妹妹（代码掷骰给提示）
  - 出站清洗 <qqbot-at-user .../> / <@...>；[不回] 识别
本脚本把一个独立中间件 `lib/gateway/group-pacing.js` 写进插件，并做 3 处小接线：
  config.js（新增 groupPacing 配置 Schema）、gateway/middleware-setup.js（注册中间件）、
  transport/outbound.js（发送前等延迟/清标记/识别 [不回]）。

可重复执行（幂等）；首次执行会在插件 lib 下留 `.pacing-backup-<时间戳>/` 备份。
插件升级后（npm/pnpm 重装覆盖 lib）重新执行本脚本即可；升级若改了下面锚点，脚本会报错并保留原文件不动。

用法：
  python deploy/dsh-qqbot-patch/apply.py
  # 或指定插件目录（默认 ~/.dsh/profiles/desktop/node_modules/@tencent-connect/dsh-qqbot）
  python deploy/dsh-qqbot-patch/apply.py --plugin-dir "C:/Users/xxx/.dsh/profiles/desktop/node_modules/@tencent-connect/dsh-qqbot"
"""
import argparse
import io
import os
import shutil
import time

HERE = os.path.dirname(os.path.abspath(__file__))
MARK = 'LOCAL-PATCH: group-pacing'


def read(path):
    return io.open(path, encoding='utf-8').read()


def write(path, text):
    io.open(path, 'w', encoding='utf-8', newline='\n').write(text)


GROUP_PACING_SCHEMA = """    // LOCAL-PATCH: group-pacing（本地补丁，配置见 CHANGELOG；升级插件后重跑 apply.py）
    groupPacing: Schema.object({
        enabled: Schema.boolean().default(false).description('群聊节奏中间件开关'),
        replyCooldownSeconds: Schema.number().default(6).description('两条群消息最小发送间隔(秒，只推迟发送)'),
        replyDelayMinSeconds: Schema.number().default(3).description('群聊回复随机延迟下限(秒)'),
        replyDelayMaxSeconds: Schema.number().default(10).description('群聊回复随机延迟上限(秒)'),
        botCooldownSeconds: Schema.number().default(45).description('回小汐时的最小发送间隔(秒，只推迟发送)'),
        hourlyQuotaMin: Schema.number().default(0).description('每小时自主额度下限(条，提示词软预算)'),
        hourlyQuotaMax: Schema.number().default(10).description('每小时自主额度上限(条，提示词软预算)'),
        humanWindowMinutes: Schema.number().default(30).description('在线/活跃窗口(分钟)：告诉你哥哥在不在线'),
        callSisterChancePercent: Schema.number().default(40).description('每轮顺口叫妹妹的提示概率(%)'),
        groupOpenid: Schema.string().default('').description('群 openid（私聊=在线刷新用；留空用群白名单第一个）'),
    }).default({
        enabled: false,
        replyCooldownSeconds: 6,
        replyDelayMinSeconds: 3,
        replyDelayMaxSeconds: 10,
        botCooldownSeconds: 45,
        hourlyQuotaMin: 0,
        hourlyQuotaMax: 10,
        humanWindowMinutes: 30,
        callSisterChancePercent: 40,
        groupOpenid: '',
    }).description('群聊节奏（本地补丁：延迟/额度提示/名字命中/顺口叫妹妹/[不回]）'),
"""


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--plugin-dir', default=os.path.expanduser(
        '~/.dsh/profiles/desktop/node_modules/@tencent-connect/dsh-qqbot'))
    args = parser.parse_args()
    lib = os.path.join(args.plugin_dir, 'lib')
    if not os.path.isdir(lib):
        raise SystemExit('找不到插件 lib 目录：' + lib)

    config_js = os.path.join(lib, 'config.js')
    middleware_js = os.path.join(lib, 'gateway', 'middleware-setup.js')
    outbound_js = os.path.join(lib, 'transport', 'outbound.js')
    pacing_js = os.path.join(lib, 'gateway', 'group-pacing.js')
    for path in (config_js, middleware_js, outbound_js):
        if not os.path.isfile(path):
            raise SystemExit('找不到文件：' + path)

    backup_dir = os.path.join(lib, '.pacing-backup-' + time.strftime('%Y%m%d-%H%M%S'))
    changed = False
    for path in (config_js, middleware_js, outbound_js):
        if MARK not in read(path):
            os.makedirs(backup_dir, exist_ok=True)
            shutil.copy2(path, os.path.join(backup_dir, os.path.basename(path)))
            changed = True
    if os.path.isdir(backup_dir) and not changed:
        shutil.rmtree(backup_dir, ignore_errors=True)

    # 1) 中间件文件
    write(pacing_js, read(os.path.join(HERE, 'group-pacing.js')))

    # 2) config.js：新增 groupPacing Schema（插在 showToolResults 后面）
    text = read(config_js)
    if MARK not in text:
        anchor = "    showToolResults: Schema.boolean().default(false).description('是否展示工具调用成功结果（错误始终展示）'),\n"
        if anchor not in text:
            raise SystemExit('config.js 锚点没找到（插件版本可能变了），未修改。')
        text = text.replace(anchor, anchor + GROUP_PACING_SCHEMA, 1)
        write(config_js, text)
        print('patched config.js')
    else:
        print('config.js already patched')

    # 3) middleware-setup.js：注册中间件（contentSanitizer 之后）
    text = read(middleware_js)
    if MARK not in text:
        anchor = 'import { getHistoryStore, historyGroupKey } from "../features/history-store.js";\n'
        if anchor not in text:
            raise SystemExit('middleware-setup.js 导入锚点没找到，未修改。')
        text = text.replace(anchor, anchor + 'import { groupPacing } from "./group-pacing.js"; // LOCAL-PATCH: group-pacing\n', 1)
        anchor2 = """    bot.use(contentSanitizer({
        parseFaceTags: true,
    }));
"""
        if anchor2 not in text:
            raise SystemExit('middleware-setup.js 中间件锚点没找到，未修改。')
        text = text.replace(anchor2, anchor2 + """    // LOCAL-PATCH: group-pacing —— 群聊节奏（延迟/额度提示/名字命中；回不回交给 LLM）
    bot.use(groupPacing(config));
""", 1)
        write(middleware_js, text)
        print('patched middleware-setup.js')
    else:
        print('middleware-setup.js already patched')

    # 4) outbound.js：延迟 + 清洗 + [不回] 识别
    text = read(outbound_js)
    if MARK not in text:
        anchor = 'import { parseEvent, extractTurnError, } from "./events.js";\n'
        if anchor not in text:
            raise SystemExit('outbound.js 导入锚点没找到，未修改。')
        text = text.replace(anchor, anchor + 'import { waitForReplyDelay, sanitizeOutboundText, isSilentReply } from "../gateway/group-pacing.js"; // LOCAL-PATCH: group-pacing\n', 1)

        anchor_buffer = """    appendChunk(sessionId, plan, text) {
        let buffer = this.buffers.get(sessionId);
"""
        if anchor_buffer not in text:
            raise SystemExit('outbound.js appendChunk 锚点没找到，未修改。')
        text = text.replace(anchor_buffer, """    appendChunk(sessionId, plan, text) {
        // LOCAL-PATCH: group-pacing —— 群聊绝不走 stream buffer：buffer.flush() 会直接 bot.sendMarkdown，
        // 绕过 waitForReplyDelay / isSilentReply / sanitizeOutboundText（群聊回复实测走的是这条路）。
        // 群聊统一走 onMessage → this.send()，补丁才生效。
        if (plan?.target?.scope === 'group') {
            return;
        }
        let buffer = this.buffers.get(sessionId);
""", 1)

        anchor2 = """    async send(target, text, tag) {
        const chunks = chunkMarkdownText(text, this.config.textChunkLimit);
"""
        if anchor2 not in text:
            raise SystemExit('outbound.js send 锚点没找到，未修改。')
        text = text.replace(anchor2, """    async send(target, text, tag) {
        // LOCAL-PATCH: group-pacing —— 群聊里 LLM 选择不回（整条只有 [不回] 等标记）→ 不发出去
        if (target?.scope === 'group' && isSilentReply(text)) {
            this.logger.debug(`im-qqbot: ${tag} skipped (silent reply)`);
            return;
        }
        // LOCAL-PATCH: group-pacing —— 等随机延迟 + 最小发送间隔（只推迟，不丢消息；生成耗时抵扣）
        try {
            await waitForReplyDelay(target);
        }
        catch { /* 延迟失败不影响发送 */ }
        // LOCAL-PATCH: group-pacing —— 清掉模型偶尔写出的 <qqbot-at-user .../> / <@...> 原始标记
        text = sanitizeOutboundText(text);
        if (!text) {
            this.logger.debug(`im-qqbot: ${tag} skipped (empty after sanitize)`);
            return;
        }
        const chunks = chunkMarkdownText(text, this.config.textChunkLimit);
""", 1)
        write(outbound_js, text)
        print('patched outbound.js')
    else:
        print('outbound.js already patched')

    print('done. 插件目录：', args.plugin_dir)


if __name__ == '__main__':
    main()
