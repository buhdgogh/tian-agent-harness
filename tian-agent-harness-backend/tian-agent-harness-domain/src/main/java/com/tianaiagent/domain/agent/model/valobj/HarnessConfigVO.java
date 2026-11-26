package com.tianaiagent.domain.agent.model.valobj;

/** First iteration: supplementary instructions and the general ReAct step budget only. */
public record HarnessConfigVO(String instructions, int maxSteps) {
    public HarnessConfigVO {
        instructions = instructions == null ? "" : instructions.strip();
        if (instructions.length() > 4000 || maxSteps < 4 || maxSteps > 24) {
            throw new IllegalArgumentException("Harness 补充指令最多 4000 字符，执行步数须在 4 至 24 之间");
        }
    }

    public static HarnessConfigVO defaults() { return new HarnessConfigVO("", 16); }
}
