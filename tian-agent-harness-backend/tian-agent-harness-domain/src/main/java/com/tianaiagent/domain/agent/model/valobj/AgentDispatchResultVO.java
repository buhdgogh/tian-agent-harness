package com.tianaiagent.domain.agent.model.valobj;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;
import java.util.Map;
public record AgentDispatchResultVO(IntentRoutingDecisionVO route, TaskRecord task, String answer) {
        public Map<String, Object> response() {
            return route.requiresWorkflow() ? Map.of("mode", "WORKFLOW", "route", route, "task", task)
                    : Map.of("mode", "REACT", "route", route, "answer", answer);
        }
    }
