//! LSPosed API 102 Native Hook library (Rust, zero external crates).
//!
//! ABI matches official LSPosed Native Hook specification:
//!   typedef int (*HookFunType)(void *func, void *replace, void **backup);
//!   typedef int (*UnhookFunType)(void *func);
//!   typedef void (*NativeOnModuleLoaded)(const char *name, void *handle);
//!   typedef struct { uint32_t version; HookFunType hook_func; UnhookFunType unhook_func; } NativeAPIEntries;
//!
//! Hot-path invariants (rust-perf-workflow):
//! - Zero heap allocations in `native_init`, `hooked_socket`, `hooked_connect`, and `on_library_loaded`.
//! - `hooked_connect` skips AF_UNIX/AF_NETLINK and IPv4/IPv6/IPv4-mapped loopback (protects BiliPureCDN BTR)
//!   before issuing any `setsockopt` syscall.

use core::ffi::{c_char, c_int, c_uint, c_void, CStr};
use core::mem::size_of;
use core::ptr;
use core::sync::atomic::{AtomicPtr, Ordering};
use std::fs::File;
use std::io::Read;

pub type HookFunType = unsafe extern "C" fn(
    func: *mut c_void,
    replace: *mut c_void,
    backup: *mut *mut c_void,
) -> c_int;
pub type UnhookFunType = unsafe extern "C" fn(func: *mut c_void) -> c_int;
pub type NativeOnModuleLoaded = unsafe extern "C" fn(name: *const c_char, handle: *mut c_void);

#[repr(C)]
pub struct NativeAPIEntries {
    pub version: u32,
    pub hook_func: Option<HookFunType>,
    pub unhook_func: Option<UnhookFunType>,
}

const AF_INET: c_int = 2;
const AF_INET6: c_int = 10;
const SOCK_TYPE_MASK: c_int = 0x0f;
const SOCK_STREAM: c_int = 1;
const SOCK_DGRAM: c_int = 2;
const SOL_SOCKET: c_int = 1;
const SO_SNDBUF: c_int = 7;
const SO_RCVBUF: c_int = 8;
const IPPROTO_TCP: c_int = 6;
const TCP_NODELAY: c_int = 1;
const TCP_QUICKACK: c_int = 12;
const VIDEO_SOCK_BUF_BYTES: c_int = 4 * 1024 * 1024;

#[repr(C)]
struct SockAddr {
    sa_family: u16,
    sa_data: [u8; 14],
}

#[repr(C)]
struct SockAddrIn {
    sin_family: u16,
    sin_port: u16,
    sin_addr: u32,
    sin_zero: [u8; 8],
}

#[repr(C)]
struct SockAddrIn6 {
    sin6_family: u16,
    sin6_port: u16,
    sin6_flowinfo: u32,
    sin6_addr: [u8; 16],
    sin6_scope_id: u32,
}

type SocketFn = unsafe extern "C" fn(domain: c_int, sock_type: c_int, protocol: c_int) -> c_int;
type ConnectFn =
    unsafe extern "C" fn(sockfd: c_int, addr: *const SockAddr, addrlen: c_uint) -> c_int;

static ORIG_SOCKET: AtomicPtr<c_void> = AtomicPtr::new(ptr::null_mut());
static ORIG_CONNECT: AtomicPtr<c_void> = AtomicPtr::new(ptr::null_mut());

#[cfg(target_os = "android")]
extern "C" {
    fn socket(domain: c_int, sock_type: c_int, protocol: c_int) -> c_int;
    fn connect(sockfd: c_int, addr: *const SockAddr, addrlen: c_uint) -> c_int;
    fn setsockopt(
        sockfd: c_int,
        level: c_int,
        optname: c_int,
        optval: *const c_void,
        optlen: c_uint,
    ) -> c_int;
    fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
}

#[cfg(target_os = "android")]
#[inline]
unsafe fn setsockopt_int(fd: c_int, level: c_int, optname: c_int, val: c_int) {
    setsockopt(
        fd,
        level,
        optname,
        (&val as *const c_int) as *const c_void,
        size_of::<c_int>() as c_uint,
    );
}

#[cfg(target_os = "android")]
fn log_info(msg: &CStr) {
    unsafe {
        __android_log_write(4, b"VBB_Native\0".as_ptr() as *const c_char, msg.as_ptr());
    }
}

#[cfg(not(target_os = "android"))]
fn log_info(_msg: &CStr) {}

/// Zero-allocation satellite process check (eliminates per-suffix `format!` heap allocs).
fn is_satellite_process(cmdline: &[u8]) -> bool {
    const SKIP: &[&[u8]] = &[
        b":push",
        b":pushservice",
        b":channel",
        b":crash",
        b":widget",
        b":sandboxed_process",
        b":privileged_process",
    ];
    let Some(colon_pos) = cmdline.iter().position(|&b| b == b':') else {
        return false;
    };
    let suffix = &cmdline[colon_pos..];
    SKIP.iter().any(|&tag| {
        suffix == tag
            || (suffix.starts_with(tag)
                && matches!(suffix.get(tag.len()), Some(b':') | Some(b'0'..=b'9')))
    })
}

#[inline]
fn parse_proc_cmdline(raw: &[u8]) -> &[u8] {
    let end = raw.iter().position(|&b| b == 0).unwrap_or(raw.len());
    &raw[..end]
}

/// Returns true ONLY for external AF_INET/AF_INET6 addresses.
/// Rejects AF_UNIX/AF_NETLINK (avoids wasted setsockopt syscalls) and 127.0.0.0/8, ::1, ::ffff:127.0.0.0/8.
#[inline]
fn is_external_inet_addr(addr: *const SockAddr, addrlen: c_uint) -> bool {
    if addr.is_null() || (addrlen as usize) < size_of::<u16>() {
        return false;
    }
    let family = unsafe { (*addr).sa_family } as c_int;
    if family == AF_INET && (addrlen as usize) >= size_of::<SockAddrIn>() {
        let sin = unsafe { &*(addr as *const SockAddrIn) };
        let ip = u32::from_be(sin.sin_addr);
        return (ip >> 24) != 127 && ip != 0;
    }
    if family == AF_INET6 && (addrlen as usize) >= size_of::<SockAddrIn6>() {
        let a = unsafe { &(*(addr as *const SockAddrIn6)).sin6_addr };
        let is_v6_loopback = *a == [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
        let is_v4_mapped_loopback =
            a[..12] == [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff] && a[12] == 127;
        return !is_v6_loopback && !is_v4_mapped_loopback;
    }
    false
}

#[inline]
fn should_tune_socket(domain: c_int, sock_type: c_int) -> bool {
    let base_type = sock_type & SOCK_TYPE_MASK;
    (domain == AF_INET || domain == AF_INET6)
        && (base_type == SOCK_STREAM || base_type == SOCK_DGRAM)
}

#[inline]
fn contains_bytes(haystack: &[u8], needle: &[u8]) -> bool {
    haystack.windows(needle.len()).any(|w| w == needle)
}

#[cfg(target_os = "android")]
unsafe extern "C" fn hooked_socket(domain: c_int, sock_type: c_int, protocol: c_int) -> c_int {
    let orig_ptr = ORIG_SOCKET.load(Ordering::Acquire);
    if orig_ptr.is_null() {
        return -1;
    }
    let orig: SocketFn = core::mem::transmute(orig_ptr);
    let fd = orig(domain, sock_type, protocol);
    if fd >= 0 && should_tune_socket(domain, sock_type) {
        setsockopt_int(fd, SOL_SOCKET, SO_RCVBUF, VIDEO_SOCK_BUF_BYTES);
        setsockopt_int(fd, SOL_SOCKET, SO_SNDBUF, VIDEO_SOCK_BUF_BYTES);
        if (sock_type & SOCK_TYPE_MASK) == SOCK_STREAM {
            setsockopt_int(fd, IPPROTO_TCP, TCP_NODELAY, 1);
        }
    }
    fd
}

#[cfg(target_os = "android")]
unsafe extern "C" fn hooked_connect(
    sockfd: c_int,
    addr: *const SockAddr,
    addrlen: c_uint,
) -> c_int {
    let orig_ptr = ORIG_CONNECT.load(Ordering::Acquire);
    if orig_ptr.is_null() {
        return -1;
    }
    let orig: ConnectFn = core::mem::transmute(orig_ptr);
    let ret = orig(sockfd, addr, addrlen);
    if sockfd >= 0 && is_external_inet_addr(addr, addrlen) {
        setsockopt_int(sockfd, IPPROTO_TCP, TCP_QUICKACK, 1);
    }
    ret
}

unsafe extern "C" fn on_library_loaded(name: *const c_char, _handle: *mut c_void) {
    if name.is_null() {
        return;
    }
    let bytes = CStr::from_ptr(name).to_bytes();
    if contains_bytes(bytes, b"libmonochrome")
        || contains_bytes(bytes, b"libwebviewchromium")
        || contains_bytes(bytes, b"libmsedge")
    {
        log_info(c"Observed Chromium/WebView native library load");
    }
}

#[no_mangle]
pub unsafe extern "C" fn native_init(
    entries: *const NativeAPIEntries,
) -> Option<NativeOnModuleLoaded> {
    if entries.is_null() {
        return None;
    }
    let hook_fn = (*entries).hook_func?;

    // Stack-buffered read of /proc/self/cmdline: zero heap allocation on module init.
    if let Ok(mut f) = File::open("/proc/self/cmdline") {
        let mut buf = [0u8; 256];
        if let Ok(n) = f.read(&mut buf) {
            let proc_name = parse_proc_cmdline(&buf[..n]);
            if is_satellite_process(proc_name) || proc_name == b"io.github.bilipurecdn" {
                return None;
            }
        }
    }

    #[cfg(target_os = "android")]
    {
        let mut orig_sock: *mut c_void = ptr::null_mut();
        if hook_fn(socket as *mut c_void, hooked_socket as *mut c_void, &mut orig_sock) == 0
            && !orig_sock.is_null()
        {
            ORIG_SOCKET.store(orig_sock, Ordering::Release);
            log_info(c"Hooked libc socket()");
        }

        let mut orig_conn: *mut c_void = ptr::null_mut();
        if hook_fn(connect as *mut c_void, hooked_connect as *mut c_void, &mut orig_conn) == 0
            && !orig_conn.is_null()
        {
            ORIG_CONNECT.store(orig_conn, Ordering::Release);
            log_info(c"Hooked libc connect()");
        }
    }

    #[cfg(not(target_os = "android"))]
    let _ = hook_fn;

    Some(on_library_loaded)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    #[test]
    fn abi_and_satellite_checks_zero_alloc() {
        assert!(size_of::<NativeAPIEntries>() >= size_of::<u32>() + 2 * size_of::<usize>());
        assert!(is_satellite_process(b"tv.danmaku.bili:pushservice"));
        assert!(is_satellite_process(b"com.microsoft.emmx:sandboxed_process0"));
        assert!(!is_satellite_process(b"tv.danmaku.bili"));
        assert!(!is_satellite_process(b"com.microsoft.emmx"));
    }

    #[test]
    fn external_inet_filter_blocks_unix_and_all_loopbacks() {
        let unix = SockAddr { sa_family: 1, sa_data: [0; 14] };
        assert!(!is_external_inet_addr(&unix, size_of::<SockAddr>() as c_uint));

        let v4_loop = SockAddrIn {
            sin_family: AF_INET as u16,
            sin_port: 43087u16.to_be(),
            sin_addr: 0x7f00_0001u32.to_be(),
            sin_zero: [0; 8],
        };
        assert!(!is_external_inet_addr((&v4_loop as *const SockAddrIn).cast(), size_of::<SockAddrIn>() as c_uint));

        let v4_mapped_loop = SockAddrIn6 {
            sin6_family: AF_INET6 as u16,
            sin6_port: 43087u16.to_be(),
            sin6_flowinfo: 0,
            sin6_addr: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 127, 0, 0, 1],
            sin6_scope_id: 0,
        };
        assert!(!is_external_inet_addr((&v4_mapped_loop as *const SockAddrIn6).cast(), size_of::<SockAddrIn6>() as c_uint));

        let external = SockAddrIn {
            sin_family: AF_INET as u16,
            sin_port: 443u16.to_be(),
            sin_addr: 0x0808_0808u32.to_be(),
            sin_zero: [0; 8],
        };
        assert!(is_external_inet_addr((&external as *const SockAddrIn).cast(), size_of::<SockAddrIn>() as c_uint));
    }

    #[test]
    fn hot_path_microbench_fidelity() {
        let external = SockAddrIn {
            sin_family: AF_INET as u16,
            sin_port: 443u16.to_be(),
            sin_addr: 0x0808_0808u32.to_be(),
            sin_zero: [0; 8],
        };
        let ptr = (&external as *const SockAddrIn).cast::<SockAddr>();
        let len = size_of::<SockAddrIn>() as c_uint;
        let t0 = Instant::now();
        let mut hits = 0usize;
        for _ in 0..100_000 {
            if is_external_inet_addr(ptr, len) && should_tune_socket(AF_INET, SOCK_STREAM) {
                hits += 1;
            }
        }
        assert_eq!(hits, 100_000);
        println!("vbb_native hot-path 100k checks: {:?}", t0.elapsed());
    }
}
