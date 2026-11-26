package com.tianaiagent.domain.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.agent.model.entity.ToolAuditRecord;
import com.tianaiagent.domain.agent.model.entity.AgentRun;

import com.tianaiagent.domain.agent.service.middleware.AgentMiddlewarePipeline;
import com.tianaiagent.domain.agent.service.middleware.ToolMiddleware;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 统一工具执行边界：黑名单、参数大小、并发、超时和审计。
 * 高风险工具默认关闭，避免模型因提示词注入获得任意系统权限。
 */
@Service
public class ToolGateway {
    private final AgentMiddlewarePipeline middleware;
    private final ToolMiddleware auditMiddleware = this::auditInvocation;
    private final ToolMiddleware policyMiddleware = this::checkPolicy;
    private final ToolMiddleware executionMiddleware = this::executeTool;
    private final ObjectMapper mapper;
    private final Set<String> blockedTools;          // 黑名单集合
    private final int maxArgumentChars;              // 参数大小限制
    private final long timeoutSeconds;               // 超时时间
    private final Semaphore permits;                 // 并发信号量
    private final AsyncTaskExecutor executor;        // 工具执行线程池
    private final ArrayDeque<ToolAuditRecord> audits = new ArrayDeque<>();// 审计记录队列(环形队列，保留最近的500次工具调用记录)
    private final int auditCapacity;                 // 审计容量

    public ToolGateway(
            @Value("${agent.tool-gateway.blocked-tools:}") List<String> blockedTools,
            @Value("${agent.tool-gateway.max-argument-chars:20000}") int maxArgumentChars,
            @Value("${agent.tool-gateway.timeout-seconds:30}") long timeoutSeconds,
            @Value("${agent.tool-gateway.max-concurrency:8}") int maxConcurrency,
            @Value("${agent.tool-gateway.audit-capacity:500}") int auditCapacity,
            @Qualifier("toolGatewayExecutor") AsyncTaskExecutor executor,
            ObjectMapper mapper, AgentMiddlewarePipeline middleware) {
        this.middleware = middleware;
        this.mapper = mapper;
        this.blockedTools = Set.copyOf(blockedTools);
        this.maxArgumentChars = maxArgumentChars;
        this.timeoutSeconds = timeoutSeconds;
        this.permits = new Semaphore(maxConcurrency);
        this.executor = executor;
        this.auditCapacity = auditCapacity;
    }

    public ToolCallback[] guard(ToolCallback[] callbacks) {
        return Arrays.stream(callbacks).map(this::guard).toArray(ToolCallback[]::new);
    }

    /** 通过统一中间件链包装工具，保留强制校验、执行限制与审计。 */
    public ToolCallback guard(ToolCallback delegate) {
        return guard(delegate, timeoutSeconds);
    }

    ToolCallback guard(ToolCallback delegate, long invocationTimeoutSeconds) {
        return middleware.wrapTool(delegate, invocationTimeoutSeconds, auditMiddleware, policyMiddleware, executionMiddleware);
    }

    private ToolMiddleware.Result checkPolicy(ToolMiddleware.Invocation invocation, ToolMiddleware.Call next) {
        String name = invocation.callback().getToolDefinition().name();
        if (blockedTools.contains(name)) {
            return new ToolMiddleware.Result("Tool blocked by gateway policy: " + name, "BLOCKED", "工具未获授权");
        }
        if (invocation.arguments() != null && invocation.arguments().length() > maxArgumentChars) {
            return new ToolMiddleware.Result("Tool arguments exceed gateway limit", "REJECTED", "参数超过大小限制");
        }
        return next.invoke(invocation);
    }

    private ToolMiddleware.Result executeTool(ToolMiddleware.Invocation invocation, ToolMiddleware.Call next) {
        boolean acquired = false;
        Future<ToolMiddleware.Result> future = null;
        try {
            acquired = permits.tryAcquire(1, TimeUnit.SECONDS);
            if (!acquired) throw new IllegalStateException("工具网关并发已满");
            future = executor.submit(() -> next.invoke(invocation));
            return future.get(invocation.timeoutSeconds(), TimeUnit.SECONDS);
        } catch (Exception failure) {
            if (future != null) future.cancel(true);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return new ToolMiddleware.Result("Tool execution failed: " + failure.getMessage(), "FAILED", failure.getMessage());
        } finally {
            if (acquired) permits.release();
        }
    }

    private ToolMiddleware.Result auditInvocation(ToolMiddleware.Invocation invocation, ToolMiddleware.Call next) {
        String id = UUID.randomUUID().toString().replace("-", "");
        long started = System.nanoTime();
        String digest = digest(invocation.arguments());
        ToolMiddleware.Result result;
        try {
            result = next.invoke(invocation);
            if ("SUCCESS".equals(result.status())) {
                String failure = resultFailure(result.value());
                if (failure != null) result = new ToolMiddleware.Result(result.value(), "FAILED", failure);
            }
        } catch (RuntimeException failure) {
            result = new ToolMiddleware.Result("Tool execution failed: " + failure.getMessage(), "FAILED", failure.getMessage());
        }
        audit(id, invocation.callback().getToolDefinition().name(), result.status(), started, digest, result.reason());
        return result;
    }

    private String resultFailure(String result) {
        if (result == null) return null;
        String json = result.stripLeading();
        if (!json.startsWith("{") && !json.startsWith("\"")) return null;
        try {
            var payload = mapper.readTree(json);
            if (payload.isTextual() && payload.textValue().stripLeading().startsWith("{")) {
                payload = mapper.readTree(payload.textValue());
            }
            var ok = payload.path("ok");
            if (!ok.isBoolean() || ok.booleanValue()) return null;
            String code = payload.path("errorCode").asText();
            return code.matches("[A-Z][A-Z0-9_]{0,63}") ? code : "TOOL_RESULT_ERROR";
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /**
     *
     * @return 返回工具调用列表（列表逆置，第一条是最近的一次调用）
     */
    public synchronized List<ToolAuditRecord> recentAudits() {
        return audits.stream().toList().reversed();
    }

    /**
     * 向审计记录中添加工具调用记录
     * @param id
     * @param toolName
     * @param status
     * @param started
     * @param digest
     * @param error
     */
    private synchronized void audit(String id, String toolName, String status, long started,
                                    String digest, String error) {
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        audits.addLast(new ToolAuditRecord(id, toolName, status,
                duration, digest, error,
                Instant.now().toString()));
        while (audits.size() > auditCapacity) audits.removeFirst();
        var run = AgentRunContext.current();
        if (run != null) {
            run.event(new AgentRun.Event("TOOL", toolName, null, null, status,
                    Instant.now().minusMillis(duration), duration, null, null, null,
                    error != null && error.matches("[A-Z][A-Z0-9_]{0,63}") ? error : null, id, digest));
        }
    }

    /**
     * 生成简短的工具调用的参数摘要（区分不同的调用、统计相同参数的调用次数）
     * @param value 参数列表
     * @return
     */
    static String digest(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes, 0, 8);
        } catch (Exception e) {
            return "unavailable";
        }
    }
}
