//! Windows-only execution boundary. No ordinary-process or Docker fallback.
//! AppContainer is created with zero network capabilities. Child starts suspended,
//! joins a limited Job before its first instruction, and uses the shared authorized workspace.
use super::{ErrorCode, ExecResult, OUTPUT_LIMIT, SandboxError, is_link, protected_component};
use std::{
    ffi::{OsStr, c_void},
    fs::{self, File},
    io::Read,
    mem::{size_of, zeroed},
    os::windows::{
        ffi::OsStrExt,
        io::{AsRawHandle, FromRawHandle, OwnedHandle},
    },
    path::{Path, PathBuf},
    ptr::{null, null_mut},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::{Duration, Instant},
};
use windows_sys::Win32::{
    Foundation::*,
    Security::{Authorization::*, Isolation::*, *},
    Storage::FileSystem::*,
    System::{JobObjects::*, Pipes::*, SystemInformation::GetSystemDirectoryW, Threading::*},
};

fn failure(action: &str) -> SandboxError {
    SandboxError::new(
        ErrorCode::Execution,
        format!("{action}：{}", std::io::Error::last_os_error()),
    )
}
fn win32_error(action: &str, code: u32) -> SandboxError {
    SandboxError::new(
        ErrorCode::Execution,
        format!(
            "{action}：{}",
            std::io::Error::from_raw_os_error(code as i32)
        ),
    )
}
fn wide(value: impl AsRef<OsStr>) -> Vec<u16> {
    value.as_ref().encode_wide().chain(Some(0)).collect()
}
fn handle(raw: HANDLE) -> Result<OwnedHandle, SandboxError> {
    if raw.is_null() || raw == INVALID_HANDLE_VALUE {
        Err(failure("创建 Windows 句柄失败"))
    } else {
        Ok(unsafe { OwnedHandle::from_raw_handle(raw) })
    }
}

struct Profile {
    name: Vec<u16>,
    sid: PSID,
    deleted: bool,
}
impl Profile {
    fn create() -> Result<Self, SandboxError> {
        let name = wide(format!("tian.exec.{}", uuid::Uuid::new_v4().simple()));
        let mut sid = null_mut();
        let code = unsafe {
            CreateAppContainerProfile(
                name.as_ptr(),
                name.as_ptr(),
                name.as_ptr(),
                null(),
                0,
                &mut sid,
            )
        };
        if code < 0 {
            return Err(SandboxError::new(
                ErrorCode::UnsupportedEngine,
                format!(
                    "无法创建 Windows AppContainer：HRESULT 0x{:08x}",
                    code as u32
                ),
            ));
        }
        Ok(Self {
            name,
            sid,
            deleted: false,
        })
    }
    fn close(&mut self) -> Result<(), SandboxError> {
        if self.deleted {
            return Ok(());
        }
        let status = unsafe { DeleteAppContainerProfile(self.name.as_ptr()) };
        if status < 0 {
            return Err(SandboxError::new(
                ErrorCode::Execution,
                format!(
                    "清理 AppContainer Profile 失败：HRESULT 0x{:08x}",
                    status as u32
                ),
            ));
        }
        self.deleted = true;
        Ok(())
    }
}
impl Drop for Profile {
    fn drop(&mut self) {
        let _ = self.close();
        unsafe {
            FreeSid(self.sid);
        }
    }
}

/// Real profile creation, not a Docker daemon connectivity check.
pub(super) fn probe() -> Result<(), SandboxError> {
    if !shell_path().is_file() {
        return Err(SandboxError::new(
            ErrorCode::UnsupportedEngine,
            "找不到 Windows 系统命令解释器。",
        ));
    }
    let source = std::env::temp_dir().join(format!(
        "tian-native-probe-{}",
        uuid::Uuid::new_v4().simple()
    ));
    fs::create_dir(&source).map_err(super::io_error)?;
    let result = execute(
        source.to_str().ok_or_else(super::path_error)?,
        "exit /b 0",
        true,
        3,
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    );
    let _ = fs::remove_dir(&source);
    let result = result?;
    if result.exit_code == 0 {
        Ok(())
    } else {
        Err(SandboxError::new(
            ErrorCode::UnsupportedEngine,
            "Windows AppContainer 执行自检失败。",
        ))
    }
}

fn shell_path() -> PathBuf {
    // The system directory comes from Windows, not an executable name supplied by a model.
    let mut path = vec![0u16; 32768];
    let len = unsafe { GetSystemDirectoryW(path.as_mut_ptr(), path.len() as u32) } as usize;
    if len == 0 || len >= path.len() {
        return PathBuf::new();
    }
    PathBuf::from(String::from_utf16_lossy(&path[..len])).join("cmd.exe")
}

struct Scratch {
    path: PathBuf,
}
impl Scratch {
    fn create() -> Result<Self, SandboxError> {
        let base = std::env::temp_dir().join("TianAgentNative");
        fs::create_dir_all(&base).map_err(super::io_error)?;
        if is_link(&fs::symlink_metadata(&base).map_err(super::io_error)?) {
            return Err(super::path_error());
        }
        let root = base.join(uuid::Uuid::new_v4().simple().to_string());
        fs::create_dir(&root).map_err(super::io_error)?;
        let result = Self { path: root };
        fs::create_dir(result.path.join("temp")).map_err(super::io_error)?;
        Ok(result)
    }
}
impl Drop for Scratch {
    fn drop(&mut self) {
        // Only this randomly-created private child is removed. Windows remove_dir_all
        // removes reparse points themselves rather than traversing their targets.
        if self
            .path
            .parent()
            .is_some_and(|p| p == std::env::temp_dir().join("TianAgentNative"))
        {
            let _ = fs::remove_dir_all(&self.path);
        }
    }
}
struct CopyBudget<'a> {
    files: usize,
    bytes: u64,
    cancelled: &'a AtomicBool,
}
fn copy_directory(
    source: &Path,
    target: &Path,
    depth: usize,
    budget: &mut CopyBudget<'_>,
) -> Result<(), SandboxError> {
    if depth > 64 {
        return Err(SandboxError::invalid_workspace("工作区嵌套层数超过 64。"));
    }
    for entry in fs::read_dir(source).map_err(super::io_error)? {
        if budget.cancelled.load(Ordering::Acquire) {
            return Err(SandboxError::new(ErrorCode::Execution, "命令已取消。"));
        }
        let entry = entry.map_err(super::io_error)?;
        let name = entry.file_name().to_string_lossy().into_owned();
        if protected_component(&name)
            || matches!(
                name.as_str(),
                "node_modules"
                    | "target"
                    | ".venv"
                    | ".idea"
                    | ".cache"
                    | "site-packages"
                    | "__pycache__"
            )
        {
            continue;
        }
        let meta = fs::symlink_metadata(entry.path()).map_err(super::io_error)?;
        if is_link(&meta) {
            continue;
        }
        let to = target.join(entry.file_name());
        if meta.is_dir() {
            fs::create_dir(&to).map_err(super::io_error)?;
            copy_directory(&entry.path(), &to, depth + 1, budget)?;
        } else if meta.is_file() {
            budget.files += 1;
            budget.bytes += meta.len();
            if budget.files > 20_000 || budget.bytes > 128 * 1024 * 1024 {
                return Err(SandboxError::invalid_workspace(
                    "工具运行时副本超过 20000 个文件或 128 MiB。",
                ));
            }
            // Copy data, never share a writable hard link with the original project.
            fs::copy(entry.path(), to).map_err(super::io_error)?;
        }
    }
    Ok(())
}

/// Apply/revoke only this execution's unique SID; never restore a whole shared DACL.
fn acl(path: &Path, sid: PSID, access: u32, mode: ACCESS_MODE) -> Result<(), SandboxError> {
    acl_with_inheritance(path, sid, access, mode, SUB_CONTAINERS_AND_OBJECTS_INHERIT)
}

fn acl_with_inheritance(
    path: &Path,
    sid: PSID,
    access: u32,
    mode: ACCESS_MODE,
    inheritance: u32,
) -> Result<(), SandboxError> {
    unsafe {
        let name = wide(path);
        let mut old = null_mut();
        let mut descriptor = null_mut();
        let status = GetNamedSecurityInfoW(
            name.as_ptr(),
            SE_FILE_OBJECT,
            DACL_SECURITY_INFORMATION,
            null_mut(),
            null_mut(),
            &mut old,
            null_mut(),
            &mut descriptor,
        );
        if status != ERROR_SUCCESS {
            return Err(win32_error("读取沙箱 ACL 失败", status));
        }
        let explicit = EXPLICIT_ACCESS_W {
            grfAccessPermissions: access,
            grfAccessMode: mode,
            grfInheritance: inheritance,
            Trustee: TRUSTEE_W {
                pMultipleTrustee: null_mut(),
                MultipleTrusteeOperation: NO_MULTIPLE_TRUSTEE,
                TrusteeForm: TRUSTEE_IS_SID,
                TrusteeType: TRUSTEE_IS_UNKNOWN,
                ptstrName: sid as *mut u16,
            },
        };
        let mut updated = null_mut();
        let status = SetEntriesInAclW(1, &explicit, old, &mut updated);
        let result = if status == ERROR_SUCCESS {
            let status = SetNamedSecurityInfoW(
                name.as_ptr(),
                SE_FILE_OBJECT,
                DACL_SECURITY_INFORMATION,
                null_mut(),
                null_mut(),
                updated,
                null(),
            );
            if status == ERROR_SUCCESS {
                Ok(())
            } else {
                Err(win32_error("设置沙箱 ACL 失败", status))
            }
        } else {
            Err(win32_error("构造沙箱 ACL 失败", status))
        };
        if !updated.is_null() {
            LocalFree(updated as *mut c_void);
        }
        if !descriptor.is_null() {
            LocalFree(descriptor);
        }
        result
    }
}

#[cfg(test)]
pub(super) fn has_profile_ace(path: &Path, profile_name: &str) -> Result<bool, SandboxError> {
    unsafe {
        let name = wide(profile_name);
        let mut sid = null_mut();
        if DeriveAppContainerSidFromAppContainerName(name.as_ptr(), &mut sid) < 0 {
            return Err(failure("派生测试 Profile SID 失败"));
        }
        let mut dacl = null_mut();
        let mut descriptor = null_mut();
        let status = GetNamedSecurityInfoW(
            wide(path).as_ptr(),
            SE_FILE_OBJECT,
            DACL_SECURITY_INFORMATION,
            null_mut(),
            null_mut(),
            &mut dacl,
            null_mut(),
            &mut descriptor,
        );
        if status != ERROR_SUCCESS {
            FreeSid(sid);
            return Err(win32_error("读取测试 ACL 失败", status));
        }
        let result = (|| {
            if dacl.is_null() {
                return Ok(false);
            }
            for index in 0..(*dacl).AceCount {
                let mut ace = null_mut();
                if GetAce(dacl, u32::from(index), &mut ace) == 0 {
                    return Err(failure("读取测试 ACE 失败"));
                }
                let header = &*(ace as *const ACE_HEADER);
                if matches!(header.AceType, 0 | 1) {
                    let stored_sid =
                        std::ptr::addr_of!((*(ace as *const ACCESS_ALLOWED_ACE)).SidStart) as PSID;
                    if EqualSid(stored_sid, sid) != 0 {
                        return Ok(true);
                    }
                }
            }
            Ok(false)
        })();
        LocalFree(descriptor);
        FreeSid(sid);
        result
    }
}

struct AclImage {
    aces: Vec<Vec<u8>>,
    protected: bool,
}
fn read_acl(path: &Path) -> Result<AclImage, SandboxError> {
    unsafe {
        let mut dacl = null_mut();
        let mut descriptor = null_mut();
        let status = GetNamedSecurityInfoW(
            wide(path).as_ptr(),
            SE_FILE_OBJECT,
            DACL_SECURITY_INFORMATION,
            null_mut(),
            null_mut(),
            &mut dacl,
            null_mut(),
            &mut descriptor,
        );
        if status != ERROR_SUCCESS {
            return Err(win32_error("读取受保护路径 ACL 失败", status));
        }
        let result = (|| {
            if dacl.is_null() {
                return Err(SandboxError::new(
                    ErrorCode::AccessDenied,
                    "受保护路径不支持空 DACL。",
                ));
            }
            let mut control = 0;
            let mut revision = 0;
            if GetSecurityDescriptorControl(descriptor, &mut control, &mut revision) == 0 {
                return Err(failure("读取 ACL 继承状态失败"));
            }
            let mut aces = Vec::new();
            for index in 0..(*dacl).AceCount {
                let mut ace = null_mut();
                if GetAce(dacl, u32::from(index), &mut ace) == 0 {
                    return Err(failure("读取 ACE 失败"));
                }
                let len = (*(ace as *const ACE_HEADER)).AceSize as usize;
                aces.push(std::slice::from_raw_parts(ace as *const u8, len).to_vec());
            }
            Ok(AclImage {
                aces,
                protected: control & SE_DACL_PROTECTED != 0,
            })
        })();
        LocalFree(descriptor);
        result
    }
}
fn write_acl(path: &Path, aces: &[Vec<u8>], protected: bool) -> Result<(), SandboxError> {
    let bytes = size_of::<ACL>() + aces.iter().map(Vec::len).sum::<usize>();
    let mut storage = vec![0u32; bytes.div_ceil(size_of::<u32>())];
    let dacl = storage.as_mut_ptr() as *mut ACL;
    unsafe {
        if InitializeAcl(
            dacl,
            (storage.len() * size_of::<u32>()) as u32,
            ACL_REVISION_DS,
        ) == 0
        {
            return Err(failure("初始化受保护 ACL 失败"));
        }
        let mut ordered: Vec<_> = aces.iter().collect();
        ordered.sort_by_key(|ace| {
            (
                ace[1] & INHERITED_ACE as u8 != 0,
                !matches!(ace[0], 1 | 6 | 10 | 12),
            )
        });
        for ace in ordered {
            if AddAce(
                dacl,
                ACL_REVISION_DS,
                u32::MAX,
                ace.as_ptr() as _,
                ace.len() as u32,
            ) == 0
            {
                return Err(failure("重建受保护 ACL 失败"));
            }
        }
        let flags = DACL_SECURITY_INFORMATION
            | if protected {
                PROTECTED_DACL_SECURITY_INFORMATION
            } else {
                UNPROTECTED_DACL_SECURITY_INFORMATION
            };
        let status = SetNamedSecurityInfoW(
            wide(path).as_ptr(),
            SE_FILE_OBJECT,
            flags,
            null_mut(),
            null_mut(),
            dacl,
            null(),
        );
        if status != ERROR_SUCCESS {
            return Err(win32_error("设置受保护 ACL 失败", status));
        }
    }
    Ok(())
}

#[cfg(test)]
pub(super) fn acl_state(path: &Path) -> Result<(Vec<Vec<u8>>, bool), SandboxError> {
    let mut image = read_acl(path)?;
    image.aces.sort();
    Ok((image.aces, image.protected))
}

#[cfg(test)]
pub(super) fn allow_any_package_for_test(path: &Path) -> Result<(), SandboxError> {
    let mut sid = [0u32; 17];
    let mut bytes = size_of_val(&sid) as u32;
    if unsafe {
        CreateWellKnownSid(
            WinBuiltinAnyPackageSid,
            null_mut(),
            sid.as_mut_ptr() as PSID,
            &mut bytes,
        )
    } == 0
    {
        return Err(failure("创建测试 SID 失败"));
    }
    acl_with_inheritance(
        path,
        sid.as_mut_ptr() as PSID,
        FILE_GENERIC_READ,
        GRANT_ACCESS,
        0,
    )
}
fn ace_sid(ace: &[u8]) -> Option<PSID> {
    if ace.len() < 8 {
        return None;
    }
    let offset = match ace[0] {
        0 | 1 | 9 | 10 => 8,
        5 | 6 | 11 | 12 if ace.len() >= 12 => {
            let flags = u32::from_le_bytes(ace[8..12].try_into().ok()?);
            12 + if flags & 1 != 0 { 16 } else { 0 } + if flags & 2 != 0 { 16 } else { 0 }
        }
        _ => return None,
    };
    if ace.len() < offset + 8 {
        return None;
    }
    let sid_len = 8 + 4 * usize::from(ace[offset + 1]);
    if offset + sid_len > ace.len() {
        return None;
    }
    Some(unsafe { ace.as_ptr().add(offset) } as PSID)
}
fn matches_sid(ace: &[u8], sid: PSID) -> bool {
    ace_sid(ace).is_some_and(|stored| unsafe { EqualSid(stored, sid) != 0 })
}

fn package_allow(sid: PSID, rights: u32, flags: u8) -> Vec<u8> {
    let sid_len = unsafe { GetLengthSid(sid) } as usize;
    let mut ace = vec![0u8; 8 + sid_len];
    ace[1] = flags;
    ace[2..4].copy_from_slice(&((8 + sid_len) as u16).to_le_bytes());
    ace[4..8].copy_from_slice(&rights.to_le_bytes());
    ace[8..].copy_from_slice(unsafe { std::slice::from_raw_parts(sid as *const u8, sid_len) });
    ace
}
fn universal_app_grant(ace: &[u8]) -> bool {
    if !matches!(ace.first(), Some(0 | 5 | 9 | 11)) {
        return false;
    }
    let restricted_package = [0x00000201u32, 0x0f000000, 2, 2]; // S-1-15-2-2
    ace_sid(ace).is_some_and(|sid| unsafe {
        IsWellKnownSid(sid, WinBuiltinAnyPackageSid) != 0
            || EqualSid(sid, restricted_package.as_ptr() as PSID) != 0
    })
}

/// AppContainer access is granted by package/capability ALLOW entries. Avoid
/// inheriting a broad workspace ALLOW into excluded paths: protect inheritance,
/// remove this command's ALLOW there, and only add the intended read access.
/// Restore only removed universal app grants and the original inheritance mode;
/// retain current user/group entries, including unrelated concurrent ACL edits.
struct ProtectedAcl {
    path: PathBuf,
    originally_protected: bool,
    removed_app_grants: Vec<Vec<u8>>,
    converted_inherited: Vec<Vec<u8>>,
}
impl ProtectedAcl {
    fn capture(path: &Path) -> Result<Self, SandboxError> {
        let current = read_acl(path)?;
        // Windows converts retained inherited ACEs into explicit entries when
        // protection is enabled. Remove only those lease-created copies on
        // restoration; otherwise unprotecting adds a second inherited copy.
        let converted_inherited = if current.protected {
            Vec::new()
        } else {
            current
                .aces
                .iter()
                .filter(|ace| ace[1] & INHERITED_ACE as u8 != 0)
                .map(|ace| {
                    let mut explicit = ace.clone();
                    explicit[1] &= !(INHERITED_ACE as u8);
                    explicit
                })
                .collect()
        };
        Ok(Self {
            path: path.to_path_buf(),
            originally_protected: current.protected,
            removed_app_grants: current
                .aces
                .into_iter()
                .filter(|ace| universal_app_grant(ace))
                .collect(),
            converted_inherited,
        })
    }
    fn restrict(&self, sid: PSID, read: bool) -> Result<(), SandboxError> {
        let current = read_acl(&self.path)?;
        let aces: Vec<_> = current
            .aces
            .into_iter()
            .filter(|ace| !matches_sid(ace, sid) && !universal_app_grant(ace))
            .collect();
        write_acl(&self.path, &aces, true)?;
        if read {
            let flags = if self.path.is_dir() {
                SUB_CONTAINERS_AND_OBJECTS_INHERIT
            } else {
                0
            };
            acl_with_inheritance(
                &self.path,
                sid,
                FILE_GENERIC_READ | FILE_GENERIC_EXECUTE,
                GRANT_ACCESS,
                flags,
            )?;
        }
        Ok(())
    }
    fn restore(&self, sid: PSID) -> Result<(), SandboxError> {
        let current = read_acl(&self.path)?;
        let mut converted = self.converted_inherited.clone();
        let mut aces = Vec::new();
        for ace in current.aces {
            if matches_sid(&ace, sid) {
                continue;
            }
            if let Some(index) = converted.iter().position(|entry| entry == &ace) {
                converted.remove(index);
            } else {
                aces.push(ace);
            }
        }
        for removed in &self.removed_app_grants {
            // Inherited entries return from the parent when inheritance is
            // restored. Explicit entries (or originally protected ACLs) need
            // to be retained, without creating duplicates on a cleanup retry.
            if (self.originally_protected || removed[1] & INHERITED_ACE as u8 == 0)
                && !aces.contains(removed)
            {
                aces.push(removed.clone());
            }
        }
        write_acl(&self.path, &aces, self.originally_protected)
    }
}

fn restrict_tree(
    path: &Path,
    sid: PSID,
    read: bool,
    leases: &mut Vec<ProtectedAcl>,
) -> Result<(), SandboxError> {
    let metadata = fs::symlink_metadata(path).map_err(super::io_error)?;
    if is_link(&metadata) {
        return Err(super::path_error());
    }
    leases.push(ProtectedAcl::capture(path)?);
    leases.last().unwrap().restrict(sid, read)?;
    if metadata.is_dir() {
        for entry in fs::read_dir(path).map_err(super::io_error)? {
            restrict_tree(&entry.map_err(super::io_error)?.path(), sid, read, leases)?;
        }
    }
    Ok(())
}

/// Serialize same-volume ACL leases, including nested workspaces, across chats
/// and app instances so overlapping permission changes cannot interfere.
/// The mutex is outside the workspace, so a child cannot delete the lock file.
pub(super) struct WorkspaceLock(OwnedHandle);
impl WorkspaceLock {
    fn open(root: &Path) -> Result<OwnedHandle, SandboxError> {
        use sha2::Digest;
        let volume = root.components().next().ok_or_else(super::path_error)?;
        let digest = sha2::Sha256::digest(
            volume
                .as_os_str()
                .to_string_lossy()
                .to_ascii_lowercase()
                .as_bytes(),
        );
        let name = wide(format!("Local\\TianWorkspace-{digest:x}"));
        handle(unsafe { CreateMutexW(null(), 0, name.as_ptr()) })
    }

    pub(super) fn try_acquire(root: &Path) -> Result<Self, SandboxError> {
        let mutex = Self::open(root)?;
        match unsafe { WaitForSingleObject(mutex.as_raw_handle(), 0) } {
            WAIT_OBJECT_0 | WAIT_ABANDONED => Ok(Self(mutex)),
            WAIT_TIMEOUT => Err(Self::busy()),
            _ => Err(failure("锁定共享工作区失败")),
        }
    }

    fn busy() -> SandboxError {
        SandboxError::new(
            ErrorCode::WorkspaceBusy,
            "工作区所在磁盘有其他 Agent 操作正在执行，请稍后重新读取再提交。",
        )
    }

    fn acquire(
        root: &Path,
        seconds: u64,
        session_cancelled: &AtomicBool,
        cancelled: &AtomicBool,
    ) -> Result<Self, SandboxError> {
        let mutex = Self::open(root)?;
        let deadline = Instant::now() + Duration::from_secs(seconds);
        loop {
            let status = unsafe { WaitForSingleObject(mutex.as_raw_handle(), 20) };
            if status == WAIT_OBJECT_0 || status == WAIT_ABANDONED {
                return Ok(Self(mutex));
            }
            if status == WAIT_FAILED {
                return Err(failure("锁定共享工作区失败"));
            }
            if session_cancelled.load(Ordering::Acquire) || cancelled.load(Ordering::Acquire) {
                return Err(SandboxError::new(ErrorCode::Execution, "命令已取消。"));
            }
            if Instant::now() >= deadline {
                return Err(Self::busy());
            }
        }
    }
}
impl Drop for WorkspaceLock {
    fn drop(&mut self) {
        unsafe {
            ReleaseMutex(self.0.as_raw_handle());
        }
    }
}

/// Only this command's random package SID is added/removed. Existing user/group
/// ACLs and all workspace data survive. Never restore an old whole-workspace DACL.
struct WorkspaceAcl<'a> {
    profile: &'a Profile,
    root: PathBuf,
    protected: Vec<PathBuf>,
    restrictions: Vec<ProtectedAcl>,
    pins: Vec<OwnedHandle>,
    placeholders: Vec<PathBuf>,
    root_granted: bool,
    closed: bool,
}
impl<'a> WorkspaceAcl<'a> {
    fn grant(root: &Path, profile: &'a Profile, write: bool) -> Result<Self, SandboxError> {
        let mut lease = Self {
            profile,
            root: root.to_path_buf(),
            protected: Vec::new(),
            restrictions: Vec::new(),
            pins: Vec::new(),
            placeholders: Vec::new(),
            root_granted: false,
            closed: false,
        };
        // Reserve missing metadata names for the duration of the command. No user
        // data is removed; only empty directories created by this lease are removed.
        for name in if write {
            &[".git", ".codex"][..]
        } else {
            &[][..]
        } {
            let path = root.join(name);
            match fs::create_dir(&path) {
                Ok(()) => {
                    lease.placeholders.push(path.clone());
                    let path_w = wide(&path);
                    if unsafe { SetFileAttributesW(path_w.as_ptr(), FILE_ATTRIBUTE_HIDDEN) } == 0 {
                        return Err(failure("保护工作区元数据名称失败"));
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => (),
                Err(e) => return Err(super::io_error(e)),
            }
        }
        collect_protected(root, &mut lease.protected, 0)?;
        let access =
            FILE_GENERIC_READ | FILE_GENERIC_EXECUTE | if write { FILE_GENERIC_WRITE } else { 0 };
        // Grant DELETE to ordinary child objects, not to the workspace root,
        // and never grant parent delete-child access. Excluded roots are also
        // pinned without FILE_SHARE_DELETE until the command has ended.
        lease.root_granted = true; // grant failure still triggers best-effort revocation
        // Keep root and descendant permission scopes as separate ACEs.
        let mut root_acl = read_acl(root)?;
        root_acl.aces.push(package_allow(profile.sid, access, 0));
        root_acl.aces.push(package_allow(
            profile.sid,
            access | if write { DELETE } else { 0 },
            (SUB_CONTAINERS_AND_OBJECTS_INHERIT | INHERIT_ONLY_ACE) as u8,
        ));
        write_acl(root, &root_acl.aces, root_acl.protected)?;
        for path in &lease.protected {
            let pin = handle(unsafe {
                CreateFileW(
                    wide(path).as_ptr(),
                    READ_CONTROL | FILE_READ_ATTRIBUTES,
                    FILE_SHARE_READ | FILE_SHARE_WRITE,
                    null(),
                    OPEN_EXISTING,
                    FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
                    null_mut(),
                )
            })?;
            lease.pins.push(pin);
            let metadata = matches!(
                path.file_name()
                    .and_then(|s| s.to_str())
                    .map(str::to_ascii_lowercase)
                    .as_deref(),
                Some(".git" | ".codex")
            );
            restrict_tree(path, profile.sid, metadata, &mut lease.restrictions)?;
        }
        Ok(lease)
    }
    fn close(&mut self) -> Result<(), SandboxError> {
        if self.closed {
            return Ok(());
        }
        let mut failure = None;
        if self.root_granted {
            if let Err(e) = acl(&self.root, self.profile.sid, 0, REVOKE_ACCESS) {
                failure = Some(e);
            }
        }
        // The process tree is gone and its root grant was revoked; release
        // delete pins before restoring ACLs/removing empty name reservations.
        self.pins.clear();
        for restriction in &self.restrictions {
            if restriction.path.exists() {
                if let Err(e) = restriction.restore(self.profile.sid) {
                    failure.get_or_insert(e);
                }
            }
        }
        for path in self.placeholders.iter().rev() {
            match fs::remove_dir(path) {
                Ok(()) => (),
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
                Err(e) => {
                    failure.get_or_insert_with(|| super::io_error(e));
                }
            }
        }
        if let Some(error) = failure {
            return Err(error);
        }
        self.closed = true;
        Ok(())
    }
}
impl Drop for WorkspaceAcl<'_> {
    fn drop(&mut self) {
        let _ = self.close();
    }
}

fn collect_protected(
    root: &Path,
    paths: &mut Vec<PathBuf>,
    depth: usize,
) -> Result<(), SandboxError> {
    if depth > 128 {
        return Err(SandboxError::invalid_workspace("工作区目录嵌套过深。"));
    }
    for entry in fs::read_dir(root).map_err(super::io_error)? {
        let entry = entry.map_err(super::io_error)?;
        let meta = fs::symlink_metadata(entry.path()).map_err(super::io_error)?;
        if is_link(&meta) {
            return Err(SandboxError::new(
                ErrorCode::InvalidPath,
                "共享工作区包含链接或 junction，请使用不含重解析点的工作区。",
            ));
        }
        if protected_component(&entry.file_name().to_string_lossy()) {
            paths.push(entry.path());
        } else if meta.is_dir() {
            collect_protected(&entry.path(), paths, depth + 1)?;
        }
    }
    Ok(())
}

fn runtime_paths(command: &str) -> Vec<(String, PathBuf)> {
    let mut result = Vec::new();
    let command = command.to_ascii_lowercase();
    for directory in std::env::split_paths(&std::env::var_os("PATH").unwrap_or_default()) {
        // Only tool installations, never grant a whole user profile or workspace.
        for tool in ["python", "node", "java", "git", "pwsh"] {
            if command
                .split(|c: char| {
                    c.is_whitespace() || matches!(c, '&' | '|' | '(' | ')' | '<' | '>' | '"')
                })
                .any(|word| word == tool || word == format!("{tool}.exe"))
                && directory.join(format!("{tool}.exe")).is_file()
                && !directory
                    .to_string_lossy()
                    .to_ascii_lowercase()
                    .contains("windowsapps")
                && directory.parent().is_some()
                && !result.iter().any(|(name, _)| name == tool)
            {
                result.push((tool.to_string(), directory.clone()));
            }
        }
    }
    result
}

/// Copy runtime data instead of modifying ACLs on system/user installations.
/// Python includes its standard library, not arbitrary installed site-packages.
fn stage_runtimes(
    scratch: &Scratch,
    command: &str,
    cancelled: &AtomicBool,
) -> Result<Vec<PathBuf>, SandboxError> {
    let runtime_root = scratch.path.join("runtime");
    fs::create_dir(&runtime_root).map_err(super::io_error)?;
    let mut paths = Vec::new();
    let mut budget = CopyBudget {
        files: 0,
        bytes: 0,
        cancelled,
    };
    for (tool, source) in runtime_paths(command) {
        let target = runtime_root.join(&tool);
        fs::create_dir(&target).map_err(super::io_error)?;
        if matches!(tool.as_str(), "python" | "node") {
            // Python discovers Lib/DLLs relative to its image. Node is a standalone
            // image, with optional adjacent DLLs. No shared writable host files.
            for entry in fs::read_dir(&source).map_err(super::io_error)? {
                let entry = entry.map_err(super::io_error)?;
                let name = entry.file_name().to_string_lossy().into_owned();
                let lower = name.to_ascii_lowercase();
                let metadata = fs::symlink_metadata(entry.path()).map_err(super::io_error)?;
                if is_link(&metadata) {
                    continue;
                }
                if metadata.is_file()
                    && (lower == format!("{tool}.exe")
                        || lower.ends_with(".dll")
                        || (tool == "python"
                            && lower.starts_with("python")
                            && lower.ends_with(".zip")))
                {
                    budget.files += 1;
                    budget.bytes += metadata.len();
                    if budget.bytes > 128 * 1024 * 1024 {
                        return Err(SandboxError::new(
                            ErrorCode::Execution,
                            "工具运行时超过 128 MiB。",
                        ));
                    }
                    fs::copy(entry.path(), target.join(&name)).map_err(super::io_error)?;
                } else if tool == "python"
                    && metadata.is_dir()
                    && matches!(lower.as_str(), "lib" | "dlls")
                {
                    let child = target.join(&name);
                    fs::create_dir(&child).map_err(super::io_error)?;
                    copy_directory(&entry.path(), &child, 0, &mut budget)?;
                }
            }
            paths.push(target);
        } else {
            let install_root = if matches!(
                source.file_name().and_then(|s| s.to_str()),
                Some("bin" | "cmd")
            ) {
                source.parent().unwrap_or(&source)
            } else {
                &source
            };
            copy_directory(install_root, &target, 0, &mut budget)?;
            paths.push(
                target.join(
                    source
                        .strip_prefix(install_root)
                        .map_err(|_| super::path_error())?,
                ),
            );
        }
    }
    Ok(paths)
}

struct Attributes {
    storage: Vec<usize>,
    initialized: bool,
}
impl Attributes {
    fn new(count: u32) -> Result<Self, SandboxError> {
        let mut bytes = 0;
        unsafe {
            InitializeProcThreadAttributeList(null_mut(), count, 0, &mut bytes);
        }
        let mut result = Self {
            storage: vec![0; bytes.div_ceil(size_of::<usize>())],
            initialized: false,
        };
        if unsafe { InitializeProcThreadAttributeList(result.ptr(), count, 0, &mut bytes) } == 0 {
            return Err(failure("初始化进程安全属性失败"));
        }
        result.initialized = true;
        Ok(result)
    }
    fn ptr(&mut self) -> LPPROC_THREAD_ATTRIBUTE_LIST {
        self.storage.as_mut_ptr() as _
    }
    fn set<T>(&mut self, attribute: u32, value: &T) -> Result<(), SandboxError> {
        self.set_bytes(attribute, value as *const T as _, size_of::<T>())
    }
    fn set_bytes(
        &mut self,
        attribute: u32,
        data: *const c_void,
        bytes: usize,
    ) -> Result<(), SandboxError> {
        if unsafe {
            UpdateProcThreadAttribute(
                self.ptr(),
                0,
                attribute as usize,
                data,
                bytes,
                null_mut(),
                null(),
            )
        } == 0
        {
            return Err(failure("设置进程安全属性失败"));
        }
        Ok(())
    }
}
impl Drop for Attributes {
    fn drop(&mut self) {
        if self.initialized {
            unsafe {
                DeleteProcThreadAttributeList(self.ptr());
            }
        }
    }
}

fn pipe() -> Result<(OwnedHandle, OwnedHandle), SandboxError> {
    let mut read = null_mut();
    let mut write = null_mut();
    let attrs = SECURITY_ATTRIBUTES {
        nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
        lpSecurityDescriptor: null_mut(),
        bInheritHandle: 1,
    };
    if unsafe { CreatePipe(&mut read, &mut write, &attrs, 0) } == 0 {
        return Err(failure("创建输出管道失败"));
    }
    Ok((handle(read)?, handle(write)?))
}
fn collect_pipe(pipe: OwnedHandle) -> thread::JoinHandle<(Vec<u8>, bool)> {
    thread::spawn(move || {
        let mut input = File::from(pipe);
        let mut out = Vec::new();
        let mut buffer = [0u8; 8192];
        let mut truncated = false;
        loop {
            match input.read(&mut buffer) {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    let keep = n.min(OUTPUT_LIMIT.saturating_sub(out.len()));
                    out.extend_from_slice(&buffer[..keep]);
                    truncated |= n > keep;
                }
            }
        }
        (out, truncated)
    })
}

fn make_job() -> Result<OwnedHandle, SandboxError> {
    let job = handle(unsafe { CreateJobObjectW(null(), null()) })?;
    let mut limits: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = unsafe { zeroed() };
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        | JOB_OBJECT_LIMIT_JOB_MEMORY
        | JOB_OBJECT_LIMIT_ACTIVE_PROCESS;
    limits.JobMemoryLimit = 512 * 1024 * 1024;
    limits.BasicLimitInformation.ActiveProcessLimit = 64;
    if unsafe {
        SetInformationJobObject(
            job.as_raw_handle(),
            JobObjectExtendedLimitInformation,
            &limits as *const _ as _,
            size_of_val(&limits) as u32,
        )
    } == 0
    {
        return Err(failure("设置进程和内存限制失败"));
    }
    let mut cpu: JOBOBJECT_CPU_RATE_CONTROL_INFORMATION = unsafe { zeroed() };
    cpu.ControlFlags = JOB_OBJECT_CPU_RATE_CONTROL_ENABLE | JOB_OBJECT_CPU_RATE_CONTROL_HARD_CAP;
    cpu.Anonymous.CpuRate = 2500;
    if unsafe {
        SetInformationJobObject(
            job.as_raw_handle(),
            JobObjectCpuRateControlInformation,
            &cpu as *const _ as _,
            size_of_val(&cpu) as u32,
        )
    } == 0
    {
        return Err(failure("设置 CPU 限制失败"));
    }
    Ok(job)
}
struct Child {
    process: OwnedHandle,
    _thread: OwnedHandle,
    job: OwnedHandle,
}
impl Child {
    fn terminate_tree(&self) -> Result<(), SandboxError> {
        if unsafe { TerminateJobObject(self.job.as_raw_handle(), 1) } == 0 {
            return Err(failure("终止沙箱进程树失败"));
        }
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            let mut accounting: JOBOBJECT_BASIC_ACCOUNTING_INFORMATION = unsafe { zeroed() };
            if unsafe {
                QueryInformationJobObject(
                    self.job.as_raw_handle(),
                    JobObjectBasicAccountingInformation,
                    &mut accounting as *mut _ as _,
                    size_of_val(&accounting) as u32,
                    null_mut(),
                )
            } == 0
            {
                return Err(failure("检查进程树清理状态失败"));
            }
            if accounting.ActiveProcesses == 0 {
                return Ok(());
            }
            if Instant::now() >= deadline {
                return Err(SandboxError::new(
                    ErrorCode::Execution,
                    "沙箱进程树清理超时。",
                ));
            }
            thread::sleep(Duration::from_millis(10));
        }
    }
}
impl Drop for Child {
    fn drop(&mut self) {
        unsafe {
            TerminateJobObject(self.job.as_raw_handle(), 1);
            // Also handles failure before assignment into the Job.
            TerminateProcess(self.process.as_raw_handle(), 1);
            WaitForSingleObject(self.process.as_raw_handle(), 5000);
        }
    }
}

pub(super) fn execute(
    source: &str,
    command: &str,
    write: bool,
    seconds: u64,
    session_cancelled: Arc<AtomicBool>,
    cancelled: Arc<AtomicBool>,
) -> Result<ExecResult, SandboxError> {
    // cmd.exe treats verbatim \\?\ paths as UNC and silently switches to the
    // Windows directory. Keep the validated ordinary drive path as the real cwd.
    let workspace = PathBuf::from(super::workspace_path(PathBuf::from(source))?);
    if is_link(&fs::symlink_metadata(&workspace).map_err(super::io_error)?) {
        return Err(super::path_error());
    }
    let _workspace_lock =
        WorkspaceLock::acquire(&workspace, seconds, &session_cancelled, &cancelled)?;
    let scratch = Scratch::create()?;
    let mut profile = Profile::create()?;
    // Only temp/runtime data is disposable. The authorized workspace is shared.
    acl(
        &scratch.path,
        profile.sid,
        FILE_GENERIC_READ | FILE_GENERIC_WRITE | FILE_GENERIC_EXECUTE | DELETE,
        GRANT_ACCESS,
    )?;
    let tool_dirs = stage_runtimes(&scratch, command, &cancelled)?;
    // Runtime files are newly copied and inherit from this private root, so a
    // protected read-only parent is sufficient without mutating host runtimes.
    let runtime_acl = ProtectedAcl::capture(&scratch.path.join("runtime"))?;
    runtime_acl.restrict(profile.sid, true)?;
    let mut workspace_acl = WorkspaceAcl::grant(&workspace, &profile, write)?;
    let result = run_process(
        &scratch,
        &workspace,
        &profile,
        &tool_dirs,
        command,
        seconds,
        &session_cancelled,
        &cancelled,
    );
    // The Job and its children are gone before any ACL/profile is revoked.
    let acl_cleanup = workspace_acl.close();
    drop(workspace_acl);
    drop(scratch);
    let cleanup = profile.close();
    match (result, acl_cleanup, cleanup) {
        (Ok(result), Ok(()), Ok(())) => Ok(result),
        (Err(error), _, _) => Err(error),
        (Ok(_), Err(error), _) | (Ok(_), _, Err(error)) => Err(error),
    }
}

fn run_process(
    scratch: &Scratch,
    workspace: &Path,
    profile: &Profile,
    tools: &[PathBuf],
    command: &str,
    seconds: u64,
    session_cancelled: &AtomicBool,
    cancelled: &AtomicBool,
) -> Result<ExecResult, SandboxError> {
    let (out_read, out_write) = pipe()?;
    let (err_read, err_write) = pipe()?;
    let (in_read, in_write) = pipe()?;
    for parent in [&out_read, &err_read, &in_write] {
        if unsafe { SetHandleInformation(parent.as_raw_handle(), HANDLE_FLAG_INHERIT, 0) } == 0 {
            return Err(failure("限制管道句柄继承失败"));
        }
    }
    let capabilities = SECURITY_CAPABILITIES {
        AppContainerSid: profile.sid,
        Capabilities: null_mut(),
        CapabilityCount: 0,
        Reserved: 0,
    };
    let inherited = [
        in_read.as_raw_handle(),
        out_write.as_raw_handle(),
        err_write.as_raw_handle(),
    ];
    let mut attributes = Attributes::new(2)?;
    attributes.set(PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES, &capabilities)?;
    attributes.set_bytes(
        PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
        inherited.as_ptr() as _,
        size_of_val(&inherited),
    )?;
    let job = make_job()?;
    let shell = shell_path();
    let shell_w = wide(&shell);
    let cwd_w = wide(workspace);
    let mut command_line = wide(format!(
        "\"{}\" /d /s /c \"chcp 65001>nul & {}\"",
        shell.display(),
        command
    ));
    let system = shell.parent().ok_or_else(super::path_error)?;
    let system_root = system.parent().ok_or_else(super::path_error)?;
    let path =
        std::env::join_paths(std::iter::once(system.to_path_buf()).chain(tools.iter().cloned()))
            .map_err(|e| SandboxError::new(ErrorCode::Execution, e.to_string()))?;
    let temp = scratch.path.join("temp");
    let mut env_vars = vec![
        ("SystemRoot", system_root.as_os_str().to_os_string()),
        ("WINDIR", system_root.as_os_str().to_os_string()),
        ("PATH", path),
        ("PATHEXT", ".COM;.EXE;.BAT;.CMD".into()),
        ("TEMP", temp.as_os_str().to_os_string()),
        ("TMP", temp.as_os_str().to_os_string()),
        ("HOME", temp.as_os_str().to_os_string()),
        ("USERPROFILE", temp.as_os_str().to_os_string()),
        ("PYTHONIOENCODING", "utf-8".into()),
        ("PYTHONDONTWRITEBYTECODE", "1".into()),
        (
            "TIAN_SANDBOX_ID",
            String::from_utf16_lossy(&profile.name[..profile.name.len() - 1]).into(),
        ),
        ("APPDATA", temp.as_os_str().to_os_string()),
        ("LOCALAPPDATA", temp.as_os_str().to_os_string()),
        ("ComSpec", shell.as_os_str().to_os_string()),
        (
            "SystemDrive",
            system_root
                .components()
                .next()
                .map(|p| p.as_os_str().to_os_string())
                .unwrap_or_default(),
        ),
    ];
    for key in [
        "ProgramData",
        "ProgramFiles",
        "ProgramFiles(x86)",
        "CommonProgramFiles",
        "OS",
        "USERNAME",
        "USERDOMAIN",
    ] {
        if let Some(value) = std::env::var_os(key) {
            env_vars.push((key, value));
        }
    }
    let mut env: Vec<u16> = Vec::new();
    env_vars.sort_by_key(|(k, _)| k.to_ascii_uppercase());
    for (key, value) in env_vars {
        env.extend(wide(format!("{}={}", key, value.to_string_lossy())));
    }
    env.push(0);
    let mut startup: STARTUPINFOEXW = unsafe { zeroed() };
    startup.StartupInfo.cb = size_of::<STARTUPINFOEXW>() as u32;
    startup.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    startup.StartupInfo.hStdInput = in_read.as_raw_handle();
    startup.StartupInfo.hStdOutput = out_write.as_raw_handle();
    startup.StartupInfo.hStdError = err_write.as_raw_handle();
    startup.lpAttributeList = attributes.ptr();
    let mut pi: PROCESS_INFORMATION = unsafe { zeroed() };
    if unsafe {
        CreateProcessW(
            shell_w.as_ptr(),
            command_line.as_mut_ptr(),
            null(),
            null(),
            1,
            EXTENDED_STARTUPINFO_PRESENT
                | CREATE_UNICODE_ENVIRONMENT
                | CREATE_SUSPENDED
                | CREATE_NO_WINDOW,
            env.as_ptr() as _,
            cwd_w.as_ptr(),
            &startup.StartupInfo,
            &mut pi,
        )
    } == 0
    {
        return Err(failure("启动 AppContainer 受限进程失败"));
    }
    let child = Child {
        process: handle(pi.hProcess)?,
        _thread: handle(pi.hThread)?,
        job,
    };
    if unsafe { AssignProcessToJobObject(child.job.as_raw_handle(), child.process.as_raw_handle()) }
        == 0
    {
        return Err(failure("将受限进程加入 Job 失败"));
    }
    // Verify the actual token before allowing any user code to run.
    let mut token = null_mut();
    if unsafe { OpenProcessToken(child.process.as_raw_handle(), TOKEN_QUERY, &mut token) } == 0 {
        return Err(failure("检查沙箱令牌失败"));
    }
    let token = handle(token)?;
    let mut is_container = 0u32;
    let mut returned = 0u32;
    if unsafe {
        GetTokenInformation(
            token.as_raw_handle(),
            TokenIsAppContainer,
            &mut is_container as *mut _ as _,
            size_of::<u32>() as u32,
            &mut returned,
        )
    } == 0
        || is_container != 1
    {
        return Err(SandboxError::new(
            ErrorCode::Execution,
            "进程未获得 AppContainer 令牌，已拒绝执行。",
        ));
    }
    let mut sid_bytes = 0;
    unsafe {
        GetTokenInformation(
            token.as_raw_handle(),
            TokenAppContainerSid,
            null_mut(),
            0,
            &mut sid_bytes,
        );
    }
    if sid_bytes == 0 {
        return Err(failure("读取进程 AppContainer 身份失败"));
    }
    let mut sid_buffer = vec![0usize; (sid_bytes as usize).div_ceil(size_of::<usize>())];
    if unsafe {
        GetTokenInformation(
            token.as_raw_handle(),
            TokenAppContainerSid,
            sid_buffer.as_mut_ptr() as _,
            sid_bytes,
            &mut sid_bytes,
        )
    } == 0
    {
        return Err(failure("读取进程 AppContainer 身份失败"));
    }
    let actual_sid = unsafe {
        (*(sid_buffer.as_ptr() as *const TOKEN_APPCONTAINER_INFORMATION)).TokenAppContainer
    };
    if actual_sid.is_null() || unsafe { EqualSid(actual_sid, profile.sid) } == 0 {
        return Err(SandboxError::new(
            ErrorCode::Execution,
            "进程的 AppContainer 身份与本条命令不匹配，已拒绝执行。",
        ));
    }
    if unsafe { ResumeThread(child._thread.as_raw_handle()) } == u32::MAX {
        return Err(failure("恢复受限进程失败"));
    }
    drop(out_write);
    drop(err_write);
    drop(in_read);
    drop(in_write);
    let stdout = collect_pipe(out_read);
    let stderr = collect_pipe(err_read);
    let deadline = Instant::now() + Duration::from_secs(seconds);
    let mut timed_out = false;
    let mut was_cancelled = false;
    let mut wait_failed = false;
    let mut code = 1u32;
    loop {
        let status = unsafe { WaitForSingleObject(child.process.as_raw_handle(), 20) };
        if status == WAIT_OBJECT_0 {
            if unsafe { GetExitCodeProcess(child.process.as_raw_handle(), &mut code) } == 0 {
                drop(child);
                let _ = stdout.join();
                let _ = stderr.join();
                return Err(failure("读取退出状态失败"));
            }
            break;
        }
        was_cancelled =
            cancelled.load(Ordering::Acquire) || session_cancelled.load(Ordering::Acquire);
        timed_out = Instant::now() >= deadline;
        wait_failed = status == WAIT_FAILED;
        if wait_failed || timed_out || was_cancelled {
            break;
        }
    }
    let termination = child.terminate_tree();
    drop(child); // KILL_ON_JOB_CLOSE and explicit termination close inherited pipes in descendants.
    let (out, out_truncated) = stdout
        .join()
        .map_err(|_| SandboxError::new(ErrorCode::Execution, "读取标准输出失败。"))?;
    let (err, err_truncated) = stderr
        .join()
        .map_err(|_| SandboxError::new(ErrorCode::Execution, "读取标准错误失败。"))?;
    termination?;
    if wait_failed {
        return Err(SandboxError::new(
            ErrorCode::Execution,
            "等待沙箱进程失败。",
        ));
    }
    if was_cancelled {
        return Err(SandboxError::new(
            ErrorCode::Execution,
            "命令已取消，受限进程树已终止。",
        ));
    }
    let mut error = String::from_utf8_lossy(&err).into_owned();
    if timed_out {
        error.push_str("\n命令超时，受限进程树已终止。");
    }
    Ok(ExecResult {
        stdout: String::from_utf8_lossy(&out).into_owned(),
        stderr: error,
        exit_code: if timed_out { 124 } else { code as i64 },
        truncated: out_truncated || err_truncated,
    })
}
