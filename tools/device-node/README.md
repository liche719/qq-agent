# 设备能力节点（device node）

让 qq-agent 能在**你自己这台电脑**上做受限的事。第一版只有两个只读能力：列目录、读文本文件。

## 为什么要有它

Agent 装在服务器上，它看不见你机器上的文件，也碰不到你的环境。接一个聊天通道解决不了这个问题（QQ 在手机上、电脑上都有了）——缺的是**眼**和**手**，所以这里加的是一个"工具提供方"，不是又一个 channel。

## 怎么跑

```powershell
# 1) 服务器端先配口令（.env 或环境变量），不配就是关闭状态
#    AGENT_DEVICE_TOKEN=一串够长的随机字符串

# 2) 本机：只允许访问桌面和文档两个目录
$env:SERVER_URL   = 'https://你的域名'
$env:DEVICE_TOKEN = '与服务器 agent.device.token 一致'
$env:DEVICE_ROOTS = 'C:\Users\33721\Desktop;C:\Users\33721\Documents'

# 3) 直接跑（需要 JDK 17+，不用 Maven、不用编译）
java tools/device-node/DeviceNode.java
```

或者用脚本：

```powershell
powershell -ExecutionPolicy Bypass -File tools/device-node/start.ps1 `
  -Server 'https://你的域名' -Token '……' -Roots 'C:\Users\33721\Desktop'
```

启动成功后会看到：

```
设备节点启动：id=DESKTOP-XXXX name=DESKTOP-XXXX server=https://你的域名
  允许访问：C:\Users\33721\Desktop
```

服务器端用 `GET /api/device/status`（带 `X-Agent-Device-Token`）能看到它在线。

## 它怎么和服务器说话

```
节点 ──POST /api/device/poll──→ 服务器   挂起最多 25 秒，等到活就返回；204 = 这轮没活
     ←──── {requestId, capability, arguments} ────
节点 执行（路径必须落在 DEVICE_ROOTS 内）
节点 ──POST /api/device/result─→ 服务器   {requestId, ok, content, error}
```

- **长轮询而不是 WebSocket**：节点是个位数，一条挂 25 秒的连接够用了；WebSocket 要加依赖、要在 nginx 上配 Upgrade 头、要自己写重连——三件都会引入新的失败模式。
- **一次 poll 同时是心跳**：节点超过 `node-ttl-seconds` 没来 poll 就判离线，对应工具从模型的工具列表里消失。**不会留一个注定超时的工具在列表里**，否则模型会反复去调、表现成"它卡住了"。
- **超时怎么记账**：只读能力超时 = 没读到，可安全重试；将来加写文件/执行命令时，超时必须记"结果未知"（可能已经做了），不能当失败重试。

## 安全边界（两侧各校验一次）

| 位置 | 做什么 |
|---|---|
| 服务端 | `agent.device.token` 为空 = 整套功能关闭（fail-closed）；能力白名单写在服务端，节点不能自己声明"我是只读的" |
| 传输 | 独立于面板口令（`X-Agent-Device-Token`），节点被拿下也不会顺带交出管理后台 |
| 节点 | `DEVICE_ROOTS` 之外一律拒绝；先 `toRealPath()` 再比前缀，防 `..` 和符号链接逃逸；单次读取有字节上限；读到 NUL 字节判定为二进制、不按文本返回 |
| 审计 | 每次调用落 `agent_run/agent_step`，面板可见 |

**还没有做的**（下一步）：写文件、执行白名单命令、二次确认。这些要等只读通路跑顺、审计链路确认无误之后再开——顺序反了的话，第一条"执行命令"就会在没有任何确认的情况下跑起来。

## 已知限制

- 只支持一台机器上的一次运行；同一 `DEVICE_ID` 起两个进程会互相抢任务。
- 读取按 UTF-8 解码，GBK 文件会出乱码（没做编码探测）。
- 没有断点：节点进程退出时，在途的那次调用会超时失败（只读，可重试）。
