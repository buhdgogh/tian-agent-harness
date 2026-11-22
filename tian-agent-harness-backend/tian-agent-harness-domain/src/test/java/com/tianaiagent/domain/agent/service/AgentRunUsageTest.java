package com.tianaiagent.domain.agent.service;

import com.tianaiagent.domain.agent.adapter.repository.AgentRunRepository;
import com.tianaiagent.domain.agent.model.entity.AgentRun;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AgentRunUsageTest {
    @Test
    void weightsCacheByReportedInputAndNeverPersistsStreamingEstimates() {
        var repository = mock(AgentRunRepository.class);
        var audit = new AgentRunAudit(repository);
        var run = audit.start("owner", "CHAT", null);
        var updates = new ArrayList<AgentRunAudit.UsageSnapshot>();
        run.onUsage(updates::add);
        run.reportUsage("attempt", null, 999, null, 1000, true);
        run.modelEvent("attempt", event(100, 20, 80, 1000));
        run.modelEvent("second", event(300, 30, 0, 2000));
        run.modelEvent("unknown", event(500, 50, null, 2000));
        var latest = updates.getLast();
        assertThat(latest.outputTokens()).isEqualTo(100);
        assertThat(latest.cacheHitRate()).isEqualTo(0.2);
        assertThat(latest.cacheEligibleInputTokens()).isEqualTo(400);
        assertThat(latest.outputTokensPerSecond()).isEqualTo(20.0);
        assertThat(latest.estimated()).isFalse();
        run.finish("COMPLETED");
        var saved = ArgumentCaptor.forClass(AgentRun.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().summary().cachedInputTokens()).isEqualTo(80);
        assertThat(saved.getValue().summary().cacheHitRate()).isEqualTo(0.2);
        assertThat(saved.getValue().summary().outputTokens()).isEqualTo(100);
    }

    @Test
    void childTelemetryIsIncludedOnceWithoutDuplicatingPersistedTraceUsage() {
        var audit = new AgentRunAudit(mock(AgentRunRepository.class));
        var parent = audit.start("owner", "DISPATCH", null);
        var updates = new ArrayList<AgentRunAudit.UsageSnapshot>();
        parent.onUsage(updates::add);
        var child = AgentRunContext.within(parent, () -> audit.start("owner", "WORKSPACE", null));
        child.modelEvent("one", event(100, 20, 80, 1000));
        child.modelEvent("two", event(100, 20, 80, 1000));
        assertThat(updates.getLast().outputTokens()).isEqualTo(40);
        assertThat(updates.getLast().cacheHitRate()).isEqualTo(0.8);
        assertThat(audit.find("owner", parent.id()).orElseThrow().summary().outputTokens()).isNull();
    }

    private AgentRun.Event event(int input, int output, Integer cached, long ms) {
        return new AgentRun.Event("MODEL", "chat", "test", "model", "SUCCESS", Instant.now(),
                ms, input, output, input + output, null, null, null, cached);
    }
}
