package com.tianaiagent.domain.agent.model.entity;

import com.tianaiagent.domain.agent.model.valobj.HarnessConfigVO;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record HarnessRevisionEntity(String id, String parentId, String createdAt, String status,
                                    HarnessConfigVO config, String rationale, EvaluationReport report) {
    public record CaseResult(String caseId, boolean heldOut, int repeat, boolean baselinePassed,
                             boolean candidatePassed, int baselineCalls, int candidateCalls,
                             Long baselineTokens, Long candidateTokens, long baselineMs, long candidateMs) {}

    public record EvaluationReport(String suiteVersion, String model, List<CaseResult> cases,
                                    double baselineScore, double candidateScore, boolean passed, String reason) {
        public EvaluationReport { cases = List.copyOf(cases); }
    }

    public record State(String activeId, long generation, Map<String, HarnessRevisionEntity> revisions) {
        public State {
            revisions = Map.copyOf(revisions);
            if (!revisions.containsKey(activeId)) throw new IllegalArgumentException("Harness 活跃版本不存在");
        }
        public HarnessRevisionEntity active() { return revisions.get(activeId); }
        public State put(HarnessRevisionEntity revision, boolean activate) {
            var copy = new LinkedHashMap<>(revisions);
            copy.put(revision.id(), revision);
            if (copy.size() > 100) throw new IllegalStateException("Harness 版本已达 100 个，请先归档历史版本");
            return new State(activate ? revision.id() : activeId, generation + 1, copy);
        }
        public static State initial() {
            var initial = new HarnessRevisionEntity("baseline", null, "1970-01-01T00:00:00Z", "ACCEPTED",
                    HarnessConfigVO.defaults(), "项目默认配置", null);
            return new State(initial.id(), 0, Map.of(initial.id(), initial));
        }
    }
}
