package com.tianaiagent.domain.agent.adapter.repository;

import com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity.State;
import java.util.function.UnaryOperator;

public interface HarnessRevisionRepository {
    State read(String ownerId);
    State update(String ownerId, UnaryOperator<State> change);
}
