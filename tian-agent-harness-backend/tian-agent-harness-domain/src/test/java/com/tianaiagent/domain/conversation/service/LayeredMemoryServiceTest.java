package com.tianaiagent.domain.conversation.service;

import com.tianaiagent.domain.conversation.adapter.port.SemanticMemoryGateway;
import com.tianaiagent.domain.conversation.adapter.repository.ConversationSummaryStore;
import com.tianaiagent.domain.conversation.adapter.repository.UserProfileStore;
import com.tianaiagent.types.exception.McpDisabledException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.time.Duration;
import java.util.ArrayList;
import org.springframework.ai.chat.messages.Message;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class LayeredMemoryServiceTest {
    private final ConversationSummaryStore summaries = mock(ConversationSummaryStore.class);
    private final UserProfileStore profiles = mock(UserProfileStore.class);
    private final SemanticMemoryGateway semantic = mock(SemanticMemoryGateway.class);
    private final ChatMemory recent = mock(ChatMemory.class);
    private final ChatModel model = mock(ChatModel.class);

    @Test
    void attachmentConversationsKeepSummariesLocalAndNeverUpdateSharedProfilesOrSemanticMemory() {
        var attachments = mock(SessionAttachmentService.class);
        when(attachments.privacyMonitor(anyString())).thenReturn(new Object());
        when(attachments.isPrivateConversation("chat1")).thenReturn(true);
        when(recent.get("chat1")).thenReturn(asciiHistory(47_932));
        summaryResponse();
        var service = service(Optional.of(semantic), true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "sessionAttachments", attachments);
        service.scheduleCompaction("medical-agent", "chat1", recent);
        verify(summaries).save(argThat(summary -> summary.memoryKey().equals("medical-agent:chat1")));
        verifyNoInteractions(semantic, profiles);

        when(summaries.find("medical-agent:chat1")).thenReturn(Optional.of(
                new ConversationSummaryStore.Summary("medical-agent:chat1", "附件中的私有信息", List.of(), 2, "now")));
        assertThat(service.context("medical-agent", "chat1", "分析附件")).contains("附件中的私有信息");
        assertThat(service.context("medical-agent", "chat2", "之前上传过什么")).doesNotContain("附件中的私有信息");
        verify(semantic, never()).upsert(anyString(), anyString(), anyString(), anyMap());
        verify(profiles, never()).merge(anyString(), any());
    }

    @Test
    void uploadDuringCompactionCannotExportAttachmentSummaryToSharedMemory() {
        var attachments = mock(SessionAttachmentService.class);
        when(attachments.privacyMonitor(anyString())).thenReturn(new Object());
        var privateSession = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(attachments.isPrivateConversation("chat1")).thenAnswer(ignored -> privateSession.get());
        when(recent.get("chat1")).thenReturn(asciiHistory(47_932));
        when(model.call(any(Prompt.class))).thenAnswer(ignored -> {
            privateSession.set(true);
            return new ChatResponse(List.of(new Generation(new AssistantMessage(
                    "{\"summary\":\"private document result\",\"facts\":{\"occupation\":\"private\"},\"preferences\":{}}"))));
        });
        var service = service(Optional.of(semantic), true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "sessionAttachments", attachments);
        service.scheduleCompaction("medical-agent", "chat1", recent);
        verify(summaries).save(any());
        verify(semantic, never()).upsert(anyString(), anyString(), anyString(), anyMap());
        verify(profiles, never()).merge(anyString(), any());
    }

    @Test
    void restoresExactConversationSummaryWithoutVectorSearchAndFiltersProfileFields() {
        when(summaries.find("medical-agent:chat1")).thenReturn(Optional.of(
                new ConversationSummaryStore.Summary("medical-agent:chat1", "已创建 Maven 工程", List.of(), 8, "2026-01-01T00:00:00Z")));
        when(profiles.find("admin")).thenReturn(Optional.of(new UserProfileStore.Profile(
                Map.of("occupation", "Java 开发", "phone", "隐藏号码"), Map.of("output_format", "Markdown"))));
        var service = service(Optional.empty(), false);
        assertThat(service.context("medical-agent", "chat1", "刚才做了什么"))
                .contains("已创建 Maven 工程", "职业：Java 开发", "输出格式：Markdown").doesNotContain("隐藏号码");
        assertThat(service.context("medical-agent", "chat2", "刚才做了什么")).doesNotContain("已创建 Maven 工程");
        verifyNoInteractions(semantic);
    }

    @Test
    void persistsNewSummaryWhenVectorMemoryIsDisabled() {
        when(recent.get("chat1")).thenReturn(asciiHistory(47_932));
        summaryResponse();
        service(Optional.empty(), false).scheduleCompaction("medical-agent", "chat1", recent);
        verify(summaries).save(argThat(summary -> summary.memoryKey().equals("medical-agent:chat1")
                && summary.summary().equals("任务进度摘要") && summary.sourceMessageCount() == 2));
        verifyNoInteractions(semantic);
    }

    @Test
    void compactsAtBudgetAndRecallsOnlyMatchingAccountAndSpace() {
        String first = "u-alice--kb-general--first";
        String namespace = "medical-agent:alice:general";
        when(recent.get(first)).thenReturn(List.of(new UserMessage("我是 Java 初学者，请用中文回答" + "说明".repeat(4000)),
                new AssistantMessage("我们可以从集合开始")));
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("""
                {"summary":"用户在学习 Java 集合","facts":{"skill_level":"Java 初学者","phone":"should be ignored"},
                 "preferences":{"language":"中文"}}
                """)))));
        var service = service(Optional.of(semantic), true);

        service.scheduleCompaction("medical-agent", first, recent);
        var profile = new UserProfileStore.Profile(Map.of("skill_level", "Java 初学者"), Map.of("language", "中文"));
        verify(profiles).merge("alice", profile);
        verify(semantic).upsert(eq(namespace), startsWith("summary_"), eq("用户在学习 Java 集合"), anyMap());

        when(profiles.find("alice")).thenReturn(Optional.of(profile));
        when(semantic.search(namespace, "接着学什么", 3)).thenReturn(List.of(
                new SemanticMemoryGateway.Match("id1", namespace, "用户在学习 Java 集合", Map.of(), 0.85),
                new SemanticMemoryGateway.Match("id2", "medical-agent:bob:general", "别人的历史", Map.of(), 0.99),
                new SemanticMemoryGateway.Match("id3", namespace, "低相关历史", Map.of(), 0.1)));
        assertThat(service.context("medical-agent", "u-alice--kb-general--second", "接着学什么"))
                .contains("用户在学习 Java 集合", "Java 初学者", "中文").doesNotContain("别人的历史", "低相关历史");
        assertThat(service.context("medical-agent", "u-alice--kb-private--second", "接着学什么"))
                .contains("Java 初学者").doesNotContain("用户在学习 Java 集合");
        verify(semantic).search("medical-agent:alice:private", "接着学什么", 3);
    }

    @Test
    void deletesOnlyTheConversationVectorAndPreservesTheAccountProfile() {
        var service = service(Optional.of(semantic), true);
        service.deleteConversation("medical-agent", "chat1", recent);

        var order = inOrder(semantic, summaries, recent);
        order.verify(semantic).delete(eq("medical-agent:admin:"), startsWith("summary_"));
        order.verify(semantic).delete("medical-agent:chat1");
        order.verify(summaries).delete("medical-agent:chat1");
        order.verify(recent).clear("chat1");
        verifyNoInteractions(profiles);
    }

    @Test
    void preservesOtherStoresWhenVectorDeleteFailsAndAllowsRetry() {
        doThrow(new IllegalStateException("vector unavailable")).doNothing()
                .when(semantic).delete(eq("medical-agent:admin:"), anyString());
        var service = service(Optional.of(semantic), true);

        assertThatThrownBy(() -> service.deleteConversation("medical-agent", "chat1", recent))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(summaries, recent);

        service.deleteConversation("medical-agent", "chat1", recent);
        verify(summaries).delete("medical-agent:chat1");
        verify(recent).clear("chat1");
    }

    @Test
    void rejectsIncompleteDeletionIfMilvusIsUnavailable() {
        assertThatThrownBy(() -> service(Optional.empty(), true).deleteConversation("medical-advisor", "chat2", recent))
                .isInstanceOf(McpDisabledException.class);
        verifyNoInteractions(summaries, recent);
    }

    @Test
    void shortTurnsUpdateTheWindowWithoutCallingTheSummarizer() {
        liveMemory(List.of());
        var write = service(Optional.of(semantic), true).completedTurnWriter("medical-agent", "chat1", recent);
        for (int i = 0; i < 10; i++) write.accept("问题 " + i, "简短回答");
        verify(recent, times(10)).add(eq("chat1"), anyList());
        assertThat(recent.get("chat1")).hasSize(20);
        verify(model, never()).call(any(Prompt.class));
        verifyNoInteractions(semantic, profiles);
    }

    @Test
    void startsAtTwelveThousandEstimatedTokensAndDoesNotResummarizeOldMessages() {
        when(recent.get("chat1")).thenReturn(asciiHistory(47_928)); // 11,999 including message overhead
        var service = service(Optional.of(semantic), true);
        service.scheduleCompaction("medical-agent", "chat1", recent);
        verify(model, never()).call(any(Prompt.class));

        // A new instance represents loading an existing conversation at the boundary.
        when(recent.get("chat1")).thenReturn(asciiHistory(47_932)); // exactly 12,000
        summaryResponse();
        service = service(Optional.of(semantic), true);
        service.scheduleCompaction("medical-agent", "chat1", recent);
        for (int i = 0; i < 10; i++) service.scheduleCompaction("medical-agent", "chat1", recent);
        service.completedTurnWriter("medical-agent", "chat1", recent).accept("还有一个问题", "简短回答");
        verify(model, times(1)).call(any(Prompt.class));
        verify(semantic, times(1)).upsert(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void messagePressureTriggersBeforeTheWindowOverflowsAndResetsAfterSuccess() {
        liveMemory(List.of());
        summaryResponse();
        var write = service(Optional.of(semantic), true).completedTurnWriter("medical-agent", "chat1", recent);
        for (int i = 0; i < 74; i++) write.accept("q", "a");
        verify(model, never()).call(any(Prompt.class));
        write.accept("q", "a"); // 150 messages, well below the token threshold
        verify(model, times(1)).call(any(Prompt.class));
        for (int i = 0; i < 74; i++) write.accept("q", "a");
        assertThat(recent.get("chat1")).hasSize(200);
        verify(model, times(1)).call(any(Prompt.class));
        write.accept("q", "a");
        verify(model, times(2)).call(any(Prompt.class));
    }

    @Test
    void failedSummariesDoNotRetryOnEveryMessage() {
        liveMemory(asciiHistory(47_932));
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("unavailable"));
        var service = service(Optional.of(semantic), true);
        service.scheduleCompaction("medical-agent", "chat1", recent);
        for (int i = 0; i < 10; i++) {
            service.completedTurnWriter("medical-agent", "chat1", recent).accept("q", "a");
        }
        verify(model, times(1)).call(any(Prompt.class));
        verify(semantic, never()).upsert(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void concurrentSchedulingQueuesOnlyOneSummary() {
        when(recent.get("chat1")).thenReturn(asciiHistory(47_932));
        summaryResponse();
        var queued = new ArrayList<Runnable>();
        var service = new LayeredMemoryService(Optional.of(summaries), Optional.of(profiles), Optional.of(semantic), model,
                queued::add, true, 16_000, 0.75, 200, Duration.ofSeconds(60), 3, 0.4);
        for (int i = 0; i < 10; i++) service.scheduleCompaction("medical-agent", "chat1", recent);
        assertThat(queued).hasSize(1);
        verify(model, never()).call(any(Prompt.class));
        queued.getFirst().run();
        verify(model, times(1)).call(any(Prompt.class));
    }

    @Test
    void disabledSemanticMemoryDoesNotBypassTheBudgetForProfileUpdates() {
        liveMemory(List.of());
        var write = service(Optional.empty(), false).completedTurnWriter("medical-agent", "chat1", recent);
        write.accept("请用中文回答", "好的");
        verify(model, never()).call(any(Prompt.class));
        verifyNoInteractions(profiles);
    }

    private List<Message> asciiHistory(int chars) {
        return List.of(new UserMessage("x".repeat(chars)), new AssistantMessage("done"));
    }

    private void summaryResponse() {
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(
                "{\"summary\":\"任务进度摘要\",\"facts\":{},\"preferences\":{}}")))));
    }

    private void liveMemory(List<Message> initial) {
        var messages = new ArrayList<>(initial);
        when(recent.get(anyString())).thenAnswer(invocation -> List.copyOf(messages));
        doAnswer(invocation -> {
            messages.addAll(invocation.<List<Message>>getArgument(1));
            if (messages.size() > 200) messages.subList(0, messages.size() - 200).clear();
            return null;
        }).when(recent).add(anyString(), anyList());
    }

    private LayeredMemoryService service(Optional<SemanticMemoryGateway> gateway, boolean enabled) {
        return new LayeredMemoryService(Optional.of(summaries), Optional.of(profiles), gateway, model,
                Runnable::run, enabled, 16_000, 0.75, 200, Duration.ofSeconds(60), 3, 0.4);
    }
}
