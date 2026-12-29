use super::{
    ErrorCode, OUTPUT_LIMIT, SandboxError, io_error, is_link, path_error, replace_file_atomic,
    scoped_path, workspace_path,
};
use serde::{Deserialize, Serialize};
use std::{
    fs,
    io::{Read, Write},
    path::{Path, PathBuf},
    time::{Duration, Instant},
};
use tauri::AppHandle;
use tauri_plugin_dialog::{DialogExt, MessageDialogButtons};

const MAX_FILES: usize = 32;

pub(crate) enum Operation<'a> {
    Write(&'a str),
    Delete(&'a str),
    Command(&'a str),
    Revert(&'a str),
}

/// All interactive execution paths use this decision before mutating or starting a process.
pub(crate) async fn approve(
    app: &AppHandle,
    access: super::WorkspaceAccess,
    root: &str,
    operation: Operation<'_>,
) -> Result<(), SandboxError> {
    let (allowed, detail) = match operation {
        Operation::Delete(path) => (access.write, format!("允许删除文件 {path}？")),
        Operation::Write(path) => (access.write, format!("允许修改文件 {path}？")),
        Operation::Command(command) => (
            access.commands,
            format!("允许执行以下命令？工作区以只读权限提供。\n\n{command}"),
        ),
        Operation::Revert(files) => (
            access.write,
            format!("撤销本次任务对以下文件的更改？\n\n{files}"),
        ),
    };
    if allowed {
        let started = Instant::now();
        let message = format!(
            "{detail}\n\n工作区：{root}\n\n请在 40 秒内确认。授权仅供本次操作使用，开始执行后即失效。"
        );
        let app = app.clone();
        let approved = tauri::async_runtime::spawn_blocking(move || {
            app.dialog()
                .message(message)
                .title("工作区操作授权")
                .buttons(MessageDialogButtons::OkCancelCustom(
                    "允许本次操作".into(),
                    "拒绝".into(),
                ))
                .blocking_show()
        })
        .await;
        if started.elapsed() > Duration::from_secs(40) {
            return Err(SandboxError::new(
                ErrorCode::AccessDenied,
                "本次操作授权已超时。",
            ));
        }
        if matches!(approved, Ok(true)) {
            return Ok(());
        }
    }
    Err(SandboxError::new(
        ErrorCode::AccessDenied,
        "工作区操作未获授权。",
    ))
}

pub(crate) struct Journal {
    path: PathBuf,
    id: uuid::Uuid,
}

#[derive(Default, Deserialize, Serialize)]
struct Log {
    root: String,
    files: Vec<Change>,
    undone: bool,
}

#[derive(Deserialize, Serialize)]
struct Change {
    path: String,
    before: Option<String>,
    after: Option<String>,
}

impl Journal {
    pub(crate) fn new(data: &Path, scope: &str, id: &str) -> Result<Self, SandboxError> {
        let id = uuid::Uuid::parse_str(id).map_err(|_| path_error())?;
        if scope.is_empty() || !scope.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            return Err(path_error());
        }
        let mut directory = data.canonicalize().map_err(io_error)?;
        for name in [".tian-changes", scope] {
            directory.push(name);
            match fs::create_dir(&directory) {
                Ok(()) => {}
                Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {}
                Err(error) => return Err(io_error(error)),
            }
            let metadata = fs::symlink_metadata(&directory).map_err(io_error)?;
            if is_link(&metadata) || !metadata.is_dir() {
                return Err(path_error());
            }
        }
        Ok(Self {
            path: directory.join(format!("{id}.json")),
            id,
        })
    }

    fn load(&self) -> Result<Log, SandboxError> {
        match fs::symlink_metadata(&self.path) {
            Ok(meta) if !is_link(&meta) && meta.is_file() => {
                let bytes = fs::read(&self.path).map_err(io_error)?;
                serde_json::from_slice(&bytes).map_err(|error| io_error(error.into()))
            }
            Ok(_) => Err(path_error()),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(Log::default()),
            Err(error) => Err(io_error(error)),
        }
    }

    fn save(&self, log: &Log) -> Result<(), SandboxError> {
        let bytes = serde_json::to_vec(log).map_err(|error| io_error(error.into()))?;
        atomic_write(&self.path, &bytes, false)
    }

    // Called under the same workspace lock as the write. Persist before publishing the edit.
    pub(super) fn edit(
        &self,
        root: &str,
        relative: &str,
        path: &Path,
        after: Option<&str>,
        expected: Option<&str>,
        publish: impl FnOnce() -> Result<(), SandboxError>,
    ) -> Result<(), SandboxError> {
        let before = snapshot(path)?;
        let mut log = self.load()?;
        if log.undone || (!log.root.is_empty() && log.root != root) {
            return Err(path_error());
        }
        if expected.is_some() && before.as_deref() != expected {
            return Err(conflict(relative));
        }
        if before.as_deref() == after {
            return Ok(());
        }
        log.root = root.into();
        let index = log.files.iter().position(|change| {
            #[cfg(windows)]
            return change.path.to_lowercase() == relative.to_lowercase();
            #[cfg(not(windows))]
            return change.path == relative;
        });
        let previous = if let Some(index) = index {
            let entry = &mut log.files[index];
            if before != entry.after {
                return Err(conflict(relative));
            }
            Some(std::mem::replace(
                &mut entry.after,
                after.map(str::to_owned),
            ))
        } else {
            if log.files.len() >= MAX_FILES {
                return Err(SandboxError::new(
                    ErrorCode::InvalidCommand,
                    "单次任务最多修改 32 个文件。",
                ));
            }
            log.files.push(Change {
                path: relative.into(),
                before: before.clone(),
                after: after.map(str::to_owned),
            });
            None
        };
        self.save(&log)?;
        let result = snapshot(path).and_then(|current| {
            if current != before {
                return Err(conflict(relative));
            }
            publish()
        });
        if let Err(error) = result {
            if let (Some(index), Some(previous)) = (index, previous) {
                log.files[index].after = previous;
            } else {
                log.files.pop();
            }
            self.save(&log)?;
            return Err(error);
        }
        Ok(())
    }

    pub(crate) fn review(&self) -> Result<serde_json::Value, SandboxError> {
        let log = self.load()?;
        let files: Vec<_> = log.files.iter().filter(|change| change.before != change.after)
            .map(|change| serde_json::json!({
                "path": change.path, "kind": if change.before.is_none() { "added" } else if change.after.is_none() { "deleted" } else { "modified" },
                "diff": diff(change)
            })).collect();
        Ok(serde_json::json!({ "id": self.id.to_string(), "files": files, "undone": log.undone }))
    }

    pub(crate) async fn approve_undo(&self, app: &AppHandle) -> Result<(), SandboxError> {
        let log = self.load()?;
        if log.undone || log.files.is_empty() {
            return Ok(());
        }
        let paths = log
            .files
            .iter()
            .map(|change| change.path.as_str())
            .collect::<Vec<_>>()
            .join("\n");
        approve(
            app,
            super::WorkspaceAccess::default(),
            &log.root,
            Operation::Revert(&paths),
        )
        .await
    }

    pub(crate) fn undo(&self) -> Result<(), SandboxError> {
        let mut log = self.load()?;
        if log.undone || log.files.is_empty() {
            return Ok(());
        }
        let root = Path::new(&log.root);
        if workspace_path(root.to_path_buf())? != log.root {
            return Err(path_error());
        }
        #[cfg(windows)]
        let _lock = super::windows::WorkspaceLock::try_acquire(root)?;
        if workspace_path(root.to_path_buf())? != log.root {
            return Err(path_error());
        }

        // Preflight every file before touching any of them.
        let mut pending = Vec::new();
        for change in &log.files {
            let path = scoped_path(root, &change.path, true)?;
            let current = snapshot(&path)?;
            if current == change.before {
                continue;
            }
            if current != change.after {
                return Err(conflict(&change.path));
            }
            pending.push(change);
        }
        for change in pending {
            let path = scoped_path(root, &change.path, true)?;
            if snapshot(&path)? != change.after {
                return Err(conflict(&change.path));
            }
            match &change.before {
                Some(text) => atomic_write(&path, text.as_bytes(), change.after.is_none())?,
                None => fs::remove_file(&path).map_err(io_error)?,
            }
        }
        log.undone = true;
        self.save(&log)
    }
}

fn snapshot(path: &Path) -> Result<Option<String>, SandboxError> {
    match fs::symlink_metadata(path) {
        Ok(meta) if meta.is_file() && !is_link(&meta) => {
            let mut bytes = Vec::new();
            fs::File::open(path)
                .map_err(io_error)?
                .take(OUTPUT_LIMIT as u64 + 1)
                .read_to_end(&mut bytes)
                .map_err(io_error)?;
            if bytes.len() <= OUTPUT_LIMIT && !bytes.contains(&0) {
                if let Ok(text) = String::from_utf8(bytes) {
                    return Ok(Some(text));
                }
            }
            Err(SandboxError::new(
                ErrorCode::InvalidCommand,
                "只能修改不超过 64 KiB 的 UTF-8 文本文件。",
            ))
        }
        Ok(_) => Err(path_error()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(io_error(error)),
    }
}

fn conflict(path: &str) -> SandboxError {
    SandboxError::new(
        ErrorCode::FileConflict,
        format!("文件已有额外改动，已保留当前内容：{path}"),
    )
}

fn atomic_write(target: &Path, bytes: &[u8], create: bool) -> Result<(), SandboxError> {
    let temp = target.with_file_name(format!(".tian-write-{}", uuid::Uuid::new_v4().simple()));
    let result = (|| {
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&temp)
            .map_err(io_error)?;
        file.write_all(bytes).map_err(io_error)?;
        file.sync_all().map_err(io_error)?;
        drop(file);
        if create {
            fs::hard_link(&temp, target).map_err(io_error)
        } else {
            replace_file_atomic(&temp, target)
        }
    })();
    let _ = fs::remove_file(&temp);
    result
}

fn diff(change: &Change) -> String {
    use std::fmt::Write as _;
    let old: Vec<_> = change
        .before
        .as_deref()
        .unwrap_or_default()
        .split_inclusive('\n')
        .collect();
    let new: Vec<_> = change
        .after
        .as_deref()
        .unwrap_or_default()
        .split_inclusive('\n')
        .collect();
    let prefix = old.iter().zip(&new).take_while(|(a, b)| a == b).count();
    let suffix = old[prefix..]
        .iter()
        .rev()
        .zip(new[prefix..].iter().rev())
        .take_while(|(a, b)| a == b)
        .count();
    let mut result = format!(
        "--- {}\n+++ {}\n",
        if change.before.is_some() {
            format!("a/{}", change.path)
        } else {
            "/dev/null".into()
        },
        if change.after.is_some() {
            format!("b/{}", change.path)
        } else {
            "/dev/null".into()
        }
    );
    let a = &old[prefix..old.len() - suffix];
    let b = &new[prefix..new.len() - suffix];
    if a.is_empty() && b.is_empty() {
        return result;
    }
    let _ = writeln!(
        result,
        "@@ -{},{} +{},{} @@",
        prefix + usize::from(!a.is_empty()),
        a.len(),
        prefix + usize::from(!b.is_empty()),
        b.len()
    );
    for (marker, lines) in [('-', a), ('+', b)] {
        for line in lines {
            result.push(marker);
            result.push_str(line);
            if !line.ends_with('\n') {
                result.push_str("\n\\ No newline at end of file\n");
            }
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Temp(PathBuf);
    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn undo_preserves_preexisting_edits_and_refuses_conflicts() -> Result<(), SandboxError> {
        let directory =
            Temp(std::env::temp_dir().join(format!("tian-journal-{}", uuid::Uuid::new_v4())));
        fs::create_dir(&directory.0).map_err(io_error)?;
        let root = workspace_path(directory.0.clone())?;
        let journal = Journal::new(&directory.0, "123abc", &uuid::Uuid::new_v4().to_string())?;
        let modified = directory.0.join("modified.txt");
        let created = directory.0.join("created.txt");
        let deleted = directory.0.join("deleted.txt");
        fs::write(directory.0.join("untouched.txt"), "other local work").map_err(io_error)?;
        assert_eq!(journal.review()?["files"], serde_json::json!([]));
        fs::write(&modified, "user edit\r\n").map_err(io_error)?;
        fs::write(&deleted, "untracked").map_err(io_error)?;
        journal.edit(
            &root,
            "modified.txt",
            &modified,
            Some("agent\n"),
            Some("user edit\r\n"),
            || fs::write(&modified, "agent\n").map_err(io_error),
        )?;
        journal.edit(&root, "created.txt", &created, Some("new"), None, || {
            fs::write(&created, "new").map_err(io_error)
        })?;
        journal.edit(
            &root,
            "deleted.txt",
            &deleted,
            None,
            Some("untracked"),
            || fs::remove_file(&deleted).map_err(io_error),
        )?;
        let review = journal.review()?;
        assert_eq!(review["files"].as_array().map(Vec::len), Some(3));
        assert!(
            review["files"][0]["diff"]
                .as_str()
                .is_some_and(|diff| diff.contains("+agent"))
        );
        assert_eq!(review["files"][1]["kind"], "added");
        assert!(
            review["files"][1]["diff"]
                .as_str()
                .is_some_and(|diff| diff.contains("+new"))
        );
        assert_eq!(review["files"][2]["kind"], "deleted");

        fs::write(&created, "subsequent edit").map_err(io_error)?;
        assert_eq!(
            journal.undo().err().map(|error| error.code()),
            Some("file_conflict")
        );
        assert_eq!(snapshot(&modified)?.as_deref(), Some("agent\n"));
        assert!(!deleted.exists());

        fs::write(&created, "new").map_err(io_error)?;
        journal.undo()?;
        assert_eq!(snapshot(&modified)?.as_deref(), Some("user edit\r\n"));
        assert!(!created.exists());
        assert_eq!(snapshot(&deleted)?.as_deref(), Some("untracked"));
        assert_eq!(journal.review()?["undone"], true);
        journal.undo()?;
        Ok(())
    }
}
