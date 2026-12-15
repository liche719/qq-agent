<script setup>
/**
 * 设置页（2026-12-15 重做）：运行时设置 + 记忆周报。
 *
 * 后端接口：GET/POST /api/admin/settings（items / values / defaults / overridden）。
 * 字段按 key 渲染、按分组卡片展示；后端没给的 key 自动跳过，旧版用 directPrompt 表示
 * 「私聊提示词」时自动当作 persona 兜底，保证新旧后端都能用、不崩。
 *
 * 保存只提交改动过的字段；文本项传 "" 表示清空，传 null 表示恢复默认。
 * 记忆周报：生成只预览不发送；应用建议需要二次确认。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { api } from '../api'

// 设置页不跟随 tick 定时刷新：正在编辑的内容不能被定时刷新冲掉（同 LlmPanel 滑块教训）。
defineProps({
  tick: { type: Number, default: 0 }
})

/* ------------------------------------------------------------------ *
 * 字段兜底描述（后端 item 缺 label / description / 类型时用；实际优先后端）
 * ------------------------------------------------------------------ */

const FIELD_CATALOG = {
  ownerTitle: {
    label: '对用户的称呼',
    type: 'text',
    maxLength: 12,
    default: '哥哥',
    description: '小汐对你的称呼（默认「哥哥」）；知夏和你是同龄好朋友、不叫哥哥（她的提示词里按「你/他」称呼，跟小汐提你时说「你哥」）；提示词/私聊告状/随机提示里都用它。',
    placeholder: '例如：哥哥 / 主人 / yolo'
  },
  persona: {
    label: '人设 / 私聊提示词',
    type: 'textarea',
    rows: 10,
    maxLength: 4000,
    countMode: 'chars',
    description: '笨鱼的性格与说话方式；私聊直接用它，群聊会再叠加群聊补充提示词。',
    placeholder: '写下笨鱼的性格、说话方式和与你的相处方式。例如：你是笨鱼，一个有点黏人、说话短促、偶尔嘴硬的 QQ 聊天搭子……'
  },
  groupPrompt: {
    label: '群聊补充提示词',
    type: 'textarea',
    rows: 7,
    maxLength: 2000,
    countMode: 'chars',
    description: '只在群聊里追加到人设后面；可以写与姐姐的关系、怎么把话递给姐姐、什么时候该安静等。',
    placeholder: '例如：机主说话就自然接话；想让姐姐一起聊时写 @姐姐 把话递给她；不要没完没了跟姐姐来回说……'
  },
  groupRequireMention: {
    label: '群聊仅回复 @ 机器人的消息',
    type: 'boolean',
    default: false,
    description: '默认关：你在群里说话她们就会按节奏接（「小汐」「知夏」都会收到）。开启后只回 @/点名它的消息，不建议常开。'
  },
  groupReplyCooldownSeconds: {
    label: '两次回复最小间隔',
    type: 'number',
    min: 0,
    max: 120,
    unit: '秒',
    default: 6,
    description: '小汐两次接话至少隔几秒（被 @ 或叫名字可突破）；默认 6 秒。间隔内来的普通消息不会丢，会挂起并在间隔到了之后用最新这条补回一轮。'
  },
  groupHourlyQuotaMin: {
    label: '自主发言额度·最少（每小时）',
    type: 'number',
    min: 0,
    max: 20,
    unit: '条',
    default: 0,
    description: '每个整点小时随机给小汐一份「自主发言」额度（回姐姐的话、私聊后去群里冒泡等；回机主不占额度）；这里是最少几条，默认 0。'
  },
  groupHourlyQuotaMax: {
    label: '自主发言额度·最多（每小时）',
    type: 'number',
    min: 0,
    max: 20,
    unit: '条',
    default: 10,
    description: '每个整点小时自主发言额度的上限；默认 10。整点重新随机，小汐会知道本小时还剩几条、离整点还有多久。'
  },
  groupReplyDelayMinSeconds: {
    label: '回复随机延迟·最少',
    type: 'number',
    min: 0,
    max: 30,
    unit: '秒',
    default: 3,
    description: '群里回复前随机等几秒再发（从最新触发消息到达开始算，生成耗时抵扣）；默认最少 3 秒，增加真人感。'
  },
  groupReplyDelayMaxSeconds: {
    label: '回复随机延迟·最多',
    type: 'number',
    min: 0,
    max: 60,
    unit: '秒',
    default: 10,
    description: '群里回复前随机等待的上限；默认 10 秒。实际等待 = 随机目标减去生成已花的时间。'
  },
  groupAsOwner: {
    label: '群聊沿用主人设与记忆',
    type: 'boolean',
    default: true,
    description: '开着时群里的笨鱼就是主人那只（人设、记忆、工具借用机主，会话历史独立）；关掉后群当独立租户。',
    remark: '隐私提醒：只适合「机主 + 自己机器人」在的群；别人的群请关掉，避免人设与记忆被其他人接触到。'
  },
  groupHistoryLimit: {
    label: '群聊历史上下文条数',
    type: 'number',
    min: 0,
    max: 50,
    unit: '条',
    default: 10,
    description: '被 @ 时把群里最近几条消息当背景给模型（含没 @ 它的、另一个机器人的）；0 = 不带历史。'
  },
  messageHandlingMode: {
    label: '新消息处理方式',
    type: 'select',
    segment: true,
    default: 'interrupt',
    options: [
      { value: 'interrupt', label: '插话' },
      { value: 'queue', label: '排队' }
    ],
    description: '插话：进行中的新消息立即并入当前任务；排队：等当前这轮结束后再处理新消息。'
  },
  groupReplyBots: {
    label: '允许接另一个机器人的话',
    type: 'boolean',
    default: false,
    description: '开启后笨鱼偶尔会接姐姐机器人的话；受下方冷却时间、连回次数、每日上限与机主活跃窗口约束，防止两个机器人无限互刷。'
  },
  groupBotChatCooldownSeconds: {
    label: '两次回机器人最小间隔',
    type: 'number',
    min: 0,
    max: 600,
    unit: '秒',
    default: 45,
    description: '小汐两次回姐姐的话之间至少隔多少秒（它们彼此回话的冷却）；0 = 不限制。避免两个机器人你一句我一句秒回刷屏。'
  },
  groupSisterCallChancePercent: {
    label: '顺口叫姐姐的概率',
    type: 'number',
    min: 0,
    max: 100,
    unit: '%',
    default: 40,
    description: '每轮群聊回复随机提示小汐「这轮可以顺口叫上姐姐」（直接写「姐姐」，不用 @）；姐姐也能收到你的消息；默认 40%。'
  },
  groupPrivateChimePercent: {
    label: '私聊后去群里冒泡的概率',
    type: 'number',
    min: 0,
    max: 100,
    unit: '%',
    default: 30,
    description: '你私聊小汐后，小汐随机到群里跟姐姐说一嘴刚聊了什么（把私聊原话截一段，称呼用「对用户的称呼」；消耗当小时自主额度）；默认 30%，0 = 关闭。'
  },
  groupProactiveChatEnabled: {
    label: '你安静时让她们自己聊两句',
    type: 'boolean',
    default: true,
    description: '开启后：群里安静够久、你最近还活跃、当小时自主额度有剩时，小汐会按概率先喊姐姐开个话题（起手句是代码模板，姐姐的回应和小汐的接话由 LLM 生成）；你离线/很久没动静就不触发（不烧额度）。'
  },
  groupProactiveQuietMinutes: {
    label: '群里安静多少分钟后才开话题',
    type: 'number',
    min: 3,
    max: 120,
    unit: '分钟',
    default: 12,
    description: '最后一条群消息之后安静这么久才可能自己聊；你一发消息就重新计时；默认 12 分钟。'
  },
  groupProactiveChancePercent: {
    label: '自己开话题的概率（%/分钟）',
    type: 'number',
    min: 0,
    max: 100,
    unit: '%',
    default: 30,
    description: '每 60 秒检查一次，命中才开话题；默认 30（约 2~3 分钟内开一次）；0 = 关闭。'
  },
  groupProactiveMinIntervalMinutes: {
    label: '两次自己开话题的最小间隔',
    type: 'number',
    min: 5,
    max: 240,
    unit: '分钟',
    default: 30,
    description: '避免没完没了自己聊；默认 30 分钟（配合活跃窗口 30 分钟，一次活跃期基本最多一次）。'
  },
  groupBotChatHumanWindowMinutes: {
    label: '机主最近多少分钟在群里说过话才允许互聊',
    type: 'number',
    min: 0,
    max: 1440,
    unit: '分钟',
    default: 30,
    description: '机主最近这么多分钟在群里说过话才允许机器人互聊；超时自动停；0 = 不限。防止机主离线后两个机器人空耗。'
  },
  groupBotChatChancePercent: {
    label: '没被点名时接话概率',
    type: 'number',
    min: 0,
    max: 100,
    unit: '%',
    default: 50,
    description: '没被点名时主动接机器人话的概率；0 = 只在被 @ 或叫到时才回；100 = 每次都接。'
  },
  replySplitEnabled: {
    label: '多气泡回复',
    type: 'boolean',
    default: true,
    description: '把一条长回复拆成 1~4 个气泡发送，更像真人聊天；关掉 = 整条一次发。'
  },
  streamingEnabled: {
    label: '流式输出',
    type: 'boolean',
    default: false,
    description: '回复边生成边显示；与多气泡冲突：开着时第一条气泡流式回放。'
  },
  toolProgressEnabled: {
    label: '显示工具调用进度',
    type: 'boolean',
    default: false,
    description: '工具干活时推送「正在搜索…」「正在看视频…」这类过程消息。'
  },
  allowedC2cOpenids: {
    label: '私聊白名单（openid）',
    type: 'textarea',
    rows: 4,
    maxLength: 2000,
    countMode: 'entries',
    mono: true,
    description: '留空 = 不限制，谁都能私聊；填了之后只有名单里的 QQ openid 能私聊。多个 openid 用逗号或换行分隔。',
    placeholder: '每行一个 openid，或用逗号分隔；留空 = 不限制'
  },
  allowedGroupOpenids: {
    label: '群聊白名单（group_openid）',
    type: 'textarea',
    rows: 4,
    maxLength: 2000,
    countMode: 'entries',
    mono: true,
    description: '留空 = 不限制，任何群都能用；填了之后只有名单里的群会收到笨鱼的回复。多个 group_openid 用逗号或换行分隔。',
    placeholder: '每行一个 group_openid，或用逗号分隔；留空 = 不限制'
  }
}

const ICON_PATHS = {
  persona: [
    { d: 'M12 4.4a3.6 3.6 0 1 0 0 7.2 3.6 3.6 0 0 0 0-7.2z' },
    { d: 'M5.2 19.6c.9-3.4 3.7-5.4 6.8-5.4s5.9 2 6.8 5.4' }
  ],
  chat: [
    { d: 'M4.6 5.4h14.8v9.8h-8.1L7 18.4v-3.2H4.6z' },
    { d: 'M8.6 10.2h.01', w: 2.4 },
    { d: 'M12 10.2h.01', w: 2.4 },
    { d: 'M15.4 10.2h.01', w: 2.4 }
  ],
  bot: [
    { d: 'M7.6 8.2h8.8a2.6 2.6 0 0 1 2.6 2.6v4.8a2.6 2.6 0 0 1-2.6 2.6H7.6A2.6 2.6 0 0 1 5 15.6v-4.8a2.6 2.6 0 0 1 2.6-2.6z' },
    { d: 'M12 8.2V5.4' },
    { d: 'M12 4.6h.01', w: 2.4 },
    { d: 'M9.4 12.8h.01', w: 2.6 },
    { d: 'M14.6 12.8h.01', w: 2.6 },
    { d: 'M9.9 15.3h4.2' }
  ],
  spark: [
    { d: 'M11 3.6l1.7 4.6 4.6 1.7-4.6 1.7L11 16.2l-1.7-4.6-4.6-1.7 4.6-1.7z' },
    { d: 'M18.2 14.4l.6 1.7 1.7.6-1.7.6-.6 1.7-.6-1.7-1.7-.6 1.7-.6z' }
  ],
  shield: [
    { d: 'M12 3.6l6.8 2.5v5.3c0 4.1-2.7 7.2-6.8 8.8-4.1-1.6-6.8-4.7-6.8-8.8V6.1z' },
    { d: 'M9.1 11.7l2 2 3.9-4.1' }
  ],
  weekly: [
    { d: 'M8 4.6h8a2.5 2.5 0 0 1 2.5 2.5v9.8a2.5 2.5 0 0 1-2.5 2.5H8a2.5 2.5 0 0 1-2.5-2.5V7.1A2.5 2.5 0 0 1 8 4.6z' },
    { d: 'M9 9.1h6M9 12.2h6M9 15.3h3.6' }
  ]
}

/**
 * 分组与布局。key 用后端设置项的 key；后端没返回的 key 自动跳过；
 * 整组都没有可用字段时显示占位说明，不让页面看起来像坏了。
 */
const GROUPS = [
  {
    key: 'persona',
    title: '人设与提示词',
    icon: ICON_PATHS.persona,
    hint: '决定笨鱼是谁、怎么说话。人设是私聊里的样子；群聊会在人设后面再叠加群聊补充提示词。',
    blocks: [{ type: 'fields', layout: 'stack', keys: ['ownerTitle', 'persona', 'groupPrompt'] }]
  },
  {
    key: 'group',
    title: '群聊行为',
    icon: ICON_PATHS.chat,
    hint: '群聊里什么时候回、回得多快、带多少上下文、新消息怎么处理。不用 @：两人都能收到你说话。小汐是保底——普通消息一律会回；知夏按消息哈希约 65% 加入（35% "高冷/在忙"，由她的插件 groupPacing.joinPercent 控制）。提到名字（含同音/错字/妹妹/姐姐等）时两人都会出来：真叫就正常回，只是提到就由 LLM 判断、偷偷冒个泡。',
    blocks: [
      { type: 'subhead', title: '回你的节奏', hint: '@ 或叫名字（「小汐」「知夏」/「姐姐」）必回；普通消息小汐保底总回；间隔内连发不丢消息，挂起后补回' },
      {
        type: 'fields',
        layout: 'cols-2',
        keys: ['groupReplyCooldownSeconds', 'groupReplyDelayMinSeconds', 'groupReplyDelayMaxSeconds']
      },
      { type: 'subhead', title: '群聊行为与上下文', hint: '' },
      {
        type: 'fields',
        layout: 'cols-2',
        keys: ['groupRequireMention', 'groupAsOwner', 'groupHistoryLimit', 'messageHandlingMode']
      },
      { type: 'subhead', title: '小汐的自主发言额度（每小时随机）', hint: '只用于她主动说话：回姐姐的话、私聊后去群里冒泡等；回你不占额度。姐姐的额度由她自己的插件单独算' },
      {
        type: 'fields',
        layout: 'cols-2',
        keys: ['groupHourlyQuotaMin', 'groupHourlyQuotaMax']
      },
      { type: 'subhead', title: '上下文与消息处理', hint: '' },
      {
        type: 'fields',
        layout: 'cols-2',
        keys: ['groupHistoryLimit', 'messageHandlingMode']
      }
    ]
  },
  {
    key: 'sister',
    title: '机器人互聊（姐姐）',
    icon: ICON_PATHS.bot,
    hint: '小汐和知夏（姐姐）是平等的两个机器人：都能收到你发的群消息、各算各的每小时额度。小汐黏姐姐、知夏宠妹妹——小汐会顺口叫姐姐，姐姐回她的话也占小汐的自主额度。',
    blocks: [
      { type: 'fields', layout: 'cols-2', keys: ['groupReplyBots', 'groupSisterCallChancePercent'] },
      { type: 'subhead', title: '互聊与私聊冒泡', hint: '控制小汐回姐姐的话、以及私聊后去群里跟姐姐"告状"的节奏' },
      {
        type: 'fields',
        layout: 'bot-num',
        keys: [
          'groupBotChatCooldownSeconds',
          'groupBotChatHumanWindowMinutes',
          'groupBotChatChancePercent',
          'groupPrivateChimePercent',
          'groupProactiveChatEnabled',
          'groupProactiveQuietMinutes',
          'groupProactiveChancePercent',
          'groupProactiveMinIntervalMinutes'
        ]
      }
    ]
  },
  {
    key: 'reply',
    title: '回复体验',
    icon: ICON_PATHS.spark,
    hint: '回复怎么发出来、过程消息显不显示。',
    blocks: [{ type: 'fields', layout: 'cols-3', keys: ['replySplitEnabled', 'streamingEnabled', 'toolProgressEnabled'] }]
  },
  {
    key: 'whitelist',
    title: '访问白名单',
    icon: ICON_PATHS.shield,
    hint: '留空 = 不限制；填了之后只有名单里的会话能触发笨鱼。白名单在消息进入 Agent 前拦截。',
    blocks: [{ type: 'fields', layout: 'cols-2', keys: ['allowedC2cOpenids', 'allowedGroupOpenids'] }]
  }
]

/* ------------------------------------------------------------------ *
 * 状态
 * ------------------------------------------------------------------ */

const snapshot = ref({ items: [], values: {}, defaults: {}, overridden: {} })
const draft = ref({})
const errors = ref({})
const loading = ref(true)
const hasLoaded = ref(false)
const loadError = ref('')
const saving = ref(false)
/** 正在恢复默认的字段 key；'group:<groupKey>' 表示整组恢复 */
const restoring = ref('')
const feedback = ref(null)
let feedbackTimer = null

const weekly = ref(null)
const weeklyLoading = ref(true)
const weeklyError = ref('')
const generating = ref(false)
const applying = ref(false)
const weeklyFeedback = ref(null)
const confirmApply = ref(false)
const cancelButton = ref(null)
let previousOverflow = ''

const hasOwn = (object, key) => Boolean(object) && Object.prototype.hasOwnProperty.call(object, key)

/* ------------------------------------------------------------------ *
 * 数据归一化：把后端响应整理成「按 key 可取值」的安全结构
 * ------------------------------------------------------------------ */

function toBool(value, fallback = false) {
  if (typeof value === 'boolean') return value
  if (typeof value === 'number') return value !== 0
  if (typeof value === 'string') {
    const text = value.trim().toLowerCase()
    if (text === '') return fallback
    if (['true', '1', 'on', 'yes'].includes(text)) return true
    if (['false', '0', 'off', 'no'].includes(text)) return false
  }
  return fallback
}

function toNumber(value, fallback) {
  if (typeof value === 'number' && Number.isFinite(value)) return value
  if (typeof value === 'string' && value.trim() !== '') {
    const parsed = Number(value.trim())
    if (Number.isFinite(parsed)) return parsed
  }
  return fallback
}

function numberOrNull(value) {
  if (value === null || value === undefined || value === '') return null
  const parsed = Number(value)
  return Number.isFinite(parsed) ? parsed : null
}

function firstText(...values) {
  for (const value of values) {
    if (value === null || value === undefined) continue
    const text = String(value).trim()
    if (text) return text
  }
  return ''
}

function normalizeType(rawType, fallbackType) {
  const type = String(rawType || '').trim().toLowerCase()
  if (['boolean', 'number', 'select', 'text', 'textarea'].includes(type)) return type
  return fallbackType || 'text'
}

function mapOptions(list) {
  if (!Array.isArray(list)) return []
  return list
    .map(option => {
      if (option === null || option === undefined) return null
      if (typeof option === 'object') {
        const value = option.value === undefined || option.value === null ? '' : String(option.value)
        const label = option.label === undefined || option.label === null || String(option.label) === ''
          ? value
          : String(option.label)
        return { value, label }
      }
      const value = String(option)
      return value ? { value, label: value } : null
    })
    .filter(option => option && option.value !== '')
}

/**
 * 容错：items 缺失时用 values 的 key 合成条目；values/defaults/overridden 缺失时从 item 里补。
 * 未知 key 保留在数据里，但渲染时会被忽略。
 */
function normalizeSnapshot(raw) {
  const source = raw && typeof raw === 'object' && !Array.isArray(raw) ? raw : {}
  const rawItems = Array.isArray(source.items)
    ? source.items.filter(item => item && typeof item === 'object' && typeof item.key === 'string')
    : []
  const values = source.values && typeof source.values === 'object' && !Array.isArray(source.values)
    ? { ...source.values }
    : {}
  const defaults = source.defaults && typeof source.defaults === 'object' && !Array.isArray(source.defaults)
    ? { ...source.defaults }
    : {}
  const overridden = source.overridden && typeof source.overridden === 'object' && !Array.isArray(source.overridden)
    ? { ...source.overridden }
    : {}
  let items = rawItems
  if (!items.length && Object.keys(values).length) {
    items = Object.keys(values).map(key => ({ key }))
  }
  for (const item of items) {
    const key = item.key
    if (!hasOwn(values, key) && hasOwn(item, 'value')) values[key] = item.value
    if (!hasOwn(defaults, key) && hasOwn(item, 'defaultValue')) defaults[key] = item.defaultValue
    if (!hasOwn(overridden, key) && hasOwn(item, 'overridden')) overridden[key] = Boolean(item.overridden)
  }
  return { items, values, defaults, overridden }
}

function normalizeValue(type, raw, options, fallback) {
  if (type === 'boolean') return toBool(raw, toBool(fallback.default, false))
  if (type === 'number') return toNumber(raw, toNumber(fallback.default, 0))
  if (type === 'select') {
    const text = raw === null || raw === undefined ? '' : String(raw)
    return text || (options[0]?.value || '')
  }
  return raw === null || raw === undefined ? '' : String(raw)
}

/**
 * 把后端 items 映射成可渲染的字段：优先后端 label/description/type/min/max/options，
 * 缺失字段用 FIELD_CATALOG 兜底。未知 key 直接忽略。
 */
function resolveFields(snap) {
  const itemsByKey = new Map()
  for (const item of snap.items || []) {
    if (item && typeof item.key === 'string' && !itemsByKey.has(item.key)) itemsByKey.set(item.key, item)
  }
  const result = []
  for (const catalogKey of Object.keys(FIELD_CATALOG)) {
    const fallback = FIELD_CATALOG[catalogKey]
    let item = itemsByKey.get(catalogKey) || null
    // 旧版后端用 directPrompt 表示「私聊提示词」；新版没有 persona 时用它兜底，读写都走 directPrompt
    if (!item && catalogKey === 'persona' && itemsByKey.has('directPrompt')) {
      item = itemsByKey.get('directPrompt')
    }
    if (!item) continue

    const backendKey = item.key
    let type = normalizeType(item.type, fallback.type)
    let options = []
    if (type === 'select') {
      options = mapOptions(item.options)
      if (!options.length) options = mapOptions(fallback.options)
      // select 没有可用选项就退化成文本，避免出现空下拉
      if (!options.length) type = 'text'
    }

    const defaultRaw = hasOwn(snap.defaults, backendKey)
      ? snap.defaults[backendKey]
      : (hasOwn(item, 'defaultValue') ? item.defaultValue : fallback.default)
    const valueRaw = hasOwn(snap.values, backendKey)
      ? snap.values[backendKey]
      : (hasOwn(item, 'value') ? item.value : defaultRaw)
    const overridden = hasOwn(snap.overridden, backendKey)
      ? Boolean(snap.overridden[backendKey])
      : Boolean(item.overridden)

    result.push({
      fieldKey: catalogKey,
      backendKey,
      type,
      label: firstText(item.label, fallback.label, catalogKey),
      description: firstText(item.description, fallback.description),
      remark: fallback.remark || '',
      placeholder: firstText(item.placeholder, fallback.placeholder, ''),
      rows: Math.max(2, Math.round(toNumber(item.rows, fallback.rows || 4))),
      mono: Boolean(fallback.mono),
      countMode: fallback.countMode || '',
      segment: Boolean(fallback.segment) && type === 'select' && options.length > 0,
      options,
      min: type === 'number' ? numberOrNull(hasOwn(item, 'min') ? item.min : fallback.min) : null,
      max: type === 'number' ? numberOrNull(hasOwn(item, 'max') ? item.max : fallback.max) : null,
      maxLength: (type === 'text' || type === 'textarea')
        ? numberOrNull(hasOwn(item, 'maxLength') ? item.maxLength : fallback.maxLength)
        : null,
      unit: fallback.unit || '',
      default: normalizeValue(type, defaultRaw, options, fallback),
      value: normalizeValue(type, valueRaw, options, fallback),
      overridden
    })
  }
  return result
}

const allFields = computed(() => resolveFields(snapshot.value))

const groupViews = computed(() => {
  const byCatalogKey = new Map(allFields.value.map(field => [field.fieldKey, field]))
  return GROUPS.map(group => {
    let blocks = group.blocks
      .map((block, index) => {
        if (block.type === 'subhead') return { ...block, id: group.key + '-sub-' + index }
        const fields = block.keys.map(key => byCatalogKey.get(key)).filter(Boolean)
        return { ...block, id: group.key + '-block-' + index, fields }
      })
      .filter(block => block.type === 'subhead' || (block.fields && block.fields.length))
    // 小标题后面没有字段时也别单独露出来
    blocks = blocks.filter((block, index) => {
      if (block.type !== 'subhead') return true
      return blocks.slice(index + 1).some(next => next.type !== 'subhead' && next.fields && next.fields.length)
    })
    const fields = blocks.flatMap(block => block.fields || [])
    return { ...group, blocks, fields }
  })
})

const jumpItems = computed(() => {
  const items = groupViews.value.filter(group => group.fields.length).map(group => ({ key: group.key, label: group.title }))
  items.push({ key: 'weekly', label: '记忆周报' })
  return items
})

function fieldByCatalogKey(catalogKey) {
  return allFields.value.find(field => field.fieldKey === catalogKey) || null
}

/* ------------------------------------------------------------------ *
 * 编辑 / 校验 / 保存
 * ------------------------------------------------------------------ */

function toDraft(field, value) {
  if (field.type === 'boolean') return toBool(value, false)
  if (field.type === 'number') return value === null || value === undefined || value === '' ? '' : String(value)
  return value === null || value === undefined ? '' : String(value)
}

function isDirty(field) {
  const current = draft.value[field.backendKey]
  const saved = field.value
  if (field.type === 'boolean') return toBool(current, false) !== toBool(saved, false)
  if (field.type === 'number') {
    const cur = String(current ?? '').trim()
    const srv = String(saved ?? '').trim()
    if (cur === '' && srv === '') return false
    if (cur === '' || srv === '') return true
    return Number(cur) !== Number(srv)
  }
  return String(current ?? '').trim() !== String(saved ?? '').trim()
}

const dirtyFields = computed(() => allFields.value.filter(field => isDirty(field)))
const dirtyCount = computed(() => dirtyFields.value.length)
const busy = computed(() => saving.value || restoring.value !== '')

const saveStateText = computed(() => {
  if (saving.value) return '正在保存…'
  if (restoring.value) return '正在恢复默认…'
  if (!hasLoaded.value) return loading.value ? '正在读取…' : ''
  if (dirtyCount.value) return '有 ' + dirtyCount.value + ' 项未保存'
  return '已是最新'
})

const saveStateTone = computed(() => {
  if (saving.value || restoring.value) return 'busy'
  if (!hasLoaded.value) return 'muted'
  return dirtyCount.value ? 'dirty' : 'clean'
})

const saveDisabled = computed(() => !hasLoaded.value || busy.value || !dirtyCount.value)
/** 底部浮动条：有未保存修改、正在保存或刚产生提示时出现（不依赖滚动位置） */
const showDock = computed(() => Boolean(feedback.value) || dirtyCount.value > 0 || saving.value)

function toggleField(field) {
  if (busy.value) return
  draft.value[field.backendKey] = !toBool(draft.value[field.backendKey], false)
  clearError(field.backendKey)
}

function chooseOption(field, value) {
  if (busy.value) return
  draft.value[field.backendKey] = value
  clearError(field.backendKey)
}

function clearError(key) {
  if (!errors.value[key]) return
  const next = { ...errors.value }
  delete next[key]
  errors.value = next
}

function clearErrorMap(keys) {
  const next = { ...errors.value }
  for (const key of keys) delete next[key]
  errors.value = next
}

function rangeSuffix(field) {
  const hasMin = field.min !== null && field.min !== undefined
  const hasMax = field.max !== null && field.max !== undefined
  if (hasMin && hasMax) return '（' + field.min + '~' + field.max + '）'
  if (hasMin) return '（不小于 ' + field.min + '）'
  if (hasMax) return '（不大于 ' + field.max + '）'
  return ''
}

/** 保存前的轻量校验：把后端会拒绝的明显问题挡在前面，避免只拿到「请求失败（400）」 */
function validateField(field) {
  const raw = draft.value[field.backendKey]
  if (field.type === 'boolean') return ''
  if (field.type === 'number') {
    const text = String(raw ?? '').trim()
    if (text === '') return '请填写数字' + rangeSuffix(field)
    const value = Number(text)
    if (!Number.isFinite(value) || !Number.isInteger(value)) return '请填写整数' + rangeSuffix(field)
    if (field.min !== null && field.min !== undefined && value < field.min) {
      return '不能小于 ' + field.min + (field.unit === '%' ? '%' : ' ' + (field.unit || ''))
    }
    if (field.max !== null && field.max !== undefined && value > field.max) {
      return '不能大于 ' + field.max + (field.unit === '%' ? '%' : ' ' + (field.unit || ''))
    }
    return ''
  }
  if (field.type === 'select') {
    const text = String(raw ?? '')
    if (field.options.length && !field.options.some(option => option.value === text)) return '请选择一个有效选项'
    return ''
  }
  const text = String(raw ?? '').trim()
  if (field.maxLength && text.length > field.maxLength) {
    return '最多 ' + field.maxLength + ' 字，当前 ' + text.length + ' 字'
  }
  return ''
}

function buildPayload(fields) {
  const body = {}
  for (const field of fields) {
    const raw = draft.value[field.backendKey]
    if (field.type === 'boolean') body[field.backendKey] = Boolean(raw)
    else if (field.type === 'number') body[field.backendKey] = Number(String(raw ?? '').trim())
    else body[field.backendKey] = String(raw ?? '').trim()
  }
  return body
}

function prefersReducedMotion() {
  return typeof window !== 'undefined'
    && typeof window.matchMedia === 'function'
    && window.matchMedia('(prefers-reduced-motion: reduce)').matches
}

function focusField(key) {
  nextTick(() => {
    const wrapper = document.getElementById('setting-' + key)
    if (wrapper) {
      wrapper.scrollIntoView({ behavior: prefersReducedMotion() ? 'auto' : 'smooth', block: 'center' })
    }
    const control = document.getElementById('input-' + key)
    if (control && typeof control.focus === 'function') {
      try {
        control.focus({ preventScroll: true })
      } catch (ignored) {
        control.focus()
      }
    }
  })
}

function setFeedback(tone, text, autoHide = tone === 'ok') {
  feedback.value = { tone, text }
  if (feedbackTimer) {
    clearTimeout(feedbackTimer)
    feedbackTimer = null
  }
  if (autoHide) {
    feedbackTimer = setTimeout(() => {
      feedback.value = null
      feedbackTimer = null
    }, 5000)
  }
}

function clearFeedback() {
  if (feedbackTimer) {
    clearTimeout(feedbackTimer)
    feedbackTimer = null
  }
  feedback.value = null
}

function saveErrorText(error) {
  const base = error?.message || '未知错误'
  if (error?.status === 400) {
    return '保存失败：' + base + '。后端拒绝了这次修改（可能是某项校验没通过），修改已保留，请检查后重试。'
  }
  return '保存失败：' + base + '。修改已保留，可稍后重试。'
}

/**
 * 写入成功后同步本地快照与草稿：优先用响应里的完整快照；响应缺字段时用本次提交值兜底。
 * 只回写本次提交的 key（其余 key 的未保存修改保持不动）。
 */
function adoptWriteResult(result, keys, fallbackValues) {
  const previous = snapshot.value
  const hasValues = Boolean(result && result.values && typeof result.values === 'object' && !Array.isArray(result.values))
  const resultOverridden = result && result.overridden && typeof result.overridden === 'object' && !Array.isArray(result.overridden)
  const next = {
    items: Array.isArray(result?.items) && result.items.length ? result.items : previous.items,
    values: hasValues ? { ...previous.values, ...result.values } : { ...previous.values },
    defaults: {
      ...previous.defaults,
      ...(result?.defaults && typeof result.defaults === 'object' && !Array.isArray(result.defaults) ? result.defaults : {})
    },
    overridden: {
      ...previous.overridden,
      ...(resultOverridden ? result.overridden : {})
    }
  }
  for (const key of keys) {
    const sent = hasOwn(fallbackValues, key) ? fallbackValues[key] : undefined
    const resultHasValue = hasValues && hasOwn(result.values, key)
    const resultHasOverride = Boolean(resultOverridden && hasOwn(result.overridden, key))
    if (sent === null) {
      if (!resultHasValue) next.values[key] = next.defaults[key]
      if (!resultHasOverride) next.overridden[key] = false
    } else if (sent !== undefined) {
      if (!resultHasValue) next.values[key] = sent
      if (!resultHasOverride) next.overridden[key] = true
    }
  }
  snapshot.value = normalizeSnapshot(next)
  const fields = resolveFields(snapshot.value)
  const byKey = new Map(fields.map(field => [field.backendKey, field]))
  const nextDraft = { ...draft.value }
  const nextErrors = { ...errors.value }
  for (const key of keys) {
    const field = byKey.get(key)
    if (!field) continue
    nextDraft[key] = toDraft(field, field.value)
    delete nextErrors[key]
  }
  draft.value = nextDraft
  errors.value = nextErrors
}

async function saveAll() {
  if (busy.value) return
  const targets = dirtyFields.value
  if (!targets.length) return
  clearFeedback()
  const nextErrors = {}
  for (const field of targets) {
    const message = validateField(field)
    if (message) nextErrors[field.backendKey] = message
  }
  errors.value = nextErrors
  const invalidKeys = Object.keys(nextErrors)
  if (invalidKeys.length) {
    setFeedback('bad', '有 ' + invalidKeys.length + ' 项填写有误，已定位到第一项，请修正后再保存。')
    focusField(invalidKeys[0])
    return
  }
  const body = buildPayload(targets)
  const keys = Object.keys(body)
  saving.value = true
  try {
    const result = await api('/settings', { method: 'POST', body })
    if (result && result.accepted === false) {
      setFeedback('bad', result.message || '保存失败，请检查填写内容后重试。')
      return
    }
    adoptWriteResult(result, keys, body)
    setFeedback('ok', (result?.message || '已生效') + ' · 保存了 ' + keys.length + ' 项修改')
  } catch (error) {
    setFeedback('bad', saveErrorText(error))
  } finally {
    saving.value = false
  }
}

/** 单个字段恢复默认：提交 { key: null } */
async function restoreField(field) {
  if (busy.value) return
  const key = field.backendKey
  restoring.value = key
  clearFeedback()
  try {
    const result = await api('/settings', { method: 'POST', body: { [key]: null } })
    if (result && result.accepted === false) {
      setFeedback('bad', result.message || '恢复默认失败')
      return
    }
    adoptWriteResult(result, [key], { [key]: null })
    setFeedback('ok', '已恢复默认：' + field.label)
  } catch (error) {
    setFeedback('bad', '恢复默认失败：' + (error?.message || '未知错误') + '。当前内容已保留，可稍后重试。')
  } finally {
    restoring.value = ''
  }
}

/** 本组里「已覆盖」或「有未保存修改」的字段（整组恢复时一并重置） */
function groupRestoreKeys(group) {
  return group.fields.filter(field => field.overridden || isDirty(field)).map(field => field.backendKey)
}

async function restoreGroup(group) {
  if (busy.value) return
  const keys = groupRestoreKeys(group)
  if (!keys.length) return
  if (group.fields.some(field => isDirty(field))) {
    const confirmed = window.confirm('恢复本组默认会丢弃本组还没保存的修改，并清空本组已覆盖的设置，确定继续？')
    if (!confirmed) return
  }
  restoring.value = 'group:' + group.key
  clearFeedback()
  const body = {}
  for (const key of keys) body[key] = null
  try {
    const result = await api('/settings', { method: 'POST', body })
    if (result && result.accepted === false) {
      setFeedback('bad', result.message || '恢复本组默认失败')
      return
    }
    adoptWriteResult(result, keys, body)
    setFeedback('ok', '已恢复本组默认：' + group.title + '（' + keys.length + ' 项）')
  } catch (error) {
    setFeedback('bad', '恢复本组默认失败：' + (error?.message || '未知错误') + '。当前内容已保留，可稍后重试。')
  } finally {
    restoring.value = ''
  }
}

async function loadSettings() {
  loading.value = true
  loadError.value = ''
  clearFeedback()
  try {
    const data = await api('/settings')
    const snap = normalizeSnapshot(data)
    snapshot.value = snap
    const fields = resolveFields(snap)
    const nextDraft = {}
    for (const field of fields) nextDraft[field.backendKey] = toDraft(field, field.value)
    draft.value = nextDraft
    errors.value = {}
    hasLoaded.value = true
  } catch (error) {
    const message = error?.message || '未知错误'
    if (!hasLoaded.value) loadError.value = message
    else setFeedback('bad', '重新读取设置失败：' + message + '（当前显示的是上次读取的内容）')
  } finally {
    loading.value = false
  }
}

/* ------------------------------------------------------------------ *
 * 展示辅助
 * ------------------------------------------------------------------ */

function charCount(field) {
  return String(draft.value[field.backendKey] ?? '').length
}

function openidCount(value) {
  return String(value ?? '')
    .split(/[\s,，;；]+/)
    .filter(part => part.trim() !== '')
    .length
}

function openidCountText(field) {
  const raw = String(draft.value[field.backendKey] ?? '').trim()
  if (!raw) return '留空（不限制）'
  return '已填 ' + openidCount(raw) + ' 个'
}

function defaultPreview(field) {
  if (field.type === 'boolean') return toBool(field.default, false) ? '开启' : '关闭'
  const text = String(field.default ?? '').trim()
  if (!text) return '空'
  return text.length > 28 ? text.slice(0, 28) + '…' : text
}

function rangeText(field) {
  const parts = []
  const hasMin = field.min !== null && field.min !== undefined
  const hasMax = field.max !== null && field.max !== undefined
  if (hasMin && hasMax) {
    const suffix = field.unit === '%' ? '%' : (field.unit ? ' ' + field.unit : '')
    parts.push('范围 ' + field.min + '~' + field.max + suffix)
  }
  if (field.default !== null && field.default !== undefined && field.default !== '') {
    parts.push('默认 ' + field.default + (field.unit === '%' ? '%' : ''))
  }
  return parts.join(' · ')
}

/** 标签里已经带单位（后端 label 常写成「……（秒）」）时，输入框旁不再重复显示单位 */
function showUnit(field) {
  return Boolean(field.unit) && !field.label.includes(field.unit)
}

function showFoot(field) {
  if (errors.value[field.backendKey]) return true
  if (field.countMode === 'chars' && field.maxLength) return true
  if (field.countMode === 'entries') return true
  if (field.overridden && (field.type === 'text' || field.type === 'textarea')) return true
  return false
}

const replyConflict = computed(() => {
  const split = fieldByCatalogKey('replySplitEnabled')
  const stream = fieldByCatalogKey('streamingEnabled')
  if (!split || !stream) return false
  return toBool(draft.value[split.backendKey], false) && toBool(draft.value[stream.backendKey], false)
})

const sisterNote = computed(() => {
  const toggle = fieldByCatalogKey('groupReplyBots')
  const appId = fieldByCatalogKey('sisterBotAppId')
  if (!toggle || !appId) return ''
  const on = toBool(draft.value[toggle.backendKey], false)
  const appIdValue = String(draft.value[appId.backendKey] ?? '').trim()
  if (!on && appIdValue) return '互聊开关还没打开：填了姐姐的 AppID 也不会接她的话，要启用请打开上面的「允许接另一个机器人的话」。'
  if (on && !appIdValue) return '互聊开关已打开，但还没填姐姐的 AppID：群里的「@姐姐」暂时不会转成对她的提及，建议填上。'
  return ''
})

/* ------------------------------------------------------------------ *
 * 记忆周报
 * ------------------------------------------------------------------ */

const weeklyExists = computed(() => Boolean(weekly.value))
const weeklyApplied = computed(() => {
  const raw = weekly.value?.appliedAt
  return Boolean(raw && String(raw) !== 'null')
})
const dupCount = computed(() => {
  const groups = weekly.value?.suggestions?.duplicateGroups
  return Array.isArray(groups) ? groups.length : 0
})
const promoCount = computed(() => {
  const items = weekly.value?.suggestions?.promoteToProfile
  return Array.isArray(items) ? items.length : 0
})
const weeklySuggestionTotal = computed(() => dupCount.value + promoCount.value)
const weeklySuggestionsNote = computed(() => {
  const note = weekly.value?.suggestions?.note
  return typeof note === 'string' && note.trim() ? note.trim() : ''
})
const weeklyKindText = computed(() => {
  const kind = String(weekly.value?.kind || '').toUpperCase()
  if (kind === 'DRY_RUN') return '仅预览 · 未发送'
  if (kind === 'DELIVERED') return weekly.value?.delivered ? '已投递' : '已生成 · 未投递'
  return ''
})

function formatTime(value) {
  if (value === null || value === undefined || value === '') return ''
  const text = String(value).trim()
  if (!text || text === 'null') return ''
  const match = text.match(/^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})/)
  if (match) return match[1] + ' ' + match[2]
  return text.length > 16 ? text.slice(0, 16) : text
}

const weeklyGeneratedText = computed(() => formatTime(weekly.value?.generatedAt))
const weeklyAppliedText = computed(() => formatTime(weekly.value?.appliedAt))
const weeklyBusy = computed(() => generating.value || applying.value)

const weeklySuggestionLine = computed(() => {
  if (!weekly.value) return ''
  if (!weeklySuggestionTotal.value) return '这期周报没有整理建议，应用不会改动记忆。'
  const parts = []
  if (dupCount.value) parts.push('合并 ' + dupCount.value + ' 组重复经历')
  if (promoCount.value) parts.push('晋升 ' + promoCount.value + ' 条为长期画像')
  return '本期将' + parts.join('、') + '。'
})

const weeklyApplyHint = computed(() => {
  if (weeklyApplied.value) return '最近一期周报的建议已经应用过了'
  if (!weeklyExists.value) return '还没有周报可以应用'
  if (generating.value) return '正在生成周报，请稍候'
  return '确认后应用最近一期周报里的整理建议'
})

async function loadWeekly(silent = false) {
  if (!silent) weeklyLoading.value = true
  try {
    const data = await api('/memory/weekly/latest')
    const exists = Boolean(
      data
      && typeof data === 'object'
      && data.exists !== false
      && Object.keys(data).length > 0
    )
    weekly.value = exists ? data : null
    weeklyError.value = ''
    return true
  } catch (error) {
    weeklyError.value = error?.message || '未知错误'
    return false
  } finally {
    if (!silent) weeklyLoading.value = false
  }
}

/** 生成一期周报：POST generate → 再 GET latest 拿完整状态（kind/appliedAt 等） */
async function generateWeekly() {
  if (weeklyBusy.value) return
  generating.value = true
  weeklyFeedback.value = null
  const previousId = weekly.value?.reportId
  try {
    const result = await api('/memory/weekly/generate?useLlm=true&publish=false', { method: 'POST' })
    if (result && result.accepted === false) {
      weeklyFeedback.value = { tone: 'bad', text: result.message || '生成失败，请稍后重试。' }
      return
    }
    const refreshed = await loadWeekly(true)
    if (!refreshed || !weekly.value) {
      // latest 没取到时退而用 generate 的返回内容，至少让用户看到这一期预览
      if (result && (result.summary || result.reportId !== undefined)) {
        weekly.value = {
          ...result,
          exists: true,
          kind: result.kind || 'DRY_RUN',
          delivered: Boolean(result.delivered),
          appliedAt: result.appliedAt || ''
        }
        weeklyError.value = ''
      }
    }
    weeklyFeedback.value = { tone: 'ok', text: '已生成一期周报（只预览，未发送）。' }
  } catch (error) {
    const message = error?.message || '未知错误'
    if (/超时/.test(message)) {
      // 请求超时但后端可能已经生成完：拉一次 latest 看看
      const refreshed = await loadWeekly(true)
      if (refreshed && weekly.value && weekly.value.reportId !== previousId) {
        weeklyFeedback.value = { tone: 'ok', text: '周报已生成（只预览，未发送）。请求虽然超时了，但报告已经落库。' }
      } else {
        weeklyFeedback.value = {
          tone: 'bad',
          text: '生成请求超时（15 秒）——模型可能还在后台生成，稍等片刻后点「刷新最近一期」查看；也可以重新生成。'
        }
      }
    } else {
      weeklyFeedback.value = { tone: 'bad', text: '生成失败：' + message }
    }
  } finally {
    generating.value = false
  }
}

function askApply() {
  if (weeklyBusy.value || !weeklyExists.value || weeklyApplied.value) return
  confirmApply.value = true
}

function cancelApply() {
  if (applying.value) return
  confirmApply.value = false
}

/** 应用最近一期周报的建议：确认后 POST apply；成功/失败都反馈，并刷新最新状态 */
async function applyWeekly() {
  if (applying.value) return
  applying.value = true
  weeklyFeedback.value = null
  try {
    const result = await api('/memory/weekly/apply', { method: 'POST' })
    const message = result?.message || '已应用最近一期周报的建议'
    const tone = /已经应用过|还没有周报/.test(message) ? 'warn' : 'ok'
    weeklyFeedback.value = { tone, text: message }
    confirmApply.value = false
    const refreshed = await loadWeekly(true)
    if (!refreshed && weekly.value && tone === 'ok') {
      // 刷新失败时本地先记为已应用，避免按钮还能被重复点
      weekly.value = { ...weekly.value, appliedAt: new Date().toISOString() }
    }
  } catch (error) {
    weeklyFeedback.value = {
      tone: 'bad',
      text: '应用失败：' + (error?.message || '未知错误') + '。建议没有被改动，可稍后重试。'
    }
    confirmApply.value = false
    await loadWeekly(true)
  } finally {
    applying.value = false
  }
}

/* ------------------------------------------------------------------ *
 * 跳转 / 生命周期
 * ------------------------------------------------------------------ */

function scrollToSection(key) {
  const id = key === 'weekly' ? 'settings-group-weekly' : 'settings-group-' + key
  const target = document.getElementById(id)
  if (!target) return
  target.scrollIntoView({ behavior: prefersReducedMotion() ? 'auto' : 'smooth', block: 'start' })
}

function onWindowKeydown(event) {
  if (event.key === 'Escape' && confirmApply.value && !applying.value) cancelApply()
}

watch(confirmApply, async open => {
  if (typeof document !== 'undefined') {
    if (open) {
      previousOverflow = document.body.style.overflow
      document.body.style.overflow = 'hidden'
    } else {
      document.body.style.overflow = previousOverflow
    }
  }
  if (open) {
    await nextTick()
    if (cancelButton.value) cancelButton.value.focus()
  }
})

onMounted(() => {
  loadSettings()
  loadWeekly()
  window.addEventListener('keydown', onWindowKeydown)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onWindowKeydown)
  if (feedbackTimer) clearTimeout(feedbackTimer)
  if (typeof document !== 'undefined') document.body.style.overflow = previousOverflow
})
</script>

<template>
  <div class="settings-page">
    <header class="glass settings-bar">
      <div class="settings-bar-row">
        <div class="settings-heading">
          <h2>设置</h2>
          <span class="save-state" :class="'is-' + saveStateTone">{{ saveStateText }}</span>
        </div>
        <button
          type="button"
          class="btn btn-primary save-btn"
          :disabled="saveDisabled"
          :title="saveDisabled ? (dirtyCount ? '正在保存或恢复默认，请稍候' : '没有未保存的修改') : '保存所有修改'"
          @click="saveAll"
        >
          <span v-if="saving" class="spinner" aria-hidden="true"></span>
          {{ saving ? '保存中…' : (dirtyCount ? '保存修改（' + dirtyCount + '）' : '保存修改') }}
        </button>
      </div>
      <p class="settings-lead">
        人设、群聊行为、回复体验与访问白名单都在这里；改完点「保存修改」立即生效，不用重启。
        带「已覆盖为自定义」的项可以单独恢复默认。
      </p>
    </header>

    <div class="stack settings-body">
      <nav v-if="allFields.length" class="jump-row" aria-label="设置分组跳转">
        <button
          v-for="item in jumpItems"
          :key="item.key"
          type="button"
          class="jump-chip"
          @click="scrollToSection(item.key)"
        >{{ item.label }}</button>
      </nav>

      <div v-if="loading && !hasLoaded" class="glass panel state-card" role="status">
        <span class="spinner" aria-hidden="true"></span>
        <span>正在读取设置…</span>
      </div>

      <div v-else-if="loadError && !hasLoaded" class="glass panel state-card state-bad">
        <div class="state-title">读取设置失败</div>
        <p class="state-text">{{ loadError }}。请检查网络或登录状态后重试。</p>
        <button type="button" class="btn btn-primary" :disabled="loading" @click="loadSettings">
          {{ loading ? '读取中…' : '重新读取' }}
        </button>
      </div>

      <template v-else>
        <div v-if="!allFields.length" class="glass panel state-card">
          <div class="state-title">没有读到可编辑的设置项</div>
          <p class="state-text">当前服务端没有返回可识别的设置，可能是版本还没同步；稍后再试或联系维护者。</p>
          <button type="button" class="btn" :disabled="loading" @click="loadSettings">重新读取</button>
        </div>

        <template v-else>
          <section
            v-for="group in groupViews"
            :id="'settings-group-' + group.key"
            :key="group.key"
            class="glass panel group-card"
          >
            <div class="group-head">
              <div class="group-head-main">
                <span class="group-icon" aria-hidden="true">
                  <svg
                    viewBox="0 0 24 24" width="18" height="18" fill="none"
                    stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"
                  >
                    <path
                      v-for="(path, index) in group.icon"
                      :key="index"
                      :d="path.d"
                      :stroke-width="path.w || 1.7"
                    />
                  </svg>
                </span>
                <div class="group-heading">
                  <h2>{{ group.title }}</h2>
                  <p class="group-hint">{{ group.hint }}</p>
                </div>
              </div>
              <button
                v-if="groupRestoreKeys(group).length"
                type="button"
                class="restore-group-btn"
                :disabled="busy"
                @click="restoreGroup(group)"
              >{{ restoring === 'group:' + group.key ? '正在恢复…' : '恢复本组默认' }}</button>
            </div>

            <div v-if="!group.fields.length" class="group-placeholder">
              当前服务端版本还没有提供这组设置，更新后会自动出现在这里。
            </div>

            <template v-for="block in group.blocks" :key="block.id">
              <div v-if="block.type === 'subhead'" class="subhead">
                <h3>{{ block.title }}</h3>
                <span v-if="block.hint">{{ block.hint }}</span>
              </div>

              <div v-else class="field-grid" :class="block.layout">
                <div
                  v-for="field in block.fields"
                  :id="'setting-' + field.backendKey"
                  :key="field.backendKey"
                  class="field-tile"
                  :class="[
                    'type-' + field.type,
                    {
                      'is-dirty': isDirty(field),
                      'is-invalid': Boolean(errors[field.backendKey]),
                      'is-overridden': field.overridden
                    }
                  ]"
                >
                  <div class="tile-head">
                    <div class="tile-heading">
                      <label
                        v-if="field.type !== 'select'"
                        class="tile-label"
                        :for="'input-' + field.backendKey"
                      >{{ field.label }}</label>
                      <span v-else class="tile-label">{{ field.label }}</span>
                      <div v-if="field.overridden || isDirty(field)" class="badge-row">
                        <span v-if="field.overridden" class="tag custom">已覆盖为自定义</span>
                        <span v-if="isDirty(field)" class="tag dirty">未保存</span>
                        <button
                          v-if="field.overridden"
                          type="button"
                          class="restore-btn"
                          :disabled="busy"
                          @click="restoreField(field)"
                        >{{ restoring === field.backendKey ? '恢复中…' : '恢复默认' }}</button>
                      </div>
                    </div>
                    <div v-if="field.type === 'boolean'" class="switch-wrap">
                      <span class="switch-state" :class="{ on: Boolean(draft[field.backendKey]) }">
                        {{ draft[field.backendKey] ? '已开启' : '已关闭' }}
                      </span>
                      <button
                        :id="'input-' + field.backendKey"
                        type="button"
                        class="switch"
                        :class="{ on: Boolean(draft[field.backendKey]) }"
                        role="switch"
                        :aria-checked="Boolean(draft[field.backendKey])"
                        :aria-label="field.label"
                        :disabled="saving"
                        @click="toggleField(field)"
                      >
                        <span class="switch-knob" aria-hidden="true"></span>
                      </button>
                    </div>
                  </div>

                  <p class="field-desc">{{ field.description }}</p>
                  <p v-if="field.remark" class="field-remark">{{ field.remark }}</p>

                  <template v-if="field.type === 'textarea'">
                    <textarea
                      :id="'input-' + field.backendKey"
                      v-model="draft[field.backendKey]"
                      class="prompt-input"
                      :class="{ 'mono-input': field.mono }"
                      :rows="field.rows"
                      :maxlength="field.maxLength || undefined"
                      :placeholder="field.placeholder"
                      :disabled="saving"
                      :aria-invalid="errors[field.backendKey] ? 'true' : undefined"
                      @input="clearError(field.backendKey)"
                    ></textarea>
                  </template>

                  <template v-else-if="field.type === 'number'">
                    <div class="num-control">
                      <input
                        :id="'input-' + field.backendKey"
                        v-model="draft[field.backendKey]"
                        class="num-input"
                        type="number"
                        inputmode="numeric"
                        step="1"
                        :min="field.min ?? undefined"
                        :max="field.max ?? undefined"
                        :disabled="saving"
                        :aria-invalid="errors[field.backendKey] ? 'true' : undefined"
                        @input="clearError(field.backendKey)"
                      >
                      <span v-if="showUnit(field)" class="num-unit">{{ field.unit }}</span>
                      <span v-if="rangeText(field)" class="range-hint">{{ rangeText(field) }}</span>
                    </div>
                  </template>

                  <template v-else-if="field.type === 'select' && field.segment">
                    <div class="segment seg-wide" role="group" :aria-label="field.label">
                      <button
                        v-for="option in field.options"
                        :key="option.value"
                        type="button"
                        :class="{ active: draft[field.backendKey] === option.value }"
                        :aria-pressed="draft[field.backendKey] === option.value"
                        :disabled="saving"
                        @click="chooseOption(field, option.value)"
                      >{{ option.label }}</button>
                    </div>
                  </template>

                  <template v-else-if="field.type === 'select'">
                    <select
                      :id="'input-' + field.backendKey"
                      v-model="draft[field.backendKey]"
                      class="tile-select"
                      :disabled="saving"
                      @change="clearError(field.backendKey)"
                    >
                      <option v-for="option in field.options" :key="option.value" :value="option.value">
                        {{ option.label }}
                      </option>
                    </select>
                  </template>

                  <template v-else-if="field.type === 'text'">
                    <input
                      :id="'input-' + field.backendKey"
                      v-model="draft[field.backendKey]"
                      class="text-input"
                      type="text"
                      :maxlength="field.maxLength || undefined"
                      :placeholder="field.placeholder"
                      autocomplete="off"
                      spellcheck="false"
                      :disabled="saving"
                      :aria-invalid="errors[field.backendKey] ? 'true' : undefined"
                      @input="clearError(field.backendKey)"
                    >
                  </template>

                  <div v-if="showFoot(field)" class="field-foot">
                    <span
                      v-if="field.countMode === 'chars' && field.maxLength"
                      class="counter"
                      :class="{ 'is-over': charCount(field) > field.maxLength }"
                    >{{ charCount(field) }} / {{ field.maxLength }} 字</span>
                    <span v-else-if="field.countMode === 'entries'" class="counter">{{ openidCountText(field) }}</span>
                    <span v-if="errors[field.backendKey]" class="field-error">{{ errors[field.backendKey] }}</span>
                    <span
                      v-else-if="field.overridden && (field.type === 'text' || field.type === 'textarea')"
                      class="default-hint"
                    >默认：{{ defaultPreview(field) }}</span>
                  </div>
                </div>
              </div>
            </template>

            <p v-if="group.key === 'sister' && sisterNote" class="group-note">{{ sisterNote }}</p>
            <p v-if="group.key === 'reply' && replyConflict" class="group-note">
              多气泡回复与流式输出同时开启：第一条气泡会边生成边显示，其余气泡仍按多气泡发送。
            </p>
          </section>
        </template>
      </template>

      <!-- 记忆周报：按钮区，不是 settings key -->
      <section id="settings-group-weekly" class="glass panel group-card weekly-card">
        <div class="group-head">
          <div class="group-head-main">
            <span class="group-icon" aria-hidden="true">
              <svg
                viewBox="0 0 24 24" width="18" height="18" fill="none"
                stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"
              >
                <path
                  v-for="(path, index) in ICON_PATHS.weekly"
                  :key="index"
                  :d="path.d"
                  :stroke-width="path.w || 1.7"
                />
              </svg>
            </span>
            <div class="group-heading">
              <h2>记忆周报</h2>
              <p class="group-hint">
                每周回顾记忆库的变化并给出整理建议。生成只落库预览、不发送消息；应用建议会合并重复经历、把合适的 TASK 晋升为长期画像，确认后才会写库。
              </p>
            </div>
          </div>
        </div>

        <div class="weekly-actions">
          <button
            type="button"
            class="btn btn-primary weekly-generate"
            :disabled="weeklyBusy"
            @click="generateWeekly"
          >
            <span v-if="generating" class="spinner" aria-hidden="true"></span>
            {{ generating ? '正在生成…' : '生成一期周报（只预览，不发送）' }}
          </button>
          <button
            type="button"
            class="btn weekly-apply"
            :disabled="weeklyBusy || weeklyLoading || !weeklyExists || weeklyApplied"
            :title="weeklyApplyHint"
            @click="askApply"
          >{{ applying ? '正在应用…' : '应用最近一期周报的建议' }}</button>
          <button
            type="button"
            class="btn btn-ghost weekly-refresh"
            :disabled="weeklyLoading || weeklyBusy"
            @click="loadWeekly()"
          >{{ weeklyLoading ? '读取中…' : '刷新最近一期' }}</button>
        </div>

        <p v-if="generating" class="weekly-progress" role="status">
          <span class="spinner" aria-hidden="true"></span>
          正在生成周报，需要调用一次模型，可能要等十几秒；期间不要关闭页面。
        </p>

        <div
          v-if="weeklyFeedback"
          class="feedback-banner weekly-feedback"
          :class="weeklyFeedback.tone"
          role="status"
          aria-live="polite"
        >
          <span class="fb-dot" aria-hidden="true"></span>
          <span class="fb-text">{{ weeklyFeedback.text }}</span>
          <button type="button" class="fb-close" aria-label="关闭提示" @click="weeklyFeedback = null">×</button>
        </div>

        <div v-if="weeklyLoading && !weekly" class="weekly-state" role="status">
          <span class="spinner" aria-hidden="true"></span>
          <span>正在读取最近一期周报…</span>
        </div>

        <div v-else-if="weeklyError && !weekly" class="weekly-state weekly-state-bad">
          <span>读取最近一期周报失败：{{ weeklyError }}</span>
          <button type="button" class="btn btn-sm" @click="loadWeekly()">重试</button>
        </div>

        <div v-else-if="weekly" class="weekly-report">
          <div class="weekly-meta">
            <span class="tag" :class="weeklyApplied ? 'ok' : 'warn'">{{ weeklyApplied ? '已应用' : '未应用' }}</span>
            <span v-if="weeklyKindText" class="tag">{{ weeklyKindText }}</span>
            <span class="tag">整理建议 {{ weeklySuggestionTotal }} 条</span>
            <span v-if="weeklyGeneratedText" class="weekly-when">生成于 {{ weeklyGeneratedText }}</span>
            <span v-if="weeklyApplied && weeklyAppliedText" class="weekly-when">应用于 {{ weeklyAppliedText }}</span>
          </div>
          <div class="weekly-summary" role="article">{{ weekly.summary || '（本期周报没有摘要）' }}</div>
          <div class="weekly-suggest">
            <span class="suggest-item"><span class="suggest-k">合并重复经历</span><span class="suggest-v">{{ dupCount }} 组</span></span>
            <span class="suggest-item"><span class="suggest-k">晋升长期画像</span><span class="suggest-v">{{ promoCount }} 条</span></span>
          </div>
          <p v-if="weeklySuggestionsNote" class="weekly-note weekly-note-warn">整理建议生成提示：{{ weeklySuggestionsNote }}</p>
          <p v-if="weeklyError" class="weekly-note weekly-note-warn">刷新最近一期失败：{{ weeklyError }}（下方是上次读取到的内容）</p>
        </div>

        <div v-else class="weekly-empty">
          <div class="weekly-empty-title">还没有周报</div>
          <p>点上面的「生成一期周报」先预览一期；生成只落库预览，不会发消息给任何人。</p>
        </div>
      </section>
    </div>

    <!-- 底部浮动操作条 / 提示：不跟随页面滚动，也不和顶栏、页签抢吸顶位置 -->
    <div v-if="showDock" class="save-dock">
      <div
        v-if="feedback"
        class="feedback-banner dock-feedback"
        :class="feedback.tone"
        role="status"
        aria-live="polite"
      >
        <span class="fb-dot" aria-hidden="true"></span>
        <span class="fb-text">{{ feedback.text }}</span>
        <button type="button" class="fb-close" aria-label="关闭提示" @click="clearFeedback">×</button>
      </div>
      <div v-if="dirtyCount || saving" class="dock-bar">
        <div class="dock-info">
          <span class="dock-dot" aria-hidden="true"></span>
          <span class="dock-text">{{ saving ? '正在保存…' : '有 ' + dirtyCount + ' 项修改还没保存' }}</span>
        </div>
        <button type="button" class="btn btn-primary dock-save" :disabled="saveDisabled" @click="saveAll">
          <span v-if="saving" class="spinner" aria-hidden="true"></span>
          {{ saving ? '保存中…' : '保存修改' }}
        </button>
      </div>
    </div>

    <Teleport to="body">
      <div v-if="confirmApply" class="settings-modal" role="presentation" @click.self="cancelApply">
        <div class="modal-card" role="dialog" aria-modal="true" aria-labelledby="weekly-confirm-title">
          <div class="modal-icon" aria-hidden="true">!</div>
          <h3 id="weekly-confirm-title">应用最近一期周报的建议？</h3>
          <p class="modal-text">
            会按最近一期周报里的整理建议合并重复经历、把建议的 TASK 晋升为长期画像，直接修改记忆库，应用后不能自动撤销。
          </p>
          <div v-if="weeklySuggestionLine" class="modal-summary">{{ weeklySuggestionLine }}</div>
          <div class="modal-actions">
            <button ref="cancelButton" type="button" class="btn" :disabled="applying" @click="cancelApply">取消</button>
            <button type="button" class="btn btn-primary" :disabled="applying" @click="applyWeekly">
              <span v-if="applying" class="spinner" aria-hidden="true"></span>
              {{ applying ? '正在应用…' : '确认应用' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.settings-page { display: block; }

/* ── 顶部标题与保存入口（不吸顶：顶栏与页签本身已经吸顶，再叠一层会互相遮挡） ── */
.settings-bar {
  margin-bottom: 12px;
  padding: 13px 18px;
  border-radius: var(--r);
}
.settings-bar-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px 14px;
  flex-wrap: wrap;
}
.settings-heading { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; min-width: 0; }
.settings-heading h2 { margin: 0; font-size: 18px; font-weight: 600; letter-spacing: .3px; color: var(--ink); line-height: 1.35; }
.save-state {
  display: inline-flex; align-items: center; height: 24px; padding: 0 9px;
  border-radius: 999px; border: 1px solid var(--line);
  background: var(--chip-bg); color: var(--muted);
  font-size: 12px; line-height: 1; white-space: nowrap;
}
.save-state.is-dirty {
  color: var(--warn-ink); background: var(--warn-soft);
  border-color: color-mix(in srgb, var(--warn) 38%, transparent);
}
.save-state.is-busy {
  color: color-mix(in srgb, var(--brand) 85%, var(--ink)); background: var(--brand-soft);
  border-color: color-mix(in srgb, var(--brand) 32%, transparent);
}
.save-state.is-clean {
  color: var(--ok-ink); background: var(--ok-soft);
  border-color: color-mix(in srgb, var(--ok) 32%, transparent);
}
.save-btn { min-width: 118px; height: 40px; padding: 0 18px; }
.save-btn .spinner { width: 13px; height: 13px; }
.settings-lead { margin: 7px 0 0; font-size: 12.5px; line-height: 1.65; color: var(--muted); }

/* ── 反馈条 ── */
.feedback-banner {
  display: flex; align-items: flex-start; gap: 8px;
  margin-top: 10px; padding: 9px 10px 9px 12px;
  border-radius: 12px; font-size: 13px; line-height: 1.55;
  border: 1px solid var(--line); background: var(--chip-bg); color: var(--ink-2);
  animation: feedback-in .18s ease-out;
}
@keyframes feedback-in {
  from { opacity: 0; transform: translateY(-3px); }
  to { opacity: 1; transform: none; }
}
.feedback-banner.ok {
  color: var(--ok-ink); background: var(--ok-soft);
  border-color: color-mix(in srgb, var(--ok) 36%, transparent);
}
.feedback-banner.bad {
  color: var(--bad-ink); background: var(--bad-soft);
  border-color: color-mix(in srgb, var(--bad) 36%, transparent);
}
.feedback-banner.warn {
  color: var(--warn-ink); background: var(--warn-soft);
  border-color: color-mix(in srgb, var(--warn) 36%, transparent);
}
.fb-dot { flex: 0 0 7px; width: 7px; height: 7px; border-radius: 50%; background: currentColor; margin-top: 6px; }
.fb-text { flex: 1 1 auto; min-width: 0; word-break: break-word; }
.fb-close {
  flex: 0 0 24px; width: 24px; height: 24px; padding: 0;
  display: inline-flex; align-items: center; justify-content: center;
  border: 0; border-radius: 7px; background: transparent;
  color: inherit; opacity: .6; font-size: 16px; line-height: 1;
}
.fb-close:hover { opacity: 1; background: color-mix(in srgb, currentColor 12%, transparent); }

/* ── 底部浮动操作条 / 提示（固定视口底部；不参与吸顶堆叠） ── */
.save-dock {
  position: fixed;
  left: 50%;
  bottom: calc(14px + env(safe-area-inset-bottom, 0px));
  transform: translateX(-50%);
  z-index: 35;
  width: min(580px, calc(100vw - 20px));
  display: flex;
  flex-direction: column;
  gap: 8px;
  pointer-events: none;
}
.save-dock > * { pointer-events: auto; }
.dock-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 10px;
  padding: 8px 9px 8px 14px;
  border-radius: 16px;
  border: 1px solid var(--line-strong);
  background: var(--th-bg);
  box-shadow: 0 12px 34px rgba(8, 12, 20, .22), 0 1px 0 rgba(255, 255, 255, .35) inset;
  backdrop-filter: blur(18px) saturate(140%);
  animation: dock-in .2s cubic-bezier(.2, .8, .3, 1);
}
@keyframes dock-in {
  from { opacity: 0; transform: translateY(8px); }
  to { opacity: 1; transform: none; }
}
.dock-info { display: flex; align-items: center; gap: 8px; min-width: 0; }
.dock-dot {
  flex: 0 0 8px; width: 8px; height: 8px; border-radius: 50%;
  background: var(--warn); box-shadow: 0 0 0 3px var(--warn-soft);
}
.dock-text { font-size: 13px; line-height: 1.4; color: var(--ink-2); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.dock-save { flex: 0 0 auto; height: 40px; min-width: 108px; padding: 0 18px; }
.dock-save .spinner { width: 13px; height: 13px; }
.dock-feedback {
  margin-top: 0;
  background: var(--th-bg);
  border-color: var(--line-strong);
  box-shadow: 0 10px 28px rgba(8, 12, 20, .18);
  backdrop-filter: blur(18px) saturate(140%);
  max-height: 42vh;
  overflow-y: auto;
}
.dock-feedback.ok {
  background: color-mix(in srgb, var(--ok) 14%, var(--th-bg));
  border-color: color-mix(in srgb, var(--ok) 42%, transparent);
}
.dock-feedback.bad {
  background: color-mix(in srgb, var(--bad) 14%, var(--th-bg));
  border-color: color-mix(in srgb, var(--bad) 42%, transparent);
}
.dock-feedback.warn {
  background: color-mix(in srgb, var(--warn) 15%, var(--th-bg));
  border-color: color-mix(in srgb, var(--warn) 42%, transparent);
}

/* ── 分组跳转 ── */
.jump-row {
  display: flex; gap: 6px; overflow-x: auto; scrollbar-width: none;
  padding: 1px 2px 2px; margin: -2px 0 0;
}
.jump-row::-webkit-scrollbar { display: none; }
.jump-chip {
  flex: 0 0 auto; height: 30px; padding: 0 12px;
  border-radius: 999px; border: 1px solid var(--line);
  background: var(--chip-bg); color: var(--ink-2);
  font-size: 12.5px; line-height: 1; white-space: nowrap;
  transition: color .18s, border-color .18s, background .18s;
}
.jump-chip:hover { color: var(--ink); border-color: var(--accent-line); background: var(--btn-hover); }

/* ── 加载 / 空 / 错误状态 ── */
.state-card {
  display: flex; flex-direction: column; align-items: center; justify-content: center;
  gap: 10px; padding: 34px 20px; text-align: center;
  color: var(--ink-2); font-size: 13.5px;
}
.state-card .spinner { width: 18px; height: 18px; color: var(--brand); }
.state-title { font-size: 15px; font-weight: 600; color: var(--ink); }
.state-text { margin: 0; max-width: 460px; color: var(--muted); font-size: 13px; line-height: 1.7; }
.state-bad .state-title { color: var(--bad-ink); }

/* ── 分组卡片 ── */
.glass.panel.group-card {
  padding: 18px 20px 20px;
  /* 跳转落点让开吸顶的页签（0~52）与顶栏可见部分（~150） */
  scroll-margin-top: 160px;
}
.group-head {
  display: flex; align-items: flex-start; justify-content: space-between;
  gap: 10px 14px; flex-wrap: wrap; margin-bottom: 14px;
}
.group-head-main { display: flex; align-items: flex-start; gap: 11px; flex: 1 1 280px; min-width: 0; }
.group-icon {
  flex: 0 0 34px; width: 34px; height: 34px; margin-top: 1px;
  display: inline-flex; align-items: center; justify-content: center;
  border-radius: 11px; color: var(--brand);
  background: var(--brand-soft);
  border: 1px solid color-mix(in srgb, var(--brand) 26%, transparent);
}
.group-heading { min-width: 0; }
.group-heading h2 { margin: 0; font-size: 16px; font-weight: 600; letter-spacing: .2px; line-height: 1.4; color: var(--ink); }
.group-hint { margin: 4px 0 0; max-width: 780px; font-size: 12.5px; line-height: 1.65; color: var(--muted); }
.restore-group-btn {
  flex: 0 0 auto; height: 32px; padding: 0 12px; white-space: nowrap;
  border-radius: 9px; border: 1px solid var(--line-strong);
  background: var(--btn-bg); color: var(--ink-2); font-size: 12.5px;
  transition: color .18s, border-color .18s, background .18s;
}
.restore-group-btn:hover:not(:disabled) { color: var(--ink); border-color: var(--accent-line); background: var(--btn-hover); }
.group-placeholder {
  padding: 16px 15px; text-align: center;
  border: 1px dashed var(--line-strong); border-radius: var(--r-md);
  background: var(--detail-bg); color: var(--muted); font-size: 13px; line-height: 1.6;
}
.subhead {
  display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap;
  margin: 16px 0 10px; padding-top: 14px; border-top: 1px dashed var(--line);
}
.subhead h3 { margin: 0; font-size: 13px; font-weight: 600; letter-spacing: .2px; color: var(--ink-2); }
.subhead span { font-size: 12px; color: var(--muted); }
.group-note {
  margin: 12px 0 0; padding: 8px 11px; border-radius: 10px;
  border: 1px solid color-mix(in srgb, var(--warn) 32%, transparent);
  background: var(--warn-soft); color: var(--warn-ink);
  font-size: 12px; line-height: 1.6;
}

/* ── 字段网格 ── */
.field-grid { display: grid; gap: 12px; grid-template-columns: minmax(0, 1fr); align-items: stretch; }
.field-grid.cols-2 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.field-grid.cols-2 > :last-child:nth-child(odd) { grid-column: 1 / -1; }
.field-grid.cols-3 { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.field-grid.bot-num { grid-template-columns: repeat(3, minmax(0, 1fr)); }

.field-tile {
  display: flex; flex-direction: column; min-width: 0;
  padding: 13px 14px 12px;
  border: 1px solid var(--line);
  border-radius: var(--r-md);
  background: var(--kv-bg);
  transition: border-color .18s, box-shadow .18s, background .18s;
}
.field-tile:hover { border-color: var(--line-strong); }
.field-tile.is-dirty { border-color: color-mix(in srgb, var(--brand) 42%, var(--line)); }
.field-tile.is-invalid {
  border-color: color-mix(in srgb, var(--bad) 62%, var(--line));
  box-shadow: 0 0 0 3px var(--bad-soft);
}
.field-grid.stack .field-tile { padding: 15px 16px 13px; }

.tile-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px 10px; }
.tile-heading { flex: 1 1 auto; min-width: 0; }
.tile-label {
  display: inline-block; font-size: 14px; font-weight: 600;
  line-height: 1.45; letter-spacing: .1px; color: var(--ink);
}
.field-grid.stack .tile-label { font-size: 14.5px; }
.badge-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-top: 6px; }
.field-desc { margin: 6px 0 0; font-size: 12.5px; line-height: 1.65; color: var(--muted); word-break: break-word; }
.field-remark {
  margin: 7px 0 0; padding: 6px 9px; border-radius: 8px;
  background: var(--warn-soft); color: var(--warn-ink);
  font-size: 12px; line-height: 1.55;
}

/* 标签 */
.tag.custom {
  border-color: color-mix(in srgb, var(--brand) 34%, transparent);
  background: var(--brand-soft);
  color: color-mix(in srgb, var(--brand) 85%, var(--ink));
}
.tag.dirty {
  border-color: color-mix(in srgb, var(--warn) 40%, transparent);
  background: var(--warn-soft);
  color: var(--warn-ink);
}
.restore-btn {
  display: inline-flex; align-items: center; height: 28px; padding: 0 10px;
  border-radius: 8px; border: 1px solid var(--line-strong);
  background: var(--btn-bg); color: var(--ink-2);
  font-size: 12px; line-height: 1; white-space: nowrap;
  transition: color .18s, border-color .18s, background .18s;
}
.restore-btn:hover:not(:disabled) { color: var(--ink); border-color: var(--accent-line); background: var(--btn-hover); }

/* 开关 */
.switch-wrap { display: flex; align-items: center; gap: 7px; flex: 0 0 auto; padding-top: 1px; }
.switch-state { font-size: 11.5px; line-height: 1; color: var(--muted); white-space: nowrap; transition: color .18s; }
.switch-state.on { color: var(--brand); font-weight: 550; }
.switch {
  position: relative; flex: 0 0 44px; width: 44px; height: 26px; padding: 0;
  border-radius: 999px; border: 1px solid var(--line-strong);
  background: var(--track-bg); cursor: pointer;
  transition: background .18s, border-color .18s, box-shadow .18s;
}
.switch-knob {
  position: absolute; top: 2px; left: 2px; width: 20px; height: 20px;
  border-radius: 50%; background: #fff;
  box-shadow: 0 1px 3px rgba(15, 23, 42, .28);
  transition: transform .18s cubic-bezier(.4, 0, .2, 1);
}
.switch.on {
  background: var(--brand); border-color: var(--brand);
  box-shadow: 0 2px 8px color-mix(in srgb, var(--brand) 32%, transparent);
}
.switch.on .switch-knob { transform: translateX(18px); }
.switch:focus-visible { outline: none; box-shadow: 0 0 0 4px var(--brand-soft); }
.switch:disabled { opacity: .55; cursor: not-allowed; }

/* 文本域 */
.prompt-input {
  display: block; width: 100%; height: auto; min-height: 108px;
  margin-top: 10px; padding: 11px 13px;
  border-radius: var(--r-sm); border: 1px solid var(--line-strong);
  background: var(--field-bg); color: var(--ink);
  font-size: 14px; line-height: 1.72;
  resize: vertical;
  transition: border-color .18s, box-shadow .18s;
}
.prompt-input.mono-input { font-family: var(--mono); font-size: 13px; line-height: 1.8; }
.prompt-input::placeholder { color: var(--placeholder); }
.prompt-input:focus { outline: none; border-color: var(--accent-line); box-shadow: 0 0 0 4px var(--brand-soft); }
.prompt-input:disabled { opacity: .6; cursor: not-allowed; }

/* 数字 */
.num-control { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-top: 10px; }
.num-input {
  width: 104px; height: 38px; padding: 0 10px;
  font-size: 14px; font-weight: 550; font-variant-numeric: tabular-nums;
}
.num-unit { flex: 0 0 auto; font-size: 13px; color: var(--ink-2); }
.range-hint {
  margin-left: auto; font-size: 12px; line-height: 1.5;
  color: var(--muted); font-variant-numeric: tabular-nums;
}

/* 文本 / 下拉 / 分段 */
.text-input, .tile-select { width: 100%; height: 40px; margin-top: 10px; }
.seg-wide { display: flex; width: 100%; gap: 4px; margin-top: 10px; }
.seg-wide button { flex: 1 1 0; min-width: 0; height: 34px; }
.seg-wide button:hover:not(.active):not(:disabled) { background: var(--btn-bg); color: var(--ink); }
.seg-wide button:disabled { opacity: .55; cursor: not-allowed; }

/* 字段底部：字数 / 错误 / 默认值提示 */
.field-foot {
  display: flex; align-items: center; gap: 6px 10px; flex-wrap: wrap;
  margin-top: 8px; min-height: 17px;
  font-size: 12px; line-height: 1.5; color: var(--muted);
}
.counter { font-variant-numeric: tabular-nums; }
.counter.is-over { color: var(--bad-ink); font-weight: 600; }
.field-error { color: var(--bad-ink); font-size: 12.5px; font-weight: 500; line-height: 1.5; }
.default-hint { margin-left: auto; color: var(--muted); overflow-wrap: anywhere; }

/* 加载圈 */
.spinner {
  display: inline-block; flex: 0 0 auto; width: 13px; height: 13px;
  border-radius: 50%; border: 2px solid currentColor;
  border-left-color: transparent; border-bottom-color: transparent;
  opacity: .85; animation: spin .75s linear infinite;
}
@keyframes spin { to { transform: rotate(360deg); } }

/* ── 记忆周报 ── */
.weekly-actions { display: flex; align-items: center; gap: 9px; flex-wrap: wrap; }
.weekly-actions .btn { height: 38px; padding: 0 14px; font-size: 13.5px; }
.weekly-actions .spinner { width: 13px; height: 13px; }
.weekly-refresh { margin-left: auto; }
.weekly-progress {
  display: flex; align-items: center; gap: 7px;
  margin: 9px 0 0; font-size: 12.5px; line-height: 1.6; color: var(--muted);
}
.weekly-progress .spinner { color: var(--brand); }
.weekly-feedback { margin-top: 10px; }
.weekly-state {
  display: flex; align-items: center; gap: 8px;
  margin-top: 12px; padding: 12px 14px;
  border: 1px dashed var(--line-strong); border-radius: var(--r-md);
  background: var(--detail-bg); color: var(--muted); font-size: 13px; line-height: 1.6;
}
.weekly-state .spinner { width: 14px; height: 14px; color: var(--brand); }
.weekly-state-bad {
  justify-content: space-between; flex-wrap: wrap;
  color: var(--bad-ink); background: var(--bad-soft);
  border-color: color-mix(in srgb, var(--bad) 40%, transparent);
}
.weekly-state-bad .btn { flex: 0 0 auto; }
.weekly-report { margin-top: 12px; }
.weekly-meta { display: flex; align-items: center; gap: 6px 8px; flex-wrap: wrap; margin-bottom: 9px; }
.weekly-when { font-size: 12px; color: var(--muted); }
.weekly-summary {
  padding: 13px 15px;
  border: 1px solid var(--line); border-radius: var(--r-md);
  background: var(--kv-bg); color: var(--code-ink);
  font-family: var(--mono); font-size: 13px; line-height: 1.8;
  white-space: pre-wrap; word-break: break-word; overflow-wrap: anywhere;
  max-height: 380px; overflow-y: auto;
}
.weekly-suggest { display: flex; gap: 7px; flex-wrap: wrap; margin-top: 9px; }
.suggest-item {
  display: inline-flex; align-items: baseline; gap: 5px;
  padding: 5px 10px; border: 1px solid var(--line); border-radius: 9px;
  background: var(--chip-bg); font-size: 12px; line-height: 1.5;
}
.suggest-k { color: var(--muted); }
.suggest-v { font-weight: 600; color: var(--ink); font-variant-numeric: tabular-nums; }
.weekly-note { margin: 9px 0 0; font-size: 12.5px; line-height: 1.6; color: var(--muted); }
.weekly-note-warn { color: var(--warn-ink); }
.weekly-empty {
  margin-top: 12px; padding: 22px 16px; text-align: center;
  border: 1px dashed var(--line-strong); border-radius: var(--r-md);
  background: var(--detail-bg);
}
.weekly-empty-title { font-size: 14px; font-weight: 600; color: var(--ink-2); }
.weekly-empty p { margin: 5px auto 0; max-width: 460px; font-size: 12.5px; line-height: 1.7; color: var(--muted); }

/* ── 确认弹窗（Teleport 到 body，scoped 属性仍然生效） ── */
.settings-modal {
  position: fixed; inset: 0; z-index: 300;
  display: flex; align-items: center; justify-content: center;
  padding: 20px;
  background: rgba(8, 12, 20, .52);
  backdrop-filter: blur(5px);
  animation: modal-fade .16s ease-out;
}
@keyframes modal-fade { from { opacity: 0; } to { opacity: 1; } }
.modal-card {
  width: min(440px, 100%);
  padding: 22px 22px 18px;
  border-radius: var(--r);
  border: 1px solid var(--line-strong);
  background: var(--th-bg);
  color: var(--ink);
  box-shadow: 0 24px 64px rgba(8, 12, 20, .32);
  animation: modal-pop .18s cubic-bezier(.2, .8, .3, 1);
}
@keyframes modal-pop {
  from { opacity: 0; transform: translateY(8px) scale(.98); }
  to { opacity: 1; transform: none; }
}
.modal-icon {
  width: 38px; height: 38px; margin-bottom: 12px;
  display: inline-flex; align-items: center; justify-content: center;
  border-radius: 12px; font-size: 18px; font-weight: 700;
  color: var(--warn-ink); background: var(--warn-soft);
  border: 1px solid color-mix(in srgb, var(--warn) 38%, transparent);
}
.modal-card h3 { margin: 0; font-size: 16.5px; font-weight: 600; letter-spacing: .2px; line-height: 1.45; }
.modal-text { margin: 8px 0 0; font-size: 13.5px; line-height: 1.7; color: var(--ink-2); }
.modal-summary {
  margin-top: 12px; padding: 10px 12px;
  border: 1px solid var(--line); border-radius: 11px;
  background: var(--kv-bg); color: var(--ink-2);
  font-size: 12.5px; line-height: 1.6;
}
.modal-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 18px; }
.modal-actions .btn { min-width: 88px; height: 40px; }

/* ── 响应式 ── */
@media (max-width: 980px) {
  .field-grid.cols-3 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .field-grid.cols-3 > :last-child:nth-child(odd) { grid-column: 1 / -1; }
}

@media (max-width: 860px) {
  .field-grid.cols-2 { grid-template-columns: minmax(0, 1fr); }
  .field-grid.cols-2 > :last-child:nth-child(odd) { grid-column: auto; }
  .field-grid.bot-num { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .field-grid.bot-num > :last-child:nth-child(odd) { grid-column: 1 / -1; }
}

@media (max-width: 720px) {
  .settings-bar { padding: 11px 13px; margin-bottom: 10px; }
  .settings-heading h2 { font-size: 17px; }
  .save-btn { height: 42px; }
  .settings-lead { margin-top: 5px; font-size: 12px; }
  .glass.panel.group-card { padding: 14px 13px 15px; scroll-margin-top: 100px; }
  .save-dock { bottom: calc(10px + env(safe-area-inset-bottom, 0px)); }
  .dock-bar { padding: 7px 8px 7px 12px; }
  .dock-save { height: 42px; padding: 0 16px; }
  .dock-text { font-size: 12.5px; }
  .group-head { margin-bottom: 12px; }
  .group-heading h2 { font-size: 15.5px; }
  .group-icon { flex-basis: 31px; width: 31px; height: 31px; border-radius: 10px; }
  .field-tile { padding: 12px 12px 11px; }
  .field-grid.stack .field-tile { padding: 13px 12px 12px; }
  .prompt-input, .text-input, .num-input, .tile-select { font-size: 16px; }
  .weekly-actions .btn { flex: 1 1 auto; }
  .weekly-refresh { margin-left: 0; }
  .restore-btn { height: 30px; padding: 0 11px; }
  .restore-group-btn { height: 34px; }
  .jump-chip { height: 32px; }
}

@media (max-width: 600px) {
  .field-grid.cols-3 { grid-template-columns: minmax(0, 1fr); }
  .field-grid.cols-3 > :last-child:nth-child(odd) { grid-column: auto; }
}

@media (max-width: 560px) {
  .field-grid.bot-num { grid-template-columns: minmax(0, 1fr); }
  .field-grid.bot-num > :last-child:nth-child(odd) { grid-column: auto; }
  .save-btn { min-width: 104px; padding: 0 13px; }
  .range-hint { margin-left: 0; flex-basis: 100%; }
  .weekly-summary { font-size: 12.5px; max-height: 320px; }
}

@media (max-width: 480px) {
  .settings-modal { padding: 14px; }
  .modal-card { padding: 18px 16px 14px; }
  .modal-actions .btn { flex: 1 1 0; min-width: 0; }
}
</style>
