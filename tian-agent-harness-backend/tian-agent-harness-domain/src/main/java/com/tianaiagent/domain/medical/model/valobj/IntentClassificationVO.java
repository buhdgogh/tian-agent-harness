package com.tianaiagent.domain.medical.model.valobj;

import java.util.List;

public record IntentClassificationVO(List<String> intentTypes, double confidence, boolean requiresWorkflow) {}
