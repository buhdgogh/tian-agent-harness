package com.tianaiagent.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.agent.model.valobj.HarnessConfigVO;
import com.tianaiagent.infrastructure.adapter.port.agent.HarnessOptimizationAdapter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.task.support.TaskExecutorAdapter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class HarnessModelIntegrationTest {
    @Test void publishedConfigurationIsInjectedIntoTheRealGeneralAgentButNotMedicalPrompts() {
        var model = mock(ChatModel.class);
        var prompts = new java.util.ArrayList<Prompt>();
        when(model.call(any(Prompt.class))).thenAnswer(call -> { prompts.add(call.getArgument(0)); return response("hello"); });
        var registry = mock(com.tianaiagent.domain.conversation.adapter.port.ConversationMemoryRegistry.class);
        var memory = mock(org.springframework.ai.chat.memory.ChatMemory.class);
        when(memory.get(anyString())).thenReturn(List.of());
        when(registry.chatMemory(anyString())).thenReturn(memory);
        var layered = mock(com.tianaiagent.domain.conversation.service.LayeredMemoryService.class);
        when(layered.messageWriter(anyString(), anyString(), any())).thenReturn(messages -> {});
        var service = new com.tianaiagent.domain.medical.service.MedicalAgentService(registry,
                mock(com.tianaiagent.domain.medical.service.MedicalSafetyService.class),
                mock(com.tianaiagent.domain.medical.service.IMedicalIntentRoutingService.class), layered,
                new TaskExecutorAdapter(Runnable::run), List.of());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "agentTools",
                (com.tianaiagent.domain.agent.adapter.port.AgentTools) (space, medical) -> List.of());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "dashscopeChatModel", model);
        var revisions = mock(com.tianaiagent.domain.agent.adapter.repository.HarnessRevisionRepository.class);
        var revision = new com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity("v1", "baseline", "now", "ACCEPTED",
                new HarnessConfigVO("已发布的通用执行指引", 8), "test", null);
        when(revisions.read("alice")).thenReturn(com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity.State.initial().put(revision, true));
        var audit = new com.tianaiagent.domain.agent.service.AgentRunAudit(mock(com.tianaiagent.domain.agent.adapter.repository.AgentRunRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(audit, "harnessRevisions", revisions);
        var run = audit.start("alice", "REACT", null);
        com.tianaiagent.domain.agent.service.AgentRunContext.within(run, () -> service.doChat("hi", "session", null, null, false, ""));
        assertThat(prompts.getLast().getSystemMessage().getText()).contains("已发布的通用执行指引");
        com.tianaiagent.domain.agent.service.AgentRunContext.within(run, () -> service.doChat("hi", "session", null, null, true, ""));
        assertThat(prompts.getLast().getSystemMessage().getText()).doesNotContain("已发布的通用执行指引");
    }

    @Test void trialsUseTheRealAgentLoopAndOnlyTheSyntheticLookupTool() {
        var model = mock(ChatModel.class);
        var calls = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getSystemMessage().getText()).contains("按指定格式回答");
            return switch (calls.getAndIncrement()) {
                case 0 -> tool("toolSearchTool", "{\"query\":\"lookupHarnessFixture\"}");
                case 1 -> tool("lookupHarnessFixture", "{\"key\":\"key-one\"}");
                default -> response("value-one");
            };
        });
        var session = adapter(model).open();
        var trial = session.execute(new HarnessConfigVO("按指定格式回答", 8), "查询 key-one，只回答 value", "key-one", "value-one", true);
        assertThat(trial.answer()).isEqualTo("value-one");
        assertThat(trial.toolCalls()).isEqualTo(1);
        assertThat(trial.calls()).isEqualTo(3);
        assertThat(trial.tokens()).isNull();
    }

    @Test void proposalUsesStructuredOutputAndRejectsOutOfBoundsParameters() {
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response("{\"config\":{\"instructions\":\"简洁回答\",\"maxSteps\":8},\"rationale\":\"减少无关输出\"}"));
        var session = adapter(model).open();
        assertThat(session.propose("减少无关输出", HarnessConfigVO.defaults()).config().maxSteps()).isEqualTo(8);
        when(model.call(any(Prompt.class))).thenReturn(response("{\"config\":{\"instructions\":\"\",\"maxSteps\":999},\"rationale\":\"test\"}"));
        assertThatThrownBy(() -> session.propose("test", HarnessConfigVO.defaults())).isInstanceOf(RuntimeException.class);
    }

    @Test void modelFailuresAreNotSwallowedByTheAgentLoop() {
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("network unavailable"));
        assertThatThrownBy(() -> adapter(model).open().execute(HarnessConfigVO.defaults(), "test", null, "test", false))
                .hasMessageContaining("network unavailable");
        verify(model).call(any(Prompt.class));
    }

    @Test void aCallFinishingAfterTheDeadlineCannotBecomeAPassingTrial() {
        var model = mock(ChatModel.class);
        var session = adapter(model).open();
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            org.springframework.test.util.ReflectionTestUtils.setField(session, "deadline", System.nanoTime() - 1);
            return response("OK");
        });
        assertThatThrownBy(() -> session.execute(HarnessConfigVO.defaults(), "只回答 OK", null, "OK", false))
                .hasMessageContaining("超过时间预算");
    }

    @Test void evaluationBudgetsCannotBeRemovedByCandidateInstructions() {
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response("OK"));
        var session = adapter(model).open();
        for (int i = 0; i < 200; i++) {
            assertThat(session.execute(HarnessConfigVO.defaults(), "只回答 OK", null, "OK", false).answer()).isEqualTo("OK");
        }
        assertThatThrownBy(() -> session.execute(HarnessConfigVO.defaults(), "OK", null, "OK", false))
                .isInstanceOf(RuntimeException.class);
        verify(model, times(200)).call(any(Prompt.class));
    }

    private HarnessOptimizationAdapter adapter(ChatModel model) {
        return new HarnessOptimizationAdapter(model, new TaskExecutorAdapter(Runnable::run), new ObjectMapper());
    }
    private static ChatResponse response(String text) { return new ChatResponse(List.of(new Generation(new AssistantMessage(text)))); }
    private static ChatResponse tool(String name, String arguments) {
        var message = new AssistantMessage("", Map.of(), List.of(new AssistantMessage.ToolCall("call-" + name, "function", name, arguments)));
        return new ChatResponse(List.of(new Generation(message)));
    }
}
