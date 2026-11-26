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
public class ReactDispatchNode implements StrategyHandler<AgentDispatchCommandEntity, DynamicContext, AgentDispatchResultVO> {

    private final IMedicalAgentService agentService;
    public ReactDispatchNode(IMedicalAgentService agentService) { this.agentService = agentService; }
    @Override
    public AgentDispatchResultVO apply(AgentDispatchCommandEntity request, DynamicContext context) {
        if (context.getOutput() != null) {
            agentService.streamAnswer(request.message(), request.chatId(), context.getRoute(), request.spaceId(),
                    request.medical(), context.getOutput(), request.skillInstructions(), request.supplementalHistory());
            return new AgentDispatchResultVO(context.getRoute(), null, null);
        }
        return new AgentDispatchResultVO(context.getRoute(), null, agentService.doChat(request.message(), request.chatId(),
                context.getRoute(), request.spaceId(), request.medical(), request.skillInstructions()));
    }
}
