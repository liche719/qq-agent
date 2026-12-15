/**
 * 群聊节奏中间件（本地补丁，2026-12-15/16；原插件 dsh-qqbot 0.5.6 没有节奏/额度/延迟/名字识别能力）。
 *
 * 与 qq-agent 的「小汐」对齐（2026-12-16 v5）：
 *  - 回哥哥（人类）：@ / 叫名字（知夏、小夏、夏夏、同音错字、姐姐、你姐姐；排除「我姐姐/他姐姐/她姐姐」）→ 必回；
 *    普通消息按消息 id 哈希确定性 65% 加入（joinPercent；小汐那边同一哈希且永远保底 → 至少一人回）；
 *    6s 间隔（只跟"上次回哥哥"比）；不占自主额度；群聊首个回复随机延迟 3~10s（从最新触发消息算）。
 *  - 名字命中（不是 @）：总是出来，但由 LLM 判断"是叫她"还是"只是提到/同音词"→ 提示词里让她分别用正常回应/偷偷冒泡。
 *  - 回小汐（机器人消息）：45s 冷却 + 30min 哥哥活跃窗口 + 未点名 50% 概率 + 每小时随机 0~10 条自主额度；
 *    小汐话里出现知夏的名字/姐姐 → 也算名字命中（仍然受额度/窗口约束，跳过冷却与概率）。
 *  - 40% 概率在回复里顺口叫妹妹（给提示词追加一句；直接写名字，不用 @）。
 *  - 私聊后 30% 概率去群里"告状"：`小汐～你哥刚私聊我：「<原话36字>」…`；消耗当小时自主额度。
 *  - 出站清洗：把模型偶尔写出的 `<qqbot-at-user .../>` / `<@...>` 原始标记清掉，避免漏到群里。
 */

const states = new Map();
const pendingDelays = new Map();
const lastPrivateTexts = new Map();

// 小汐的称呼（含同音/错字；只作"可能提到"候选，是否真叫由 LLM 判断）
const XIAOXI_NAMES = [
    '小汐', '知汐', '汐汐', '小西', '小希', '小夕', '小溪', '小熙', '小惜', '小曦', '小锡',
    '知西', '知希', '知夕', '知溪', '知熙', '知惜', '知曦', '之汐', '之西', '之希', '之夕', '之溪',
    '笨鱼', '鲨鱼', '傻鱼', '啥鱼', '沙鱼', '小鱼', '妹妹',
];
// 知夏的称呼（「姐姐」类另外判断）
const ZHIXIA_NAMES = ['知夏', '小夏', '夏夏', '知下', '之夏', '至夏', '值夏', '知霞', '知侠'];
const ZHIXIA_OTHER_SISTER_RE = /(我|他|她|别人|人家)(的)?姐姐?/g;
const ZHIXIA_SISTER_RE = /姐姐|你姐/;

function xiaoxiNamed(text) {
    const s = String(text ?? '');
    return XIAOXI_NAMES.some((name) => s.includes(name));
}

function zhixiaNamed(text) {
    const s = String(text ?? '').replace(ZHIXIA_OTHER_SISTER_RE, '');
    return ZHIXIA_NAMES.some((name) => s.includes(name)) || ZHIXIA_SISTER_RE.test(s);
}

const NAMED_HINT = '【提示】这条消息里出现了你的名字（或很像你名字的说法——可能是叫你，也可能只是提到你、跟别人聊到你、或打错成同音词）：如果是在叫你，就正常回应；如果只是提到你，就像偷偷冒个泡那样轻轻探个头（一两句、低存在感、别抢话、别打断他们聊天）；不用问「你叫我吗」。';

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
        joinPercent: Math.max(0, Math.min(100, num(p.joinPercent, 65))),
        hourlyQuotaMin: Math.max(0, Math.min(20, num(p.hourlyQuotaMin, 0))),
        hourlyQuotaMax: Math.max(0, Math.min(20, num(p.hourlyQuotaMax, 10))),
        botCooldownSeconds: Math.max(0, Math.min(600, num(p.botCooldownSeconds, 45))),
        humanWindowMinutes: Math.max(0, Math.min(1440, num(p.humanWindowMinutes, 30))),
        botChancePercent: Math.max(0, Math.min(100, num(p.botChancePercent, 50))),
        privateChimePercent: Math.max(0, Math.min(100, num(p.privateChimePercent, 30))),
        callSisterChancePercent: Math.max(0, Math.min(100, num(p.callSisterChancePercent, 40))),
        ownerTitle: typeof p.ownerTitle === 'string' && p.ownerTitle.trim() !== '' ? p.ownerTitle.trim() : '你哥',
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

/** 是否 @ 了知夏（平台 @ / is_you / 原始标记）；这是"确定在叫"，不需要 LLM 判断 */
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

/** 这条消息 @ 了别人但没 @ 知夏（平台标了 is_you=false 的 mention） */
function atSomeoneElse(msg) {
    const mentions = Array.isArray(msg?.mentions) ? msg.mentions : [];
    if (mentions.length === 0) {
        return false;
    }
    const flagged = mentions.some((m) => m && typeof m.is_you === 'boolean');
    if (flagged) {
        return !mentions.some((m) => m?.is_you === true);
    }
    return !atDirect(msg, '', '');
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

/** 出站清洗：去掉模型偶尔写出的原始 @ 标记（QQ 不渲染，会直接漏成文本） */
export function sanitizeOutboundText(text) {
    if (typeof text !== 'string') {
        return text;
    }
    return text
        .replace(/<qqbot-at-user[^>]*>/g, '')
        .replace(/<@!?[^>]+>/g, '')
        .replace(/[ \t]{2,}/g, ' ')
        .replace(/ *\n */g, '\n')
        .trim();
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
 * 私聊回合结束：按概率生成一条去群里的"告状"（引用哥哥私聊原话，最多 36 字）。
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
            // 私聊：记录哥哥原话（给"私聊后去群里告状"用）；私聊=你在线，刷新群活跃时间
            if (msg.kind === 'c2c') {
                const openid = msg.senderId ?? msg.author?.id;
                if (openid && !isBotMessage(msg)) {
                    lastPrivateTexts.set(String(openid), { text: msg.content ?? '', at: now });
                    const g = options.groupOpenid
                        || (Array.isArray(config?.access?.groupAllow) ? config.access.groupAllow[0] : '');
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
                // ---------- 哥哥（人类）消息 ----------
                state.lastHumanAt = now;
                const directAt = atDirect(msg, content, appId);
                const aliasHit = zhixiaNamed(content);
                const elsewhere = atSomeoneElse(msg);

                if (directAt) {
                    // @ 了知夏：确定在叫 → 必回，不受间隔/哈希限制
                    state.lastHumanReplyAt = now;
                    planDelay(groupOpenid, options);
                    passed = true;
                    await next();
                    return;
                }
                if (aliasHit) {
                    // 名字命中（不是 @）：总是出来，但让 LLM 判断"真叫/只是提到"并决定正常回 or 偷偷冒泡
                    state.lastHumanReplyAt = now;
                    planDelay(groupOpenid, options);
                    msg.content = `${content}\n\n${NAMED_HINT}`;
                    passed = true;
                    await next();
                    return;
                }
                if (elsewhere) {
                    // @ 了别人（小汐/其他成员）且没提到知夏：不抢答
                    ctx.stop?.('group-pacing:at-other');
                    return;
                }
                // 普通消息：按消息 id 哈希确定性加入（65% 回 / 35% 高冷·在忙）；小汐保底
                if (replyRoll(msg.messageId) >= options.joinPercent) {
                    ctx.stop?.('group-pacing:roll-skip');
                    return;
                }
                const cooldown = options.replyCooldownSeconds;
                if (cooldown > 0 && state.lastHumanReplyAt > 0 && now - state.lastHumanReplyAt < cooldown * 1000) {
                    ctx.stop?.('group-pacing:cooldown');
                    return;
                }
                state.lastHumanReplyAt = now;
                planDelay(groupOpenid, options);
                // 40% 概率给提示词塞一句"这轮可以顺口叫上妹妹"（直接写名字，不用 @）
                const callChance = options.callSisterChancePercent;
                if (callChance > 0 && Math.random() * 100 < callChance) {
                    msg.content = `${content}\n\n【本轮随机】这轮你可以顺口叫上妹妹小汐（直接写「小汐」或「妹妹」，黏一黏她、跟她说两句；不要写 @ 或任何 @ 标记）；不叫也行。`;
                }
                passed = true;
                await next();
                return;
            }

            // ---------- 小汐（机器人）消息 ----------
            const humanWindow = options.humanWindowMinutes;
            if (humanWindow > 0) {
                if (state.lastHumanAt <= 0 || now - state.lastHumanAt > humanWindow * 60_000) {
                    ctx.stop?.('group-pacing:quiet');
                    return;
                }
            }
            if (state.hourUsed >= state.hourQuota) {
                ctx.stop?.('group-pacing:quota');
                return;
            }
            const aliasHit = zhixiaNamed(content);
            // 互聊冷却对"被点名"也生效：两个机器人之间最多 45s 一条，防止没完没了秒回
            const botCooldown = options.botCooldownSeconds;
            if (botCooldown > 0 && state.lastBotReplyAt > 0 && now - state.lastBotReplyAt < botCooldown * 1000) {
                ctx.stop?.('group-pacing:bot-cooldown');
                return;
            }
            if (!aliasHit) {
                const chance = options.botChancePercent;
                if (chance <= 0 || Math.random() * 100 >= chance) {
                    ctx.stop?.('group-pacing:chance');
                    return;
                }
            }
            state.lastBotReplyAt = now;
            state.hourUsed++;
            planDelay(groupOpenid, options);
            if (aliasHit) {
                msg.content = `${content}\n\n${NAMED_HINT}`;
            }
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
