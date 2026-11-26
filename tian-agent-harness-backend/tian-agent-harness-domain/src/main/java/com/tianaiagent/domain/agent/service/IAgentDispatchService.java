package com.tianaiagent.domain.agent.service;

import com.tianaiagent.domain.agent.adapter.port.AgentDispatchOutput;
import org.springframework.ai.chat.messages.Message;

import java.util.List;
import java.util.Map;

public interface IAgentDispatchService {
    default Map<String, Object> dispatch(String message, String chatId, String ownerId, String spaceId) {
        return dispatch(message, chatId, ownerId, spaceId, true);
    }

    default Map<String, Object> dispatch(String message, String chatId, String ownerId, String spaceId, boolean medical) {
        return dispatch(message, chatId, ownerId, spaceId, medical, "");
    }

    default void stream(String message, String chatId, String ownerId, String spaceId, boolean medical, AgentDispatchOutput output) {
        stream(message, chatId, ownerId, spaceId, medical, output, "");
    }

    default void stream(String message, String chatId, String ownerId, String spaceId, boolean medical, AgentDispatchOutput output,
                       String skillInstructions) {
        stream(message, chatId, ownerId, spaceId, medical, output, skillInstructions, false);
    }

    default void stream(String message, String chatId, String ownerId, String spaceId, boolean medical, AgentDispatchOutput output,
                       String skillInstructions, boolean localWorkspace) {
        stream(message, chatId, ownerId, spaceId, medical, output, skillInstructions, localWorkspace, List.of());
    }

    Map<String, Object> dispatch(String message, String chatId, String ownerId, String spaceId, boolean medical,
                                 String skillInstructions);

    void stream(String message, String chatId, String ownerId, String spaceId, boolean medical, AgentDispatchOutput output,
                String skillInstructions, boolean localWorkspace, List<Message> supplementalHistory);
}
