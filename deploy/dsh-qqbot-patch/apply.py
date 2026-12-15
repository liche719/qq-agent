#!/usr/bin/env python3
"""给本地 dsh-qqbot 插件打「群聊节奏」补丁（本地补丁，2026-12-15）。

背景：@tencent-connect/dsh-qqbot 0.5.6 原生只有 requireMention / 提示词 / 队列，没有：
  - 群聊回复随机延迟（3~10s）
  - 回机主间隔 6s + 少量"不想回/在忙"随机 + @/叫名字必回
  - 回妹妹：45s 冷却 / 30min 机主活跃窗口 / 未点名 50% 概率 / 每小时随机 0~10 条自主额度
  - 40% 概率顺口叫妹妹（提示词随机提示）
  - 私聊后 30% 概率去群里"告状"（引用机主私聊原话 36 字）
本脚本把一个独立中间件 `lib/gateway/group-pacing.js` 写进插件，并做 3 处小接线：
  config.js（新增 groupPacing 配置 Schema）、gateway/middleware-setup.js（注册中间件）、
  transport/outbound.js（发送前等随机延迟、私聊回合结束触发群内冒泡）。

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

    # 备份（只在还没备份过或需要写入时做一次，放在 lib 下）
    backup_dir = os.path.join(lib, '.pacing-backup-' + time.strftime('%Y%m%d-%H%M%S'))
    changed = False
    for path in (config_js, middleware_js, outbound_js):
        text = read(path)
        if MARK not in text:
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
        schema = """    // LOCAL-PATCH: group-pacing（本地补丁，配置见工单/CHANGELOG；升级插件后重跑 apply.py）
    groupPacing: Schema.object({
        enabled: Schema.boolean().default(false).description('群聊节奏中间件开关'),
        replyCooldownSeconds: Schema.number().default(6).description('回机主的两次最小间隔(秒)'),
        replyDelayMinSeconds: Schema.number().default(3).description('群聊回复随机延迟下限(秒)'),
        replyDelayMaxSeconds: Schema.number().default(10).description('群聊回复随机延迟上限(秒)'),
        joinPercent: Schema.number().default(65).description('普通消息按消息id哈希加入的概率(%)；@/叫名字必回；小汐保底总回'),
        hourlyQuotaMin: Schema.number().default(0).description('每小时自主发言额度下限(条)'),
        hourlyQuotaMax: Schema.number().default(10).description('每小时自主发言额度上限(条)'),
        botCooldownSeconds: Schema.number().default(45).description('回妹妹的话两次最小间隔(秒)'),
        humanWindowMinutes: Schema.number().default(30).description('机主活跃窗口(分钟)'),
        botChancePercent: Schema.number().default(50).description('回妹妹的话没被点名时的概率(%)'),
        privateChimePercent: Schema.number().default(30).description('私聊后去群里告状的概率(%)'),
        callSisterChancePercent: Schema.number().default(40).description('每轮顺口叫妹妹的概率(%)'),
        ownerTitle: Schema.string().default('哥哥').description('对用户的称呼（告状模板/提示里用）'),
        groupOpenid: Schema.string().default('').description('冒泡发到哪个群(群 openid；留空用群白名单第一个)'),
    }).default({
        enabled: false,
        replyCooldownSeconds: 6,
        replyDelayMinSeconds: 3,
        replyDelayMaxSeconds: 10,
        joinPercent: 65,
        hourlyQuotaMin: 0,
        hourlyQuotaMax: 10,
        botCooldownSeconds: 45,
        humanWindowMinutes: 30,
        botChancePercent: 50,
        privateChimePercent: 30,
        callSisterChancePercent: 40,
        ownerTitle: '哥哥',
        groupOpenid: '',
    }).description('群聊节奏（本地补丁：延迟/额度/冷却/叫妹妹/私聊冒泡）'),
"""
        text = text.replace(anchor, anchor + schema, 1)
        write(config_js, text)
        print('patched config.js')
    else:
        print('config.js already patched')

    # 3) middleware-setup.js：注册中间件（contentSanitizer 之后）
    text = read(middleware_js)
    if MARK not in text:
        anchor = "import { getHistoryStore, historyGroupKey } from \"../features/history-store.js\";\n"
        if anchor not in text:
            raise SystemExit('middleware-setup.js 导入锚点没找到，未修改。')
        text = text.replace(anchor, anchor + "import { groupPacing } from \"./group-pacing.js\"; // LOCAL-PATCH: group-pacing\n", 1)
        anchor2 = """    bot.use(contentSanitizer({
        parseFaceTags: true,
    }));
"""
        if anchor2 not in text:
            raise SystemExit('middleware-setup.js 中间件锚点没找到，未修改。')
        text = text.replace(anchor2, anchor2 + """    // LOCAL-PATCH: group-pacing —— 群聊节奏（回机主间隔/随机不回/@必回；回妹妹冷却/额度/概率；延迟；私聊告状）
    bot.use(groupPacing(config));
""", 1)
        write(middleware_js, text)
        print('patched middleware-setup.js')
    else:
        print('middleware-setup.js already patched')

    # 4) outbound.js：延迟 + 私聊冒泡
    text = read(outbound_js)
    if MARK not in text:
        anchor = 'import { parseEvent, extractTurnError, } from "./events.js";\n'
        if anchor not in text:
            raise SystemExit('outbound.js 导入锚点没找到，未修改。')
        text = text.replace(anchor, anchor + 'import { waitForReplyDelay, planPrivateChime, sanitizeOutboundText } from "../gateway/group-pacing.js"; // LOCAL-PATCH: group-pacing\n', 1)

        anchor2 = """    async send(target, text, tag) {
        const chunks = chunkMarkdownText(text, this.config.textChunkLimit);
"""
        if anchor2 not in text:
            raise SystemExit('outbound.js send 锚点没找到，未修改。')
        text = text.replace(anchor2, """    async send(target, text, tag) {
        // LOCAL-PATCH: group-pacing —— 群里第一条回复前等随机延迟（3~10s，从触发消息到达算起；生成耗时抵扣）
        if (tag !== 'group-chime') {
            try {
                await waitForReplyDelay(target);
            }
            catch { /* 延迟失败不影响发送 */ }
        }
        // LOCAL-PATCH: group-pacing —— 清掉模型偶尔写出的 <qqbot-at-user .../> / <@...> 原始标记
        text = sanitizeOutboundText(text);
        const chunks = chunkMarkdownText(text, this.config.textChunkLimit);
""", 1)

        anchor3 = """        void (async () => {
            await Promise.all([flushTask, pending]);
"""
        if anchor3 not in text:
            raise SystemExit('outbound.js finishTurn 锚点没找到，未修改。')
        text = text.replace(anchor3, """        void (async () => {
            await Promise.all([flushTask, pending]);
            // LOCAL-PATCH: group-pacing —— 私聊回合结束后，按概率去群里"告状"（引用机主私聊原话 36 字）
            try {
                if (plan !== undefined && plan.target?.scope === 'c2c') {
                    const chime = planPrivateChime(this.config, plan.target.targetId);
                    if (chime !== undefined) {
                        await this.send({ scope: 'group', targetId: chime.groupOpenid, forceProactive: true }, chime.text, 'group-chime');
                    }
                }
            }
            catch { /* 冒泡失败不影响私聊回复 */ }
""", 1)
        write(outbound_js, text)
        print('patched outbound.js')
    else:
        print('outbound.js already patched')

    print('done. 插件目录：', args.plugin_dir)


if __name__ == '__main__':
    main()
