package com.tianaiagent.config;

import com.tianaiagent.domain.agent.service.IAgentDispatchService;
import com.tianaiagent.domain.agent.service.IAgentWorkflowService;
import com.tianaiagent.domain.agent.service.dispatch.MedicalDispatchService;
import com.tianaiagent.domain.agent.service.dispatch.factory.AgentDispatchStrategyFactory;
import com.tianaiagent.domain.agent.service.dispatch.node.*;
import com.tianaiagent.domain.medical.adapter.port.IIntentClassificationPort;
import com.tianaiagent.domain.medical.adapter.port.IMedicalQueryRewritePort;
import com.tianaiagent.domain.medical.service.IMedicalAgentService;
import com.tianaiagent.domain.medical.service.IMedicalIntentRoutingService;
import com.tianaiagent.domain.medical.service.MedicalSafetyService;
import com.tianaiagent.domain.medical.service.routing.MedicalIntentRouter;
import com.tianaiagent.domain.medical.service.routing.factory.IntentRoutingRuleFilterFactory;
import com.tianaiagent.domain.medical.service.routing.filter.*;
import com.tianaiagent.infrastructure.adapter.port.medical.MedicalModelPort;
import com.tianaiagent.infrastructure.gateway.medical.MedicalModelGateway;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class DddRoutingConfigurationTest {
    private final ChatModel model = mock(ChatModel.class);
    private final IMedicalAgentService agent = mock(IMedicalAgentService.class);
    private final IAgentWorkflowService workflow = mock(IAgentWorkflowService.class);

    private ApplicationContextRunner context() {
        return new ApplicationContextRunner().withUserConfiguration(RoutingConfiguration.class)
                .withBean("dashscopeChatModel", ChatModel.class, () -> model)
                .withBean(MedicalSafetyService.class, MedicalSafetyService::new)
                .withBean(IMedicalAgentService.class, () -> agent)
                .withBean(IAgentWorkflowService.class, () -> workflow);
    }

    @Test void factoriesAndIndependentNodesAreWiredThroughDomainContracts() {
        when(agent.doChat(anyString(), anyString(), any(), isNull(), eq(false), anyString())).thenReturn("answer");
        context().run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(IMedicalIntentRoutingService.class)
                    .hasSingleBean(IAgentDispatchService.class).hasSingleBean(IIntentClassificationPort.class)
                    .hasSingleBean(IMedicalQueryRewritePort.class);
            assertThat(context.getBean(IIntentClassificationPort.class))
                    .isSameAs(context.getBean(IMedicalQueryRewritePort.class));
            var result = context.getBean(IAgentDispatchService.class).dispatch("有哪些工具", "chat", "alice", null, false);
            assertThat(result).containsEntry("mode", "REACT").containsEntry("answer", "answer");
            verify(model, never()).call(any(Prompt.class));
            verifyNoInteractions(workflow);
        });
    }

    @Test void modelAdapterPreservesClassificationAndTheModelPrompt() {
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(
                "{\"intentTypes\":[\"OTHER\"],\"confidence\":0.8,\"requiresWorkflow\":false}")))));
        context().run(context -> {
            assertThat(context).hasNotFailed();
            var result = context.getBean(IIntentClassificationPort.class).classify("解释集合", List.of("OTHER"), false);
            assertThat(result.intentTypes()).containsExactly("OTHER");
            assertThat(result.confidence()).isEqualTo(0.8);
            var prompt = ArgumentCaptor.forClass(Prompt.class);
            verify(model).call(prompt.capture());
            assertThat(prompt.getValue().getSystemMessage().getText()).contains("OTHER", "编程问答");
            assertThat(prompt.getValue().getUserMessage().getText()).startsWith("解释集合")
                    .contains("intentTypes", "confidence", "requiresWorkflow");
            when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(
                    new Generation(new AssistantMessage("Java 集合的作用是什么？")))));
            assertThat(context.getBean(IMedicalQueryRewritePort.class).doQueryRewrite("它有什么作用？"))
                    .isEqualTo("Java 集合的作用是什么？");
        });
    }

    @Configuration(proxyBeanMethods = false)
    @Import({MedicalIntentRouter.class, IntentRoutingRuleFilterFactory.class, SafetyAssessmentFilter.class,
            ToolInventoryFilter.class, KeywordIntentFilter.class, ModelIntentFilter.class,
            MedicalModelGateway.class, MedicalModelPort.class,
            MedicalDispatchService.class, AgentDispatchStrategyFactory.class, DispatchRootNode.class,
            WorkflowDispatchNode.class, ReactDispatchNode.class})
    static class RoutingConfiguration {}
}
