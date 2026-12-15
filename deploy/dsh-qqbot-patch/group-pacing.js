/**
 * 群聊节奏中间件（本地补丁，2026-12-15；原插件 dsh-qqbot 0.5.6 没有节奏/额度/延迟能力）。
 *
 * 目标（与 qq-agent 的「小汐」一致，两个机器人各算各的）：
 *  - 回机主：不用 @；@ 或叫名字（知夏/姐姐/小夏）必回；普通消息按间隔（默认 6s）+ 少量"不想回/在忙"随机；
 *    不占自主额度。群聊回复前随机延迟（默认 3~10s，从最新触发消息到达算起）。
 *  - 回妹妹（机器人消息）：45s 冷却 + 30 分钟机主活跃窗口 + 没被点名时 50% 概率 + 每小时随机 0~10 条自主额度。
 *  - 40% 概率在回复里顺口叫妹妹（给提示词追加一句"这轮可以顺口叫上小汐"；直接写名字，不用 @）。
 *  - 私聊后 30% 概率去群里"告状"：把机主私聊原话截一段发给妹妹看（消耗当小时自主额度）。
 *  - 群里出现 @知夏/@小汐 等文本时，出站把 @ 去掉（不用平台 @ 也能触发，因为两人都收全量消息）。
 *
 * 配置来自 cordis.patch.yml 的 im-qqbot.config.groupPacing（见 config.js）。
 */

/** 每个群的节奏状态（与 outbound 的延迟/冒烟共用） */
const states = new Map();
/** 待发送延迟：key = "group:<openid>" → 目标发送时间戳；outbound 发第一条群消息前等它 */
const pendingDelays = new Map();
/** 最近一条私聊用户消息：openid → { text, at }；用于私聊后的群内"告状" */
const lastPrivateTexts = new Map();

// %O = 对用户的称呼（默认「哥哥」），%s = 私聊原话摘录
const CHIME_TEMPLATES = [
    '小汐～%O刚私聊我：「%s」…… 你说他是不是在逗我。',
    '小汐，%O刚私聊我「%s」，你猜他什么意思？',
    '跟小汐说一声：%O刚私聊我「%s」，我先记下了。',
    '小汐，%O刚才私聊我「%s」——你怎么看？',
];

/** 同一条消息 id 的确定性哈希（与 qq-agent 的 Java 版算法一致：h = h*31 + code，31 位掩码，%100） */
function replyRoll(messageId) {
    let h = 0;
    for (const ch of String(messageId ?? '')) {
        h = (Math.imul(h, 31) + ch.codePointAt(0)) & 0x7fffffff;
    }
    return h % 100;
}

/** 「姐姐」作为称呼直接叫知夏；排除「我姐姐/你姐姐/他姐姐/她姐姐」这类说别人姐姐的用法 */
const SISTER_SELF_RE = /(?<![我你他她])姐姐/;

function num(value, fallback) {
    const n = Number(value);
    return Number.isFinite(n) ? n : fallback;
}

function pacingOptions(config) {
    const raw = config?.groupPacing;
    const p = raw && typeof raw === 'object' ? raw : {};
    return {
        enabled: p.enabled !== false,
        replyCooldownSeconds: Math.max(0, Math.min(120, num(p.replyCooldownSeconds, 6))),
        replyDelayMinSeconds: Math.max(0, Math.min(30, num(p.replyDelayMinSeconds, 3))),
        replyDelayMaxSeconds: Math.max(0, Math.min(60, num(p.replyDelayMaxSeconds, 10))),
        // 普通消息的"不想回"：不是随机掷骰，而是按消息 id 哈希确定性跳过（与 qq-agent 对齐：小汐保底总回，知夏按哈希 65% 加入）
        joinPercent: Math.max(0, Math.min(100, num(p.joinPercent, 65))),
        hourlyQuotaMin: Math.max(0, Math.min(20, num(p.hourlyQuotaMin, 0))),
        hourlyQuotaMax: Math.max(0, Math.min(20, num(p.hourlyQuotaMax, 10))),
        botCooldownSeconds: Math.max(0, Math.min(600, num(p.botCooldownSeconds, 45))),
        humanWindowMinutes: Math.max(0, Math.min(1440, num(p.humanWindowMinutes, 30))),
        botChancePercent: Math.max(0, Math.min(100, num(p.botChancePercent, 50))),
        privateChimePercent: Math.max(0, Math.min(100, num(p.privateChimePercent, 30))),
        callSisterChancePercent: Math.max(0, Math.min(100, num(p.callSisterChancePercent, 40))),
        ownerTitle: typeof p.ownerTitle === 'string' && p.ownerTitle.trim() !== '' ? p.ownerTitle.trim() : '哥哥',
        groupOpenid: typeof p.groupOpenid === 'string' ? p.groupOpenid : '',
    };
}

function stateFor(groupOpenid, options) {
    let state = states.get(groupOpenid);
    if (state === undefined) {
        state = {
            lastHumanAt: 0,
            lastHumanReplyAt: 0,
            lastBotReplyAt: 0,
            hourKey: '',
            hourQuota: 0,
            hourUsed: 0,
        };
        states.set(groupOpenid, state);
    }
    const now = new Date();
    const hourKey = `${now.getFullYear()}-${now.getMonth() + 1}-${now.getDate()}#${now.getHours()}`;
    if (state.hourKey !== hourKey) {
        const span = Math.max(0, options.hourlyQuotaMax - options.hourlyQuotaMin) + 1;
        state.hourQuota = options.hourlyQuotaMin + Math.floor(Math.random() * span);
        state.hourUsed = 0;
        state.hourKey = hourKey;
    }
    return state;
}

function groupKeyOf(msg) {
    const gid = msg?.groupOpenid ?? msg?.groupId;
    return gid ? String(gid) : '';
}

function isBotMessage(msg) {
    return msg?.senderIsBot === true || msg?.author?.isBot === true;
}

/** 这条群消息是不是在叫机器人（@ / 叫名字） */
function isDirect(msg, content, appId, names) {
    if (msg?.rawEventType === 'GROUP_AT_MESSAGE_CREATE') {
        return true;
    }
    if (Array.isArray(msg?.mentions) && msg.mentions.some((m) => m?.is_you === true)) {
        return true;
    }
    if (appId) {
        if (content.includes(`<@!${appId}>`) || content.includes(`<@${appId}>`)) {
            return true;
        }
    }
    if (SISTER_SELF_RE.test(content)) {
        return true;
    }
    for (const name of names) {
        if (name && content.includes(name)) {
            return true;
        }
    }
    return false;
}

function delaySeconds(options) {
    const min = Math.max(0, options.replyDelayMinSeconds);
    const max = Math.max(min, options.replyDelayMaxSeconds);
    if (max <= 0) {
        return 0;
    }
    return min + Math.floor(Math.random() * (max - min + 1));
}

function planDelay(groupOpenid, options) {
    const seconds = delaySeconds(options);
    if (seconds > 0) {
        pendingDelays.set(`group:${groupOpenid}`, Date.now() + seconds * 1000);
    }
}

/** 出站发第一条群消息前调用：等到"随机延迟"目标时间（生成耗时自动抵扣） */
export async function waitForReplyDelay(target) {
    if (!target || target.scope !== 'group' || !target.targetId) {
        return;
    }
    const key = `group:${target.targetId}`;
    const deadline = pendingDelays.get(key);
    if (deadline === undefined) {
        return;
    }
    pendingDelays.delete(key);
    const wait = deadline - Date.now();
    if (wait > 0) {
        await new Promise((resolve) => setTimeout(resolve, wait));
    }
}

/**
 * 私聊回合结束：按概率生成一条去群里的"告状"（引用机主私聊原话，最多 36 字）。
 *
 * @returns {{groupOpenid: string, text: string}|undefined}
 */
export function planPrivateChime(config, openid) {
    const options = pacingOptions(config);
    if (!options.enabled || !openid) {
        return undefined;
    }
    const percent = options.privateChimePercent;
    if (percent <= 0 || Math.random() * 100 >= percent) {
        return undefined;
    }
    const groupOpenid = options.groupOpenid
        || (Array.isArray(config?.access?.groupAllow) ? config.access.groupAllow[0] : '')
        || '';
    if (!groupOpenid) {
        return undefined;
    }
    const state = stateFor(groupOpenid, options);
    if (state.hourUsed >= state.hourQuota) {
        return undefined;
    }
    state.hourUsed++;
    const record = lastPrivateTexts.get(openid);
    const excerpt = gossipExcerpt(record?.text ?? '');
    const template = CHIME_TEMPLATES[Math.floor(Math.random() * CHIME_TEMPLATES.length)];
    return { groupOpenid, text: template.replace('%O', options.ownerTitle).replace('%s', excerpt) };
}

function gossipExcerpt(text) {
    const flat = String(text ?? '')
        .replace(/\[历史消息[^\]]*\]/g, ' ')
        .replace(/\s+/g, ' ')
        .trim();
    if (flat === '') {
        return '（他刚跟我聊了会儿）';
    }
    return flat.length <= 36 ? flat : `${flat.slice(0, 36)}…`;
}

/** 中间件本体：放 contentSanitizer 之后（内容已清洗、@ 标记已剥） */
export function groupPacing(config) {
    const options = pacingOptions(config);
    const appId = config?.appId ?? '';
    const selfNames = ['知夏', '小夏'];
    const sisterNames = ['小汐', '知汐', '妹妹', '笨鱼'];

    return async (ctx, next) => {
        let passed = false;
        try {
            const msg = ctx.message;
            if (!msg) {
                await next();
                return;
            }
            const now = Date.now();
            // 私聊：只记录机主原话（给"私聊后去群里告状"用），不做节奏限制
            if (msg.kind === 'c2c') {
                const openid = msg.senderId ?? msg.author?.id;
                if (openid && !isBotMessage(msg)) {
                    lastPrivateTexts.set(String(openid), { text: msg.content ?? '', at: now });
                }
                passed = true;
                await next();
                return;
            }
            if (msg.kind !== 'group' || !options.enabled) {
                passed = true;
                await next();
                return;
            }
            const groupOpenid = groupKeyOf(msg);
            if (!groupOpenid) {
                passed = true;
                await next();
                return;
            }
            const content = String(msg.content ?? '');
            const state = stateFor(groupOpenid, options);
            const bot = isBotMessage(msg);

            if (!bot) {
                // 人类消息：刷新活跃时间；决定这轮要不要接
                state.lastHumanAt = now;
                const direct = isDirect(msg, content, appId, selfNames);
                if (!direct) {
                    // 普通消息：按消息 id 哈希确定性决定这轮要不要加入（65% 加入、35% "高冷/在忙"不接）；
                    // 同一条消息小汐那边用同一哈希算法，保证"至少有一个人回"（小汐永远保底）。
                    if (replyRoll(msg.messageId) >= options.joinPercent) {
                        ctx.stop?.('group-pacing:roll-skip');
                        return;
                    }
                    // 回哥哥的间隔只看"上次回哥哥"——回妹妹的话不拖慢回哥哥
                    const cooldown = options.replyCooldownSeconds;
                    if (cooldown > 0 && state.lastHumanReplyAt > 0 && now - state.lastHumanReplyAt < cooldown * 1000) {
                        ctx.stop?.('group-pacing:cooldown');
                        return;
                    }
                }
                state.lastHumanReplyAt = now;
                planDelay(groupOpenid, options);
                // 40% 概率给提示词塞一句"这轮可以顺口叫上妹妹"（直接写名字，不用 @）
                const callChance = options.callSisterChancePercent;
                if (callChance > 0 && Math.random() * 100 < callChance) {
                    msg.content = `${content}\n\n【系统随机提示】这轮你可以顺口叫上妹妹小汐（直接写「小汐」或「妹妹」，黏一黏她、跟她说两句；不要写 @ 或任何 @ 标记）；不叫也行。`;
                }
                passed = true;
                await next();
                return;
            }

            // 机器人消息（妹妹/姐姐）：回她要过冷却、在线窗口、未点名概率、每小时自主额度
            const humanWindow = options.humanWindowMinutes;
            if (humanWindow > 0) {
                if (state.lastHumanAt <= 0 || now - state.lastHumanAt > humanWindow * 60_000) {
                    ctx.stop?.('group-pacing:quiet');
                    return;
                }
            }
            const botCooldown = options.botCooldownSeconds;
            if (botCooldown > 0 && state.lastBotReplyAt > 0 && now - state.lastBotReplyAt < botCooldown * 1000) {
                ctx.stop?.('group-pacing:bot-cooldown');
                return;
            }
            if (state.hourUsed >= state.hourQuota) {
                ctx.stop?.('group-pacing:quota');
                return;
            }
            const direct = isDirect(msg, content, appId, selfNames)
                || sisterNames.some((name) => content.includes(name));
            if (!direct) {
                const chance = options.botChancePercent;
                if (chance <= 0 || Math.random() * 100 >= chance) {
                    ctx.stop?.('group-pacing:chance');
                    return;
                }
            }
            state.lastBotReplyAt = now;
            state.hourUsed++;
            planDelay(groupOpenid, options);
            passed = true;
            await next();
        }
        catch (error) {
            // 节奏中间件绝不能把正常消息弄丢：出错就放行
            try {
                ctx.log?.warn?.(`im-qqbot: groupPacing error, passthrough: ${error instanceof Error ? error.message : String(error)}`);
            }
            catch { /* ignore */ }
            if (!passed) {
                await next();
            }
        }
    };
}
