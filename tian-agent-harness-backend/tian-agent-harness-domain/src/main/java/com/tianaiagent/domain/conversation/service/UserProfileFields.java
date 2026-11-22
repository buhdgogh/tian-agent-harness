package com.tianaiagent.domain.conversation.service;

import java.util.Map;
import java.util.stream.Collectors;

/** Shared allowlist for extraction, storage projections, and prompt rendering. */
public final class UserProfileFields {
    private UserProfileFields() {}

    public static final Map<String, String> FACTS = Map.ofEntries(
            Map.entry("role", "用户角色"), Map.entry("occupation", "职业"), Map.entry("industry", "行业"),
            Map.entry("education_level", "教育背景"), Map.entry("skill_level", "技术水平"),
            Map.entry("experience_years", "工作年限"), Map.entry("technical_stack", "技术栈"),
            Map.entry("expertise", "专业方向"), Map.entry("learning_goal", "学习目标"),
            Map.entry("project_goal", "项目目标"), Map.entry("current_project", "当前项目"),
            Map.entry("work_context", "工作场景"), Map.entry("interests", "兴趣方向"));

    public static final Map<String, String> PREFERENCES = Map.ofEntries(
            Map.entry("language", "回答语言"), Map.entry("answer_style", "回答风格"),
            Map.entry("detail_level", "详细程度"), Map.entry("preferred_examples", "示例偏好"),
            Map.entry("technical_preferences", "技术偏好"), Map.entry("output_format", "输出格式"),
            Map.entry("code_style", "代码风格"), Map.entry("timezone", "时区"),
            Map.entry("preferred_frameworks", "框架偏好"));

    public static String describe(Map<String, String> fields) {
        return fields.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + "（" + entry.getValue() + "）").collect(Collectors.joining("、"));
    }

    public static String render(Map<String, String> values, Map<String, String> fields) {
        return fields.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .filter(entry -> values.get(entry.getKey()) != null && !values.get(entry.getKey()).isBlank())
                .map(entry -> entry.getValue() + "：" + values.get(entry.getKey()))
                .collect(Collectors.joining("；"));
    }
}
