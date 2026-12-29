package com.tianaiagent.domain.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.task.service.AsyncTaskCenter.TaskContext;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

final class WorkflowStepCheckpoint {
    private static final ThreadLocal<WorkflowStepCheckpoint> CURRENT = new ThreadLocal<>();
    private final TaskContext context;
    private final ObjectMapper mapper;
    private final String prefix;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private final Supplier<?> receipts;

    WorkflowStepCheckpoint(TaskContext context, ObjectMapper mapper, String prefix) {
        this(context, mapper, prefix, () -> null);
    }

    WorkflowStepCheckpoint(TaskContext context, ObjectMapper mapper, String prefix, Supplier<?> receipts) {
        this.context = context;
        this.mapper = mapper;
        this.prefix = prefix;
        this.receipts = receipts;
    }

    static WorkflowStepCheckpoint current() { return CURRENT.get(); }

    <T> T execute(Supplier<T> action) {
        var previous = CURRENT.get();
        CURRENT.set(this);
        try { return action.get(); }
        finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    AssistantMessage response(int turn, Supplier<AssistantMessage> generate) {
        String key = prefix + "/response/" + turn;
        var saved = context.checkpoint(key);
        if (saved != null) {
            var output = mapper.convertValue(saved, Response.class);
            return new AssistantMessage(output.text(), Map.of(), output.calls());
        }
        var output = generate.get();
        context.checkpoint(key, mapper.valueToTree(new Response(output.getText(), output.getToolCalls())));
        return output;
    }

    ToolCallback wrap(int turn, ToolCallback tool) {
        String name = tool.getToolDefinition().name();
        if (ToolSearchSession.TOOL_NAME.equals(name)) return tool;
        return new ToolCallback() {
            @Override public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() { return tool.getToolDefinition(); }
            @Override public org.springframework.ai.tool.metadata.ToolMetadata getToolMetadata() { return tool.getToolMetadata(); }
            @Override public String call(String args) { return invoke(turn, name, args, () -> tool.call(args)); }
            @Override public String call(String args, ToolContext toolContext) {
                return invoke(turn, name, args, () -> tool.call(args, toolContext));
            }
        };
    }

    private String invoke(int turn, String name, String arguments, Supplier<String> call) {
        String key = prefix + "/tool/" + turn + "/" + digest(name + "\n" + arguments);
        synchronized (locks.computeIfAbsent(key, ignored -> new Object())) {
            var saved = context.checkpoint(key);
            if (saved != null) {
                if ("RETURNED".equals(saved.path("status").asText())) return saved.get("result").asText(null);
                if (!context.consumeDesktopCommandRetry(key)) {
                    context.verifyToolResults(prefix + "/tool/");
                    throw new IllegalStateException("需人工核对工具执行结果：" + name);
                }
            }
            var operation = mapper.createObjectNode().put("name", name).put("status", "STARTED");
            if ("TEST".equals(name) && prefix.startsWith("desktop/role/")) {
                try {
                    var command = mapper.readTree(arguments).path("command").asText();
                    if (!command.isBlank()) operation.put("command", command);
                } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
                    throw new IllegalArgumentException("测试命令参数无效", malformed);
                }
            }
            context.checkpoint(key, operation);
            String result = call.get();
            // Gateway timeouts and exceptions may occur after an external side effect.
            if (result == null || result.startsWith("Tool execution failed:")) {
                throw new IllegalStateException("需人工核对工具执行结果：" + name);
            }
            var returned = operation.deepCopy().put("status", "RETURNED").put("result", result);
            Object latestReceipts = receipts.get();
            if (latestReceipts != null) returned.set("receipts", mapper.valueToTree(latestReceipts));
            var run = AgentRunContext.current();
            if (run != null) returned.set("sources", mapper.valueToTree(run.checkpointSources()));
            context.checkpoint(key, returned);
            return result;
        }
    }

    void verifyToolResults() { context.verifyToolResults(prefix + "/tool/"); }

    static void restoreSources(TaskContext context, ObjectMapper mapper) {
        var run = AgentRunContext.current();
        if (run == null) return;
        context.toolCheckpoints().stream().map(value -> value.path("sources")).filter(com.fasterxml.jackson.databind.JsonNode::isObject)
                .max(java.util.Comparator.comparingInt(com.fasterxml.jackson.databind.JsonNode::size))
                .ifPresent(value -> run.restoreCheckpointSources(mapper.convertValue(value,
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String,
                                com.tianaiagent.domain.agent.model.valobj.WorkflowModels.KnowledgeSource>>() {})));
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    record Response(String text, List<AssistantMessage.ToolCall> calls) {}
}
