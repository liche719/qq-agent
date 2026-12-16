# 更新日志（CHANGELOG）

> **这里的职责**：每次对系统的更新与调整都记一条——代码、提示词、配置、生产数据清理、面板/环境设置。
>
> **写法约定**
> - 最新在上；日期按北京时间。
> - 每条尽量一两行：**做了什么 / 为什么 / 怎么验证的 / 提交号（如有） / 是否已部署**。
> - 细节、数据、分析放 `docs/`（该目录在 `.gitignore` 里，只存在本机）；这里只留“改了什么”的总账。
> - 纯生产操作（改配置、清数据）没有提交号也要记。
> - 改完就追加，不要攒到最后（2026-12-15 用户要求）。

---

## 2026-12-15

### 群聊节奏 v4：两姐妹平等（知夏 & 知汐/小汐），各算各的额度，不再靠 @ 叫姐姐
- **改名与关系**：姐姐=知夏，妹妹=知汐（小名小汐）；小汐黏姐姐、知夏宠妹妹；人设/群聊提示词更新
- **不再用 `@姐姐` 触发**：两人都能收到群里全部消息（用户已在平台打开全量）；去掉 `@姐姐` 转官方提及、
  叫姐姐授权令牌、邀请冷却/预留额度、`sisterBotAppId`/`sisterMemberOpenid` 等；模型写 `@姐姐/@小汐` 时自动去掉 @ 变成普通称呼
- **额度各自独立**：每人每个整点小时随机 0~10 条「自主发言额度」（回对方的话、私聊冒泡等；**回机主不占额度**）；
  回机主：@ 或叫名字必回（不受间隔/额度/随机影响）；普通消息按 6s 间隔 + 10% 概率「不想回/在忙」；
  自主发言：回机器人 45s 冷却 + 30min 在线窗口 + 未点名 50% 概率 + 额度
- **3~10s 随机延迟**（原 2~10）：从最新触发消息算，生成耗时抵扣
- **私聊 30% 去群里"告状"**：代码挑模板 + 把机主私聊原话截一段（36 字）引给姐姐看（群里只有机主和俩机器人）；
  消耗当小时自主额度
- **顺口叫姐姐 40%**：代码每轮随机给提示（直接写「姐姐」，不用 @）；机主提到姐姐时必给提示
- **姐姐插件本地补丁**（待完成）：给 dsh-qqbot 加「群聊节奏」中间件（3~10s 延迟、每小时自主额度、回机主间隔/随机不回、
  回妹妹冷却/概率/额度、私聊 30% 告状、40% 顺口叫妹妹），配置写在 `cordis.patch.yml` 的 `groupPacing`；
  补丁文件/应用脚本放 `deploy/dsh-qqbot-patch/`，插件升级后需重打
- 前端设置页同步：新增「普通消息偶尔不回的概率」「顺口叫姐姐的概率」；额度改名「自主发言额度」；移除 @姐姐/邀请相关项
- 测试：后端全量 611 通过（2 skipped）；前端 build 通过；提交 `3929d63`（代码）
- **姐姐插件补丁已应用**：`deploy/dsh-qqbot-patch/`（`group-pacing.js` + `apply.py` + README）；本机
  `~/.dsh/profiles/desktop/node_modules/@tencent-connect/dsh-qqbot/lib` 已打补丁（备份 `lib/.pacing-backup-*`），
  `cordis.patch.yml` 已写 `groupPacing` + 知夏/知汐提示词 + `requireMention=false`。
  已知：**改插件 JS 后需重启 DSH 才生效**（ESM 缓存）；插件升级后重跑 `apply.py`。
- **提示词同步**：小汐人设/群聊补充（知汐/小汐/知夏、不用 @、自主额度、随机不回、40% 顺口叫姐姐、私聊告状）写入
  `persona`/`groupPrompt`；知夏 `groupPrompt`/`directPrompt` 同步改名与规则；`AGENTS.md` 增补 v4 群聊与人格一节。
- **修**：回机主的 6s 间隔与回机器人/冒泡彻底分开（各自 `lastHumanReplyAt` / `lastBotReplyAt`）——原来回姐姐的话会吃掉
  回机主的冷却，实测导致机主消息被 "paced out" 而姐姐一直在回；现在机主消息优先。`妹妹` 称呼（姐姐叫小汐）也算点名。
### 群聊 v7：删掉私聊→群"告状"；回不回交给 LLM（[不回]）；两边互通（记录+传话）；修丢消息
- **删掉私聊→群冒泡/告状**（用户：图 1、2 那个功能很多余）：小汐 `maybeGroupChimeFromPrivate`/CHIME 模板/`gossipExcerpt`、
  `ChatChannel` 钩子、`groupPrivateChimePercent` 设置（前后端）、编排层调用、知夏插件 `planPrivateChime`/模板/`privateChimePercent`/`ownerTitle`、
  两边提示词里的"私聊后冒泡/告状"——全部删干净。私聊仍记为"在线"（刷新活跃时间）。
- **回不回由 LLM 判断（不再用代码概率拦消息）**：
  - 每条群消息（哥哥的、另一个人的）都交给两边 LLM；注入提示：@ 了谁 / 名字命中 / 是否机器人发的 / 自主额度 / 你在不在线 / 40% 顺口叫姐姐（妹妹）。
  - **`[不回]` 协议**：不想接/没话/在忙/觉得不该自己接 → 只输出 `[不回]`；小汐 `SilentReply` 识别后不发送、不写助手记忆（早发第一句有安全阀）；知夏出站 `isSilentReply` 跳过发送。
  - 删除：小汐保底一律回、知夏 65% 消息 id 哈希、未点名 50% 概率、互聊 45s/在线窗口硬拦、**群聊入站限流（20 条/分钟会直接丢消息）**、P1 挂起补回（不再需要）。
  - 保留的代码节奏：随机延迟 3~10s；两条群消息最小发送间隔 6s；回机器人最小发送间隔 45s——**只推迟发送，不丢消息**（含知夏侧）。
  - 自主额度改为**软预算提示**（回哥哥不占；主动找姐姐/回姐姐/开话题占；机器人消息每收到一条扣 1；额度 0 不扣也不拦）；**开话题**仍用硬闸门。
  - **防没完没了**：连续机器人消息 ≥3 条（哥哥没参与）→ 提示收住（`[不回]`），配合 45s 间隔。
  - 知夏提示词加："小汐专门找你时尽量应一句，别让她干等"。
- **两边互通（小汐也能了）**：
  - 新增 `ChatBridgeService` + 工具 `readChatHistory`（看另一边最近记录）/ `sendChatMessage`（往另一边发消息）；类别「聊天记录」常驻；只对机主会话开放；
    发群记群历史、发私聊写 `ContextStore` + `ConversationMemoryService`；`QqChannel.sendBridgeMessage` 走主动消息并做 `@` 清洗。
  - 每轮自动注入另一边最近几句作背景：群聊→私聊最近 8 轮；私聊→群聊最近 12 条（只作背景、不当新消息）。
  - 知夏侧：提示词注明"两边互通"（她本来就能看记录/传话）。
- 测试：`SilentReplyTest`、`ChatBridgeServiceTest`、群聊 `[不回]` 编排测试、Governor 重写；全量 617 通过（2 skipped）；提交 `1c83fad`；前端 build 通过。
- 备注：回不回真的交给 LLM——两边都判断不该回时群里可能没人回（符合"不回复也行"）；起手句仍是代码模板。

### 运维 v7.6：17:04 WS 重连风暴修复 + 入站慢告警阈值调到 1.5s + 余额告急（2026-12-16 18:2x 日志巡检）
- **17:04 WS 重连风暴（8 秒连了 3 次）**：QQ `op7 RECONNECT` 后新连接正在建立，旧 socket 的 4009/4902 关闭回调又排了一次重连；
  旧连接被 `reset by resume` 关闭又排一次 → 多出一次 "QQ gateway 解析失败"、一次 `client shutdown`，约 12 秒后才稳定。
  修：`QqChannel.shouldReconnectFromSocket(currentSocket, connectInFlight)`——只有当前 socket 且没有连接正在进行才重连；
  `reconnect()` 主动 `close(1000,"reconnect")` 旧 socket 并把它标成预期关闭（不 WARN、不触发重连）；旧连接迟到回调一律忽略。新增 `QqReconnectPolicyTest`。
- **入站处理偏慢 WARN 太敏感**：15:38–18:22 共 6 次 WARN，全是 0.6~1.0s（Redis/DB 各 0.2~0.4s 的正常抖动）；阈值 500ms → 1500ms，真正卡住（2.9s/3.8s）仍会报。
- **余额告急（不是代码问题，需处理）**：DeepSeek 共用账号（`.env` 的 `LLM_API_KEY` 与 DSH 知夏的 `DEEPSEEK_API_KEY` 是同一把 `sk-928570…`）余额只剩 **0.39 元**；
  15:16 的 9.85 → 15:38 的 5.23 → 18:22 的 0.39；小汐今天只花了 1.84 元，差额主要是知夏/DSH 那边在用。置底会再次 402（两边一起哑）。
- 其余巡检（15:38–18:22）：0 ERROR、0 次 402/400、0 条 `[不回]` 泄露（`ignore bot silent`=0）；`群聊这轮选择不回` 16 次**全是知夏的消息**（没漏回用户）；
  3 次主动话题（16:14 / 17:10 / 17:43）都有知夏接话；`delayed` 25 次，最长 24s 是回知夏的 45s 互聊间隔（正常）；
  入站 28 条人类 / 28 条知夏、发送 43 条；无消息丢失（17:04 重连窗口内无群消息）。行为健康。
- 测试：全量 623 通过（2 skipped）；提交 `59039ec`

### 群聊 v7.5：提前发第一句把整条回复发完 → 多叫一轮模型 + HTTP 400；402 余额耗尽；v7.4 首次部署失败重跑（2026-12-16 15:2x）
- **14:39 群聊 HTTP 400 `reasoning_content must be passed back` + 用户多收到一条续写和一句报错**：
  根因不是 reasoning 回传本身，而是**「提前发送第一句」把整条回复一次性发出**：55 字回复恰好只在末尾有一个句号 →
  `maybeFlushFirstSentence` 把 55 字整条提前发掉 → 剩余为空 → 本轮被当成"既没调工具也没说话"（silent）→ 循环**再叫一次模型**续写 66 字
  → 又整条提前发掉 → 再叫第三次 → 这次 messages 里带着「有 reasoning_content 的 round0 + 没有的 round1」，
  撞上上游校验 HTTP 400 → 兜底成"出错了"发出。用户因此看到：正常第一句 + 正常续写 + 报错。
  修：新增 `AgentLoop.firstFlushableBoundary`——只有**边界后面已经有实质内容**（非空白）才提前发第一句；
  "整条就一句"的短回复不拆，正常整条发出（不再多一轮、不再续写、不再 400）。新增 AgentLoopTest 断言（整条单句 / 边界后空白 / 边界后一个字 / [不回] 前缀 / `|||`）。
- **15:14 群任务连续失败 `HTTP 402 Insufficient Balance`**（4 个任务）：DeepSeek 账户余额耗尽（小汐按设计回"模型账户余额不足…"并推告警）。
  约 15:16 余额恢复（DeepSeek 余额 9.85 元、is_available=true），之后调用正常；15:17:28 已推"运维恢复"告警。
  非代码问题；但余额只剩 9.85 元（今天已花 1.10 元），注意及时充值/盯 `HTTP 402` 告警。
- **v7.4 首次部署失败**：Docker build 里 Maven 解析 `spring-boot-starter-parent` 失败（Maven Central 网络抖动，非代码问题；ci 单测是过的）。
  已 `gh run rerun 49732913147 --failed` 重跑（排队中/进行中）；本次 v7.5 推送会排在其后部署（`cancel-in-progress: false`，不会互相回滚）。
- 测试：全量 620 通过（2 skipped）；提交 `e7f9af6`

### 设置面板 v7.4：去掉所有「恢复默认」按钮 + 提示词改为默认提示词 + 修改二次确认（2026-12-16 14:1x）
- **事故**：用户在前端误点「恢复默认」，`persona`/`ownerTitle` 覆盖行被删 → 面板人设变空（运行时会回落到档案/默认，`groupPrompt` 未丢）；
  已立刻把 `ownerTitle=哥哥`、`persona`(513 字)、`groupPrompt`(809 字) 重新写回生产并核对 DB。
- **去掉「恢复默认」**：设置页的「恢复默认」（单字段）与「恢复本组默认」（整组）按钮、相关函数/样式/文案全删；
  后端 `null=删除覆盖` 的接口语义保留（面板不再暴露）；其他面板本就没有该按钮（B站退出、任务重试、QQ 重连/清理、定时任务删除原本就有确认）。
- **现在的提示词 = 默认提示词**：`application.yml` 的 `qq.persona` / `qq.group-prompt` 默认值改为当前知汐人设(513 字)与群聊补充(809 字)；
  `AgentSettingsService` 新增 `defaultPersona`（`persona()`/面板 defaultValue 用它）；`docker-compose.remote.yml` 不再传空 `QQ_GROUP_PROMPT`
  （原来容器里空值会盖掉 yml 默认）。以后就算覆盖被删/恢复默认，提示词也不会丢；面板里显示的默认值就是当前提示词。
- **修改二次确认（防误触）**：设置页「保存修改」先弹确认框，列出本次要改的字段（含提示词/称呼会单独标出）；
  模型页思考强度 +/-、定时任务 创建/暂停恢复/立即执行 也加确认（删除/退出登录/重试/QQ 重连清理原本已有确认）。
- 测试：全量 618 通过（2 skipped）；前端 build 通过；提交 `c90da5b`

### 群聊 v7.3：重启后仍有 [不回] / 小汐仍偶发 38s 延迟——真正根因与修复（2026-12-16 13:4x）
- **`[不回]` 重启后仍出现的真正原因（第二层）**：DSH 群聊回复走 `OutboundBuffer.flush()`（`agent/assistant-stream` 流式帧
  → buffer；群聊不流式但 buffer 仍被创建），`flush()` 降级时**直接 `bot.sendMarkdown`**，绕过我们补丁的
  `OutboundRouter.send()` → `waitForReplyDelay` / `isSilentReply` / `sanitizeOutboundText` 全部没生效（所以知夏既没有 3~10s 延迟，
  `[不回]` 也原样发到群里）。同时 v7.2 让小汐在 debug 级别忽略 `[不回]`，日志/DB 里看不到 → 误以为"没收到"。
  修：`transport/outbound.js` 的 `appendChunk()` 对 `scope === 'group'` 直接 return（**群聊绝不走 stream buffer**），
  群聊回复统一走 `onMessage → this.send()`；已装到本机插件 + 同步 `apply.py`。**需再重启一次 DSH 生效**。
- **小汐回姐姐仍偶发 38s 的真正原因（第二层）**：`groupTurnStartedAt/groupTurnFromBot` 按会话共享，会被"后到的消息/静默回合"覆盖或留陈旧；
  且混合批次（人 + 知夏）的回复锚点 `selectReplyAnchor` 选到最后一条（常是知夏的机器人消息）→ 被误判成"回机器人"，
  套上 `lastBotReplySentAt + 45s` 互聊间隔（13:35:22 27.9s、13:36:07 38.3s 两处日志）。
  修：① 改按 **msgId** 存 `TurnTiming(startedAt, fromBot)`，回复时用 `replyToMsgId` 精确取、用完即删、>5 分钟/超 200 条清理——
  不再被新消息覆盖/留陈旧；② `InboundMessageBatch.selectReplyAnchor`：QQ 群混合批次优先锚在**人发的最后一条**（回复目标也对）；
  ③ `lastBotReplySentAt` 只在真正回机器人时更新；④ 主动消息（开话题/桥接）没有 replyToMsgId → 天然不走回合延迟。
- 小汐忽略机器人 `[不回]` 的日志升为 INFO（`ignore bot silent-marker msg`）；修复生效后应不再出现，出现即能立刻定位来源。
- 其余日志检查：13:00 后 0 ERROR；13:34:29 入站偏慢 2.9s（idempotency 1.47s + getUser 0.78s + touch 0.63s，Redis 瞬时抖动，之后正常）；
  WS 无断连；无告状。
- 测试：全量 617 通过（2 skipped）；提交 `03fe60e`

### 群聊 v7.2：日志排查修复（2026-12-16 午间）——[不回] 泄露根因、小汐 38s 延迟、异常处理、sayToUser 超时
- **群里出现 `[不回]` 字样的根因（知夏侧）**：DSH 进程从 2026-12-15 19:18 起一直没重启——只有 `cordis.patch.yml` 被热更新
  （新提示词生效 → 知夏按提示输出 `[不回]`），但**插件 JS 仍是旧版**（旧 `outbound.js` 不认识 `[不回]`，照原样发到群里）。
  解决：**完全退出 DSH 再重开**（只关窗口/刷新不够）；重启后加载 v7.1 插件：`[不回]` 出站拦截、3~10s 延迟、无告状、新提示/名字命中。
- **小汐侧兜底**：对方机器人（旧插件/异常）发来的 `[不回]` 直接忽略——不进群历史、不触发小汐 LLM、不扣额度；
  `GroupHistoryStore`/群背景/跨边背景/桥接读取都过滤 `[不回]`（旧的残留也不垫给模型）。
- **修小汐「回姐姐晚 ~40 秒」**（12:09 实测 38.4s）：上一轮"选择不回"留下的陈旧 `groupTurnStartedAt/groupTurnFromBot`
  被下一次**主动消息**（自己开话题 / 桥接发送）消费，且误把 `lastBotReplySentAt` 记成主动发送时间 → 下一条回姐姐按 45s 间隔白等。
  修：主动消息发送不消费回合延迟状态（`skipTurnDelay` ThreadLocal）；`postMessage` 只接受 ≤2 分钟的 turn 状态；
  `lastBotReplySentAt` 只在真实回机器人时更新。
- **修 12:38 `ERROR 未捕获异常` / Broken pipe 级联**：`GlobalExceptionHandler` 错误响应显式 `application/json`
  （原来客户端 `Accept: text/html` 时 Map 无 converter → 处理异常时又抛 `HttpMessageNotWritableException`）；
  客户端提前断开（`ClientAbortException`/Broken pipe/Connection reset）不再记 ERROR、不再回写响应（返回 499 空体/直接忽略）。
- **修 sayToUser 超时误判**（11:06）：QQ API 抖动时发一条消息耗时 15.5s，被 FAST 的 15s 超时误判「结果未确认」→ 模型又补发一遍；
  `sayToUser` 改 `EXTERNAL_ACTION`（60s 超时，外部网络动作），不再把慢网络当工具坏了。
- 11:01/11:06 的 `RedisSystemException`/入站偏慢（3s）为瞬时抖动（Redis 容器无重启，之后正常；已有 fallback），未改代码。
- 测试：全量 615 通过（2 skipped）；提交 `caebaa3`

### 群聊 v7.1：上线后收尾修复（稳定运行）
- **自己的群消息也进群历史**：`QqChannel.postMessage` 发出成功后记一条 `小汐` 的群历史（原来只记收到的消息）——
  私聊看群记录/私聊背景里不再缺"小汐在群里说过的话"；`withGroupBackground` 提示同步为「[机器人] 是小汐/知夏发的」。
- **`[不回]` 标记兜底清洗**：整条只有标记→静默（已有）；半截/夹在文字里的 `[不回]/【不回】/[SILENT]` 出站前清掉（小汐 `localizeGroupMentions`、知夏 `sanitizeOutboundText`），
  知夏出站清洗后为空则不发；避免任何情况下把标记漏给用户。
- **叫姐姐的提示更明确**：小汐收到知夏点名/找她时 → 提示"尽量应她一句（短也行），别让她干等；只是提到就冒泡；确实不想回才 [不回]"；知夏同理（防"自己开话题时小汐喊了姐姐却没人应"）。
- **前端设置页遗留文案清理**：去掉"私聊后冒泡/机主/笨鱼/概率/保底"等旧说明（persona 占位、群聊补充占位、沿用主人设、自主额度、群聊行为 hint 等），与新行为一致；提交 `24a963b`。
- 测试：全量 617 通过（2 skipped）；提交 `43a28dd`（代码）+ `24a963b`（前端文案）

### 群聊 v6：你安静时她们自己开话题（自主开话题触发器）
- **触发（小汐侧，纯代码判断）**：每 60 秒检查一次；同时满足才开话题：
  ① 群里最后一条消息（含她们自己发的）距今 ≥ **12 分钟**（你/她们一发消息就重新计时）；
  ② 你最近 **30 分钟**内活跃过（群里说过话，或私聊过小汐/知夏——私聊也算在线）；
  ③ 小汐当小时自主额度有剩；④ 距上次自己开话题 ≥ **30 分钟**；⑤ 这次随机命中 **30%**（/分钟）。
  满足 → 小汐用代码模板先喊姐姐（白天 10 句 / 深夜 6 句，如「姐姐～你在干嘛呀？」「姐姐，哥哥今天好安静哦，是不是在忙呀？」），
  消耗 1 条小汐自主额度，写入群历史，按主动消息发出。
- **知夏回应**：小汐的话含「姐姐」→ 知夏名字命中 → 由 LLM 决定正常回应/冒泡；受她的在线窗口 + 自主额度 + 互聊冷却约束。
- **防刷屏**：互聊冷却（45s）对"被点名"也生效（两边都是）——小汐喊完姐姐，知夏回，小汐再回一句，之后 45s 内不再互刷；额度用完/离线/超活跃窗口自动停。
- **私聊=在线**：私聊任一 bot 都会刷新活跃时间（小汐侧 `recordHumanMessage`；知夏侧 c2c 刷新 group 状态 `lastHumanAt`）。
- **设置**：新增「你安静时让她们自己聊两句」「群里安静多少分钟后才开话题」「自己开话题的概率（%/分钟）」「两次自己开话题的最小间隔」。
- 测试：全量 617 通过（2 skipped）；前端 build 通过；提交 `85121bc`
- 备注：起手句是代码模板（不额外调 LLM）；知夏的回应与小汐的接话由 LLM 生成。后续想换成 LLM 生成起手句可以再做。

### 群聊 v5：关系重写（好朋友/哥哥/相依为命）+ 名字命中与"冒泡"（LLM 判断）+ 原始 @ 标记清洗
- **人设/关系按用户口述重写**：不再叫「机器人/AI」，就是人；知夏与用户是**同龄好朋友**（不是哥哥），小汐叫用户**哥哥**；
  知夏**超级超级超级宠妹妹**（心里宠得不得了、不过分外露）；三人**相依为命、没有血缘却胜过亲人——有爱的地方就是家**；
  以上写进小汐 `persona`/`groupPrompt` 与知夏 `groupPrompt`/`directPrompt`
- **名字命中硬编码表**（`GroupNames`，只作候选）：小汐＝小汐/知汐/汐汐/妹妹/笨鱼/鲨鱼/傻鱼/啥鱼/沙鱼/小鱼
  ＋同音错字（小溪/小西/小希/小夕/小熙/小惜/小曦/知溪/之汐…）；知夏＝知夏/小夏/夏夏/知下/之霞/知侠＋「姐姐/你姐」
  （排除「我姐姐/他姐姐/她姐姐/我姐…」）
- **"真叫 vs 只是提到"交给 LLM**：名字命中（非 @）→ 代码一定让她出来并注入提示「真叫就正常回应；只是提到/聊到/打错同音词
  就像偷偷冒个泡那样轻轻探个头（短、低存在感、别抢话）」；@ 了谁仍由代码判定（@ 知夏必回；@ 别人且没提知夏→知夏不抢答）
- **小汐**：名字命中（含同音/妹妹/姐姐叫她）也走上面提示；保底不变（普通消息必回）
- **知夏**：@ 必回；名字命中总是出来（跳过哈希/冷却）；普通消息按消息 id 哈希 65% 加入（`joinPercent`）；
  小汐消息里出现知夏/姐姐→名字命中（仍受在线窗口/自主额度约束，跳过冷却/概率）；@ 了别人且没提知夏→不抢答
- **清洗原始 @ 标记**：出站统一去掉 `<qqbot-at-user .../>` / `<@...>`（v3「@姐姐→官方提及」在 QQ 里没渲染，导致
  `<qqbot-at-user id="..."/>` 文本漏进群）；小汐 `localizeGroupMentions` 同做清洗
- 称呼：`ownerTitle` 仅作小汐对用户的称呼（默认哥哥）；知夏提示词按「你/他」；知夏私聊告状模板称「你哥」
  （`groupPacing.ownerTitle: 你哥`）；设置页说明同步
- 测试：新增 `GroupNamesTest`；全量 615 通过（2 skipped）；提交 `060eda2`；前端 build 通过
- 后续：情绪/生气状态（轻量 mood）仍待做；知夏插件 fork/上游化

### 群聊 v4.1：称呼「哥哥」+ P0 保底算法 + P1 连发补偿 + 知夏 65% 哈希加入
- **称呼**：新增设置项 `ownerTitle`（默认「哥哥」，可改）；小汐/知夏提示词、随机提示、私聊告状模板全部改用「哥哥」
  （`groupPacing.ownerTitle` 给知夏补丁用）；群聊/私聊/配置里不再出现「机主」称呼
- **P0 保底算法**：小汐对普通消息**一律回**（去掉随机不回，作保底）；知夏普通消息按**消息 id 哈希**确定性加入
  （`joinPercent=65` → 65% 回 / 35% "高冷/在忙"不回；同一消息两 bot 用同一哈希，不靠大模型）；@ / 叫名字必回；
  → 每条普通消息至少有小汐回；约 65% 会双回；知夏连发时受 6s 间隔影响可能不接，由小汐保底
- **P1 连发补偿**：小汐冷却（6s）内来的普通消息不再丢——挂起最新一条，间隔到了自动补回一轮（`pendingGroupReplies` + 定时泵）；
  直接 @/叫名字立即回并清掉挂起；deferred 消息重新走 `handleGroupMessage`（历史背景含中间消息）
- **称呼边界**：知夏「姐姐」支持排除「我姐姐/你姐姐/他姐姐/她姐姐」；小汐的 `妹妹` 仅机器人消息算点名（human 说妹妹走普通消息）
- **知夏补丁同步**：`groupPacing` 用 `joinPercent` 取代 `humanSkipPercent`、新增 `ownerTitle`；提示词/配置全部「哥哥」
- 前端：人设与提示词新增「对用户的称呼」；移除「普通消息偶尔不回」；说明更新
- 测试：全量 613 通过（2 skipped）；前端 build 通过；提交 `d40a8f8`
- 后续可改进（已向用户提出）：双机器人同时回一条消息的频率取舍（知夏随机不回概率可调高）、连发消息被冷却/随机吞掉
  时的合并/补偿、机主在线但沉默时"姐妹自己开话题"的主动触发机制（目前额度只是上限，无触发）、知夏插件补丁的长期维护
  （建议未来 fork 成本地插件或上游化）、`妹妹` 称呼对"被点名"的识别、情绪/生气状态等。

### 群聊节奏 v3：每小时随机额度 + 随机叫姐姐/妹妹 + 真人感延迟 + 私聊冒泡 + 温度
- **每小时随机额度**取代"每分钟 6 条 / 连回 2 次 / 每日 24 次"：按整点小时分割，随机给
  `groupHourlyQuotaMin..Max`（默认 0~10）条；笨鱼发言 + 叫姐姐预留合计消耗，额度用完安静到整点
  （被 @ 或直接叫名字「笨鱼」「姐姐」不受限）；笨鱼每轮输入里会收到本小时额度/已用/剩余/距整点分钟数
- **随机延迟 2~10 秒**（`groupReplyDelayMinSeconds/MaxSeconds`）：从触发消息到达算起凑随机目标，
  生成耗时抵扣、只对本轮第一条发出消息生效，像真人打字
- **随机叫姐姐**：`sisterInviteChancePercent`（默认 40，代码掷骰 + 本轮授权令牌）；机主叫/提到姐姐必定授权；
  `sisterInviteCooldownSeconds` 默认 45s；未授权/冷却/额度的 `@姐姐` 自动降级成纯文字「姐姐」
- **私聊后去群里冒泡**：`groupPrivateChimePercent`（默认 30，代码挑模板、不泄露私聊内容、消耗当小时额度；
  偶尔顺口 @姐姐；群聊回合不触发）
- **@ 与称呼**：被 @ 或叫名字不受冷却/额度限制；机器人彼此 @/回话仍受 45s 冷却与额度约束
- **温度**：笨鱼 `LLM_TEMPERATURE` 0.7 → 1.0（群聊/私聊对话档；结构化场景仍为 0）；
  姐姐（插件只改配置）`groupPrompt` 加"约四成顺口叫妹妹"、`directPrompt` 加工作模式说明
- **已知限制**：姐姐侧随机延迟、私聊→群冒泡、按场景温度原生插件做不到（DSH 不传 temperature，
  走 DeepSeek 接口默认≈1.0）；如需精确控制要改插件（升级会覆盖），先用提示词近似
- **前端设置页**：新增 每小时随机额度(最少/最多)、回复随机延迟(最少/最多)、随机叫姐姐概率、
  私聊冒泡概率；移除 每分钟上限/连回上限/每日上限；更新说明
- 测试：后端全量 613 通过（2 skipped）；前端 build 通过；提交 `48ba2d9`（代码）+ `2ea0250`（CHANGELOG）
- **部署事故与修复**：`2ea0250` 上线后容器反复重启——`GroupChatGovernor` 同时有两个构造器（Spring 注入用 + 测试固定种子用），
  未标 `@Autowired`，Spring 报 `No default constructor found`，启动失败。立即用上一版镜像回滚（`d3c0861`）恢复服务；
  修复：给公开构造器加 `@Autowired`，全量 613 测试通过后重新部署（`fb7ac59`）。教训：新增多构造器 Bean 必须显式标注注入构造器。

### 群聊动态节奏（不靠 @）+ 修复思考模式 reasoning_content 400
- **取消"必须 @ 才回"**：笨鱼默认 `groupRequireMention=false`——群里人类正常说话就按节奏接话，不用 @；被 @ 点名直接放行
- **动态节奏**（`GroupChatGovernor` 重做，按在线状态与发言频率调节）：
  - `groupReplyCooldownSeconds`（默认 6 秒）：两次接话最小间隔，@ 点名可突破
  - `groupMaxRepliesPerMinute`（默认 6 条）：每分钟最多回几条（人类+机器人合计）
  - 在线窗口 30 分钟：机主超窗没在群里说话 → 机器人互聊自动静默；机主一发消息就刷新
  - 回机器人：开关 + 冷却 45s + 机主上次说话后最多连回 2 次 + 每日 24 次 + 未点名概率 50%
  - 叫姐姐：`sisterInviteCooldownSeconds`（默认 90 秒）+ 在线窗口；一次回复最多真叫一次，
    超限时把 `@姐姐` 降级成纯文字「姐姐」（不触发她）
- **姐妹分工**：笨鱼是群里主接话的人；姐姐保持 `requireMention=true`（只改插件配置），由笨鱼在
  机主叫「姐姐」/问姐姐/提到你们俩时用 `@姐姐`（官方 `<qqbot-at-user>` 提及）把话递给她；
  机主 @ 姐姐 时笨鱼不抢答；@ 识别改用实测 `mentions[].is_you`（保留排除法兜底）
- **提示词更新**：笨鱼群聊规则（自然接话、把话递给姐姐、不连叫、不抢答）；姐姐 `groupPrompt`
  （被妹妹叫到时回、不追着说、不抢日常聊天）
- **修复思考模式 400**：`OpenAiCompatStreamingChatModel` 捕获 `reasoning_content` 挂到
  `AiMessage.thinking()`，`OpenAiRequestFactory` 回传 `reasoning_content`——修掉多轮/工具轮
  HTTP 400（20:36 群里复现："The reasoning_content in the thinking mode must be passed back"）
- **前端设置页**：群聊行为新增「两次回复最小间隔 / 每分钟最多回复几条」；机器人互聊新增
  「两次叫姐姐最小间隔」；更新说明文案
- 测试：后端全量 610 通过（2 skipped；新增 reasoning 序列化 4 条 + 群聊节奏 10 条）；前端 build 通过
- **提交** `PENDING`

### 群聊 @ 与互聊识别补强（配合姐姐 requireMention=true）
- 笨鱼识别「另一个机器人 @ 自己」：姐姐的 message 是模型文本，通常写「笨鱼/@笨鱼」而不是 QQ 标记；
  现在 bot 消息正文含「笨鱼」即算点名（仍受互聊闸门冷却/连回/每日/活跃窗口限制），并识别群 `mentions[].member_openid`
- 从自己消息回显学习自己的群 member_openid；从姐姐消息学习她的 member_openid 并持久化（隐藏设置项
  `sisterMemberOpenid`，重启后也能直接 @姐姐）
- 笨鱼回复里的 `@姐姐` 改为 QQ 官方群 @ 标记 `<qqbot-at-user id="member_openid" />`（markdown 消息），
  未学到 member_openid 前退回旧标记；含提及标记的消息强制走 markdown（msg_type=2）
- 群聊 bot 消息增加一条 info 日志（是否被点名/闸门放行/原因/内容摘要），便于排查互聊
- 全量模式下 @ 笨鱼用**排除法**识别：正文 `<@member_openid>` / `mentions[]` 里排除姐姐、已知人类成员、自己后剩下的 @
  就是叫笨鱼（QQ 的 group mentions 未必带 is_you；第一次 @姐姐 若还没学到她的 id 可能一次性被当成叫笨鱼，之后自动学会）
- human mention 也记一条 info 日志（mentioned/mentions 原文/内容摘要），方便核对 @ 命中
- 姐姐 `groupPrompt` 补一句：想叫妹妹就写「笨鱼」或「@笨鱼」；`requireMention: true`
- 测试：全量 602 通过（2 skipped）；提交 `2315730`

### 设置页重做 + 人设合并 + 群聊机器人互聊治理 + 两姐妹人格/提示词
- **前端**：新增手写 `SettingsPanel.vue`（6 组卡片：人设与提示词 / 群聊行为 / 机器人互聊 / 回复体验 /
  访问白名单 / 记忆周报；开关、分段、数字、文本域；只提交改动字段；单字段与整组恢复默认；
  底部浮动保存条；移动端与明暗主题适配）；`registry.js` 注册 `settings`，`/panels` 改为 `core settings`
- **后端人设合并**：新增设置项 `persona`（人设 = 私聊提示词；机主优先用设置，群聊借用机主身份同样生效；
  `/set-prompt` 同步写设置）；移除独立 `directPrompt`
- **群聊机器人互聊闸门**（`GroupChatGovernor`）：`groupReplyBots` 开关 + 冷却秒数(45) +
  机主说话后最多连回(2) + 每日上限(24) + 机主活跃窗口分钟(30) + 未点名接话概率%(50)；
  机主离线超窗/连回用尽自动静默；重启默认静默直到机主再说话；`QqChannel` 识别自己消息回显防自聊，
  群聊回复里的 `@姐姐` 转成对姐姐的提及标记（`sisterBotAppId`）
- **提示词**：笨鱼人设（蓝色小鲸鱼少女、小小一只、天真软糯、嘴硬觉得自己不傻、对熟人带点小腹黑、
  姐姐是成熟稳重偶尔不稳重的大学生姐姐）与群聊规则；姐姐插件 `cordis.patch.yml` 备份后改
  `requireMention: true`，并把姐姐人设与群聊规则写入 `groupPrompt` / `directPrompt`
  （备份：`cordis.patch.yml.bak-20261215-185004`）
- 生产配置（部署后经 `/api/admin/settings` 写入）：笨鱼 `persona` / `groupPrompt` /
  `sisterBotAppId=1906715183` / 互聊参数 / 群白名单；姐姐只在被 @/被叫时说话
- 测试：后端全量 602 通过（2 skipped）；前端 Playwright 本地回归 109 项通过
- **提交** `1c82d6d`（后端）+ `f5d0f4a`（前端）

### 收尾上一轮遗留项（B站/搜索/抽帧）
- 抽帧联系表帧范围按真实分组（`VideoFrameService.tilesPerSheet()=12`），不再 `ceil` 反推
- `DeepSeekSearchClient` 新增 `searchWithOutcome` 区分失败与空结果；`BiliDigTool` 搜索接口失败不再说“没找到”；
  `SearchTool` 两者都没结果时明确说明 DS 失败原因
- `BiliCommentGuard`：`token`/`password` 按独立单词拦（`tokens` 放行），`密码学` 放行
- `commentBilibili`：已发出后记账/计数异常不再改写成“发送失败”
- `BilibiliClient.replies` 支持分页拉取（ps=20，pn 递增到 limit）
- 读视频分P越界提示“第 X P 不存在…读的是第 1 P”
- 测试新增 4 条；全量 597 通过（2 skipped）。

### 交互按钮（askUserChoice 选择题）
- 新工具 `askUserChoice(question, options)`（options 用 `|` 分隔，2~6 个）：发 QQ 内联键盘选择题（markdown + keyboard），
  不阻塞本轮；用户点按钮或回编号/文字后作为新消息继续一轮
- 新增 `ChoicePromptService`（内存待答题，15 分钟过期；同会话新题顶旧题；新消息进来旧卡作废）
- `INTERACTION_CREATE` 处理：先 ack（`PUT /interactions/{id}`，/v2 兜底）再入队；旧卡/重复/过期 ack 3；
  交互后续回复用 `event_id` 被动回复（`QqMessages`/`QqOutbound` 支持 `event:` 锚点）
- 按钮发送失败自动退回纯文本提问
- 测试：`QqChoicesTest` 4、`ChoicePromptServiceTest` 5、`TurnProgressTest` +2、`QqMessagesTest` +1；
  全量 592 通过（2 skipped）
- **提交** `0e5fb78`

### B站链路审计 + 70 条单测
- 回复列表：楼中楼用 `root_rpid` 查根评论、只收 `parentRpid==rpid`、补 `myMid` 过滤、去重、
  全失败不再误报“没人回复”
- 短链跳转：`HttpUrl` 解析 + host 精确校验（防 evil.com?next=bilibili.com / 后缀仿冒）；
  畸形 URL 归为确定性失败
- 字幕优先级：人工中文 → AI 中文 → 其他人工 → 第一条；按标题搜索接口失败不再误报“没搜到”
- 读视频：字幕失败降级不拖死看画面/抽帧；分P缺失分支补上简介；评论护栏链接检查大小写绕过；
  扫码 `qrcode_key` URL 转义；Cookie 逻辑去重
- 测试：新增 9 个测试类 70 条；全量 592 通过（2 skipped）
- **提交** `f6ae3af`

### 设置页新增「回复与进度」开关
- `AgentSettingsService` 新增 `toolProgressEnabled` / `replySplitEnabled` / `streamingEnabled`；
  `ToolStatusService.push` 与 `ReplySplitter.active/disablesStream/split` 改为动态读设置；
  `AdminPanelController` 设置页加「回复与进度」表单
- 测试：`AgentSettingsServiceTest` +1、`AdminPanelControllerTest` 扩展
- **提交** `e96d5fc`

### 面板「设置」页签（可视化调配置）+ 记忆周报按钮
- `GET /api/admin/panels` 新增 descriptor 页签「设置」（前端已有通用表单组件，**不用重建前端**）：
  群聊设置（仅回复 @ / 沿用主人设与记忆 / 历史条数 / 群聊补充提示词）、消息处理方式（排队/插话）、
  私聊补充提示词、访问白名单（私聊/群）、记忆周报按钮（生成预览 / 应用最新建议）
- `AgentSettingsService`：非文本项留空（表单清空下拉/数字）= 恢复默认
- 测试：`AdminPanelControllerTest` 1、`AgentSettingsServiceTest` +1；全量 509 通过（2 skipped）。
- **提交** `a224fa6`

### 群聊补齐 + 入站语音 + 访问白名单 + 表情语义
- **群聊补齐**：群消息复用私聊入站链路——Ark 卡片（转发 B站/小程序）、引用消息缓存与回查
  （群路径 `/v2/groups/{openid}/messages/{id}`）、入站限流、表情清洗、语音转写、「继续」分页；
  群聊可发媒体/语音（上传 `/v2/groups/{openid}/files` + `msg_type=7` 被动回复；分片上传支持群聊）
- **入站语音**：`QqAttachmentParser` 读取 `asr_refer_text` 拼进消息；没转写就明确标“听不到”，
  不再把音频当文档附件去读失败
- **白名单**：设置后台新增 `allowedC2cOpenids` / `allowedGroupOpenids`（默认空=不限制；逗号/换行分隔；
  `qq-group:` 前缀可省略）；通道层拦截，未授权静默忽略
- **表情语义**：新增 `QqInlineTags`——`<faceType=...,ext=base64>` 解出 `text` → `【表情: 流泪】`，
  老格式 faceId → emoji，未知 → `[表情]`，连续重复合并；群聊同样清洗
- 测试：`QqInlineTagsTest` 8、`QqAttachmentParserTest` 扩展、`AgentSettingsServiceTest` 8；
  全量 507 通过（2 skipped）。
- 线上已配：群白名单 = 当前群 `5550641CF835BE90C49676F842F255EB`（经 `POST /api/admin/settings`）；
  私聊白名单留空（不限制，需要可填机主 openid）。
- **提交** `a7127ae`

### 删除陪练（面试陪练）整块功能
- 删除代码：`CoachPresets` / `PracticeHandler` / `InterviewTool` / `interview/` 包
  （InterviewBank / InterviewRound / Repository / InterviewService）
- 删除入口：`/practice` 与中文别名（陪练/开始陪练/面试陪练/模拟面试/结束陪练）、
  `discoverTools` 示例、工具目录/策略标签、`HelpHandler` 文案、系统提示词里的「面试陪练」
- 删除数据模型：`UserProfile` 的 `coachMode/coachSessionId/coachRole` 字段与 `UserService` 相关方法；
  `AgentOrchestrator` 不再拼陪练预设；评测删 `choice-interview` 用例；AGENTS/README 同步
- 迁移 `deploy/postgres/V35__drop_interview.sql`（部署后执行）：DROP `interview_round` 与 `coach_*` 列
- 验证：全量 501 通过；系统提示词 2502 字符。
- **提交** `fd99172`

### 运行时设置后台（参考 dsh-qqbot 设置页）
- 新增表 `agent_setting`（`deploy/postgres/V34__agent_setting.sql`，线上已先建表）+
  `AgentSetting` / `AgentSettingRepository` / `AgentSettingsService`
- 管理接口：`GET /api/admin/settings`（当前值/默认值/是否覆盖/标签/类型/选项），
  `POST /api/admin/settings` 保存（值为 null 恢复默认）；改完立刻生效、不用重启
- 设置项：群聊仅回复 @ 机器人、群聊沿用主人设/记忆、群聊历史上下文条数(0~50)、
  消息处理方式（interrupt 插话 / queue 排队）、群聊补充提示词、私聊补充提示词
- 生效位置：`QqChannel` 的 @ 门控、`GroupIdentityResolver`、`AgentOrchestrator`
  （群历史条数 / 补充提示词 / 插话排队）
- 配置默认值新增 `qq.direct-prompt` / `qq.group-prompt` / `qq.message-handling-mode`（compose 同步透传）
- 测试：`AgentSettingsServiceTest` 6、`GroupIdentityResolverTest` +1、`AgentOrchestratorGroupTest` +2；
  全量 501 通过（2 skipped）
- **提交** `21ca3b9`

### 笨鱼群聊 · 切到正式网关（QQ_SANDBOX=false）
- 现象：群里 @笨鱼 没有任何事件到达（日志只有私聊与 INTERACTION）
- 根因：QQ 开放平台群白名单提示「只有企业开发者才可以」；而姐姐的 dsh-qqbot 插件走新域名
  `api.bot.qq.com`，其 `/gateway` 返回的是**正式网关** `wss://api.sgroup.qq.com/websocket`——
  正式网关不需要平台群白名单就能收到群消息。笨鱼此前 `QQ_SANDBOX=true` 连的是
  `wss://sandbox.api.sgroup.qq.com/websocket`，沙箱网关不推送群事件。
- 处理：线上 `.env` 改 `QQ_SANDBOX=false`，用同镜像 `9f501df` 重建 `agent` 容器；
  启动日志确认连上 `wss://api.sgroup.qq.com/websocket` 并 READY。
- 验证：待群里实测。

### 笨鱼群聊 · 按 dsh-qqbot 参考实现补齐
- 对照 `@tencent-connect/dsh-qqbot@0.5.6` + `qqbot-nodejs@1.1.0` 源码：
  - @ 判定改用 **appId**（正文 `<@!{appId}>` / `<@{appId}>`）+ `mentions[].is_you`（之前用 selfOpenid 不对）
  - 群里只剥 @ 自己的标记，保留别人的 @ 作语境；发送者用 `author.username` 昵称
  - 新增 `GroupHistoryStore`（环形缓冲，默认 10 条）：所有群消息都记（含另一个 bot 的），
    被 @ 时作为背景垫进模型输入，命令识别仍用原文
  - 新配置：`qq.group-require-mention`（默认 true；false=全量模式下人类消息都回）、`qq.group-history-limit`
  - 群历史缓冲随 QqChannel 定时清理（超时/空群移除）
- 测试：`QqMessageMapperTest` 重写 4、`GroupHistoryStoreTest` 3、`AgentOrchestratorGroupTest` 3；
  全量 492 通过（2 skipped）
- **提交** `03bef29`

### 笨鱼群聊（QQ 群）
- `QQ_GROUP_ENABLED=true`（compose 新增透传 `QQ_GROUP_ENABLED` / `QQ_GROUP_AS_OWNER`；线上 `.env` 已设）
- 事件：支持 `GROUP_AT_MESSAGE_CREATE`（被 @）与全量模式 `GROUP_MESSAGE_CREATE`（仅当 @ 自己时才接，
  剥掉 `<@...>` 标记；不 @ 静默忽略；bot 消息继续忽略防互刷）
- 群聊身份：新增 `ConversationIds` / `GroupIdentityResolver`；群会话 id `qq-group:<group_openid>`
  负责会话历史与回复目标，人设/记忆/工具默认借用机主（`qq.group-as-owner=true`，`ALERT_QQ_OPENID`）；
  群聊**不调度记忆提取**（不往主人记忆写）；斜杠命令先剥「【群成员 xxx】」前缀并按机主身份处理
- 单测：`GroupIdentityResolverTest` 3、`QqMessageMapperTest` 4、`AgentOrchestratorGroupTest` 2；
  全量 488 通过（2 skipped）
- **提交** `4e1cb5e`

### 记忆周报 + 整理建议（A+B 合一）
- 新增 `MemoryWeeklyService` / `MemoryWeeklyJob`（每周日 20:00，`memory.weekly-report-cron`）+
  表 `memory_weekly_report`（`deploy/postgres/V33__memory_weekly_report.sql`，已先在线上建表）
- 周报内容：事实层/三层体检数字 + 本周变更统计 + LLM 整理建议（语义重复经历合并、TASK 晋升 PROFILE）；
  **建议只列不自动改**
- 入口：聊天 `/memory weekly`（看详情）、`/memory weekly apply`（确认应用）；
  管理接口 `POST /api/admin/memory/weekly/generate?useLlm=&publish=`、`GET /weekly/latest`、`POST /weekly/apply`
- 配置：`memory.weekly-report-enabled=true` / `weekly-report-llm=true` / `weekly-report-cron`
- 测试：`MemoryWeeklyServiceTest` 6 条；全量 479 用例通过（2 skipped）。
- **提交** `a0a92dd`

### 自主模块 `self/` 审计（第一轮）+ 补测
- 修 `SelfWorkspaceService.delete("")` / `delete("/")` 会删掉工作区根目录（空工作区时整目录被删）→ 根目录不可删；
  修 `StancePromoter.stats()` 排序在 `at` 为空时 NPE（改成 nullsLast）。
- 新增 4 个测试类共 19 条（`self/` 此前 0 测试）：`FsrsTest` 5、`SelfOffPeakTest` 2、
  `SelfWorkspaceServiceTest` 6（越界、符号链接、根目录、大小上限；符号链接在 Windows 跳过）、
  `StancePromoterTest` 6（提升/修订/旧反例不翻烧饼/空时间）。
- 审计范围：SelfTurnRunner / SelfActivityJob / SelfReflectionJob / SelfSpeakService / SelfQuestStore /
  SelfWorkspaceService / StancePromoter；未发现其他明显 bug。
- 验证：全量 474 用例通过（2 skipped）。
- **提交** `fe7c901`

### AGENTS.md 刷新过期信息
- 最后更新 2026-12-15；工具 68 个/23 类（渐进式默认 35 个）；系统提示词 5 组约 2500 字符；
  思考档位按生产实际（dialog_first/dialog=minimal、extract=low）；主线 DeepSeek 官方 deepseek-flash；
  文档表指向 memory-architecture / memory-audit；补记 12-15 两次修复。体积 35,068 字节（约 55% of 64KB）。
- **提交** `1c559bd`

### 工具线程丢失本轮状态：sayToUser 一直失败、语音排后丢失、画图额度失效
- **根因**：工具在 `toolTimeoutPool`/`tool-parallel` 线程里执行，`TurnProgress` 等 ThreadLocal 在工具线程上是空的。
  `sayToUser` 每次都返回 FAILED「现在不是对话中」（生产 11:07:17 / 11:07:49 日志）。
- **修复**：`TurnProgress` / `VoiceOutbox` / `DrawBudget` / `SelfTurnMark` 增加 `snapshot()/withState()`，
  在 `AgentLoop.executeToolRequests` 与 `executeOne` 两个线程边界统一用 `runWithTurnState` 传递（同一轮共享状态，池线程用完恢复）。
- **行为调整**：系统提示词“表达”组 + 画图工具描述：信息齐了、该画/该改就接着做，别停手问「要我照这版画就说一声」；
  `TurnProgress.emit` 无上下文文案明确“不代表对话结束，该做的照常做完”。
- **验证**：全量 455 用例通过；chat-quality 13/13（日志 sayToUser status=SUCCESS）；agent eval 26/26。
- **提交** `4a13c19` · 已部署

### 记忆三层（画像 / 经历 / 任务）体检与清理
- 新增 `MemoryLayerMaintenanceService`（默认 dry-run、不物理删除、写 `memory_change_log`）：
  `audit` / `backfillTaskValidity` / `expireStaleTasks` / `expireTasksByIds` / `dedupeExperiences`。
- 管理接口：`GET /api/admin/memory/layers/audit`、`POST /layers/repair?apply=&backfill=&expire=&dedupe=`、`POST /layers/expire-tasks?apply=&ids=`。
- 生产执行：62 条 TASK 补 `valid_until`（创建+180 天）；2 组 EXPERIENCE 近似重复合并（保留 #108/#107）；
  人工审阅后选择性过期 31 条旧 TASK、保留 15 条仍有用；TASK ACTIVE 66→35。
- **验证**：`MemoryLayerMaintenanceServiceTest` 6 条；全量 451 用例通过。
- **提交** `be67ca5`、`05f15ec` · 已部署

### 事实层治理（教室/课表不会再记错、过期事实不再被召回）
- `recallFacts` 补 `validTo` 检查（向量路 + 关键词兜底路共用 `expiredOrInactive`）。
- 新增 `MemoryFactMaintenanceService` + `GET /api/admin/memory/facts/audit`、`POST /facts/repair?apply=`；
  每日 03:30 自动只读巡检写日志（`memory.fact-audit-cron`）。
- 生产清理：合并 3 组 subject（5 行改名）、validTo 过期 1 条、时间词/截至 6 条标 EXPIRED；active 48→41；重复/过期/时间词均 0。
- 召回为空时附“以前记过但已过期/被取代”的旧记录（明确要求只能说成待确认，不能说成现状）；
  写入时沿用库里已有 subject 拼法（`reuseExistingSpelling`）防老数据被拆成两个 subject。
- 修了合并逻辑里的 bug：先改名刷新 `updatedAt` 导致旧值在冲突时反杀新值（单测抓到）。
- **验证**：memory-cases 28→32（周五嵌入式课提取→召回、别名用例），本地 32/32；全量 445+ 通过。
- **提交** `661cbbb`、`d495300`、`edea569`、`21befc4`、`fc1d1fb`、`ed0f187`、`b4cddf6`、`d6790d5`、`d6b2b7f`、`d06d5bb` · 已部署

### 提示词工程
- 系统提示词：33 条编号规则 / 4817 字符 → 5 组结构 / 2507 字符；防漂移测试 `AgentPromptBuilderTest`（≤2600）。
- 抽取提示词：加预算 + 输出字段契约测试 `MemoryExtractorPromptTest`；删掉“实测旁白”（5366→5001）。
- 新规则（均来自真实对话证据）：记一下≠订提醒、被指出记错要承认、长活第一步先 sayToUser（改成可操作条件）、
  过期旧记录只能待确认、该继续做别半路收尾。
- 其余 10 个提示词站点审过；B 站工具描述的繁体错字修正。
- `tools/chat-quality.py` 场景 11→13（`memory-unknown`、`correction`）。
- **验证**：chat-quality 13/13、agent eval 26/26。
- **提交** `7c2e24b`、`21befc4`、`0f8ad01`、`530d093`、`a881430` 等

### 功能细节与体验
- 定时任务 Cron 文案改中文渲染（每周一、周三、周五 09:00 / 每 3 天 09:00），新增 7 条单测。
- 定时任务通用异常分支也通知用户“这次没执行成”（原来只写库+日志），新增 3 条 execute 单测。
- `ReplySplitter` 单测 11 条、`TurnProgress` 单测 10 条。
- 生产 `extract` 思考档 `high` → `low`：通过 `POST /api/admin/llm/scenarios`（DB 覆盖，重启后仍生效）；
  成本约降 2/3；本地 low/high 记忆评测均 32/32。
- **提交** `6824fe0`、`1f6c459`、`3b779fb`、`19dfd31`

### 重构（拆大类）
- `QqChannel` 拆出 `QqQuoteCache`（引用消息缓存 + 回查，8 条单测）。
- `AgentLoop` 拆出 `ToolReplyFormatting`（工具尾注 / 失败提示 / 来源块 / 披露剥离）。
- `AgentOrchestrator` 拆出 `InboundAttachmentProcessor`（文档提取 / 视频抽帧 / 分享视频预读，5 条单测）。
- **提交** `e8f1275`、`505be83`、`91fbcbc`

## 2026-12-14

- 主线路切回 DeepSeek 官方 `deepseek-flash`（`8a180f4`）。
- compose 透传告警阈值（heap/disk）并重排运维告警（`f34e230`）。
- 画像类别补全：关键词表按 87 条真实画像校准（覆盖率 69%→99%），写入时自动打类，
  回填接口 `POST /api/admin/memory/reclassify`，生产 100/100 有类别（`f54de0d`）。
- 对话体验回归脚本 `tools/chat-quality.py`（12 场景）+ 补回“长活先应一声”编排规则（`795a72b`）。

## 2026-12-13

- 别把 `__pycache__` 提进仓库（`761004f`）。
