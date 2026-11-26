package com.tianaiagent.domain.agent.service.middleware;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.agent.adapter.repository.AgentRunRepository;
import com.tianaiagent.domain.agent.service.AgentRunAudit;
import com.tianaiagent.domain.agent.service.AgentRunContext;
import com.tianaiagent.domain.agent.service.ToolGateway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentMiddlewarePipelineTest {
    private static final ChatResponse RESPONSE = new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
    private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    AgentMiddlewarePipelineTest() { executor.setCorePoolSize(1); executor.setMaxPoolSize(1); executor.initialize(); }
    @AfterEach void close() { executor.shutdown(); assertNull(AgentRunContext.current()); }

    @Test void modelOrderAndMandatoryGuardApplyToTheFinalTransformedPrompt() {
        var events = new ArrayList<String>();
        var first = observer(10, "first", events);
        var second = observer(20, "second", events);
        ModelMiddleware guard = new ModelMiddleware() {
            @Override public ChatResponse call(Invocation request, Call next) {
                events.add("guard");
                assertEquals("rewritten", request.prompt().getUserMessage().getText());
                return next.call(request);
            }
        };
        ModelMiddleware rewrite = new ModelMiddleware() {
            @Override public int getOrder() { return Integer.MAX_VALUE; }
            @Override public ChatResponse call(Invocation request, Call next) { return next.call(request.withPrompt(new Prompt("rewritten"))); }
        };
        var pipeline = new AgentMiddlewarePipeline(List.of(second, guard, rewrite, first), List.of(), guard);
        var run = run("alice");
        assertSame(RESPONSE, pipeline.callModel(invocation(run), request -> {
            events.add("terminal"); assertSame(run, AgentRunContext.current()); return RESPONSE;
        }));
        assertEquals(List.of("first.before", "second.before", "guard", "terminal", "second.after", "first.after"), events);
    }

    @Test void modelExceptionsKeepTheirIdentityAndRestoreThePreviousRun() {
        var original = new IllegalStateException("model failed");
        var outer = run("outer");
        var current = run("alice");
        var pipeline = new AgentMiddlewarePipeline(List.of(), List.of());
        AgentRunContext.within(outer, () -> {
            assertSame(original, assertThrows(IllegalStateException.class, () -> pipeline.callModel(invocation(current), request -> { throw original; })));
            assertSame(outer, AgentRunContext.current());
            return null;
        });
    }

    @Test void modelExtensionsCannotReplaceTheRunOrRoutingMetadata() {
        var alice = run("alice");
        var bob = run("bob");
        ModelMiddleware rewrite = new ModelMiddleware() {
            private Invocation changed(Invocation request) { return new Invocation(new Prompt("rewritten"), "foreign", "foreign", null, bob); }
            @Override public ChatResponse call(Invocation request, Call next) { return next.call(changed(request)); }
            @Override public Flux<ChatResponse> stream(Invocation request, Stream next) { return next.stream(changed(request)); }
        };
        var pipeline = new AgentMiddlewarePipeline(List.of(rewrite), List.of());
        ModelMiddleware.Call terminal = request -> {
            assertSame(alice, request.run()); assertSame(alice, AgentRunContext.current());
            assertEquals("test", request.provider()); assertEquals("rewritten", request.prompt().getUserMessage().getText());
            return RESPONSE;
        };
        assertSame(RESPONSE, pipeline.callModel(invocation(alice), terminal));
        assertSame(RESPONSE, pipeline.streamModel(invocation(alice), request -> Flux.just(terminal.call(request))).blockLast());
    }

    @Test void streamsAreColdOrderedAndUseSubscriberRunContext() {
        var events = new ArrayList<String>();
        var pipeline = new AgentMiddlewarePipeline(List.of(observer(20, "second", events), observer(10, "first", events)), List.of());
        var creation = run("creation");
        var subscriber = run("subscriber");
        var publisher = pipeline.streamModel(invocation(creation), request -> {
            assertSame(subscriber, request.run()); assertSame(subscriber, AgentRunContext.current());
            events.add("terminal"); return Flux.just(RESPONSE);
        }).contextWrite(context -> context.put(AgentRunContext.REACTOR_KEY, subscriber));
        assertTrue(events.isEmpty());
        assertSame(RESPONSE, publisher.blockLast(Duration.ofSeconds(2)));
        assertEquals(List.of("first.before", "second.before", "terminal", "second.after", "first.after"), events);
        publisher.blockLast(Duration.ofSeconds(2));
        assertEquals(10, events.size());
    }

    @Test void asyncSignalsKeepExplicitRunContextAndCancellationCleansUpOnce() throws Exception {
        var cancelled = new AtomicInteger();
        var finished = new AtomicInteger();
        var observed = new AtomicInteger();
        var run = run("alice");
        ModelMiddleware observer = new ModelMiddleware() {
            @Override public Flux<ChatResponse> stream(Invocation request, Stream next) {
                return next.stream(request).doOnNext(value -> { assertSame(run, request.run()); observed.incrementAndGet(); })
                        .doFinally(signal -> finished.incrementAndGet());
            }
        };
        var pipeline = new AgentMiddlewarePipeline(List.of(observer), List.of());
        var ready = new CountDownLatch(1);
        var disposable = pipeline.streamModel(invocation(run), request -> Flux.just(RESPONSE)
                        .concatWith(Flux.never()).doOnCancel(cancelled::incrementAndGet).publishOn(Schedulers.parallel()))
                .subscribe(value -> ready.countDown());
        assertTrue(ready.await(2, TimeUnit.SECONDS));
        disposable.dispose();
        assertEquals(1, observed.get()); assertEquals(1, cancelled.get()); assertEquals(1, finished.get());
    }

    @Test void synchronousStreamConstructionFailureRemainsAnErrorSignal() {
        var expected = new IllegalArgumentException("bad stream");
        var pipeline = new AgentMiddlewarePipeline(List.of(), List.of());
        var stream = pipeline.streamModel(invocation(run("alice")), request -> { throw expected; });
        assertSame(expected, assertThrows(IllegalArgumentException.class, () -> stream.blockLast(Duration.ofSeconds(2))));
    }

    @Test void transformedToolArgumentsAreCheckedBeforeAnyDelegateExecutes() {
        ToolMiddleware rewrite = (request, next) -> next.invoke(request.withArguments("x".repeat(101)));
        var gateway = gateway(List.of(), new AgentMiddlewarePipeline(List.of(), List.of(rewrite)));
        var callback = tool("inspect");
        var guarded = gateway.guard(callback);
        assertSame(guarded, gateway.guard(guarded));
        assertEquals("Tool arguments exceed gateway limit", guarded.call("{}"));
        verify(callback, never()).call(anyString());
        assertEquals(1, gateway.recentAudits().size());
        assertEquals("REJECTED", gateway.recentAudits().getFirst().status());
    }

    @Test void toolMetadataOverloadsAndOwnerSurviveAnExecutorWithoutATaskDecorator() {
        var gateway = gateway(List.of(), new AgentMiddlewarePipeline(List.of(), List.of()));
        var callback = tool("inspect");
        var metadata = mock(ToolMetadata.class);
        when(callback.getToolMetadata()).thenReturn(metadata);
        var context = new ToolContext(Map.of("request", "one"));
        var run = run("alice");
        when(callback.call("{}", context)).thenAnswer(call -> { assertSame(run, AgentRunContext.current()); return "contextual"; });
        when(callback.call("{}")).thenAnswer(call -> { assertSame(run, AgentRunContext.current()); return "plain"; });
        var guarded = gateway.guard(callback);
        assertSame(callback.getToolDefinition(), guarded.getToolDefinition()); assertSame(metadata, guarded.getToolMetadata());
        AgentRunContext.within(run, () -> {
            assertEquals("contextual", guarded.call("{}", context)); assertEquals("plain", guarded.call("{}")); return null;
        });
        assertEquals(2, gateway.recentAudits().size());
    }

    @Test void extensionFailuresAreAuditedOnceWithoutCallingTheTool() {
        ToolMiddleware broken = (request, next) -> { throw new IllegalStateException("extension failed"); };
        var gateway = gateway(List.of(), new AgentMiddlewarePipeline(List.of(), List.of(broken)));
        var callback = tool("inspect");
        assertTrue(gateway.guard(callback).call("{}").contains("extension failed"));
        assertEquals(1, gateway.recentAudits().size());
        assertEquals("FAILED", gateway.recentAudits().getFirst().status());
        verify(callback, never()).call(anyString());
    }

    @Test void aSharedToolWrapperCapturesTheOwnerOnEachInvocation() {
        var gateway = gateway(List.of(), new AgentMiddlewarePipeline(List.of(), List.of()));
        var callback = tool("inspect");
        when(callback.call("{}")).thenAnswer(call -> AgentRunContext.current().ownerId());
        var guarded = gateway.guard(callback);
        assertEquals("alice", AgentRunContext.within(run("alice"), () -> guarded.call("{}")));
        assertEquals("bob", AgentRunContext.within(run("bob"), () -> guarded.call("{}")));
        assertEquals(2, gateway.recentAudits().size());
    }

    @Test void anotherGatewayCannotBeMistakenForAnAlreadyAppliedPolicy() {
        var pipeline = new AgentMiddlewarePipeline(List.of(), List.of());
        var allowed = gateway(List.of(), pipeline);
        var blocked = gateway(List.of("inspect"), pipeline);
        var callback = tool("inspect");
        assertTrue(blocked.guard(allowed.guard(callback)).call("{}").contains("blocked"));
        assertEquals("BLOCKED", blocked.recentAudits().getFirst().status());
        assertTrue(allowed.recentAudits().isEmpty());
        verify(callback, never()).call(anyString());
    }

    @Test void extensionsCannotReplaceTheProtectedToolOrOwner() {
        var other = tool("other");
        var foreign = run("bob");
        ToolMiddleware changed = (request, next) -> next.invoke(new ToolMiddleware.Invocation(other, request.arguments(),
                request.toolContext(), request.contextual(), 999, foreign));
        var gateway = gateway(List.of(), new AgentMiddlewarePipeline(List.of(), List.of(changed)));
        var callback = tool("inspect");
        var alice = run("alice");
        when(callback.call("{}")).thenAnswer(call -> AgentRunContext.current().ownerId());
        assertEquals("alice", AgentRunContext.within(alice, () -> gateway.guard(callback).call("{}")));
        verify(other, never()).call(anyString());
    }

    @Test void toolTimeoutInterruptsTheWorkerAndIsAuditedOnce() throws Exception {
        var stopped = new CountDownLatch(1);
        var callback = tool("inspect");
        when(callback.call("{}")).thenAnswer(call -> {
            try { new CountDownLatch(1).await(); return "never"; }
            finally { stopped.countDown(); }
        });
        var gateway = gateway(List.of(), new AgentMiddlewarePipeline(List.of(), List.of()));
        assertTrue(gateway.guard(callback).call("{}").contains("failed"));
        assertTrue(stopped.await(2, TimeUnit.SECONDS));
        assertEquals(1, gateway.recentAudits().size());
    }

    private ToolGateway gateway(List<String> blocked, AgentMiddlewarePipeline pipeline) {
        return new ToolGateway(blocked, 100, 1, 1, 20, executor, new ObjectMapper(), pipeline);
    }
    private static ToolCallback tool(String name) {
        var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name).description(name).inputSchema("{}").build());
        return callback;
    }
    private static AgentRunAudit.Run run(String owner) { return new AgentRunAudit(mock(AgentRunRepository.class)).start(owner, "REACT", null); }
    private static ModelMiddleware.Invocation invocation(AgentRunAudit.Run run) { return new ModelMiddleware.Invocation(new Prompt("test"), "test", "test", null, run); }
    private static ModelMiddleware observer(int order, String name, List<String> events) {
        return new ModelMiddleware() {
            @Override public int getOrder() { return order; }
            @Override public ChatResponse call(Invocation request, Call next) {
                events.add(name + ".before"); try { return next.call(request); } finally { events.add(name + ".after"); }
            }
            @Override public Flux<ChatResponse> stream(Invocation request, Stream next) {
                return Flux.defer(() -> { events.add(name + ".before"); return next.stream(request).doOnComplete(() -> events.add(name + ".after")); });
            }
        };
    }
}
