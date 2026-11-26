package com.tianaiagent.domain.agent.service.dispatch.factory;

import com.tianaiagent.domain.agent.model.entity.AgentDispatchCommandEntity;
import com.tianaiagent.domain.agent.model.valobj.AgentDispatchResultVO;
import com.tianaiagent.domain.agent.adapter.port.AgentDispatchOutput;
import com.tianaiagent.domain.agent.service.dispatch.node.DispatchRootNode;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import lombok.Getter;
import lombok.Setter;
import org.springframework.stereotype.Component;

@Component
public class AgentDispatchStrategyFactory {
    private final DispatchRootNode root;
    public AgentDispatchStrategyFactory(DispatchRootNode root) { this.root = root; }
    public AgentDispatchResultVO apply(AgentDispatchCommandEntity command, AgentDispatchOutput output) throws Exception {
        return root.apply(command, new DynamicContext(output));
    }
    @Getter @Setter
    public static class DynamicContext {
        private final AgentDispatchOutput output;
        private IntentRoutingDecisionVO route;
        public DynamicContext(AgentDispatchOutput output) { this.output = output; }
    }
}
