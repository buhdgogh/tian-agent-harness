package com.tianaiagent.domain.agent.service;

import com.tianaiagent.domain.medical.service.MedicalAgentService;
import com.tianaiagent.domain.medical.service.IMedicalIntentRoutingService;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.agent.adapter.port.AgentDispatchOutput;
import com.tianaiagent.domain.agent.service.dispatch.MedicalDispatchService;
import com.tianaiagent.domain.agent.service.dispatch.factory.AgentDispatchStrategyFactory;
import com.tianaiagent.domain.agent.service.dispatch.node.*;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class MedicalDispatchServiceTest {
    private final IMedicalIntentRoutingService router = mock(IMedicalIntentRoutingService.class);
    private final MedicalAgentService agent = mock(MedicalAgentService.class);
    private final AgentWorkflowService workflows = mock(AgentWorkflowService.class);
    private final MedicalDispatchService service = new MedicalDispatchService(new AgentDispatchStrategyFactory(
            new DispatchRootNode(router, agent, new WorkflowDispatchNode(workflows), new ReactDispatchNode(agent))));

    private IntentRoutingDecisionVO route(boolean workflow) {
        return new IntentRoutingDecisionVO("goal", List.of("OTHER"), 0.8, "LLM", workflow, "UNASSESSED");
    }

    @Test void syncReactPreservesTheResponseContract() {
        var route = route(false);
        when(router.route(eq("goal"), anyList(), eq(false))).thenReturn(route);
        when(agent.doChat("goal", "chat", route, null, false, "skills")).thenReturn("answer");
        var result = service.dispatch("goal", "chat", "alice", null, false, "skills");
        assertEquals(java.util.Map.of("mode", "REACT", "route", route, "answer", "answer"), result);
        verifyNoInteractions(workflows);
    }

    @Test void syncAndStreamWorkflowShareTheSameSubmissionLeaf() {
        var route = route(true);
        var task = mock(TaskRecord.class);
        var output = mock(AgentDispatchOutput.class);
        when(router.route(eq("goal"), anyList(), eq(false))).thenReturn(route);
        when(workflows.submit("goal", "chat", "alice", true, "space", false, "skills")).thenReturn(task);
        assertEquals(task, service.dispatch("goal", "chat", "alice", "space", false, "skills").get("task"));
        service.stream("goal", "chat", "alice", "space", false, output, "skills");
        verify(workflows, times(2)).submit("goal", "chat", "alice", true, "space", false, "skills");
        var order = inOrder(output);
        order.verify(output).route(route);
        order.verify(output).workflow(task);
        verify(agent, never()).doChat(anyString(), anyString(), any(), any(), anyBoolean(), anyString());
    }

    @Test void localWorkspaceOverridesWorkflowAndForwardsSupplementalHistory() {
        var output = mock(AgentDispatchOutput.class);
        var previous = new UserMessage("server history");
        List<org.springframework.ai.chat.messages.Message> supplemental = List.of(new UserMessage("desktop history"));
        when(agent.getChatMessages("chat")).thenReturn(List.of(previous));
        when(router.route(eq("goal"), anyList(), eq(false))).thenReturn(route(true));
        service.stream("goal", "chat", "alice", null, false, output, "skills", true, supplemental);
        verify(router).route(eq("goal"), eq(List.of(previous, supplemental.getFirst())), eq(false));
        verify(output).route(argThat(decision -> !decision.requiresWorkflow()));
        verify(agent).streamAnswer(eq("goal"), eq("chat"), argThat(decision -> !decision.requiresWorkflow()),
                isNull(), eq(false), same(output), eq("skills"), same(supplemental));
        verifyNoInteractions(workflows);
    }

    @Test void reactStreamDoesNotCreateSyncAnswersOrBackgroundTasks() {
        var output = mock(AgentDispatchOutput.class);
        var route = route(false);
        when(router.route(eq("goal"), anyList(), eq(false))).thenReturn(route);
        service.stream("goal", "chat", "alice", null, false, output);
        verify(agent).streamAnswer("goal", "chat", route, null, false, output, "", List.of());
        verifyNoInteractions(workflows);
        verify(output, never()).workflow(any());
    }

    @Test void businessFailureIsNotHiddenByTheFrameworkAdapter() {
        var failure = new IllegalStateException("model unavailable");
        when(router.route(eq("goal"), anyList(), eq(false))).thenThrow(failure);
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.dispatch("goal", "chat", "alice", null, false)));
        verifyNoInteractions(workflows);
    }
}
