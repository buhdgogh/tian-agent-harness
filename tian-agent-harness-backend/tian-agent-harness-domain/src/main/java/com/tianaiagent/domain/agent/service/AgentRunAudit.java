package com.tianaiagent.domain.agent.service;

import com.tianaiagent.domain.agent.adapter.repository.HarnessRevisionRepository;
import com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity;
import org.springframework.beans.factory.annotation.Autowired;

import com.tianaiagent.domain.agent.adapter.repository.AgentRunRepository;
import com.tianaiagent.domain.agent.model.entity.AgentRun;
import com.tianaiagent.domain.agent.model.entity.ToolAuditRecord;
import com.tianaiagent.domain.agent.model.valobj.WorkflowModels.KnowledgeSource;
import com.tianaiagent.types.exception.ModelUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

@Service
public class AgentRunAudit {
    private static final Logger log = LoggerFactory.getLogger(AgentRunAudit.class);
    private static final int MAX_EVENTS = 1000;
    private static final int MAX_KNOWLEDGE_SOURCES = 80;
    private final AgentRunRepository repository;
    @Autowired(required = false)
    private HarnessRevisionRepository harnessRevisions;
    private final ConcurrentHashMap<String, Run> active = new ConcurrentHashMap<>();

    public AgentRunAudit(AgentRunRepository repository) { this.repository = repository; }

    public Run start(String ownerId, String kind, String taskId) {
        return start(ownerId, kind, taskId, null);
    }

    public Run start(String ownerId, String kind, String taskId, String modelProviderId) {
        Run parent = AgentRunContext.current();
        if (modelProviderId == null && parent != null && ownerId.equals(parent.ownerId)) {
            modelProviderId = parent.modelProviderId;
        }
        if (parent != null && !ownerId.equals(parent.ownerId)) parent = null;
        Run run = new Run(ownerId, kind, taskId, parent, modelProviderId);
        active.put(run.id, run);
        return run;
    }

    public <T> T call(String owner, String kind, Supplier<T> work) {
        return call(owner, kind, null, work);
    }

    public <T> T call(String owner, String kind, String modelProviderId, Supplier<T> work) {
        Run run = start(owner, kind, null, modelProviderId);
        try {
            T value = AgentRunContext.within(run, work);
            run.finish("COMPLETED");
            return value;
        } catch (RuntimeException | Error e) {
            if (e instanceof ModelUnavailableException modelError) modelError.attachRunId(run.id());
            run.finish("FAILED");
            throw e;
        }
    }

    public <T> Flux<T> stream(String owner, String kind, Supplier<Flux<T>> work) {
        return Flux.defer(() -> {
            Run run = start(owner, kind, null);
            return Flux.defer(() -> AgentRunContext.within(run, work))
                    .contextWrite(context -> context.put(AgentRunContext.REACTOR_KEY, run))
                    .doOnComplete(() -> run.finish("COMPLETED"))
                    .doOnError(error -> run.finish("FAILED"))
                    .doFinally(signal -> {
                        if (signal == reactor.core.publisher.SignalType.CANCEL) run.finish("CANCELLED");
                    });
        });
    }

    public List<AgentRun.Summary> recent(String owner) {
        var running = active.values().stream().filter(run -> owner.equals(run.ownerId)).map(Run::summary).toList();
        var saved = repository.recent(owner, 100);
        var savedIds = new HashSet<String>();
        saved.forEach(summary -> savedIds.add(summary.id()));
        return Stream.concat(saved.stream(), running.stream().filter(summary -> !savedIds.contains(summary.id())))
                .sorted(Comparator.comparing(AgentRun.Summary::startedAt).reversed()).limit(100).toList();
    }

    public Optional<AgentRun> find(String owner, String id) {
        Run run = active.get(id);
        return (run == null ? repository.find(id) : Optional.of(run.snapshot()))
                .filter(snapshot -> owner.equals(snapshot.summary().ownerId()));
    }

    public Optional<List<ToolAuditRecord>> recentTools() { return repository.recentTools(500); }

    public List<AgentRun.Summary> trace(String owner, String traceId) {
        var rows = new java.util.LinkedHashMap<String, AgentRun.Summary>();
        repository.trace(owner, traceId).forEach(run -> rows.put(run.id(), run));
        active.values().stream().filter(run -> owner.equals(run.ownerId) && traceId.equals(run.traceId))
                .map(Run::summary).forEach(run -> rows.put(run.id(), run));
        return rows.values().stream().sorted(Comparator.comparing(AgentRun.Summary::startedAt)).toList();
    }

    public final class Run {
        private final String id = UUID.randomUUID().toString().replace("-", "");
        private final Instant startedAt = Instant.now();
        private final long startNanos = System.nanoTime();
        private final String ownerId;
        private final String kind;
        private final String taskId;
        private final String parentRunId;
        private final String traceId;
        private final String modelProviderId;
        private final HarnessRevisionEntity harnessRevision;
        private final Run parent;
        private final List<AgentRun.Event> events = new ArrayList<>();
        private final Map<String, KnowledgeSource> knowledgeSources = new LinkedHashMap<>();
        private String status = "RUNNING";
        private long elapsedMs;
        private Long inputTokens;
        private Long outputTokens;
        private Long totalTokens;
        private Long cachedInputTokens;
        private Long cacheEligibleInputTokens;
        private long modelElapsedMs;
        private final Map<String, LiveUsage> liveUsage = new LinkedHashMap<>();
        private final Map<String, UsageSnapshot> childUsage = new LinkedHashMap<>();
        private volatile java.util.function.Consumer<UsageSnapshot> usageListener;
        private long lastUsageNanos;

        public void onUsage(java.util.function.Consumer<UsageSnapshot> listener) { usageListener = listener; }

        public synchronized void reportUsage(String attemptId, Integer input, Integer output, Integer cached,
                                             long elapsed, boolean estimated) {
            if (!"RUNNING".equals(status)) return;
            liveUsage.put(attemptId, new LiveUsage(input, output, cached, elapsed, estimated));
            publishUsage(false);
        }

        public synchronized void modelEvent(String attemptId, AgentRun.Event event) {
            liveUsage.remove(attemptId);
            event(event);
            publishUsage(true);
        }

        private void publishUsage(boolean force) {
            var listener = usageListener;
            long now = System.nanoTime();
            if ((listener == null && parent == null) || (!force && now - lastUsageNanos < 250_000_000L)) return;
            lastUsageNanos = now;
            long input = inputTokens == null ? 0 : inputTokens;
            long output = outputTokens == null ? 0 : outputTokens;
            long cached = cachedInputTokens == null ? 0 : cachedInputTokens;
            long eligible = cacheEligibleInputTokens == null ? 0 : cacheEligibleInputTokens;
            long elapsed = modelElapsedMs;
            boolean estimated = false;
            for (var live : liveUsage.values()) {
                input += live.input == null ? 0 : live.input;
                output += live.output == null ? 0 : live.output;
                elapsed += live.output == null ? 0 : live.elapsed;
                if (live.cached != null && live.input != null) { cached += live.cached; eligible += live.input; }
                estimated |= live.estimated;
            }
            for (var child : childUsage.values()) {
                input += child.inputTokens;
                output += child.outputTokens;
                cached += child.cachedInputTokens == null ? 0 : child.cachedInputTokens;
                eligible += child.cacheEligibleInputTokens == null ? 0 : child.cacheEligibleInputTokens;
                elapsed += child.modelElapsedMs;
                estimated |= child.estimated;
            }
            try {
                var snapshot = new UsageSnapshot(input, output, input + output,
                        eligible > 0 ? cached : null, eligible > 0 ? eligible : null,
                        eligible > 0 ? (double) cached / eligible : null,
                        elapsed > 0 && output > 0 ? output * 1000.0 / elapsed : null, estimated, elapsed);
                if (listener != null) listener.accept(snapshot);
                if (parent != null) parent.childUsage(id, snapshot);
            } catch (RuntimeException error) {
                // Delivery failure must not discard provider usage or change model routing.
                usageListener = null;
            }
        }

        private synchronized void childUsage(String childId, UsageSnapshot snapshot) {
            if (!"RUNNING".equals(status)) return;
            childUsage.put(childId, snapshot);
            publishUsage(true);
        }

        private Run(String ownerId, String kind, String taskId, Run parent, String modelProviderId) {
            this.ownerId = ownerId;
            this.kind = kind;
            this.taskId = taskId;
            this.parentRunId = parent == null ? null : parent.id;
            this.traceId = parent == null ? id : parent.traceId;
            this.modelProviderId = modelProviderId;
            this.parent = parent;
            this.harnessRevision = parent != null ? parent.harnessRevision
                    : harnessRevisions == null ? HarnessRevisionEntity.State.initial().active()
                    : harnessRevisions.read(ownerId).active();
        }

        public String id() { return id; }
        public String ownerId() { return ownerId; }
        public String modelProviderId() { return modelProviderId; }
        public HarnessRevisionEntity harnessRevision() { return harnessRevision; }

        public synchronized String recordKnowledgeSource(String id, String source, String excerpt) {
            var existing = knowledgeSources.get(id);
            if (existing != null) return existing.reference();
            if (!"RUNNING".equals(status) || knowledgeSources.size() >= MAX_KNOWLEDGE_SOURCES) return null;
            String reference = "[KB" + (knowledgeSources.size() + 1) + "]";
            knowledgeSources.put(id, new KnowledgeSource(reference, source, excerpt));
            return reference;
        }

        public synchronized List<KnowledgeSource> knowledgeSources() {
            return List.copyOf(knowledgeSources.values());
        }

        synchronized Map<String, KnowledgeSource> checkpointSources() {
            return new LinkedHashMap<>(knowledgeSources);
        }

        synchronized void restoreCheckpointSources(Map<String, KnowledgeSource> sources) {
            knowledgeSources.putAll(sources);
        }

        public synchronized void event(AgentRun.Event event) {
            if (!"RUNNING".equals(status)) return;
            if (events.size() < MAX_EVENTS) events.add(event);
            inputTokens = add(inputTokens, event.inputTokens());
            outputTokens = add(outputTokens, event.outputTokens());
            totalTokens = add(totalTokens, event.totalTokens());
            if ("MODEL".equals(event.kind())) {
                if (event.outputTokens() != null) modelElapsedMs += event.elapsedMs();
                if (event.cachedInputTokens() != null && event.inputTokens() != null) {
                    cachedInputTokens = add(cachedInputTokens, event.cachedInputTokens());
                    cacheEligibleInputTokens = add(cacheEligibleInputTokens, event.inputTokens());
                }
            }
        }

        public void finish(String finalStatus) {
            AgentRun data;
            synchronized (this) {
                if (!"RUNNING".equals(status)) return;
                status = finalStatus;
                elapsedMs = elapsed();
                data = snapshot();
            }
            try {
                repository.save(data);
            } catch (RuntimeException e) {
                log.warn("Agent 审计持久化失败 runId={}", id);
            } finally {
                active.remove(id, this);
            }
        }

        private synchronized AgentRun.Summary summary() {
            return new AgentRun.Summary(id, ownerId, kind, taskId, parentRunId, status, startedAt,
                    "RUNNING".equals(status) ? elapsed() : elapsedMs, events.size(), inputTokens, outputTokens, totalTokens, traceId,
                    cachedInputTokens, cacheEligibleInputTokens, modelElapsedMs);
        }

        private synchronized AgentRun snapshot() { return new AgentRun(summary(), List.copyOf(events)); }

        private long elapsed() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos); }

        private Long add(Long value, Integer increment) {
            if (increment == null) return value;
            return (value == null ? 0L : value) + increment;
        }
    }

    private record LiveUsage(Integer input, Integer output, Integer cached, long elapsed, boolean estimated) {}
    public record UsageSnapshot(long inputTokens, long outputTokens, long totalTokens, Long cachedInputTokens,
                                Long cacheEligibleInputTokens, Double cacheHitRate, Double outputTokensPerSecond,
                                boolean estimated, long modelElapsedMs) {}
}
