package com.tianaiagent.domain.medical.model.valobj;

import java.util.List;

/** 路由结果保持现有 JSON 字段，与模型厂商和传输方式无关。 */
public record IntentRoutingDecisionVO(String standaloneQuestion, List<String> intentTypes,
                                      double confidence, String strategy, boolean requiresWorkflow,
                                      String riskLevel) {}
