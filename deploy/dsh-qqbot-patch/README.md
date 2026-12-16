# dsh-qqbot 本地补丁：群聊节奏（group-pacing）

**为什么**：`@tencent-connect/dsh-qqbot@0.5.6` 只有 `requireMention` / 提示词 / 队列，没有延迟、每小时额度、随机不回、冷却、私聊后去群里"告状"等节奏能力。知夏（姐姐）需要和知汐（小汐）对等的行为，所以给本机 profile 的插件加了一个独立中间件。

**改了什么**（都在 `~/.dsh/profiles/desktop/node_modules/@tencent-connect/dsh-qqbot/lib/`）：
- 新增 `gateway/group-pacing.js`：节奏中间件 + 延迟/冒泡辅助函数（源码在本目录同名文件）
- `config.js`：`ConfigSchema` 新增 `groupPacing`（配置项见下）
- `gateway/middleware-setup.js`：在 `contentSanitizer` 后注册 `bot.use(groupPacing(config))`
- `transport/outbound.js`：群聊第一条发送前等随机延迟；私聊回合结束后按概率发群内"告状"

**配置**（`~/.dsh/profiles/desktop/cordis.patch.yml` 的 `im-qqbot.config.groupPacing`）：
```yaml
groupPacing:
  enabled: true
  replyCooldownSeconds: 6        # 回机主：两次最小间隔
  replyDelayMinSeconds: 3        # 群聊随机延迟下限（秒，从最新触发消息算）
  replyDelayMaxSeconds: 10       # 上限
  joinPercent: 65                # 普通消息按消息 id 哈希决定加入（65% 回、35% 不回）；@/叫名字必回
  hourlyQuotaMin: 0              # 每小时自主发言额度（回妹妹/私聊冒泡）随机范围
  hourlyQuotaMax: 10
  botCooldownSeconds: 45         # 回妹妹的话两次最小间隔
  humanWindowMinutes: 30         # 机主活跃窗口；超窗后机器人互聊静默
  botChancePercent: 50           # 回妹妹的话没被点名时的概率
  privateChimePercent: 30        # 私聊后去群里告状的概率（引用私聊原话 36 字）
  callSisterChancePercent: 40    # 每轮顺口叫妹妹的提示概率
  ownerTitle: "哥哥"             # 对用户的称呼（告状模板里用）
  groupOpenid: "DB87..."         # 冒泡发到哪个群（姐姐视角的群 openid；留空用 groupAllow 第一个）
```
同时 `requireMention` 要设 `false`（两人都收全量消息，靠节奏中间件控频，不靠 @）。

**应用/重装**：
- 已在本机应用（备份在插件 `lib/.pacing-backup-<时间戳>/`）。
- 插件升级/重装后 lib 会被覆盖：重跑 `python deploy/dsh-qqbot-patch/apply.py` 即可（幂等，锚点不匹配会报错且不动文件）。
- 改完插件代码后若行为没变化：重启一次 DSH（ESM 模块缓存可能不会热更新）；只改 `cordis.patch.yml` 时 HMR 会自动生效。

**行为**（2026-12-16 v7，与 qq-agent 的小汐侧对齐）：
- **回不回由 LLM 决定**：每条群消息（哥哥的、小汐的）都会交给知夏的 LLM，并附提示：@ 了她 / 被谁 @ / 名字命中（知夏、小夏、夏夏、同音、姐姐/你姐姐；排除我姐姐/他姐姐/她姐姐）/ 是不是小汐发的 / 自主额度 / 哥哥在不在线 / 40% 顺口叫妹妹的随机提示。想接就接；不想接/在忙/高冷/觉得小汐接更合适，只输出 `[不回]`（出站识别后不发）。**代码里没有概率/哈希/冷却/额度拦消息**。
- **发送节奏（只推迟，不丢消息）**：随机延迟 3~10s（从触发消息到达算）；两条群消息之间至少 6s；回小汐至少 45s（`botCooldownSeconds`）。
- **自主额度（软预算）**：每小时随机 0~10（`hourlyQuotaMin/Max`）；只写进提示（回哥哥不占；主动找小汐/回小汐/开话题占）；小汐每发来一条扣 1 条（额度 0 不扣也不拦）；开话题由小汐那侧硬闸门控制。
- **防没完没了**：连续机器人消息 ≥3 条（哥哥没参与）时提示"除非叫你/有正事就 [不回]"，由 LLM 收住。
- **私聊**：只把"哥哥在私聊里说过话"记为在线（刷新群状态）；私聊消息照常回（不套用群聊的 [不回]/延迟）。
- **出站清洗**：去掉 `<qqbot-at-user .../>` / `<@...>` 原始标记与半截 `[不回]`；`[不回]` 识别后跳过发送（仅群聊）。
- **群聊不走 stream buffer**：`outbound.js appendChunk()` 对 `scope==='group'` 直接 return——否则 `OutboundBuffer.flush()` 会直接 `bot.sendMarkdown`，
  绕过 `send()` 的延迟/`[不回]`/清洗（实测踩过：群聊仍秒回且 `[不回]` 原样发出）。群聊统一走 `onMessage → send()`。

**配置**（`cordis.patch.yml` 的 `im-qqbot.config.groupPacing`）：
```yaml
groupPacing:
  enabled: true
  replyCooldownSeconds: 6        # 两条群消息最小发送间隔（只推迟）
  replyDelayMinSeconds: 3        # 随机延迟下限（秒，从触发消息到达算，生成耗时抵扣）
  replyDelayMaxSeconds: 10       # 上限
  botCooldownSeconds: 45         # 回小汐时的最小发送间隔（只推迟）
  hourlyQuotaMin: 0              # 每小时自主额度（提示词软预算）
  hourlyQuotaMax: 10
  humanWindowMinutes: 30         # 在线/活跃窗口（告诉知夏哥哥在不在）
  callSisterChancePercent: 40    # 每轮顺口叫妹妹的提示概率
  groupOpenid: "DB87..."         # 私聊=在线刷新用的群 openid（留空用 groupAllow 第一个）
```
`requireMention` 设 `false`（每人都收全量消息，靠提示与 LLM 判断，不靠 @）。

**应用/重装**：
- 已在本机应用（备份在插件 `lib/.pacing-backup-<时间戳>/`）。
- 插件升级/重装后 lib 会被覆盖：重跑 `python deploy/dsh-qqbot-patch/apply.py` 即可（幂等，锚点不匹配会报错且不动文件）。
- 改完插件代码后若行为没变化：重启一次 DSH（ESM 模块缓存可能不会热更新）；只改 `cordis.patch.yml` 时 HMR 会自动生效。
