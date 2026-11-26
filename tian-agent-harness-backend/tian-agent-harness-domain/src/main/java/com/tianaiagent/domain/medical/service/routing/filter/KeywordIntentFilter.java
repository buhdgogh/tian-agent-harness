package com.tianaiagent.domain.medical.service.routing.filter;

import java.util.*;

import com.tianaiagent.domain.medical.model.entity.IntentRoutingCommandEntity;
import com.tianaiagent.domain.medical.model.valobj.IntentRoutingDecisionVO;
import com.tianaiagent.domain.medical.service.routing.factory.IntentRoutingRuleFilterFactory.DynamicContext;
import org.springframework.stereotype.Component;

@Component
public class KeywordIntentFilter implements IIntentRoutingFilter {
    @Override
    public IntentRoutingDecisionVO apply(IntentRoutingCommandEntity request, DynamicContext context) {
        Map<String, Integer> scores = keywordScores(request.message(), context.getKeywords());
        context.setMatched(scores.entrySet().stream()
                .filter(entry -> entry.getValue() > 0)
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .toList());
        if (!context.getMatched().isEmpty() && context.getMatched().getFirst().getValue() >= 2 &&
                (context.getMatched().size() == 1 || context.getMatched().get(1).getValue() == 0)) {
            return new IntentRoutingDecisionVO(request.message().trim(), List.of(context.getMatched().getFirst().getKey()), 0.9,
                    "KEYWORD", false, context.getRiskLevel());
        }

        return null;
    }
    private static Map<String, Integer> keywordScores(String message, Map<String, List<String>> keywords) {
        String normalized = message.toLowerCase(Locale.ROOT);
        Map<String, Integer> result = new LinkedHashMap<>();
        keywords.forEach((intent, words) -> result.put(intent,
                (int) words.stream().filter(normalized::contains).count()));
        return result;
    }
}
