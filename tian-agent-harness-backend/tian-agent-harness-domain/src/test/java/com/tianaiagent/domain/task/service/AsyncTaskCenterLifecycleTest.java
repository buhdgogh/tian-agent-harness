package com.tianaiagent.domain.task.service;

import com.tianaiagent.domain.agent.service.AgentRunAudit;
import com.tianaiagent.domain.task.adapter.repository.TaskRepository;
import com.tianaiagent.domain.task.model.valobj.TaskStatus;
import com.tianaiagent.domain.task.model.valobj.TaskType;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AsyncTaskCenterLifecycleTest {
    @Test
    void auditStartupFailureTerminatesTaskAndReleasesRunningEntry() {
        TaskRepository repository = mock(TaskRepository.class);
        AgentRunAudit audit = mock(AgentRunAudit.class);
        when(audit.start(anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("audit unavailable"));
        AsyncTaskCenter center = new AsyncTaskCenter(repository, Runnable::run);
        ReflectionTestUtils.setField(center, "agentRunAudit", audit);
        AtomicBoolean executed = new AtomicBoolean();

        var task = center.submit(TaskType.AGENT_WORKFLOW, "tester", Map.of(), context -> {
            executed.set(true);
            return "ok";
        });

        assertEquals(TaskStatus.FAILED, task.getStatus());
        assertEquals("audit unavailable", task.getError());
        assertFalse(executed.get());
        assertNotNull(task.getFinishedAt());
        assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(center, "running")).isEmpty());
        verify(repository, atLeast(2)).save(any());
    }

    @Test
    void executorRejectionTerminatesTaskAndReleasesRunningEntry() {
        AsyncTaskCenter center = new AsyncTaskCenter(mock(TaskRepository.class), command -> {
            throw new RejectedExecutionException("full");
        });
        var task = center.submit(TaskType.AGENT_WORKFLOW, "tester", Map.of(), context -> fail("must not run"));
        assertEquals(TaskStatus.FAILED, task.getStatus());
        assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(center, "running")).isEmpty());
    }
}
