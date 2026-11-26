package com.tianaiagent.domain.medical.service.routing.filter;

import com.tianaiagent.domain.medical.adapter.port.IIntentClassificationPort;
import com.tianaiagent.domain.medical.model.valobj.IntentClassificationVO;
import com.tianaiagent.domain.medical.adapter.port.IMedicalQueryRewritePort;
import org.springframework.ai.chat.messages.*;
import java.util.*;

import com.tianaiagent.domain.medical.model.entity.IntentRoutingCommandEntity;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.medical.service.routing.factory.IntentRoutingRuleFilterFactory.DynamicContext;
import org.springframework.stereotype.Component;

@Component
public class ModelIntentFilter implements IIntentRoutingFilter {
    private final IIntentClassificationPort classification;
    private static final int MAX_HISTORY_MESSAGES = 8;
    private static final int MAX_HISTORY_CHARS = 4000;
    private final IMedicalQueryRewritePort queryRewriter;
    public ModelIntentFilter(IIntentClassificationPort classification, IMedicalQueryRewritePort queryRewriter) {
        this.classification = classification;
        this.queryRewriter = queryRewriter;
    }
    @Override
    public IntentRoutingDecisionVO apply(IntentRoutingCommandEntity request, DynamicContext context) {
        String standalone = rewrite(request.message(), request.history());
        try {
            List<String> allowed = new ArrayList<>(context.getKeywords().keySet());
            allowed.add("OTHER");
            IntentClassificationVO result = classification.classify(standalone, allowed, request.medical());
            List<String> intents = normalizeIntents(result == null ? null : result.intentTypes(), allowed);
            double confidence = result == null ? 0.5 : Math.max(0, Math.min(1, result.confidence()));
            boolean workflow = result != null && (result.requiresWorkflow() || intents.size() > 1);
            return new IntentRoutingDecisionVO(standalone, intents, confidence, "LLM", workflow, context.getRiskLevel());
        } catch (RuntimeException failure) {
            List<String> fallback = context.getMatched().isEmpty() ? List.of("OTHER")
                    : context.getMatched().stream().map(Map.Entry::getKey).limit(2).toList();
            return new IntentRoutingDecisionVO(standalone, fallback, 0.4, "KEYWORD_FALLBACK",
                    fallback.size() > 1, context.getRiskLevel());
        }
    }
    private static List<String> normalizeIntents(List<String> values, List<String> allowed) {
        if (values == null) return List.of("OTHER");
        List<String> result = new ArrayList<>();
        for (String value : values) {
            String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
            if (allowed.contains(normalized) && !result.contains(normalized)) result.add(normalized);
        }
        return result.isEmpty() ? List.of("OTHER") : List.copyOf(result);
    }

    private String rewrite(String message, List<Message> history) {
        if (history == null || history.isEmpty()) return message.trim();
        int start = Math.max(0, history.size() - MAX_HISTORY_MESSAGES);
        StringBuilder context = new StringBuilder();
        for (int index = start; index < history.size(); index++) {
            Message item = history.get(index);
            if (!(item instanceof UserMessage) && !(item instanceof AssistantMessage)) continue;
            String text = item.getText();
            if (text == null || text.isBlank() || context.length() + text.length() > MAX_HISTORY_CHARS) continue;
            context.append(item instanceof UserMessage ? "用户：" : "助手：").append(text).append('\n');
        }
        if (context.isEmpty()) return message.trim();
        try {
            String rewritten = queryRewriter.doQueryRewrite("""
                    仅在当前问题有指代或省略时使用历史补全，问题本身完整时原样返回。只输出问题。
                    历史对话：
                    %s
                    当前问题：%s
                    """.formatted(context, message));
            return rewritten == null || rewritten.isBlank() ? message.trim() : rewritten.trim();
        } catch (RuntimeException ignored) {
            return message.trim();
        }
    }
}
