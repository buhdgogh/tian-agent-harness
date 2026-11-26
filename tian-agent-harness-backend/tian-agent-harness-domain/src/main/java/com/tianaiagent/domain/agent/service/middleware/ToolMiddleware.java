package com.tianaiagent.domain.agent.service.middleware;

import com.tianaiagent.domain.agent.service.AgentRunAudit;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.Ordered;

@FunctionalInterface
public interface ToolMiddleware extends Ordered {
    @Override default int getOrder() { return 0; }
    Result invoke(Invocation invocation, Call next);

    @FunctionalInterface interface Call { Result invoke(Invocation invocation); }
    record Invocation(ToolCallback callback, String arguments, ToolContext toolContext, boolean contextual,
                      long timeoutSeconds, AgentRunAudit.Run run) {
        public Invocation withArguments(String arguments) {
            return new Invocation(callback, arguments, toolContext, contextual, timeoutSeconds, run);
        }
    }
    record Result(String value, String status, String reason) {
        public static Result success(String value) { return new Result(value, "SUCCESS", null); }
    }
}
