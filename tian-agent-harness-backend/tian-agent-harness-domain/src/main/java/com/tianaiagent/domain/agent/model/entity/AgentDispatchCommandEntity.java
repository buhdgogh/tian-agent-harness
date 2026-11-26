package com.tianaiagent.domain.agent.model.entity;
import org.springframework.ai.chat.messages.Message;
import java.util.List;

public record AgentDispatchCommandEntity(String message, String chatId, String ownerId, String spaceId, boolean medical,
                                         String skillInstructions, boolean localWorkspace, List<Message> supplementalHistory) {}
