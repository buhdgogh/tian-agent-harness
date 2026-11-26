package com.tianaiagent.domain.agent.service.dispatch.node;

import cn.bugstack.wrench.design.framework.tree.StrategyHandler;
import com.tianaiagent.domain.agent.service.IAgentWorkflowService;
import com.tianaiagent.domain.medical.service.IMedicalAgentService;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;

import com.tianaiagent.domain.agent.model.entity.AgentDispatchCommandEntity;
import com.tianaiagent.domain.agent.model.valobj.AgentDispatchResultVO;
import com.tianaiagent.domain.agent.service.dispatch.factory.AgentDispatchStrategyFactory.DynamicContext;
import org.springframework.stereotype.Component;

@Component
public class WorkflowDispatchNode implements StrategyHandler<AgentDispatchCommandEntity, DynamicContext, AgentDispatchResultVO> {

    private final IAgentWorkflowService workflowService;
    public WorkflowDispatchNode(IAgentWorkflowService workflowService) { this.workflowService = workflowService; }
    @Override
    public AgentDispatchResultVO apply(AgentDispatchCommandEntity request, DynamicContext context) {
        TaskRecord task = workflowService.submit(request.message(), request.chatId(), request.ownerId(), true,
                request.spaceId(), request.medical(), request.skillInstructions());
        if (context.getOutput() != null) context.getOutput().workflow(task);
        return new AgentDispatchResultVO(context.getRoute(), task, null);
    }
}
