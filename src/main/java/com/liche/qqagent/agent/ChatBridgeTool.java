package com.liche.qqagent.agent;

import com.liche.qqagent.tool.AgentToolProvider;
import com.liche.qqagent.tool.NonIdempotentTool;
import com.liche.qqagent.tool.ToolBusinessResult;
import com.liche.qqagent.tool.ToolExecutionClass;
import com.liche.qqagent.tool.ToolExecutionPolicy;
import com.liche.qqagent.tool.ToolStatusService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

/**
 * 两边互通工具（2026-12-16 v7）：让「小汐」像知夏一样，把私聊和群聊连起来。
 *
 * <p>两个动作：
 * <ul>
 *   <li>{@code readChatHistory}：看另一边最近的聊天记录（私聊里看群里 / 群里看私聊；也可显式指定 side）；</li>
 *   <li>{@code sendChatMessage}：往另一边发一条消息（私聊里发到群里 / 群里私聊哥哥）。</li>
 * </ul>
 * 每轮输入里也会自动带上另一边最近几句当背景，所以平时不用为了"知道那边在聊什么"专门调 read；
 * 要细看、或要传话时才用。
 */
@Component
public class ChatBridgeTool implements AgentToolProvider {

    private final ChatBridgeService bridge;
    private final ToolStatusService statusService;

    public ChatBridgeTool(ChatBridgeService bridge, ToolStatusService statusService) {
        this.bridge = bridge;
        this.statusService = statusService;
    }

    @Tool(value = "看另一边最近的聊天记录（私聊/群聊互通）：你在私聊里想看群里刚才聊了什么、或群里想翻私聊，用这个。"
            + "每轮输入已经自动带了另一边最近几句背景，只有要细看/往前多翻时再调。")
    @ToolExecutionPolicy(value = ToolExecutionClass.FAST, allowParallel = true)
    public ToolBusinessResult readChatHistory(
            @P(value = "group=群聊 / private=私聊；省略=另一边", required = false) String side,
            @P(value = "看最近几条（默认 12，最多 30）", required = false) Integer limit) {
        String userId = statusService.requireCurrentUserId();
        return bridge.read(userId, side, limit);
    }

    @Tool(value = "往另一边发一条消息（私聊/群聊互通）：在私聊里想让群里知道/跟姐姐说一句，或在群里想单独跟哥哥说一句，用这个。"
            + "会真的发出去；发完别在原来这边再复述一遍整段。")
    @ToolExecutionPolicy(value = ToolExecutionClass.SLOW_EXTERNAL, hasSideEffect = true,
            retryable = false, allowParallel = false)
    @NonIdempotentTool
    public ToolBusinessResult sendChatMessage(
            @P("group=发到群里 / private=发到私聊") String side,
            @P("要发的那句话（一两句，最多 300 字）") String text) {
        String userId = statusService.requireCurrentUserId();
        return bridge.send(userId, side, text);
    }
}
