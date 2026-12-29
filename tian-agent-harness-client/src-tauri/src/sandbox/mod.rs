pub(crate) mod changes;
#[cfg(windows)]
mod windows;
pub(crate) mod workspace;

use serde::Serialize;
use sha2::{Digest, Sha256};
use std::{
    collections::HashMap,
    fmt,
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::{
        Arc, OnceLock,
        atomic::{AtomicBool, Ordering},
    },
};
use tauri::async_runtime::Mutex;

const OUTPUT_LIMIT: usize = 64 * 1024;
const LIST_LIMIT: usize = 200;

#[derive(Default)]
pub struct SandboxManager {
    workspaces: Mutex<HashMap<String, Arc<Workspace>>>,
    run_workspaces: Mutex<HashMap<String, Arc<Workspace>>>,
}
#[derive(Default)]
pub(crate) struct Workspace {
    state: Arc<WorkspaceState>,
    access: WorkspaceAccess,
}
#[derive(Default)]
struct WorkspaceState {
    workspace_task: Mutex<()>,
    selected: Mutex<Option<String>>,
    default_directory: OnceLock<DefaultDirectory>,
    active: Mutex<Option<ActiveSandbox>>,
}
#[derive(Clone, Copy, serde::Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct WorkspaceAccess {
    pub write: bool,
    pub commands: bool,
}
impl WorkspaceAccess {
    pub(crate) fn restricted_to(self, limit: Self) -> Self {
        Self {
            write: self.write && limit.write,
            commands: self.commands && limit.commands,
        }
    }
}
impl Default for WorkspaceAccess {
    fn default() -> Self {
        Self {
            write: true,
            commands: true,
        }
    }
}
struct DefaultDirectory {
    app_data: PathBuf,
    account: String,
    chat: String,
}
impl DefaultDirectory {
    fn prepare(&self) -> Result<String, SandboxError> {
        let app_data = self.app_data.canonicalize().map_err(io_error)?;
        let account = self.account.as_str();
        let chat = self.chat.as_str();
        for component in [account, chat] {
            if component.is_empty()
                || component.contains(['/', '\\', ':'])
                || component == "."
                || component == ".."
            {
                return Err(SandboxError::invalid_workspace("默认工作区标识无效。"));
            }
        }
        let legacy = ["agent-files", account, chat];
        let current = ["runtime", "agent-files", account, chat];
        let components: &[&str] = match std::fs::symlink_metadata(
            app_data.join("agent-files").join(account).join(chat),
        ) {
            Ok(_) => &legacy,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => &current,
            Err(e) => return Err(io_error(e)),
        };
        let mut directory = app_data;
        for component in components {
            directory.push(component);
            match std::fs::create_dir(&directory) {
                Ok(()) => (),
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => (),
                Err(e) => return Err(io_error(e)),
            }
            let metadata = std::fs::symlink_metadata(&directory).map_err(io_error)?;
            if !metadata.is_dir() || is_link(&metadata) {
                return Err(path_error());
            }
        }
        workspace_path(directory)
    }
}
#[derive(Clone)]
struct ActiveSandbox {
    info: SandboxInfo,
    cancelled: Arc<AtomicBool>,
    observed_files: HashMap<PathBuf, [u8; 32]>,
}
#[derive(Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct SandboxInfo {
    pub(crate) id: String,
    workspace_path: String,
    default_workspace: bool,
    engine: &'static str,
    status: &'static str,
}
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SandboxStatus {
    pub available: bool,
    detail: String,
}
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ExecResult {
    pub stdout: String,
    pub stderr: String,
    pub exit_code: i64,
    pub truncated: bool,
}
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FileEntry {
    name: String,
    path: String,
    kind: EntryKind,
}
#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum EntryKind {
    Directory,
    File,
    Symlink,
    Other,
}
#[derive(Debug, Serialize)]
#[serde(rename_all = "snake_case")]
enum ErrorCode {
    UnsupportedEngine,
    InvalidWorkspace,
    AlreadyRunning,
    WorkspaceBusy,
    FileConflict,
    InvalidSandbox,
    InvalidCommand,
    AccessDenied,
    InvalidPath,
    Execution,
}
#[derive(Debug, Serialize)]
pub struct SandboxError {
    code: ErrorCode,
    message: String,
}
impl SandboxError {
    fn new(code: ErrorCode, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }
    pub fn code(&self) -> &'static str {
        match self.code {
            ErrorCode::UnsupportedEngine => "unsupported_engine",
            ErrorCode::InvalidWorkspace => "invalid_workspace",
            ErrorCode::AlreadyRunning => "already_running",
            ErrorCode::WorkspaceBusy => "workspace_busy",
            ErrorCode::FileConflict => "file_conflict",
            ErrorCode::InvalidSandbox => "invalid_sandbox",
            ErrorCode::InvalidCommand => "invalid_command",
            ErrorCode::AccessDenied => "workspace_access_denied",
            ErrorCode::InvalidPath => "invalid_path",
            ErrorCode::Execution => "execution_error",
        }
    }
    pub fn invalid_workspace(message: impl Into<String>) -> Self {
        Self::new(ErrorCode::InvalidWorkspace, message)
    }
}

pub(crate) enum TextEdit<'a> {
    Create(&'a str),
    Overwrite(&'a str),
    Delete,
    Replace {
        search: &'a str,
        replacement: &'a str,
    },
}
impl fmt::Display for SandboxError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}
impl std::error::Error for SandboxError {}
fn io_error(e: std::io::Error) -> SandboxError {
    SandboxError::new(ErrorCode::Execution, e.to_string())
}
fn path_error() -> SandboxError {
    SandboxError::new(
        ErrorCode::InvalidPath,
        "只能访问授权工作区内的普通路径，禁止敏感目录、链接、设备路径和上级目录。",
    )
}
pub async fn check_native_sandbox() -> SandboxStatus {
    #[cfg(windows)]
    let result = tauri::async_runtime::spawn_blocking(windows::probe)
        .await
        .map_err(|e| SandboxError::new(ErrorCode::Execution, e.to_string()))
        .and_then(|r| r);
    #[cfg(not(windows))]
    let result: Result<(), SandboxError> = Err(SandboxError::new(
        ErrorCode::UnsupportedEngine,
        "原生沙箱仅支持 Windows。",
    ));
    match result {
        Ok(()) => SandboxStatus {
            available: true,
            detail: "Windows AppContainer 可用；每条命令自动创建新的受限进程，工作区文件持续共享。"
                .into(),
        },
        Err(e) => SandboxStatus {
            available: false,
            detail: e.to_string(),
        },
    }
}
impl SandboxManager {
    pub(crate) async fn workspace(&self, key: &str) -> Result<Arc<Workspace>, SandboxError> {
        if key.is_empty()
            || key.len() > 128
            || !key
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
        {
            return Err(SandboxError::invalid_workspace("工作区会话标识无效。"));
        }
        Ok(self
            .workspaces
            .lock()
            .await
            .entry(key.into())
            .or_default()
            .clone())
    }

    pub(crate) async fn agent_workspace(
        &self,
        key: &str,
        app_data: PathBuf,
        account: String,
    ) -> Result<Arc<Workspace>, SandboxError> {
        let workspace = self.workspace(key).await?;
        workspace
            .state
            .default_directory
            .get_or_init(|| DefaultDirectory {
                app_data,
                account,
                chat: key.into(),
            });
        Ok(workspace)
    }

    pub(crate) async fn selected_workspace(&self, key: &str) -> Option<Arc<Workspace>> {
        let workspace = self.workspaces.lock().await.get(key).cloned()?;
        let selected = workspace.state.selected.lock().await.is_some();
        selected.then_some(workspace)
    }

    pub async fn release(&self, key: &str) -> Result<(), SandboxError> {
        let workspace = self.workspaces.lock().await.get(key).cloned();
        if let Some(workspace) = workspace {
            let _lease = workspace.lease()?;
            workspace.shutdown().await?;
            let mut workspaces = self.workspaces.lock().await;
            if workspaces
                .get(key)
                .is_some_and(|current| Arc::ptr_eq(current, &workspace))
            {
                workspaces.remove(key);
            }
        }
        Ok(())
    }

    pub(crate) async fn workspace_directory(&self, key: &str) -> Option<String> {
        self.selected_workspace(key)
            .await?
            .state
            .selected
            .lock()
            .await
            .clone()
    }

    pub(crate) async fn open_run_workspace(
        &self,
        request_id: &str,
        directory: String,
        access: WorkspaceAccess,
    ) -> Result<Arc<Workspace>, SandboxError> {
        let mut runs = self.run_workspaces.lock().await;
        if runs.contains_key(request_id) {
            return Err(SandboxError::invalid_workspace("该请求已有独立执行沙箱。"));
        }
        let workspace = Arc::new(Workspace {
            state: Arc::new(WorkspaceState {
                selected: Mutex::new(Some(directory)),
                ..Default::default()
            }),
            access,
        });
        runs.insert(request_id.into(), workspace.clone());
        Ok(workspace)
    }

    pub(crate) async fn close_run_workspace(&self, request_id: &str) -> Result<(), SandboxError> {
        let workspace = self.run_workspaces.lock().await.get(request_id).cloned();
        if let Some(workspace) = workspace {
            workspace.shutdown().await?;
            self.run_workspaces.lock().await.remove(request_id);
        }
        Ok(())
    }

    pub async fn shutdown(&self) -> Result<bool, SandboxError> {
        let mut workspaces: Vec<_> = self.workspaces.lock().await.values().cloned().collect();
        workspaces.extend(self.run_workspaces.lock().await.values().cloned());
        let results =
            futures_util::future::join_all(workspaces.iter().map(|workspace| workspace.shutdown()))
                .await;
        let mut removed = false;
        for result in results {
            removed |= result?;
        }
        Ok(removed)
    }
}

impl Workspace {
    pub(crate) fn restricted_to(&self, access: WorkspaceAccess) -> Self {
        Self {
            state: Arc::clone(&self.state),
            access: self.access.restricted_to(access),
        }
    }

    pub(crate) fn lease(&self) -> Result<impl Drop + Send + '_, SandboxError> {
        self.state.workspace_task.try_lock().map_err(|_| {
            SandboxError::new(ErrorCode::WorkspaceBusy, "当前会话的工作区任务正在执行。")
        })
    }
    pub(crate) async fn bind_directory(&self, selected: String) -> Result<String, SandboxError> {
        let mut binding = self.state.active.lock().await;
        if let Some(old) = binding.take() {
            old.cancelled.store(true, Ordering::Release);
        }
        *self.state.selected.lock().await = Some(selected.clone());
        Ok(selected)
    }
    /// Prepare only an authorized directory binding; no process/profile is kept alive.
    pub(crate) async fn prepare_for_agent(&self) -> Result<SandboxInfo, SandboxError> {
        if let Some(info) = self.current().await {
            return Ok(info);
        }
        let _lease = self.lease()?;
        if let Some(info) = self.current().await {
            return Ok(info);
        }
        let selected = self.state.selected.lock().await.clone();
        match selected {
            Some(path) => self.create_authorized(path, false).await,
            None => {
                let dir = self
                    .state
                    .default_directory
                    .get()
                    .ok_or_else(|| SandboxError::invalid_workspace("请先选择工作区。"))?;
                self.create_authorized(dir.prepare()?, true).await
            }
        }
    }
    async fn create_authorized(
        &self,
        path: String,
        default_workspace: bool,
    ) -> Result<SandboxInfo, SandboxError> {
        let mut slot = self.state.active.lock().await;
        if slot.is_some() {
            return Err(SandboxError::new(
                ErrorCode::AlreadyRunning,
                "当前会话已有原生沙箱。",
            ));
        }
        if (!default_workspace
            && self.state.selected.lock().await.as_deref() != Some(path.as_str()))
            || workspace_path(PathBuf::from(&path))? != path
        {
            return Err(SandboxError::invalid_workspace(
                "请通过目录选择器授权工作区。",
            ));
        }
        if !cfg!(windows) {
            return Err(SandboxError::new(
                ErrorCode::UnsupportedEngine,
                "原生沙箱仅支持 Windows。",
            ));
        }
        let info = SandboxInfo {
            id: uuid::Uuid::new_v4().to_string(),
            workspace_path: path,
            default_workspace,
            engine: "windows-appcontainer",
            status: "ready",
        };
        *slot = Some(ActiveSandbox {
            info: info.clone(),
            cancelled: Arc::new(AtomicBool::new(false)),
            observed_files: HashMap::new(),
        });
        Ok(info)
    }
    pub async fn current(&self) -> Option<SandboxInfo> {
        self.state
            .active
            .lock()
            .await
            .as_ref()
            .map(|s| s.info.clone())
    }
    pub(crate) async fn owns_binding(&self, id: &str) -> bool {
        self.state
            .active
            .lock()
            .await
            .as_ref()
            .is_some_and(|s| s.info.id == id && !s.cancelled.load(Ordering::Acquire))
    }
    #[cfg(test)]
    pub async fn stop(&self, id: &str) -> Result<(), SandboxError> {
        let mut slot = self.state.active.lock().await;
        let item = active(&mut slot, id)?;
        item.cancelled.store(true, Ordering::Release);
        *slot = None;
        Ok(())
    }
    async fn shutdown(&self) -> Result<bool, SandboxError> {
        let mut slot = self.state.active.lock().await;
        let removed = if let Some(item) = slot.take() {
            item.cancelled.store(true, Ordering::Release);
            true
        } else {
            false
        };
        *self.state.selected.lock().await = None;
        Ok(removed)
    }
    pub(crate) async fn authorize(
        &self,
        app: &tauri::AppHandle,
        id: &str,
        operation: changes::Operation<'_>,
    ) -> Result<(), SandboxError> {
        let root = {
            let mut slot = self.state.active.lock().await;
            let item = active(&mut slot, id)?;
            if let changes::Operation::Write(path) | changes::Operation::Delete(path) = &operation {
                scoped_path(Path::new(&item.info.workspace_path), path, true)?;
            }
            item.info.workspace_path.clone()
        };
        changes::approve(app, self.access, &root, operation).await
    }

    #[cfg(test)]
    pub async fn exec(&self, id: &str, command: String) -> Result<ExecResult, SandboxError> {
        self.exec_with_timeout(id, &command, 20, self.access.write)
            .await
    }
    pub(crate) async fn exec_approved(
        &self,
        app: &tauri::AppHandle,
        id: &str,
        command: &str,
        test: bool,
        on_authorization: impl FnOnce(bool),
    ) -> Result<ExecResult, SandboxError> {
        if command.trim().is_empty() || command.len() > 16_384 || command.contains('\0') {
            return Err(SandboxError::new(
                ErrorCode::InvalidCommand,
                "请输入不超过 16 KiB 的有效命令。",
            ));
        }
        let authorization = self
            .authorize(app, id, changes::Operation::Command(command))
            .await;
        on_authorization(authorization.is_ok());
        authorization?;
        self.exec_with_timeout(id, command, if test { 90 } else { 20 }, false)
            .await
    }
    async fn exec_with_timeout(
        &self,
        id: &str,
        command: &str,
        seconds: u64,
        write: bool,
    ) -> Result<ExecResult, SandboxError> {
        if !self.access.commands {
            return Err(SandboxError::new(
                ErrorCode::AccessDenied,
                "本轮授权未允许执行命令。",
            ));
        }
        if command.trim().is_empty() || command.len() > 16_384 || command.contains('\0') {
            return Err(SandboxError::new(
                ErrorCode::InvalidCommand,
                "请输入不超过 16 KiB 的有效命令。",
            ));
        }
        let (workspace_path, session_cancelled) = {
            let mut slot = self.state.active.lock().await;
            let item = active(&mut slot, id)?;
            (item.info.workspace_path.clone(), item.cancelled.clone())
        };
        let command = command.to_string();
        let cancelled = Arc::new(AtomicBool::new(false));
        struct CancelOnDrop(Arc<AtomicBool>);
        impl Drop for CancelOnDrop {
            fn drop(&mut self) {
                self.0.store(true, Ordering::Release);
            }
        }
        let _cancel_guard = CancelOnDrop(cancelled.clone());
        #[cfg(windows)]
        return tauri::async_runtime::spawn_blocking(move || {
            windows::execute(
                &workspace_path,
                &command,
                write,
                seconds,
                session_cancelled,
                cancelled,
            )
        })
        .await
        .map_err(|e| SandboxError::new(ErrorCode::Execution, e.to_string()))?;
        #[cfg(not(windows))]
        Err(SandboxError::new(
            ErrorCode::UnsupportedEngine,
            "原生沙箱仅支持 Windows。",
        ))
    }
    pub async fn read_file(&self, id: &str, requested: &str) -> Result<ExecResult, SandboxError> {
        let mut slot = self.state.active.lock().await;
        let item = active(&mut slot, id)?;
        let path = scoped_path(Path::new(&item.info.workspace_path), requested, false)?;
        let canonical = path.canonicalize().map_err(io_error)?;
        let result = read_text(&path)?;
        if !result.truncated {
            item.observed_files
                .insert(canonical, Sha256::digest(result.stdout.as_bytes()).into());
        }
        Ok(result)
    }
    fn require_write(&self) -> Result<(), SandboxError> {
        if self.access.write {
            Ok(())
        } else {
            Err(SandboxError::new(
                ErrorCode::AccessDenied,
                "本轮工作区为只读。",
            ))
        }
    }
    #[cfg(test)]
    pub async fn write_file(
        &self,
        id: &str,
        requested: &str,
        text: &str,
    ) -> Result<(), SandboxError> {
        self.edit_text(id, requested, TextEdit::Overwrite(text), None)
            .await
    }
    #[cfg(test)]
    async fn create_file(&self, id: &str, requested: &str, text: &str) -> Result<(), SandboxError> {
        self.edit_text(id, requested, TextEdit::Create(text), None)
            .await
    }

    pub(crate) async fn edit_approved(
        &self,
        app: &tauri::AppHandle,
        journal: &changes::Journal,
        id: &str,
        requested: &str,
        edit: TextEdit<'_>,
    ) -> Result<(), SandboxError> {
        let operation = if matches!(edit, TextEdit::Delete) {
            changes::Operation::Delete(requested)
        } else {
            changes::Operation::Write(requested)
        };
        self.authorize(app, id, operation).await?;
        self.edit_text(id, requested, edit, Some(journal)).await
    }
    async fn edit_text(
        &self,
        id: &str,
        requested: &str,
        edit: TextEdit<'_>,
        journal: Option<&changes::Journal>,
    ) -> Result<(), SandboxError> {
        self.require_write()?;
        let mut slot = self.state.active.lock().await;
        let item = active(&mut slot, id)?;
        let root = Path::new(&item.info.workspace_path);
        // The same lock covers the Shell process and its ACL cleanup. No await while holding it.
        #[cfg(windows)]
        let _workspace_lock = windows::WorkspaceLock::try_acquire(root)?;
        if workspace_path(root.to_path_buf())? != item.info.workspace_path {
            return Err(path_error());
        }
        let create_only = matches!(edit, TextEdit::Create(_));
        let path = scoped_path(
            root,
            requested,
            !matches!(edit, TextEdit::Replace { .. } | TextEdit::Delete),
        )?;
        if path == root {
            return Err(path_error());
        }
        if create_only && path.exists() {
            return Err(SandboxError::new(
                ErrorCode::FileConflict,
                "同名文件已存在，请先读取现有文件。",
            ));
        }
        let relative = requested.strip_prefix("/workspace/").unwrap_or(requested);
        if matches!(edit, TextEdit::Delete) {
            let journal = journal.ok_or_else(path_error)?;
            return journal.edit(
                &item.info.workspace_path,
                relative,
                &path,
                None,
                None,
                || std::fs::remove_file(&path).map_err(io_error),
            );
        }
        let mut observed_path = None;
        let mut source_text = None;
        let edited;
        let text = match edit {
            TextEdit::Create(text) | TextEdit::Overwrite(text) => text,
            TextEdit::Delete => return Err(path_error()),
            TextEdit::Replace {
                search,
                replacement,
            } => {
                let source = read_text(&path)?;
                if source.truncated
                    || source.stdout.contains(['\0', '\u{fffd}'])
                    || search.is_empty()
                {
                    return Err(SandboxError::new(
                        ErrorCode::InvalidCommand,
                        "请输入有效原文，且文件必须是不超过 64 KiB 的 UTF-8 文本。",
                    ));
                }
                let canonical = path.canonicalize().map_err(io_error)?;
                let current: [u8; 32] = Sha256::digest(source.stdout.as_bytes()).into();
                if item
                    .observed_files
                    .get(&canonical)
                    .is_some_and(|observed| *observed != current)
                {
                    return Err(SandboxError::new(
                        ErrorCode::FileConflict,
                        "文件自本会话读取后已变化，请重新读取后再修改。",
                    ));
                }
                if source.stdout.match_indices(search).take(2).count() != 1 {
                    return Err(SandboxError::new(
                        ErrorCode::FileConflict,
                        "原文在当前文件中未能唯一匹配，请重新读取后再修改。",
                    ));
                }
                observed_path = Some(canonical);
                edited = source.stdout.replacen(search, replacement, 1);
                source_text = Some(source.stdout);
                &edited
            }
        };
        if text.len() > OUTPUT_LIMIT || text.contains('\0') {
            return Err(SandboxError::new(
                ErrorCode::InvalidCommand,
                "单次写入最多 64 KiB 的纯文本。",
            ));
        }
        let tmp = path.with_file_name(format!(".tian-write-{}", uuid::Uuid::new_v4().simple()));
        let publish = || {
            let mut file = std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&tmp)
                .map_err(io_error)?;
            file.write_all(text.as_bytes()).map_err(io_error)?;
            file.sync_all().map_err(io_error)?;
            drop(file);
            if create_only {
                std::fs::hard_link(&tmp, &path).map_err(|error| {
                    if error.kind() == std::io::ErrorKind::AlreadyExists {
                        SandboxError::new(
                            ErrorCode::FileConflict,
                            "同名文件已存在，请先读取现有文件。",
                        )
                    } else {
                        io_error(error)
                    }
                })?;
            } else {
                replace_file_atomic(&tmp, &path)?;
            }
            Ok(())
        };
        let result = if let Some(journal) = journal {
            journal.edit(
                &item.info.workspace_path,
                relative,
                &path,
                Some(text),
                source_text.as_deref(),
                publish,
            )
        } else {
            publish()
        };
        let _ = std::fs::remove_file(&tmp);
        if result.is_ok() {
            if let Some(canonical) = observed_path {
                item.observed_files
                    .insert(canonical, Sha256::digest(text.as_bytes()).into());
            }
        }
        result
    }
    #[cfg(test)]
    async fn replace_file(
        &self,
        id: &str,
        requested: &str,
        search: &str,
        replacement: &str,
    ) -> Result<(), SandboxError> {
        self.edit_text(
            id,
            requested,
            TextEdit::Replace {
                search,
                replacement,
            },
            None,
        )
        .await
    }
    pub async fn list(&self, id: &str, requested: &str) -> Result<Vec<FileEntry>, SandboxError> {
        let mut slot = self.state.active.lock().await;
        let item = active(&mut slot, id)?;
        let root = Path::new(&item.info.workspace_path);
        let directory = scoped_path(root, requested, false)?;
        let mut entries = Vec::new();
        for entry in std::fs::read_dir(&directory).map_err(io_error)? {
            let entry = entry.map_err(io_error)?;
            let name = entry.file_name().to_string_lossy().into_owned();
            if protected_component(&name) {
                continue;
            }
            let metadata = std::fs::symlink_metadata(entry.path()).map_err(io_error)?;
            let kind = if is_link(&metadata) {
                EntryKind::Symlink
            } else if metadata.is_dir() {
                EntryKind::Directory
            } else if metadata.is_file() {
                EntryKind::File
            } else {
                EntryKind::Other
            };
            let path = entry
                .path()
                .strip_prefix(root)
                .map_err(|_| path_error())?
                .to_string_lossy()
                .replace('\\', "/");
            entries.push(FileEntry { name, path, kind });
            if entries.len() >= LIST_LIMIT {
                break;
            }
        }
        entries.sort_by(|a, b| {
            (!matches!(a.kind, EntryKind::Directory), &a.name)
                .cmp(&(!matches!(b.kind, EntryKind::Directory), &b.name))
        });
        Ok(entries)
    }
}

fn read_text(path: &Path) -> Result<ExecResult, SandboxError> {
    let mut bytes = Vec::new();
    std::fs::File::open(path)
        .map_err(io_error)?
        .take(OUTPUT_LIMIT as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(io_error)?;
    let truncated = bytes.len() > OUTPUT_LIMIT;
    bytes.truncate(OUTPUT_LIMIT);
    Ok(ExecResult {
        stdout: String::from_utf8_lossy(&bytes).into_owned(),
        stderr: String::new(),
        exit_code: 0,
        truncated,
    })
}
fn active<'a>(
    slot: &'a mut Option<ActiveSandbox>,
    id: &str,
) -> Result<&'a mut ActiveSandbox, SandboxError> {
    slot.as_mut()
        .filter(|s| s.info.id == id && !s.cancelled.load(Ordering::Acquire))
        .ok_or_else(|| {
            SandboxError::new(
                ErrorCode::InvalidSandbox,
                "指定的原生沙箱不属于当前会话或已停止。",
            )
        })
}
pub(crate) fn workspace_path(path: PathBuf) -> Result<String, SandboxError> {
    let path = path.canonicalize().map_err(io_error)?;
    if !path.is_dir()
        || path.parent().is_none()
        || path
            .components()
            .any(|part| part.as_os_str().eq_ignore_ascii_case(".tian-changes"))
    {
        return Err(SandboxError::invalid_workspace(
            "请选择本地子目录作为工作区。",
        ));
    }
    let text = path.to_str().ok_or_else(path_error)?;
    #[cfg(windows)]
    let text = text.strip_prefix(r"\\?\").unwrap_or(text);
    if text.starts_with("UNC\\") || text.starts_with('\\') {
        return Err(path_error());
    }
    Ok(text.into())
}
fn protected_component(name: &str) -> bool {
    let name = name.to_ascii_lowercase();
    matches!(
        name.as_str(),
        ".git" | ".codex" | ".aws" | ".ssh" | ".agents" | ".env"
    ) || name.starts_with(".env.")
        || name.starts_with(".tian-")
}
fn is_link(metadata: &std::fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        metadata.file_attributes() & 0x400 != 0
    }
    #[cfg(not(windows))]
    {
        metadata.file_type().is_symlink()
    }
}
fn scoped_path(root: &Path, requested: &str, allow_new: bool) -> Result<PathBuf, SandboxError> {
    // Legacy /workspace is accepted as a virtual prefix only; never passed to a native process.
    let relative = requested
        .strip_prefix("/workspace/")
        .unwrap_or(if requested == "/workspace" {
            ""
        } else {
            requested
        });
    if relative.starts_with('/') || relative.contains(['\\', ':', '\0']) {
        return Err(path_error());
    }
    let mut result = root.to_path_buf();
    if relative.is_empty() {
        return Ok(result);
    }
    let parts: Vec<_> = relative.split('/').collect();
    for (index, part) in parts.iter().enumerate() {
        let base = part
            .split('.')
            .next()
            .unwrap_or_default()
            .to_ascii_uppercase();
        if part.is_empty()
            || *part == "."
            || *part == ".."
            || part.ends_with([' ', '.'])
            || part.chars().any(char::is_control)
            || part.contains(['<', '>', '"', '|', '?', '*'])
            || protected_component(part)
            || matches!(
                base.as_str(),
                "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$"
            )
            || (base.len() == 4
                && (base.starts_with("COM") || base.starts_with("LPT"))
                && base.as_bytes()[3].is_ascii_digit())
        {
            return Err(path_error());
        }
        result.push(part);
        match std::fs::symlink_metadata(&result) {
            Ok(meta) if is_link(&meta) => return Err(path_error()),
            Ok(meta) if index + 1 < parts.len() && !meta.is_dir() => return Err(path_error()),
            Ok(_) => (),
            Err(e)
                if allow_new
                    && index + 1 == parts.len()
                    && e.kind() == std::io::ErrorKind::NotFound =>
            {
                ()
            }
            Err(_) => return Err(path_error()),
        }
    }
    Ok(result)
}
fn replace_file_atomic(source: &Path, target: &Path) -> Result<(), SandboxError> {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Storage::FileSystem::{
            MOVEFILE_REPLACE_EXISTING, MOVEFILE_WRITE_THROUGH, MoveFileExW,
        };
        let source: Vec<u16> = source.as_os_str().encode_wide().chain(Some(0)).collect();
        let target: Vec<u16> = target.as_os_str().encode_wide().chain(Some(0)).collect();
        if unsafe {
            MoveFileExW(
                source.as_ptr(),
                target.as_ptr(),
                MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH,
            )
        } == 0
        {
            return Err(io_error(std::io::Error::last_os_error()));
        }
        Ok(())
    }
    #[cfg(not(windows))]
    {
        std::fs::rename(source, target).map_err(io_error)
    }
}
impl FileEntry {
    pub fn display(&self) -> String {
        match self.kind {
            EntryKind::Directory => format!("{}/", self.name),
            EntryKind::Symlink => format!("{}（链接）", self.name),
            _ => self.name.clone(),
        }
    }
}
#[cfg(test)]
mod tests;
