package com.tianaiagent.infrastructure.gateway.model;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingType;
import com.tianaiagent.types.exception.ModelUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PromptBudgetGuardTest {
    @Test
    void recordsPreflightMetricsWithoutPromptTextOrDoubleCountingBillableTokens() {
        var repository = mock(com.tianaiagent.domain.agent.adapter.repository.AgentRunRepository.class);
        var audit = new com.tianaiagent.domain.agent.service.AgentRunAudit(repository);
        var run = audit.start("admin", "TEST", null);
        guard(1000, 100).prepare("p", "m", new Prompt("PRIVATE_PROMPT_VALUE"), null, run);
        run.finish("COMPLETED");
        var capture = org.mockito.ArgumentCaptor.forClass(com.tianaiagent.domain.agent.model.entity.AgentRun.class);
        verify(repository).save(capture.capture());
        var saved = capture.getValue();
        assertThat(saved.summary().inputTokens()).isNull();
        assertThat(saved.events()).hasSize(1);
        var event = saved.events().getFirst();
        assertThat(event.kind()).isEqualTo("CONTEXT");
        assertThat(event.argumentDigest()).contains("inputBefore", "inputAfter", "inputLimit", "cacheHits")
                .doesNotContain("PRIVATE_PROMPT_VALUE");
    }

    private PromptBudgetGuard guard(int window, int output) {
        return new PromptBudgetGuard(new PromptBudgetGuard.Limits(window, output, "cl100k_base"), Map.of(), .8, 16, 100);
    }

    @Test
    void countsWithBpeAndCachesUnchangedTextAndTokenizerSeparately() {
        var guard = guard(1000, 100);
        String text = "你好，世界。Code: for (int i = 0; i < 100; i++) {}";
        assertThat(guard.tokens("cl100k_base", text)).isEqualTo(Encodings.newLazyEncodingRegistry()
                .getEncoding(EncodingType.CL100K_BASE).countTokensOrdinary(text));
        long misses = guard.cacheMisses();
        guard.tokens("cl100k_base", text);
        assertThat(guard.cacheMisses()).isEqualTo(misses);
        assertThat(guard.cacheHits()).isGreaterThan(0);
        guard.tokens("o200k_base", text);
        assertThat(guard.cacheMisses()).isEqualTo(misses + 1);
        guard.tokens("cl100k_base", text + "changed");
        assertThat(guard.cacheMisses()).isEqualTo(misses + 2);
    }

    @Test
    void appendingOneMessageDoesNotRetokenizeTheOldPrefix() {
        var guard = guard(1000, 100);
        var system = new SystemMessage("你是助手");
        var question = new UserMessage("创建 Maven 工程");
        guard.prepare("p", "m", new Prompt(List.of(system, question)), null, null);
        long misses = guard.cacheMisses();
        guard.prepare("p", "m", new Prompt(List.of(system, question, new AssistantMessage("完成"))), null, null);
        assertThat(guard.cacheMisses()).isEqualTo(misses + 1);
    }

    @Test
    void trimsWholeOldTurnsAndPreservesSystemAndCurrentToolChainWithoutMutatingHistory() {
        var guard = guard(300, 40);
        var system = new SystemMessage("保留系统规则");
        var current = new UserMessage("继续处理当前问题");
        var call = new AssistantMessage("", Map.of(), List.of(new AssistantMessage.ToolCall("call-1", "function", "read", "{}")));
        var result = new ToolResponseMessage(List.of(new ToolResponseMessage.ToolResponse("call-1", "read", "small result")));
        var original = new Prompt(List.of(system, new UserMessage("old ".repeat(1000)), new AssistantMessage("old reply"), current, call, result));
        var prepared = guard.prepare("p", "m", original, null, null);
        assertThat(prepared.getInstructions()).containsExactly(system, current, call, result);
        assertThat(original.getInstructions()).hasSize(6);
    }

    @Test
    void rejectsOversizedCurrentInputBeforeEitherSyncOrStreamTransport() {
        var model = mock(ChatModel.class);
        var router = new RoutedChatModel(List.of(new RoutedChatModel.Target("p", "m", 0, model)),
                Duration.ofSeconds(1), Duration.ZERO, guard(200, 40));
        var large = new Prompt("CURRENT_SECRET " + "large data ".repeat(1000));
        assertThatThrownBy(() -> router.call(large)).isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("超过模型输入预算").hasMessageNotContaining("CURRENT_SECRET");
        assertThatThrownBy(() -> router.stream(large).blockLast()).isInstanceOf(ModelUnavailableException.class);
        verify(model, never()).call(any(Prompt.class));
        verify(model, never()).stream(any(Prompt.class));
    }

    @Test
    void toolSchemasToolResultsAndRequestedOutputAllConsumeBudget() {
        var guard = guard(250, 40);
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name("read")
                .description("tool definition ".repeat(500)).inputSchema("{}").build());
        var withTools = new Prompt("short", ToolCallingChatOptions.builder().toolCallbacks(callback).build());
        assertThatThrownBy(() -> guard.prepare("p", "m", withTools, null, null)).isInstanceOf(ModelUnavailableException.class);
        var highOutput = new Prompt("short", ToolCallingChatOptions.builder().maxTokens(240).build());
        assertThatThrownBy(() -> guard.prepare("p", "m", highOutput, null, null)).isInstanceOf(ModelUnavailableException.class);
        var withToolResult = new Prompt(List.of(new UserMessage("short"), new ToolResponseMessage(List.of(
                new ToolResponseMessage.ToolResponse("id", "read", "huge result ".repeat(1000))))));
        assertThatThrownBy(() -> guard.prepare("p", "m", withToolResult, null, null)).isInstanceOf(ModelUnavailableException.class);
    }

    @Test
    void honorsPerModelWindowsAndRechecksEachFallbackWithoutPermanentlyTrimming() {
        var first = mock(ChatModel.class);
        var backup = mock(ChatModel.class);
        var limits = new PromptBudgetGuard(new PromptBudgetGuard.Limits(300, 40, "cl100k_base"),
                Map.of("large-model", new PromptBudgetGuard.Limits(10000, 40, "o200k_base")), .8, 16, 100);
        when(first.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertThat(prompt.getInstructions()).hasSize(1);
            throw new org.springframework.web.client.RestClientResponseException("retry", 503, "Unavailable", null, null, null);
        });
        var response = new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
        when(backup.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertThat(prompt.getInstructions()).hasSize(3);
            return response;
        });
        var router = new RoutedChatModel(List.of(new RoutedChatModel.Target("first", "small-model", 0, first),
                new RoutedChatModel.Target("backup", "large-model", 1, backup)), Duration.ofSeconds(1), Duration.ZERO, limits);
        var prompt = new Prompt(List.of(new UserMessage("old ".repeat(1000)), new AssistantMessage("old reply"), new UserMessage("latest")));
        assertThat(router.call(prompt)).isSameAs(response);
    }
}
