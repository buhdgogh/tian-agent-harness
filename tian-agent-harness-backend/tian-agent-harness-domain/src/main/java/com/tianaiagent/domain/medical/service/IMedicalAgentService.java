package com.tianaiagent.domain.medical.service;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.agent.adapter.port.AgentAnswerOutput;
import org.springframework.ai.chat.messages.Message;
import java.util.List;

/** 供任务分发使用的目标领域服务契约。 */
public interface IMedicalAgentService {
    List<Message> getChatMessages(String chatId);
    String doChat(String message, String chatId, IntentRoutingDecisionVO route, String spaceId, boolean medical, String skills);
    void streamAnswer(String message, String chatId, IntentRoutingDecisionVO route, String spaceId, boolean medical,
                      AgentAnswerOutput output, String skills, List<Message> history);
}
