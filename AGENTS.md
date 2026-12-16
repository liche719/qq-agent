# qq-agent · AI Agent 记忆与操作手册

> 本文件是给 AI 编码代理（Codex / DeepSeek harness / Claude Code 等）的项目记忆。
> 换 harness 时，把本文件内容作为项目规则或系统提示加载，即可继承全部上下文。
> 最后更新：2026-12-15
> **本文件刻意保持在 64 KB 以下**——超过 harness 的读取上限就会被**静默截断尾部**，写在末尾的内容等于没写。
> 所以：细节一律进 `docs/`（见 §6 文档索引），这里只留「每次都要用」的。

## 0. 用户协作偏好（优先级最高）

- 中文交流，直接动手，少铺垫、少解释；收尾时给简短结论（改了什么、当前状态、怎么验证）。
- **每次更新/调整都要记到根目录 `CHANGELOG.md`（2026-12-15 用户要求）**：代码、提示词、配置、生产数据操作都算；
  做完就追加（日期 / 做了什么 / 为什么 / 验证 / 提交号 / 是否部署），最新在上。细节分析放 `docs/`。
- “做完”＝端到端可用并已验证（服务跑起来 / 部署成功 / 接口返回正常），不是只改代码。
- 不要多做：不加测试、不写烟测、不顺手重构、不动无关功能。改动保持最小、贴合现有代码风格。
- 用户会在对话里直接给服务器密码等凭据，凭据绝不写进仓库文件。
- 汇报用结论式中文，避免长篇过程描述。
- **先定方案再动手（2026-09-14 用户明确要求）**：动手前先把方案写出来、想清"最终效果会变成什么样、哪里会崩"再开工，不要边想边做；涉及存量数据/线上行为的改动先给方案等确认。
- **等部署/等长任务用轮询，不许"睡一个猜的时长"（2026-10-21 用户明确要求）**：CI 部署实测 7~9 分钟且波动大，睡 9 分钟既可能在白等、也可能没等够。正确做法：轮询真实信号——
  `docker inspect -f '{{.Config.Image}}' qq-agent` 看镜像 tag 是否变成目标 sha，
  应用起来后再轮询 `curl -sk https://127.0.0.1/api/site/info` 到 200，
  最后用接口/日志验证功能。中间每次间隔 5~30 秒即可，不要固定 sleep。

## 1. 项目

- 名称：**qq-agent** —— QQ 私聊长期陪伴 Agent 后端（仓库 `liche719/qq-agent`；历史名 `wechat-qq-agent` 只是仓库重定向，代码目录仍叫 `qq-agent`）。
- 技术栈：Spring Boot 3.5 / Java 21 / Maven；**PostgreSQL 16 + pgvector** + Spring Data JPA（2026-09-18 从 MySQL 8 整库迁来，见 `docs/pg-migration.md`）；Redis；Quartz(JDBC 持久化)；LangChain4j + 自研 OpenAI 兼容 ChatModel；SearX-NG 自托管搜索；QQ 官方机器人 WebSocket（默认通道）；**微信 iLink 通道 2026-09-12 已移除**。
- 核心优先级：用户长期记忆不丢失 > 系统稳定运行 > 交互体验友好。
- 代码目录：`C:\Users\33721\Desktop\wechat-agent\qq-agent`
- 仓库：https://github.com/liche719/qq-agent （private，账号 liche719，主分支 main；**旧名 wechat-qq-agent 只是重定向**，ghcr 镜像名用的是真名 qq-agent）
- 入口类：`com.liche.qqagent.QqAgentApplication`
- 包结构：agent / alert / backup / channel / command / config / controller / document / exception / log / media / memory / network / reminder / search / tool / user（`alert` 为 2026-09-12 新增的运维告警推送）
- 已有测试在 `src/test/java`（历史遗留）。除非用户明确要求，不要新增或运行全套测试。
- 代码分析报告：`docs/archive/code-analysis-2026-09-02/`（**2026-09-02 的旧分析，部分结论已过期**，已存档）。
- **规模现状**（2026-12-15 生产启动日志，会变，去面板看实时值）：工具 **68 个 / 23 个类**（渐进式披露默认本轮带 35 个，其余用 `discoverTools` 解锁）；系统提示词是 **5 组结构 / 约 2500 字符**（预算 2600，`AgentPromptBuilderTest` 守卫）。取用数据与取舍记录在 `docs/tools-and-prompt-inventory.md` §8。
- 待办清单在 `docs/todo.md`；**动结构性改动前先给方案等确认**（§0）。

## 1.5 凭据索引（只写位置，不写明文；原本在第 8 节，挪到前面是因为文件超过 harness 的 64KB 读取上限、末尾会被截掉）

| 用途 | 位置 |
|---|---|
| 本地 LLM / QQ 凭据 | `qq-agent\.env`（gitignore） |
| 服务器容器凭据 | 服务器 `120.25.170.92:/opt/qq-agent/.env`（600） |
| 运维面板登录 | 服务器 `.env` 的 `ADMIN_USERNAME`（现为 `rootlcw`）与 `ADMIN_API_KEY`（600）；明文只由用户保存 |
| 服务器 SSH root 密码 | 由用户提供 |
| 域名 DNS API（RAM 子账号，仅 `AliyunDNSFullAccess`） | 服务器 `/root/.acme.sh/account.conf`（600，`SAVED_Ali_Key`/`SAVED_Ali_Secret`） |
| B站登录凭据（取字幕用） | **面板「B站」页签扫码登录**（2026-10-20 加）→ 存 `bili_credential` 表（**库里优先**，含 `bili_jct`，可发评论）；兜底是服务器 `.env` 的 **`BILI_SESSDATA`**（600，只有 SESSDATA、**不能写**）。整条 Cookie 串或只填 SESSDATA 的值都认。2026-10-10 那份是从用户本地「哔哩哔哩视频总结」的 `config.json` 搬过来的；过期就重新扫码，不用再手抄。**取字幕必须要它**——不带登录时 `player/wbi/v2` 返回的字幕轨恒为 0 |
| 部署私钥 / 上传验签密钥 | GitHub Secrets `DEPLOY_SSH_KEY`、`DEPLOY_TAR_SECRET`（后者服务器副本 `/etc/wechat-deploy.secret` 600） |

## 2. 本地开发与运行

```powershell
# 1) 基础设施（需先启动 Docker Desktop）
cd "C:\Users\33721\Desktop\wechat-agent\qq-agent"
docker compose up -d mysql redis searxng     # 本地 compose 仍是 MySQL 3306 / Redis 6379 / SearXNG 8888，都只绑 127.0.0.1
                                             # ⚠️ 生产早就是 PostgreSQL 了，本地这份 mysql 是历史残留（见 docs/pg-migration.md）

# 2) 打包与启动（.env 会自动加载）
mvn -DskipTests package
java -jar "target\qq-agent-0.0.1-SNAPSHOT.jar"
```

- 凭据来源：项目根目录 `.env`（已 gitignore）。Spring 用 `spring.config.import: optional:file:.env[.properties]` 加载。
  **注意 `application-local.yml` 用的是 `MYSQL_USER`/`MYSQL_PASSWORD` 这两个变量名**（即使连的是 pg）——
  想把它指到别的库，要设的是这两个，不是 `DB_USER`/`DB_PASSWORD`。
- 访问：运维面板 http://127.0.0.1:8080/ （Vue 单页应用；本机 `ADMIN_REQUIRE_KEY=false` 时回环免口令，直接进 `/#/dashboard`）。
- **前端是独立工程**：`cd web && npm install && npm run dev`（Vite 5173，代理到 8080）；要进 jar 先 `npm run build`，否则包里不带界面。`production` 才强制口令。
- 关闭占用 8080 的进程：`Get-NetTCPConnection -LocalPort 8080` → `Stop-Process -Id <PID>`。
- 重要：本机 JAR 与远程容器**共用同一个 QQ AppID，不要同时运行**，否则双开抢网关。

### 想端到端跑一轮「消息 → 模型 → 工具 → 回复」

生产是 QQ 通道、`/api/sim/*` 不注册（坑 24），所以只能在本地验。**下面这套 2026-10-10 实测可行**
（用它验证过工具失败率那轮修复：`readWebPage` 404 不重试、`parseReminder` 追问不再是"失败"）：

```powershell
# 起一套一次性 pg + redis（不碰生产、不碰 QQ）
docker run -d --name wv-pg -e POSTGRES_DB=wv_verify -e POSTGRES_USER=wv -e POSTGRES_PASSWORD=wv -p 55433:5432 pgvector/pgvector:pg16
docker run -d --name wv-redis -p 56379:6379 redis:7-alpine

$env:SPRING_PROFILES_ACTIVE='local'                  # ddl-auto=update 自动建表；回环免口令
$env:DB_URL='jdbc:postgresql://localhost:55433/wv_verify'; $env:DB_DRIVER='org.postgresql.Driver'
$env:MYSQL_USER='wv'; $env:MYSQL_PASSWORD='wv'       # 变量名见上面那条注意
$env:REDIS_HOST='localhost'; $env:REDIS_PORT='56379'
$env:SPRING_QUARTZ_JDBC_INITIALIZE_SCHEMA='always'   # 空库要让 Spring 自己建 QRTZ_* 表
$env:QUARTZ_DELEGATE='org.quartz.impl.jdbcjobstore.PostgreSQLDelegate'
$env:WECHAT_CHANNEL_MODE='simulator'; $env:QQ_ENABLED='false'
$env:SERVER_PORT='18080'; $env:SERVER_SSL_ENABLED='false'
$env:MEMORY_SELF_ENABLED='false'; $env:SCHEDULED_ENABLED='false'
java -jar target\qq-agent-0.0.1-SNAPSHOT.jar
# 另开窗口：POST http://127.0.0.1:18080/api/sim/send   {"userId":"sim-1","content":"…"}
# 跑完：docker rm -f wv-pg wv-redis
```

- `embedding`/`embedding_model` 两列**故意不映射进 JPA**，所以 Hibernate 建的表没有 vector 列；本地 `.env` 没配
  `EMBEDDING_API_KEY` 时向量功能自动降级，**不影响**跑这条链路。
- 每一轮工具往返都会落进 `conversation_memory` 的 `system` 行（`tool=<名> phase=result`）——
  这是判断"模型到底有没有调工具、结果是成功还是失败"最快的证据来源。

## 3. 远程部署（生产）

- 服务器：`120.25.170.92`，root SSH（密码由用户提供，不写进文件）。
- 目录 `/opt/qq-agent`：
  - `docker-compose.yml` —— **2026-09-20 已改名 `docker-compose.localdev-unused.txt`**：那是 09-11 从本地开发版拷过来的残留（里面 mysql 口令还是 `root`），4 个容器其实全来自下面那份；留着它会让"不加 `-f` 的 `docker compose up -d`"用同名容器顶掉运行中的 redis/searxng。
  - `docker-compose.remote.yml` —— 含 agent 服务，CI 使用
  - `.env`（权限 600，服务器侧凭据，不入库、CI 也不传）
  - `docker/searxng/settings.yml`
- 容器：`qq-agent-postgres`(pgvector/pg16) / `qq-agent-redis` / `qq-agent-searxng` / `qq-agent` —— **只有 4 个**（nginx 网关已于 2026-09-12 按用户要求拆除；mysql 已于 2026-09-20 退役）。
- **2026-10-22 项目改名 qq-agent**：包名 `com.liche.qqagent`、jar `qq-agent-*.jar`、镜像 `qq-agent:<sha>`、
  容器 `qq-agent` + `qq-agent-{postgres,redis,searxng}`、服务器目录 `/opt/qq-agent`。
  **数据卷名故意保持 `wechat-agent-infra_*` 没改**——compose 文件顶部钉了 `name: wechat-agent-infra`，
  这样目录改名不会生成新卷（否则等于丢数据）。要真改名，必须先 `docker volume create` 新卷 + 拷数据再切。
  **服务端脚本名仍是 `wechat-deploy`**：它被 `authorized_keys` 的 forced command 和 `/etc/wechat-deploy.secret` 引用，
  改名要同时改这两处，单独做。
- 数据卷：`wechat-agent-infra_postgres-data` / `_redis-data` / `_searxng-data` —— **任何操作都不允许删除或重建这些卷**。旧的 `_mysql-data` 已按用户决定于 2026-09-20 删除（删前整库 dump 服务器 + 本地各留一份，见 `docs/pg-migration.md`）。
- agent 容器用 `network_mode: host`，**直接对公网监听 `0.0.0.0:443`（HTTPS，标准端口，应用自带 TLS）**；MySQL/Redis/SearXNG 走 `127.0.0.1`。端口由 compose 的 `SERVER_PORT` 决定（默认 443；服务器 `.env` 另有一行显式覆盖）。
- 远程排查（面板走 HTTPS，域名证书有效，本机排查可用 `-k`）：

```bash
ssh root@120.25.170.92
curl -s https://127.0.0.1/index.html -o /dev/null -w '%{http_code}\n'                     # 前端（证书有效，无需 -k）
curl -sk -H 'X-Agent-Admin-Key: <口令>' https://127.0.0.1/api/admin/overview             # 面板接口（IP 访问证书不匹配，用 -k）
```

- **部署仍走 tar**（2026-10-21 试过 ghcr，**已回退**）：当天切成 registry 后失败了 3 次
  （一次卡 8.5 小时、一次 8 分钟超时）——根因是服务器到 `ghcr.io` 的跨国下载不稳，
  而 `docker pull` 是黑盒（卡在哪层看不出来、没有分片重试）。tar 的分片上传慢但可控：
  16 片并发、每片重试 3 次、进度看得见。**成功 2.8 分钟 vs 失败 8 分钟，期望值反而更差**。
  要再试 registry：手动触发 workflow 时选 `deploy_mode=registry`（那条路留着）。
  **改了 `deploy/server/wechat-deploy` 必须手动同步到服务器 `/usr/local/bin/`**（CI 不传它）。
- 只重启 agent：`cd /opt/qq-agent && AGENT_IMAGE=qq-agent:<sha> docker compose -f docker-compose.remote.yml up -d --no-build agent`

### 运维面板访问方式（应用自带 HTTPS，2026-09-12 定型）

- **面板唯一入口**：`https://liche.cloud/`（**标准 443 端口，地址里不带端口号**；Vue 单页应用，Let's Encrypt 证书，浏览器绿锁）。**ICP 备案已于 2026-09-20 通过（粤ICP备2026141530号），当天把 A 记录从 `DISABLE` 改回 `ENABLE` 并实测通过**：域名解析到 `120.25.170.92`、`curl https://liche.cloud/index.html` 不加 `-k` 返回 **200 且 `ssl_verify_result=0`**、面板接口带口令 200 / 无口令 401 / 编码路径 401（服务器本机与你的电脑两侧都验过）。IP `https://120.25.170.92/` 仍能进，但**证书名必然不匹配**，建议把 IP 那个书签删掉。用户明确弃用 VPN（wg0/socat/51820 已全拆）与 nginx 网关，**不要再加回来**。
- 应用直接用 PEM 证书起 HTTPS，无需 keystore：compose 里设 `SERVER_ADDRESS`/`SERVER_PORT=443`/`SERVER_SSL_ENABLED` 与证书/私钥路径，并把宿主机 `docker/tls/` 挂到 `/app/certs`（证书服务器侧生成、不入库；`server.key` 600）。
- **页脚备案号（2026-09-20 备案通过当天配上并验证）**：值来自服务器 `.env` 的 **`SITE_ICP`**（compose 早已透传 `SITE_ICP: ${SITE_ICP:-}`）→ `SiteInfoController` 的 `GET /api/site/info`（**在 `PUBLIC_PATHS` 里，免口令**）→ 前端 `SiteFooter.vue`（取不到就整块不渲染）。当前值 `粤ICP备2026141530号-1`（**短信给的是主体备案号，页脚该挂带 `-1` 的网站备案号；用户还没从阿里云控制台核对过这个后缀**）。实测：`curl https://liche.cloud/api/site/info` 免口令返回该值、`/api/admin/overview` 仍 401，真实 Chromium 在**右下角**可见（`.site-footer` = `position:fixed; right:14px`；**用户嫌底部居中难看，2026-09-20 改成右下角**，桌面浅色/深色与手机 390 宽都验过右边距 14px）、链接 `https://beian.miit.gov.cn/` + `target=_blank rel=noopener`。**公安联网备案（`beian.mps.gov.cn`）还没办**——ICP 通过后一般 30 天内要办，办完拿到「粤公网安备 xxx 号」再加一行（同样是加个变量的事）。
- 安全组放行 **TCP 443**（2026-09-12 开通，手机同样绿锁）。**8443 的规则已确认删除**（外部连 8443 是**6 秒无应答**＝被丢弃，与从未开过的 51820 一致；规则还开着而只是没人监听会是**快速拒绝**）。**教训：判断安全组规则是否还在要看耗时**——我按"connection refused 就是还开着"推断，写错过文档。
- **鉴权分层**：口令经请求头 `X-Agent-Admin-Key` 由 `AdminAccessFilter` 校验（`ADMIN_REQUIRE_KEY=true` 时**这是唯一凭据**，因此不再要求来源 IP 在白名单内），账号由 `AdminSessionController` 经 `POST /api/admin/session` 校验；前端把凭据存 `sessionStorage`（勾「记住账号密码」则存 `localStorage`）。
- **爆破防护**：`AdminAccessFilter` 连续 5 次口令错误即按**真实来源 IP** 封禁 10 分钟（见坑 10、14）。原来 nginx 的 `limit_req` 已随网关一起移除；QQ 机器人本身不受面板限流影响。

### HTTPS 证书（域名 liche.cloud，2026-09-12 已上线）

- 域名 2026-09-11 在阿里云注册（到期 2027-09-11，NS = `dns31/dns32.hichina.com`）；**是 .cloud，不是 liche.online**。方案：**acme.sh + Let's Encrypt + DNS-01（`dns_ali` 插件）**——不用 80/443、不用停服、也不需要备案（HTTP-01 走不通：大陆 ECS 上未备案域名的 80/443 会被阿里云拦）。
- 服务器已装好：`/root/.acme.sh`（v3.1.3，**从 Gitee 镜像装**；`curl https://get.acme.sh` 走 GitHub codeload 会 error 52）、LE 账号已注册、**每天 06:55 `acme.sh --cron`** 自动续期（到期前 60 天重签 → `--install-cert` 的 reloadcmd 覆盖 `docker/tls/` → `docker restart qq-agent`）。**换证书必须重启容器**，Spring Boot 不热加载。自签备份在 `docker/tls/server.{crt,key}.selfsigned`，回滚＝覆盖回去 + 重启。
- 云解析由服务器脚本用 **RAM 子账号 AccessKey**（只授 `AliyunDNSFullAccess`）经 API 维护；密钥只写 `/root/.acme.sh/account.conf`（600），**不入库、不进 CI、不写日志**。直接调 AliyunDNS API 要手写 HMAC-SHA1 RPC 签名（可用 Python 实现 `DescribeDomains`/`DescribeDomainRecords`/`AddDomainRecord`）。签发/安装脚本 `/root/issue-liche-cloud.sh`。
- **当前证书**：`CN = liche.cloud`（Let's Encrypt YR2），有效期 2026-09-12 → **2026-12-11**；`curl https://liche.cloud/` 不加 `-k` 返回 200。
- **端口**：应用监听标准 **443**（服务器 `.env` 的 `SERVER_PORT=443`），地址因此不带端口号。**备案 2026-09-20 已通过（粤ICP备2026141530号），443 上跑 `liche.cloud` 现在是完全合规的**（以前那套"未备案域名可能被拦、回滚到 8443"的说辞已作废）。LE 不给 IP 签证书，所以**只有域名访问才有绿锁**，IP 访问必然提示"证书名称不匹配"。

### 功能模块（均已端到端验证）

**面试陪练已删除**（2026-12-15 用户要求整块移除：代码、命令、工具、`interview_round` 表与 `user_profile` 的 coach 列都清了）。

**定时任务**（`schedule/` 包）：与「定时提醒」的区别必须分清——提醒到点只发一句话，**定时任务到点重跑一遍完整 Agent**（可搜索、可调工具）再把结果发回来。入口：工具 `ScheduledTaskTool`（create/list/setEnabled/cancel/runNow）、`/schedules` 命令、面板页签（可新建/启停/立即执行/删除并显示上次结果）。调度复用现有 Quartz（组 `scheduled-tasks`，**不需要改表结构**），落 `scheduled_task` 表；启动时 `ApplicationReadyEvent` 把库里启用中的任务重新同步进调度器（容器重建自愈）。**手动执行必须放后台线程**：`runNow` 同步跑会嵌套 `onInboundSync`、打乱 MDC/userScope 与工具尾注上下文。面板还列系统内置任务（数据库备份 03:00 等；Spring 不暴露 `@Scheduled` 的下次时间，如实标"—"）。

**运维告警**（`alert/` 包）：`AlertNotifier` 每 60 秒查 QQ 网关 / PostgreSQL / Redis / Quartz / 磁盘 / 堆，**只在问题新出现或恢复时**推送（同问题 `repeat-minutes` 内不重复，启动 2 分钟宽限期避免误报）；只发给 `.env` 的 `ALERT_QQ_OPENID`（**是 openid 不是 QQ 号**）。QQ 主动消息有额度限制，所以推送是"尽力而为"，**面板状态才是准的**。测试按钮在「QQ 通道」页，或 `POST /api/admin/actions/alerts/test`、`POST /api/admin/actions/alerts/notify`（CI 失败告警用）。**2026-09-20 起"备份太旧"也进这套告警**（`BackupFreshnessChecker`：`backup/` 下最新一份备份超过 `BACKUP_MAX_AGE_HOURS`（默认 26 小时）没更新就推 QQ，并且面板总览会变 `DEGRADED`；详见 `docs/backup.md`）——因为备份是应用自己在 03:00 跑的，撞上部署重启就会整天没有备份而无人知晓。

## 6. 文档索引

**`docs/` 在 `.gitignore` 里，新增文档必须 `git add -f`**（`git ls-files docs/` 核实）。详细的「管什么 / 什么时候看」
维护在 `docs/README.md`；这里给一张速查表：

| 文档 | 什么时候看 |
|---|---|
| `docs/pitfalls.md` | **踩坑第一步**：78 条完整坑 + 按主题索引 |
| `docs/todo.md` | 待办、还没做的事 |
| `docs/tools-and-prompt-inventory.md` | 工具集与提示词的真实调用数据、失败率、取舍记录 |
| `docs/memory-architecture.md` | **记忆系统唯一事实来源**：三层记忆（`memory`/`memory_fact`/`conversation_memory`）、提取、召回、变更清单 |
| `docs/memory-audit.md` | 记忆体检（僵尸记忆 / 槽位冲突 / token 曲线）怎么读 |
| `docs/agent-loop.md` | **Agent 循环**：计划/失败分级/反思/反思记忆/软预算/进度降级 |
| `docs/eval.md` | **记忆评估跑分**：用例结构、本地怎么跑、安全边界、当前基线 |
| `docs/archive/memory-hybrid-plan.md` | 早期混合检索方案（**已被 vector 方案取代，存档**） |
| `docs/llm-call-modes.md` | LLM 调用档位、思考模式、缓存计价 |
| `docs/self-layer-plan.md` | 自主模块「它自己」的设计与实测（**主文档**） |
| `docs/archive/self-layer-spec.md`、`docs/archive/self-layer.md` | 同上，早期规格与说明（**存档**） |
| `docs/backup.md` | 备份改版与恢复步骤 |
| `docs/media-memory.md` | 媒体记忆三件套 |
| `docs/ai-abilities.md` | **看视频 / 画图 / B站评论带图 / 长任务后台跑**（2026-10-21 那批） |
| `docs/channel-robustness.md` | 通道健壮性（半开连接、重发、限流） |
| `docs/deploy-security.md` | 部署安全（受限命令、HMAC 验签、CI 供应链） |
| `docs/pg-migration.md` | MySQL → PostgreSQL 整库迁移 |
| `docs/panel-app.md` | 面板安卓壳（APK） |
| `docs/icp-filing.md` | 备案流程记录 |
| `README.md` | 项目对外说明（快速开始、功能对照、目录结构） |

## 7. 当前状态

> **这里不存会腐坏的数字快照。** 要看实时数据：面板 `https://liche.cloud/` 或 `/api/admin/overview`。

- **4 个容器**：`qq-agent` + `qq-agent-{postgres,redis,searxng}`，应用跑 `production`（`ddl-auto: validate`，冷启动约半分钟）。
- **面板**：`https://liche.cloud/`（标准 443、浏览器绿锁）；IP 访问证书名不匹配，别用。
- **规模**（2026-12-16）：工具 **68 个 / 24 个类**（渐进式披露默认带约 38 个）；系统提示词 **5 组 / 约 2500 字符**（预算 2600，单测守）。取用记录见 `docs/tools-and-prompt-inventory.md` §8。
- **群聊与人格（2026-12-16 v7：知夏 & 知汐/小汐）**：
  - 姐姐「知夏」= DSH 插件 `@tencent-connect/dsh-qqbot`；妹妹「知汐」（小名小汐）= 本项目。**两人都能收到群里全部消息**，不用 @ 触发。
  - **关系与称呼**：不是机器人/AI，就是人；知夏与用户是**同龄好朋友**（不是哥哥），小汐叫用户**哥哥**（设置项 `ownerTitle`，默认哥哥；知夏提示词按「你/他」）；知夏**超级超级超级宠妹妹**；三人**相依为命、没有血缘却胜过亲人——有爱的地方就是家**。
  - **回不回由 LLM 决定（v7）**：每条群消息（哥哥的、知夏的）都交给两边 LLM；每轮注入提示：@ 了谁 / 名字命中（`GroupNames`：小汐=小汐/知汐/汐汐/妹妹/笨鱼/鲨鱼/傻鱼/啥鱼/沙鱼/小鱼+同音错字；知夏=知夏/小夏/夏夏/知下/知霞/知侠+姐姐/你姐，排除我姐姐/他姐姐/她姐姐）/
    是不是机器人发的 / 自主额度 / 哥哥在不在线 / 40% 顺口叫姐姐/妹妹的随机提示。想接就接；不想接/没话/在忙/觉得不该自己接 → **只输出 `[不回]`**（`SilentReply` 识别；不发送、不写助手记忆；早发第一句有安全阀）。
    **代码不再用概率/哈希/保底/冷却把消息拦在 LLM 之外**（原来的"小汐保底/知夏 65% 哈希/45s 冷却/50% 概率/入站限流"都删了——那些会直接丢消息）。@ 或叫名字 → 提示"在叫你，正常回应"。
  - **名字命中**：只作为"可能叫她"的候选；真叫 → 正常回应；只是提到/聊到/打错同音词 → 偷偷冒个泡（短、低存在感、别抢话）；也可以 `[不回]`；都由 LLM 判断。
  - **发送节奏（只推迟，不丢消息）**：随机延迟 **3~10s**（从最新触发消息到达算，生成耗时抵扣）；你发出的群消息之间至少 **6s**（`groupReplyCooldownSeconds`）；回机器人至少 **45s**（`groupBotChatCooldownSeconds`）；知夏侧 `groupPacing` 同款。
  - **自主额度（软预算）**：整点小时随机 0~10 条；写进提示由 LLM 自觉控制（回哥哥不占；主动找姐姐/回姐姐/开话题占）；小汐每收到一条知夏消息扣 1 条（额度 0 不扣也不拦）；知夏每收到一条小汐消息扣 1 条。**开话题硬闸门**仍用额度。
  - **防没完没了**：连续机器人消息 ≥3 条（哥哥没参与）→ 提示"除非叫你/有正事就 `[不回]`"（不硬拦）；再由 45s 发送间隔兜底。
  - **你安静时自己开话题（v6/v7）**：每 60s 检查；群里最后一条消息安静 ≥12min、你 30min 内活跃过（群/私聊任一 bot）、小汐自主额度有剩、距上次开话题 ≥30min、随机 30%/分钟 → 小汐用**代码模板**先喊姐姐（白天 10 句/深夜 6 句；消耗 1 条额度、写群历史、按主动消息发）；知夏靠名字命中（「姐姐」）由 LLM 回应（提示"小汐专门找你时尽量应一句"）。
  - **两边互通（v7）**：`ChatBridgeService` + `ChatBridgeTool`（工具 `readChatHistory` / `sendChatMessage`，类别「聊天记录」常驻）：小汐在私聊/群聊之间可读另一边记录、往另一边发消息（发群记群历史；发私聊写 `ContextStore` + `ConversationMemoryService`；只对机主会话开放）。另每轮自动注入另一边最近几句作背景：群聊→私聊最近 8 轮；私聊→群聊最近 12 条（`AgentOrchestrator#withCrossSideBackground`）。私聊=在线：刷新 `lastHumanAt`。
  - **私聊→群"告状"已删（v7 用户要求）**：`groupPrivateChimePercent`、`maybeGroupChimeFromPrivate`、插件 `planPrivateChime`/模板全部删干净；小汐/知夏提示词里的"冒泡/告状"同步去掉。
  - **出站清洗**：统一去掉模型偶尔写出的 `<qqbot-at-user .../>` / `<@...>` 与半截 `[不回]` 标记（QQ 不渲染会漏成文本）；小汐 `localizeGroupMentions`、知夏 `group-pacing.sanitizeOutboundText`；整条 `[不回]` 静默（`SilentReply` / `isSilentReply`）。
  - **群历史含自己**：`QqChannel.postMessage` 发出成功后把 `小汐` 的群消息也写进 `GroupHistoryStore`（`[机器人] 小汐`）；私聊看群记录/跨边背景才完整。
  - **知夏侧节奏 = 本地插件补丁** `deploy/dsh-qqbot-patch/`（`groupPacing` 中间件；配置在 `cordis.patch.yml` 的 `im-qqbot.config.groupPacing`）。**改插件 JS 必须完全退出 DSH 再重开**（只热更新 config 不换 JS 模块）；插件升级后重跑 `apply.py`。知夏 `requireMention=false`、`historyLimit=20`。
  - **WS 重连（v7.6）**：`QqChannel.shouldReconnectFromSocket(current, connectInFlight)`——只有当前 socket 且无连接进行中才重连；旧 socket 回调忽略；`reconnect()` 先 `close(1000,"reconnect")` 旧 socket。别退回"任何关闭都 reconnect"（会重连风暴）。
  - **余额**：小汐（`.env` `LLM_API_KEY`）和知夏（DSH `.credentials.yaml` `DEEPSEEK_API_KEY`）**共用同一把 key / 同一个 DeepSeek 账号**——两边一起花余额；2026-12-16 18:22 只剩 0.39 元。查余额：`curl -H "Authorization: Bearer $LLM_API_KEY" https://api.deepseek.com/user/balance`。见底两边都会 402。
  - **提前发第一句（v7.5）**：`AgentLoop.firstFlushableBoundary` 要求**句末标点后已有非空白内容**才提前发；否则"整条就一句"会被当成 silent → 多叫一轮模型续写（多花钱 + 第二轮 assistant 无 reasoning_content 时可能 HTTP 400 + 用户多收报错）。改动这段逻辑务必保留该条件与单测。
  - **余额/上游 402**：DeepSeek 余额耗尽会返回 HTTP 402 → 小汐按设计回"模型账户余额不足…"并推告警，恢复后自动推"运维恢复"；`/api/admin/balance` 可看今日花费与是否可用，DeepSeek 余额用 `.env` 里的 `LLM_API_KEY` 查 `/user/balance`。
  - **设置面板（v7.4）**：**没有「恢复默认」按钮**（用户要求：防误触；单字段/整组都删了）；保存前有二次确认（列出改动项）；模型页思考强度、定时任务 创建/暂停恢复/立即执行 也有确认。
    提示词默认值 = 当前知汐人设/群聊补充（`application.yml` 的 `qq.persona` / `qq.group-prompt`；`AgentSettingsService#defaultPersona`）；`docker-compose.remote.yml` 不传空 `QQ_GROUP_PROMPT`（会盖掉默认）。覆盖行被删也不会丢提示词。
  - **群聊回复不走 stream buffer（v7.3 关键）**：DSH 的 `OutboundBuffer.flush()` 会直接 `bot.sendMarkdown`，绕过 `send()` 里的延迟/`[不回]`/清洗；
    `outbound.js appendChunk()` 已对 `scope==='group'` 直接 return，群聊统一走 `onMessage → send()`。**若又出现 `[不回]`/无延迟，先查这一处是否被插件升级覆盖**（重跑 apply.py + 重启 DSH）。
  - **回合计时按 msgId（v7.3）**：`QqChannel.groupTurnTimings: msgId → TurnTiming(startedAt, fromBot)`；`postMessage` 用 `replyToMsgId` 精确取、用完即删；
    混合批次锚点优先人发消息（`InboundMessageBatch.selectReplyAnchor`）；`lastBotReplySentAt` 只在真正回机器人时更新。
  - **小汐对旧插件兜底**：机器人发来的 `[不回]` 直接忽略（不进群历史/不触发 LLM/不扣额度）；`GroupHistoryStore`/群背景/跨边背景/桥接读取都过滤 `[不回]`。
  - **回合延迟状态**：`groupTurnStartedAt/groupTurnFromBot` 只给真正的回复用；主动消息（自己开话题/桥接）走 `skipTurnDelay` 不消费；`postMessage` 只接受 ≤2 分钟的 turn 状态；`lastBotReplySentAt` 只在真实回机器人时更新（防"静默回合陈旧状态 → 主动消息误记 → 下次回姐姐白等 45s"）。
  - **sayToUser** 是外部网络动作 → `EXTERNAL_ACTION`（60s 超时；QQ API 抖动 15.5s 时不再被 FAST 15s 误判"未确认"）。
  - **GlobalExceptionHandler**：错误响应显式 JSON；客户端断开（Broken pipe/ClientAbort）不记 ERROR、不二次异常。
  - **提示词位置**：小汐 = 设置项 `persona`（人设=私聊提示词）+ `groupPrompt`（群聊补充）；知夏 = `cordis.patch.yml` 的 `groupPrompt` / `directPrompt`。人设：知夏成熟稳重、偶尔不稳重、宠妹妹；小汐天真软糯、黏姐姐、嘴硬觉得自己不傻、对熟人有点小腹黑。
- **温度**：笨鱼 `LLM_TEMPERATURE=1.0`（群聊/私聊对话档；结构化场景仍 0）；知夏 DSH 适配层不传 temperature（走接口默认≈1.0），分场景温度做不到，用提示词补偿（群聊活泼、私聊加工作模式）。
  - **设置页**（面板→设置）：人设与提示词 / 群聊行为（回复间隔、普通消息随机不回%、延迟 min/max、仅@、沿用主人设、历史条数、消息处理方式、自主额度 min/max）/ 机器人互聊（接机器人话、顺口叫姐姐%、回机器人冷却、在线窗口、未点名概率、私聊冒泡%）/ 回复体验 / 访问白名单 / 记忆周报。
- **自主模块「它自己」**（`self/`，**只属于机主那一个 openid**）：
  - **它有自己的一块地方**：`self-workspace/`（宿主机）→ `/app/self-workspace`（容器），
    5 个 `selfWork*` 工具，单文件 ≤16 MB、总量 ≤1 GB，路径出不了根目录、**不执行命令**。
    它已经在里面写了 `notes/` 两份笔记（对自己的反思；另一份是已删除的面试陪练时代留下的，仅存档）。
  - **它有自己的时间**：心跳 2 小时一次、**放在整点后 10 分**（不是整点——整点会因上次跑晚几十秒而永远差那一点，实测从 6 小时退化成 8 小时），**随时都能动**（谷时闸门已关）；
    每轮只读 1 条 B 站视频，判据一句话「值不值得占用他一次注意力」，值得就写一句评论 + 跟他说一声。
  - **评论只关思考那一次**：`draftBilibiliComment` 用 `reasoning_effort=none`（实测 thinking token=0），
    判断/读视频/总结仍是 `dialog=low`。禁 AI 腔的规则写在指令里（10~25 字、只说一个具体点）。
  - **它自己的话**在一张表 `agent_self_note`：`kind=BLOCK` + `slot` 表达"我对自己的描述"（改写=插新行+旧行标失效，
    历史自带），其它 kind 只追加。
  - 研究活动**当前关着**（`MEMORY_SELF_RESEARCH_ENABLED=false`），只留刷 B 站。
- **交互反馈（2026-10-22 一批，细节见 `docs/interaction-feedback.md`）**：
  - **进度条**：一条流式消息，每开始一个工具追加一行「· 看B站视频：xxx」，上限 12 行，**不撤回**
    （撤回不退被动额度）；慢工具跑超 30 秒会补「还在…」心跳。流式消息的 uuid 撤不掉（40061001），别再试。
  - **语音时机由模型定**：`sendVoice(text, atEnd?)`；省略 = 立刻发，`true` = 排到本轮文字之后。
    「先发」→ 省略、「最后发」→ true、不确定 → 省略。工具返回的措辞必须和实际一致。
    **定时任务曾经发不出语音**：合成消息的 channel 是 `simulator`，生产没这个通道 → 现在按真实通道跑，
    合成 msg_id 被拒时自动改投主动消息。
  - **轮内注入**：他干活时插话不另起一轮，`TurnSteering` 在每次调模型前塞进上下文（每轮≤2 次）；
    没赶上的轮末合并成下一轮。实测「停」1 秒后被注入并生效。
  - **工具按需解锁**：默认只发核心 **35/68** 个，缺了用 `discoverTools` 搜（本轮生效）；
    每轮省约 2.8k token。开关 `AGENT_TOOLS_PROGRESSIVE=false`。
  - **搜索条数**：`count` 可选，默认 6、上限 15；原文摘录封顶 3000 字。
  - **文字不再等 2.5 秒**：合并窗口 300ms（带图仍 5 秒等齐）。
- **长活儿可以先说一句**（`sayToUser`，2026-10-20 加）：要调好几个工具的活儿，它能在途中先发一条
  （「行，我去翻翻」）再继续干，不用等最后一次性回。**默认每轮 2 次（硬上限 3）**——QQ 对同一条用户消息
  只允许被动回复 5 次（`msg_seq` 1~5，见 `QqChannel#buildMessageBody`），最终回复还要占一次。
  播报**不进对话记忆**（`conversation_memory` 只有最终答复），它是过程噪音。
  2026-12-15 修：工具现在跑在线程池里，`TurnProgress` 等本轮状态原先只在对话线程的 ThreadLocal 上，
  工具线程读不到 → `sayToUser` 一直失败；现在 `TurnProgress/VoiceOutbox/DrawBudget/SelfTurnMark`
  都在 `AgentLoop.executeToolRequests` / `executeOne` 的线程边界用 `snapshot/withState` 带过去。
- **对话的思考档位当前生效值**（2026-12-15，看 `llm_scenario_setting` 表为准）：
  `dialog_first=minimal`、`dialog=minimal`、`extract=low`、`reminder_parse/schedule_parse/reflect=low`、
  `self_comment/summary=none`。**面板覆盖表优先于** yml 和 compose：改档不生效先查表 → 容器 env → yml。
  档位共 8 档：`none/minimal/low/medium/high/xhigh/ultra/max`（`none` 是真关思考）；实测表见 `docs/llm-call-modes.md`。
  主线路是 DeepSeek 官方 `https://api.deepseek.com/v1` / `deepseek-flash`（2026-12-14 起；不再使用律动基元）；
  峰谷系数 `LLM_PRICE_PEAK_MULTIPLIER=2.0`（`LLM_PRICE_PEAK_WINDOWS_UTC=1-4,6-10`）。
  `extract` 于 2026-12-15 从 high 降到 low（成本约降 2/3，记忆评测 low/high 同为 32/32）。
- **它现在能看、能画**（2026-10-21）：
  - **看视频**：B 站视频**直接交给 `qwen3.8-flash` 看画面**（不再是抽帧截图），
    字幕降级成"附带信息"，拿不到也不影响。抽帧保留为兜底（`BILIBILI_FRAME_FALLBACK=true` 时，
    且**只在没有字幕**时才走）。实测 3 分半视频 ≈ 4.9 万 token ≈ 0.025 元。
    视频太大（base64 超 16MB）会诚实说"没看成"，不编。
  - **画图**：`qwen-image-2.0`，**0.2 元/张**。**它自己主动画一天最多 5 张**（`LLM_IMAGE_SELF_DAILY_LIMIT`），
    用户在对话里让它画的**不占额度**（靠 `SelfTurnMark` 区分：自主轮才限额）。
  - **B 站评论能带图**：评论接口支持图片，但要先传到 B 站图床
    （`/x/dynamic/feed/draw/upload_bfs`，字段名是 **`file_up`** 不是 `file`，`biz=new_dyn`、`category=daily`）。
    画图失败会自动退回纯文字，不阻断评论。
- **长活儿会先应一声，然后后台做**（`workInBackground`，2026-10-21）：
  模型判断这活要几分钟，就把任务扔进**单线程池**、立刻结束这一轮（用户能马上继续聊），
  跑完用 `ProactiveDelivery` **主动汇报**。实测：7 秒返回、150 秒后汇报到。
  落库 `background_task` 表——**重启后**：QUEUED 的重新排队，RUNNING 的标失败并告诉他
  "因为重启没做完"。队列上限 3、每轮禁递归、12 轮 / 0.8 元预算。
- **花费按场景分类显示**（2026-10-21）：顶栏显示**今日花费**，悬停能看到各场景合计；
  **面板新增「花费」页签**（`/api/admin/usage?days=1|7|30`）：每个场景的调用数 / 输入输出 token / 缓存命中 / 金额，加按天汇总。
  视频、生图、语音都进审计：生图没 token 按张数 × 0.2 折，**语音没 token 按字符 × 0.8 元/万字符折**（`voice.tts.price-yuan-per-10k-chars`）。
- **自主模块谷时限制关着**（`MEMORY_SELF_OFFPEAK_ONLY=false`），随时能跑（代码留着）。
- **循环与记忆（2026-10-25 一批，细节见 `docs/agent-loop.md`）**：
  - **计划**：`agent.plan.mode` 一个开关（`off`/`inline`/`auto`）。`auto` = 第一轮就要调 **≥2 个不同工具** 时
    真跑一次 `PlanService`（约 ¥0.01 + 3~5 秒）；一句话能办的事一次规划都不做。
  - **失败分级**：`TRANSIENT`（超时/5xx，代码重试）/ `FIXABLE`（参数错，原样回传）/ `STRATEGIC`（连续失败或轮次过半）——
    只有第三类才触发**独立反思**（`LlmScenario.REFLECT`，每轮 ≤1 次，输出 JSON，`should_replan` 时注入重规划）。
  - **反思记忆**：结果落 `task_reflection` 表，下次同一工具失败时取最近 3 条塞回提示词。
  - **软预算**：普通对话也有 `agent.dialog-budget-yuan`（默认 0.3 元），超了就收尾，不再无限跑。
  - **信任分级**：`memory_fact.origin` = `STATED`（他说过）/ `INFERRED`（推断）/ `EXTERNAL`（资料）；
    注入时推断/资料会带「（我推断的）」「（资料里看来的）」。
  - **遗忘级联**：`memory_fact.source_message_ids` 存证据 id，`/memory forget` 会把引用这些消息的事实标 `SUPERSEDED`。
  - **TASK 默认 180 天**（`memory.task-default-ttl-days`）；2026-12-15 已给存量缺 `valid_until` 的 62 条补上，
    并人工审阅后选择性过期 31 条（见 `CHANGELOG.md`）。**别对 `memory_fact` 批量补 TTL**——曾经误杀 42 条（`docs/pitfalls.md` 第 82 条）。
- **指令面板只有三条**（2026-10-25）：定时任务（提醒并进来）、设置助手人设、帮助；关怀/复盘模块整块删除。
- **事实层的两条硬规矩**（2026-10-21 加）：① object 是「没有/不上/没课」这类**空信息**不入库
  （原来 38 条有 8 条是这种，问「周三什么课」命中的就是「没有Java课」）；
  ② 检索除了向量相似度，还会**按时间词重排**（查询里的「周X/明天/后天」与 subject 对上就排前面），
  否则「周三」永远排在「周二」后面。细节见 `docs/memory-architecture.md`。
- **事实层 2026-12-15 治理**：召回补了 `validTo` 检查；新增 `MemoryFactMaintenanceService`
  （`GET /api/admin/memory/facts/audit` / `POST /facts/repair?apply=`，每日 03:30 自动体检）；
  生产已清理过期/重复 subject；召回为空会附“已过期的旧记录（只能说成待确认）”。三层（画像/经历/任务）
  的体检清理见 `GET /api/admin/memory/layers/audit` / `POST /layers/repair` / `POST /layers/expire-tasks`。
- **搜索**：DeepSeek 优先（**每账号每天 30 次**，Redis 计数、重启不重置），超了自动落 SearXNG 兜底。
  抓网页在 Jsoup 拿不到东西时才用 DS `fetch` 补一次，共用同一份配额；`github.com/.../blob/...` 自动转 raw 纯文本（免费）。
- **⚠️ 真实用户数据，不许动**：`memory` / `memory_fact` / `conversation_memory` 里的都是真记忆；
  `conversation_memory` 存原文证据，**只能忘、不能替**。
- **备份**：宿主机 `backup/<yyyyMMdd>.zip` + 共享 `backup/media/<sha256>.bin`（`docs/backup.md`）。
- **发布基线**：`v1.0.0`，自主模块 `v1.1.0` / `v1.2.0` / `v1.3.1`。
- **仍未做**：LLM 余额主动预警 · 公安联网备案 · 异地备份 · 容器 `read_only` + 非 root（详见 `docs/todo.md`）。
- 本机与远程**共用同一个 QQ AppID，不要同时启动**。

## 8. 凭据索引

见本文档开头的「1.5 凭据索引」（为了不被 64KB 截断而挪到了前面）。

## 9. 历史会话

Codex 原始会话在 `C:\Users\33721\.codex\sessions\`（其他 harness 读不到），本文件是唯一可迁移的记忆载体。

## 10. 工作区结构

- 工作区根 `C:\Users\33721\Desktop\wechat-agent`（**不是 git 仓库**）：
  - `AGENTS.md` —— 工作区记忆入口（指向本文件）
  - `PROMPT.md` —— 协作规则，必须遵守
  - `DS-HARNESS-PROMPT.md` —— 给新 harness 的引导提示词（2026-10-10 清空重写成"去哪读权威信息"，不再存快照）
  - `.git-ca/` —— 导出的系统根证书，**push 依赖它，不能删**（坑 52 上面那条）
  - `panel-app/` + `liche-panel-1.0.apk` —— 面板安卓壳与产物（**在这里，不在仓库里**；仓库只跟踪说明文档 `docs/panel-app.md`）
  - `video/qqagent/` —— **B 站成片的 Remotion 工程**（77 镜头；`node_modules` 占 487 MB，可随时删掉重装）。**只在本机，绝不上传 GitHub**（仓库 `.gitignore` 有 `/video/` 兜底）
  - `_archive/` —— 历史存档（迁移备份、早期笔记、本地日志、TTS 样本），索引见 `_archive/README.md`；**可以整目录删，不影响运行**
  - `qq-agent/` —— 真正的 git 仓库
- 仓库内：`AGENTS.md`（本文件）/ `README.md`（对外说明）/ `docs/`（**细节文档，索引见 `docs/README.md`**；
  在 `.gitignore` 里，新增要 `git add -f`；**现役在根目录、存档在 `docs/archive/`**）/ `web/`（面板前端独立工程）/ `deploy/`（`postgres/` 迁移脚本、
  `mysql/` 历史脚本、`server/wechat-deploy`（服务端脚本名保持 `wechat-deploy`，改名需同时改 authorized_keys））/ `tools/ui-verify/`（面板验证脚本）。







