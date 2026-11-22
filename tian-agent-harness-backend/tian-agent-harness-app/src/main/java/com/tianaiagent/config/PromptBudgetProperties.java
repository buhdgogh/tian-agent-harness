package com.tianaiagent.config;

import com.tianaiagent.infrastructure.gateway.model.PromptBudgetGuard;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Map;

@ConfigurationProperties("agent.models.prompt-budget")
record PromptBudgetProperties(@DefaultValue("32768") int contextWindow,
                              @DefaultValue("4096") int outputReserve,
                              @DefaultValue("cl100k_base") String tokenizer,
                              @DefaultValue("0.80") double triggerRatio,
                              @DefaultValue("1024") int safetyTokens,
                              @DefaultValue("10000") int cacheEntries,
                              Map<String, PromptBudgetGuard.Limits> models) {
    PromptBudgetProperties {
        models = models == null ? Map.of() : Map.copyOf(models);
    }

    PromptBudgetGuard guard() {
        return new PromptBudgetGuard(new PromptBudgetGuard.Limits(contextWindow, outputReserve, tokenizer),
                models, triggerRatio, safetyTokens, cacheEntries);
    }
}
