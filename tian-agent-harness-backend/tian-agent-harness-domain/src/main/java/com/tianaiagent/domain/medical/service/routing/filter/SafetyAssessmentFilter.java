package com.tianaiagent.domain.medical.service.routing.filter;

import com.tianaiagent.domain.medical.service.MedicalSafetyService;
import java.util.List;

import com.tianaiagent.domain.medical.model.entity.IntentRoutingCommandEntity;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.medical.service.routing.factory.IntentRoutingRuleFilterFactory.DynamicContext;
import org.springframework.stereotype.Component;

@Component
public class SafetyAssessmentFilter implements IIntentRoutingFilter {
    private final MedicalSafetyService safetyService;
    public SafetyAssessmentFilter(MedicalSafetyService safetyService) { this.safetyService = safetyService; }
    @Override
    public IntentRoutingDecisionVO apply(IntentRoutingCommandEntity request, DynamicContext context) {
        String message = request.message();
        if (message == null || message.isBlank()) throw new IllegalArgumentException("消息不能为空");
        var risk = request.medical() ? safetyService.assess(message) : null;
        context.setRiskLevel(risk == null ? "UNASSESSED" : risk.level());
        return risk != null && risk.emergency()
                ? new IntentRoutingDecisionVO(message.trim(), List.of("EMERGENCY"), 1.0, "KEYWORD", false, context.getRiskLevel())
                : null;
    }
}
