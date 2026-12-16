import io

# ================= 1) QqChannel =================
p = 'src/main/java/com/liche/qqagent/channel/qq/QqChannel.java'
s = io.open(p, encoding='utf-8').read()
def rep(old, new):
    global s
    assert old in s, old[:110]
    s = s.replace(old, new, 1)

rep('''    /** 群会话 → 上一轮是不是由机器人消息触发（决定回姐姐时是否要遵守互聊最小间隔） */
    private final ConcurrentMap<String, Boolean> groupTurnFromBot = new ConcurrentHashMap<>();
''', '''    /** 群会话 → 上一轮是不是由机器人消息触发（决定回姐姐时是否要遵守互聊最小间隔） */
    private final ConcurrentMap<String, Boolean> groupTurnFromBot = new ConcurrentHashMap<>();
    /** 主动消息（自己开话题/桥接工具）不走"回合回复延迟"：别消费上一次静默回合留下的陈旧 turn 状态 */
    private final ThreadLocal<Boolean> skipTurnDelay = new ThreadLocal<>();
''')

# ignore bot silent-marker messages before history/decision
rep('''        if (groupHistoryStore != null && !content.isBlank()) {
            groupHistoryStore.record(conversationId, message.messageId(), speaker, content, message.bot());
        }
        learnSelfMemberFromMentions(data, conversationId);
''', '''        // 2026-12-16：对方机器人（旧插件/异常情况）把「[不回]」当普通消息发出来时——
        // 既不是真在说话，也不该进历史/触发小汐的 LLM/消耗额度；直接当没看见
        if (message.bot() && com.liche.qqagent.agent.SilentReply.isSilent(content)) {
            log.debug("[qq] ignore bot silent-marker msg group={} member={} content={}",
                    message.groupOpenid(), message.memberOpenid(), content);
            return;
        }
        if (groupHistoryStore != null && !content.isBlank()) {
            groupHistoryStore.record(conversationId, message.messageId(), speaker, content, message.bot());
        }
        learnSelfMemberFromMentions(data, conversationId);
''')

# sendProactive wrapper: bypass turn delay
rep('''    private boolean sendProactive(String userId, String text, boolean markdown) {
        markGroupActivity(userId);
        return outbound().sendProactive(userId, text, markdown);
    }
''', '''    private boolean sendProactive(String userId, String text, boolean markdown) {
        markGroupActivity(userId);
        // 主动消息不是"某轮消息的回复"：不消费/不污染回合延迟状态（否则上一次选择不回留下的陈旧
        // fromBot/开始时间会被这次发送吃掉，还会把 lastBotReplySentAt 记错 → 下一次回姐姐白等 45 秒）
        skipTurnDelay.set(Boolean.TRUE);
        try {
            return outbound().sendProactive(userId, text, markdown);
        } finally {
            skipTurnDelay.remove();
        }
    }
''')

# postMessage: bypass + stale guard
rep('''        Long turnStartedAt = groupTurnStartedAt.remove(conversationId);
        if (turnStartedAt != null) {
            waitHumanLikeDelay(conversationId, turnStartedAt);
        }
        if (QqMessages.isGroup(conversationId)) {
''', '''        if (!Boolean.TRUE.equals(skipTurnDelay.get())) {
            Long turnStartedAt = groupTurnStartedAt.remove(conversationId);
            // 超过 2 分钟的 turn 状态一定是上一轮"选择不回"留下的陈旧值，不能拿来算这次的延迟
            if (turnStartedAt != null) {
                long age = System.currentTimeMillis() - turnStartedAt;
                if (age >= 0 && age <= 120_000L) {
                    waitHumanLikeDelay(conversationId, turnStartedAt);
                }
            }
        }
        if (QqMessages.isGroup(conversationId)) {
''')
io.open(p, 'w', encoding='utf-8', newline='\n').write(s)
print('QqChannel ok')

# ================= 2) GroupHistoryStore: don't record bot silent markers =================
p = 'src/main/java/com/liche/qqagent/channel/GroupHistoryStore.java'
s = io.open(p, encoding='utf-8').read()
old = '''        if (conversationId == null || conversationId.isBlank() || content == null || content.isBlank()) {
            return;
        }
'''
new = '''        if (conversationId == null || conversationId.isBlank() || content == null || content.isBlank()) {
            return;
        }
        // 机器人发来的「[不回]」是"这轮不说话"的标记，不该进群历史（也不该垫给另一边当背景）
        if (bot && com.liche.qqagent.agent.SilentReply.isSilent(content)) {
            return;
        }
'''
assert old in s
s = s.replace(old, new, 1)
io.open(p, 'w', encoding='utf-8', newline='\n').write(s)
print('GroupHistoryStore ok')

# ================= 3) AgentOrchestrator: skip silent lines in group background =================
p = 'src/main/java/com/liche/qqagent/agent/AgentOrchestrator.java'
s = io.open(p, encoding='utf-8').read()
old = '''        for (GroupHistoryStore.Line line : lines) {
            if (!currentIds.contains(line.messageId())) {
                background.add(line);
            }
        }
'''
new = '''        for (GroupHistoryStore.Line line : lines) {
            if (currentIds.contains(line.messageId())) {
                continue;
            }
            // 历史里可能残留旧的机器人「[不回]」标记：别当背景垫给模型
            if (SilentReply.isSilent(line.content())) {
                continue;
            }
            background.add(line);
        }
'''
assert old in s
s = s.replace(old, new, 1)
old = '''            for (GroupHistoryStore.Line line : groupLines) {
                if (line == null || line.content() == null || line.content().isBlank()) {
                    continue;
                }
                String who = line.bot() ? line.speaker() : "哥哥";
'''
new = '''            for (GroupHistoryStore.Line line : groupLines) {
                if (line == null || line.content() == null || line.content().isBlank()) {
                    continue;
                }
                if (SilentReply.isSilent(line.content())) {
                    continue;
                }
                String who = line.bot() ? line.speaker() : "哥哥";
'''
assert old in s
s = s.replace(old, new, 1)
old = '''                for (ContextTurn turn : turns) {
                    if (turn == null || turn.text() == null || turn.text().isBlank()) {
                        continue;
                    }
                    String role = turn.role() == null ? "" : turn.role().toLowerCase();
'''
new = '''                for (ContextTurn turn : turns) {
                    if (turn == null || turn.text() == null || turn.text().isBlank()) {
                        continue;
                    }
                    if (SilentReply.isSilent(turn.text())) {
                        continue;
                    }
                    String role = turn.role() == null ? "" : turn.role().toLowerCase();
'''
assert old in s
s = s.replace(old, new, 1)
io.open(p, 'w', encoding='utf-8', newline='\n').write(s)
print('Orchestrator ok')

# ================= 4) ChatBridgeService: skip silent lines =================
p = 'src/main/java/com/liche/qqagent/agent/ChatBridgeService.java'
s = io.open(p, encoding='utf-8').read()
old = '''            for (GroupHistoryStore.Line line : lines) {
                if (line == null || line.content() == null || line.content().isBlank()) {
                    continue;
                }
                String who = line.bot() ? line.speaker() : "哥哥";
'''
new = '''            for (GroupHistoryStore.Line line : lines) {
                if (line == null || line.content() == null || line.content().isBlank()) {
                    continue;
                }
                if (SilentReply.isSilent(line.content())) {
                    continue;
                }
                String who = line.bot() ? line.speaker() : "哥哥";
'''
assert old in s
s = s.replace(old, new, 1)
old = '''        for (ContextTurn turn : turns) {
            if (turn == null || turn.text() == null || turn.text().isBlank()) {
                continue;
            }
            String role = turn.role() == null ? "" : turn.role().toLowerCase();
'''
new = '''        for (ContextTurn turn : turns) {
            if (turn == null || turn.text() == null || turn.text().isBlank()) {
                continue;
            }
            if (SilentReply.isSilent(turn.text())) {
                continue;
            }
            String role = turn.role() == null ? "" : turn.role().toLowerCase();
'''
assert old in s
s = s.replace(old, new, 1)
io.open(p, 'w', encoding='utf-8', newline='\n').write(s)
print('ChatBridgeService ok')

# ================= 5) GlobalExceptionHandler: JSON content type + client disconnect =================
p = 'src/main/java/com/liche/qqagent/exception/GlobalExceptionHandler.java'
s = io.open(p, encoding='utf-8').read()
new_file = '''package com.liche.qqagent.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * 全局异常拦截器：所有系统异常统一转化为自然语言友好提示，不暴露堆栈与技术参数。
 *
 * <p>2026-12-16 修：① 错误响应显式用 JSON——原来客户端带 {@code Accept: text/html} 时（浏览器直接开 API 地址/
 * 扫描器）会挑到 text/html，Map 没有对应 converter → 处理异常时又抛 HttpMessageNotWritableException；
 * ② 客户端提前断开（Broken pipe / ClientAbortException）不是服务端错误：不再记 ERROR，也不再尝试回写响应。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Map<String, String>> handleBiz(BizException e) {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", e.getMessage() == null ? "请求有误" : e.getMessage()));
    }

    /** 资源不存在（如访问已移除的页面，或未启用对应模式时访问 /api/sim/*）→ 返回 404 友好提示，不记 ERROR */
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<Map<String, String>> handleNoResource(org.springframework.web.servlet.resource.NoResourceFoundException e) {
        return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON).body(Map.of("message",
                "请求的资源不存在：请确认访问路径，或该功能未在当前模式下启用"));
    }

    /** 客户端主动断开（浏览器关页面/刷新/扫描器半途关闭）：没有可写的响应，也不该算服务端错误 */
    @ExceptionHandler(org.apache.catalina.connector.ClientAbortException.class)
    public void handleClientAbort(org.apache.catalina.connector.ClientAbortException e) {
        log.debug("客户端提前断开连接（忽略）：{}", e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleOther(Exception e) {
        if (isClientDisconnect(e)) {
            log.debug("客户端提前断开连接（忽略）：{}", e.getMessage());
            return ResponseEntity.status(499).contentType(MediaType.APPLICATION_JSON).build();
        }
        log.error("未捕获异常", e);
        return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("message", "出错了，请稍后再试。"));
    }

    /** 断连可能被包成 IOException / 其它异常：沿 cause 链看类型与常见消息（Broken pipe / Connection reset） */
    private static boolean isClientDisconnect(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 8) {
            if (current instanceof org.apache.catalina.connector.ClientAbortException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("Broken pipe") || message.contains("Connection reset")
                    || message.contains("ClientAbort") || message.contains("Response already committed"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
'''
io.open(p, 'w', encoding='utf-8', newline='\n').write(new_file)
print('GlobalExceptionHandler ok')

# ================= 6) SayTool: external action timeout (QQ send can exceed 15s) =================
p = 'src/main/java/com/liche/qqagent/tool/SayTool.java'
s = io.open(p, encoding='utf-8').read()
old = '''    @Tool(value = "干活途中先说一句（不中止任务）。**搜资料、读网页、看视频这类要干十几秒的多步活，开始前就先说一句短的**（如「行，我去查一下」），别先闷头调搜索；中途有阶段性结果可以补一句，一轮最多 2 次。一问一答、闲聊、查天气、记提醒这种快活**别用**。")
    /** 发出去的话撤不回来：失败重试会让用户看到两遍同一句（2026-10-28 补） */
    @com.liche.qqagent.tool.NonIdempotentTool
    public ToolBusinessResult sayToUser(
'''
new = '''    @Tool(value = "干活途中先说一句（不中止任务）。**搜资料、读网页、看视频这类要干十几秒的多步活，开始前就先说一句短的**（如「行，我去查一下」），别先闷头调搜索；中途有阶段性结果可以补一句，一轮最多 2 次。一问一答、闲聊、查天气、记提醒这种快活**别用**。")
    /** 发出去的话撤不回来：失败重试会让用户看到两遍同一句（2026-10-28 补） */
    @com.liche.qqagent.tool.NonIdempotentTool
    /**
     * 2026-12-16：sayToUser 要同步调 QQ 发消息接口（外部网络动作）——实测 QQ API 抖动时 15.5 秒才返回，
     * 被 FAST 的 15 秒超时误判成"结果未确认"（消息其实已发出，模型又补发一遍）。
     * 改成 EXTERNAL_ACTION（60 秒超时），别把慢网络当成工具坏了。
     */
    @com.liche.qqagent.tool.ToolExecutionPolicy(value = com.liche.qqagent.tool.ToolExecutionClass.EXTERNAL_ACTION,
            hasSideEffect = true, retryable = false, allowParallel = false)
    public ToolBusinessResult sayToUser(
'''
assert old in s
s = s.replace(old, new, 1)
io.open(p, 'w', encoding='utf-8', newline='\n').write(s)
print('SayTool ok')
