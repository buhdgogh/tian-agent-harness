package com.tianaiagent.domain.agent.service.dispatch;

import com.tianaiagent.domain.agent.service.IAgentDispatchService;
import com.tianaiagent.domain.agent.model.entity.AgentDispatchCommandEntity;
import com.tianaiagent.domain.agent.model.valobj.AgentDispatchResultVO;
import com.tianaiagent.domain.agent.adapter.port.AgentDispatchOutput;
import com.tianaiagent.domain.agent.service.dispatch.factory.AgentDispatchStrategyFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;

@Service
public class MedicalDispatchService implements IAgentDispatchService {
    private final AgentDispatchStrategyFactory factory;
    public MedicalDispatchService(AgentDispatchStrategyFactory factory) { this.factory = factory; }

    public Map<String, Object> dispatch(String message, String chatId, String ownerId, String spaceId, boolean medical,
                                        String skillInstructions) {
        return execute(new AgentDispatchCommandEntity(message, chatId, ownerId, spaceId, medical, skillInstructions,
                false, List.of()), null).response();
    }

    public void stream(String message, String chatId, String ownerId, String spaceId, boolean medical, AgentDispatchOutput output,
                       String skillInstructions, boolean localWorkspace, List<Message> supplementalHistory) {
        execute(new AgentDispatchCommandEntity(message, chatId, ownerId, spaceId, medical, skillInstructions,
                localWorkspace, supplementalHistory), output);
    }

    private AgentDispatchResultVO execute(AgentDispatchCommandEntity request, AgentDispatchOutput output) {
        try {
            return factory.apply(request, output);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("任务分发决策树执行失败", failure);
        }
    }
}
