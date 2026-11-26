package com.tianaiagent.infrastructure.gateway.model;

import com.tianaiagent.domain.agent.service.middleware.ModelMiddleware;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingRegistry;
import com.knuddels.jtokkit.api.EncodingType;
import com.tianaiagent.domain.agent.model.entity.AgentRun;
import com.tianaiagent.domain.agent.service.AgentRunAudit;
import com.tianaiagent.types.exception.ModelUnavailableException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.PropertyAccessorFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Local preflight of every routed request. No prompt text is retained in the token cache or trace. */
public final class PromptBudgetGuard implements ModelMiddleware {
    @Override public ChatResponse call(Invocation invocation, Call next) {
        return next.call(invocation.withPrompt(prepare(invocation.provider(), invocation.model(), invocation.prompt(),
                invocation.defaults(), invocation.run())));
    }

    @Override public Flux<ChatResponse> stream(Invocation invocation, Stream next) {
        return Flux.defer(() -> next.stream(invocation.withPrompt(prepare(invocation.provider(),
                invocation.model(), invocation.prompt(), invocation.defaults(), invocation.run()))));
    }

    private final EncodingRegistry encodings = Encodings.newLazyEncodingRegistry();
    private final ObjectMapper json = new ObjectMapper();
    private final Cache<TokenKey, Integer> counts;
    private final Limits defaults;
    private final Map<String, Limits> models;
    private final double triggerRatio;
    private final int safetyTokens;

    public record Limits(int contextWindow, int outputReserve, String tokenizer) {
        public Limits {
            if (contextWindow < 32 || outputReserve < 1 || outputReserve >= contextWindow) {
                throw new IllegalArgumentException("模型上下文窗口必须大于输出预留，且至少为 32 Token");
            }
            EncodingType.valueOf(tokenizer.toUpperCase(Locale.ROOT));
        }
    }

    public PromptBudgetGuard(Limits defaults, Map<String, Limits> models, double triggerRatio,
                             int safetyTokens, int cacheEntries) {
        if (!Double.isFinite(triggerRatio) || triggerRatio <= 0 || triggerRatio >= 1
                || safetyTokens < 0 || cacheEntries < 1) throw new IllegalArgumentException("上下文预算配置无效");
        this.defaults = defaults;
        this.models = Map.copyOf(models);
        this.triggerRatio = triggerRatio;
        this.safetyTokens = safetyTokens;
        counts = Caffeine.newBuilder().maximumSize(cacheEntries).expireAfterAccess(Duration.ofMinutes(30))
                .recordStats().build();
    }

    public static PromptBudgetGuard defaults() {
        return new PromptBudgetGuard(new Limits(32_768, 4096, "cl100k_base"), Map.of(), 0.8, 1024, 10_000);
    }

    public Prompt prepare(String provider, String model, Prompt prompt, ChatOptions modelDefaults, AgentRunAudit.Run run) {
        if (prompt.getOptions() != null && prompt.getOptions().getModel() != null && !prompt.getOptions().getModel().isBlank()) {
            model = prompt.getOptions().getModel();
        }
        Limits limits = models.getOrDefault(provider, models.getOrDefault(model, defaults));
        Instant started = Instant.now();
        int before = 0, after = 0, removed = 0;
        int requestedOutput = maxOutput(prompt.getOptions());
        int reserve = Math.max(limits.outputReserve(), requestedOutput > 0 ? requestedOutput : maxOutput(modelDefaults));
        int allowed = (int) Math.max(0, Math.min(Math.floor(limits.contextWindow() * triggerRatio),
                (long) limits.contextWindow() - reserve - safetyTokens));
        try {
            int fixed = fixedTokens(prompt.getOptions(), modelDefaults, limits.tokenizer());
            List<WeightedMessage> messages = new ArrayList<>();
            long total = fixed;
            for (Message message : prompt.getInstructions()) {
                int weight = messageTokens(message, limits.tokenizer());
                total += weight;
                messages.add(new WeightedMessage(message, weight));
            }
            if (total > Integer.MAX_VALUE) throw rejected("输入内容过大，无法执行上下文预算检查。");
            before = after = (int) total;
            while (after > allowed) {
                int latestUser = -1;
                for (int i = 0; i < messages.size(); i++) if (messages.get(i).message() instanceof UserMessage) latestUser = i;
                int start = 0;
                while (start < latestUser && messages.get(start).message() instanceof SystemMessage) start++;
                if (start >= latestUser) throw rejected("当前问题、系统提示和工具定义已超过模型输入预算；请缩短输入或选择更大上下文模型。");
                int end = start + 1;
                while (end < latestUser && !(messages.get(end).message() instanceof UserMessage)) end++;
                // Drop a whole old turn; never split a tool call from its responses or remove system instructions.
                for (int i = end - 1; i >= start; i--) {
                    if (!(messages.get(i).message() instanceof SystemMessage)) {
                        after -= messages.remove(i).tokens();
                        removed++;
                    }
                }
            }
            record(run, provider, model, started, removed == 0 ? "WITHIN_BUDGET" : "TRIMMED",
                    before, after, allowed, reserve, removed, limits);
            return removed == 0 ? prompt : new Prompt(messages.stream().map(WeightedMessage::message).toList(), prompt.getOptions());
        } catch (ModelUnavailableException error) {
            record(run, provider, model, started, "REJECTED", before, after, allowed, reserve, removed, limits);
            throw error;
        }
    }

    private int messageTokens(Message message, String encoding) {
        var bean = PropertyAccessorFactory.forBeanPropertyAccess(message);
        if (bean.isReadableProperty("media") && bean.getPropertyValue("media") instanceof Collection<?> media && !media.isEmpty()) {
            throw rejected("当前本地预算检查不支持图片或音频 Token，请使用对应厂商的计数接口。");
        }
        var fields = new LinkedHashMap<String, Object>();
        fields.put("role", message.getMessageType().getValue());
        fields.put("content", message.getText());
        if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) fields.put("tool_calls", assistant.getToolCalls());
        if (message instanceof ToolResponseMessage tool) fields.put("tool_results", tool.getResponses());
        return 8 + tokens(encoding, serialize(fields));
    }

    private int fixedTokens(ChatOptions request, ChatOptions modelDefaults, String encoding) {
        int total = 16;
        Map<String, ToolCallback> callbacks = new LinkedHashMap<>();
        for (ChatOptions options : new ChatOptions[]{modelDefaults, request}) {
            if (options instanceof ToolCallingChatOptions toolOptions && toolOptions.getToolCallbacks() != null) {
                for (ToolCallback callback : toolOptions.getToolCallbacks()) callbacks.put(callback.getToolDefinition().name(), callback);
            }
        }
        for (ChatOptions options : new ChatOptions[]{modelDefaults, request}) {
            if (options == null) continue;
            if (options instanceof ToolCallingChatOptions toolOptions && toolOptions.getToolNames() != null
                    && toolOptions.getToolNames().stream().anyMatch(name -> !callbacks.containsKey(name))) {
                throw rejected("工具名称尚未解析为完整定义，无法完成请求前 Token 检查。");
            }
            var bean = PropertyAccessorFactory.forBeanPropertyAccess(options);
            for (String name : List.of("responseFormat", "responseSchema", "outputSchema")) {
                if (bean.isReadableProperty(name) && bean.getPropertyValue(name) != null) {
                    total = Math.addExact(total, tokens(encoding, serialize(bean.getPropertyValue(name))));
                }
            }
        }
        for (ToolCallback callback : callbacks.values()) {
            var definition = callback.getToolDefinition();
            total = Math.addExact(total, 16 + tokens(encoding, serialize(Map.of("name", definition.name(),
                    "description", definition.description(), "parameters", definition.inputSchema()))));
        }
        return total;
    }

    private int maxOutput(ChatOptions options) {
        if (options == null) return 0;
        int tokens = options.getMaxTokens() == null ? 0 : options.getMaxTokens();
        var bean = PropertyAccessorFactory.forBeanPropertyAccess(options);
        if (bean.isReadableProperty("maxCompletionTokens") && bean.getPropertyValue("maxCompletionTokens") instanceof Number value) {
            tokens = Math.max(tokens, value.intValue());
        }
        return tokens;
    }

    int tokens(String encoding, String text) {
        return counts.get(new TokenKey(encoding, sha256(text)), key -> encodings
                .getEncoding(EncodingType.valueOf(key.encoding().toUpperCase(Locale.ROOT))).countTokensOrdinary(text));
    }

    long cacheMisses() { return counts.stats().missCount(); }
    long cacheHits() { return counts.stats().hitCount(); }

    private String serialize(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw rejected("无法序列化 Prompt，已阻止模型请求。"); }
    }

    private static String sha256(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private void record(AgentRunAudit.Run run, String provider, String model, Instant started, String status,
                        int before, int after, int allowed, int reserve, int removed, Limits limits) {
        if (run == null) return;
        // Keep preflight counts out of usage totals, which are populated from provider billing metadata.
        run.event(new AgentRun.Event("CONTEXT", "请求前上下文检查", provider, model, status, started,
                Duration.between(started, Instant.now()).toMillis(), null, null, null, "LOCAL_BPE_WITH_MARGIN", null,
                serialize(Map.of("inputBefore", before, "inputAfter", after, "inputLimit", allowed,
                        "contextWindow", limits.contextWindow(), "outputReserve", reserve,
                        "tokenizer", limits.tokenizer(), "removedMessages", removed,
                        "cacheHits", cacheHits(), "cacheMisses", cacheMisses()))));
    }

    private static ModelUnavailableException rejected(String message) {
        return new ModelUnavailableException("CONTEXT_BUDGET_EXCEEDED", message);
    }

    private record TokenKey(String encoding, String digest) {}
    private record WeightedMessage(Message message, int tokens) {}
}
