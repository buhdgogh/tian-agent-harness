use super::*;
use std::{
    fs,
    time::{SystemTime, UNIX_EPOCH},
};

struct Fixture(PathBuf);
impl Fixture {
    fn new() -> Self {
        let root = std::env::temp_dir().join(format!(
            "tian-native-test-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir(&root).unwrap();
        Self(root)
    }
    fn workspace(&self) -> PathBuf {
        let p = self.0.join("project");
        fs::create_dir(&p).unwrap();
        p
    }
}
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[test]
fn default_workspaces_use_runtime_and_preserve_existing_directories() -> Result<(), SandboxError> {
    let fixture = Fixture::new();
    let directory = DefaultDirectory {
        app_data: fixture.0.clone(),
        account: "account".into(),
        chat: "new-chat".into(),
    };
    let expected = fixture.0.join("runtime/agent-files/account/new-chat");
    assert_eq!(directory.prepare()?, workspace_path(expected)?);

    let legacy = fixture.0.join("agent-files/account/old-chat");
    fs::create_dir_all(&legacy).map_err(io_error)?;
    fs::write(legacy.join("notes.txt"), "previous work").map_err(io_error)?;
    let previous = DefaultDirectory {
        chat: "old-chat".into(),
        ..directory
    };
    assert_eq!(previous.prepare()?, workspace_path(legacy.clone())?);
    assert!(legacy.join("notes.txt").is_file());
    assert!(
        !fixture
            .0
            .join("runtime/agent-files/account/old-chat")
            .exists()
    );
    Ok(())
}

#[test]
fn paths_reject_windows_aliases_and_sensitive_metadata() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    for input in [
        "../outside",
        "a/../../x",
        ".git/config",
        ".GIT/config",
        ".codex/a",
        ".env",
        ".env.local",
        "a.txt:secret",
        "C:/outside",
        "//server/share",
        "a\\b",
        "CON",
        "nul.txt",
        "a.",
        "a ",
        "LPT1.txt",
        "x/../y",
        "x//y",
    ] {
        assert!(scoped_path(&root, input, true).is_err(), "accepted {input}");
    }
    assert_eq!(
        scoped_path(&root, "new.txt", true).unwrap(),
        root.join("new.txt")
    );
    assert_eq!(scoped_path(&root, "", false).unwrap(), root);
}

#[test]
fn file_edits_preserve_existing_content_and_readonly_authorization() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    fs::write(root.join("a.txt"), "original\nkeep\n").unwrap();
    tauri::async_runtime::block_on(async {
        let workspace = Workspace::default();
        let path = workspace_path(root.clone()).unwrap();
        // Seed an authorized live session to test the broker without launching a process.
        *workspace.state.active.lock().await = Some(ActiveSandbox {
            info: SandboxInfo {
                id: "test".into(),
                workspace_path: path.clone(),
                default_workspace: false,
                engine: "windows-appcontainer",
                status: "ready",
            },
            cancelled: Arc::new(AtomicBool::new(false)),
            observed_files: HashMap::new(),
        });
        assert!(
            workspace
                .create_file("test", "a.txt", "overwrite")
                .await
                .is_err()
        );
        assert!(
            workspace
                .replace_file("test", "a.txt", "missing", "bad")
                .await
                .is_err()
        );
        assert_eq!(
            fs::read_to_string(root.join("a.txt")).unwrap(),
            "original\nkeep\n"
        );
        workspace
            .replace_file("test", "a.txt", "original", "changed")
            .await
            .unwrap();
        assert_eq!(
            fs::read_to_string(root.join("a.txt")).unwrap(),
            "changed\nkeep\n"
        );
        assert!(workspace.write_file("test", ".git", "bad").await.is_err());
        let readonly = workspace.restricted_to(WorkspaceAccess {
            write: false,
            commands: false,
        });
        assert!(readonly.owns_binding("test").await);
        assert!(readonly.read_file("test", "a.txt").await.is_ok());
        let write_only = workspace.restricted_to(WorkspaceAccess {
            write: true,
            commands: false,
        });
        assert!(
            write_only
                .write_file("test", "new.txt", "allowed")
                .await
                .is_ok()
        );
        assert!(
            write_only
                .exec("test", "echo blocked".into())
                .await
                .is_err()
        );
        let restricted = readonly.restricted_to(WorkspaceAccess::default());
        assert!(restricted.write_file("test", "x.txt", "bad").await.is_err());
        assert!(readonly.write_file("test", "x.txt", "bad").await.is_err());
        assert!(readonly.exec("test", "echo bad".into()).await.is_err());
    });
}

#[cfg(windows)]
#[test]
fn overlapping_workspaces_share_shell_lock_and_reject_stale_edits() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    let nested = root.join("nested");
    fs::create_dir(&nested).unwrap();
    let file = nested.join("source.txt");
    fs::write(&file, "setting=old\nkeep\n").unwrap();

    let (first, first_id, second, second_id) = tauri::async_runtime::block_on(async {
        let first = Workspace::default();
        let second = Workspace::default();
        first
            .bind_directory(workspace_path(root).unwrap())
            .await
            .unwrap();
        second
            .bind_directory(workspace_path(nested.clone()).unwrap())
            .await
            .unwrap();
        let first_id = first.prepare_for_agent().await.unwrap().id;
        let second_id = second.prepare_for_agent().await.unwrap().id;
        second.read_file(&second_id, "source.txt").await.unwrap();
        (first, first_id, second, second_id)
    });

    let shell_lock =
        windows::WorkspaceLock::try_acquire(Path::new(&workspace_path(nested.clone()).unwrap()))
            .unwrap();
    std::thread::scope(|scope| {
        scope
            .spawn(|| {
                tauri::async_runtime::block_on(async {
                    for error in [
                        first
                            .write_file(&first_id, "nested/source.txt", "overwrite")
                            .await
                            .unwrap_err(),
                        second
                            .create_file(&second_id, "new.txt", "new")
                            .await
                            .unwrap_err(),
                        second
                            .replace_file(&second_id, "source.txt", "setting", "changed")
                            .await
                            .unwrap_err(),
                    ] {
                        assert_eq!(error.code(), "workspace_busy");
                    }
                })
            })
            .join()
            .unwrap();
    });
    assert!(!nested.join("new.txt").exists());
    assert_eq!(fs::read_to_string(&file).unwrap(), "setting=old\nkeep\n");
    drop(shell_lock);

    tauri::async_runtime::block_on(async {
        first
            .replace_file(&first_id, "nested/source.txt", "old", "new")
            .await
            .unwrap();
        // The requested fragment still matches, so this only fails if the earlier read was checked.
        let stale = second
            .replace_file(&second_id, "source.txt", "setting", "updated")
            .await
            .unwrap_err();
        assert_eq!(stale.code(), "file_conflict");
        assert_eq!(fs::read_to_string(&file).unwrap(), "setting=new\nkeep\n");
        second.read_file(&second_id, "source.txt").await.unwrap();
        second
            .replace_file(&second_id, "source.txt", "setting", "updated")
            .await
            .unwrap();
        assert_eq!(fs::read_to_string(&file).unwrap(), "updated=new\nkeep\n");
    });
}

#[cfg(windows)]
#[test]
fn appcontainer_shares_workspace_and_cannot_read_host_file() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    fs::write(root.join("source.txt"), "untouched").unwrap();
    let secret = fixture.0.join("host-secret.txt");
    fs::write(&secret, "HOST_SECRET_SHOULD_NOT_LEAK").unwrap();
    let session = Arc::new(AtomicBool::new(false));
    let cancel = Arc::new(AtomicBool::new(false));
    let result = windows::execute(
        root.to_str().unwrap(),
        "echo native-ok & echo changed>source.txt",
        true,
        5,
        session.clone(),
        cancel.clone(),
    )
    .unwrap();
    assert_eq!(result.exit_code, 0, "{}", result.stderr);
    assert!(result.stdout.contains("native-ok"));
    assert_eq!(
        fs::read_to_string(root.join("source.txt")).unwrap(),
        "changed\r\n"
    );
    let result = windows::execute(
        root.to_str().unwrap(),
        &format!("type \"{}\"", secret.display()),
        true,
        5,
        session,
        cancel,
    )
    .unwrap();
    assert_ne!(result.exit_code, 0);
    assert!(!result.stdout.contains("HOST_SECRET_SHOULD_NOT_LEAK"));
}

#[cfg(windows)]
#[test]
fn appcontainer_times_out_and_stops_output_flood() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    let started = std::time::Instant::now();
    let result = windows::execute(
        root.to_str().unwrap(),
        "for /l %i in (1,1,2147483647) do @echo flood",
        true,
        1,
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    )
    .unwrap();
    assert_eq!(result.exit_code, 124);
    assert!(result.truncated);
    assert!(started.elapsed() < std::time::Duration::from_secs(10));
}

#[cfg(windows)]
#[test]
fn stopping_native_session_prevents_further_execution() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    tauri::async_runtime::block_on(async {
        let manager = SandboxManager::default();
        let workspace = manager.workspace("chat").await.unwrap();
        let _path = workspace
            .bind_directory(workspace_path(root).unwrap())
            .await
            .unwrap();
        let info = workspace.prepare_for_agent().await.unwrap();
        assert_eq!(info.engine, "windows-appcontainer");
        assert!(workspace.owns_binding(&info.id).await);
        workspace.stop(&info.id).await.unwrap();
        assert!(!workspace.owns_binding(&info.id).await);
        assert!(workspace.exec(&info.id, "echo no".into()).await.is_err());
    });
}

#[cfg(windows)]
#[test]
fn appcontainer_cannot_connect_to_host_loopback() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    listener.set_nonblocking(true).unwrap();
    let address = listener.local_addr().unwrap();
    let result = windows::execute(root.to_str().unwrap(), &format!("curl.exe --version & curl.exe --noproxy * --connect-timeout 1 --max-time 2 http://{address}/"), true, 5,
        Arc::new(AtomicBool::new(false)), Arc::new(AtomicBool::new(false))).unwrap();
    assert!(
        result.stdout.contains("curl "),
        "curl did not run: {}",
        result.stderr
    );
    assert_ne!(
        result.exit_code, 0,
        "unexpected network access: {}",
        result.stdout
    );
    assert_eq!(
        listener.accept().unwrap_err().kind(),
        std::io::ErrorKind::WouldBlock
    );
}

#[cfg(windows)]
#[test]
fn appcontainer_runs_installed_node_runtime_when_available() {
    if !std::env::split_paths(&std::env::var_os("PATH").unwrap_or_default())
        .any(|p| p.join("node.exe").is_file())
    {
        return;
    }
    let fixture = Fixture::new();
    let root = fixture.workspace();
    let result = windows::execute(
        root.to_str().unwrap(),
        "node -e \"console.log('native-node-ok')\"",
        true,
        10,
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    )
    .unwrap();
    assert_eq!(result.exit_code, 0, "{}", result.stderr);
    assert!(
        result.stdout.contains("native-node-ok"),
        "{}",
        result.stdout
    );
}

#[cfg(windows)]
#[test]
fn appcontainer_runs_installed_python_standard_library_when_available() {
    if !std::env::split_paths(&std::env::var_os("PATH").unwrap_or_default()).any(|p| {
        p.join("python.exe").is_file()
            && !p
                .to_string_lossy()
                .to_ascii_lowercase()
                .contains("windowsapps")
    }) {
        return;
    }
    let fixture = Fixture::new();
    let root = fixture.workspace();
    fs::write(
        root.join("hello.py"),
        "import json\nprint(json.dumps({'native': True}))\n",
    )
    .unwrap();
    let result = windows::execute(
        root.to_str().unwrap(),
        "python -B hello.py",
        true,
        10,
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    )
    .unwrap();
    assert_eq!(result.exit_code, 0, "{}", result.stderr);
    assert!(
        result.stdout.contains("\"native\": true"),
        "{}",
        result.stdout
    );
}

#[cfg(windows)]
#[test]
fn commands_use_fresh_profiles_but_share_written_files() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    let run = |command: &str| {
        windows::execute(
            root.to_str().unwrap(),
            command,
            true,
            5,
            Arc::new(AtomicBool::new(false)),
            Arc::new(AtomicBool::new(false)),
        )
        .unwrap()
    };
    let first = run("set TIAN_TRANSIENT=first & (echo first)>shared.txt & echo %TIAN_SANDBOX_ID%");
    assert_eq!(first.exit_code, 0, "{}", first.stderr);
    assert_eq!(
        fs::read_to_string(root.join("shared.txt")).unwrap(),
        "first\r\n"
    );
    assert!(!root.join(".git").exists(), "metadata reservation leaked");
    assert!(!root.join(".codex").exists(), "metadata reservation leaked");
    let second = run(
        "if defined TIAN_TRANSIENT (exit /b 7) else (type shared.txt & echo %TIAN_SANDBOX_ID% & echo second>>shared.txt)",
    );
    assert_eq!(second.exit_code, 0, "{}", second.stderr);
    let identity = |text: &str| {
        text.lines()
            .find(|line| line.starts_with("tian.exec."))
            .unwrap()
            .trim()
            .to_owned()
    };
    assert_ne!(identity(&first.stdout), identity(&second.stdout));
    for name in [identity(&first.stdout), identity(&second.stdout)] {
        assert!(
            !windows::has_profile_ace(&root, &name).unwrap(),
            "workspace ACE leaked"
        );
        assert!(
            !windows::has_profile_ace(&root.join("shared.txt"), &name).unwrap(),
            "new file ACE leaked"
        );
    }
    assert!(second.stdout.contains("first"));
    assert_eq!(
        fs::read_to_string(root.join("shared.txt")).unwrap(),
        "first\r\nsecond\r\n"
    );
}

#[cfg(windows)]
#[test]
fn shared_readonly_commands_cannot_change_workspace() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    fs::write(root.join("existing.txt"), "original").unwrap();
    let result = windows::execute(
        root.to_str().unwrap(),
        "echo changed>existing.txt & echo new>new.txt",
        false,
        5,
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    )
    .unwrap();
    assert_ne!(result.exit_code, 0);
    assert_eq!(
        fs::read_to_string(root.join("existing.txt")).unwrap(),
        "original"
    );
    assert!(!root.join("new.txt").exists());
    assert!(!root.join(".git").exists());
    assert!(!root.join(".codex").exists());
}

#[cfg(windows)]
#[test]
fn shared_commands_cannot_write_or_remove_metadata_or_read_secrets() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    for name in [".git", ".codex"] {
        fs::create_dir(root.join(name)).unwrap();
        fs::write(root.join(name).join("config"), "keep-metadata").unwrap();
    }
    fs::write(root.join(".env"), "SHARED_WORKSPACE_SECRET").unwrap();
    windows::allow_any_package_for_test(&root.join(".env")).unwrap();
    let protected_paths = [
        root.clone(),
        root.join(".git"),
        root.join(".git/config"),
        root.join(".codex/config"),
        root.join(".env"),
    ];
    let original_acl: Vec<_> = protected_paths
        .iter()
        .map(|p| windows::acl_state(p).unwrap())
        .collect();
    let result = windows::execute(
        root.to_str().unwrap(),
        "echo %TIAN_SANDBOX_ID% & echo bad>.git\\config & echo bad>.codex\\config & rmdir /s /q .git & del .env & type .env",
        true,
        5,
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    )
    .unwrap();
    assert!(
        !result.stdout.contains("SHARED_WORKSPACE_SECRET"),
        "stdout={} stderr={}",
        result.stdout,
        result.stderr
    );
    for name in [".git", ".codex"] {
        assert_eq!(
            fs::read_to_string(root.join(name).join("config")).unwrap(),
            "keep-metadata",
            "stdout={} stderr={}",
            result.stdout,
            result.stderr
        );
    }
    assert_eq!(
        fs::read_to_string(root.join(".env")).unwrap(),
        "SHARED_WORKSPACE_SECRET"
    );
    assert!(
        !result.stderr.is_empty(),
        "expected access denial diagnostics"
    );
    let profile = result
        .stdout
        .lines()
        .find(|line| line.starts_with("tian.exec."))
        .unwrap()
        .trim();
    for (path, before) in protected_paths.iter().zip(original_acl) {
        assert!(
            !windows::has_profile_ace(path, profile).unwrap(),
            "metadata ACE leaked"
        );
        assert_eq!(
            windows::acl_state(path).unwrap(),
            before,
            "original ACL changed on {}",
            path.display()
        );
    }
}

#[cfg(windows)]
#[test]
fn cancelled_command_keeps_files_and_releases_workspace_for_next_command() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    let cancel = Arc::new(AtomicBool::new(false));
    let thread_cancel = cancel.clone();
    let thread_root = root.clone();
    let worker = std::thread::spawn(move || {
        windows::execute(
            thread_root.to_str().unwrap(),
            "echo started>started.txt & for /l %i in (1,1,2147483647) do @rem busy",
            true,
            10,
            Arc::new(AtomicBool::new(false)),
            thread_cancel,
        )
    });
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    while !root.join("started.txt").exists() && std::time::Instant::now() < deadline {
        std::thread::sleep(std::time::Duration::from_millis(20));
    }
    let started = root.join("started.txt").exists();
    cancel.store(true, Ordering::Release);
    assert!(worker.join().unwrap().is_err());
    assert!(started, "child never started");
    assert!(root.join("started.txt").exists());
    let next = windows::execute(
        root.to_str().unwrap(),
        "type started.txt & echo next>next.txt",
        true,
        5,
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    )
    .unwrap();
    assert_eq!(next.exit_code, 0, "{}", next.stderr);
    assert!(next.stdout.contains("started"));
    assert!(root.join("next.txt").exists());
    assert!(!root.join(".git").exists());
}

#[cfg(windows)]
#[test]
fn agent_commands_and_file_tools_use_the_same_bound_directory() {
    let fixture = Fixture::new();
    let root = fixture.workspace();
    tauri::async_runtime::block_on(async {
        let workspace = Workspace::default();
        workspace
            .bind_directory(workspace_path(root.clone()).unwrap())
            .await
            .unwrap();
        let binding = workspace.prepare_for_agent().await.unwrap();
        assert_eq!(binding.status, "ready");
        let first = workspace
            .exec(&binding.id, "echo shared>agent.txt".into())
            .await
            .unwrap();
        assert_eq!(first.exit_code, 0, "{}", first.stderr);
        assert_eq!(
            workspace
                .read_file(&binding.id, "agent.txt")
                .await
                .unwrap()
                .stdout,
            "shared\r\n"
        );
        workspace
            .replace_file(&binding.id, "agent.txt", "shared", "edited")
            .await
            .unwrap();
        let second = workspace
            .exec(&binding.id, "type agent.txt".into())
            .await
            .unwrap();
        assert_eq!(second.exit_code, 0, "{}", second.stderr);
        assert!(second.stdout.contains("edited"));
        let removed = workspace
            .exec(
                &binding.id,
                "node -e \"require('fs').unlinkSync('agent.txt')\"".into(),
            )
            .await
            .unwrap();
        assert_eq!(removed.exit_code, 0, "{}", removed.stderr);
        assert!(!root.join("agent.txt").exists());
    });
}

#[cfg(windows)]
#[test]
fn agent_permission_modes_enforce_workspace_boundaries() {
    use crate::commands::agent::PermissionMode;

    for (mode, write, commands) in [
        (PermissionMode::ViewOnly, false, false),
        (PermissionMode::WorkspaceWrite, true, false),
        (PermissionMode::Full, true, true),
        (PermissionMode::Review, false, false),
    ] {
        let fixture = Fixture::new();
        let root = fixture.workspace();
        std::fs::write(root.join("inside.txt"), "original").unwrap();
        tauri::async_runtime::block_on(async {
            let workspace = Workspace::default().restricted_to(mode.access());
            workspace
                .bind_directory(workspace_path(root.clone()).unwrap())
                .await
                .unwrap();
            let binding = workspace.prepare_for_agent().await.unwrap();
            assert_eq!(
                workspace
                    .read_file(&binding.id, "inside.txt")
                    .await
                    .unwrap()
                    .stdout,
                "original"
            );
            assert!(
                workspace
                    .read_file(&binding.id, "../outside.txt")
                    .await
                    .is_err()
            );
            assert_eq!(
                workspace
                    .replace_file(&binding.id, "inside.txt", "original", "edited")
                    .await
                    .is_ok(),
                write
            );
            assert!(
                workspace
                    .replace_file(&binding.id, "../outside.txt", "original", "edited")
                    .await
                    .is_err()
            );
            assert_eq!(
                std::fs::read_to_string(root.join("inside.txt")).unwrap(),
                if write { "edited" } else { "original" }
            );
            let output = workspace
                .exec_with_timeout(&binding.id, "echo audited", 20, false)
                .await;
            if commands {
                let output = output.unwrap();
                assert_eq!(output.exit_code, 0);
                assert!(output.stdout.contains("audited"));
            } else {
                assert_eq!(
                    output.err().expect("命令必须被策略拒绝").code(),
                    "workspace_access_denied"
                );
            }
        });
    }
}
