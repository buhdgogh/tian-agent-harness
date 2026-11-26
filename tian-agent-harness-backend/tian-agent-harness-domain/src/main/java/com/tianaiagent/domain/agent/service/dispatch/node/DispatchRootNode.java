package com.tianaiagent.domain.agent.service.dispatch.node;

import cn.bugstack.wrench.design.framework.tree.AbstractStrategyRouter;
import cn.bugstack.wrench.design.framework.tree.StrategyHandler;
import com.tianaiagent.domain.medical.service.IMedicalIntentRoutingService;
import com.tianaiagent.domain.medical.service.IMedicalAgentService;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.agent.service.AgentRunContext;

import com.tianaiagent.domain.agent.model.entity.AgentDispatchCommandEntity;
import com.tianaiagent.domain.agent.model.valobj.AgentDispatchResultVO;
import com.tianaiagent.domain.agent.service.dispatch.factory.AgentDispatchStrategyFactory.DynamicContext;
import org.springframework.stereotype.Component;

@Component
public class DispatchRootNode extends AbstractStrategyRouter<AgentDispatchCommandEntity, DynamicContext, AgentDispatchResultVO> {
    private final IMedicalIntentRoutingService intentRouter;
    private final IMedicalAgentService agentService;
    private final WorkflowDispatchNode workflow;
    private final ReactDispatchNode react;
    public DispatchRootNode(IMedicalIntentRoutingService intentRouter, IMedicalAgentService agentService,
                            WorkflowDispatchNode workflow, ReactDispatchNode react) {
        this.intentRouter = intentRouter;
        this.agentService = agentService;
        this.workflow = workflow;
        this.react = react;
    }
    @Override public AgentDispatchResultVO apply(AgentDispatchCommandEntity request, DynamicContext context) throws Exception {
        var history = new java.util.ArrayList<>(agentService.getChatMessages(request.chatId()));
        history.addAll(request.supplementalHistory());
        var route = AgentRunContext.stage("意图识别", () -> intentRouter.route(request.message(), history, request.medical()));
        if (request.localWorkspace() && route.requiresWorkflow()) {
            // Browser directory tools are bound to the current SSE connection.
            route = new IntentRoutingDecisionVO(route.standaloneQuestion(), route.intentTypes(),
                    route.confidence(), route.strategy(), false, route.riskLevel());
        }
        context.setRoute(route);
        if (context.getOutput() != null) context.getOutput().route(route);
        return router(request, context);
    }
    @Override public StrategyHandler<AgentDispatchCommandEntity, DynamicContext, AgentDispatchResultVO> get(
            AgentDispatchCommandEntity request, DynamicContext context) {
        return context.getRoute().requiresWorkflow() ? workflow : react;
    }
}
