package com.tianaiagent.domain.agent.adapter.repository;

import com.tianaiagent.domain.agent.model.valobj.AgentPreset;
import com.tianaiagent.domain.agent.model.valobj.AgentPreset.Kind;

import java.util.List;
import java.util.Optional;

public interface AgentPresetStore {
    record SkillSummary(String id, String name, String description) {}

    List<AgentPreset> list(String ownerId, Kind kind);
    List<SkillSummary> enabledSkillSummaries(String ownerId);
    Optional<AgentPreset> enabledSkill(String ownerId, String id);
    void insert(String ownerId, Kind kind, AgentPreset preset);
    boolean update(String ownerId, Kind kind, AgentPreset preset);
    boolean delete(String ownerId, Kind kind, String id);
    default String readSkillResource(String ownerId, String id, String relativePath) {
        throw new IllegalArgumentException("当前 Skill 存储不支持配套资源");
    }
    default List<String> listSkillResources(String ownerId, String id) { return List.of(); }
}
