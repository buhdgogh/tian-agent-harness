package com.tianaiagent.domain.agent.service.middleware;

import com.tianaiagent.domain.agent.service.AgentRunAudit;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

/** One physical model attempt. Retry and failover remain owned by the router. */
public interface ModelMiddleware extends Ordered {
    @Override default int getOrder() { return 0; }
    default ChatResponse call(Invocation invocation, Call next) { return next.call(invocation); }
    default Flux<ChatResponse> stream(Invocation invocation, Stream next) { return next.stream(invocation); }

    @FunctionalInterface interface Call { ChatResponse call(Invocation invocation); }
    @FunctionalInterface interface Stream { Flux<ChatResponse> stream(Invocation invocation); }
    record Invocation(Prompt prompt, String provider, String model, ChatOptions defaults, AgentRunAudit.Run run) {
        public Invocation withPrompt(Prompt prompt) { return new Invocation(prompt, provider, model, defaults, run); }
        public Invocation withRun(AgentRunAudit.Run run) { return new Invocation(prompt, provider, model, defaults, run); }
    }
}
