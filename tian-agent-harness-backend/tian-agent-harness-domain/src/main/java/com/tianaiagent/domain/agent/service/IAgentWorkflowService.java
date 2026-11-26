package com.tianaiagent.domain.agent.service;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;

public interface IAgentWorkflowService {
    TaskRecord submit(String objective, String chatId, String ownerId, boolean reviewEnabled,
                      String spaceId, boolean medical, String skills);
}
