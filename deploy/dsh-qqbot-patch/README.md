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

**行为**（与 qq-agent 的 `GroupChatGovernor` v4 对齐）：
- 回哥哥：@ 必回；名字命中（知夏/小夏/夏夏/同音错字/姐姐/你姐姐；排除「我姐姐/他姐姐/她姐姐」）→ 总是出来，
  由 LLM 判断「真叫」还是「只是提到」→ 提示词分别让她正常回应 / 偷偷冒个泡；普通消息按**消息 id 哈希**确定性加入
  （65% 回 / 35% 不回，不靠大模型）；6s 间隔；不占额度；群聊回复前随机等 3~10s。小汐那边用同一哈希且永远保底回，保证至少一条回复。
- @ 了别人且没提到知夏 → 不抢答。
- 出站清洗 `<qqbot-at-user .../>` / `<@...>` 原始标记（QQ 不渲染会漏成文本）。
- 回妹妹：45s 冷却（**被点名也遵守**，防互刷）+ 30min 机主活跃窗口（私聊也算活跃）+ 未点名 50% 概率 + 每小时随机 0~10 条自主额度。
- 自己开话题（v6）：小汐按代码条件（群里安静 ≥12min、你 30min 内活跃、额度/间隔/随机）用模板先喊「姐姐」；知夏被名字命中后由 LLM 回应。
- 40% 概率在本轮用户消息后附一句系统随机提示「这轮可以顺口叫上妹妹小汐」（直接写名字，不用 @）。
- 私聊后 30% 概率往群里发一句"告状"：`小汐～哥哥刚私聊我：「<原话前36字>」…`（称呼可配 `ownerTitle`），消耗当小时自主额度；群聊回合不触发。
- 出站 @ 处理：本补丁不改；模型被提示"不要写 @ 标记"。QQ 侧两边都收全量消息，不需要平台 @。
