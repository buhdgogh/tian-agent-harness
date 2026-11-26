package com.tianaiagent.agent.advisor;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tianaiagent.domain.agent.service.advisor.ModelLoggingAdvisor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ModelLoggingAdvisorTest {
    private final Logger logger = (Logger) LoggerFactory.getLogger(ModelLoggingAdvisor.class);
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private final ChatModel model = mock(ChatModel.class);
    private final ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage("private response"))));

    @BeforeEach void attach() { events.start(); logger.addAppender(events); }
    @AfterEach void detach() {
        logger.detachAppender(events);
        events.stop();
        for (var event : events.list) {
            assertFalse(event.getFormattedMessage().contains("private"));
            assertNull(event.getThrowableProxy());
            assertNull(event.getArgumentArray());
        }
    }

    @Test void syncLogsOneLifecycleAndPreservesResponse() {
        when(model.call(any(Prompt.class))).thenReturn(response);
        assertSame(response, ModelLoggingAdvisor.builder(model).build().prompt().user("private prompt").call().chatResponse());
        assertEvents("AI request started", "AI response completed");
    }

    @Test void syncFailurePreservesExceptionWithoutLoggingDetails() {
        var failure = new IllegalStateException("private failure");
        when(model.call(any(Prompt.class))).thenThrow(failure);
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> ModelLoggingAdvisor.builder(model).build().prompt().user("private prompt").call().chatResponse()));
        assertEvents("AI request started", "AI request failed");
    }

    @Test void streamingRemainsColdAndEachRequestLogsOneLifecycle() {
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(response));
        var client = ModelLoggingAdvisor.builder(model).build();
        // Spring AI 1.0 advisor chains are consumed per request; create a request for each subscription.
        var stream = Flux.defer(() -> client.prompt().user("private prompt").stream().chatResponse());
        assertTrue(events.list.isEmpty());
        verify(model, never()).stream(any(Prompt.class));
        assertSame(response, stream.blockLast(Duration.ofSeconds(5)));
        assertSame(response, stream.blockLast(Duration.ofSeconds(5)));
        assertEvents("AI request started", "AI response completed", "AI request started", "AI response completed");
    }

    @Test void streamingCancellationReachesTheSource() {
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(response), Flux.never())
                .doOnCancel(() -> cancelled.set(true)));
        ModelLoggingAdvisor.builder(model).build().prompt().user("private prompt").stream().chatResponse()
                .take(1).blockLast(Duration.ofSeconds(5));
        assertTrue(cancelled.get());
        assertEvents("AI request started", "AI request cancelled");
    }

    @Test void streamingConstructionFailureIsObservedAndPropagated() {
        var failure = new IllegalStateException("private failure");
        when(model.stream(any(Prompt.class))).thenThrow(failure);
        var stream = ModelLoggingAdvisor.builder(model).build().prompt().user("private prompt").stream().chatResponse();
        assertSame(failure, assertThrows(IllegalStateException.class, () -> stream.blockLast(Duration.ofSeconds(5))));
        assertEvents("AI request started", "AI request failed");
    }

    private void assertEvents(String... expected) {
        assertEquals(List.of(expected), events.list.stream()
                .map(event -> event.getFormattedMessage().replace(" (content redacted)", "")).toList());
    }
}
