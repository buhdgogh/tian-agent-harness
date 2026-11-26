package com.tianaiagent.domain.agent.adapter.port;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;

public interface AgentDispatchOutput extends AgentAnswerOutput {
    void route(IntentRoutingDecisionVO decision);
    void workflow(TaskRecord task);
}
