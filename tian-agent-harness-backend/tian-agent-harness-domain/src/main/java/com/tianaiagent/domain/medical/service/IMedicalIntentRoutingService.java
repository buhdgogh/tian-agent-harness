package com.tianaiagent.domain.medical.service;

import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import org.springframework.ai.chat.messages.Message;
import java.util.List;

public interface IMedicalIntentRoutingService {
    IntentRoutingDecisionVO route(String message, List<Message> history, boolean medical);
    default IntentRoutingDecisionVO route(String message, List<Message> history) { return route(message, history, true); }
    String routingHint(IntentRoutingDecisionVO decision);
}
