package com.tianaiagent.domain.agent.service.advisor;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.model.ChatModel;
import reactor.core.publisher.Flux;

/** Client request lifecycle only; never log prompts, responses or exception details. */
@Slf4j
public final class ModelLoggingAdvisor implements CallAdvisor, StreamAdvisor {
    private static final ModelLoggingAdvisor INSTANCE = new ModelLoggingAdvisor();

    private ModelLoggingAdvisor() {}

    /** Shared registration for production and evaluation, preserving caller-specific advisors. */
    public static ChatClient.Builder builder(ChatModel model) {
        return ChatClient.builder(model).defaultAdvisors(INSTANCE);
    }

    @Override public String getName() { return getClass().getSimpleName(); }
    @Override public int getOrder() { return HIGHEST_PRECEDENCE; }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        log.info("AI request started (content redacted)");
        try {
            var response = chain.nextCall(request);
            completed();
            return response;
        } catch (RuntimeException failure) {
            log.warn("AI request failed (content redacted)");
            throw failure;
        }
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.defer(() -> {
            log.info("AI request started (content redacted)");
            return Flux.defer(() -> chain.nextStream(request))
                    .doOnComplete(this::completed)
                    .doOnCancel(() -> log.info("AI request cancelled (content redacted)"))
                    .doOnError(ignored -> log.warn("AI request failed (content redacted)"));
        });
    }

    private void completed() {
        log.info("AI response completed (content redacted)");
    }
}
