package com.tianaiagent.domain.medical.model.valobj;

import java.util.List;
import java.util.Map;

/** 不可变的意图分类词表。 */
public final class IntentRoutingPolicyVO {
    private IntentRoutingPolicyVO() {}
    public static final String TOOL_INVENTORY = "TOOL_INVENTORY";
    public static final String MCP_TOOL_INVENTORY = "MCP_TOOL_INVENTORY";
    private static final Map<String, List<String>> KEYWORDS = Map.of(
            "MEDICATION", List.of("用药", "药物", "剂量", "处方", "禁忌", "不良反应", "相互作用"),
            "KNOWLEDGE_QUERY", List.of("指南", "文献", "证据", "研究", "知识库", "检索", "来源"),
            "DOCUMENT_PROCESSING", List.of("pdf", "word", "文档", "解析", "上传", "入库"),
            "REPORT_GENERATION", List.of("报告", "总结", "整理", "导出", "生成pdf"),
            "GENERAL_HEALTH", List.of("是什么", "为什么", "症状", "检查", "预防", "健康"));

    private static final Map<String, List<String>> GENERAL_KEYWORDS = Map.of(
            "KNOWLEDGE_QUERY", List.of("知识库", "检索", "来源", "资料"),
            "DOCUMENT_PROCESSING", List.of("pdf", "word", "文档", "解析", "入库"),
            "REPORT_GENERATION", List.of("报告", "总结", "整理", "导出", "生成pdf"));


    public static Map<String, List<String>> keywords(boolean medical) {
        return medical ? KEYWORDS : GENERAL_KEYWORDS;
    }
}
