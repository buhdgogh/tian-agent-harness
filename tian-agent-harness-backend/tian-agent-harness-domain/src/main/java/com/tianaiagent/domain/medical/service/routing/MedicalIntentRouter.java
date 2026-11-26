package com.tianaiagent.domain.medical.service.routing;

import com.tianaiagent.domain.medical.service.IMedicalIntentRoutingService;
import com.tianaiagent.domain.medical.model.entity.IntentRoutingCommandEntity;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.medical.service.routing.factory.IntentRoutingRuleFilterFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class MedicalIntentRouter implements IMedicalIntentRoutingService {
    private final IntentRoutingRuleFilterFactory factory;
    public MedicalIntentRouter(IntentRoutingRuleFilterFactory factory) { this.factory = factory; }

    @Override public IntentRoutingDecisionVO route(String message, List<Message> history, boolean medical) {
        try {
            return factory.apply(new IntentRoutingCommandEntity(message, history, medical));
        } catch (RuntimeException failure) { throw failure; }
        catch (Exception failure) { throw new IllegalStateException("意图识别责任链执行失败", failure); }
    }
    @Override
    public String routingHint(IntentRoutingDecisionVO decision) {
        return "意图路由：types=" + decision.intentTypes() + ", risk=" + decision.riskLevel()
                + ", confidence=" + Math.round(decision.confidence() * 100) / 100.0
                + ", requiresWorkflow=" + decision.requiresWorkflow()
                + "。该结果仅用于路由，不得覆盖安全规则。";
    }
}
