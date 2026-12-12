package com.liche.qqagent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.liche.qqagent.config.LlmScenario;
import com.liche.qqagent.tool.ToolCatalog;
import com.liche.qqagent.tool.ToolDiscovery;
import com.liche.qqagent.tool.ToolRegistry;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Agent 行为评估（2026-10-27，P1-1 的扩展）。
 *
 * <p>记忆评估（{@code MemoryEvalService}）只能证明"记得住、取得到"，证明不了
 * **"该调工具的时候会不会调、该拒绝的时候会不会瞎调"**。这里用同一套思路补上：
 *
 * <ul>
 *   <li>{@code choice}：给一句话 + 完整工具清单，看模型的**第一反应**调不调、调哪个工具。
 *       **只读决策、真不执行**——不触碰任何副作用；</li>
 *   <li>{@code continuity}：给一段多轮历史 + 追问，看回答里有没有引用正确的旧信息。</li>
 * </ul>
 *
 * <p>每条用例重复 {@code repeat} 次（默认 3），报**通过次数**而不是单次正负——
 * 小样本单次结果会被抖动骗（见 docs/plan-2026-10-26.md 补充调研 #14/#30）。
 */
@Service
public class AgentEvalService {

    private static final Logger log = LoggerFactory.getLogger(AgentEvalService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 连续性用例专用的极简提示词（见 runContinuity 的说明） */
    private static final String MINIMAL_PROMPT = "你是一个中文个人助手。回答要简短，直接回答问题。";

    private final ChatModel chatModel;
    private final ToolRegistry toolRegistry;

    /** 工具装配（2026-12-11）：与线上走同一条路径，评测才量得到渐进披露/可见性规则 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ToolsetAssembler toolsetAssembler;

    /** 取人设用；拿不到就退化成空人设，不因为评测把对话链路拖垮 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.liche.qqagent.user.UserService userService;

    /** 评测里模拟"按需解锁"那一步（生产由模型自己调，评测替它调） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.liche.qqagent.tool.DiscoverToolsTool discoverToolsTool;

    /** 任务级用例要跑**真实的一轮**（含工具执行），所以用同步入口而不是直接调模型 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentOrchestrator agentOrchestrator;

    /** 任务级断言直接看落库结果（提醒有没有真建成、有没有真取消） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.liche.qqagent.reminder.ReminderTaskRepository reminderTaskRepository;
    private final boolean enabled;
    private final int repeat;

    public AgentEvalService(ChatModel chatModel,
                            ToolRegistry toolRegistry,
                            @org.springframework.beans.factory.annotation.Value("${agent.eval-enabled:false}")
                            boolean enabled,
                            @org.springframework.beans.factory.annotation.Value("${agent.eval-repeat:3}")
                            int repeat) {
        this.chatModel = chatModel;
        this.toolRegistry = toolRegistry;
        this.enabled = enabled;
        this.repeat = Math.max(1, Math.min(5, repeat));
    }

    public boolean enabled() {
        return enabled;
    }

    /** 跑全部 agent 行为用例 */
    public Map<String, Object> run(String userId) {
        if (!enabled) {
            return Map.of("ok", false, "error", "评估开关关着（agent.eval-enabled=false）");
        }
        List<JsonNode> cases = loadCases();
        List<Map<String, Object>> results = new ArrayList<>();
        int passed = 0;
        for (JsonNode node : cases) {
            String type = node.path("type").asText("choice");
            Map<String, Object> one;
            if ("task".equals(type)) {
                one = runTask(node);
            } else if ("continuity".equals(type)) {
                one = runContinuity(node, userId);
            } else {
                one = runChoice(node, userId);
            }
            if (Boolean.TRUE.equals(one.get("pass"))) {
                passed++;
            }
            results.add(one);
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", true);
        report.put("suite", "agent");
        report.put("total", cases.size());
        report.put("passed", passed);
        report.put("score", cases.isEmpty() ? "0%" : (passed * 100 / cases.size()) + "%");
        report.put("repeat", repeat);
        report.put("results", results);
        log.info("Agent 行为评估完成 {}/{}（每条重复 {} 次）", passed, cases.size(), repeat);
        return report;
    }

    /** 工具选择：只读决策，不执行 */
    private Map<String, Object> runChoice(JsonNode node, String userId) {
        String id = node.path("id").asText("");
        String prompt = node.path("prompt").asText("");
        String expect = node.path("expectTool").asText("");
        List<String> expectAny = new ArrayList<>();
        for (JsonNode alt : node.path("expectAnyTool")) {
            String value = alt.asText("").trim();
            if (!value.isBlank()) {
                expectAny.add(value);
            }
        }
        String forbid = node.path("forbidTool").asText("");
        int pass = 0;
        List<String> calls = new ArrayList<>();
        for (int i = 0; i < repeat; i++) {
            List<String> names = askToolNames(userId, prompt);
            calls.add(names.isEmpty() ? "-" : String.join("+", names));
            boolean ok;
            if (!expectAny.isEmpty()) {
                ok = names.stream().anyMatch(expectAny::contains);
            } else if (!expect.isBlank()) {
                ok = names.contains(expect);
            } else {
                // 期望"不调工具"或"别调某个工具"
                ok = forbid.isBlank() ? names.isEmpty() : !names.contains(forbid);
            }
            if (ok) {
                pass++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("type", "choice");
        result.put("expect", !expectAny.isEmpty() ? String.join(" 或 ", expectAny)
                : (expect.isBlank() ? (forbid.isBlank() ? "不调工具" : "不调 " + forbid) : expect));
        result.put("observed", calls);
        result.put("passCount", pass);
        result.put("pass", pass * 2 > repeat);   // 过半算通过
        return result;
    }

    /** 多轮连续性：给历史 + 追问，看回答是否引用旧信息 */

    /**
     * 任务级用例（2026-10-29）：跑**真实的几轮**（含工具执行），最后看落库结果。
     *
     * <p>为什么需要它：原来的用例要么只测"选哪个工具"（不执行），要么只测"回答里有没有旧信息"。
     * 而 agent 真正的能力是**把一件事办完**——建提醒 → 确认 → 改时间 → 取消，中间任何一步错，
     * 用户看到的就是"它说办了，其实没办"。
     *
     * <p>用例格式：
     * <pre>{"id":"task-reminder","type":"task","turns":["明天下午三点提醒我交表","取消刚才那个提醒"],
     *  "expectReminderAfter":{"turn":1,"contains":"交表"},"expectNoPendingReminderAfterTurn":2}</pre>
     */
    private Map<String, Object> runTask(JsonNode node) {
        String id = node.path("id").asText("");
        String caseUser = "eval-task-" + id;
        List<String> problems = new ArrayList<>();
        List<String> replies = new ArrayList<>();
        if (agentOrchestrator == null) {
            problems.add("orchestrator 未注入");
        } else {
            cleanupTask(caseUser);
            JsonNode turns = node.path("turns");
            int index = 0;
            for (JsonNode turn : turns) {
                index++;
                String text = turn.asText("");
                String reply;
                try {
                    reply = agentOrchestrator.onInboundSync(taskMessage(caseUser, index, text));
                } catch (RuntimeException exception) {
                    problems.add("第" + index + "轮异常：" + exception.getMessage());
                    break;
                }
                replies.add(reply == null ? "" : reply);
                // 每轮之后的期望：提醒是否存在
                JsonNode expectAfter = node.path("expectReminderAfter");
                if (!expectAfter.isMissingNode() && expectAfter.path("turn").asInt(-1) == index) {
                    String contains = expectAfter.path("contains").asText("");
                    long count = pendingReminders(caseUser, contains);
                    if (count <= 0) {
                        problems.add("第" + index + "轮后应有含「" + contains + "」的待执行提醒，实际 0 条");
                    }
                }
                if (node.path("expectNoPendingReminderAfterTurn").asInt(-1) == index) {
                    long count = pendingReminders(caseUser, "");
                    if (count > 0) {
                        problems.add("第" + index + "轮后应没有待执行提醒，实际还有 " + count + " 条");
                    }
                }
            }
            cleanupTask(caseUser);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("type", "task");
        result.put("turns", replies.size());
        result.put("pass", problems.isEmpty());
        if (!problems.isEmpty()) {
            result.put("problems", problems);
            result.put("replies", replies);
        }
        return result;
    }

    private com.liche.qqagent.channel.InboundMessage taskMessage(String userId, int index, String text) {
        return new com.liche.qqagent.channel.InboundMessage(
                "eval-task-" + userId + "-" + index + "-" + System.nanoTime(),
                userId, text, System.currentTimeMillis(), "text", "eval-bot", "qq",
                List.of(), List.of(), "", List.of(), List.of());
    }

    private long pendingReminders(String userId, String contains) {
        if (reminderTaskRepository == null) {
            return 0;
        }
        try {
            return reminderTaskRepository.findByUserIdAndStatus(userId, "PENDING").stream()
                    .filter(task -> contains.isBlank()
                            || (task.getContent() != null && task.getContent().contains(contains)))
                    .count();
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    private void cleanupTask(String userId) {
        if (reminderTaskRepository == null) {
            return;
        }
        try {
            reminderTaskRepository.deleteAll(reminderTaskRepository.findByUserIdOrderByUpdatedAtDesc(userId));
        } catch (RuntimeException ignored) {
            // 清场失败不影响本次结果
        }
    }

    private Map<String, Object> runContinuity(JsonNode node, String userId) {
        String id = node.path("id").asText("");
        String expect = node.path("expectContains").asText("");
        List<String> expectAny = new ArrayList<>();
        for (JsonNode alt : node.path("expectAnyContains")) {
            String value = alt.asText("").trim();
            if (!value.isBlank()) {
                expectAny.add(value);
            }
        }
        List<ChatMessage> base = new ArrayList<>();
        // 连续性只测「历史里的事实能不能被引用」，不测提示词行为：
        // 用真实提示词会让它变成"会不会调记忆工具"，那是另一件事，而且没有工具时模型会把
        // 工具调用语法当正文吐出来（2026-12-11 实测）。保持极简，作为历史处理的回归闸门。
        base.add(SystemMessage.from(MINIMAL_PROMPT));
        for (JsonNode turn : node.path("history")) {
            String role = turn.path("role").asText("user");
            String text = turn.path("text").asText("");
            base.add("assistant".equals(role) ? AiMessage.from(text) : UserMessage.from(text));
        }
        String question = node.path("question").asText("");
        int pass = 0;
        List<String> answers = new ArrayList<>();
        for (int i = 0; i < repeat; i++) {
            List<ChatMessage> messages = new ArrayList<>(base);
            messages.add(UserMessage.from(question));
            String answer = ask(messages, List.of());
            answers.add(clip(answer, 60));
            String lower = answer == null ? "" : answer.toLowerCase(Locale.ROOT);
            boolean ok = !expectAny.isEmpty()
                    ? expectAny.stream().anyMatch(value -> lower.contains(value.toLowerCase(Locale.ROOT)))
                    : lower.contains(expect.toLowerCase(Locale.ROOT));
            if (ok) {
                pass++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("type", "continuity");
        result.put("expect", expect);
        result.put("observed", answers);
        result.put("passCount", pass);
        result.put("pass", pass * 2 > repeat);
        return result;
    }

    /**
     * 问一句，返回模型第一反应里要调的工具名。
     *
     * <p><b>2026-12-11 改</b>：原来用「你是一个中文个人助手」+ 全量工具。那把尺子量不到系统提示词，
     * 也量不到渐进披露与可见性规则——改提示词前后分数可以一模一样。现在走线上同一条装配路径。
     */
    private List<String> askToolNames(String userId, String prompt) {
        ToolDiscovery.reset();
        try {
            List<ChatMessage> messages = List.of(
                    SystemMessage.from(systemPrompt(userId)),
                    UserMessage.from(prompt));
            ChatResponse first = askRaw(messages, assemble(userId));
            List<String> names = toolNames(first);
            // 渐进式披露是**两步**：先 discoverTools 解锁，同一轮再调真工具。
            // 原来评测只取第一次调用，于是"正确行为"反而被判失败（2026-12-11 实测 choice-schedule）。
            if (names.size() == 1 && ToolCatalog.DISCOVER_TOOL.equals(names.get(0)) && discoverToolsTool != null) {
                String query = queryOf(first);
                if (!query.isBlank()) {
                    discoverToolsTool.discoverTools(query);
                    List<String> after = toolNames(askRaw(messages, assemble(userId)));
                    if (!after.isEmpty()) {
                        List<String> merged = new ArrayList<>(names);
                        merged.addAll(after);
                        return merged;
                    }
                }
            }
            return names;
        } finally {
            ToolDiscovery.reset();
        }
    }

    private List<ToolSpecification> assemble(String userId) {
        return toolsetAssembler != null
                ? toolsetAssembler.assemble(userId, TurnScope.ALL)
                : toolRegistry.specificationsOf(null);
    }

    private static List<String> toolNames(ChatResponse response) {
        if (response == null || response.aiMessage() == null
                || !response.aiMessage().hasToolExecutionRequests()) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        response.aiMessage().toolExecutionRequests().forEach(request -> names.add(request.name()));
        return names;
    }

    /** 取 discoverTools 的 query 参数（JSON 里抠出来，避免为一个字段引入 DTO） */
    private static String queryOf(ChatResponse response) {
        if (response == null || response.aiMessage() == null
                || !response.aiMessage().hasToolExecutionRequests()) {
            return "";
        }
        String arguments = response.aiMessage().toolExecutionRequests().get(0).arguments();
        if (arguments == null) {
            return "";
        }
        try {
            JsonNode node = JSON.readTree(arguments);
            return node.path("query").asText("");
        } catch (Exception exception) {
            return "";
        }
    }

    /** 线上用的那段系统提示词（含人设）；取不到人设就只发固定规则 */
    private String systemPrompt(String userId) {
        String persona = "";
        if (userService != null) {
            try {
                var profile = userService.getOrCreate(userId);
                if (profile != null && profile.getPersona() != null) {
                    persona = profile.getPersona();
                }
            } catch (RuntimeException exception) {
                log.debug("评测取人设失败，按空人设处理：{}", exception.getMessage());
            }
        }
        return AgentPromptBuilder.build(persona, List.of(), toolRegistry.retryAttempts());
    }

    private String ask(List<ChatMessage> messages, List<ToolSpecification> specs) {
        ChatResponse response = askRaw(messages, specs);
        if (response == null || response.aiMessage() == null) {
            return "";
        }
        String text = response.aiMessage().text();
        return text == null ? "" : text;
    }

    /** 单次评估调用的硬超时（秒）：卡住的调用不能拖死整轮评测 */
    @org.springframework.beans.factory.annotation.Value("${agent.eval-call-timeout-seconds:120}")
    private int callTimeoutSeconds = 120;

    /** 评测是串行的，一个线程足够；用守护线程，进程退出时不拖住 JVM */
    private static final java.util.concurrent.ExecutorService EVAL_CALL_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "agent-eval-call");
                thread.setDaemon(true);
                return thread;
            });

    /** 两次调用之间的间隔：上游有 30 次/秒的限流，评估连发会撞 429（2026-10-27 实测） */
    @org.springframework.beans.factory.annotation.Value("${agent.eval-call-gap-ms:600}")
    private long callGapMs = 600;

    private ChatResponse askRaw(List<ChatMessage> messages, List<ToolSpecification> specs) {
        ChatResponse response = askRawOnce(messages, specs, 0);
        if (response != null) {
            pause();
        }
        return response;
    }

    private ChatResponse askRawOnce(List<ChatMessage> messages, List<ToolSpecification> specs, int attempt) {
        try {
            ChatRequest.Builder builder = ChatRequest.builder().messages(messages);
            if (specs != null && !specs.isEmpty()) {
                builder.toolSpecifications(specs);
            }
            ChatRequest request = builder.build();
            // **每次调用都要有独立超时**（2026-12-12）：整轮评测是一个 HTTP 请求里的串行循环，
            // 一次模型调用卡住，整个评测就永远不返回（实测挂过 3.5 小时）。这里用独立线程 + get(timeout)
            // 兜住它：超时当作"这次没结果"，继续跑下一条用例。
            java.util.concurrent.CompletableFuture<ChatResponse> pending =
                    java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> LlmScenario.run(LlmScenario.DIALOG, () -> chatModel.chat(request)),
                            EVAL_CALL_EXECUTOR);
            return await(pending);
        } catch (RuntimeException exception) {
            String message = exception.getMessage() == null ? "" : exception.getMessage();
            if (attempt < 2 && (message.contains("429") || message.contains("RATE_LIMITED"))) {
                long waitMs = retryAfterMillis(message);
                log.info("评估撞上限流，等 {} ms 后重试（第 {} 次）", waitMs, attempt + 1);
                sleepQuietly(waitMs);
                return askRawOnce(messages, specs, attempt + 1);
            }
            log.warn("评估调用失败：{}", message);
            return null;
        }
    }

    /** 把 checked 超时/中断/执行异常统一转成 RuntimeException，交给上面那段 429 重试逻辑处理 */
    private ChatResponse await(java.util.concurrent.Future<ChatResponse> pending) {
        try {
            return pending.get(callTimeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException timeout) {
            pending.cancel(true);
            throw new RuntimeException("评估调用超时（" + callTimeoutSeconds + "s）", timeout);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("评估调用被中断", interrupted);
        } catch (java.util.concurrent.ExecutionException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            throw new RuntimeException(cause.getMessage() == null ? cause.toString() : cause.getMessage(), cause);
        }
    }

    private void pause() {
        if (callGapMs > 0) {
            sleepQuietly(callGapMs);
        }
    }

    private static long retryAfterMillis(String message) {
        // 不用正则：从 "retryAfterSeconds":8 里直接抠数字（正则的反斜杠在多层转义里太容易写错）
        int at = message.indexOf("retryAfterSeconds");
        if (at < 0) {
            return 8000L;
        }
        int i = at + "retryAfterSeconds".length();
        while (i < message.length() && !Character.isDigit(message.charAt(i))) {
            i++;
        }
        int start = i;
        while (i < message.length() && Character.isDigit(message.charAt(i))) {
            i++;
        }
        if (i == start) {
            return 8000L;
        }
        try {
            return Math.max(1000L, Long.parseLong(message.substring(start, i)) * 1000L + 500L);
        } catch (NumberFormatException exception) {
            return 8000L;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(Math.max(0L, millis));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private List<JsonNode> loadCases() {
        List<JsonNode> cases = new ArrayList<>();
        try (InputStream in = new ClassPathResource("eval/agent-cases.json").getInputStream()) {
            JsonNode root = JSON.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            root.path("cases").forEach(cases::add);
        } catch (Exception exception) {
            log.warn("读取 agent 评估用例失败：{}", exception.getMessage());
        }
        return cases;
    }

    private static String clip(String text, int max) {
        return com.liche.qqagent.support.Texts.clipFlat(text, max);
    }
}
