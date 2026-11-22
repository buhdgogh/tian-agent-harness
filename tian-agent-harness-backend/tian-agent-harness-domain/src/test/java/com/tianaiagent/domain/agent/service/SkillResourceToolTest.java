package com.tianaiagent.domain.agent.service;

import com.tianaiagent.domain.agent.adapter.repository.AgentPresetStore;
import com.tianaiagent.domain.agent.adapter.repository.AgentRunRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillResourceToolTest {
    @Test
    void usesTheAuthenticatedRunOwnerAndRejectsCallsWithoutContext() {
        var store = mock(AgentPresetStore.class);
        var tool = new SkillResourceTool(store);
        assertThatThrownBy(() -> tool.readSkillResource("id", "references/guide.md")).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(store);
        var run = new AgentRunAudit(mock(AgentRunRepository.class)).start("alice", "CHAT", null);
        when(store.listSkillResources("alice", "id")).thenReturn(List.of("references/guide.md"));
        when(store.readSkillResource("alice", "id", "references/guide.md")).thenReturn("reference text");
        assertThat(AgentRunContext.within(run, () -> tool.listSkillResources("id"))).containsExactly("references/guide.md");
        assertThat(AgentRunContext.within(run, () -> tool.readSkillResource("id", "references/guide.md"))).isEqualTo("reference text");
    }
}
