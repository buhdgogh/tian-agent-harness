package com.tianaiagent.domain.agent.service;

import com.tianaiagent.domain.agent.adapter.port.StreamOutput;
import com.tianaiagent.domain.agent.model.valobj.AgentState;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BaseAgentContextTest {
    @Test void requestContextIsVisibleButNotWrittenBack() throws Exception { verifyContext(false); }
    @Test void streamingContextIsVisibleButNotWrittenBack() throws Exception { verifyContext(true); }

    private void verifyContext(boolean streaming) throws Exception {
        ChatMemory memory = mock(ChatMemory.class);
        when(memory.get("conversation")).thenReturn(List.of(new UserMessage("旧问题"), new AssistantMessage("旧回答")));
        var persisted = new ArrayList<Message>();
        var agent = new BaseAgent() {
            @Override public String step() {
                assertEquals(List.of("旧问题", "旧回答", "桌面历史补充", "最新问题"),
                        getMessageList().stream().map(Message::getText).toList());
                getMessageList().add(new AssistantMessage("最新回答"));
                setState(AgentState.FINISHED);
                return "最新回答";
            }
        };
        agent.setChatId("conversation");
        agent.setChatMemory(memory);
        agent.setHistoryWriter(persisted::addAll);
        agent.setSupplementalHistory(List.of(new UserMessage("桌面历史补充")));
        if (streaming) {
            var done = new CountDownLatch(1);
            var failure = new AtomicReference<Throwable>();
            agent.runStream("最新问题", new StreamOutput() {
                @Override public void send(String step) {}
                @Override public void complete() { done.countDown(); }
                @Override public void fail(Throwable error) { failure.set(error); done.countDown(); }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertNull(failure.get());
        } else agent.run("最新问题");
        assertEquals(List.of("最新问题", "最新回答"), persisted.stream().map(Message::getText).toList());
    }
}
