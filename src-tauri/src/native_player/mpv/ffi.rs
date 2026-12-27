//! 只声明实际使用的 libmpv 2 C ABI；不链接、下载或分发二进制。
//! 动态加载不代表获得再分发许可，打包前须另审所选构建及其依赖。

use super::stream::StreamInfo;
use libloading::Library;
use std::ffi::{c_char, c_int, c_ulong, c_void};
use std::sync::OnceLock;

pub(super) type Ptr = *mut c_void;
pub(super) type Open = unsafe extern "C" fn(Ptr, *mut c_char, *mut StreamInfo) -> c_int;
pub(super) type Wake = unsafe extern "C" fn(Ptr);

#[repr(C)]
pub(super) struct Param {
    pub kind: c_int,
    pub data: Ptr,
}

#[repr(C)]
pub(super) struct Event {
    pub id: c_int,
    _error: c_int,
    _reply: u64,
    pub data: Ptr,
}

pub(super) const FLAG: c_int = 3;
pub(super) const DOUBLE: c_int = 5;

// 函数指针只从该库取出。库随进程常驻，早于会话初始化，晚于所有回调。
pub(super) struct Api {
    _library: Library,
    pub create: unsafe extern "C" fn() -> Ptr,
    pub option: unsafe extern "C" fn(Ptr, *const c_char, *const c_char) -> c_int,
    pub init: unsafe extern "C" fn(Ptr) -> c_int,
    pub terminate: unsafe extern "C" fn(Ptr),
    pub command: unsafe extern "C" fn(Ptr, *const *const c_char) -> c_int,
    pub set: unsafe extern "C" fn(Ptr, *const c_char, c_int, Ptr) -> c_int,
    pub get: unsafe extern "C" fn(Ptr, *const c_char, c_int, Ptr) -> c_int,
    pub get_string: unsafe extern "C" fn(Ptr, *const c_char) -> *mut c_char,
    pub set_string: unsafe extern "C" fn(Ptr, *const c_char, *const c_char) -> c_int,
    pub free: unsafe extern "C" fn(Ptr),
    pub wait: unsafe extern "C" fn(Ptr, f64) -> *const Event,
    pub register: unsafe extern "C" fn(Ptr, *const c_char, Ptr, Open) -> c_int,
    pub render_create: unsafe extern "C" fn(*mut Ptr, Ptr, *mut Param) -> c_int,
    pub on_update: unsafe extern "C" fn(Ptr, Option<Wake>, Ptr),
    pub update: unsafe extern "C" fn(Ptr) -> u64,
    pub render: unsafe extern "C" fn(Ptr, *mut Param) -> c_int,
    pub render_free: unsafe extern "C" fn(Ptr),
}

pub(super) fn api() -> Result<&'static Api, ()> {
    static API: OnceLock<Option<Api>> = OnceLock::new();
    API.get_or_init(|| load().and_then(bind)).as_ref().ok_or(())
}

fn bind(lib: Library) -> Option<Api> {
    // SAFETY: 只接受固定路径、版本化库名。先核对 client.h 的 unsigned long
    // 主版本，再按 client.h、stream_cb.h、render.h 的符号和参数类型绑定。
    unsafe {
        let version = lib
            .get::<unsafe extern "C" fn() -> c_ulong>(b"mpv_client_api_version\0")
            .ok()?;
        if version() >> 16 != 2 {
            return None;
        }
        Some(Api {
            create: *lib.get(b"mpv_create\0").ok()?,
            option: *lib.get(b"mpv_set_option_string\0").ok()?,
            init: *lib.get(b"mpv_initialize\0").ok()?,
            terminate: *lib.get(b"mpv_terminate_destroy\0").ok()?,
            command: *lib.get(b"mpv_command\0").ok()?,
            set: *lib.get(b"mpv_set_property\0").ok()?,
            get: *lib.get(b"mpv_get_property\0").ok()?,
            get_string: *lib.get(b"mpv_get_property_string\0").ok()?,
            set_string: *lib.get(b"mpv_set_property_string\0").ok()?,
            free: *lib.get(b"mpv_free\0").ok()?,
            wait: *lib.get(b"mpv_wait_event\0").ok()?,
            register: *lib.get(b"mpv_stream_cb_add_ro\0").ok()?,
            render_create: *lib.get(b"mpv_render_context_create\0").ok()?,
            on_update: *lib.get(b"mpv_render_context_set_update_callback\0").ok()?,
            update: *lib.get(b"mpv_render_context_update\0").ok()?,
            render: *lib.get(b"mpv_render_context_render\0").ok()?,
            render_free: *lib.get(b"mpv_render_context_free\0").ok()?,
            _library: lib,
        })
    }
}

#[cfg(unix)]
fn load() -> Option<Library> {
    use std::os::unix::fs::MetadataExt;
    use std::path::Path;

    #[cfg(target_os = "macos")]
    let candidates = [
        "/opt/homebrew/lib/libmpv.2.dylib",
        "/usr/local/lib/libmpv.2.dylib",
        "/Library/Frameworks/libmpv.2.dylib",
    ];
    #[cfg(not(target_os = "macos"))]
    let candidates = [
        "/usr/lib/x86_64-linux-gnu/libmpv.so.2",
        "/usr/lib/aarch64-linux-gnu/libmpv.so.2",
        "/usr/lib/arm-linux-gnueabihf/libmpv.so.2",
        "/usr/lib/i386-linux-gnu/libmpv.so.2",
        "/usr/lib64/libmpv.so.2",
        "/usr/lib/libmpv.so.2",
        "/usr/local/lib/libmpv.so.2",
    ];

    candidates.iter().find_map(|candidate| {
        let path = Path::new(candidate);
        let real = path.canonicalize().ok()?;
        // 允许系统包的版本软链，但不跟到其他目录或可由普通用户替换的文件。
        if !real.is_file()
            || !real.starts_with(path.parent()?)
            || !real.ancestors().all(|p| {
                p.metadata()
                    .is_ok_and(|m| m.uid() == 0 && m.mode() & 0o022 == 0)
            })
        {
            return None;
        }
        // SAFETY: 只传上面已解析的受保护绝对路径，不走裸库名搜索。
        unsafe { Library::new(real).ok() }
    })
}

#[cfg(windows)]
fn load() -> Option<Library> {
    use std::os::windows::fs::MetadataExt;
    use std::path::PathBuf;
    use winreg::{enums::HKEY_LOCAL_MACHINE, RegKey};

    let key = RegKey::predef(HKEY_LOCAL_MACHINE)
        .open_subkey(r"SOFTWARE\Microsoft\Windows\CurrentVersion")
        .ok()?;
    let root: String = key.get_value("ProgramFilesDir").ok()?;
    let dir = PathBuf::from(root).join("mpv");
    if !dir.is_absolute() || dir.to_string_lossy().starts_with(r"\\") {
        return None;
    }
    ["libmpv-2.dll", "mpv-2.dll"].iter().find_map(|name| {
        let path = dir.join(name);
        if !path.is_file()
            || path.ancestors().any(|p| {
                !p.symlink_metadata()
                    .is_ok_and(|m| m.file_attributes() & 0x400 == 0)
            })
        {
            return None;
        }
        // SAFETY: 仅机器级安装路径；依赖限 DLL_LOAD_DIR 和 SYSTEM32。
        unsafe {
            libloading::os::windows::Library::load_with_flags(&path, 0x100 | 0x800)
                .ok()
                .map(Library::from)
        }
    })
}
