package com.tianaiagent.domain.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.task.adapter.repository.TaskRepository;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;
import com.tianaiagent.domain.task.model.valobj.TaskStatus;
import com.tianaiagent.domain.task.model.valobj.TaskType;
import com.tianaiagent.domain.task.service.AsyncTaskCenter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowRecoveryTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, byte[]> disk = new LinkedHashMap<>();
    private final TaskRepository repository = new TaskRepository() {
        @Override public List<TaskRecord> loadAll() {
            return disk.values().stream().map(bytes -> {
                try { return mapper.readValue(bytes, TaskRecord.class); }
                catch (java.io.IOException error) { throw new AssertionError(error); }
            }).toList();
        }

        @Override public void save(TaskRecord record) {
            try { disk.put(record.getId(), mapper.writeValueAsBytes(record)); }
            catch (java.io.IOException error) { throw new AssertionError(error); }
        }
    };

    @Test
    void processRestartReplaysModelDecisionAndResultsWithoutRepeatingEffects() {
        var file = tool("WRITE", "{\"ok\":true}");
        var command = tool("TEST", "{\"ok\":true,\"exitCode\":0}");
        var task = crashDuringWorkflow(context -> {
            var step = new WorkflowStepCheckpoint(context, mapper, "iteration/1/step/edit");
            step.response(1, () -> new AssistantMessage("", Map.of(), List.of(new AssistantMessage.ToolCall("test", "function", "WRITE", "{}"))));
            step.wrap(1, file).call("{}");
            step.wrap(2, command).call("{}");
            return null;
        });

        var restarted = restart();
        restarted.resumeWorkflows(context -> {
            context.verifyToolResults();
            var step = new WorkflowStepCheckpoint(context, mapper, "iteration/1/step/edit");
            assertEquals("WRITE", step.response(1, () -> fail("model decision must be replayed")).getToolCalls().getFirst().name());
            assertEquals("{\"ok\":true}", step.wrap(1, file).call("{}"));
            assertEquals("{\"ok\":true,\"exitCode\":0}", step.wrap(2, command).call("{}"));
            return "resumed";
        });
        assertEquals(TaskStatus.COMPLETED, restarted.get(task).getStatus());
        assertEquals("resumed", restarted.get(task).getResult());
        assertTrue(restarted.get(task).getCheckpoints().isEmpty(), "public task copies must omit tool outputs");
        verify(file, times(1)).call("{}");
        verify(command, times(1)).call("{}");
    }

    @Test
    void automaticRecoveryStartsAtTheFirstUnfinishedDagStep() {
        var first = new com.tianaiagent.domain.agent.model.valobj.WorkflowModels.WorkflowStep(
                1, "edit", "Editor", "edit files", "saved", List.of(), "PENDING");
        var second = new com.tianaiagent.domain.agent.model.valobj.WorkflowModels.WorkflowStep(
                2, "test", "Tester", "test changes", "passed", List.of("edit"), "PENDING");
        var plan = new com.tianaiagent.domain.agent.model.valobj.WorkflowModels.WorkflowPlan("change code", "plan", List.of(first, second));
        var task = new TaskRecord("dag", TaskType.AGENT_WORKFLOW, "alice",
                Map.of("objective", "change code", "chatId", "chat", "reviewEnabled", false));
        task.start("before-restart");
        var completed = mapper.createObjectNode().put("status", "COMPLETED");
        completed.set("result", mapper.valueToTree(new com.tianaiagent.domain.agent.model.valobj.WorkflowModels.StepExecution(
                1, "Editor", "edit files", "saved report")));
        task.setCheckpoints(Map.of("workflow/v1", mapper.createObjectNode(),
                "iteration/1/plan", mapper.valueToTree(plan), "iteration/1/synthesis", mapper.valueToTree("final"),
                "iteration/1/step/edit/state", completed));
        repository.save(task);
        var restarted = restart();
        var executorAgent = mock(com.tianaiagent.domain.medical.service.MedicalAgentService.class);
        when(executorAgent.executeTask(anyString(), isNull(), eq(false))).thenReturn("tests passed");
        var intent = mock(com.tianaiagent.domain.medical.service.IMedicalIntentRoutingService.class);
        var service = new AgentWorkflowService(restarted, executorAgent, null, intent,
                mock(org.springframework.ai.chat.model.ChatModel.class), mapper,
                new org.springframework.core.task.support.TaskExecutorAdapter(Runnable::run));
        service.resumeInterruptedWorkflows();
        assertEquals(TaskStatus.COMPLETED, restarted.get("dag").getStatus());
        verify(executorAgent, times(1)).executeTask(argThat(prompt -> prompt.contains("2. test [Tester]") && prompt.contains("saved report")),
                isNull(), eq(false));
    }

    @Test
    void processRestartStopsWhenAnOperationMayAlreadyHaveTakenEffect() {
        var command = tool("TEST", "");
        when(command.call("{}")).thenThrow(new ProcessCrash());
        var task = crashDuringWorkflow(context -> new WorkflowStepCheckpoint(context, mapper, "iteration/1/step/test")
                .wrap(1, command).call("{}"));
        var restarted = restart();
        restarted.resumeWorkflows(context -> {
            context.verifyToolResults();
            fail("an uncertain command must prevent execution");
            return null;
        });
        assertEquals(TaskStatus.FAILED, restarted.get(task).getStatus());
        assertTrue(restarted.get(task).getError().contains("需人工核对"));
        verify(command, times(1)).call("{}");
    }

    @Test
    void desktopCommandNeedsExplicitRetryAndSavedReceiptIsNeverReplayed() {
        var original = restart().attachDesktop("desktop", "alice", "chat", false);
        var command = tool("TEST", "");
        String args = "{\"command\":\"echo verified\"}";
        when(command.call(args)).thenThrow(new ProcessCrash()).thenReturn("{\"ok\":true,\"exitCode\":0}");
        String prefix = "desktop/role/TEST";
        assertThrows(ProcessCrash.class, () -> new WorkflowStepCheckpoint(original, mapper, prefix).wrap(1, command).call(args));
        original.detachDesktop();

        var resumed = restart().attachDesktop("desktop", "alice", "chat", true);
        var pending = assertThrows(AsyncTaskCenter.UnconfirmedTool.class, resumed::verifyToolResults);
        assertEquals("echo verified", pending.command);
        assertThrows(IllegalArgumentException.class, () -> resumed.allowDesktopCommandRetry(pending.key + "-other"));
        verify(command, times(1)).call(args);
        resumed.allowDesktopCommandRetry(pending.key);
        resumed.verifyToolResults();
        var step = new WorkflowStepCheckpoint(resumed, mapper, prefix);
        assertEquals("{\"ok\":true,\"exitCode\":0}", step.wrap(1, command).call(args));
        assertEquals("{\"ok\":true,\"exitCode\":0}", step.wrap(1, command).call(args));
        assertThrows(IllegalArgumentException.class, () -> resumed.allowDesktopCommandRetry(pending.key));
        verify(command, times(2)).call(args);
    }

    private String crashDuringWorkflow(AsyncTaskCenter.TaskWork work) {
        var initial = restart();
        var submitted = initial.submit(TaskType.AGENT_WORKFLOW, "alice", Map.of(),
                Map.of("workflow/v1", mapper.createObjectNode()), context -> {
                    work.execute(context);
                    throw new ProcessCrash();
                });
        assertEquals(TaskStatus.RUNNING, submitted.getStatus());
        return submitted.getId();
    }

    private AsyncTaskCenter restart() {
        var center = new AsyncTaskCenter(repository, Runnable::run);
        ReflectionTestUtils.invokeMethod(center, "loadTasks");
        return center;
    }

    private ToolCallback tool(String name, String result) {
        var tool = mock(ToolCallback.class);
        when(tool.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name).description(name).inputSchema("{}").build());
        when(tool.call("{}")).thenReturn(result);
        return tool;
    }

    private static final class ProcessCrash extends Error {}
}
