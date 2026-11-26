package com.tianaiagent.domain.agent.service;

import com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity.State;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;

public interface IHarnessEvolutionService {
    State current(String ownerId);
    TaskRecord evolve(String ownerId, String objective, String modelProviderId);
    State rollback(String ownerId, String revisionId);
}
