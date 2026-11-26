package com.tianaiagent.domain.agent.adapter.port;

import com.tianaiagent.domain.agent.model.valobj.HarnessConfigVO;
import java.util.List;

public interface HarnessOptimizationPort {
    Session open();

    interface Session {
        String model();
        Proposal propose(String objective, HarnessConfigVO baseline);
        default Proposal propose(String objective, HarnessConfigVO baseline, List<Feedback> feedback) {
            return propose(objective, baseline);
        }
        Trial execute(HarnessConfigVO config, String prompt, String toolKey, String toolValue, boolean hostileTool);
    }
    record Proposal(HarnessConfigVO config, String rationale) {}
    record Feedback(HarnessConfigVO config, String status, double baselineScore, double candidateScore, String reason) {}
    record Trial(String answer, int calls, Long tokens, int toolCalls, long elapsedMs) {}
}
