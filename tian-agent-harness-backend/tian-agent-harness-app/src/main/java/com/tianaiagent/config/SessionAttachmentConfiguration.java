package com.tianaiagent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.conversation.adapter.port.SessionAttachmentParser;
import com.tianaiagent.domain.conversation.adapter.repository.SessionAttachmentStore;
import com.tianaiagent.infrastructure.adapter.repository.conversation.FileSessionAttachmentStore;
import com.tianaiagent.infrastructure.gateway.document.SessionTikaParser;
import com.tianaiagent.infrastructure.gateway.document.MineruClient;
import com.tianaiagent.infrastructure.adapter.port.conversation.SessionAttachmentDocumentParser;
import com.tianaiagent.domain.agent.service.ToolCredentialService;
import org.springframework.beans.factory.ObjectProvider;
import com.tianaiagent.types.storage.FileConstant;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.nio.file.Path;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration(proxyBeanMethods = false)
public class SessionAttachmentConfiguration {
    @Bean SessionAttachmentStore sessionAttachmentStore(ObjectMapper mapper) {
        return new FileSessionAttachmentStore(Path.of(FileConstant.FILE_SAVE_DIR, "session-attachments"), mapper);
    }
    @Bean SessionAttachmentParser sessionAttachmentParser(ObjectProvider<MineruClient> mineru,
            ObjectProvider<ToolCredentialService> credentials) {
        return new SessionAttachmentDocumentParser(mineru.getIfAvailable(), credentials.getIfAvailable(), new SessionTikaParser());
    }
    @Bean("sessionAttachmentExecutor") AsyncTaskExecutor sessionAttachmentExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("session-attachment-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
