package com.zhku.knowledge.web.streaming;

import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.conversation.ConversationRunGuard;
import com.zhku.knowledge.conversation.ConversationState;
import com.zhku.knowledge.conversation.ConversationStore;
import com.zhku.knowledge.web.LocalPreviewConversationFacade;

import java.io.IOException;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;

/**
 * 把一轮完整的会话作答投影为固定 SSE 事件序列。
 *
 * <p>它只调用既有门面并读取快照，不能直接写入存储；否则流式分支会绕过同步接口已有的
 * revision 与路由保护，造成同一消息在两种传输方式下语义不一致。</p>
 */
public final class ConversationStreamProcessor {

    private final LocalPreviewConversationFacade facade;
    private final ConversationStore store;
    private final Clock clock;

    public ConversationStreamProcessor(
            LocalPreviewConversationFacade facade,
            ConversationStore store,
            Clock clock
    ) {
        this.facade = Objects.requireNonNull(facade, "会话门面不能为空");
        this.store = Objects.requireNonNull(store, "会话存储不能为空");
        this.clock = Objects.requireNonNull(clock, "时钟不能为空");
    }

    public void process(UUID sessionId, String message, ConversationStreamWriter writer)
            throws IOException {
        process(sessionId, message, writer, null);
    }

    public void process(UUID sessionId, String message, ConversationStreamWriter writer, AgentRunContext context)
            throws IOException {
        Objects.requireNonNull(sessionId, "会话编号不能为空");
        Objects.requireNonNull(message, "消息不能为空");
        Objects.requireNonNull(writer, "流事件写入器不能为空");

        checkNotStopped(context);
        ConversationStreamEvent accepted = ConversationStreamEvent.accepted(sessionId, currentState(sessionId));
        checkNotStopped(context);
        writer.write("accepted", accepted);
        checkNotStopped(context);
        LocalPreviewConversationFacade.ConversationReply reply = facade.sendMessage(sessionId, message);
        // 作答可能在中断后才返回，快照读取和回复帧都必须重新检查。
        checkNotStopped(context);
        ConversationStreamEvent replied = ConversationStreamEvent.reply(
                sessionId,
                currentState(sessionId),
                reply
        );
        checkNotStopped(context);
        writer.write("reply", replied);
        checkNotStopped(context);
        writer.write("complete", replied);
    }

    ConversationState currentStateOrNull(UUID sessionId) {
        try {
            return currentState(sessionId);
        } catch (RuntimeException exception) {
            // 心跳和错误帧仍可传达传输状态，避免被会话快照的读取故障吞掉。
            return null;
        }
    }

    private static void checkNotStopped(AgentRunContext context) {
        ConversationRunGuard.requireActiveRun();
        if (context != null && (context.isStopRequested() || context.state().isTerminal())) {
            throw new CancellationException("会话运行已停止");
        }
    }

    private ConversationState currentState(UUID sessionId) {
        return store.find(sessionId, clock).state();
    }
}
