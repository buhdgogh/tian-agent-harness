package com.tianaiagent.domain.medical.service.routing.factory;

import cn.bugstack.wrench.design.framework.link.model2.LinkArmory;

import cn.bugstack.wrench.design.framework.link.model2.chain.BusinessLinkedList;
import com.tianaiagent.domain.medical.model.entity.IntentRoutingCommandEntity;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingPolicyVO;
import com.tianaiagent.domain.medical.service.routing.filter.*;
import lombok.Getter;
import lombok.Setter;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Map;

/** 固定节点顺序，组装一次；每次识别使用独立上下文。 */
@Component
public class IntentRoutingRuleFilterFactory {
    private final BusinessLinkedList<IntentRoutingCommandEntity, DynamicContext, IntentRoutingDecisionVO> chain;

    public IntentRoutingRuleFilterFactory(SafetyAssessmentFilter safety, ToolInventoryFilter inventory,
                                          KeywordIntentFilter keywords, ModelIntentFilter model) {
        chain = new LinkArmory<IntentRoutingCommandEntity, DynamicContext, IntentRoutingDecisionVO>(
                "intent-routing", safety, inventory, keywords, model).getLogicLink();
    }

    public IntentRoutingDecisionVO apply(IntentRoutingCommandEntity command) throws Exception {
        return chain.apply(command, new DynamicContext(command.medical()));
    }

    @Getter @Setter
    public static class DynamicContext {
        private final Map<String, List<String>> keywords;
        private String riskLevel = "UNASSESSED";
        private List<Map.Entry<String, Integer>> matched = List.of();
        public DynamicContext(boolean medical) { keywords = IntentRoutingPolicyVO.keywords(medical); }
    }
}
