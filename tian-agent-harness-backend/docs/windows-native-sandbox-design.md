# Windows 原生沙箱、审批与 Patch 事务设计

适用项目：Tian / AgentHarness，Windows、Tauri 2、Rust、Java 21 / Spring Boot、Vue 3。

本文保留最初的完整架构设计与核心代码片段。当前实际实现已根据用户要求改为：每条 Shell 命令自动创建新的 Windows AppContainer、Job 和临时目录，直接使用同一个授权工作区作为 cwd，文件修改跨命令保留；无需手动启动或停止沙箱。工作区 ACL 只为本次随机 SID 临时授权，结束后撤销；`.git`、`.codex` 保持写保护。仅运行时使用可丢弃副本，不修改工具安装目录 ACL。实际实现以桌面端源码和 README 为准。

下文“执行副本 + Patch 发布”的内容是原始备选设计，不描述当前共享工作区的 Shell 行为。

下面的审批状态机、Patch 事务及 rewind 章节仍是设计方案，尚未接入当前产品。文中的 `AclLease`、`ProcessSupervisor`、`WorkspaceStore` 等为设计接口，不能当作第三方现成 API 或已经实现的功能。

## 1. 必须修正的技术前提

保留选择：弃用代码执行层的 Bollard / Docker，使用 rappct 的 AppContainer / LPAC；引入 Suggest、Auto-Edit、Full-Auto；文件编辑收敛到 apply_patch。

但以下三点不能照原假设实现：

1. `codex_git_utils::reset_git_repository(root)` **不是工作树回滚**。当前上游实现删除并重建 `root/.git`，以当前目录内容建立新基线；`ensure_git_baseline_repository` 对非本库基线也可能重新初始化。两者只允许用于应用自有、可丢弃目录，禁止用于用户仓库，包括 Git worktree 的 `.git` 文件。
2. `apply_git_patch` 返回 `io::Result<ApplyGitResult>`：`Ok(result)` 只表示 Git 进程调用完成，必须继续检查 `exit_code`、`conflicted_paths`、`skipped_paths`。它调用 `git apply --3way`，不能替代事务与回滚机制。
3. 普通 NTFS 多个文件替换不具备跨文件的同时可见性。本文提供“应用内串行化、失败补偿、崩溃恢复”的事务保证；如必须保证所有读者只看到完整版本，应让所有读者通过应用管理的不可变 generation 和单个 manifest 指针访问。

来源：[Codex baseline 实现](https://github.com/openai/codex/blob/main/codex-rs/git-utils/src/baseline.rs)、[Patch 实现](https://github.com/openai/codex/blob/main/codex-rs/git-utils/src/apply.rs)、[Git apply 文档](https://git-scm.com/docs/git-apply)。

## 2. 三端职责与信任边界

```mermaid
sequenceDiagram
    participant V as Vue
    participant R as Tauri Rust Broker
    participant J as Java Agent / ApprovalGate
    participant S as AppContainer Worker
    V->>R: 选择目录，取得 workspaceId
    V->>R: run_agent(message, workspaceId)
    R->>J: 创建运行，绑定设备与工作区
    J->>J: LLM ToolCall -> 固化参数、校验策略
    J-->>R: SSE workspace_prepare（只读规划）
    R->>R: 校验路径、生成 Diff/Plan 与基线摘要
    R->>J: preparedPlanId + digest + preview
    J-->>R: SSE approval_request
    R-->>V: 审批卡片
    V->>R: approval_decide(id, decision, version)
    R->>J: 已认证的审批响应
    J->>J: 原子变更状态，唤醒等待者
    J-->>R: SSE execution_request（签名授权票据）
    R->>R: 验签、单次消费、校验本地授权与基线
    alt shell
        R->>S: 在执行副本启动受限进程
        S-->>R: exitCode / stdout / stderr
    else apply_patch
        R->>R: 暂存应用 -> 日志发布 -> 快照
    end
    R->>J: operation_result
    J-->>R: 工具结果与后续 Agent 输出
    R-->>V: 状态、Diff、测试结果
```

Vue 只负责展示与用户意图，不负责执行命令、计算授权或持有执行票据。Java 负责审批和 Agent 编排。Rust 是本机权限边界：Java 下发的路径也必须与本机目录选择器已经绑定的路径一致，不能仅凭远端传入的 `workspace_path` 给任意目录加 ACL。

审批通过只允许执行指定操作，不改变 OS 隔离。Full-Auto 也不能访问任意目录、修改 `.git`、获得管理员权限或自动增加网络能力。

### 2.1 本地目录布局

```text
用户选中的原项目/                 # sourceRoot，保留用户原有 Git 和未提交修改
应用私有数据/agent-harness/
  workspaces/<workspaceId>/
    plans/<planId>/              # 不可变请求及预览
    exec/<executionId>/         # Shell 的可写执行副本，不复制原 .git/.codex
    staging/<transactionId>/    # Patch 暂存副本，可拥有可丢弃 .git
    snapshots/<snapshotId>/     # 操作前后内容、清单、摘要，Broker 专用
    journals/<transactionId>/   # PREPARED/APPLYING/COMMITTED/ROLLING_BACK
    leases/<executionId>.json   # Profile SID、ACL 修改与清理恢复记录
```

AppContainer 获得执行副本读写权限；原项目默认不向 Shell 授予写权限。原项目的变更由受信任 Rust Patch Broker 发布。这既满足命令能生成构建产物，也保证模型不会通过 `python -c` 等绕过 Patch 编辑协议。

如果业务坚持让 Shell 直接读写原项目，应明确降级保证：Shell 可以任意修改授权目录，不能再宣称“所有文件修改均由 apply_patch 管理”。

## 3. 模块 A：WindowsSandboxExecutor

### 3.1 依赖与版本

```toml
# 从代码执行模块移除 bollard；数据库 Compose 与此无关，不应同时删除。
[dependencies]
anyhow = "1"
serde = { version = "1", features = ["derive"] }
uuid = { version = "1", features = ["v4"] }
sha2 = "0.10"

[target.'cfg(windows)'.dependencies]
rappct = "=0.13.3"
windows = { version = "0.62", features = [
  "Win32_Foundation", "Win32_Security", "Win32_Security_Authorization",
  "Win32_Storage_FileSystem", "Win32_System_JobObjects",
  "Win32_System_Threading", "Win32_System_Memory"
] }

# 需要下述加固修改；落地时 vendor 固定版本并保留许可证。
[patch.crates-io]
rappct = { path = "vendor/rappct" }
```

rappct 0.13.3 的 MSRV 是 Rust 1.90。应用应固定工具链和 Cargo.lock，而不是使用不受控的 `0.13+` 范围。[crate 文档](https://docs.rs/rappct/0.13.3/rappct/)

### 3.2 进程启动前必须修复的库边界

核验 0.13.3 发布源码后，有两个不能忽略的问题：

- `launch_in_container` 只返回 PID，其内部 I/O 结构和 Job guard 不保留；需要作业生命周期控制时使用 `launch_in_container_with_io`。
- 默认不是挂起创建，创建进程后才加入 Job，存在子进程抢先运行窗口；设置 `suspended=true` 的旧实现又没有向调用者提供恢复线程的接口。

因此固定并审计 vendor 版本，增加内部 `spawn_guarded` 路径，或修改内部启动流程为：

```rust
// vendor rappct 的 launch_impl 内部算法片段，pi 为 PROCESS_INFORMATION。
// 完整实现需用 owned handle 包装每个句柄；不能只复制这段替换全部函数。
flags |= CREATE_SUSPENDED | CREATE_NO_WINDOW;
CreateProcessW(/* SECURITY_CAPABILITIES + 精确句柄继承列表 + 环境 */)?;

// 从 CreateProcessW 成功开始，失败 guard 负责 TerminateProcess + 等待退出。
let child_guard = KillUncommittedChild::new(pi.hProcess, pi.hThread);
let job = create_limited_job(/* CPU / JOB memory / active process limit */)?;
AssignProcessToJobObject(job.handle(), child_guard.process())?;

// 此处完成全部限制后，才允许运行第一条用户指令。
if ResumeThread(child_guard.thread()) == u32::MAX {
    return Err(last_error());
}
return child_guard.commit_with_job_and_io(job);
```

这些是项目需要补充的内部封装，不是 rappct 已存在的公共函数。必须同时保证失败关闭句柄、作业全树结束、不能 breakaway。不要通过 PID 重开线程来规避启动器修改。

0.13.3 的内存字段使用的是每进程内存限制；生产实现另加 `JOB_OBJECT_LIMIT_JOB_MEMORY` 和 `JOB_OBJECT_LIMIT_ACTIVE_PROCESS`，防止多个子进程累计超限。[已核验发布源码](https://docs.rs/rappct/0.13.3/src/rappct/launch/mod.rs.html)

### 3.3 核心结构与真实 rappct API 用法

下列为编排核心。`AuthorizedWorkspace`、`VerifiedExec` 只能由本机授权校验器构造，字段私有；不能直接作为前端可反序列化类型。

```rust
#[cfg(windows)]
mod executor {
    use std::{path::PathBuf, time::Duration};
    use anyhow::Result;
    use rappct::{
        AppContainerProfile, KnownCapability, SecurityCapabilitiesBuilder,
        launch::{LaunchOptions, JobLimits, StdioConfig},
        launch_in_container_with_io,
        acl::{grant_to_package, AccessMask, ResourcePath},
    };

    // 下述四个类型由项目实现，契约见后文。
    use crate::native::{AclLease, ProcessSupervisor, AuthorizedWorkspace, VerifiedExec};

    pub struct WindowsSandboxExecutor {
        supervisor: ProcessSupervisor,
    }

    impl WindowsSandboxExecutor {
        pub fn execute(&self, ws: &AuthorizedWorkspace, op: VerifiedExec)
            -> Result<crate::ExecResult>
        {
            // 重新校验本机目录绑定、设备、授权票据、参数摘要、基线和有效期。
            ws.validate_execution(&op)?;
            let profile = AppContainerProfile::ensure(
                &format!("tian.exec.{}", uuid::Uuid::new_v4().simple()),
                "Tian isolated execution", None,
            )?;

            // 必须先持久化 lease；ACL 部分修改失败也要恢复。
            let mut lease = AclLease::begin(&profile, ws)?;
            let outcome = (|| -> Result<crate::ExecResult> {
                let root: PathBuf = ws.execution_root().to_path_buf();
                lease.prepare_protected_metadata(&root, &[".git", ".codex"])?;

                // Modify 权限，不含 WRITE_DAC、WRITE_OWNER，不授予 GENERIC_ALL。
                // 保护目录和父目录删除权限由 AclLease 进行精细处理。
                grant_to_package(
                    ResourcePath::Directory(root.clone()),
                    &profile.sid,
                    AccessMask(lease.workspace_access_mask()),
                )?;
                lease.enforce_and_verify_denies(&profile.sid)?;
                lease.grant_runtime_read_execute(&profile.sid, op.runtime())?;
                lease.grant_private_temp(&profile.sid)?;

                let mut caps = SecurityCapabilitiesBuilder::new(&profile.sid)
                    .lpac(true);
                if op.network_is_authorized() {
                    caps = caps.with_known(&[KnownCapability::InternetClient]);
                }
                // 不调用 with_lpac_defaults；额外能力需要逐项验收。
                let caps = caps.build()?;
                let opts = LaunchOptions {
                    exe: op.executable().to_path_buf(),
                    cmdline: Some(op.windows_command_line()?),
                    cwd: Some(root),
                    env: Some(op.sanitized_environment(lease.temp_dir())?),
                    stdio: StdioConfig::Pipe,
                    join_job: Some(JobLimits {
                        memory_bytes: Some(512 * 1024 * 1024),
                        cpu_rate_percent: Some(25),
                        kill_on_job_close: true,
                    }),
                    ..Default::default()
                };
                // 此处依赖 3.2 中 vendor 启动流程加固。
                let child = launch_in_container_with_io(&caps, &opts)?;
                self.supervisor.collect(
                    child, Duration::from_millis(op.timeout_ms()), op.cancellation(),
                )
            })();

            // collect 返回前必须确认 Job 内已无活进程。
            // 显式报告清理错误；Drop 仅作最后兜底，启动时重试未完成 lease。
            let acl_cleanup = lease.release();
            let profile_cleanup = profile.delete();
            crate::native::combine_execution_and_cleanup(
                outcome, acl_cleanup, profile_cleanup,
            )
        }
    }
}
```

`ensure`、`delete(self)`、`SecurityCapabilitiesBuilder::lpac`、`grant_to_package`、`LaunchOptions`、`launch_in_container_with_io` 均为已核验 API。[Profile](https://docs.rs/rappct/0.13.3/rappct/profile/struct.AppContainerProfile.html)、[能力集](https://docs.rs/rappct/0.13.3/rappct/capability/struct.SecurityCapabilitiesBuilder.html)、[ACL 授权](https://docs.rs/rappct/0.13.3/rappct/acl/fn.grant_to_package.html)、[启动选项](https://docs.rs/rappct/0.13.3/rappct/launch/struct.LaunchOptions.html)

### 3.4 AclLease：不能省略的 Windows 实现契约

rappct 的 ACL 模块主要提供 grant。项目需要用 Windows API 补充 deny、租约恢复和实际访问验证：

| 操作 | Windows API / 规则 |
|---|---|
| 读取 DACL | `GetNamedSecurityInfoW` 或按句柄 `GetSecurityInfo` |
| 合并 Profile SID 的 ACE | `EXPLICIT_ACCESS_W` + `SetEntriesInAclW` |
| 拒绝条目 | `grfAccessMode = DENY_ACCESS`，Trustee 使用真实 SID |
| 应用 ACL | `SetNamedSecurityInfoW` 或按句柄 `SetSecurityInfo` |
| ACL 内存 | 对 API 返回分配按约定 `LocalFree` |
| 路径验证 | `CreateFileW`、reparse point 检查、`GetFinalPathNameByHandleW`、卷与文件 ID |
| 清理 | 删除本次随机 Profile SID 的 ACE，保留其他主体的条目 |

关键实现规则：

1. 随机 Profile SID 只授权执行副本、私有临时目录和只读运行时。拒绝任意盘根目录、UNC、设备路径和越出授权根的最终路径。
2. 受保护的 `.git`、`.codex` 应在启动进程前建立占位对象，拒绝读写可按策略选择，至少拒绝写入、删除、改 ACL、改 owner。原项目的这些路径从不复制到执行副本。
3. 只给子项设置 `DENY DELETE` 不充分：父目录的 `FILE_DELETE_CHILD` 也可能允许删除该子项。必须检查父目录权限；不能向工作区根授予无差别的 `FILE_DELETE_CHILD`。需要逐项权限布局时，用原生 ACL 构建器替代宽泛的继承 grant。
4. 显式 deny 放在显式 allow 前，不能假设后加的 deny 总能覆盖已存在的显式 allow。新 Profile SID、根继承授权、敏感目录显式拒绝组合后，还需验证实际访问结果。
5. 检查已存在的受保护 DACL、junction、symlink、hard link 和路径大小写别名；新执行副本只复制普通文件，拒绝 links。对原项目发布使用句柄与目录锁降低 TOCTOU 风险。
6. 不能只删除 Profile。删除 Profile 不会自动从工作区 DACL 中移除对应 SID。清理顺序为：杀死并等待整个 Job -> 移除本次 ACE / 删除副本 -> 删除 Profile -> 完成 lease。
7. 在共享原目录上恢复整份旧 DACL 会覆盖外部合法修改。因此默认只改应用自有副本；如改原目录，应按 SID 精确移除本次条目并检测并发 ACL 变化。

[Windows ACE 顺序](https://learn.microsoft.com/en-us/windows/win32/secauthz/order-of-aces-in-a-dacl)、[ACL 合并 API](https://learn.microsoft.com/en-us/windows/win32/api/aclapi/nf-aclapi-setentriesinaclw)、[文件访问权限](https://learn.microsoft.com/en-us/windows/win32/fileio/file-security-and-access-rights)

### 3.5 ProcessSupervisor 与 Shell 命令

`collect` 的必要行为：同时持续排空 stdout/stderr，超过展示上限后继续读取但丢弃多余内容；关闭不用的 stdin；使用单调时钟计时；取消或超时调用 `TerminateJobObject`；无论主进程是否正常退出，都清理残留子进程并等 Job active process 为零后返回。

不能用顺序读两个管道，不能用 `Read::take(limit)` 后停止读管道，也不能只杀父进程。Java 超时或 HTTP 断开不等于 Windows 子进程已经结束，必须发送取消或由 Rust 本机 deadline 收口。

命令以 `executable + argv` 为首选模型，固定运行时映射到已授权绝对路径。需要 PowerShell 时使用 `-NoLogo -NoProfile -NonInteractive -EncodedCommand`，命令以 UTF-16LE Base64 编码；这只解决传参，不表示命令安全，审批中仍展示解码后的原命令。避免隐式 `cmd /c` 的二次转义。

Windows 原生执行不能继续使用 `/bin/sh`、Linux 路径和 Docker 镜像。需要探测本机 Python / Node / JDK，并对可执行文件及其 DLL、模块目录授予只读执行权限。用户目录中的工具链未必能在 LPAC 下直接使用。

网络策略独立于 ApprovalMode：`OFFLINE` 不加网络 capability，不添加 loopback exemption；`INTERNET_CLIENT` 必须来自本机已授权策略。若需求是域名 allowlist，InternetClient 不够，需额外代理/WFP 设计。

Restricted Token 仅作为显式配置的备选引擎：真实合成 SID、`CreateRestrictedToken`、适当的 restricting SID / deny-only SID 与 privilege 策略、`CreateProcessAsUserW`、Job、独立桌面和 ACL。`sandbox-write` 是标签，不是 Windows 自动识别的 SID。写限制令牌不能自动解决读权限和网络隔离；不得在 LPAC 失败后静默降级。[Restricted Tokens](https://learn.microsoft.com/en-us/windows/win32/secauthz/restricted-tokens)

## 4. 模块 B：Java ApprovalGate 与 ReAct 接入

### 4.1 策略和状态

| 操作 | SUGGEST 默认 | AUTO_EDIT | FULL_AUTO |
|---|---|---|---|
| LIST / READ / 只读 Patch 预览 | 放行 | 放行 | 放行 |
| APPLY_PATCH | 等审批 | 自动授权 | 自动授权 |
| SHELL_EXEC | 等审批 | 等审批 | 自动授权 |
| REWIND | 等审批 | 按文件修改授权 | 自动授权 |
| 越界、敏感路径、无本机授权 | 拒绝 | 拒绝 | 拒绝 |

Auto-Edit 拦截所有 Shell，不按 `rm/curl/npm` 黑名单区分；任意解释器都能产生副作用。模式从认证会话策略读取，禁止接受 LLM Tool 参数中的 mode。UI 升级模式是独立用户操作。

```text
PLANNED -> PENDING_APPROVAL -> APPROVED -> DISPATCHED -> RUNNING -> SUCCEEDED
                           -> REJECTED
                           -> EXPIRED
                           -> CANCELLED
SUCCEEDED / FAILED / RECOVERY_REQUIRED 为执行结果，不能伪装成审批状态。
```

### 4.2 内存实现核心

以下类用于单 Java 实例，省略包名和 import。采用 `ConcurrentHashMap`、`CompletableFuture` 和同步临界区。`Authorizer` 与 `EventSink` 是项目接口。`RunPolicy` 在运行开始时绑定；审批期间策略版本改变则取消或重建计划。

```java
public final class ApprovalGate {
    public enum Mode { SUGGEST, AUTO_EDIT, FULL_AUTO }
    public enum Kind { READ, APPLY_PATCH, SHELL_EXEC, REWIND }
    public enum Decision { APPROVE, REJECT }
    public enum State { PENDING, APPROVED, REJECTED, EXPIRED, CANCELLED }

    public record Plan(
        String approvalId, String ownerId, String deviceId, String runId,
        String toolCallId, String workspaceId, String operationDigest,
        String baselineDigest, long policyVersion, Kind kind,
        java.time.Instant expiresAt, String preview
    ) {}
    public record Reply(
        String approvalId, String runId, String operationDigest,
        long policyVersion, Decision decision
    ) {}
    public record Policy(Mode mode, long version) {}
    public interface EventSink { void publish(String ownerId, String event, Object body); }
    public interface Authorizer {
        void checkPlan(Plan plan, Policy policy);
        void checkReply(String authenticatedOwner, String deviceId, Plan plan);
    }
    private static final class Pending {
        final Plan plan;
        final java.util.concurrent.CompletableFuture<State> done =
            new java.util.concurrent.CompletableFuture<>();
        State state = State.PENDING;
        Pending(Plan plan) { this.plan = plan; }
    }
    private final java.util.concurrent.ConcurrentHashMap<String, Pending> pending =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final EventSink events;
    private final Authorizer auth;
    private final java.time.Clock clock;

    public ApprovalGate(EventSink events, Authorizer auth, java.time.Clock clock) {
        this.events = events; this.auth = auth; this.clock = clock;
    }
    private boolean needsApproval(Kind kind, Mode mode) {
        if (kind == Kind.READ) return false;
        return switch (mode) {
            case SUGGEST -> true;
            case AUTO_EDIT -> kind == Kind.SHELL_EXEC;
            case FULL_AUTO -> false;
        };
    }
    public void await(Plan plan, Policy policy) throws Exception {
        auth.checkPlan(plan, policy);  // 包括 owner/run/device/policy/有效期及硬限制
        if (!needsApproval(plan.kind(), policy.mode())) {
            events.publish(plan.ownerId(), "approval_auto_authorized", plan.approvalId());
            return;
        }
        Pending p = new Pending(plan);
        if (pending.putIfAbsent(plan.approvalId(), p) != null)
            throw new IllegalStateException("DUPLICATE_APPROVAL");
        try {
            // 必须先登记，再发事件，避免用户快速点击时找不到等待者。
            events.publish(plan.ownerId(), "approval_request", plan);
            long ms = java.time.Duration.between(clock.instant(), plan.expiresAt()).toMillis();
            if (ms <= 0) throw new java.util.concurrent.TimeoutException();
            State state;
            try {
                state = p.done.get(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException timeout) {
                finish(p, State.EXPIRED);
                state = p.done.join(); // 与同时到达的审批保持同一最终状态
            }
            if (state != State.APPROVED)
                throw new IllegalStateException("APPROVAL_" + state.name());
        } catch (InterruptedException interrupted) {
            finish(p, State.CANCELLED);
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            pending.remove(plan.approvalId(), p);
            // 生产版保留终态 tombstone，供重复响应和断线重连查询。
        }
    }
    public State decide(String owner, String device, Reply reply) {
        if (reply.decision() == null) throw new IllegalArgumentException("INVALID_DECISION");
        Pending p = pending.get(reply.approvalId());
        if (p == null) throw new IllegalStateException("APPROVAL_NOT_PENDING");
        auth.checkReply(owner, device, p.plan); // 不使用响应体中的 owner
        if (!p.plan.runId().equals(reply.runId())
            || !p.plan.operationDigest().equals(reply.operationDigest())
            || p.plan.policyVersion() != reply.policyVersion())
            throw new SecurityException("APPROVAL_BINDING_MISMATCH");
        synchronized (p) {
            if (p.state != State.PENDING) return p.state;
            if (!clock.instant().isBefore(p.plan.expiresAt()))
                return finish(p, State.EXPIRED);
            return finish(p, reply.decision() == Decision.APPROVE
                ? State.APPROVED : State.REJECTED);
        }
    }
    private State finish(Pending p, State state) {
        synchronized (p) {
            if (p.state == State.PENDING) {
                p.state = state;
                p.done.complete(state);
            }
            return p.state;
        }
    }
    public void cancelRun(String owner, String runId) {
        pending.values().stream()
            .filter(p -> p.plan.ownerId().equals(owner) && p.plan.runId().equals(runId))
            .forEach(p -> finish(p, State.CANCELLED));
    }
}
```

阻塞的是 Agent 工作线程，不能阻塞审批 REST 线程、SSE 发送线程、Rust 事件循环。Java 21 可使用有界数量的虚拟线程承载等待。设置每用户/运行的 pending 上限。

### 4.3 放在现有 ToolGateway 的哪一层

当前 `ToolGateway.execute` 先取得执行信号量，再提交工具，默认执行超时 30 秒。因此不能简单把 `future.get(审批)` 塞进现有工具回调内部，否则会占用 8 个并发名额并提前超时。

推荐顺序：

```java
// 工具路由器核心伪代码；以下是新项目接口。
FrozenToolCall call = calls.parseValidateAndFreeze(toolName, arguments, run);
PreparedPlan plan = desktop.prepareReadOnly(call); // 预览独立短超时，不执行用户代码
approvalGate.await(plan.approval(), run.authoritativePolicy());
run.checkNotCancelled();
plans.requireCurrentPolicyAndBaseline(plan);
ExecutionPermit permit = permits.issueSignedOneUse(plan, run);
// 到这里才获取 ToolGateway 执行信号量，并开始执行计时。
return toolGateway.executeAuthorized(() -> desktop.execute(plan.id(), permit));
```

ReAct 的 tool message 收到结构化 `APPROVAL_REJECTED` / `APPROVAL_EXPIRED` 后可继续解释或重新规划，不能在用户拒绝后换工具名绕过。审批拒绝不消耗一次真实执行。相同 toolCallId 的网络重试必须复用 operationId，不重复运行。

现有 `LocalWorkspaceReads` 的 25/100 秒工具回执超时仅用于已派发执行；不能涵盖人工审批等待。当前 SSE 总时限为 420 秒，需要拆分审批期限、执行期限并增加 heartbeat / 断线重连，否则长审批会被整个流关闭。

### 4.4 Redis 多实例扩展

Redis 存储 `approval:{id}` 的 owner、run、digest、policyVersion、expiresAt、state。Lua 中一次性校验绑定和有效期，将 PENDING 更新为 APPROVED/REJECTED；Redis Stream 发送可靠唤醒事件。等待者先查状态再等通知，醒来后重查状态。Pub/Sub 只能作为加速通知，不能作为唯一事实来源。

终态记录保留一段时间，区分“重复点击”和“未知请求”。Java 重启后，运行要么从持久化状态恢复，要么明确取消旧 pending，不能使旧审批在重启后执行新命令。

## 5. 模块 C：多文件 Patch、快照和 /rewind

### 5.1 格式与路径策略

第一版仅接受标准 Git Unified Diff。工具 schema：

```json
{
  "name": "apply_patch",
  "arguments": {
    "workspaceId": "ws_123",
    "expectedBaseline": "sha256:...",
    "patch": "diff --git a/src/a.rs b/src/a.rs\n--- a/src/a.rs\n+++ b/src/a.rs\n@@ -1 +1 @@\n-old\n+new\n"
  }
}
```

系统 Prompt：只用 apply_patch 改代码；提交包含所有相关文件的标准 Unified Diff；不要用 Shell、WRITE、REPLACE 或完整现有文件覆盖；不得涉及 `.git`、`.codex`、应用事务目录；新增文件使用新增文件 diff；冲突后重新读取和生成 Patch，不猜测基线。

Prompt 只是模型行为约束。Rust 必须解析完整 Patch，并校验 old/new/rename/copy 路径。MVP 可禁用 rename/copy、二进制、symlink 与 submodule mode，明确返回“不支持”。Windows 路径还需拒绝盘符、UNC、ADS 的冒号、`..`、尾空格/点、保留设备名、大小写冲突、`.git` 大小写别名以及越界 reparse 路径。不能只用正则扫描 `+++`。

若以后引入 udiffx，先把 XML 解析为同一内部 ChangeSet，再经过相同校验、审批和发布器；不要直接调用库函数写原项目。其 FILE_NEW 含新文件内容，并不意味着禁止模型提供新文件内容，禁止的是覆盖已有文件的无差别全量写入。[udiffx 文档](https://docs.rs/udiffx/0.2.3/udiffx/)

### 5.2 codex-git-utils 集成方式

该 crate 当前属于 Codex Rust workspace，依赖多个内部 crate，不能假定随意写一个 crates.io 版本号就可独立使用。落地时选择一个通过编译的 Codex commit，固定 git rev 或保留许可证 vendor 所需 workspace 依赖。本文不提供虚构的版本号。[Cargo.toml](https://github.com/openai/codex/blob/main/codex-rs/git-utils/Cargo.toml)

```toml
# 模板：必须替换为已验收的真实完整 commit SHA，禁止生产跟随 main。
codex-git-utils = { git = "https://github.com/openai/codex", rev = "<AUDITED_FULL_COMMIT_SHA>" }
```

`--3way` 需要可用的原 blob 信息和对象；LLM 普通文本 diff 不天然具备三方合并前提。无对象时可能退回普通应用或报错，UI 不能承诺“所有冲突自动合并”。`preflight=true` 当前执行的是普通 `git apply --check`，不是三方合并 dry-run；因此在可丢弃副本里进行实际应用才是最终预演依据。[上游 apply 实现](https://github.com/openai/codex/blob/main/codex-rs/git-utils/src/apply.rs)

### 5.3 暂存应用与事务发布核心

```rust
use anyhow::{bail, Result};
use codex_git_utils::{
    ApplyGitRequest, apply_git_patch,
    ensure_git_baseline_repository, reset_git_repository,
};

pub async fn apply_patch_transaction(
    store: &WorkspaceStore,             // 项目自有持久化和发布器
    op: VerifiedPatch,                  // 验签后的不可变计划
) -> Result<PatchReceipt> {
    // 以 canonical workspace identity 加跨进程锁，同一目录多会话共享锁。
    // 与 Shell / rewind / publish 共用串行化机制。
    let _lock = store.exclusive(&op.workspace_id).await?;
    store.recover_if_needed(&op.workspace_id).await?;
    store.verify_permit_and_expected_files(&op)?;
    let changes = store.parse_and_validate_patch(&op.patch)?;

    // 复制的是操作时的真实文件，包含允许范围内的未提交/未跟踪文件。
    // 不复制用户 .git；不使用 hard link；不读取任意 reparse target。
    let scratch = store.make_private_staging_copy(&op, &changes).await?;
    let root = scratch.path().to_path_buf();
    ensure_git_baseline_repository(&root).await?;
    // 这里只是“把暂存副本当前内容设为基线”，绝不是回滚！
    reset_git_repository(&root).await?;

    let patch = op.patch.clone();
    let git_result = tokio::task::spawn_blocking(move || {
        apply_git_patch(&ApplyGitRequest {
            cwd: root, diff: patch, revert: false, preflight: false,
        })
    }).await??;

    if git_result.exit_code != 0
        || !git_result.conflicted_paths.is_empty()
        || !git_result.skipped_paths.is_empty()
    {
        // 原项目还没有写入：丢弃副本即可。禁止在原项目调用 reset_git_repository。
        bail!("PATCH_CONFLICT: {}", store.bound_diagnostic(&git_result.stderr));
    }
    let candidate = store.inspect_actual_staged_delta(&scratch, &changes)?;
    store.require_exact_approved_delta(&op, &candidate)?;
    // 如果三方合并得到了不同于已审批预览的内容，返回 STALE_PLAN 重新审批。
    store.verify_permit_and_expected_files(&op)?;

    // journal.prepare 先持久化所有 before/after blob、原路径是否存在、
    // 属性及目标清单，随后才能写原项目。新文件的 before 是 Absent。
    let mut txn = store.journal_prepare(&op, &candidate).await?;
    let published: Result<PatchReceipt> = async {
        txn.mark_applying().await?;
        txn.publish_changed_files().await?; // 每文件校验、同卷临时文件替换
        txn.verify_after_images().await?;
        let snapshot_id = txn.persist_after_snapshot().await?;
        // journal COMMITTED + receipt 是持久化事实；回复丢失可查询。
        txn.mark_committed(&snapshot_id).await?;
        Ok(txn.receipt(snapshot_id))
    }.await;

    match published {
        Ok(receipt) => Ok(receipt),
        Err(cause) => {
            // 包含发布、校验、快照和提交标记失败；不能用 ? 提前跳过补偿。
            match txn.rollback_from_before_images().await {
                Ok(()) => Err(cause.context("PATCH_FAILED_ROLLED_BACK")),
                Err(rollback) => {
                    store.mark_recovery_required(&op.workspace_id, &cause, &rollback).await?;
                    bail!("RECOVERY_REQUIRED: apply={cause}; rollback={rollback}");
                }
            }
        }
    }
}
```

`WorkspaceStore`、`VerifiedPatch`、`PatchReceipt` 和事务对象是待实现的项目类型。上面展示第三方 API 的实际调用与事务顺序，不宣称它们是现成库能力。Git 应由固定绝对路径的 helper 启动，隔离继承的 `GIT_*` / `CODEX_APPLY_GIT_CFG`、用户/系统 Git 配置和 fsmonitor；不要在多线程桌面进程中临时修改全局环境。可在只运行一次的受信任 Patch helper 中调用该库，或在 vendor 中注入受控 Git runner。应用自有空配置和空 hooks 目录，不能加载原仓库 hooks/filters。

### 5.4 事务与回滚的真实保证

- Patch 冲突发生在 staging，原目录没有变化，不会留下冲突标记或改用户 index。
- 发布前持久化 before/after 内容和清单；修改只限批准的文件。未提交修改是操作前状态的一部分，不能一律恢复到 Git HEAD。
- 原目录逐文件发布采用同卷临时文件和原子替换；新增、修改、删除都记录补偿操作。外部编辑器仍可能看到中间状态，不能宣称文件系统级多文件原子。
- 整体应用锁只能协调本应用。对于外部编辑器，发布前再次比较内容哈希，并尽可能持有适当文件句柄阻止共享写入；无法取得稳定条件则返回 WORKSPACE_BUSY。不能在并发外部修改后盲目回滚覆盖。
- 崩溃重启遇到 APPLYING 时先恢复；恢复失败则禁止该工作区后续写入并展示 RECOVERY_REQUIRED。恢复是幂等的，journal 记录每个文件的处理状态。
- 如果要求包括外部读者的严格原子性，将原项目发布改为显式导出；应用内通过不可变 generation + 原子 manifest 切换提交。这不是普通 Git reset 能补出的能力。
- 库 baseline 对文件大小有边界，不能把它当完整备份；before/after blob 存储负责逐字节备份，超出产品限制的文件在执行前明确拒绝。

### 5.5 /rewind

每次成功的发布持久化 `snapshotBefore`、`snapshotAfter`、父快照、operationId、变更文件及哈希。快照存储位于应用私有目录，不向用户分支自动提交，不修改用户 staged 状态。

`/rewind` 由 Vue 识别为用户命令，生成目标 snapshot 的恢复计划，按同一审批策略执行。恢复前要求当前相关文件与 snapshotAfter 匹配；如果用户后来编辑过，返回 REWIND_CONFLICT，展示恢复 diff，不强行覆盖。

恢复操作仍走同一个日志发布器，并形成新的可追踪快照。只撤回本次记录的文件；新建文件仅在内容仍匹配时删除；不执行用户仓库的 `git reset --hard` 或 `git clean -fd`。Shell 进程造成的网络副作用和工作区以外的外部状态不属于文件 rewind。

## 6. 通信协议、授权票据与 Vue

### 6.1 保留现有 SSE，不另造第二条执行通道

当前已有 Java -> Rust 的 `workspace_request` SSE 和 Rust -> Java 的结果 POST。保留这个方向：SSE 推送审批/执行事件，POST 提交审批/回执。WebSocket 可替换传输，但不要同时维护两套审批状态机。

拟新增端点：

```text
POST /api/ai/desktop-workspace/stream
POST /api/ai/approvals/{approvalId}/decision
GET  /api/ai/runs/{runId}/approvals
POST /api/ai/desktop-workspace/{runId}/prepared/{requestId}
POST /api/ai/desktop-workspace/{runId}/results/{requestId}
POST /api/ai/runs/{runId}/cancel
```

流事件带递增 event id；断线后查询 pending 和 operation 状态，不能收到重复 SSE 就重复执行。不要在 Rust 消费 SSE 的同一个循环中同步等待用户审批，否则后续事件和取消会被堵住。

### 6.2 Approval Request

```json
{
  "event": "approval_request",
  "data": {
    "schemaVersion": 1,
    "approvalId": "apr_01",
    "runId": "run_01",
    "toolCallId": "call_01",
    "operationId": "op_01",
    "deviceId": "desktop_01",
    "workspaceId": "ws_01",
    "mode": "SUGGEST",
    "policyVersion": 7,
    "kind": "APPLY_PATCH",
    "preparedPlanId": "plan_01",
    "operationDigest": "sha256:<完整摘要>",
    "baselineDigest": "sha256:<批准时文件状态摘要>",
    "preview": {
      "summary": "修改两个文件",
      "files": ["src/a.rs", "src/b.rs"],
      "unifiedDiff": "diff --git ..."
    },
    "expiresAt": "2026-11-19T10:10:00Z"
  }
}
```

Shell 的 preview 展示真实 executable、argv / 解码 script、cwd、网络能力、写入范围、超时和资源限制。无法预测任意 Shell 的精确文件 diff，只能展示执行计划；执行后对副本差异另行形成 Patch，按模式审批后发布原项目。

### 6.3 Approval Response

```json
{
  "approvalId": "apr_01",
  "runId": "run_01",
  "operationDigest": "sha256:<原请求摘要>",
  "policyVersion": 7,
  "decision": "APPROVE"
}
```

owner 从认证身份取得；device 从已绑定桌面连接取得。响应不接受新 Patch、命令或路径。修改内容意味着新的计划、新的 digest 和审批。

### 6.4 Execution Request

```json
{
  "event": "execution_request",
  "data": {
    "operationId": "op_01",
    "preparedPlanId": "plan_01",
    "workspaceId": "ws_01",
    "executionPermit": "<签名 JWS：仅 Java 与 Rust 传输，不发 Vue>"
  }
}
```

票据签名覆盖：issuer/audience、ownerId、deviceId、runId、toolCallId、operationId、workspaceId、preparedPlanId、operationDigest、baselineDigest、policyVersion、网络与资源策略、jti、nbf、exp。Rust 验签并与本地持久化计划逐项比较，原子消费 jti。票据有效期可为 30 秒，人工审批期限可为 5 分钟。

审批和执行摘要使用统一规范化编码，例如 RFC 8785 JSON + SHA-256，包含 Patch 原始字节和所有执行参数。不能沿用当前 ToolGateway 仅 8 字节截断的审计 digest 作为安全绑定。

已完成 operationId 返回既有回执；RUNNING 返回运行状态；不重新执行。不能声称可对任意有外部副作用的 Shell 实现 exactly-once：崩溃后状态不确定时返回 EXECUTION_UNKNOWN，需要用户决定下一步。

### 6.5 Operation Result

```json
{
  "schemaVersion": 1,
  "runId": "run_01",
  "operationId": "op_01",
  "ok": false,
  "status": "ROLLED_BACK",
  "errorCode": "PATCH_CONFLICT",
  "exitCode": null,
  "changedPaths": [],
  "conflictedPaths": ["src/a.rs"],
  "snapshotBefore": "snap_10",
  "snapshotAfter": null,
  "stdout": "",
  "stderr": "上下文不匹配",
  "truncated": false,
  "cleanupStatus": "COMPLETED"
}
```

仅 staging 冲突且尚未发布时，status 用 REJECTED / NOT_APPLIED；ROLLED_BACK 留给确实进行过发布并补偿成功的操作。输出和 diff 设置大小上限，必要时用分页详情，不能静默截断用户将要批准的实际变更。

### 6.6 Vue 3 交互片段

```vue
<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount } from 'vue'
import { invoke } from '@tauri-apps/api/core'
import { listen, type UnlistenFn } from '@tauri-apps/api/event'

type Approval = {
  approvalId: string; runId: string; operationDigest: string
  policyVersion: number; expiresAt: string
  preview: { summary: string; unifiedDiff?: string }
}
const pending = ref<Approval[]>([])
const busy = ref(new Set<string>())
const error = ref('')
let unlisten: UnlistenFn | undefined
let disposed = false
onMounted(async () => {
  const off = await listen<Approval>('approval-request', event => {
    if (!pending.value.some(p => p.approvalId === event.payload.approvalId))
      pending.value.push(event.payload)
  })
  if (disposed) off(); else unlisten = off
  // 挂载后经 Rust 查询 pending；与事件按 approvalId 去重。
})
onBeforeUnmount(() => { disposed = true; unlisten?.() })

async function decide(p: Approval, decision: 'APPROVE' | 'REJECT') {
  if (busy.value.has(p.approvalId)) return
  busy.value.add(p.approvalId)
  error.value = ''
  try {
    await invoke('approval_decide', { response: {
      approvalId: p.approvalId, runId: p.runId,
      operationDigest: p.operationDigest,
      policyVersion: p.policyVersion, decision,
    } })
    pending.value = pending.value.filter(x => x.approvalId !== p.approvalId)
  } catch (e) {
    error.value = String(e)
    // 超时/409 时重新查询服务端终态，不把请求失败当作已批准。
  } finally { busy.value.delete(p.approvalId) }
}
</script>

<template>
  <section v-for="p in pending" :key="p.approvalId">
    <p>{{ p.preview.summary }}</p>
    <pre>{{ p.preview.unifiedDiff }}</pre>
    <button :disabled="busy.has(p.approvalId)" @click="decide(p, 'APPROVE')">Approve</button>
    <button :disabled="busy.has(p.approvalId)" @click="decide(p, 'REJECT')">Reject</button>
  </section>
  <p role="alert">{{ error }}</p>
</template>
```

Vue 不接收 executionPermit，不调用 Shell 插件，不提供 `invoke('execute', { command })`。审批界面使用文本渲染，不能对模型生成的 Diff 使用未清洗的 `v-html`。

## 7. Tauri Capabilities 与 Rust Command 边界

当前项目未安装 tauri-plugin-shell，因此首选继续不安装。所有执行由 Rust 内部函数调用原生执行器。下面是替换后的 `capabilities/default.json` 示例；项目现有其他只读业务权限按需合并，不能原样同时保留旧 main.json 的执行权限。

```json
{
  "$schema": "../gen/schemas/desktop-schema.json",
  "identifier": "main",
  "description": "Agent UI with brokered approval and isolated execution",
  "windows": ["main"],
  "permissions": [
    "core:event:allow-listen",
    "core:event:allow-unlisten",
    "allow-run-agent",
    "allow-cancel-agent",
    "allow-select-workspace",
    "allow-approval-decide",
    "allow-list-pending-approvals",
    "allow-set-approval-mode",
    "allow-request-rewind"
  ]
}
```

此配置没有任何 Shell allow，前端不能使用插件执行。若某分支已经安装 Shell 插件，则额外加入以下 deny，并从所有匹配窗口的 capability 中删除 Shell allow / default：

```json
[
  "shell:deny-execute",
  "shell:deny-spawn",
  "shell:deny-stdin-write"
]
```

插件未注册时不要添加不存在的权限标识。也不要通过给 `cmd.exe`、`powershell.exe` 设置 `args: true` 来声称安全，这会形成绕过原生执行器的第二条路径。[Tauri Shell 权限](https://v2.tauri.app/plugin/shell/)

Custom Command 的自动权限生成需同步更新 build.rs：登记 `approval_decide` 等 UI 命令，并从 main.rs invoke handler 中移除旧 `exec_in_sandbox` 及能直接修改文件的旧入口。不要将内部 `execute_authorized` / `apply_patch_transaction` 注册为前端可调用 Command。

```rust
#[tauri::command]
async fn approval_decide(
    response: ApprovalResponse,
    state: tauri::State<'_, BrokerState>,
) -> Result<ApprovalStatus, String> {
    // 固定 Java endpoint；凭据在 Rust。只转发决定，不执行命令。
    state.require_approval_known_to_this_device(&response)?;
    state.java.submit_approval(response).await
}

// 普通 Rust 内部函数，无 #[tauri::command]。
async fn execute_authorized(
    state: &BrokerState, envelope: SignedExecutionEnvelope,
) -> Result<OperationReceipt, BrokerError> {
    let operation = state.verify_and_consume(envelope).await?;
    state.execute_verified(operation).await
}
```

Tauri capability 约束 WebView 的 IPC 调用；不会自动约束 Rust 自己的 `std::process::Command`。必须审计所有本地执行入口，不能只改 JSON。[Capabilities 文档](https://v2.tauri.app/security/capabilities/)

## 8. 对应现有项目的改造清单

| 位置 | 改造 |
|---|---|
| client `src-tauri/Cargo.toml` | 删除 Bollard，固定 rappct、Windows API 与 Patch 依赖 |
| client `src-tauri/src/sandbox/mod.rs` | 拆为 executor/windows、acl、job、workspace_registry、recovery |
| client `sandbox/workspace.rs` | WRITE / REPLACE 改为 PREPARE_PATCH / APPLY_PATCH / SHELL_EXEC / REWIND |
| client `java_client/mod.rs` | 新事件、签名票据、本机计划仓库、取消和幂等派发 |
| client `commands/agent.rs` | 手动 `/exec`、`/write` 也走 Java 审批；Java 不可用时不允许降级直接写入/执行 |
| client `commands/docker.rs` | 移除或迁移工作区选择及查询能力，删除 Docker 检测与创建入口 |
| client `build.rs`、`main.rs`、capabilities | 删除旧执行权限和 handler，新增审批 UI Command |
| client Vue `api/sandbox.ts`、stores、WorkspaceView | 改为运行时探测、审批模式、执行状态、Diff 和快照 |
| backend `ToolGateway.java` | 将计划与审批置于执行信号量和执行计时之前 |
| backend `DesktopWorkspaceAgent.java` | 删除 Docker/POSIX Prompt，注册 apply_patch 与 shell_exec |
| backend `LocalWorkspaceReads.java` | 拆成只读桥与已授权执行桥，分离审批/执行超时 |
| backend `AiController.java` | 审批响应、pending 查询、取消、SSE 事件和恢复 |

开发顺序：先完成 OS 权限与子进程清理验收，再接审批状态机，再接 staging Patch 和日志发布，最后替换 Vue 和删除旧路径。数据库依赖的 Docker Compose 可以保留：本次弃用的是代码执行沙箱，不能误删项目数据库环境。

## 9. 必须通过的验收

1. 在真实非管理员 Windows 账号运行，确认 LPAC token、Profile SID 与网络策略；LPAC 不可用时明确报错。
2. 允许执行副本内的读写，拒绝用户原目录写入、用户配置/凭据读取、敏感元数据读写，以及 link/ADS/大小写别名绕过。
3. 主进程立即派生子进程、超内存、多进程、无限循环、输出洪泛、超时、取消和 Broker 异常退出时，验证作业限制和全树清理。
4. 测试 Suggest/Auto-Edit/Full-Auto 全矩阵；拒绝后不执行；同 ID 重试不重执行；跨用户/设备响应、过期票据、参数修改、policy 版本修改都失败。
5. 审批等待超过原网关 30 秒时仍可响应；流断开、重连、Java 重启后状态明确，不会静默自动批准。
6. Patch 第二个文件冲突时原项目逐字节不变；用户原有 tracked/staged/untracked 内容不丢失；原 `.git` 完全不被 baseline 函数操作。
7. 在每个发布步骤注入失败/崩溃，验证恢复幂等；回滚失败进入 RECOVERY_REQUIRED，不能继续写。
8. /rewind 后续遇到用户编辑返回冲突；新增/删除文件可以按快照准确恢复；不会清理无关未跟踪文件。
9. 前端尝试直接 Shell、旧 exec Command、伪造 execution_request 或修改参数，均不能绕过 Java 审批和 Rust 本机授权。

这些测试通过前，只能称为实现候选，不能将示例代码直接标记为已经达到 OS 安全边界和多文件事务保证。
