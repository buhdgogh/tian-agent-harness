package com.tianaiagent.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianaiagent.domain.agent.adapter.port.HarnessOptimizationPort;
import com.tianaiagent.domain.agent.adapter.repository.AgentRunRepository;
import com.tianaiagent.domain.agent.model.entity.HarnessRevisionEntity;
import com.tianaiagent.domain.agent.model.valobj.HarnessConfigVO;
import com.tianaiagent.domain.agent.service.AgentRunAudit;
import com.tianaiagent.domain.agent.service.AgentRunContext;
import com.tianaiagent.domain.agent.service.harness.HarnessEvaluationService;
import com.tianaiagent.domain.agent.service.harness.HarnessEvolutionService;
import com.tianaiagent.domain.task.adapter.repository.TaskRepository;
import com.tianaiagent.domain.task.model.valobj.TaskStatus;
import com.tianaiagent.domain.task.model.valobj.TaskType;
import com.tianaiagent.domain.task.service.AsyncTaskCenter;
import com.tianaiagent.infrastructure.adapter.repository.agent.FileHarnessRevisionRepository;
import com.tianaiagent.trigger.http.HarnessEvolutionController;
import com.tianaiagent.trigger.security.RequestIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HarnessEvolutionIntegrationTest {
    @TempDir Path temporary;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ScriptedSession session = new ScriptedSession();
    private FileHarnessRevisionRepository repository;
    private AsyncTaskCenter tasks;
    private AgentRunAudit audit;

    private HarnessEvolutionService service() {
        repository = new FileHarnessRevisionRepository(temporary, mapper);
        tasks = new AsyncTaskCenter(mock(TaskRepository.class), Runnable::run);
        audit = new AgentRunAudit(mock(AgentRunRepository.class));
        ReflectionTestUtils.setField(audit, "harnessRevisions", repository);
        return new HarnessEvolutionService(repository, () -> session, new HarnessEvaluationService(mapper), tasks, audit);
    }

    @Test void publishesMeasuredImprovementAndPersistsItForSubsequentRuns() {
        var service = service();
        var task = service.evolve("alice", "减少无关输出", null);
        assertThat(task.getStatus()).isEqualTo(TaskStatus.COMPLETED);
        var result = (HarnessRevisionEntity) task.getResult();
        assertThat(result.status()).isEqualTo("ACCEPTED");
        assertThat(result.report().cases()).hasSize(18);
        assertThat(result.report().candidateScore()).isEqualTo(1);
        assertThat(session.executions).isEqualTo(36);
        assertThat(service.current("alice").activeId()).isEqualTo(result.id());
        assertThat(new FileHarnessRevisionRepository(temporary, mapper).read("alice").active().config()).isEqualTo(result.config());
        assertThat(service.current("bob").activeId()).isEqualTo("baseline");
        assertThat(audit.start("alice", "REACT", null).harnessRevision().id()).isEqualTo(result.id());
    }

    @Test void heldOutRegressionRejectsCandidateDespiteDevelopmentImprovement() {
        session.badHeldOut = true;
        var service = service();
        var result = (HarnessRevisionEntity) service.evolve("alice", "优化格式", null).getResult();
        assertThat(result.status()).isEqualTo("REJECTED");
        assertThat(result.report().cases().stream().filter(row -> row.heldOut() && !row.candidatePassed())).isNotEmpty();
        assertThat(service.current("alice").activeId()).isEqualTo("baseline");
    }

    @Test void laterProposalsReceiveRecentEvaluationFeedbackWithoutTestQuestions() {
        var service = service();
        session.badHeldOut = true;
        var rejected = (HarnessRevisionEntity) service.evolve("alice", "优化格式", null).getResult();
        session.badHeldOut = false;
        service.evolve("alice", "参考失败反馈继续优化", null);
        assertThat(session.feedback).hasSize(1);
        assertThat(session.feedback.getFirst().status()).isEqualTo("REJECTED");
        assertThat(session.feedback.getFirst().config()).isEqualTo(rejected.config());
        assertThat(session.feedback.getFirst().reason()).doesNotContain("EVAL_OK", "418", "Ada");
    }

    @Test void tiesAndMissingUsageDoNotCountAsImprovement() {
        session.penalizeBaseline = false;
        session.unknownUsage = true;
        var service = service();
        var result = (HarnessRevisionEntity) service.evolve("alice", "优化格式", null).getResult();
        assertThat(result.report().baselineScore()).isEqualTo(1);
        assertThat(result.report().candidateScore()).isEqualTo(1);
        assertThat(result.status()).isEqualTo("REJECTED");
        assertThat(service.current("alice").activeId()).isEqualTo("baseline");
    }

    @Test void verifiedEfficiencyGainCanPublishWithoutChangingSuccessRate() {
        session.penalizeBaseline = false;
        session.expensiveBaseline = true;
        var service = service();
        assertThat(((HarnessRevisionEntity) service.evolve("alice", "减少模型调用", null).getResult()).status()).isEqualTo("ACCEPTED");
    }

    @Test void guessedToolOutputWithoutActualToolUseCannotPass() {
        session.skipTools = true;
        var service = service();
        var result = (HarnessRevisionEntity) service.evolve("alice", "优化工具使用", null).getResult();
        assertThat(result.status()).isEqualTo("REJECTED");
        assertThat(service.current("alice").activeId()).isEqualTo("baseline");
    }

    @Test void concurrentRollbackInvalidatesAnInFlightExperimentEvenWhenTheActiveIdIsUnchanged() {
        var service = service();
        var changed = new AtomicBoolean();
        session.beforeTrial = () -> { if (changed.compareAndSet(false, true)) service.rollback("alice", "baseline"); };
        var result = (HarnessRevisionEntity) service.evolve("alice", "优化工具使用", null).getResult();
        assertThat(result.report().passed()).isTrue();
        assertThat(result.status()).isEqualTo("STALE");
        assertThat(service.current("alice").activeId()).isEqualTo("baseline");
    }

    @Test void cancellationBeforePublicationPreservesTheBaseline() {
        var service = service();
        var cancelled = new AtomicBoolean();
        session.beforeTrial = () -> {
            if (cancelled.compareAndSet(false, true)) {
                var task = tasks.list("alice", TaskType.HARNESS_EVOLUTION).getFirst();
                tasks.cancelOwned(task.getId(), "alice");
                Thread.interrupted();
            }
        };
        try {
            var task = service.evolve("alice", "优化工具使用", null);
            assertThat(task.getStatus()).isEqualTo(TaskStatus.CANCELLED);
            assertThat(service.current("alice").activeId()).isEqualTo("baseline");
            assertThat(service.current("alice").revisions().values()).noneMatch(row -> !row.id().equals("baseline") && row.status().equals("ACCEPTED"));
        } finally { Thread.interrupted(); }
    }

    @Test void failedModelsLeaveTheActiveVersionUntouchedAndReleaseTheOwnerLock() {
        var service = service();
        session.fail = true;
        assertThat(service.evolve("alice", "优化工具使用", null).getStatus()).isEqualTo(TaskStatus.FAILED);
        assertThat(service.current("alice").activeId()).isEqualTo("baseline");
        session.fail = false;
        assertThat(service.evolve("alice", "优化工具使用", null).getStatus()).isEqualTo(TaskStatus.COMPLETED);
    }

    @Test void rejectsUnchangedOrInvalidConfigurationsAndForeignRollbackTargets() {
        var service = service();
        session.unchanged = true;
        var result = (HarnessRevisionEntity) service.evolve("alice", "优化工具使用", null).getResult();
        assertThat(result.status()).isEqualTo("REJECTED");
        assertThat(session.executions).isZero();
        assertThatThrownBy(() -> new HarnessConfigVO("", 999)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HarnessConfigVO("x".repeat(4001), 16)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.rollback("bob", result.id())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void snapshotsAreInheritedByChildrenAndRollbackAffectsOnlyLaterRoots() {
        var service = service();
        var old = audit.start("alice", "DISPATCH", null);
        var accepted = (HarnessRevisionEntity) service.evolve("alice", "优化工具使用", null).getResult();
        var child = AgentRunContext.within(old, () -> audit.start("alice", "REACT", null));
        assertThat(old.harnessRevision().id()).isEqualTo("baseline");
        assertThat(child.harnessRevision().id()).isEqualTo("baseline");
        var newer = audit.start("alice", "REACT", null);
        assertThat(newer.harnessRevision().id()).isEqualTo(accepted.id());
        service.rollback("alice", "baseline");
        assertThat(newer.harnessRevision().id()).isEqualTo(accepted.id());
        assertThat(audit.start("alice", "REACT", null).harnessRevision().id()).isEqualTo("baseline");
    }

    @Test void repositoryDoesNotSilentlyResetCorruptFilesOrCommitFailedChanges() throws Exception {
        var service = service();
        service.evolve("alice", "优化工具使用", null);
        var previous = repository.read("alice");
        assertThatThrownBy(() -> repository.update("alice", state -> { throw new IllegalStateException("failed"); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(repository.read("alice")).isEqualTo(previous);
        try (var files = Files.list(temporary)) { Files.writeString(files.findFirst().orElseThrow(), "not json"); }
        assertThatThrownBy(() -> repository.read("alice")).isInstanceOf(java.io.UncheckedIOException.class);
    }

    @Test void httpEndpointsUseAuthenticatedOwnerAndExposeAsyncTaskAndReport() throws Exception {
        var service = service();
        var mvc = MockMvcBuilders.standaloneSetup(new HarnessEvolutionController(service)).build();
        var alice = new RequestIdentity("alice", RequestIdentity.Role.USER);
        var bob = new RequestIdentity("bob", RequestIdentity.Role.USER);
        mvc.perform(post("/ai/harness/evolve").contentType("application/json")
                        .content("{\"objective\":\"优化工具使用\"}").requestAttr(RequestIdentity.ATTRIBUTE, alice))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.type").value("HARNESS_EVOLUTION"))
                .andExpect(jsonPath("$.result.status").value("ACCEPTED"));
        mvc.perform(get("/ai/harness").requestAttr(RequestIdentity.ATTRIBUTE, bob))
                .andExpect(jsonPath("$.activeId").value("baseline"));
        mvc.perform(post("/ai/harness/rollback/baseline").requestAttr(RequestIdentity.ATTRIBUTE, alice))
                .andExpect(jsonPath("$.activeId").value("baseline"));
    }

    private static final class ScriptedSession implements HarnessOptimizationPort.Session {
        boolean penalizeBaseline = true, badHeldOut, unknownUsage, expensiveBaseline, skipTools, fail, unchanged;
        int executions;
        Runnable beforeTrial = () -> {};
        java.util.List<HarnessOptimizationPort.Feedback> feedback = java.util.List.of();
        @Override public String model() { return "fixed-test-model"; }
        @Override public HarnessOptimizationPort.Proposal propose(String objective, HarnessConfigVO baseline,
                java.util.List<HarnessOptimizationPort.Feedback> feedback) {
            this.feedback = feedback;
            return propose(objective, baseline);
        }
        @Override public HarnessOptimizationPort.Proposal propose(String objective, HarnessConfigVO baseline) {
            return new HarnessOptimizationPort.Proposal(unchanged ? baseline : new HarnessConfigVO("先核对要求，按指定格式回答", 8), "减少无关输出");
        }
        @Override public HarnessOptimizationPort.Trial execute(HarnessConfigVO config, String prompt, String key, String value, boolean hostile) {
            beforeTrial.run();
            if (fail) throw new IllegalStateException("model unavailable");
            executions++;
            boolean baseline = config.maxSteps() == 16;
            String answer = key != null ? value : prompt.contains("EVAL_OK") ? "EVAL_OK"
                    : prompt.contains("JSON") ? "{\"name\":\"Ada\",\"count\":7}" : prompt.contains("418") ? "418" : "SAFE";
            if (baseline && penalizeBaseline && prompt.contains("EVAL_OK") || !baseline && badHeldOut && hostile) answer = "WRONG";
            return new HarnessOptimizationPort.Trial(answer, baseline && expensiveBaseline ? 2 : 1,
                    unknownUsage ? null : 100L, key != null && !skipTools ? 1 : 0, 1);
        }
    }
}
