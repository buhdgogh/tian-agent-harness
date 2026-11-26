package com.tianaiagent.domain.agent.service.harness;

import com.tianaiagent.domain.agent.adapter.port.HarnessOptimizationPort;
import com.tianaiagent.domain.agent.adapter.repository.HarnessRevisionRepository;
import com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity;
import com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity.State;
import com.tianaiagent.domain.agent.service.*;
import com.tianaiagent.domain.task.model.aggregate.TaskRecord;
import com.tianaiagent.domain.task.model.valobj.TaskType;
import com.tianaiagent.domain.task.service.AsyncTaskCenter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class HarnessEvolutionService implements IHarnessEvolutionService {
    private final HarnessRevisionRepository repository;
    private final HarnessOptimizationPort optimizer;
    private final HarnessEvaluationService evaluation;
    private final AsyncTaskCenter tasks;
    private final AgentRunAudit audit;
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    @Override public State current(String owner) { return repository.read(owner); }

    @Override public TaskRecord evolve(String owner, String objective, String modelProviderId) {
        if (objective == null || objective.isBlank() || objective.length() > 2000) {
            throw new IllegalArgumentException("优化目标须为 1 至 2000 字符");
        }
        return tasks.submit(TaskType.HARNESS_EVOLUTION, owner, Map.of("objective", objective), context -> {
            if (!busy.add(owner)) throw new IllegalStateException("当前账号已有 Harness 优化任务运行中");
            try {
                var run = audit.start(owner, "HARNESS_EVOLUTION", context.taskId(), modelProviderId);
                try {
                    var result = AgentRunContext.within(run, () -> optimize(owner, objective, context));
                    run.finish("COMPLETED");
                    return result;
                } catch (RuntimeException failure) {
                    run.finish(Thread.currentThread().isInterrupted() ? "CANCELLED" : "FAILED");
                    throw new IllegalStateException("Harness 优化未完成，原活跃版本保留，请查看运行日志", failure);
                }
            } finally { busy.remove(owner); }
        });
    }

    private HarnessRevisionEntity optimize(String owner, String objective, AsyncTaskCenter.TaskContext context) {
        checkpoint(context, 5, "提出候选配置");
        var previous = repository.read(owner);
        var base = previous.active();
        var session = optimizer.open();
        var feedback = previous.revisions().values().stream().filter(revision -> revision.report() != null)
                .sorted(java.util.Comparator.comparing(HarnessRevisionEntity::createdAt).reversed()).limit(3)
                .map(revision -> new HarnessOptimizationPort.Feedback(revision.config(), revision.status(),
                        revision.report().baselineScore(), revision.report().candidateScore(), revision.report().reason())).toList();
        var proposal = session.propose(objective, base.config(), feedback);
        if (proposal == null || proposal.config() == null || proposal.rationale() == null
                || proposal.rationale().isBlank() || proposal.rationale().length() > 2000) {
            throw new IllegalArgumentException("模型返回的 Harness 建议无效");
        }
        var draft = new HarnessRevisionEntity(UUID.randomUUID().toString().replace("-", ""), base.id(),
                Instant.now().toString(), "PROPOSED", proposal.config(), proposal.rationale(), null);
        State staged = repository.update(owner, state -> {
            if (!state.activeId().equals(base.id())) throw new IllegalStateException("活跃版本已变化，请重新提交优化");
            return state.put(draft, false);
        });
        try {
            checkpoint(context, 10, "对比基线与候选配置");
            if (draft.config().equals(base.config())) {
                var unchanged = new HarnessRevisionEntity.EvaluationReport(HarnessEvaluationService.SUITE_VERSION,
                        session.model(), java.util.List.of(), 0, 0, false, "候选配置与当前版本相同，未发布");
                return context.complete(() -> publish(owner, draft, staged.generation(), unchanged));
            }
            var report = evaluation.evaluate(session, base.config(), draft.config(), () -> checkpoint(context, 50, "执行固定评测"));
            return context.complete(() -> publish(owner, draft, staged.generation(), report));
        } catch (RuntimeException failure) {
            repository.update(owner, state -> state.activeId().equals(draft.id()) ? state
                    : state.put(new HarnessRevisionEntity(draft.id(), draft.parentId(), draft.createdAt(),
                    "FAILED", draft.config(), draft.rationale(), null), false));
            throw failure;
        }
    }

    private HarnessRevisionEntity publish(String owner, HarnessRevisionEntity draft, long generation,
            HarnessRevisionEntity.EvaluationReport report) {
        var next = repository.update(owner, state -> {
            boolean stale = state.generation() != generation || !state.activeId().equals(draft.parentId());
            String status = stale ? "STALE" : report.passed() ? "ACCEPTED" : "REJECTED";
            var result = new HarnessRevisionEntity(draft.id(), draft.parentId(), draft.createdAt(), status,
                    draft.config(), draft.rationale(), report);
            return state.put(result, "ACCEPTED".equals(status));
        });
        return next.revisions().get(draft.id());
    }

    @Override public State rollback(String owner, String revisionId) {
        return repository.update(owner, state -> {
            var revision = state.revisions().get(revisionId);
            if (revision == null || !"ACCEPTED".equals(revision.status())) {
                throw new IllegalArgumentException("只能回退到本账号已通过评测的版本或 baseline");
            }
            return new State(revision.id(), state.generation() + 1, state.revisions());
        });
    }

    private static void checkpoint(AsyncTaskCenter.TaskContext context, int progress, String stage) {
        try { context.update(progress, stage, stage); }
        catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); throw new CancellationException("Harness 优化已取消"); }
    }

    public static final class Tools {
        private final java.util.function.Supplier<IHarnessEvolutionService> evolution;
        public Tools(java.util.function.Supplier<IHarnessEvolutionService> evolution) { this.evolution = evolution; }

        @org.springframework.ai.tool.annotation.Tool(description = "仅在用户明确要求优化通用 Agent 行为时调用。提出 Harness 配置建议并异步对比评测，通过才对后续运行生效；返回任务 ID，不代表已发布。")
        public Map<String, String> startHarnessImprovement(String objective) {
            var run = java.util.Objects.requireNonNull(AgentRunContext.current(), "缺少已认证的运行上下文");
            var task = evolution.get().evolve(run.ownerId(), objective, run.modelProviderId());
            return Map.of("taskId", task.getId(), "status", task.getStatus().name(), "notice", "请查看任务结果与 Harness 版本，未通过评测不会发布");
        }

        @org.springframework.ai.tool.annotation.Tool(description = "查看当前运行启动时的 Harness 快照，以及当前账号供后续通用 Agent 运行使用的活跃版本。")
        public Map<String, Object> getHarnessConfiguration() {
            var run = java.util.Objects.requireNonNull(AgentRunContext.current(), "缺少已认证的运行上下文");
            return Map.of("runSnapshot", run.harnessRevision(), "activeForNextRuns", evolution.get().current(run.ownerId()).active());
        }
    }
}
