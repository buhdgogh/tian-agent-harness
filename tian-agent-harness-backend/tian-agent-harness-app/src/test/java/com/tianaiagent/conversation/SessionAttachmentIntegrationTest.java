package com.tianaiagent.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.conversation.service.ConversationScope;
import com.tianaiagent.domain.conversation.service.SessionAttachmentService;
import com.tianaiagent.domain.conversation.adapter.port.SessionAttachmentParser;
import com.tianaiagent.infrastructure.adapter.repository.conversation.FileSessionAttachmentStore;
import com.tianaiagent.infrastructure.gateway.document.SessionTikaParser;
import com.tianaiagent.trigger.http.SessionAttachmentController;
import com.tianaiagent.trigger.security.RequestIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SessionAttachmentIntegrationTest {
    @TempDir Path temporary;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String first = ConversationScope.storageId("alice", "first", "general");
    private final String second = ConversationScope.storageId("alice", "second", "general");
    private FileSessionAttachmentStore store() { return new FileSessionAttachmentStore(temporary.resolve("session-attachments"), mapper); }
    private SessionAttachmentService service(Executor executor, SessionAttachmentParser parser) {
        return new SessionAttachmentService(store(), parser, executor, 1024, 2);
    }
    private ByteArrayInputStream contents(String text) { return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)); }

    @Test void keepsOriginalAndParsedTextSeparateFromKnowledgeAndOtherSessions() throws Exception {
        var service = service(Runnable::run, new SessionTikaParser());
        var file = service.upload(first, "report.txt", contents("Session secret: revenue is 12345."));
        assertThat(file.status()).isEqualTo("READY");
        assertThat(service.context(first)).contains("12345", file.id());
        assertThat(service.context(second)).isEmpty();
        assertThat(service.list(ConversationScope.storageId("bob", "first", "general"))).isEmpty();
        assertThat(service.context(ConversationScope.storageId("alice", "first", "medical"))).isEmpty();
        assertThat(service.original(first, file.id())).asString(StandardCharsets.UTF_8).contains("12345");
        try (var paths = Files.list(temporary)) {
            assertThat(paths.map(path -> path.getFileName().toString())).containsExactly("session-attachments");
        }
    }

    @Test void toolAccessCannotEscapeTheBoundConversationAndSupportsReadingBeyondPreview() throws Exception {
        String text = "a".repeat(2400) + "target-value";
        var service = service(Runnable::run, (name, bytes) -> text);
        var file = service.upload(first, "report.txt", contents("raw"));
        var other = service.upload(second, "other.txt", contents("raw"));
        assertThat(service.context(first)).doesNotContain("target-value");
        var read = List.of(service.tools(first)).stream()
                .filter(tool -> tool.getToolDefinition().name().equals("readSessionAttachment")).findFirst().orElseThrow();
        var output = mapper.readTree(read.call(mapper.writeValueAsString(java.util.Map.of(
                "attachmentId", file.id(), "offset", 2390, "length", 100))));
        assertThat(output.path("text").asText()).contains("target-value");
        assertThat(output.path("nextOffset").asInt()).isEqualTo(text.length());
        assertThatThrownBy(() -> read.call(mapper.writeValueAsString(java.util.Map.of(
                "attachmentId", other.id(), "offset", 0, "length", 100)))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> service.original(second, file.id()))
                .isInstanceOf(SessionAttachmentService.AttachmentNotFoundException.class);
    }

    @Test void deletedQueuedFilesCannotBeResurrectedAndKeepPrivacyMarker() throws Exception {
        var queued = new ArrayList<Runnable>();
        var service = service(queued::add, (name, bytes) -> "parsed secret");
        var file = service.upload(first, "report.txt", contents("raw"));
        assertThat(file.status()).isEqualTo("PARSING");
        service.delete(first, file.id());
        queued.getFirst().run();
        assertThat(service.list(first)).isEmpty();
        assertThat(service.isPrivateConversation(first)).isTrue();
        assertThat(service.context(first)).isEmpty();
        assertThat(service.isPrivateConversation(second)).isFalse();
    }

    @Test void deletingDuringParsingDoesNotRestoreTheFile() throws Exception {
        var queued = new ArrayList<Runnable>();
        var store = store();
        var service = new SessionAttachmentService(store, (name, bytes) -> {
            store.clear(first);
            return "late result";
        }, queued::add, 1024, 2);
        service.upload(first, "report.txt", contents("raw"));
        queued.getFirst().run();
        assertThat(store.list(first)).isEmpty();
        assertThat(store.isPrivate(first)).isTrue();
    }

    @Test void rejectsOversizedEmptyUnsafeAndUnsupportedUploadsAndLimitsFileCount() throws Exception {
        var service = service(Runnable::run, (name, bytes) -> "parsed");
        assertThatThrownBy(() -> service.upload(first, "report.txt", contents("x".repeat(1025))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.upload(first, "report.txt", contents(""))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.upload(first, "../report.txt", contents("raw"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.upload(first, "script.exe", contents("raw"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(service.list(first)).isEmpty();
        service.upload(first, "report.txt", contents("raw"));
        service.upload(first, "report.txt", contents("raw"));
        assertThatThrownBy(() -> service.upload(first, "report.txt", contents("raw"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void restartMarksInterruptedParsesFailedAndPreservesReadyFiles() throws Exception {
        var queued = new ArrayList<Runnable>();
        var service = service(queued::add, (name, bytes) -> "parsed");
        var pending = service.upload(first, "pending.txt", contents("raw"));
        var ready = service(Runnable::run, (name, bytes) -> "retained").upload(second, "ready.txt", contents("raw"));
        store().recoverPending();
        assertThat(service.require(first, pending.id()).status()).isEqualTo("FAILED");
        assertThat(service.context(second)).contains("retained", ready.id());
        assertThat(service.isPrivateConversation(first)).isTrue();
    }

    @Test void parserAndQueueFailuresRemainVisibleToTheUser() throws Exception {
        var service = service(Runnable::run, (name, bytes) -> { throw new IllegalStateException("internal secret path"); });
        var file = service.upload(first, "report.pdf", contents("broken"));
        assertThat(file.status()).isEqualTo("FAILED");
        assertThat(file.error()).doesNotContain("internal secret path");
        var rejected = service(command -> { throw new RejectedExecutionException(); }, (name, bytes) -> "unused");
        var secondFile = rejected.upload(second, "report.txt", contents("raw"));
        assertThat(secondFile.status()).isEqualTo("FAILED");
        assertThat(secondFile.error()).contains("队列");
        var sanitized = service(Runnable::run, (name, bytes) -> {
            throw new SessionAttachmentParser.ParsingException("MinerU 鉴权失败（HTTP 401）", new IllegalStateException("secret"));
        }).upload(second, "scan.pdf", contents("raw"));
        assertThat(sanitized.error()).contains("HTTP 401").doesNotContain("secret");
    }

    @Test void httpUploadListDownloadAndDeleteAreScopedToTheAuthenticatedUserAndSession() throws Exception {
        var parser = spy(new SessionTikaParser());
        var service = service(Runnable::run, parser);
        var mvc = MockMvcBuilders.standaloneSetup(new SessionAttachmentController(service)).build();
        var alice = new RequestIdentity("alice", RequestIdentity.Role.USER);
        var bob = new RequestIdentity("bob", RequestIdentity.Role.USER);
        String response = mvc.perform(multipart("/ai/sessions/first/attachments")
                        .file(new MockMultipartFile("file", "report.txt", "text/plain", "session secret".getBytes(StandardCharsets.UTF_8)))
                        .requestAttr(RequestIdentity.ATTRIBUTE, alice))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("READY"))
                .andReturn().getResponse().getContentAsString();
        String id = mapper.readTree(response).path("id").asText();
        verify(parser).parse(eq("alice"), eq("report.txt"), any(byte[].class));
        mvc.perform(get("/ai/sessions/first/attachments").requestAttr(RequestIdentity.ATTRIBUTE, alice))
                .andExpect(jsonPath("$[0].id").value(id));
        mvc.perform(get("/ai/sessions/second/attachments").requestAttr(RequestIdentity.ATTRIBUTE, alice))
                .andExpect(content().json("[]"));
        mvc.perform(get("/ai/sessions/first/attachments/{id}", id).requestAttr(RequestIdentity.ATTRIBUTE, bob))
                .andExpect(status().isNotFound());
        mvc.perform(get("/ai/sessions/first/attachments/{id}", id).requestAttr(RequestIdentity.ATTRIBUTE, alice))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string("session secret"));
        mvc.perform(delete("/ai/sessions/first/attachments/{id}", id).requestAttr(RequestIdentity.ATTRIBUTE, alice))
                .andExpect(status().isNoContent());
        assertThat(service.list(first)).isEmpty();
    }

    @Test void normalAndStreamingChatsReceiveOnlyTheirOwnAttachmentsWithoutChangingTheUserMessage() throws Exception {
        var attachments = service(Runnable::run, (name, bytes) -> "PRIVATE_DOCUMENT_781");
        attachments.upload(first, "private.txt", contents("raw"));
        var registry = mock(com.tianaiagent.domain.conversation.adapter.port.ConversationMemoryRegistry.class);
        var memories = new java.util.HashMap<String, List<org.springframework.ai.chat.messages.Message>>();
        var memory = new org.springframework.ai.chat.memory.ChatMemory() {
            @Override public void add(String id, List<org.springframework.ai.chat.messages.Message> messages) {
                memories.computeIfAbsent(id, ignored -> new ArrayList<>()).addAll(messages);
            }
            @Override public List<org.springframework.ai.chat.messages.Message> get(String id) {
                return List.copyOf(memories.getOrDefault(id, List.of()));
            }
            @Override public void clear(String id) { memories.remove(id); }
        };
        when(registry.chatMemory(anyString())).thenReturn(memory);
        var model = mock(org.springframework.ai.chat.model.ChatModel.class);
        var prompts = new ArrayList<org.springframework.ai.chat.prompt.Prompt>();
        java.util.function.Function<org.springframework.ai.chat.prompt.Prompt, org.springframework.ai.chat.model.ChatResponse> answer = prompt -> {
            prompts.add(prompt);
            return new org.springframework.ai.chat.model.ChatResponse(List.of(new org.springframework.ai.chat.model.Generation(
                    new org.springframework.ai.chat.messages.AssistantMessage("analysis complete"))));
        };
        when(model.call(any(org.springframework.ai.chat.prompt.Prompt.class))).thenAnswer(call -> answer.apply(call.getArgument(0)));
        when(model.stream(any(org.springframework.ai.chat.prompt.Prompt.class))).thenAnswer(call -> reactor.core.publisher.Flux.just(answer.apply(call.getArgument(0))));
        var knowledge = mock(com.tianaiagent.domain.knowledge.service.KnowledgeBaseService.class);
        when(knowledge.contextForChat(isNull(), anyString(), eq(false))).thenReturn("");
        var advisor = new com.tianaiagent.domain.medical.service.MedicalAdvisorService(model, registry,
                new com.tianaiagent.domain.medical.service.MedicalSafetyService(), knowledge, mapper,
                mock(com.tianaiagent.domain.medical.adapter.port.IMedicalQueryRewritePort.class),
                mock(com.tianaiagent.domain.conversation.service.LayeredMemoryService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(advisor, "sessionAttachments", attachments);
        advisor.doChat("分析附件", first, null, false);
        assertThat(prompts.getLast().getSystemMessage().getText()).contains("PRIVATE_DOCUMENT_781", "private.txt");
        assertThat(memory.get(first).stream().filter(message -> message instanceof org.springframework.ai.chat.messages.UserMessage)
                .map(org.springframework.ai.chat.messages.Message::getText)).containsExactly("分析附件");
        advisor.doChatByStream("继续分析", first, null, false).collectList().block();
        assertThat(prompts.getLast().getSystemMessage().getText()).contains("PRIVATE_DOCUMENT_781");
        advisor.doChat("之前上传了什么？", second, null, false);
        assertThat(prompts.getLast().getInstructions().stream().map(org.springframework.ai.chat.messages.Message::getText))
                .noneMatch(text -> text.contains("PRIVATE_DOCUMENT_781") || text.contains("private.txt"));
    }
}
