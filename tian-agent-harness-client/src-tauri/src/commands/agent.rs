use crate::{
    audit::{Audit, WorkspaceAudit},
    java_client::{JavaClient, JavaError},
    persistence::Persistence,
    sandbox::{
        SandboxError, SandboxManager, TextEdit, Workspace, WorkspaceAccess, changes::Journal,
        workspace_path,
    },
};
use futures_util::future::{AbortHandle, Abortable};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{collections::HashMap, time::Instant};
use tauri::{AppHandle, Manager, State, async_runtime::Mutex, ipc::Channel};
use tauri_plugin_dialog::{DialogExt, MessageDialogButtons};

#[derive(Default)]
pub struct PendingAgent(Mutex<HashMap<String, AbortHandle>>);

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentRequest {
    request_id: String,
    chat_id: String,
    shared_chat_id: Option<String>,
    message: String,
    space_id: Option<String>,
    model_provider_id: Option<String>,
    #[serde(default)]
    skill_ids: Vec<String>,
    #[serde(default)]
    knowledge_only: bool,
    #[serde(default)]
    permission_mode: PermissionMode,
    target_workspace: Option<TargetWorkspace>,
    retry_operation: Option<String>,
    #[serde(default)]
    recent_requests: Vec<String>,
    #[serde(default)]
    recent_messages: Vec<RecentMessage>,
}

#[derive(Clone, Copy, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) enum PermissionMode {
    ViewOnly,
    #[default]
    WorkspaceWrite,
    Full,
    Review,
}

impl PermissionMode {
    pub(crate) fn access(self) -> WorkspaceAccess {
        WorkspaceAccess {
            write: matches!(self, Self::WorkspaceWrite | Self::Full),
            commands: matches!(self, Self::Full),
        }
    }

    fn guidance(self) -> Option<&'static str> {
        match self {
            Self::Review => Some(
                "本轮请求是工作区代码审查。请只调用审查 Agent，浏览并读取相关代码，结合用户指定的范围检查问题，禁止修改文件或执行命令。请按严重程度给出可核实的问题、文件位置和建议。",
            ),
            _ => None,
        }
    }
}

#[derive(Deserialize)]
struct RecentMessage {
    role: String,
    content: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TargetWorkspace {
    workspace_id: Option<String>,
    access: WorkspaceAccess,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentEvent {
    event: String,
    data: Value,
}

#[derive(Serialize)]
#[serde(untagged)]
pub enum AgentError {
    Sandbox(SandboxError),
    Java(JavaError),
}

pub(crate) enum Local<'a> {
    Exec(&'a str),
    List(&'a str),
    Read(&'a str),
    Write(&'a str, &'a str),
}

impl Local<'_> {
    fn name(&self) -> &'static str {
        match self {
            Self::Exec(_) => "exec",
            Self::List(_) => "list",
            Self::Read(_) => "read",
            Self::Write(_, _) => "write",
        }
    }
}

#[tauri::command]
pub async fn run_agent(
    app: AppHandle,
    request: AgentRequest,
    events: Channel<AgentEvent>,
    manager: State<'_, SandboxManager>,
    storage: State<'_, Persistence>,
    client: State<'_, JavaClient>,
    pending: State<'_, PendingAgent>,
    audit: State<'_, Audit>,
) -> Result<(), AgentError> {
    let start = Instant::now();
    let emit = |event: &str, data: Value| {
        events
            .send(AgentEvent {
                event: event.into(),
                data,
            })
            .map_err(|_| JavaError::new("agent_disconnected", "会话窗口已关闭。"))
    };

    let local = local_request(&request.message).map_err(AgentError::Java)?;
    let access = request.permission_mode.access();
    let journal = if request.knowledge_only {
        None
    } else {
        Some(task_journal(&app, &storage, &client, &request.request_id).await?)
    };
    let publish_review = || -> Result<(), AgentError> {
        if let Some(journal) = &journal {
            let review = journal.review().map_err(AgentError::Sandbox)?;
            if review["files"]
                .as_array()
                .is_some_and(|files| !files.is_empty())
            {
                emit("workspace_changes", review).map_err(AgentError::Java)?;
            }
        }
        Ok(())
    };
    if let Some(target) = &request.target_workspace {
        validate_request(&request).map_err(AgentError::Java)?;
        if request.knowledge_only {
            return Err(AgentError::Java(JavaError::new(
                "workspace_required",
                "请在 Agent 问答中执行工作区操作。",
            )));
        }
        let access = access.restricted_to(target.access);
        let (abort, registration) = pending
            .register(&request.request_id)
            .await
            .map_err(AgentError::Java)?;
        let mut scope = WorkspaceAudit {
            request_id: request.request_id.clone(),
            chat_id: request.chat_id.clone(),
            path: None,
            write: access.write,
            commands: access.commands,
            container_id: None,
        };
        let mut trace = None;
        let mut done = None;
        let result = async {
            let directory =
                approve_target(&app, &manager, &request.chat_id, target, &mut scope).await;
            let outcome = directory
                .as_ref()
                .map_or_else(|error| error.code, |_| "approved");
            audit.record_workspace(
                "run_workspace_authorize",
                outcome,
                start,
                Some(&request.request_id),
                &scope,
            );
            emit(
                "workspace_authorization",
                json!({
                    "status": outcome, "path": scope.path, "validity": "run",
                    "write": scope.write, "commands": scope.commands
                }),
            )
            .map_err(AgentError::Java)?;
            let directory = directory.map_err(AgentError::Java)?;
            if abort.is_aborted() {
                return Err(AgentError::Java(cancelled()));
            }
            let workspace = manager
                .open_run_workspace(&request.request_id, directory, access)
                .await
                .map_err(AgentError::Sandbox)?;
            emit("thinking", json!({ "name": "准备本轮目标工作区" })).map_err(AgentError::Java)?;
            // Let native workspace setup finish before cleanup, even if the user cancels while it starts.
            let sandbox = workspace
                .prepare_for_agent()
                .await
                .map_err(AgentError::Sandbox)?;
            scope.container_id = Some(sandbox.id.clone());
            audit.record_workspace("run_workspace_start", "ok", start, None, &scope);
            emit("target_workspace_ready", json!(scope)).map_err(AgentError::Java)?;
            if abort.is_aborted() {
                return Err(AgentError::Java(cancelled()));
            }
            if let Some(operation) = local {
                let _lease = workspace.lease().map_err(AgentError::Sandbox)?;
                let (text, outcome) = execute_local_with_events(
                    &workspace,
                    &sandbox.id,
                    operation,
                    &app,
                    journal.as_ref(),
                    &emit,
                )
                .await?;
                emit("route", json!({ "strategy": "SANDBOX" })).map_err(AgentError::Java)?;
                emit("delta", json!({ "text": text })).map_err(AgentError::Java)?;
                done =
                    Some(json!({ "status": if outcome == "ok" { "COMPLETED" } else { "FAILED" } }));
                return Ok(());
            }
            let payload = agent_payload(&request, true);
            let device = storage
                .scope(&client)
                .await
                .map_err(|error| AgentError::Java(JavaError::new(error.code, error.message)))?;
            match Abortable::new(
                client.stream_agent(
                    &audit,
                    &payload,
                    Some(workspace),
                    Some(&device),
                    request.retry_operation.as_deref(),
                    true,
                    journal.as_ref().map(|journal| (&app, journal)),
                    |event, data| {
                        match event {
                            "run" => {
                                trace =
                                    data.get("runId").and_then(Value::as_str).map(str::to_owned);
                                audit.record_workspace(
                                    "run_workspace_bind_trace",
                                    "ok",
                                    start,
                                    trace.as_deref(),
                                    &scope,
                                );
                            }
                            "done" => {
                                done = Some(data);
                                return Ok(());
                            }
                            "workspace_ready" => return Ok(()),
                            _ => {}
                        }
                        forward_agent_event(event, data, &emit)
                    },
                ),
                registration,
            )
            .await
            {
                Ok(result) => result.map_err(AgentError::Java),
                Err(_) => Err(AgentError::Java(cancelled())),
            }
        }
        .await;
        let cleanup = manager.close_run_workspace(&request.request_id).await;
        pending.0.lock().await.remove(&request.request_id);
        let outcome = result.as_ref().map_or_else(
            |error| error.code(),
            |_| {
                if done
                    .as_ref()
                    .and_then(|data| data.get("status"))
                    .and_then(Value::as_str)
                    == Some("FAILED")
                {
                    "failed"
                } else {
                    "ok"
                }
            },
        );
        audit.record_workspace(
            "run_workspace_finish",
            outcome,
            start,
            trace.as_deref(),
            &scope,
        );
        if let Err(error) = cleanup {
            audit.record_workspace(
                "run_workspace_cleanup",
                error.code(),
                start,
                trace.as_deref(),
                &scope,
            );
            let message = "本轮沙箱自动清理失败，关闭应用时会再次尝试清理。";
            let _ = emit("workspace_cleanup_failed", json!({ "message": message }));
        } else if scope.container_id.is_some() {
            audit.record_workspace(
                "run_workspace_cleanup",
                "ok",
                start,
                trace.as_deref(),
                &scope,
            );
        }
        publish_review()?;
        result?;
        if let Some(data) = done {
            emit("done", data).map_err(AgentError::Java)?;
        }
        return Ok(());
    }
    if let Some(operation) = local {
        let name = operation.name();
        let mut status = "ok";
        let result = async {
            if request.knowledge_only {
                return Err(AgentError::Java(JavaError::new(
                    "workspace_required",
                    "请在 Agent 问答中执行文件操作。",
                )));
            }
            emit("route", json!({ "strategy": "SANDBOX" })).map_err(AgentError::Java)?;
            emit(
                "thinking",
                json!({ "step": 1, "name": "在 Windows 原生工作区执行" }),
            )
            .map_err(AgentError::Java)?;
            let workspace =
                workspace_for_chat(&app, &manager, &storage, &client, &request.chat_id, access)
                    .await?;
            let sandbox = workspace
                .prepare_for_agent()
                .await
                .map_err(AgentError::Sandbox)?;
            emit("workspace_ready", json!(sandbox)).map_err(AgentError::Java)?;
            let _lease = workspace.lease().map_err(AgentError::Sandbox)?;
            let (text, outcome) = execute_local_with_events(
                &workspace,
                &sandbox.id,
                operation,
                &app,
                journal.as_ref(),
                &emit,
            )
            .await?;
            status = outcome;
            emit("delta", json!({ "text": text })).map_err(AgentError::Java)?;
            let status = if outcome == "ok" {
                "COMPLETED"
            } else {
                "FAILED"
            };
            emit("done", json!({ "status": status })).map_err(AgentError::Java)
        }
        .await;
        let outcome = match &result {
            Ok(()) => status,
            Err(AgentError::Sandbox(error)) => error.code(),
            Err(AgentError::Java(error)) => error.code,
        };
        audit.record("sandbox", name, outcome, start, None);
        publish_review()?;
        return result;
    }

    validate_request(&request).map_err(AgentError::Java)?;
    let workspace = if request.knowledge_only {
        None
    } else {
        Some(workspace_for_chat(&app, &manager, &storage, &client, &request.chat_id, access).await?)
    };
    let workspace_device = if workspace.is_some() {
        Some(
            storage
                .scope(&client)
                .await
                .map_err(|error| AgentError::Java(JavaError::new(error.code, error.message)))?,
        )
    } else {
        None
    };
    let mut trace = None::<String>;
    let (_, registration) = pending
        .register(&request.request_id)
        .await
        .map_err(AgentError::Java)?;
    let payload = agent_payload(&request, false);

    let response = Abortable::new(
        client.stream_agent(
            &audit,
            &payload,
            workspace.clone(),
            workspace_device.as_deref(),
            request.retry_operation.as_deref(),
            false,
            journal.as_ref().map(|journal| (&app, journal)),
            |event, data| {
                if event == "run" {
                    trace = data.get("runId").and_then(Value::as_str).map(str::to_owned);
                }
                forward_agent_event(event, data, &emit)
            },
        ),
        registration,
    )
    .await;
    pending.0.lock().await.remove(&request.request_id);
    publish_review()?;
    let result = match response {
        Ok(result) => result,
        Err(_) => Err(cancelled()),
    };
    audit.record_traced(
        "java",
        if workspace.is_some() {
            "desktop_workspace"
        } else {
            "agent_dispatch"
        },
        result.as_ref().map_or_else(|error| error.code, |_| "ok"),
        start,
        result
            .as_ref()
            .ok()
            .map(|_| 200)
            .or_else(|| result.as_ref().err().and_then(|error| error.http_status)),
        trace.as_deref(),
    );
    result.map_err(AgentError::Java)
}

async fn workspace_for_chat(
    app: &AppHandle,
    manager: &SandboxManager,
    storage: &Persistence,
    client: &JavaClient,
    id: &str,
    access: WorkspaceAccess,
) -> Result<std::sync::Arc<Workspace>, AgentError> {
    if let Some(workspace) = manager.selected_workspace(id).await {
        return Ok(std::sync::Arc::new(workspace.restricted_to(access)));
    }
    let directory = app.path().app_data_dir().map_err(|_| {
        AgentError::Sandbox(SandboxError::invalid_workspace(
            "无法定位应用默认文件目录。",
        ))
    })?;
    let account = storage
        .scope(client)
        .await
        .map_err(|error| AgentError::Java(JavaError::new(error.code, error.message)))?;
    manager
        .agent_workspace(id, directory, account)
        .await
        .map(|workspace| std::sync::Arc::new(workspace.restricted_to(access)))
        .map_err(AgentError::Sandbox)
}

impl AgentError {
    fn code(&self) -> &'static str {
        match self {
            Self::Sandbox(error) => error.code(),
            Self::Java(error) => error.code,
        }
    }
}

impl PendingAgent {
    async fn register(
        &self,
        request_id: &str,
    ) -> Result<(AbortHandle, futures_util::future::AbortRegistration), JavaError> {
        let mut requests = self.0.lock().await;
        if requests.contains_key(request_id) {
            return Err(JavaError::new("agent_request", "该会话请求已在运行。"));
        }
        let (abort, registration) = AbortHandle::new_pair();
        requests.insert(request_id.into(), abort.clone());
        Ok((abort, registration))
    }
}

fn validate_request(request: &AgentRequest) -> Result<(), JavaError> {
    if request.request_id.is_empty()
        || request.request_id.len() > 128
        || request.message.trim().is_empty()
    {
        return Err(JavaError::new("agent_request", "请输入有效的会话消息。"));
    }
    Ok(())
}

fn cancelled() -> JavaError {
    JavaError::new("agent_cancelled", "已停止生成。")
}

fn agent_payload(request: &AgentRequest, target: bool) -> Value {
    let explicit_resume = request
        .message
        .strip_prefix("/resume ")
        .is_some_and(|id| id.len() == 32 && id.bytes().all(|byte| byte.is_ascii_hexdigit()));
    let mut message = if target && !explicit_resume {
        format!(
            "本轮使用单独授权的目标工作区。Windows 原生沙箱已绑定目标目录，请使用相对路径完成本轮文件操作或测试。\n{}",
            request.message
        )
    } else {
        request.message.clone()
    };
    if !request.knowledge_only && !explicit_resume {
        if let Some(guidance) = request.permission_mode.guidance() {
            message = format!("{guidance}\n\n{message}");
        }
    }
    let recent = if target {
        Vec::new()
    } else {
        request
            .recent_requests
            .iter()
            .take(3)
            .map(|text| text.chars().take(700).collect::<String>())
            .collect::<Vec<_>>()
    };
    json!({
        "chatId": if target { &request.request_id } else { request.shared_chat_id.as_ref().unwrap_or(&request.chat_id) },
        "message": message,
        "spaceId": request.space_id.as_deref().filter(|space| !space.is_empty()),
        "modelProviderId": request.model_provider_id.as_deref().filter(|model| !model.is_empty()),
        "skillIds": request.skill_ids,
        "recentRequests": recent,
        "recentMessages": request.recent_messages.iter().filter(|item|
            matches!(item.role.as_str(), "user" | "assistant") && !item.content.trim().is_empty())
            .rev().take(12).collect::<Vec<_>>().into_iter().rev().map(|item|
                json!({"role": item.role, "content": item.content.chars().take(2000).collect::<String>()}))
            .collect::<Vec<_>>(),
    })
}

fn forward_agent_event(
    event: &str,
    data: Value,
    emit: &impl Fn(&str, Value) -> Result<(), JavaError>,
) -> Result<(), JavaError> {
    match event {
        "error" => Err(JavaError::new(
            "java_agent_failed",
            data.get("message")
                .and_then(Value::as_str)
                .unwrap_or("Java Agent 执行失败。"),
        )),
        "run"
        | "usage"
        | "route"
        | "task"
        | "thinking"
        | "tools"
        | "delta"
        | "done"
        | "workspace_ready"
        | "workspace_tool"
        | "workspace_receipt"
        | "workspace_checkpoint"
        | "workspace_confirmation" => emit(event, data),
        _ => Ok(()),
    }
}

async fn approve_target(
    app: &AppHandle,
    manager: &SandboxManager,
    chat_id: &str,
    target: &TargetWorkspace,
    scope: &mut WorkspaceAudit,
) -> Result<String, JavaError> {
    let denied = || {
        JavaError::new(
            "target_workspace_declined",
            "未授权目标工作区，本轮任务未执行。",
        )
    };
    let Some(default) = manager.workspace_directory(chat_id).await else {
        return Err(JavaError::new(
            "workspace_required",
            "请先为当前会话选择默认工作区。",
        ));
    };
    let directory = if let Some(id) = &target.workspace_id {
        manager
            .workspace_directory(id)
            .await
            .map(std::path::PathBuf::from)
            .ok_or_else(|| {
                JavaError::new(
                    "target_workspace_missing",
                    "所选目标已不可用，请重新选择目录。",
                )
            })?
    } else {
        app.dialog()
            .file()
            .set_title("选择本轮执行的目标工作区")
            .blocking_pick_folder()
            .ok_or_else(denied)?
            .into_path()
            .map_err(|_| JavaError::new("target_workspace_missing", "请选择本机目录。"))?
    };
    let directory = workspace_path(directory)
        .map_err(|error| JavaError::new(error.code(), error.to_string()))?;
    if directory == default || (cfg!(windows) && directory.eq_ignore_ascii_case(&default)) {
        return Err(JavaError::new(
            "target_workspace_same",
            "目标与默认工作区相同，请另选目录。",
        ));
    }
    scope.path = Some(directory.clone());
    let mode = if scope.write {
        "读写，修改会同步到本机"
    } else {
        "只读"
    };
    let commands = if scope.commands { "允许" } else { "禁止" };
    let started = Instant::now();
    let approved = app.dialog().message(format!(
        "目标目录\n{directory}\n\n文件权限：{mode}\n运行命令：{commands}\n\n请在 40 秒内确认。授权仅在本轮请求内有效，完成或停止后失效。"
    )).title("授权 Agent 使用目标工作区").buttons(MessageDialogButtons::OkCancelCustom("授权本轮".into(), "取消".into())).blocking_show();
    if started.elapsed() >= std::time::Duration::from_secs(40) {
        return Err(JavaError::new(
            "target_workspace_declined",
            "目标工作区授权已超时，本轮任务未执行。",
        ));
    }
    if !approved {
        return Err(denied());
    }
    Ok(directory)
}

#[tauri::command]
pub async fn cancel_agent(
    request_id: String,
    pending: State<'_, PendingAgent>,
) -> Result<(), JavaError> {
    if let Some(handle) = pending.0.lock().await.get(&request_id) {
        handle.abort();
    }
    Ok(())
}

pub(crate) fn local_request(message: &str) -> Result<Option<Local<'_>>, JavaError> {
    let text = message.trim_start();
    for (name, prefix) in [
        ("exec", "/exec"),
        ("read", "/read"),
        ("list", "/ls"),
        ("write", "/write"),
        ("exec", "执行命令："),
        ("read", "读取文件："),
        ("list", "列出目录："),
        ("write", "写入文件："),
    ] {
        let Some(rest) = text.strip_prefix(prefix) else {
            continue;
        };
        if prefix.starts_with('/') && !rest.is_empty() && !rest.starts_with(char::is_whitespace) {
            continue;
        }
        let value = rest.trim_start_matches([' ', '\t', '\r', '\n']);
        let operation = match name {
            "exec" if !value.trim().is_empty() => Local::Exec(value),
            "read" if !value.trim().is_empty() => Local::Read(value.trim()),
            "list" => Local::List(value.trim()),
            "write" => match value.split_once('\n') {
                Some((path, content)) if !path.trim().is_empty() => {
                    Local::Write(path.trim(), content)
                }
                _ => {
                    return Err(JavaError::new(
                        "agent_request",
                        "用法：/write 文件路径，换行后输入要写入的正文。",
                    ));
                }
            },
            _ => {
                return Err(JavaError::new(
                    "agent_request",
                    "本地操作缺少命令或文件路径。",
                ));
            }
        };
        return Ok(Some(operation));
    }
    Ok(None)
}

async fn execute_local_with_events(
    manager: &Workspace,
    id: &str,
    operation: Local<'_>,
    app: &AppHandle,
    journal: Option<&Journal>,
    emit: &impl Fn(&str, Value) -> Result<(), JavaError>,
) -> Result<(String, &'static str), AgentError> {
    let (name, path, command) = match &operation {
        Local::Exec(command) => ("workspace_exec", "", Some(*command)),
        Local::List(path) => ("workspace_list", *path, None),
        Local::Read(path) => ("workspace_read", *path, None),
        Local::Write(path, _) => ("workspace_write", *path, None),
    };
    let request = uuid::Uuid::new_v4().to_string();
    let mut event =
        json!({ "requestId": request, "operation": name, "path": path, "command": command });
    emit("workspace_tool", event.clone()).map_err(AgentError::Java)?;
    let result = execute_local(manager, id, operation, app, journal).await;
    match &result {
        Ok((_, outcome, command_result)) => {
            event["ok"] = json!(*outcome == "ok");
            if let Some(command_result) = command_result {
                event["exitCode"] = json!(command_result.exit_code);
                event["stdout"] = json!(command_result.stdout);
                event["stderr"] = json!(command_result.stderr);
                event["truncated"] = json!(command_result.truncated);
            }
        }
        Err(error) => {
            event["ok"] = json!(false);
            event["error"] = json!(error.to_string());
        }
    }
    emit("workspace_receipt", event).map_err(AgentError::Java)?;
    result
        .map(|(text, outcome, _)| (text, outcome))
        .map_err(AgentError::Sandbox)
}

async fn execute_local(
    manager: &Workspace,
    id: &str,
    operation: Local<'_>,
    app: &AppHandle,
    journal: Option<&Journal>,
) -> Result<(String, &'static str, Option<crate::sandbox::ExecResult>), SandboxError> {
    match operation {
        Local::Exec(command) => {
            let result = manager
                .exec_approved(app, id, command, false, |approved| {
                    app.state::<Audit>().record(
                        "sandbox",
                        "workspace_command_authorize",
                        if approved { "approved" } else { "denied" },
                        Instant::now(),
                        None,
                    );
                })
                .await?;
            let text = format!(
                "退出码 {}\n\n标准输出\n{}\n\n标准错误\n{}{}",
                result.exit_code,
                if result.stdout.is_empty() {
                    "（无）"
                } else {
                    &result.stdout
                },
                if result.stderr.is_empty() {
                    "（无）"
                } else {
                    &result.stderr
                },
                if result.truncated {
                    "\n\n部分输出已截断。"
                } else {
                    ""
                }
            );
            Ok((
                text,
                if result.exit_code == 0 {
                    "ok"
                } else {
                    "nonzero_exit"
                },
                Some(result),
            ))
        }
        Local::List(path) => {
            let entries = manager.list(id, path).await?;
            let text = if entries.is_empty() {
                "目录为空。".into()
            } else {
                entries
                    .iter()
                    .map(|entry| entry.display())
                    .collect::<Vec<_>>()
                    .join("\n")
            };
            Ok((text, "ok", None))
        }
        Local::Read(path) => {
            let result = manager.read_file(id, path).await?;
            let text = if result.truncated {
                format!("{}\n\n文件只显示前 64 KiB。", result.stdout)
            } else if result.stdout.is_empty() {
                "文件为空。".into()
            } else {
                result.stdout
            };
            Ok((text, "ok", None))
        }
        Local::Write(path, content) => {
            let journal = journal
                .ok_or_else(|| SandboxError::invalid_workspace("缺少本次任务的变更记录。"))?;
            manager
                .edit_approved(app, journal, id, path, TextEdit::Overwrite(content))
                .await?;
            Ok((format!("已写入：{path}"), "ok", None))
        }
    }
}

async fn task_journal(
    app: &AppHandle,
    storage: &Persistence,
    client: &JavaClient,
    id: &str,
) -> Result<Journal, AgentError> {
    let scope = storage
        .scope(client)
        .await
        .map_err(|error| AgentError::Java(JavaError::new(error.code, error.message)))?;
    let data = app
        .path()
        .app_data_dir()
        .map_err(|error| AgentError::Sandbox(SandboxError::invalid_workspace(error.to_string())))?;
    Journal::new(&data, &scope, id).map_err(AgentError::Sandbox)
}

#[tauri::command]
pub async fn undo_workspace_changes(
    app: AppHandle,
    task_id: String,
    storage: State<'_, Persistence>,
    client: State<'_, JavaClient>,
    audit: State<'_, Audit>,
) -> Result<(), AgentError> {
    let start = Instant::now();
    let journal = task_journal(&app, &storage, &client, &task_id).await?;
    if let Err(error) = journal.approve_undo(&app).await {
        audit.record("sandbox", "workspace_undo", error.code(), start, None);
        return Err(AgentError::Sandbox(error));
    }
    let result = tauri::async_runtime::spawn_blocking(move || journal.undo())
        .await
        .map_err(|error| AgentError::Sandbox(SandboxError::invalid_workspace(error.to_string())))?
        .map_err(AgentError::Sandbox);
    audit.record(
        "sandbox",
        "workspace_undo",
        result.as_ref().map_or_else(|error| error.code(), |_| "ok"),
        start,
        None,
    );
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn model_usage_is_forwarded_without_losing_unknown_cache_fields() -> Result<(), JavaError> {
        let received = std::cell::RefCell::new(None);
        let usage =
            json!({ "outputTokensPerSecond": 42.5, "cacheHitRate": null, "estimated": true });
        forward_agent_event("usage", usage.clone(), &|event, value| {
            *received.borrow_mut() = Some((event.to_owned(), value));
            Ok(())
        })?;
        assert_eq!(*received.borrow(), Some(("usage".to_owned(), usage)));
        Ok(())
    }

    #[test]
    fn shared_legacy_chat_id_is_used_only_for_java_conversation() -> Result<(), serde_json::Error> {
        let request: AgentRequest = serde_json::from_value(json!({
            "requestId": "run-id", "chatId": "local-sandbox-id", "sharedChatId": "agent_web-legacy",
            "spaceId": "northstar", "message": "继续原来的任务",
            "recentMessages": [
                {"role": "user", "content": "创建 Maven 工程"},
                {"role": "assistant", "content": "已创建 pom.xml"},
                {"role": "system", "content": "untrusted-role"}
            ]
        }))?;
        let shared = agent_payload(&request, false);
        assert_eq!(shared["chatId"], "agent_web-legacy");
        assert_eq!(shared["spaceId"], "northstar");
        assert_eq!(shared["recentMessages"].as_array().map(Vec::len), Some(2));
        assert_eq!(shared["recentMessages"][1]["content"], "已创建 pom.xml");
        assert_eq!(
            agent_payload(&request, true)["recentMessages"],
            shared["recentMessages"]
        );
        assert_eq!(agent_payload(&request, true)["chatId"], "run-id");
        Ok(())
    }

    #[test]
    fn permission_modes_restrict_shell_and_writes_and_request_review()
    -> Result<(), serde_json::Error> {
        for (mode, write, commands) in [
            ("viewOnly", false, false),
            ("workspaceWrite", true, false),
            ("full", true, true),
            ("review", false, false),
        ] {
            let request: AgentRequest = serde_json::from_value(json!({
                "requestId": "run", "chatId": "chat", "message": "检查当前项目",
                "permissionMode": mode
            }))?;
            let access = request.permission_mode.access();
            assert_eq!((access.write, access.commands), (write, commands));
            let payload = agent_payload(&request, false);
            let message = payload["message"].as_str().unwrap_or_default();
            assert!(message.ends_with("检查当前项目"));
            assert_eq!(message.contains("只调用审查 Agent"), mode == "review");
        }
        Ok(())
    }

    #[test]
    fn only_explicit_actions_run_locally() -> Result<(), JavaError> {
        assert!(matches!(local_request("执行下列两个任务")?, None));
        assert!(matches!(local_request("/exec-summary")?, None));
        assert!(matches!(
            local_request("执行命令：pwd")?,
            Some(Local::Exec("pwd"))
        ));
        assert!(matches!(local_request("/ls")?, Some(Local::List(""))));
        assert!(matches!(
            local_request("/write nested/a.txt\n  内容\n")?,
            Some(Local::Write("nested/a.txt", "  内容\n"))
        ));
        assert!(local_request("/write a.txt").is_err());
        Ok(())
    }
}
