package com.tianaiagent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.conversation.adapter.port.SessionAttachmentParser;
import com.tianaiagent.domain.conversation.adapter.repository.SessionAttachmentStore;
import com.tianaiagent.domain.agent.model.valobj.PersonalTool;
import com.tianaiagent.domain.agent.service.ToolCredentialService;
import com.tianaiagent.infrastructure.gateway.document.MineruClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SessionAttachmentConfigurationTest {
    @Test void configuredMineruIsReusedForSessionUploads() {
        var mineru = mock(MineruClient.class);
        var credentials = mock(ToolCredentialService.class);
        when(credentials.resolve("alice", PersonalTool.MINERU)).thenReturn("alice-token");
        when(mineru.withToken("alice-token")).thenReturn(mineru);
        when(mineru.isAvailable()).thenReturn(true);
        when(mineru.parseUpload(any(), any())).thenReturn("OCR text");
        new ApplicationContextRunner().withUserConfiguration(SessionAttachmentConfiguration.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(MineruClient.class, () -> mineru).withBean(ToolCredentialService.class, () -> credentials)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SessionAttachmentParser.class).parse("alice", "scan.pdf", new byte[0]))
                            .isEqualTo("OCR text");
                    verify(mineru).parseUpload(any(), any());
                });
    }

    @Test void loadsIndependentlyWhenKnowledgeBaseAndMcpAreDisabled() {
        new ApplicationContextRunner().withUserConfiguration(SessionAttachmentConfiguration.class)
                .withBean(ObjectMapper.class, ObjectMapper::new).withPropertyValues("doc-mcp.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(SessionAttachmentStore.class)
                        .hasSingleBean(SessionAttachmentParser.class).hasBean("sessionAttachmentExecutor"));
    }
}
