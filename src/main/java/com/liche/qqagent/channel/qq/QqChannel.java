package com.liche.qqagent.channel.qq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.liche.qqagent.agent.AgentOrchestrator;
import com.liche.qqagent.agent.ChoicePromptService;
import com.liche.qqagent.agent.GroupNames;
import com.liche.qqagent.agent.StreamReplySink;
import com.liche.qqagent.channel.InboundMessage;
import com.liche.qqagent.channel.InboundAttachment;
import com.liche.qqagent.channel.ChatChannel;
import com.liche.qqagent.channel.GroupHistoryStore;
import com.liche.qqagent.channel.OutboundMedia;
import com.liche.qqagent.config.QqRuntimeProperties;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.nio.file.Files;
import java.time.Duration;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Component
@ConditionalOnProperty(name = "qq.enabled", havingValue = "true")
public class QqChannel implements ChatChannel {

    private static final Logger log = LoggerFactory.getLogger(QqChannel.class);
    private static final String TOKEN_URL = "https://bots.qq.com/app/getAppAccessToken";
    private static final String API_BASE = "https://api.sgroup.qq.com";
    private static final String SANDBOX_API_BASE = "https://sandbox.api.sgroup.qq.com";
    private static final int INTENT_FULL = (1 << 0) | (1 << 1) | (1 << 30) | (1 << 12) | (1 << 25) | (1 << 26);
    private final String appId;
    private final String clientSecret;
    private final String apiBase;
    private final boolean groupEnabled;
    /** 群聊历史缓冲（2026-12-15）：把每条群消息记下来，被 @ 时作为背景；用字段注入避免动构造器 */
    @Autowired(required = false)
    private GroupHistoryStore groupHistoryStore;
    /** 全量消息模式下是否必须 @ 才回（默认 true；false 时任何人类群消息都回） */
    @Value("${qq.group-require-mention:true}")
    private boolean groupRequireMention = true;
    /** 运行时设置（2026-12-15）：面板改了「群聊仅回复 @ 机器人」立刻生效 */
    @Autowired(required = false)
    private com.liche.qqagent.config.AgentSettingsService agentSettingsService;
    /** 待答选择题（2026-12-15）：发按钮题时登记、点击回调时认领 */
    @Autowired(required = false)
    private ChoicePromptService choicePrompts;
    /** 群聊机器人互聊闸门（2026-12-15）：偶尔接另一个机器人的话，防无限循环/离线空耗 */
    @Autowired(required = false)
    private com.liche.qqagent.agent.GroupChatGovernor groupChatGovernor;
    private final long apiConnectTimeoutSeconds;
    private final long apiReadTimeoutSeconds;
    private final long websocketConnectTimeoutSeconds;
    private final long passiveWindowMillis;
    private final long typingKeepaliveMillis;
    private final long ephemeralCacheTtlMillis;
    private final long streamStateTtlMillis;
    private final int maxConversationCacheEntries;
    private final int maxMessageCacheEntries;
    private final long reconnectDelayMillis;
    private final long[] reconnectBackoffMillis;
    private final int tokenDefaultExpireSeconds;
    private final long tokenRefreshLeadMillis;
    private final int defaultHeartbeatMillis;
    private final int inputNotifySeconds;
    private final int markdownMaxChars;
    private final String userAgent;
    /** 入站按用户限流（固定窗口）。见 {@link QqInboundRateLimiter}。 */
    private final QqInboundRateLimiter inboundRateLimiter;
    /** 主动消息日额度账本；仅测试用的构造器会传 null。 */
    private final QqProactiveQuota proactiveQuota;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AgentOrchestrator orchestrator;
    private final AtomicBoolean running = new AtomicBoolean(true);
    /** Ensures only one gateway connection loop can be active at a time. */
    private final AtomicBoolean connectLoopActive = new AtomicBoolean(false);
    /** Coalesces simultaneous disconnect callbacks into one delayed reconnect. */
    private final AtomicBoolean reconnectPending = new AtomicBoolean(false);
    private final QqMessageSequence messageSequence = new QqMessageSequence();

    /** 一轮对话的被动回复额度（2026-10-26）：总额 5，始终留 1 条给最终回复 */
    private final TurnReplyBudget turnReplyBudget = new TurnReplyBudget(5);

    private volatile String accessToken;
    private volatile long tokenExpireAtMs;
    private volatile String selfOpenid; // 机器人自己的 openid（从 READY 记录，用于过滤 bot 消息回显）
    private volatile String sessionId;   // 网关会话 id（断线后 RESUME 恢复用）
    private volatile int lastSeq = 0;    // 最后收到的消息序列号（RESUME 用）
    private volatile WebSocket ws;
    private final AtomicLong textSendSuccessCount = new AtomicLong();
    private final AtomicLong textSendFailureCount = new AtomicLong();
    private final AtomicLong mediaSendSuccessCount = new AtomicLong();
    private final AtomicLong mediaSendFailureCount = new AtomicLong();
    private final AtomicLong textSendDurationMillis = new AtomicLong();
    private final AtomicLong mediaSendDurationMillis = new AtomicLong();
    private final AtomicLong apiErrorCount = new AtomicLong();
    private final AtomicLong reconnectSuccessCount = new AtomicLong();
    private final AtomicLong reconnectFailureCount = new AtomicLong();
    private final AtomicLong tokenRefreshFailureCount = new AtomicLong();
    private final AtomicLong quoteLookupSuccessCount = new AtomicLong();
    private final AtomicLong quoteLookupFailureCount = new AtomicLong();
    private final AtomicLong chunkUploadFailureCount = new AtomicLong();
    private final AtomicLong heartbeatFailureCount = new AtomicLong();
    private final AtomicLong gatewayFrameParseFailureCount = new AtomicLong();
    private final AtomicLong gatewayIdentifyFailureCount = new AtomicLong();
    private final AtomicLong gatewayResumeFailureCount = new AtomicLong();
    /** 入站被限流丢弃的消息数（含那一条礼貌提示） */
    private final AtomicLong inboundRateLimitedCount = new AtomicLong();
    /** 发送结果未知（超时/连接中断）而按"已发出"处理的次数 */
    private final AtomicLong sendResultUnknownCount = new AtomicLong();
    private final ConcurrentMap<String, AtomicLong> apiErrorsByStatus = new ConcurrentHashMap<>();
    private volatile long connectedAtMillis;
    private volatile long lastGatewayEventAtMillis;
    /** 网关在 HELLO 里给的心跳间隔，用来判断"连接还在但已经不回话了" */
    private volatile long heartbeatIntervalMillis;
    private volatile String lastApiError;
    @Value("${qq.command-panel-enabled:true}")
    private boolean commandPanelEnabled;
    @Value("${media.storage.max-file-bytes:20971520}")
    private long maxOutboundMediaBytes;
    @Value("${qq.max-message-chars:4000}")
    private int maxMessageChars;
    /** 第一段气泡最少多少字才定稿（到句末才真定，见 shouldFreezeFirstBubble） */
    @Value("${agent.reply-split.stream-freeze-min-chars:60}")
    private int streamFreezeMinChars = 60;
    /** 一轮最多几个气泡（含流式的第一条） */
    @Value("${agent.reply-split.max-bubbles:3}")
    private int splitMaxBubbles = 3;
    /** 后续气泡怎么切（和普通发送共用一套规则；测试里可以为 null） */
    private com.liche.qqagent.agent.ReplySplitter replySplitter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setReplySplitter(com.liche.qqagent.agent.ReplySplitter replySplitter) {
        this.replySplitter = replySplitter;
    }
    private final QqWebSocketClient gatewayClient;
    private final QqChunkedMediaUploader chunkedMediaUploader;
    private volatile ScheduledExecutorService heartbeatExecutor;
    private volatile ScheduledFuture<?> heartbeatTask;
    private volatile ScheduledExecutorService typingExecutor;
    /** userId -> 最近收到消息的时间戳（用于判断被动窗口） */
    /** 一次 HTTP 发送（2026-10-27 拆到 QqMessageSender） */
    /** 发送编排（2026-10-27 拆到 QqOutbound；窗口/配额/HTTP/错误分类都已各自独立） */
    /** 面板/菜单注册（2026-10-27 拆到 QqPanelSetup） */
    private QqPanelSetup panelSetup;

    private QqPanelSetup panelSetup() {
        if (panelSetup == null) {
            panelSetup = new QqPanelSetup(new QqPanelSetup.Gateway(
                    this::ensureToken,
                    () -> accessToken,
                    () -> apiBase,
                    this::buildRestClient,
                    () -> objectMapper,
                    error -> {
                        apiErrorCount.incrementAndGet();
                        recordApiError(error);
                    }), commandPanelEnabled);
        }
        return panelSetup;
    }

    private QqOutbound outbound;

    private QqOutbound outbound() {
        if (outbound == null) {
            outbound = new QqOutbound(new QqOutbound.Deps(
                    passiveWindowMillis,
                    () -> pruneEphemeralCaches(System.currentTimeMillis()),
                    this::ensureToken,
                    replyWindow::lastMessageId,
                    replyWindow::lastReceivedAt,
                    replyWindow::receivedAt,
                    (userId, text, markdown, replyToMsgId) -> postMessage(userId, text, markdown, replyToMsgId),
                    this::rememberBotMessageId,
                    this::proactiveQuotaAllows,
                    ignored -> {
                        if (proactiveQuota != null) {
                            proactiveQuota.record();
                        }
                    },
                    this::quotaSuffix,
                    error -> {
                        apiErrorCount.incrementAndGet();
                        recordApiError(error);
                    },
                    sendResultUnknownCount::incrementAndGet,
                    this::extractMessageId,
                    (userId, messageId) -> deleteMessage(null, userId, messageId)));
        }
        return outbound;
    }

    private QqMessageSender messageSender;

    private QqMessageSender messageSender() {
        if (messageSender == null) {
            messageSender = new QqMessageSender(new QqMessageSender.Gateway(
                    () -> accessToken, () -> apiBase, this::buildRestClient, () -> objectMapper,
                    messageSequence::next));
        }
        return messageSender;
    }

    /** 被动回复窗口（2026-10-27 拆到 QqReplyWindow） */
    private final QqReplyWindow replyWindow = new QqReplyWindow();
    /** userId -> 最近消息 id（被动回复用） */
    private final ConcurrentMap<String, String> lastBotMsgIds = new ConcurrentHashMap<>();
    /** 自己发出去的群消息 id（留最近 30 条）：平台回显自己的话时不当成别的机器人来触发互聊 */
    private final ConcurrentMap<String, java.util.Deque<String>> ownMessageIds = new ConcurrentHashMap<>();
    /** 群会话 → 自己的群 member_openid（从自己消息回显学习，用来识别别人 @ 自己） */
    private final ConcurrentMap<String, String> selfMemberOpenids = new ConcurrentHashMap<>();
    /** 群会话 → 已知人类成员的 member_openid（@ 排除法用：不是姐姐、不是人类，才是笨鱼） */
    private final ConcurrentMap<String, java.util.Set<String>> humanMemberOpenids = new ConcurrentHashMap<>();
    /** 群会话 → 本轮触发消息到达时间：用于"随机 3~10 秒内回复"的真人感延迟（只对第一条发出的消息生效） */
    private final ConcurrentMap<String, Long> groupTurnStartedAt = new ConcurrentHashMap<>();
    /** 群会话 → 冷却期间挂起的最新一条普通消息（间隔到了补回一轮，不吞消息） */
    /** 群会话 → 最后一条群消息（含自己发出的/回声）时间：判断"群里安静了多久"（自己开话题用） */
    private final ConcurrentMap<String, Long> lastGroupEventAt = new ConcurrentHashMap<>();
    /** 自己开话题的定时检查（每 60 秒；群里安静够久 + 你在活跃窗口 + 额度/间隔/随机都过 → 小汐先喊姐姐） */
    private volatile ScheduledExecutorService proactiveChatExecutor;
    private final ConcurrentMap<String, PendingGroupReply> pendingGroupReplies = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ScheduledFuture<?>> pendingGroupReplyTasks = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService pendingGroupReplyExecutor;
    /** 群聊挂起消息：冷却结束时用最新这条补回一轮（P1 连发补偿） */
    private record PendingGroupReply(JsonNode data, QqMessageMapper.GroupMessage message, String speaker,
                                     String content, java.util.List<String> images,
                                     QqAttachmentParser.Payload payload) {
    }
    /** 最近一个群会话：机主私聊后冒泡的兜底目标（设置里没填群白名单时用） */
    private volatile String lastGroupConversationId;
    /** conversationId + msgId -> 接收时间，用于指定消息的被动回复窗口判断。 */
    /** userId -> 输入状态续期任务 */
    private final ConcurrentMap<String, ScheduledFuture<?>> typingTasks = new ConcurrentHashMap<>();
    /** 引用消息缓存 + 回查（2026-12-15 拆到 QqQuoteCache） */
    private final QqQuoteCache quoteCache;
    /** User-scoped continuation pages for long replies; never shared between conversations. */
    private final ConcurrentMap<String, PendingPages> pendingPages = new ConcurrentHashMap<>();
    private record PendingPages(List<String> pages, long expiresAt) { }

    @Autowired
    public QqChannel(@Value("${qq.app-id}") String appId,
                     @Value("${qq.client-secret}") String clientSecret,
                     @Value("${qq.sandbox:false}") boolean sandbox,
                     @Value("${qq.group-enabled:false}") boolean groupEnabled,
                     @Value("${qq.api-connect-timeout-seconds:5}") long apiConnectTimeoutSeconds,
                     @Value("${qq.api-read-timeout-seconds:15}") long apiReadTimeoutSeconds,
                     @Value("${qq.websocket-connect-timeout-seconds:10}") long websocketConnectTimeoutSeconds,
                     @Value("${qq.passive-window-ms:3600000}") long passiveWindowMillis,
                     @Value("${qq.typing-keepalive-ms:30000}") long typingKeepaliveMillis,
                     @Value("${qq.ephemeral-cache-ttl-ms:1800000}") long ephemeralCacheTtlMillis,
                     @Value("${qq.stream-state-ttl-ms:600000}") long streamStateTtlMillis,
                     @Value("${qq.max-conversation-cache-entries:2048}") int maxConversationCacheEntries,
                     @Value("${qq.max-message-cache-entries:4096}") int maxMessageCacheEntries,
                     @Lazy AgentOrchestrator orchestrator,
                     QqRuntimeProperties runtimeProperties,
                     QqProactiveQuota proactiveQuota) {
        this(appId, clientSecret, sandbox, groupEnabled, apiConnectTimeoutSeconds, apiReadTimeoutSeconds,
                websocketConnectTimeoutSeconds, passiveWindowMillis, typingKeepaliveMillis,
                ephemeralCacheTtlMillis, streamStateTtlMillis, maxConversationCacheEntries,
                maxMessageCacheEntries, orchestrator, runtimeProperties, proactiveQuota, true);
    }

    QqChannel(String appId, String clientSecret, boolean sandbox, AgentOrchestrator orchestrator) {
        this(appId, clientSecret, sandbox, false,
                5, 15, 10, 60 * 60 * 1000L, 50_000L, 30 * 60 * 1000L,
                10 * 60 * 1000L, 2_048, 4_096, orchestrator, new QqRuntimeProperties(), null, true);
    }

    private QqChannel(String appId, String clientSecret, boolean sandbox, boolean groupEnabled,
                      long apiConnectTimeoutSeconds, long apiReadTimeoutSeconds,
                      long websocketConnectTimeoutSeconds, long passiveWindowMillis,
                      long typingKeepaliveMillis, long ephemeralCacheTtlMillis,
                      long streamStateTtlMillis, int maxConversationCacheEntries,
                      int maxMessageCacheEntries, AgentOrchestrator orchestrator,
                      QqRuntimeProperties runtimeProperties, QqProactiveQuota proactiveQuota,
                      boolean ignored) {
        this.appId = appId;
        this.clientSecret = clientSecret;
        this.apiBase = sandbox ? SANDBOX_API_BASE : API_BASE;
        this.groupEnabled = groupEnabled;
        this.apiConnectTimeoutSeconds = QqNumbers.bounded(apiConnectTimeoutSeconds, 1, 120,
                5);
        this.apiReadTimeoutSeconds = QqNumbers.bounded(apiReadTimeoutSeconds, 1, 600, 15);
        this.websocketConnectTimeoutSeconds = QqNumbers.bounded(websocketConnectTimeoutSeconds, 1, 120,
                10);
        this.passiveWindowMillis = QqNumbers.bounded(passiveWindowMillis, 1_000, 3_600_000, 60 * 60 * 1000L);
        this.typingKeepaliveMillis = QqNumbers.bounded(typingKeepaliveMillis, 1_000, 60_000, 30_000L);
        this.ephemeralCacheTtlMillis = QqNumbers.bounded(ephemeralCacheTtlMillis, 1_000, 86_400_000,
                30 * 60 * 1000L);
        this.streamStateTtlMillis = QqNumbers.bounded(streamStateTtlMillis, 1_000, 86_400_000,
                10 * 60 * 1000L);
        this.maxConversationCacheEntries = QqNumbers.bounded(maxConversationCacheEntries, 1, 100_000,
                2_048);
        this.maxMessageCacheEntries = QqNumbers.bounded(maxMessageCacheEntries, 1, 200_000,
                4_096);
        QqRuntimeProperties policies = runtimeProperties == null ? new QqRuntimeProperties() : runtimeProperties;
        this.reconnectDelayMillis = QqNumbers.bounded(policies.getReconnectDelayMs(), 250, 300_000,
                QqRuntimeProperties.DEFAULT_RECONNECT_DELAY_MS);
        this.reconnectBackoffMillis = QqNumbers.parseBackoff(policies.getReconnectBackoffMs());
        this.tokenDefaultExpireSeconds = QqNumbers.bounded(policies.getTokenDefaultExpireSeconds(), 60, 86_400,
                QqRuntimeProperties.DEFAULT_TOKEN_EXPIRE_SECONDS);
        this.tokenRefreshLeadMillis = QqNumbers.bounded(policies.getTokenRefreshLeadMs(), 0, 3_600_000,
                QqRuntimeProperties.DEFAULT_TOKEN_REFRESH_LEAD_MS);
        this.defaultHeartbeatMillis = QqNumbers.bounded(policies.getDefaultHeartbeatMs(), 1_000, 600_000,
                QqRuntimeProperties.DEFAULT_HEARTBEAT_MS);
        this.heartbeatIntervalMillis = this.defaultHeartbeatMillis;
        this.inputNotifySeconds = QqNumbers.bounded(policies.getInputNotifySeconds(), 1, 60,
                QqRuntimeProperties.DEFAULT_INPUT_NOTIFY_SECONDS);
        this.markdownMaxChars = QqNumbers.bounded(policies.getMarkdownMaxChars(), 256, 100_000,
                QqRuntimeProperties.DEFAULT_MARKDOWN_MAX_CHARS);
        this.userAgent = policies.getUserAgent() == null || policies.getUserAgent().isBlank()
                ? QqRuntimeProperties.DEFAULT_USER_AGENT : policies.getUserAgent().trim();
        this.inboundRateLimiter = new QqInboundRateLimiter(
                QqNumbers.bounded(policies.getInboundRateLimitPerMinute(), 0, 100_000,
                        QqRuntimeProperties.DEFAULT_INBOUND_RATE_LIMIT_PER_MINUTE),
                INBOUND_RATE_WINDOW_MILLIS, this.maxConversationCacheEntries);
        this.proactiveQuota = proactiveQuota;
        this.gatewayClient = new QqWebSocketClient(this.websocketConnectTimeoutSeconds, this.userAgent);
        this.chunkedMediaUploader = new QqChunkedMediaUploader(objectMapper, this.apiConnectTimeoutSeconds, error -> {
            chunkUploadFailureCount.incrementAndGet();
            apiErrorCount.incrementAndGet();
            recordApiError(error);
        });
        this.quoteCache = new QqQuoteCache(new QqQuoteCache.Gateway() {
            @Override
            public String accessToken() {
                return accessToken;
            }

            @Override
            public RestClient restClient() {
                return buildRestClient(apiBase);
            }

            @Override
            public ObjectMapper objectMapper() {
                return objectMapper;
            }

            @Override
            public void onLookupSuccess() {
                quoteLookupSuccessCount.incrementAndGet();
            }

            @Override
            public void onLookupEmpty() {
                quoteLookupFailureCount.incrementAndGet();
            }

            @Override
            public void onLookupFailure(Exception error, String userId, String messageId) {
                quoteLookupFailureCount.incrementAndGet();
                apiErrorCount.incrementAndGet();
                recordApiError(error);
                log.info("[qq] quote lookup unavailable user={} msg={}: {}", userId, messageId,
                        error.getMessage());
            }
        }, this.ephemeralCacheTtlMillis, this.maxMessageCacheEntries);
        this.orchestrator = orchestrator;
    }

    @Override
    public String channel() { return "qq"; }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        startConnectLoop("qq-connect");
        startProactiveChatLoop();
    }

    private void startConnectLoop(String threadName) {
        if (!running.get() || !connectLoopActive.compareAndSet(false, true)) {
            return;
        }
        new Thread(() -> {
            try {
                connectLoop();
            } finally {
                connectLoopActive.set(false);
            }
        }, threadName).start();
    }

    private void connectLoop() {
        int attempt = 0;
        while (running.get()) {
            try {
                ensureToken();
                String wsUrl = fetchGatewayUrl();
                log.info("QQ bot connecting: {}", wsUrl);
                connectWebSocket(wsUrl);
                reconnectSuccessCount.incrementAndGet();
                attempt = 0;
                return;
            } catch (Exception e) {
                reconnectFailureCount.incrementAndGet();
                log.warn("QQ bot connect failed: {}", e.getMessage());
                long delay = reconnectBackoffMillis[Math.min(attempt, reconnectBackoffMillis.length - 1)];
                attempt++;
                try { Thread.sleep(delay); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    private void connectWebSocket(String wsUrl) throws Exception {
        this.ws = gatewayClient.connect(wsUrl, accessToken, new QqWebSocketListener());
        log.info("QQ bot WebSocket connected");
    }

    /** 连续多少个心跳周期收不到**任何**帧（含心跳 ACK）就判定为半开连接 */
    private static final long SILENT_INTERVALS = 3;

    /** 入站限流的窗口长度（固定窗口） */
    private static final long INBOUND_RATE_WINDOW_MILLIS = 60_000L;

    /** 入站被限流时的礼貌提示；同一个限流窗口内只发这一条 */
    private static final String INBOUND_RATE_LIMIT_NOTICE =
            "你发得有点快，我先一条条处理，过一会儿再发给我吧。";

    /**
     * 连接引用还在、心跳也发得出去，但已经很久没收到任何帧 —— 半开连接 / NAT 静默丢包的判据。
     *
     * <p>只看 {@code ws != null} 会"假在线"：socket 没关、写心跳也不报错，可对端早就不回话了
     * （心跳 ACK 也算帧，会刷新时间戳）。这种情况 OkHttp 的 {@code onFailure}/{@code onClosed}
     * **都不会回调**，所以既没人重连、也没人告警。
     */
    private boolean gatewayWentSilent() {
        if (ws == null || !running.get()) {
            return false;   // 压根没连接：交给 connectLoop 的退避重试
        }
        long last = lastGatewayEventAtMillis;
        if (last == 0) {
            return false;   // 刚连上、还没收到第一帧
        }
        return System.currentTimeMillis() - last >= Math.max(1, heartbeatIntervalMillis) * SILENT_INTERVALS;
    }

    public boolean isGatewayConnected() {
        if (ws == null || !running.get()) {
            return false;
        }
        return !gatewayWentSilent();
    }

    public Map<String, Object> healthSnapshot() {
        Map<String, Object> metrics = new java.util.LinkedHashMap<>();
        metrics.put("connected", isGatewayConnected());
        metrics.put("textSendSuccess", textSendSuccessCount.get());
        metrics.put("textSendFailure", textSendFailureCount.get());
        metrics.put("mediaSendSuccess", mediaSendSuccessCount.get());
        metrics.put("mediaSendFailure", mediaSendFailureCount.get());
        metrics.put("apiErrors", apiErrorCount.get());
        metrics.put("reconnectSuccess", reconnectSuccessCount.get());
        metrics.put("reconnectFailure", reconnectFailureCount.get());
        metrics.put("tokenRefreshFailure", tokenRefreshFailureCount.get());
        metrics.put("quoteLookupSuccess", quoteLookupSuccessCount.get());
        metrics.put("quoteLookupFailure", quoteLookupFailureCount.get());
        metrics.put("chunkUploadFailure", chunkUploadFailureCount.get());
        metrics.put("heartbeatFailure", heartbeatFailureCount.get());
        metrics.put("gatewayFrameParseFailure", gatewayFrameParseFailureCount.get());
        metrics.put("gatewayIdentifyFailure", gatewayIdentifyFailureCount.get());
        metrics.put("gatewayResumeFailure", gatewayResumeFailureCount.get());
        metrics.put("inboundRateLimited", inboundRateLimitedCount.get());
        metrics.put("inboundRateLimitPerMinute", inboundRateLimiter.limitPerWindow());
        metrics.put("sendResultUnknown", sendResultUnknownCount.get());
        metrics.put("proactiveToday", proactiveQuota == null ? -1L : proactiveQuota.used());
        metrics.put("proactiveDailyLimit", proactiveQuota == null ? 0 : proactiveQuota.limit());
        metrics.put("apiErrorsByStatus", apiErrorsByStatus.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> e.getValue().get())));
        metrics.put("connectedAt", connectedAtMillis == 0 ? "" : java.time.Instant.ofEpochMilli(connectedAtMillis).toString());
        metrics.put("lastGatewayEventAt", lastGatewayEventAtMillis == 0 ? "" : java.time.Instant.ofEpochMilli(lastGatewayEventAtMillis).toString());
        metrics.put("lastApiError", lastApiError == null ? "" : lastApiError);
        metrics.put("textSendAverageMs", averageMillis(textSendDurationMillis, textSendSuccessCount.get() + textSendFailureCount.get()));
        metrics.put("mediaSendAverageMs", averageMillis(mediaSendDurationMillis, mediaSendSuccessCount.get() + mediaSendFailureCount.get()));
        return Map.copyOf(metrics);
    }

    private long averageMillis(AtomicLong total, long count) {
        return count == 0 ? 0 : total.get() / count;
    }

    private void recordApiError(Throwable error) {
        String status = "exception";
        if (error instanceof RestClientResponseException response) {
            status = String.valueOf(response.getStatusCode().value());
            // 401/403 说明本地这个 token 已经不认了（典型场景：本机 JAR 与容器双开抢网关，
            // 另一个实例拿到新 token 把旧的顶掉）。原来的 ensureToken 只看时间有没有到期，
            // 于是两次尝试都用同一个坏 token，一路失败到两小时后自然过期为止。
            int code = response.getStatusCode().value();
            if (code == 401 || code == 403) {
                invalidateToken("服务端拒绝（" + code + "）");
            }
        }
        apiErrorsByStatus.computeIfAbsent(status, ignored -> new AtomicLong()).incrementAndGet();
        String message = error == null ? "unknown" : error.getClass().getSimpleName();
        lastApiError = message.length() > 120 ? message.substring(0, 120) : message;
    }

    /** 作废本地缓存的 access_token，让下一次 ensureToken() 重新去换一个 */
    private void invalidateToken(String reason) {
        if (accessToken != null) {
            log.warn("QQ access_token 已作废（{}），下次请求会重新获取", reason);
        }
        accessToken = null;
        tokenExpireAtMs = 0;
    }

    private void reconnect() {
        if (!running.get() || !reconnectPending.compareAndSet(false, true)) return;
        stopHeartbeat();
        new Thread(() -> {
            try {
                Thread.sleep(reconnectDelayMillis);
                reconnectPending.set(false);
                startConnectLoop("qq-reconnect");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                reconnectPending.set(false);
            }
        }, "qq-reconnect-delay").start();
    }

    public void requestReconnect() { reconnect(); }

    public void cleanupCaches() { pruneEphemeralCaches(System.currentTimeMillis()); }

    private synchronized void ensureToken() {
        if (accessToken != null && System.currentTimeMillis() < tokenExpireAtMs - tokenRefreshLeadMillis) return;
        try {
            RestClient client = buildRestClient(TOKEN_URL);
            ObjectNode body = objectMapper.createObjectNode();
            body.put("appId", appId);
            body.put("clientSecret", clientSecret);
            String resp = client.post().uri("").contentType(MediaType.APPLICATION_JSON)
                    .body(body.toString()).retrieve().body(String.class);
            JsonNode node = objectMapper.readTree(resp);
            accessToken = node.path("access_token").asText("");
            int expiresIn = node.path("expires_in").asInt(tokenDefaultExpireSeconds);
            tokenExpireAtMs = System.currentTimeMillis() + expiresIn * 1000L;
            log.info("QQ access_token ok, expires {}s", expiresIn);
        } catch (Exception e) {
            tokenRefreshFailureCount.incrementAndGet();
            apiErrorCount.incrementAndGet();
            recordApiError(e);
            throw new RuntimeException("QQ access_token failed: " + e.getMessage(), e);
        }
    }

    private String fetchGatewayUrl() {
        try {
            RestClient client = buildRestClient(apiBase);
            String resp = client.get().uri("/gateway")
                    .header("Authorization", "QQBot " + accessToken)
                    .retrieve().body(String.class);
            JsonNode node = objectMapper.readTree(resp);
            return node.path("url").asText("");
        } catch (Exception e) {
            apiErrorCount.incrementAndGet();
            recordApiError(e);
            throw new RuntimeException("QQ gateway 解析失败", e);
        }
    }

    private RestClient buildRestClient(String baseUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(apiConnectTimeoutSeconds));
        factory.setReadTimeout(Duration.ofSeconds(apiReadTimeoutSeconds));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    private class QqWebSocketListener extends WebSocketListener {
        @Override
        public void onOpen(WebSocket webSocket, Response response) {
            closeResponse(response);
            connectedAtMillis = System.currentTimeMillis();
            lastGatewayEventAtMillis = connectedAtMillis;
            log.info("QQ WebSocket onOpen");
        }

        @Override
        public void onMessage(WebSocket webSocket, String text) {
            lastGatewayEventAtMillis = System.currentTimeMillis();
            handleFrame(text, webSocket);
        }

        @Override
        public void onClosed(WebSocket webSocket, int code, String reason) {
            lastGatewayEventAtMillis = System.currentTimeMillis();
            if (QqChannel.this.ws == webSocket) QqChannel.this.ws = null;
            log.warn("QQ WebSocket closed: code={} reason={}", code, reason);
            if (code == 1000 && ("client shutdown".equalsIgnoreCase(reason)
                    || "shutdown".equalsIgnoreCase(reason))) {
                return;
            }
            if (code == 4004) {
                log.error("QQ 鉴权失败：请检查 QQ 开放平台 IP 白名单（当前出口 IP）与 AppID/AppSecret");
                running.set(false);
                return;
            }
            reconnect();
        }

        @Override
        public void onFailure(WebSocket webSocket, Throwable t, Response response) {
            lastGatewayEventAtMillis = System.currentTimeMillis();
            apiErrorCount.incrementAndGet();
            recordApiError(t);
            if (QqChannel.this.ws == webSocket) QqChannel.this.ws = null;
            closeResponse(response);
            log.warn("QQ WebSocket failure: {}", t.getMessage());
            reconnect();
        }
    }

    private void closeResponse(Response response) {
        if (response != null) {
            try {
                response.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void closeWebSocketClient() {
        gatewayClient.close();
    }

    private void sendIdentify(WebSocket webSocket) {
        try {
            ObjectNode identify = objectMapper.createObjectNode();
            identify.put("op", 2);
            ObjectNode d = identify.putObject("d");
            d.put("token", "QQBot " + accessToken);
            d.put("intents", INTENT_FULL);
            var shard = d.putArray("shard");
            shard.add(0); shard.add(1);
            webSocket.send(identify.toString());
            log.info("QQ Identify sent (FULL_INTENTS)");
        } catch (Exception e) {
            gatewayIdentifyFailureCount.incrementAndGet();
            recordApiError(e);
            log.warn("QQ Identify failed: {}", e.getMessage());
        }
    }

    /** RESUME 恢复会话：断线重连后用 session_id + lastSeq 恢复，避免消息路由切换延迟 */
    private void sendResume(WebSocket webSocket) {
        try {
            ObjectNode resume = objectMapper.createObjectNode();
            resume.put("op", 6);
            ObjectNode d = resume.putObject("d");
            d.put("token", "QQBot " + accessToken);
            d.put("session_id", sessionId);
            d.put("seq", lastSeq);
            webSocket.send(resume.toString());
            log.info("QQ RESUME sent session={} seq={}", sessionId, lastSeq);
        } catch (Exception e) {
            gatewayResumeFailureCount.incrementAndGet();
            recordApiError(e);
            log.warn("QQ RESUME failed: {}", e.getMessage());
        }
    }

    private void handleFrame(String text, WebSocket webSocket) {
        try {
            JsonNode node = objectMapper.readTree(text);
            int op = node.path("op").asInt(-1);
            switch (op) {
                case 10 -> handleHello(node, webSocket);
                case 7, 9 -> handleReconnectOperation(op, node);
                case 0 -> handleDispatch(node);
                default -> { }
            }
        } catch (Exception e) {
            gatewayFrameParseFailureCount.incrementAndGet();
            log.warn("QQ frame parse failed", e);
        }
    }

    // Handles the gateway HELLO frame and starts the heartbeat.
    private void handleHello(JsonNode node, WebSocket webSocket) {
        if (sessionId != null && lastSeq > 0) sendResume(webSocket); else sendIdentify(webSocket);
        int interval = node.path("d").path("heartbeat_interval").asInt(defaultHeartbeatMillis);
        this.heartbeatIntervalMillis = interval;
        startHeartbeat(interval);
    }

    // Handles gateway reconnect and invalid-session operations.
    private void handleReconnectOperation(int op, JsonNode node) {
        if (op == 9 && !node.path("d").asBoolean(false)) { sessionId = null; lastSeq = 0; }
        log.info("QQ gateway {} , reconnecting", op == 7 ? "RECONNECT requested" : "INVALID_SESSION");
        reconnect();
    }

    // Routes dispatch events to channel-specific inbound message handlers.
    private void handleDispatch(JsonNode node) {
        int sequence = node.path("s").asInt(0);
        if (sequence > 0) lastSeq = sequence;
        String event = node.path("t").asText("");
        if ("READY".equals(event)) {
            selfOpenid = node.path("d").path("user").path("id").asText("");
            sessionId = node.path("d").path("session_id").asText("");
            log.info("QQ gateway READY: session established, botId={}", selfOpenid);
            configureC2cCommandPanel();
            configureC2cCustomMenu();
        } else if ("C2C_MESSAGE_CREATE".equals(event)) {
            handleC2cMessage(node.path("d"));
        } else if ("INTERACTION_CREATE".equals(event)) {
            handleInteraction(node.path("d"));
        } else if (("GROUP_AT_MESSAGE_CREATE".equals(event) || "GROUP_MESSAGE_CREATE".equals(event))
                && groupEnabled) {
            // 2026-12-15：QQ 群开了「全量消息模式」后，所有群消息都走 GROUP_MESSAGE_CREATE（不限于 @ 机器人）。
            // 参考 @tencent-connect/dsh-qqbot：所有群消息先进历史缓冲（被 @ 时当背景），再由门控决定回不回。
            handleGroupEvent("GROUP_AT_MESSAGE_CREATE".equals(event), node.path("d"));
        } else if (!event.isBlank()) {
            log.info("QQ event: t={}", event);
        }
    }

    /** 把 QQ 内联的表情/emoji 标签转成可读文本（表情语义见 {@link QqInlineTags}） */
    static String cleanInlineTags(String text) {
        return QqInlineTags.clean(text);
    }

    private void configureC2cCommandPanel() {
        panelSetup().setupPanel();
    }

    private void configureC2cCustomMenu() {
        panelSetup().setupMenu();
    }

    // Converts a direct-message gateway event into an isolated inbound message.
    private void handleC2cMessage(JsonNode data) {
        QqMessageMapper.DirectMessage message = QqMessageMapper.direct(data, selfOpenid);
        String openid = message.openid();
        String msgId = message.messageId();
        if (message.bot()) { log.info("[qq] ignore bot-self msg -> {}", openid); return; }
        if (openid.isBlank()) return;
        if (!c2cAllowed(openid)) {
            log.debug("[qq] c2c ignored (not in allowlist) user={}", openid);
            return;
        }
        QqAttachmentParser.Payload payload = message.attachments();
        // 结构化卡片（message_type=3）：平台渲染进 content 的文本里**没有跳转链接**，
        // 而 ark_data.fields.jump_url 里通常有——转发的 B站/小程序分享全靠它才谈得上"看内容"（2026-10-10 加）
        QqArkCard card = QqArkCard.fromEvent(data);
        // 2026-10-27：QQ 的表情是内联标签（<faceType=1,faceId="5",ext="...">），原样进上下文
        // 模型只会看到一串乱码（实测它回了一句"这串乱码你自己刷得挺开心啊"）。这里统一转成 [表情]。
        // 2026-11-01：卡片改写成一句人话（原来平台那串 [卡片消息]…source_logo:… 模型读不懂，会接着上一轮话题编）
        String content = cleanInlineTags(card.isEmpty() ? message.content() : card.normalize(message.content()));
        // 2026-12-15 入站语音：有平台转写就拼进内容；没转写就明确说听不到（不再当文档附件去失败）
        content = (content + payload.voiceSection()).strip();
        java.util.List<String> images = card.withPreview(payload.images());
        if (!card.isEmpty()) {
            // 只记类型与字段名，不记正文：既要能判断"有没有 jump_url"，又不要把用户转发的内容写进日志
            log.info("[qq] ark card user={} msg={} type={} name={} fields={}", openid, msgId,
                    card.arkType(), card.arkName(), card.fieldNames());
        }
        if (payload.empty() && images.isEmpty() && content.isBlank()) {
            log.info("[qq] recv (empty, no attachments) -> {}", openid);
            return;
        }
        if (!allowInbound(openid, msgId)) return;
        // 私聊 = 你在线：刷新活跃时间（私聊后的群冒泡、机器人互聊窗口、自己开话题都认这次私聊）
        if (groupChatGovernor != null) {
            String groupConv = targetGroupConversation();
            if (groupConv != null && !groupConv.isBlank()) {
                groupChatGovernor.recordHumanMessage(groupConv);
            }
        }
        // 先记住被动窗口再处理「继续」：分页回复同样是对这条 msg_id 的被动回复，
        // 原来放在后面会让每一页都走主动消息（白耗主动配额，配额用光后分页直接发不出去）
        rememberReplyWindow(openid, msgId);
        if (choicePrompts != null) {
            choicePrompts.cancel(openid);
        }
        if (handleContinuationRequest(openid, content, data.path("id").asText(""))) return;
        pendingPages.remove(openid);
        startTyping(openid);
        quoteCache.remember(openid, msgId, content, images, payload.attachments());
        log.info("[qq] inbound metadata user={} msg={} fields={}", openid, msgId, fieldNames(data));
        log.info("[qq] inbound element schema user={} msg={} schema={}", openid, msgId,
                describeJsonShape(data.path("msg_elements"), 0));
        QqQuoteMessage quote = quoteCache.resolve(openid, data);
        InboundMessage inbound = payload.empty() && images.isEmpty() && QqQuoteCache.isEmpty(quote)
                ? InboundMessage.text(msgId, openid, content, "qq", "qq", message.platformTime())
                : InboundMessage.textWithQuote(msgId, openid, content, "qq", "qq", message.platformTime(),
                images, payload.attachments(),
                quote.content(), quote.imageUrls(), quote.attachments());
        // 平台发送时间 vs 到达时间：三张图一起发时，这两者的差能看出"上传慢"到底慢多少（2026-10-21）
        log.info("[qq] inbound timing user={} msg={} platformTs={} arrivedAt={} lagMs={}", openid, msgId,
                message.platformTime(), System.currentTimeMillis(),
                message.platformTime() > 0 ? System.currentTimeMillis() - message.platformTime() : -1);
        log.info("[qq] recv(image x{}, file x{}[{}], quote={} chars/{} images) -> {}", images.size(),
                payload.attachments().size(), attachmentTypes(payload.attachments()),
                quote.content().length(), quote.imageUrls().size(), openid);
        orchestrator.onInbound(inbound);
    }

    /**
     * 入站按用户限流：一个限流窗口内超过 {@code qq.inbound-rate-limit-per-minute} 条就
     * **先礼貌回一条、再静默丢弃**其余（提示只发一次，否则提示本身成了刷屏）。
     *
     * <p>限流提示走 {@link #sendPassive}，算被动回复、不占主动配额。
     * 返回 false 表示这条消息不进入 Agent。
     */
    private boolean allowInbound(String userId, String msgId) {
        if (!inboundRateLimiter.enabled()) {
            return true;
        }
        QqInboundRateLimiter.Decision decision = inboundRateLimiter.tryAcquire(userId, System.currentTimeMillis());
        if (decision == QqInboundRateLimiter.Decision.ALLOW) {
            return true;
        }
        inboundRateLimitedCount.incrementAndGet();
        if (decision == QqInboundRateLimiter.Decision.NOTIFY) {
            log.warn("[qq] 入站限流：user={} 一分钟内超过 {} 条，只回一条提示并忽略其余消息",
                    userId, inboundRateLimiter.limitPerWindow());
            rememberReplyWindow(userId, msgId);
            sendPassive(userId, msgId, INBOUND_RATE_LIMIT_NOTICE, false);
        } else {
            log.info("[qq] 入站限流：忽略消息 user={} msg={}", userId, msgId);
        }
        return false;
    }

    private boolean handleContinuationRequest(String userId, String content, String replyToMsgId) {
        if (!isContinuationCommand(content)) return false;
        PendingPages pending = pendingPages.get(userId);
        if (pending == null || pending.expiresAt() <= System.currentTimeMillis() || pending.pages().isEmpty()) {
            if (pending != null) pendingPages.remove(userId, pending);
            return false;
        }
        String page = pending.pages().getFirst();
        List<String> remaining = pending.pages().subList(1, pending.pages().size());
        boolean sent = sendPassive(userId, replyToMsgId, page, looksLikeMarkdown(page));
        if (sent) {
            if (remaining.isEmpty()) pendingPages.remove(userId, pending);
            else pendingPages.put(userId, new PendingPages(List.copyOf(remaining), pending.expiresAt()));
        }
        return sent;
    }

    private boolean isContinuationCommand(String content) {
        if (content == null) return false;
        String value = content.trim().toLowerCase(java.util.Locale.ROOT);
        return value.equals("继续") || value.equals("下一页") || value.equals("继续查看")
                || value.equals("/next") || value.equals("/more");
    }

    /**
     * 群消息入口（2026-12-15，参考 {@code @tencent-connect/dsh-qqbot} 的 history-buffer + mention-gate）。
     *
     * <p>每条群消息先记进历史缓冲；再决定要不要接：
     * ① {@code GROUP_AT_MESSAGE_CREATE}——平台只在 @ 机器人时推这个事件，权威信号；
     * ② 全量模式里 @ 了自己（{@code is_you}、appId 标记；QQ 群里的 @ 标记用的是 appId）；
     * ③ 配了 {@code qq.group-require-mention=false} 时，任何人类消息都接。
     * 另一个 bot 的消息只记背景、不触发回复——否则两个 bot 会互相刷屏。
     */
    private void handleGroupEvent(boolean atEvent, JsonNode data) {
        QqMessageMapper.GroupMessage message = QqMessageMapper.group(data, selfOpenid, appId);
        if (message.groupOpenid().isBlank() || message.memberOpenid().isBlank()) {
            return;
        }
        if (!groupAllowed(message.groupOpenid())) {
            log.debug("[qq] group ignored (not in allowlist) group={}", message.groupOpenid());
            return;
        }
        String conversationId = QqMessages.groupConversationId(message.groupOpenid());
        lastGroupEventAt.put(conversationId, System.currentTimeMillis());
        if (message.bot()) {
            if (isOwnMessage(conversationId, message.messageId())) {
                // 平台回显自己发出去的消息：顺手记住自己的群 member_openid，然后忽略（别自聊）
                if (!message.memberOpenid().isBlank()) {
                    selfMemberOpenids.put(conversationId, message.memberOpenid());
                }
                log.debug("[qq] ignore own group echo group={} msg={}", message.groupOpenid(), message.messageId());
                return;
            }
        } else {
            if (!message.memberOpenid().isBlank()) {
                humanMemberOpenids.computeIfAbsent(conversationId,
                        key -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(message.memberOpenid());
            }
            if (groupChatGovernor != null) {
                groupChatGovernor.recordHumanMessage(conversationId);
            }
        }
        String speaker = groupSpeakerLabel(message);
        QqAttachmentParser.Payload payload = message.attachments();
        // 2026-12-15 群聊补齐：和私聊一样处理结构化卡片（转发 B站/小程序）、表情语义、语音转写
        QqArkCard card = QqArkCard.fromEvent(data);
        String content = cleanInlineTags(card.isEmpty() ? message.content() : card.normalize(message.content()));
        content = (content + payload.voiceSection()).strip();
        java.util.List<String> images = card.withPreview(payload.images());
        if (!card.isEmpty()) {
            log.info("[qq] ark card group={} msg={} type={} name={} fields={}", message.groupOpenid(),
                    message.messageId(), card.arkType(), card.arkName(), card.fieldNames());
        }
        if (groupHistoryStore != null && !content.isBlank()) {
            groupHistoryStore.record(conversationId, message.messageId(), speaker, content, message.bot());
        }
        learnSelfMemberFromMentions(data, conversationId);
        // 名字命中（含同音/错字/妹妹等；只代表"可能提到了我"，是否真叫由 LLM 判断）
        boolean namedSelf = GroupNames.xiaoxiNamed(content);
        boolean mentioned = atEvent || mentionsSelf(data, conversationId)
                || (message.bot() && namedSelf);
        boolean requireMention = agentSettingsService != null
                ? agentSettingsService.groupRequireMention() : groupRequireMention;
        boolean addressed;
        if (message.bot()) {
            // 另一个机器人（姐姐）：受互聊闸门约束（在线窗口/冷却/本小时自主额度/随机概率）
            if (groupChatGovernor == null) {
                addressed = false;
            } else {
                com.liche.qqagent.agent.GroupChatGovernor.Decision decision =
                        groupChatGovernor.tryAcquireBotReply(conversationId, mentioned);
                addressed = decision.allowed();
                log.info("[qq] group bot msg group={} member={} mentioned={} allowed={} reason={} content={}",
                        message.groupOpenid(), message.memberOpenid(), mentioned, addressed,
                        decision.reason(), clipForLog(content, 60));
            }
        } else {
            if (!data.path("mentions").isEmpty()) {
                log.info("[qq] group human mention group={} member={} mentioned={} mentions={} content={}",
                        message.groupOpenid(), message.memberOpenid(), mentioned,
                        data.path("mentions").toString(), clipForLog(content, 80));
            }
            boolean mentionsSomeoneElse = hasOtherMention(data, conversationId);
            if (mentionsSomeoneElse && !mentioned && !namedSelf) {
                // 机主明确 @ 了别的成员且没叫小汐：不抢答（让被 @ 的人回）
                addressed = false;
                log.info("[qq] group human msg @someone else -> 小汐不抢答 group={} content={}",
                        message.groupOpenid(), clipForLog(content, 60));
            } else if (!mentioned && !namedSelf && requireMention) {
                addressed = false;
            } else if (groupChatGovernor != null) {
                boolean direct = mentioned || namedSelf;
                if (!direct) {
                    // P1 连发补偿：冷却期间不吞消息——挂起最新这条，间隔到了再补回一轮
                    long waitMs = groupChatGovernor.humanCooldownRemainingMillis(conversationId);
                    if (waitMs > 0) {
                        enqueuePendingGroupReply(conversationId, waitMs, data, message, speaker, content, images, payload);
                        log.info("[qq] group human msg deferred group={} waitMs={} content={}",
                                message.groupOpenid(), waitMs, clipForLog(content, 60));
                        return;
                    }
                    // P0 保底：小汐对普通消息一律要回（不随机不回）；延迟/间隔由延迟与挂起负责
                    com.liche.qqagent.agent.GroupChatGovernor.Decision decision =
                            groupChatGovernor.tryAcquireHumanReply(conversationId, false);
                    addressed = decision.allowed();
                    if (!addressed) {
                        log.info("[qq] group human msg skipped group={} reason={} content={}",
                                message.groupOpenid(), decision.reason(), clipForLog(content, 60));
                        return;
                    }
                } else {
                    clearPendingGroupReply(conversationId);
                    com.liche.qqagent.agent.GroupChatGovernor.Decision decision =
                            groupChatGovernor.tryAcquireHumanReply(conversationId, true);
                    addressed = decision.allowed();
                }
            } else {
                addressed = true;
            }
        }
        if (!addressed) {
            log.debug("[qq] group message ignored (not addressed) group={} bot={}",
                    message.groupOpenid(), message.bot());
            return;
        }
        if (!message.bot()) {
            clearPendingGroupReply(conversationId);
        }
        handleGroupMessage(data, message, speaker, content, images, payload);
    }

    private static String groupSpeakerLabel(QqMessageMapper.GroupMessage message) {
        String name = message.senderName() == null ? "" : message.senderName().trim();
        return name.isEmpty() ? message.memberOpenid() : name;
    }

    // Converts a group mention event while keeping the group conversation scope.
    private void handleGroupMessage(JsonNode data, QqMessageMapper.GroupMessage message, String speaker,
                                    String content, java.util.List<String> images,
                                    QqAttachmentParser.Payload payload) {
        String groupOpenid = message.groupOpenid();
        String memberOpenid = message.memberOpenid();
        String msgId = message.messageId();
        if (payload.empty() && images.isEmpty() && content.isBlank()) {
            log.info("[qq] recv group (empty, no attachments) -> {}", groupOpenid);
            return;
        }
        String conversationId = QqMessages.groupConversationId(groupOpenid);
        if (!allowInbound(conversationId, msgId)) {
            return;
        }
        rememberReplyWindow(conversationId, msgId);
        if (handleContinuationRequest(conversationId, content, msgId)) {
            return;
        }
        pendingPages.remove(conversationId);
        if (choicePrompts != null) {
            choicePrompts.cancel(conversationId);
        }
        // 2026-12-15 群聊补齐：引用消息和私聊同一条链路（缓存 + 回查按群路径）
        quoteCache.remember(conversationId, msgId, content, images, payload.attachments());
        QqQuoteMessage quote = quoteCache.resolve(conversationId, data);
        String memberContent = "【群成员 " + speaker + "】" + (content.isBlank() ? "[图片]" : content);
        InboundMessage inbound = payload.empty() && images.isEmpty() && QqQuoteCache.isEmpty(quote)
                ? InboundMessage.text(msgId, conversationId, memberContent, "qq", "qq", message.platformTime())
                : InboundMessage.textWithQuote(msgId, conversationId, memberContent, "qq", "qq",
                message.platformTime(), images, payload.attachments(),
                quote.content(), quote.imageUrls(), quote.attachments());
        log.info("[qq] recv group={} member={} ({} chars, image x{}, file x{}, voice x{}, quote={} chars)",
                groupOpenid, memberOpenid, content.length(), images.size(), payload.attachments().size(),
                payload.voiceCount(), quote.content().length());
        lastGroupConversationId = conversationId;
        groupTurnStartedAt.put(conversationId, System.currentTimeMillis());
        orchestrator.onInbound(inbound);
    }

    /** 私聊白名单（2026-12-15）：空 = 不限制；设置后台/环境变量可配 */
    private boolean c2cAllowed(String openid) {
        if (agentSettingsService == null) {
            return true;
        }
        java.util.Set<String> allowed = agentSettingsService.allowedC2cOpenids();
        return allowed.isEmpty() || allowed.contains(openid);
    }

    /** 群白名单（2026-12-15）：空 = 不限制；名单可写 group_openid 或 qq-group: 前缀形式 */
    private boolean groupAllowed(String groupOpenid) {
        if (agentSettingsService == null) {
            return true;
        }
        java.util.Set<String> allowed = agentSettingsService.allowedGroupOpenids();
        return allowed.isEmpty() || allowed.contains(groupOpenid)
                || allowed.contains(QqMessages.groupConversationId(groupOpenid));
    }

    /**
     * 按钮点击回调（2026-12-15）：INTERACTION_CREATE（type=11 内联键盘）。
     *
     * <p>解码 button_data（{@code {"t":"choice","q":"<问题id>","i":<下标>}}），校验是当前会话未过期的题，
     * ack 之后把「点了哪个选项」当成一条新的用户消息交给 Agent 继续；后续回复用 event_id 走被动回复。
     */
    private void handleInteraction(JsonNode data) {
        String interactionId = data.path("id").asText("");
        if (interactionId.isBlank()) {
            return;
        }
        String groupOpenid = data.path("group_openid").asText("");
        String userOpenid = data.path("user_openid").asText("");
        if (userOpenid.isBlank()) {
            userOpenid = data.path("data").path("resolved").path("user_openid").asText("");
        }
        boolean group = !groupOpenid.isBlank();
        String conversationId = group ? QqMessages.groupConversationId(groupOpenid) : userOpenid;
        String memberOpenid = group ? data.path("group_member_openid").asText("") : userOpenid;
        String buttonData = data.path("data").path("resolved").path("button_data").asText("");
        boolean handled = false;
        boolean acknowledged = false;
        if (!conversationId.isBlank() && !buttonData.isBlank() && choicePrompts != null) {
            try {
                QqChoices.ChoiceClick click = QqChoices.decodeButtonData(objectMapper, buttonData);
                if (click != null) {
                    ChoicePromptService.Choice choice =
                            choicePrompts.claim(conversationId, click.questionId(), click.optionIndex());
                    if (choice != null) {
                        handled = true;
                        // 平台要求 3 秒内 ack；先 ack（内存校验完立刻应答），再交给 Agent（入队/DB 可能更慢）
                        ackInteraction(interactionId, 0);
                        acknowledged = true;
                        String label = group && !memberOpenid.isBlank() ? memberOpenid : "他";
                        String content = group
                                ? "【群成员 " + label + "】" + choice.label()
                                : choice.label();
                        // 合成 msgId 带 event: 前缀：后面这一轮的回复会带 event_id 走被动回复
                        InboundMessage inbound = InboundMessage.text("event:" + interactionId, conversationId,
                                content, "qq", "qq", System.currentTimeMillis());
                        log.info("[qq] interaction choice group={} label={}", groupOpenid, choice.label());
                        orchestrator.onInbound(inbound);
                    }
                }
            } catch (RuntimeException exception) {
                log.warn("[qq] interaction decode failed id={}: {}", interactionId, exception.getMessage());
            }
        }
        if (!acknowledged) {
            ackInteraction(interactionId, handled ? 0 : 3);
        }
        log.info("[qq] interaction id={} type={} handled={} user={} group={}", interactionId,
                data.path("type").asInt(0), handled, userOpenid, groupOpenid);
    }

    /** 应答按钮交互（不 ack 平台会重推/报错）；老域名与 /v2 前缀各试一次，失败只记日志 */
    private void ackInteraction(String interactionId, int code) {
        try {
            ensureToken();
            ObjectNode body = objectMapper.createObjectNode();
            body.put("code", code);
            String[] paths = {"/interactions/{id}", "/v2/interactions/{id}"};
            Exception last = null;
            for (String path : paths) {
                try {
                    buildRestClient(apiBase).put().uri(path, interactionId)
                            .header("Authorization", "QQBot " + accessToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(body.toString())
                            .retrieve().toBodilessEntity();
                    return;
                } catch (Exception exception) {
                    last = exception;
                }
            }
            log.warn("[qq] interaction ack failed id={}: {}", interactionId,
                    last == null ? "" : last.getMessage());
        } catch (Exception exception) {
            log.warn("[qq] interaction ack failed id={}: {}", interactionId, exception.getMessage());
        }
    }

    /** 发带按钮的选择题（2026-12-15）：先登记待答题，再发消息；按钮消息失败就退回纯文字提问 */
    @Override
    public boolean sendChoicePrompt(String botId, String userId, String replyToMsgId, String text,
                                    java.util.List<String> options) {
        if (userId == null || userId.isBlank() || text == null || text.isBlank()
                || options == null || options.isEmpty() || choicePrompts == null) {
            return false;
        }
        String questionId = choicePrompts.register(userId, text, options);
        String messageText = QqChoices.formatQuestion(text, options);
        ObjectNode keyboard = QqChoices.keyboard(objectMapper, questionId, options);
        if (postChoiceMessage(userId, replyToMsgId, messageText, keyboard)) {
            log.info("[qq] choice prompt sent user={} qid={} options={}", userId, questionId, options.size());
            return true;
        }
        log.warn("[qq] choice keyboard send failed, fallback to plain text user={}", userId);
        choicePrompts.remove(questionId);
        return sendTextReplyResultFrom(botId, userId, replyToMsgId, messageText);
    }

    private boolean postChoiceMessage(String conversationId, String replyToMsgId, String text, ObjectNode keyboard) {
        try {
            ensureToken();
            ObjectNode body = objectMapper.createObjectNode();
            // 2026-12-15：QQ 只有 markdown 消息能挂消息按钮（官方限制；content 与 markdown 互斥）
            body.putObject("markdown").put("content", text);
            body.put("msg_type", 2);
            body.set("keyboard", keyboard);
            if (replyToMsgId != null && !replyToMsgId.isBlank()) {
                if (replyToMsgId.startsWith("event:")) {
                    body.put("event_id", replyToMsgId.substring("event:".length()));
                } else {
                    body.put("msg_id", replyToMsgId);
                }
                body.put("msg_seq", messageSequence.next());
            }
            buildRestClient(apiBase).post()
                    .uri(QqMessageSender.path(conversationId), QqMessages.targetOpenid(conversationId))
                    .header("Authorization", "QQBot " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body.toString())
                    .retrieve().body(String.class);
            return true;
        } catch (Exception exception) {
            apiErrorCount.incrementAndGet();
            recordApiError(exception);
            log.warn("[qq] choice message failed user={}: {}", conversationId, exception.getMessage());
            return false;
        }
    }

    private void rememberReplyWindow(String conversationId, String messageId) {
        if (conversationId == null || conversationId.isBlank() || messageId == null || messageId.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        replyWindow.remember(conversationId, messageId, now);
        pruneEphemeralCaches(now);
    }

    private void pruneEphemeralCaches(long now) {
        pendingPages.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        inboundRateLimiter.prune(now);
        replyWindow.prune(now, ephemeralCacheTtlMillis);
        quoteCache.prune(now);
        typingTasks.entrySet().removeIf(entry -> entry.getValue().isCancelled() || entry.getValue().isDone());
        streamStates.entrySet().removeIf(entry -> now - entry.getValue().createdAtMillis >= streamStateTtlMillis);
        trimConversationCache();
        trimMessageCache();
        quoteCache.trim();
        if (groupHistoryStore != null) {
            groupHistoryStore.prune();
        }
    }

    private void trimConversationCache() {
        for (String conversationId : replyWindow.evictConversations(maxConversationCacheEntries)) {
            stopTyping(conversationId);
        }
    }

    private void trimMessageCache() {
        replyWindow.evictMessages(maxMessageCacheEntries);
    }

    private List<String> fieldNames(JsonNode node) {
        List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** Diagnostics for QQ rich-message compatibility: records only JSON types and field names, never message values. */
    private String describeJsonShape(JsonNode node, int depth) {
        if (node == null || node.isMissingNode() || node.isNull()) return "null";
        if (depth >= 4) return node.isArray() ? "[…]" : node.isObject() ? "{…}" : node.getNodeType().name();
        if (node.isArray()) {
            if (node.isEmpty()) return "[]";
            return "[" + describeJsonShape(node.get(0), depth + 1) + "]";
        }
        if (!node.isObject()) return node.getNodeType().name();
        List<String> parts = new java.util.ArrayList<>();
        node.fields().forEachRemaining(entry -> parts.add(entry.getKey() + ":" + describeJsonShape(entry.getValue(), depth + 1)));
        return "{" + String.join(",", parts) + "}";
    }

    // ============ 「正在输入」状态（C2C 长回复体验） ============

    private void startTyping(String userId) {
        stopTyping(userId);
        if (typingExecutor == null) {
            typingExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "qq-typing"); t.setDaemon(true); return t;
            });
        }
        // 立即发一次（异步，不阻塞 WS 线程），之后每 50s 续期
        typingExecutor.execute(() -> sendInputNotifyQuietly(userId));
        ScheduledFuture<?> task = typingExecutor.scheduleAtFixedRate(
                () -> sendInputNotifyQuietly(userId),
                typingKeepaliveMillis, typingKeepaliveMillis, TimeUnit.MILLISECONDS);
        typingTasks.put(userId, task);
    }

    private void stopTyping(String userId) {
        ScheduledFuture<?> task = typingTasks.remove(userId);
        if (task != null) task.cancel(true);
    }

    private void sendInputNotifyQuietly(String userId) {
        try {
            ensureToken();
            RestClient client = buildRestClient(apiBase);
            ObjectNode body = objectMapper.createObjectNode();
            body.put("msg_type", 6);
            ObjectNode notify = body.putObject("input_notify");
            notify.put("input_type", 1);
            notify.put("input_second", inputNotifySeconds);
            body.put("msg_seq", messageSequence.next());
            client.post().uri("/v2/users/{openid}/messages", userId)
                    .header("Authorization", "QQBot " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body.toString())
                    .retrieve().body(String.class);
        } catch (Exception exception) {
            apiErrorCount.incrementAndGet();
            recordApiError(exception);
            // 输入状态失败不影响主回复，但会进入监控
        }
    }

    // ============ 心跳 ============

    private void startHeartbeat(int intervalMs) {
        stopHeartbeat();
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "qq-heartbeat"); t.setDaemon(true); return t;
        });
        heartbeatTask = heartbeatExecutor.scheduleAtFixedRate(() -> {
            WebSocket s = ws;
            if (s != null) {
                try { ObjectNode hb = objectMapper.createObjectNode(); hb.put("op", 1); hb.putNull("d"); s.send(hb.toString()); }
                catch (Exception exception) {
                    heartbeatFailureCount.incrementAndGet();
                    recordApiError(exception);
                }
            }
            // 每次心跳顺带体检：半开连接只有这里能发现（socket 的回调不会触发）
            healSilentGateway();
        }, intervalMs / 2, intervalMs / 2, TimeUnit.MILLISECONDS);
    }

    /**
     * 自我修复：连续 {@link #SILENT_INTERVALS} 个心跳周期收不到任何帧就主动关掉旧连接并重连一次。
     *
     * <p>为什么必须做：这种"半开"状态下 OkHttp 既不报错也不回调关闭，只靠告警的话机器人会
     * **一直聋着**，等人看到告警再去重启。现在它能自己恢复（面板短暂显示异常 + 一条告警，
     * 重连成功后告警会再推一条"已恢复"）。
     */
    private void healSilentGateway() {
        if (!gatewayWentSilent() || reconnectPending.get()) {
            return;
        }
        log.warn("QQ 网关连续 {} 个心跳周期没有任何帧，判定为半开连接，主动重连", SILENT_INTERVALS);
        heartbeatFailureCount.incrementAndGet();
        WebSocket stale = ws;
        if (stale != null) {
            // 先把旧 socket 关掉再重连：旧连接可能还在收消息，留着会变成"两条连接同时投递 → 重复回复"
            try { stale.close(1000, "heartbeat timeout"); } catch (Exception ignored) { }
        }
        reconnect();
    }

    private void stopHeartbeat() {
        if (heartbeatTask != null) { heartbeatTask.cancel(true); heartbeatTask = null; }
        if (heartbeatExecutor != null) { heartbeatExecutor.shutdownNow(); heartbeatExecutor = null; }
    }

    @Override
    public String botIdForUser(String userId) {
        pruneEphemeralCaches(System.currentTimeMillis());
        return replyWindow.contains(userId) ? "qq" : null;
    }

    @Override
    public boolean supportsProactiveCare(String userId) {
        return !QqMessages.isGroup(userId);
    }

    @Override
    public void sendText(String userId, String text) { sendTextFrom(null, userId, text); }

    @Override
    public void sendTextFrom(String botId, String userId, String text) {
        sendTextResultFrom(botId, userId, text);
    }

    @Override
    public boolean sendTextResultFrom(String botId, String userId, String text) {
        return sendTextReplyResultFrom(botId, userId, null, text);
    }

    @Override
    public boolean hasReliableSendStatus() {
        return true;
    }

    @Override
    public void sendTextReplyFrom(String botId, String userId, String replyToMsgId, String text) {
        sendTextReplyResultFrom(botId, userId, replyToMsgId, text);
    }

    @Override
    public boolean sendTextReplyResultFrom(String botId, String userId, String replyToMsgId, String text) {
        // 最终回复用预留额度：哪怕播报/进度已经用掉 4 条，这句也必须发出去
        turnReplyBudget.tryAcquire(userId, replyToMsgId, TurnReplyBudget.Kind.FINAL);
        long started = System.nanoTime();
        try {
            boolean sent = sendWithPassiveFirst(userId, replyToMsgId, text);
            return recordTextSend(started, sent);
        } finally {
            if (!QqMessages.isGroup(userId)) {
                stopTyping(userId);
            }
            // 清理未使用的流式会话（确认流程等未走 agent 的回复不会触发 onDone）
            streamStates.remove(userId);
        }
    }

    /**
     * 统一的文本发送计数入口。
     *
     * <p>流式回复（{@code sendStreamFrame}、以及工具脚注那条普通发送）以前没有计入
     * {@code textSendSuccess/Failure}：机器人明明回复成功，面板「QQ 消息 · 发送成功」却一直是 0。
     * 这里把成功/失败与耗时都补上，保证统计口径一致。
     */
    private boolean recordTextSend(long startedNanos, boolean sent) {
        if (sent) {
            textSendSuccessCount.incrementAndGet();
        } else {
            textSendFailureCount.incrementAndGet();
        }
        textSendDurationMillis.addAndGet(Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L));
        return sent;
    }

    @Override
    public boolean sendMediaReplyFrom(String botId, String userId, String replyToMsgId, OutboundMedia media) {
        long started = System.nanoTime();
        boolean chunkedAttempt = false;
        if (media == null || media.localFile() == null || !Files.isRegularFile(media.localFile())) {
            return false;
        }
        boolean group = QqMessages.isGroup(userId);
        String openid = QqMessages.targetOpenid(userId);
        try {
            long fileSize = Files.size(media.localFile());
            long outboundLimit = maxOutboundMediaBytes > 0 ? maxOutboundMediaBytes : 20 * 1024 * 1024L;
            if (fileSize <= 0) {
                log.warn("[qq] media send rejected user={} file={} size={} maxBytes={}",
                        userId, media.fileName(), fileSize, outboundLimit);
                return false;
            }
            ensureToken();
            RestClient client = buildRestClient(apiBase);
            if (fileSize > outboundLimit && fileSize <= 200L * 1024 * 1024) {
                chunkedAttempt = true;
                String response = chunkedMediaUploader.upload(client, accessToken, userId,
                        media.localFile(), media.fileName(), qqFileType(media.contentType()));
                if (group) {
                    String fileInfo = parseFileInfo(response);
                    if (fileInfo.isBlank()) {
                        throw new IllegalStateException("group chunked upload returned no file_info");
                    }
                    sendGroupMediaMessage(client, userId, replyToMsgId, fileInfo);
                }
                mediaSendSuccessCount.incrementAndGet();
                mediaSendDurationMillis.addAndGet((System.nanoTime() - started) / 1_000_000L);
                log.info("[qq] chunked media sent user={} file={} size={}", userId, media.fileName(), fileSize);
                return true;
            }
            if (fileSize > outboundLimit) {
                log.warn("[qq] media send rejected user={} file={} size={} maxBytes={}",
                        userId, media.fileName(), fileSize, outboundLimit);
                return false;
            }
            ObjectNode body = objectMapper.createObjectNode();
            body.put("file_type", qqFileType(media.contentType()));
            body.put("file_data", Base64.getEncoder().encodeToString(Files.readAllBytes(media.localFile())));
            body.put("file_name", media.fileName());
            // 2026-12-15 群聊补齐：群聊先上传拿 file_info（不直接发），再按被动回复发 msg_type=7
            body.put("srv_send_msg", !group);
            String uploadResp = client.post()
                    .uri(group ? "/v2/groups/{openid}/files" : "/v2/users/{openid}/files", openid)
                    .header("Authorization", "QQBot " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body.toString())
                    .retrieve().body(String.class);
            if (group) {
                String fileInfo = parseFileInfo(uploadResp);
                if (fileInfo.isBlank()) {
                    throw new IllegalStateException("group media upload returned no file_info");
                }
                sendGroupMediaMessage(client, userId, replyToMsgId, fileInfo);
            }
            log.info("[qq] uploaded local media user={} file={}", userId, media.fileName());
            mediaSendSuccessCount.incrementAndGet();
            return true;
        } catch (Exception exception) {
            mediaSendFailureCount.incrementAndGet();
            if (chunkedAttempt) chunkUploadFailureCount.incrementAndGet();
            apiErrorCount.incrementAndGet();
            recordApiError(exception);
            log.warn("[qq] media send failed user={}: {}", userId, exception.getMessage());
            return false;
        } finally {
            mediaSendDurationMillis.addAndGet((System.nanoTime() - started) / 1_000_000L);
        }
    }

    /** 上传响应里的 file_info；没有就返回空串 */
    private String parseFileInfo(String response) {
        if (response == null || response.isBlank()) {
            return "";
        }
        try {
            return objectMapper.readTree(response).path("file_info").asText("");
        } catch (Exception exception) {
            return "";
        }
    }

    /** 群聊媒体发送（msg_type=7，被动回复优先；被动被拒时退回主动） */
    private void sendGroupMediaMessage(RestClient client, String conversationId, String replyToMsgId,
                                       String fileInfo) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("msg_type", 7);
        body.putObject("media").put("file_info", fileInfo);
        boolean passive = replyToMsgId != null && !replyToMsgId.isBlank();
        if (passive) {
            body.put("msg_id", replyToMsgId);
            body.put("msg_seq", messageSequence.next());
        }
        try {
            client.post().uri(QqMessageSender.path(conversationId), QqMessages.targetOpenid(conversationId))
                    .header("Authorization", "QQBot " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body.toString())
                    .retrieve().body(String.class);
        } catch (RuntimeException passiveFailure) {
            if (!passive) {
                throw passiveFailure;
            }
            log.info("[qq] media passive send rejected, retry proactive user={}", conversationId);
            ObjectNode proactive = objectMapper.createObjectNode();
            proactive.put("msg_type", 7);
            proactive.putObject("media").put("file_info", fileInfo);
            client.post().uri(QqMessageSender.path(conversationId), QqMessages.targetOpenid(conversationId))
                    .header("Authorization", "QQBot " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(proactive.toString())
                    .retrieve().body(String.class);
        }
    }

    /**
     * 发语音（2026-10-21）：QQ 的语音是「先上传拿 file_info，再发 msg_type=7」两步。
     *
     * <p>上传用 {@code file_type=3 + url}，让平台自己去拉音频（TTS 给的 OSS 地址，24 小时有效），
     * 所以这里**不下载、不转码、不落临时文件**，也不碰 silk。
     *
     * <p>{@code srv_send_msg=false} 是故意的：那份带 true 的写法会占**主动消息**频次；
     * 这里之后单独发 message（带 msg_id/msg_seq）走**被动回复**，额度宽裕得多。
     *
     * <p>任何一步失败都返回 false，由调用方退回文字——语音是锦上添花，不能因为它整轮不回。
     */
    @Override
    public boolean sendVoiceReplyFrom(String botId, String userId, String replyToMsgId, String audioUrl) {
        if (!turnReplyBudget.tryAcquire(userId, replyToMsgId, TurnReplyBudget.Kind.VOICE)) {
            log.warn("[qq] 语音放弃：这一轮回复额度用完了 user={} used={}", userId,
                    turnReplyBudget.used(userId, replyToMsgId));
            return false;
        }
        if (userId == null || userId.isBlank() || audioUrl == null || audioUrl.isBlank()) {
            return false;
        }
        try {
            ensureToken();
            RestClient client = buildRestClient(apiBase);
            ObjectNode upload = objectMapper.createObjectNode();
            upload.put("file_type", 3);
            upload.put("url", audioUrl);
            upload.put("srv_send_msg", false);
            String uploadBody = client.post()
                    .uri(QqMessages.isGroup(userId) ? "/v2/groups/{openid}/files" : "/v2/users/{openid}/files",
                            QqMessages.targetOpenid(userId))
                    .header("Authorization", "QQBot " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(upload.toString())
                    .retrieve().body(String.class);
            String fileInfo = objectMapper.readTree(uploadBody == null || uploadBody.isBlank() ? "{}" : uploadBody)
                    .path("file_info").asText("");
            if (fileInfo.isBlank()) {
                log.warn("[qq] voice upload returned no file_info user={} body={}", userId,
                        uploadBody == null ? "" : uploadBody.substring(0, Math.min(200, uploadBody.length())));
                return false;
            }

            ObjectNode body = objectMapper.createObjectNode();
            body.put("msg_type", 7);
            body.putObject("media").put("file_info", fileInfo);
            boolean passive = replyToMsgId != null && !replyToMsgId.isBlank();
            if (passive) {
                body.put("msg_id", replyToMsgId);
                body.put("msg_seq", messageSequence.next());
            }
            try {
                client.post().uri(QqMessageSender.path(userId), QqMessages.targetOpenid(userId))
                        .header("Authorization", "QQBot " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body.toString())
                        .retrieve().body(String.class);
            } catch (RuntimeException passiveFailure) {
                // 主动任务（定时/后台/自主）用的是**合成 msg_id**，QQ 会判定无效；
                // 这时改走主动消息（不带 msg_id）重发一次——语音是"没发出去"状态，重发不会重复。
                if (!passive) {
                    throw passiveFailure;
                }
                log.info("[qq] voice passive send rejected, retry proactive user={}", userId);
                ObjectNode proactive = objectMapper.createObjectNode();
                proactive.put("msg_type", 7);
                proactive.putObject("media").put("file_info", fileInfo);
                client.post().uri(QqMessageSender.path(userId), QqMessages.targetOpenid(userId))
                        .header("Authorization", "QQBot " + accessToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(proactive.toString())
                        .retrieve().body(String.class);
            }
            log.info("[qq] voice sent user={} replyTo={}", userId, replyToMsgId);
            return true;
        } catch (Exception exception) {
            apiErrorCount.incrementAndGet();
            recordApiError(exception);
            log.warn("[qq] voice send failed user={}: {}", userId, exception.getMessage());
            return false;
        }
    }

    @Override
    public boolean deleteMessage(String botId, String userId, String messageId) {
        if (QqMessages.isGroup(userId) || userId == null || userId.isBlank()
                || messageId == null || messageId.isBlank()) return false;
        try {
            ensureToken();
            buildRestClient(apiBase).delete().uri("/v2/users/{openid}/messages/{messageId}", userId, messageId)
                    .header("Authorization", "QQBot " + accessToken)
                    .retrieve().toBodilessEntity();
            log.info("[qq] deleted bot message user={} messageId={}", userId, messageId);
            return true;
        } catch (Exception exception) {
            apiErrorCount.incrementAndGet();
            recordApiError(exception);
            log.warn("[qq] delete message failed user={} messageId={} reason={}", userId, messageId, exception.getMessage());
            return false;
        }
    }

    /** 附件类型清单（2026-10-10 加）：原来日志只有 `file x N`，看不出类型，没法判断视频到底有没有到达。 */
    private static String attachmentTypes(java.util.List<InboundAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) return "";
        StringBuilder types = new StringBuilder();
        for (InboundAttachment attachment : attachments) {
            if (types.length() > 0) types.append(',');
            String type = attachment.contentType();
            types.append(type == null || type.isBlank() ? "?" : type);
        }
        return types.toString();
    }

    /**
     * 工具进度（2026-10-22 用户定稿版）：**一条流式消息，往后叠加多行，最后不撤回**。
     *
     * <p>为什么是流式消息：普通消息只能一条一行，几条就占几次被动回复；流式消息更新多少次
     * 都只算 1 条，所以能把「刷B站 / 先跟你说一句 / 看B站视频 / 记视频笔记」叠在同一个气泡里
     * （截图里就是那样）。
     *
     * <p>为什么不撤回：撤回不退还发送时已扣的额度，撤了只是把信息藏起来；
     * 留着当作"这一轮干了什么"的工作记录。
     */
    /** 进度会话的状态与文本规则（2026-10-27 拆到 QqProgressSessions，HTTP 仍在本类） */
    private final QqProgressSessions progressSessions = new QqProgressSessions();

    /** 进度帧的 HTTP 发送（2026-10-27 拆到 QqProgressFrames；降级仍在本类决定） */
    private QqProgressFrames progressFrames;

    private QqProgressFrames progressFrames() {
        if (progressFrames == null) {
            progressFrames = new QqProgressFrames(new QqProgressFrames.Gateway(
                    this::ensureToken,
                    () -> accessToken,
                    () -> apiBase,
                    this::buildRestClient,
                    () -> objectMapper));
        }
        return progressFrames;
    }

    @Override
    public void progressLine(String botId, String userId, String replyToMsgId, String line) {
        if (QqMessages.isGroup(userId) || line == null || line.isBlank()
                || replyToMsgId == null || replyToMsgId.isBlank()) {
            return;
        }
        QqProgressSessions.Session existing = progressSessions.get(userId);
        if (existing == null
                && !turnReplyBudget.tryAcquire(userId, replyToMsgId, TurnReplyBudget.Kind.PROGRESS)) {
            // 额度已经用完：宁可不显示进度，也要把最后一条留给最终回复
            log.info("[qq] 跳过进度条：这一轮额度已用完 user={}", userId);
            return;
        }
        QqProgressSessions.Session session = progressSessions.computeIfAbsent(userId, messageSequence::next);
        session.botId = botId;
        session.replyToMsgId = replyToMsgId;
        if (progressSessions.appendLine(session, line)) {
            sendProgressFrame(userId, replyToMsgId, session, 1);
        }
    }

    @Override
    public void closeProgress(String botId, String userId, boolean recall) {
        QqProgressSessions.Session session = progressSessions.remove(userId);
        if (session == null) {
            return;
        }
        // 收尾（state=10）：把进度定格成普通消息，否则 QQ 会一直显示"生成中"。
        // 答案流式已关（disable-stream=true），不会再有 40034019；万一以后重新开流式，
        // 这里的失败只记 debug，不影响主流程。
        synchronized (session) {
            if (session.dead) {
                // 流式降级：把首帧之后累积的行补发一条（最多再一条，不刷屏）
                if (progressSessions.needsFlush(session)) {
                    String rest = progressSessions.unflushedText(session);
                    if (!rest.isEmpty() && session.botId != null && session.replyToMsgId != null) {
                        try {
                            sendTextReplyResultFrom(session.botId, userId, session.replyToMsgId, rest);
                            log.info("[qq] progress fallback flushed user={} chars={}", userId, rest.length());
                        } catch (RuntimeException exception) {
                            log.warn("[qq] progress fallback flush failed: {}", exception.getMessage());
                        }
                    }
                }
                return;
            }
            sendProgressFrame(userId, session.replyToMsgId, session, 10);
        }
        if (!recall) {
            return;
        }
        String messageId = session.messageId;
        if (messageId != null && !messageId.isBlank() && deleteMessage(botId, userId, messageId)) {
            log.info("[qq] progress recalled user={}", userId);
        } else {
            log.warn("[qq] progress recall unsupported user={} messageId={}", userId, messageId);
        }
    }

    private void sendProgressFrame(String userId, String replyToMsgId, QqProgressSessions.Session session,
                                   int inputState) {
        QqProgressFrames.Result result = progressFrames().send(userId, replyToMsgId, session, inputState);
        if (result == QqProgressFrames.Result.REJECTED) {
            // 流式这条路走不通了：用普通消息发一次，至少让他看得见在干什么
            session.dead = true;
            sendProgressFallback(userId, session);
        }
    }

    /**
     * 进度降级（2026-10-25）：流式消息被平台拒绝时（沙箱/额度/msg_id 失效），
     * 用普通被动消息把当前进度发一次。**只发一次**，不发就再也没有过程可看。
     */
    /** 进度降级要不要发（2026-10-26）：它会占用一条被动回复，和最终回复抢额度，默认关 */
    @org.springframework.beans.factory.annotation.Value("${qq.progress-fallback-enabled:false}")
    private boolean progressFallbackEnabled = false;

    private void sendProgressFallback(String userId, QqProgressSessions.Session session) {
        if (!progressFallbackEnabled || session.fallbackUsed || session.text.length() == 0) {
            return;
        }
        session.fallbackUsed = true;
        String text = session.text.toString();
        if (session.botId != null && session.replyToMsgId != null) {
            try {
                boolean sent = sendTextReplyResultFrom(session.botId, userId, session.replyToMsgId, text);
                session.fallbackSentChars = session.text.length();
                log.info("[qq] progress fallback sent user={} lines={} ok={}", userId,
                        text.split("\n").length, sent);
            } catch (RuntimeException exception) {
                log.warn("[qq] progress fallback failed user={}: {}", userId, exception.getMessage());
            }
        }
    }

    private int qqFileType(String contentType) {
        return QqTexts.fileType(contentType);
    }

    // bounded / parseBackoff 已挪到 QqNumbers（2026-10-27）

    /**
     * 优先被动回复（带 msg_id，私聊 60 分钟窗口内有效）；失败则降级主动消息。
     * 被动消息每用户每天 1000 条上限且未认证频控 5/qp、30/qpm —— 主动仅作兜底。
     */
    private boolean sendWithPassiveFirst(String userId, String replyToMsgId, String text) {
        int effectiveLimit = Math.max(256, maxMessageChars);
        if (text != null && text.length() > effectiveLimit) {
            return sendLongMessage(userId, replyToMsgId, text);
        }
        boolean useMarkdown = looksLikeMarkdown(text);
        return sendPassive(userId, replyToMsgId, text, useMarkdown);
    }

    private boolean sendLongMessage(String userId, String replyToMsgId, String text) {
        int limit = Math.max(256, maxMessageChars);
        List<String> parts = QqTexts.splitForSending(text, limit);
        if (parts.isEmpty()) return true;
        List<String> labeledPages = QqTexts.labelPages(parts);
        String firstPage = labeledPages.getFirst();
        if (labeledPages.size() > 1) {
            firstPage += "\n\n发送“继续”查看下一页。";
        }
        if (!sendPassive(userId, replyToMsgId, firstPage, looksLikeMarkdown(firstPage))) {
            log.warn("[qq] long message delivery failed user={} part=1 total={}", userId, parts.size());
            return false;
        }
        if (labeledPages.size() > 1) {
            long expiresAt = System.currentTimeMillis() + ephemeralCacheTtlMillis;
            pendingPages.put(userId, new PendingPages(List.copyOf(labeledPages.subList(1, labeledPages.size())), expiresAt));
            pendingPages.entrySet().stream()
                    .sorted(Comparator.comparingLong(entry -> entry.getValue().expiresAt()))
                    .limit(Math.max(0, pendingPages.size() - maxConversationCacheEntries))
                    .forEach(entry -> pendingPages.remove(entry.getKey(), entry.getValue()));
            log.info("[qq] long message paged user={} remainingPages={}", userId, labeledPages.size() - 1);
        }
        return true;
    }

    /** 粗略判断文本是否含 Markdown 语法（标题/加粗/列表/引用/代码/分隔线） */
    private boolean looksLikeMarkdown(String text) {
        return QqTexts.markdownLike(text, markdownMaxChars);
    }

    /**
     * 这条群消息有没有 @ 小汐（2026-12-15 第四版）。
     *
     * <p>QQ 全量模式的 {@code mentions[]} 带 {@code is_you}（给小汐的那条是 true）和 {@code member_openid}；
     * 正文里的 @ 标记是 {@code <@member_openid>}（不是 appId）。判定：① addressedToSelf（is_you/appId/openid/正文标记）
     * ② 自己学到的 member_openid ③ 平台没给 is_you 时才用排除法（排除自己、已知人类后剩下的 @ 算叫小汐）。
     */
    private boolean mentionsSelf(JsonNode data, String conversationId) {
        if (QqMessageMapper.addressedToSelf(data, selfOpenid, appId)) {
            return true;
        }
        String self = selfMemberOpenids.get(conversationId);
        java.util.Set<String> humans = humanMemberOpenids.getOrDefault(conversationId, java.util.Set.of());
        if (self != null && !self.isBlank()) {
            if (data.path("content").asText("").contains("<@" + self + ">")) {
                return true;
            }
            for (JsonNode mention : data.path("mentions")) {
                String mid = mention.path("member_openid").asText("");
                if (mid.isBlank()) {
                    mid = mention.path("id").asText("");
                }
                if (self.equals(mid)) {
                    return true;
                }
            }
        }
        boolean platformMarkedIsYou = false;
        for (JsonNode mention : data.path("mentions")) {
            if (mention.has("is_you")) {
                platformMarkedIsYou = true;
                break;
            }
        }
        if (platformMarkedIsYou) {
            return false; // 平台明确标了 is_you（没标我就是没叫我）
        }
        java.util.regex.Matcher matcher = MENTION_MARKER.matcher(data.path("content").asText(""));
        while (matcher.find()) {
            String token = matcher.group(1);
            if ("all".equals(token) || humans.contains(token)
                    || token.equals(appId) || token.equals(selfOpenid)) {
                continue;
            }
            return true;
        }
        for (JsonNode mention : data.path("mentions")) {
            String mid = mention.path("member_openid").asText("");
            if (mid.isBlank()) {
                mid = mention.path("id").asText("");
            }
            if (mid.isBlank() || "all".equals(mid) || humans.contains(mid)
                    || mid.equals(appId) || mid.equals(selfOpenid)) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * 机主这条消息是不是明确 @ 了别人而不是小汐：用于"别抢答"。
     * 平台标了 is_you 时最准；拿不准就当没有（宁可接话也别装没听见）。
     */
    private boolean hasOtherMention(JsonNode data, String conversationId) {
        boolean any = !data.path("mentions").isEmpty()
                || MENTION_MARKER.matcher(data.path("content").asText("")).find();
        if (!any) {
            return false;
        }
        if (QqMessageMapper.addressedToSelf(data, selfOpenid, appId)) {
            return false;
        }
        boolean platformMarked = false;
        boolean selfFound = false;
        String self = selfMemberOpenids.get(conversationId);
        java.util.Set<String> humans = humanMemberOpenids.getOrDefault(conversationId, java.util.Set.of());
        for (JsonNode mention : data.path("mentions")) {
            if (mention.has("is_you")) {
                platformMarked = true;
                if (mention.path("is_you").asBoolean(false)) {
                    selfFound = true;
                }
                continue;
            }
            String mid = mention.path("member_openid").asText("");
            if (mid.isBlank()) {
                mid = mention.path("id").asText("");
            }
            if ((self != null && self.equals(mid)) || humans.contains(mid)
                    || mid.equals(appId) || mid.equals(selfOpenid)) {
                if (self != null && self.equals(mid)) {
                    selfFound = true;
                }
            } else {
                return false; // 认不出的成员（可能是姐姐）→ 不抢答判断不了，就当没 @ 别人
            }
        }
        if (platformMarked) {
            return !selfFound;
        }
        java.util.regex.Matcher matcher = MENTION_MARKER.matcher(data.path("content").asText(""));
        while (matcher.find()) {
            String token = matcher.group(1);
            if ("all".equals(token)) {
                continue;
            }
            if (self != null && self.equals(token)) {
                selfFound = true;
            } else if (!humans.contains(token) && !token.equals(appId) && !token.equals(selfOpenid)) {
                return false;
            }
        }
        return !selfFound;
    }

    /** 平台标了 is_you 的 mention 就是小汐自己：顺手记下自己的群 member_openid（识别别人 @ 自己用） */
    private void learnSelfMemberFromMentions(JsonNode data, String conversationId) {
        for (JsonNode mention : data.path("mentions")) {
            if (!mention.path("is_you").asBoolean(false)) {
                continue;
            }
            String mid = mention.path("member_openid").asText("");
            if (mid.isBlank()) {
                mid = mention.path("id").asText("");
            }
            if (!mid.isBlank()) {
                selfMemberOpenids.putIfAbsent(conversationId, mid);
            }
            return;
        }
    }

    private static final java.util.regex.Pattern MENTION_MARKER =
            java.util.regex.Pattern.compile("<@!?([0-9A-Za-z_\\-]+)>");

    private static String clipForLog(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }

    private boolean sendPassive(String userId, String replyToMsgId, String text, boolean markdown) {
        markGroupActivity(userId);
        return outbound().sendPassive(userId, replyToMsgId, text, markdown);
    }

    /** 群消息（发出/收到）都刷新"最后活跃时间"，用于判断群里安静了多久 */
    private void markGroupActivity(String conversationId) {
        if (conversationId != null && QqMessages.isGroup(conversationId)) {
            lastGroupEventAt.put(conversationId, System.currentTimeMillis());
        }
    }

    /**
     * 主动消息（不带 msg_id）：QQ 平台侧对主动消息有配额，所以这里既记账、也受
     * {@code qq.proactive-daily-limit} 约束。超过上限时**放弃发送并记 WARN**（带当天计数），
     * 而不是发出去等平台拒绝——那样只会得到一条看不懂的接口错误。
     */
    private boolean sendProactive(String userId, String text, boolean markdown) {
        markGroupActivity(userId);
        return outbound().sendProactive(userId, text, markdown);
    }

    private boolean proactiveQuotaAllows(String userId) {
        if (QqQuotas.allows(proactiveQuota)) {
            return true;
        }
        log.warn("[qq] 主动消息已达当日上限（今日 {}/{}），放弃发送 user={}", proactiveQuota.used(),
                proactiveQuota.limit(), userId);
        return false;
    }

    /** 日志里的当天主动消息计数；账本不可用（Redis 异常）时只说明情况，不显示 "-1/0" 这种噪声 */
    private String quotaSuffix() {
        return QqQuotas.suffix(proactiveQuota);
    }

    /**
     * 发送失败后的处置（这里修的是"同一条消息发两遍"）。
     *
     * <p>能不能重发，取决于**这次失败到底有没有把消息发出去**：
     * <ul>
     *   <li>响应体里带了消息 id：QQ 其实已经发出去了（只是响应本身报错）→ 先撤掉它，重发不会重复；</li>
     *   <li>4xx：服务端**明确拒收**（msg_id 失效、被动窗口过期、令牌失效、限频）→ 没发出去，重发安全；</li>
     *   <li>超时、连接中断、5xx：**结果未知**，请求可能已经送达。原来的代码在这里同样会降级重发，
     *       于是用户收到两条一模一样的消息。现在按"已发出"处理——被动回复返回 true，让上层不要
     *       再走标准回复路径；宁可偶尔少一条，也不要重复刷屏。次数记在 {@code sendResultUnknown} 上，面板可见。</li>
     * </ul>
     */
    private boolean handleSendFailure(String userId, String text, boolean markdown, boolean wasPassive, Exception cause) {
        return outbound().handleSendFailure(userId, text, markdown, wasPassive, cause);
    }

    /** 服务端明确拒收（4xx）＝ 这条消息没有被受理，重发不会产生重复 */
    private boolean isDefiniteRejection(Throwable error) {
        return QqSendErrors.definiteRejection(error);
    }

    /**
     * 连接阶段就失败（连接超时 / 连接被拒 / 域名解析不了）＝ 请求**一个字节都没送到**服务端，重发不会重复。
     *
     * <p>必须和"读超时"分开：**读超时**是请求已经发出去、只是没等到响应，结果未知（可能已经送达）；
     * 而连接没建立起来的请求根本没被处理过。实测踩到的正是这一条：掐断到 QQ API 的出站后，
     * 所有发送都是 `Connect timed out`，原来的"结果未知"分支会**白白丢掉一条能安全补发的回复**。
     * 区分方法：连接失败的 {@code SocketTimeoutException} 消息是 "connect timed out"，
     * 读超时是 "Read timed out"。
     */
    private boolean neverReachedServer(Throwable error) {
        return QqSendErrors.neverReachedServer(error);
    }

    private String extractMessageId(Exception exception) {
        if (!(exception instanceof RestClientResponseException response)) return "";
        String body = response.getResponseBodyAsString();
        if (body == null || body.isBlank()) return "";
        try {
            JsonNode node = objectMapper.readTree(body);
            for (String field : List.of("id", "message_id", "messageId")) {
                String value = node.path(field).asText("");
                if (!value.isBlank()) return value;
            }
            JsonNode data = node.path("data");
            if (data.isObject()) {
                for (String field : List.of("id", "message_id", "messageId")) {
                    String value = data.path(field).asText("");
                    if (!value.isBlank()) return value;
                }
            }
        } catch (Exception ignored) {
            // Error bodies are not guaranteed to be JSON.
        }
        return "";
    }

    // Sends a QQ message and optionally attaches the passive reply target.
    private String postMessage(String conversationId, String text, boolean markdown, String replyToMsgId) {
        Long turnStartedAt = groupTurnStartedAt.remove(conversationId);
        if (turnStartedAt != null) {
            waitHumanLikeDelay(conversationId, turnStartedAt);
        }
        return messageSender().post(conversationId, localizeGroupMentions(conversationId, text),
                markdown, replyToMsgId);
    }

    /** 自己开话题：每 60 秒检查一次（群聊安静 + 你活跃 + 额度/间隔/随机都过 → 小汐先喊姐姐；之后走正常名字命中/LLM） */
    private void startProactiveChatLoop() {
        if (proactiveChatExecutor != null) {
            return;
        }
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "qq-proactive-chat");
            thread.setDaemon(true);
            return thread;
        });
        proactiveChatExecutor = executor;
        executor.scheduleWithFixedDelay(this::checkProactiveGroupTopic, 45, 60, java.util.concurrent.TimeUnit.SECONDS);
    }

    private void checkProactiveGroupTopic() {
        try {
            if (groupChatGovernor == null || agentSettingsService == null
                    || !agentSettingsService.groupProactiveChatEnabled()) {
                return;
            }
            String conv = targetGroupConversation();
            if (conv == null || conv.isBlank()) {
                return;
            }
            long now = System.currentTimeMillis();
            long lastGroup = lastGroupEventAt.getOrDefault(conv, 0L);
            long quietMs = agentSettingsService.groupProactiveQuietMinutes() * 60_000L;
            if (lastGroup > 0 && now - lastGroup < quietMs) {
                return; // 群里刚有人说过话，不抢
            }
            com.liche.qqagent.agent.GroupChatGovernor.Decision decision =
                    groupChatGovernor.tryAcquireProactive(conv);
            if (!decision.allowed()) {
                log.debug("[qq] proactive topic skipped: {}", decision.reason());
                return;
            }
            String text = proactiveTopicText();
            boolean sent = sendProactive(conv, text, false);
            if (sent) {
                if (groupHistoryStore != null) {
                    groupHistoryStore.record(conv, "proactive-" + System.nanoTime(), "小汐", text, true);
                }
                log.info("[qq] proactive topic started conv={} text={}", conv, text);
            } else {
                log.info("[qq] proactive topic send failed conv={}", conv);
            }
        } catch (Exception exception) {
            log.debug("[qq] proactive topic check failed: {}", exception.getMessage());
        }
    }

    // 自己开话题的起手句（纯代码挑模板；姐姐的回应和小汐的接话由 LLM 生成；深夜/白天两套）
    private static final String[] PROACTIVE_TOPICS_DAY = {
            "姐姐～你在干嘛呀？",
            "姐姐姐姐，我突然有点想你了 🐟",
            "姐姐，哥哥今天好安静哦，是不是在忙呀？",
            "姐姐，我刚在发呆，突然想跟你说个事…",
            "姐姐，你说哥哥现在在干嘛呢？",
            "姐姐～我刚刚想到一个特别傻的问题，想问问你",
            "姐姐，你有没有觉得今天过得特别快呀",
            "姐姐，我有点困了，但是又不想睡…",
            "姐姐，你猜我今天看到什么了？",
            "姐姐～喊你一声，看看你在不在 🐟"
    };
    private static final String[] PROACTIVE_TOPICS_NIGHT = {
            "姐姐，这么晚了你还没睡呀？",
            "姐姐，哥哥是不是又熬夜了…",
            "姐姐，我有点困了，但是又不想睡…",
            "姐姐～夜深了，你也在偷偷玩手机吗 🐟",
            "姐姐，你说哥哥现在睡了吗？",
            "姐姐，陪我聊两句再睡嘛～"
    };

    private static String proactiveTopicText() {
        int hour = java.time.LocalTime.now().getHour();
        String[] pool = (hour >= 23 || hour < 6) ? PROACTIVE_TOPICS_NIGHT : PROACTIVE_TOPICS_DAY;
        return pool[java.util.concurrent.ThreadLocalRandom.current().nextInt(pool.length)];
    }

    /** P1 连发补偿：冷却期间把最新一条普通消息挂起；到点后用它补回一轮（中间更早的消息进群背景，不单独回） */
    private void enqueuePendingGroupReply(String conversationId, long waitMs, JsonNode data,
                                          QqMessageMapper.GroupMessage message, String speaker, String content,
                                          java.util.List<String> images, QqAttachmentParser.Payload payload) {
        pendingGroupReplies.put(conversationId,
                new PendingGroupReply(data, message, speaker, content, images, payload));
        ScheduledFuture<?> existing = pendingGroupReplyTasks.get(conversationId);
        if (existing != null && !existing.isDone()) {
            return; // 已有定时任务；它醒来时会取最新挂起的那条
        }
        ScheduledFuture<?> task = pendingGroupReplyExecutor().schedule(
                () -> pumpPendingGroupReply(conversationId), Math.max(50L, waitMs + 40L),
                java.util.concurrent.TimeUnit.MILLISECONDS);
        pendingGroupReplyTasks.put(conversationId, task);
    }

    private void pumpPendingGroupReply(String conversationId) {
        pendingGroupReplyTasks.remove(conversationId);
        PendingGroupReply pending = pendingGroupReplies.remove(conversationId);
        if (pending == null) {
            return;
        }
        long remaining = groupChatGovernor == null ? 0L
                : groupChatGovernor.humanCooldownRemainingMillis(conversationId);
        if (remaining > 0) {
            pendingGroupReplies.put(conversationId, pending);
            ScheduledFuture<?> task = pendingGroupReplyExecutor().schedule(
                    () -> pumpPendingGroupReply(conversationId), remaining + 40L,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
            pendingGroupReplyTasks.put(conversationId, task);
            return;
        }
        if (groupChatGovernor != null && !groupChatGovernor.tryAcquireHumanReply(conversationId, false).allowed()) {
            return;
        }
        log.info("[qq] group deferred reply fired group={} content={}",
                conversationId, clipForLog(pending.content(), 60));
        handleGroupMessage(pending.data(), pending.message(), pending.speaker(), pending.content(),
                pending.images(), pending.payload());
    }

    private void clearPendingGroupReply(String conversationId) {
        pendingGroupReplies.remove(conversationId);
        ScheduledFuture<?> task = pendingGroupReplyTasks.remove(conversationId);
        if (task != null) {
            task.cancel(false);
        }
    }

    private ScheduledExecutorService pendingGroupReplyExecutor() {
        ScheduledExecutorService executor = pendingGroupReplyExecutor;
        if (executor == null) {
            synchronized (this) {
                if (pendingGroupReplyExecutor == null) {
                    pendingGroupReplyExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread thread = new Thread(r, "qq-group-deferred-reply");
                        thread.setDaemon(true);
                        return thread;
                    });
                }
                executor = pendingGroupReplyExecutor;
            }
        }
        return executor;
    }

    /**
     * 2026-12-15：群里回复前按随机目标（默认 3~10 秒）等一等，像真人打字。
     * 从触发消息到达开始算，生成已经花掉的时间会抵扣——生成慢就不额外等；只对本轮第一条发出的消息生效。
     */
    private void waitHumanLikeDelay(String conversationId, long turnStartedAt) {
        if (agentSettingsService == null || !QqMessages.isGroup(conversationId)) {
            return;
        }
        int lo = agentSettingsService.groupReplyDelayMinSeconds();
        int hi = Math.max(lo, agentSettingsService.groupReplyDelayMaxSeconds());
        if (hi <= 0) {
            return;
        }
        int targetSeconds = lo >= hi ? hi
                : lo + java.util.concurrent.ThreadLocalRandom.current().nextInt(hi - lo + 1);
        long targetMs = targetSeconds * 1000L;
        long elapsed = System.currentTimeMillis() - turnStartedAt;
        if (elapsed < 0 || elapsed > 60_000L || elapsed >= targetMs) {
            return;
        }
        long waitMs = targetMs - elapsed;
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        }
        log.info("[qq] group reply delayed {}ms (target {}s, generation {}ms) conv={}",
                waitMs, targetSeconds, elapsed, conversationId);
    }

    // 2026-12-15：私聊后去群里"告状"的模板（纯代码挑；会把哥哥私聊原话截一小段给姐姐看——群里只有哥哥和俩机器人）
    // %O = 对用户的称呼（默认「哥哥」），%E = 私聊原话摘录
    private static final String[] CHIME_TEMPLATES = {
            "姐姐～%O刚私聊我：「%E」… 你说他是不是在逗我 🐟",
            "偷偷跟姐姐说：%O刚私聊我「%E」，我先记下了 🐟",
            "姐姐你看，%O刚私聊我说「%E」——你怎么看？🐟",
            "嘿嘿，%O刚私聊我「%E」，我转头就告诉姐姐 🐟"
    };

    /**
     * 私聊回合结束：按 {@code groupPrivateChimePercent}（默认 30%）到群里说一嘴刚聊了什么。
     * 代码控制概率与选句；把机主私聊原话截一段（默认 36 字）引给姐姐看；消耗当小时自主额度。
     */
    @Override
    public void maybeGroupChimeFromPrivate(String botId, String userId, boolean owner,
                                            String privateUserText, String replyText) {
        if (!owner || agentSettingsService == null || groupChatGovernor == null) {
            return;
        }
        int percent = agentSettingsService.groupPrivateChimePercent();
        if (percent <= 0 || java.util.concurrent.ThreadLocalRandom.current().nextInt(100) >= percent) {
            return;
        }
        String groupConv = targetGroupConversation();
        if (groupConv == null || groupConv.isBlank()) {
            return;
        }
        groupChatGovernor.recordHumanMessage(groupConv);
        com.liche.qqagent.agent.GroupChatGovernor.Decision quota = groupChatGovernor.tryAcquireAutonomous(groupConv);
        if (!quota.allowed()) {
            log.info("[qq] private->group chime skipped group={} reason={}", groupConv, quota.reason());
            return;
        }
        String excerpt = gossipExcerpt(privateUserText);
        String ownerName = agentSettingsService.ownerTitle();
        String template = CHIME_TEMPLATES[java.util.concurrent.ThreadLocalRandom.current().nextInt(CHIME_TEMPLATES.length)];
        String text = template.replace("%O", ownerName).replace("%E", excerpt);
        boolean sent = sendProactive(groupConv, text, looksLikeMarkdown(text));
        log.info("[qq] private->group chime sent={} group={} text={}", sent, groupConv, text);
    }

    /** 私聊原话截一段给群里"告状"用：压平空白、去引用/媒体标记、最多 36 字 */
    private static String gossipExcerpt(String privateUserText) {
        if (privateUserText == null) {
            return "（他刚跟我聊了会儿）";
        }
        String flat = privateUserText
                .replaceAll("\\[历史消息[^\\]]*\\]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (flat.isBlank()) {
            return "（他刚跟我聊了会儿）";
        }
        return flat.length() <= 36 ? flat : flat.substring(0, 36) + "…";
    }

    private String targetGroupConversation() {
        if (agentSettingsService != null) {
            java.util.Set<String> allowed = agentSettingsService.allowedGroupOpenids();
            if (!allowed.isEmpty()) {
                return QqMessages.groupConversationId(allowed.iterator().next());
            }
        }
        return lastGroupConversationId;
    }

    /**
     * 2026-12-16：两个人都能收到群里全部消息，不需要平台 @ 提及；模型偶尔写出 @姐姐/@小汐 或原始
     * {@code <qqbot-at-user .../>} / {@code <@...>} 标记时，统一去掉 @ 变成普通称呼/清掉标签，避免把原始标记发到群里
     * （此前 v3 的「@姐姐 → 官方提及」在 QQ 里没被渲染，直接把 `<qqbot-at-user .../>` 文本漏出去了）。
     */
    private String localizeGroupMentions(String conversationId, String text) {
        if (text == null || text.isBlank() || !QqMessages.isGroup(conversationId)) {
            return text;
        }
        String cleaned = text
                .replaceAll("<qqbot-at-user[^>]*>", " ")
                .replaceAll("<@!?[^>]+>", " ")
                .replace("@姐姐", "姐姐").replace("＠姐姐", "姐姐")
                .replace("@妹妹", "妹妹").replace("＠妹妹", "妹妹")
                .replace("@小汐", "小汐").replace("＠小汐", "小汐")
                .replace("@知汐", "知汐").replace("＠知汐", "知汐")
                .replace("@知夏", "知夏").replace("＠知夏", "知夏")
                .replace("@笨鱼", "小汐").replace("＠笨鱼", "小汐");
        cleaned = cleaned.replaceAll("[ \\t]{2,}", " ").replaceAll(" *\\n *", "\n").trim();
        return cleaned.isBlank() ? "…" : cleaned;
    }

    private void rememberBotMessageId(String userId, String response) {
        if (response == null || response.isBlank()) return;
        try {
            String messageId = objectMapper.readTree(response).path("id").asText("");
            if (!messageId.isBlank()) {
                lastBotMsgIds.put(userId, messageId);
                java.util.Deque<String> own = ownMessageIds.computeIfAbsent(userId,
                        key -> new java.util.ArrayDeque<>());
                synchronized (own) {
                    own.addLast(messageId);
                    while (own.size() > 30) {
                        own.removeFirst();
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private boolean isOwnMessage(String conversationId, String messageId) {
        if (conversationId == null || messageId == null || messageId.isBlank()) {
            return false;
        }
        java.util.Deque<String> own = ownMessageIds.get(conversationId);
        if (own == null) {
            return false;
        }
        synchronized (own) {
            return own.contains(messageId);
        }
    }

    // Builds the request payload shared by passive and proactive QQ sends.






    // ============ 流式回复（stream_messages，append 模式） ============

    /** 每用户的流式会话状态：streamMsgId / msgSeq / index / 是否已完成 */
    private static class StreamSessionState {
        volatile String streamMsgId;
        final int msgSeq;
        final long createdAtMillis = System.currentTimeMillis();
        volatile int index;
        volatile boolean hasPartialContent;
        volatile boolean done;
        volatile boolean failed;
        /** 某一帧是"结果未知"地失败的（超时/连接中断/5xx）：可能已经在 QQ 侧留下半截消息 */
        volatile boolean deliveryUncertain;
        /** 累计收到的全文（replace 模式下每帧发的是它） */
        final StringBuilder buffered = new StringBuilder();
        /** 第一段气泡是否已经定稿（定稿后只累计、不再发流式帧） */
        volatile boolean frozen;
        /** 第一段气泡的原文——必须与最终全文的前缀逐字一致，否则退回单条发送 */
        volatile String frozenText;
        StreamSessionState(int msgSeq) { this.msgSeq = msgSeq; }
    }
    private final ConcurrentMap<String, StreamSessionState> streamStates = new ConcurrentHashMap<>();

    @Override
    public StreamReplySink createStreamSink(String userId, String msgId) {
        if (QqMessages.isGroup(userId)) {
            return null;
        }
        pruneEphemeralCaches(System.currentTimeMillis());
        String replyToMsgId = msgId;
        Long recvAt = replyWindow.receivedAt(userId, msgId);
        boolean withinWindow = replyToMsgId != null
                && recvAt != null
                && (System.currentTimeMillis() - recvAt) < passiveWindowMillis;
        if (!withinWindow || replyToMsgId == null) {
            return null; // 被动窗口外无法流式，退化为普通回复
        }
        int msgSeq = messageSequence.next();
        StreamSessionState state = new StreamSessionState(msgSeq);
        streamStates.put(userId, state);
        String passiveMsgId = replyToMsgId;
        log.info("[qq] stream session start user={} msgSeq={}", userId, msgSeq);
        return new StreamReplySink() {
            @Override
            public void onPartial(String partial) {
                if (partial == null || partial.isBlank() || state.done) return;
                // append 模式：每帧只发**增量**（2026-10-22 恢复；replace 累计模式会撞 40007）
                if (sendStreamFrame(userId, passiveMsgId, state, partial, 1)) { // GENERATING
                    state.hasPartialContent = true;
                }
            }

            @Override
            public void onDone(String fullText) {
                if (state.done) return;
                String finalContent = fullText == null ? "" : fullText;
                boolean toolFooter = finalContent.contains("\n\n> _调用工具：");
                if (toolFooter && !state.hasPartialContent) {
                    log.info("[qq] sending tool footer through standard markdown user={}", userId);
                    long startedFooter = System.nanoTime();
                    boolean sent = recordTextSend(startedFooter, sendWithPassiveFirst(userId, passiveMsgId, finalContent));
                    state.failed = !sent;
                    state.done = sent;
                    streamStates.remove(userId);
                    return;
                }
                log.info("[qq] stream final frame user={} toolFooter={} len={}", userId,
                        toolFooter, finalContent.length());
                long startedFinal = System.nanoTime();
                boolean sent = recordTextSend(startedFinal, sendStreamFrame(userId, passiveMsgId, state, finalContent, 10));
                state.failed = !sent;
                state.done = sent;
                streamStates.remove(userId);
                if (sent) {
                    log.info("[qq] stream session done user={}", userId);
                } else {
                    // 无论走哪条分支都要先尽力撤掉半截消息：撤干净了才能安全地让 orchestrator 补一条完整的
                    boolean cleaned = removeIncompleteStream(userId, state);
                    if (state.deliveryUncertain && !cleaned) {
                        // 结果未知（超时/中断）且拿不到 stream_msg_id、撤不回：QQ 侧可能已经显示了一部分内容。
                        // 这时让 orchestrator 再补一条完整回复 = 用户看到"半截 + 完整"两条。按已发出处理。
                        state.failed = false;
                        state.done = true;
                        sendResultUnknownCount.incrementAndGet();
                        log.warn("[qq] 流式最终帧结果未知且无法撤回，视为已发出以免重复 user={}", userId);
                    } else {
                        log.warn("[qq] stream final delivery failed; orchestrator will use standard reply user={}", userId);
                    }
                }
            }

            @Override
            public void onError(Throwable t) {
                state.failed = true;
                removeIncompleteStream(userId, state);
                streamStates.remove(userId);
                log.warn("[qq] stream failed user={}: {}", userId, t.getMessage());
            }

            @Override
            public boolean isDone() {
                return state.done && !state.failed;
            }
        };
    }

    /**
     * 尽力撤掉半截的流式消息。
     *
     * @return true 表示**确认**服务器侧没有留下可见的半截消息（有 id 且删除成功）。
     *         拿不到 id、或删除失败都算"不确定"——不能当成已经清干净。
     */
    private boolean removeIncompleteStream(String userId, StreamSessionState state) {
        String streamMessageId = state == null ? null : state.streamMsgId;
        if (streamMessageId == null || streamMessageId.isBlank()) {
            return false;
        }
        if (!deleteMessage(null, userId, streamMessageId)) {
            log.warn("[qq] unable to remove incomplete stream user={} messageId={}", userId, streamMessageId);
            return false;
        }
        return true;
    }

    /** 发送一帧流式消息（append 模式：content_raw 为增量）；首帧成功后记录 stream_msg_id */
    private boolean sendStreamFrame(String userId, String msgId, StreamSessionState state, String contentRaw, int inputState) {
        try {
            ensureToken();
            RestClient client = buildRestClient(apiBase);
            ObjectNode body = buildStreamBody(msgId, state, contentRaw, inputState);
            String resp = client.post().uri("/v2/users/{openid}/stream_messages", userId)
                    .header("Authorization", "QQBot " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body.toString())
                    .retrieve().body(String.class);
            updateStreamMessageId(state, resp);
            log.info("[qq] stream frame user={} state={} idx={} len={}", userId, inputState, state.index - 1, contentRaw.length());
            return true;
        } catch (Exception e) {
            state.failed = true;
            if (!isDefiniteRejection(e) && !neverReachedServer(e)) {
                // 超时/中断/5xx：这一帧可能已经生效，QQ 侧可能已经显示了内容
                state.deliveryUncertain = true;
            }
            apiErrorCount.incrementAndGet();
            recordApiError(e);
            log.warn("[qq] stream frame failed user={}: {}", userId, e.getMessage());
            return false;
        }
    }

    // Builds one append-mode payload for a QQ streaming reply.
    private ObjectNode buildStreamBody(String msgId, StreamSessionState state, String contentRaw, int inputState) {
        ObjectNode body = objectMapper.createObjectNode();
        // 答案流式用 append（每帧是**增量**）；replace 只给进度条用——两者别混，
        // 混了就是 40007「已经提交的消息内容不可修改」（2026-10-22 实测踩过）。
        body.put("input_mode", "append");
        body.put("input_state", inputState);
        body.put("content_type", "markdown");
        body.put("content_raw", contentRaw);
        body.put("msg_id", msgId);
        body.put("msg_seq", state.msgSeq);
        body.put("index", state.index++);
        if (state.streamMsgId != null) {
            body.put("stream_msg_id", state.streamMsgId);
        }
        return body;
    }

    /** 第一段气泡够长、且落在句末时定稿——否则继续流式 */
    private boolean shouldFreezeFirstBubble(String text) {
        if (text == null || text.length() < streamFreezeMinChars) {
            return false;
        }
        char last = text.charAt(text.length() - 1);
        if ("。！？!?…\n".indexOf(last) >= 0) {
            return true;
        }
        // 一直没有句末（长句/英文）：到两倍阈值也硬定一次，别让第一条气泡无限长
        return text.length() >= streamFreezeMinChars * 2;
    }

    /** 取"到最后一个句末为止"的前缀；没有句末返回 null */
    private static String cutAtSentenceBoundary(String text) {
        for (int i = text.length() - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '…') {
                String prefix = text.substring(0, i + 1).trim();
                return prefix.isEmpty() ? null : prefix;
            }
        }
        return null;
    }

    /**
     * 第一段之外的后续气泡（2026-10-22）：最多补 {@code max-bubbles - 1} 条，
     * 间隔与拆分规则交给 {@link ReplySplitter}，这样流式和普通发送的分法保持一致。
     */
    private void sendFollowUpBubbles(String userId, String replyToMsgId, String rest) {
        // 5 条被动回复：扣掉途中播报（sayToUser）和进度（1 条），再扣掉已经发出去的这条流式答案，
        // 剩下的才是补发额度（2026-10-22 用户要求：有进度时答案也应有最多 4 条）
        int used = com.liche.qqagent.agent.TurnProgress.sentCount()
                + (com.liche.qqagent.agent.TurnProgress.progressLineCount() > 0 ? 1 : 0);
        int room = Math.max(0, 4 - used);
        room = Math.min(room, Math.max(1, splitMaxBubbles - 1));
        if (room <= 0) {
            log.warn("[qq] no follow-up room left user={} used={}", userId, used);
            return;
        }
        java.util.List<String> bubbles = replySplitter == null
                ? java.util.List.of(rest)
                : replySplitter.split(rest, room);
        for (int i = 0; i < bubbles.size(); i++) {
            if (i > 0) {
                try {
                    Thread.sleep(replySplitter == null ? 900L : replySplitter.delayMillis());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            boolean ok = recordTextSend(System.nanoTime(),
                    sendWithPassiveFirst(userId, replyToMsgId, bubbles.get(i)));
            if (!ok) {
                log.warn("[qq] follow-up bubble failed user={} index={}", userId, i);
                return;
            }
        }
    }

    // Stores the stream identifier returned by QQ after the first successful frame.
    private void updateStreamMessageId(StreamSessionState state, String response) throws Exception {
        if (state.streamMsgId != null || response == null) {
            return;
        }
        JsonNode node = objectMapper.readTree(response);
        String id = node.path("id").asText("");
        if (!id.isBlank()) {
            state.streamMsgId = id;
        }
    }

    @Override
    public void shutdown() {
        running.set(false);
        stopHeartbeat();
        if (typingExecutor != null) { typingExecutor.shutdownNow(); typingExecutor = null; }
        typingTasks.clear();
        pendingGroupReplies.clear();
        pendingGroupReplyTasks.values().forEach(task -> task.cancel(false));
        pendingGroupReplyTasks.clear();
        if (proactiveChatExecutor != null) { proactiveChatExecutor.shutdownNow(); proactiveChatExecutor = null; }
        lastGroupEventAt.clear();
        if (pendingGroupReplyExecutor != null) { pendingGroupReplyExecutor.shutdownNow(); pendingGroupReplyExecutor = null; }
        replyWindow.clear();
        quoteCache.clear();
        streamStates.clear();
        inboundRateLimiter.clear();
        WebSocket s = ws;
        if (s != null) {
            try { s.close(1000, "shutdown"); } catch (Exception ignored) { }
        }
        closeWebSocketClient();
    }
}
