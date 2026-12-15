/**
 * 群聊节奏中间件（本地补丁，2026-12-15/16；原插件 dsh-qqbot 0.5.6 没有节奏/额度/延迟/名字识别能力）。
 *
 * v7（2026-12-16）：「回不回」交给 LLM，代码不再用概率/哈希/冷却/额度拦消息——每条消息都交给知夏的 LLM，
 * 由她决定回不回（不想回/不该她回就只输出 `[不回]`，出站识别后不发出去）。与 qq-agent 的小汐侧一致。
 *
 * 仍然由代码负责的：
 *  - 路由提示（喂给 LLM）：是不是 @ 了她 / 被谁 @ / 有没有提到她的名字（含同音错字/姐姐/你姐姐，排除 我姐姐…）/ 是不是小汐发的 /
 *    当前自主额度 / 哥哥在不在线 / 40% 顺口叫妹妹的随机提示。**只写提示，不决定回不回**。
 *  - 发送节奏（只推迟发送，不丢消息）：群里随机延迟 3~10s（从触发消息到达算，生成耗时抵扣）；
 *    两条群消息之间至少 6s；回小汐的消息之间至少 45s（botCooldownSeconds）。
 *  - 自主额度（每小时随机 0~10）：只作提示词里的"软预算"（回哥哥不占、主动找小汐/回小汐占）；
 *    机器人消息每交给 LLM 一次扣 1 条（额度为 0 不扣也不拦）。
 *  - 名字命中表、出站清洗（去 <qqbot-at-user .../> / <@...>）、[不回] 识别。
 *  - 私聊：只把"哥哥在私聊里说过话"记为在线（刷新群状态 lastHumanAt）；私聊消息照常回（不拦）。
 */
const states = new Map();
const pendingDelays = new Map();

// 知夏的称呼（「姐姐」类另外判断）；只作"可能提到/叫到"的候选，真叫还是只是提到由 LLM 判断
const ZHIXIA_NAMES = ['知夏', '小夏', '夏夏', '知下', '之夏', '至夏', '值夏', '知霞', '知侠'];
const ZHIXIA_OTHER_SISTER_RE = /(我|他|她|别人|人家)(的)?姐姐?/g;
const ZHIXIA_SISTER_RE = /姐姐|你姐/;

function zhixiaNamed(text) {
    const s = String(text ?? '').replace(ZHIXIA_OTHER_SISTER_RE, '');
    return ZHIXIA_NAMES.some((name) => s.includes(name)) || ZHIXIA_SISTER_RE.test(s);
}

const NAMED_HINT = '【提示】这条消息里出现了你的名字（或很像你名字的说法——可能是叫你，也可能只是提到你、跟别人聊到你、或打错成同音词）：如果是在叫你，就正常回应；如果只是提到你，就像偷偷冒个泡那样轻轻探个头（一两句、低存在感、别抢话、别打断他们聊天），也可以只输出 [不回]；不用问「你叫我吗」。';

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
        botCooldownSeconds: Math.max(0, Math.min(600, num(p.botCooldownSeconds, 45))),
        hourlyQuotaMin: Math.max(0, Math.min(20, num(p.hourlyQuotaMin, 0))),
        hourlyQuotaMax: Math.max(0, Math.min(20, num(p.hourlyQuotaMax, 10))),
        humanWindowMinutes: Math.max(0, Math.min(1440, num(p.humanWindowMinutes, 30))),
        callSisterChancePercent: Math.max(0, Math.min(100, num(p.callSisterChancePercent, 40))),
        groupOpenid: typeof p.groupOpenid === 'string' ? p.groupOpenid : '',
    };
}

function stateFor(groupOpenid, options) {
    let state = states.get(groupOpenid);
    if (state === undefined) {
        state = {
            lastHumanAt: 0,
            lastSendAt: 0,
            lastBotReplySentAt: 0,
            botStreak: 0,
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

/** 是否 @ 了知夏（平台 @ / is_you / 原始标记）；这是"确定在叫" */
function atDirect(msg, content, appId) {
    if (msg?.rawEventType === 'GROUP_AT_MESSAGE_CREATE') {
        return true;
    }
    if (Array.isArray(msg?.mentions) && msg.mentions.some((m) => m?.is_you === true)) {
        return true;
    }
    if (appId && (content.includes(`<@!${appId}>`) || content.includes(`<@${appId}>`))) {
        return true;
    }
    return false;
}

/** 这条消息 @ 了别人但没 @ 知夏 */
function atSomeoneElse(msg) {
    const mentions = Array.isArray(msg?.mentions) ? msg.mentions : [];
    if (mentions.length === 0) {
        return false;
    }
    const flagged = mentions.some((m) => m && typeof m.is_you === 'boolean');
    if (flagged) {
        return !mentions.some((m) => m?.is_you === true);
    }
    return true;
}

function delaySeconds(options) {
    const min = Math.max(0, options.replyDelayMinSeconds);
    const max = Math.max(min, options.replyDelayMaxSeconds);
    if (max <= 0) {
        return 0;
    }
    return min + Math.floor(Math.random() * (max - min + 1));
}

/** 记录"这一轮回复的目标发送时间 + 到点时是否要守互聊间隔（回小汐）" */
function planDelay(groupOpenid, options, fromBot) {
    const at = Date.now() + delaySeconds(options) * 1000;
    pendingDelays.set(`group:${groupOpenid}`, {
        at,
        cooldownMs: options.replyCooldownSeconds * 1000,
        botGapMs: fromBot ? options.botCooldownSeconds * 1000 : 0,
    });
}

/** 出站清洗：去掉模型偶尔写出的原始 @ 标记（QQ 不渲染，会直接漏成文本） */
export function sanitizeOutboundText(text) {
    if (typeof text !== 'string') {
        return text;
    }
    return text
        .replace(/<qqbot-at-user[^>]*>/g, '')
        .replace(/<@!?[^>]+>/g, '')
        // 半截的"不回"标记也别漏给用户（整条只有标记的情况由 isSilentReply 拦掉）
        .replace(/[\[【(（]\s*(不回|沉默|silent|skip|pass)\s*[\]】)）]/gi, '')
        .replace(/[ \t]{2,}/g, ' ')
        .replace(/ *\n */g, '\n')
        .trim();
}

/** 群聊「这轮选择不回」：整条只有 [不回] / 【不回】 / [SILENT] / [skip] 等标记 */
const SILENT_REPLY_RE = /^[\[【(（]\s*(不回|沉默|silent|skip|pass)\s*[\]】)）][。.!！~～\s]*$/i;
export function isSilentReply(text) {
    return SILENT_REPLY_RE.test(String(text ?? '').trim());
}

/**
 * 出站前调用：等随机延迟 + 6s 最小间隔 + 回小汐的 45s 最小间隔（只推迟发送，不丢消息）；
 * 生成耗时自动抵扣；回完记下 lastSendAt / lastBotReplySentAt。
 */
export async function waitForReplyDelay(target) {
    if (!target || target.scope !== 'group' || !target.targetId) {
        return;
    }
    const key = `group:${target.targetId}`;
    const entry = pendingDelays.get(key);
    pendingDelays.delete(key);
    const state = states.get(target.targetId);
    const now = Date.now();
    let deadline = entry?.at ?? 0;
    if (entry && state) {
        if (entry.cooldownMs > 0) {
            deadline = Math.max(deadline, state.lastSendAt + entry.cooldownMs);
        }
        if (entry.botGapMs > 0) {
            deadline = Math.max(deadline, state.lastBotReplySentAt + entry.botGapMs);
        }
    }
    const wait = deadline - now;
    if (wait > 0 && wait < 120_000) {
        await new Promise((resolve) => setTimeout(resolve, wait));
    }
    if (state) {
        state.lastSendAt = Date.now();
        if (entry && entry.botGapMs > 0) {
            state.lastBotReplySentAt = state.lastSendAt;
        }
    }
}

function quotaText(state) {
    const remaining = Math.max(0, state.hourQuota - state.hourUsed);
    return `本小时自主额度：已用 ${state.hourUsed}/${state.hourQuota}，还剩 ${remaining} 条（只算你主动找小汐/回小汐/自己开话题；回哥哥不占）`;
}

function onlineText(state, options) {
    if (state.lastHumanAt <= 0) {
        return '哥哥还没在群里出现过（可能不在）';
    }
    const minutes = Math.max(0, Math.floor((Date.now() - state.lastHumanAt) / 60_000));
    if (options.humanWindowMinutes > 0 && minutes > options.humanWindowMinutes) {
        return `哥哥已经 ${minutes} 分钟没动静了（可能不在）`;
    }
    return `哥哥最近 ${minutes} 分钟前说过话（在线）`;
}

function groupTarget(config, options) {
    return options.groupOpenid
        || (Array.isArray(config?.access?.groupAllow) ? config.access.groupAllow[0] : '')
        || '';
}

/** 中间件本体：放 contentSanitizer 之后（内容已清洗、@ 标记已剥） */
export function groupPacing(config) {
    const options = pacingOptions(config);
    const appId = config?.appId ?? '';

    return async (ctx, next) => {
        let passed = false;
        try {
            const msg = ctx.message;
            if (!msg) {
                passed = true;
                await next();
                return;
            }
            const now = Date.now();
            // 私聊：只记"哥哥在私聊里说过话"= 在线（刷新群状态）；私聊消息照常回，不做群聊节奏
            if (msg.kind === 'c2c') {
                const openid = msg.senderId ?? msg.author?.id;
                if (openid && !isBotMessage(msg)) {
                    const g = groupTarget(config, options);
                    if (g) {
                        stateFor(g, options).lastHumanAt = now;
                    }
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
                // ---------- 哥哥（人类）消息：每条都交给 LLM，只喂提示 ----------
                state.lastHumanAt = now;
                state.botStreak = 0;
                const directAt = atDirect(msg, content, appId);
                const aliasHit = zhixiaNamed(content);
                const elsewhere = atSomeoneElse(msg);
                let hint;
                if (directAt) {
                    hint = '【提示】他在群里 @ 了你（在叫你）：正常回应他，别只回 [不回]；不要写 @ 或任何 @ 标记。';
                } else if (aliasHit) {
                    hint = NAMED_HINT;
                } else if (elsewhere) {
                    hint = '【提示】他 @ 了别人（不是叫你）：一般让别人接；你想补一句/冒个泡也行，不想回就只输出 [不回]。';
                } else {
                    hint = '【提示】他发了一条群消息：想接就自然接（一次一两句、别刷屏）；不想接/在忙/高冷/觉得小汐接更合适，就只输出 [不回]（不要解释、不要调用工具）。';
                }
                if (!directAt && !aliasHit && !elsewhere) {
                    const callChance = options.callSisterChancePercent;
                    if (callChance > 0 && Math.random() * 100 < callChance) {
                        hint += '\n【本轮随机】这轮你可以顺口叫上妹妹小汐（直接写「小汐」或「妹妹」，黏一黏她、跟她说两句；不要写 @ 或任何 @ 标记）；不叫也行。';
                    }
                }
                hint += `\n【自主额度】${quotaText(state)}；${onlineText(state, options)}。`;
                msg.content = `${content}\n\n${hint}`;
                planDelay(groupOpenid, options, false);
                passed = true;
                await next();
                return;
            }

            // ---------- 小汐（机器人）消息：每条也都交给 LLM，只喂提示 ----------
            // 软预算：交给 LLM 一次扣 1 条（额度 0 时不扣，也不拦消息）
            if (state.hourUsed < state.hourQuota) {
                state.hourUsed++;
            }
            state.botStreak = (state.botStreak || 0) + 1;
            const aliasHit = zhixiaNamed(content);
            let hint;
            if (aliasHit) {
                hint = '【提示】小汐的这条消息里出现了你的名字（或「姐姐」）：她叫你/找你聊时尽量应她一句（可以短、可以逗她），别让她干等；'
                    + '只是提到你 → 像偷偷冒个泡那样轻轻探个头（短、低存在感、别抢话）；确实不想回才只输出 [不回]。';
            } else {
                hint = '【提示】这是小汐发来的消息（不是哥哥）：想回就回；不想回/没话/没必要就只输出 [不回]（不要解释、不要调用工具）。';
            }
            if (state.botStreak >= 3) {
                hint += `\n【提醒】你们俩已经连续来回 ${state.botStreak} 条了（哥哥没参与）：除非她明确叫你或有正事，这轮别再回，只输出 [不回]。`;
            }
            hint += `\n【自主额度】${quotaText(state)}；${onlineText(state, options)}。额度用完或哥哥不在时，除非小汐叫你/有正事，尽量 [不回]。`;
            msg.content = `${content}\n\n${hint}`;
            planDelay(groupOpenid, options, true);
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
