package com.tianaiagent.domain.agent.service.middleware;

import com.tianaiagent.domain.agent.service.AgentRunContext;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import reactor.core.publisher.Flux;
import java.util.List;

/** Immutable assembly; identity and configuration snapshots reuse the existing run context. */
public final class AgentMiddlewarePipeline {
    private final List<ModelMiddleware> models;
    private final List<ToolMiddleware> tools;

    public AgentMiddlewarePipeline(List<ModelMiddleware> models, List<ToolMiddleware> tools) {
        this(models, tools, null);
    }

    public AgentMiddlewarePipeline(List<ModelMiddleware> models, List<ToolMiddleware> tools, ModelMiddleware modelGuard) {
        var modelCopy = new java.util.ArrayList<>(models.stream().filter(item -> item != modelGuard).toList());
        var toolCopy = new java.util.ArrayList<>(tools);
        AnnotationAwareOrderComparator.sort(modelCopy);
        AnnotationAwareOrderComparator.sort(toolCopy);
        if (modelGuard != null) modelCopy.add(modelGuard);
        this.models = List.copyOf(modelCopy);
        this.tools = List.copyOf(toolCopy);
    }

    public ChatResponse callModel(ModelMiddleware.Invocation invocation, ModelMiddleware.Call terminal) {
        ModelMiddleware.Call chain = request -> AgentRunContext.within(invocation.run(),
                () -> terminal.call(invocation.withPrompt(request.prompt())));
        for (int i = models.size() - 1; i >= 0; i--) {
            var middleware = models.get(i);
            var next = chain;
            chain = request -> AgentRunContext.within(invocation.run(), () -> middleware.call(invocation.withPrompt(request.prompt()), next));
        }
        return chain.call(invocation);
    }

    public Flux<ChatResponse> streamModel(ModelMiddleware.Invocation invocation, ModelMiddleware.Stream terminal) {
        return Flux.deferContextual(context -> {
            var run = context.getOrDefault(AgentRunContext.REACTOR_KEY, invocation.run());
            var request = invocation.withRun(run);
            ModelMiddleware.Stream chain = item -> Flux.defer(() -> AgentRunContext.within(run,
                    () -> terminal.stream(request.withPrompt(item.prompt()))));
            for (int i = models.size() - 1; i >= 0; i--) {
                var middleware = models.get(i);
                var next = chain;
                chain = item -> Flux.defer(() -> AgentRunContext.within(run, () -> middleware.stream(request.withPrompt(item.prompt()), next)));
            }
            return chain.stream(request).contextWrite(ctx -> run == null ? ctx.delete(AgentRunContext.REACTOR_KEY)
                    : ctx.put(AgentRunContext.REACTOR_KEY, run));
        });
    }

    /** Audit wraps extensions; mandatory policy/execution run after extensions and before the delegate. */
    public ToolCallback wrapTool(ToolCallback delegate, long timeout, ToolMiddleware audit,
                                 ToolMiddleware policy, ToolMiddleware execution) {
        if (delegate instanceof WrappedTool wrapped && wrapped.pipeline() == this && wrapped.timeout == timeout
                && wrapped.audit == audit && wrapped.policy == policy && wrapped.execution == execution) return delegate;
        return new WrappedTool(delegate, timeout, audit, policy, execution);
    }

    private final class WrappedTool implements ToolCallback {
        private final ToolCallback delegate;
        private final long timeout;
        private final ToolMiddleware audit, policy, execution;
        private WrappedTool(ToolCallback delegate, long timeout, ToolMiddleware audit, ToolMiddleware policy, ToolMiddleware execution) {
            this.delegate = delegate; this.timeout = timeout; this.audit = audit; this.policy = policy; this.execution = execution;
        }
        private AgentMiddlewarePipeline pipeline() { return AgentMiddlewarePipeline.this; }
        @Override public ToolDefinition getToolDefinition() { return delegate.getToolDefinition(); }
        @Override public ToolMetadata getToolMetadata() { return delegate.getToolMetadata(); }
        @Override public String call(String arguments) { return invoke(arguments, null, false); }
        @Override public String call(String arguments, ToolContext context) { return invoke(arguments, context, true); }

        private String invoke(String arguments, ToolContext context, boolean contextual) {
            var invocation = new ToolMiddleware.Invocation(delegate, arguments, context, contextual, timeout, AgentRunContext.current());
            ToolMiddleware.Call raw = request -> AgentRunContext.within(request.run(), () -> ToolMiddleware.Result.success(
                    request.contextual() ? request.callback().call(request.arguments(), request.toolContext()) : request.callback().call(request.arguments())));
            ToolMiddleware.Call terminal = request -> {
                var protectedRequest = new ToolMiddleware.Invocation(delegate, request.arguments(), request.toolContext(),
                        request.contextual(), timeout, invocation.run());
                return AgentRunContext.within(invocation.run(), () -> policy.invoke(protectedRequest,
                        checked -> execution.invoke(checked, raw)));
            };
            for (int i = tools.size() - 1; i >= 0; i--) {
                var middleware = tools.get(i);
                var next = terminal;
                terminal = request -> AgentRunContext.within(request.run(), () -> middleware.invoke(request, next));
            }
            var chain = terminal;
            return AgentRunContext.within(invocation.run(), () -> audit.invoke(invocation, chain)).value();
        }
    }
}
