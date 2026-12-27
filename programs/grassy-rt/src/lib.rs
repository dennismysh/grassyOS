//! The grassyOS program library.
//!
//! A grassyOS program is a WebAssembly module that imports one function,
//! `grassy.syscall`, exports its memory as `memory`, and exports `_start`.
//! This crate wraps the call numbers from the spec's system call table.
//! Results of zero or more mean success; negative results are error codes.
#![no_std]

#[link(wasm_import_module = "grassy")]
extern "C" {
    #[link_name = "syscall"]
    fn raw_syscall(n: i32, a: i32, b: i32, c: i32, d: i32) -> i64;
}

/// Call the kernel directly.
#[inline]
pub fn syscall(n: i32, a: i32, b: i32, c: i32, d: i32) -> i64 {
    unsafe { raw_syscall(n, a, b, c, d) }
}

pub mod call {
    pub const EXIT: i32 = 0;
    pub const CON_READ: i32 = 1;
    pub const CON_WRITE: i32 = 2;
    pub const CON_LINE: i32 = 3;
    pub const CON_STATUS: i32 = 4;
    pub const VERSION: i32 = 5;
    pub const AUX: i32 = 6;
    pub const PRINT: i32 = 7;
    pub const OPEN: i32 = 16;
    pub const CLOSE: i32 = 17;
    pub const CREATE: i32 = 18;
    pub const READ: i32 = 19;
    pub const WRITE: i32 = 20;
    pub const SEEK: i32 = 21;
    pub const DELETE: i32 = 22;
    pub const ARGS: i32 = 31;
}

/// End the program with a status code. Does not return.
pub fn exit(code: i32) -> ! {
    syscall(call::EXIT, code, 0, 0, 0);
    // The kernel stops the program inside the call above.
    loop {}
}

/// Write bytes to the console.
pub fn write(bytes: &[u8]) -> i64 {
    syscall(call::CON_WRITE, bytes.as_ptr() as i32, bytes.len() as i32, 0, 0)
}

/// Read an edited line from the console into `buf`. Returns its length.
pub fn read_line(buf: &mut [u8]) -> i64 {
    syscall(call::CON_LINE, buf.as_mut_ptr() as i32, buf.len() as i32, 0, 0)
}

/// Copy the program's command line into `buf`. Returns the full length,
/// which can be more than `buf` holds.
pub fn args(buf: &mut [u8]) -> i64 {
    syscall(call::ARGS, buf.as_mut_ptr() as i32, buf.len() as i32, 0, 0)
}

/// Kernel version as major * 65536 + minor.
pub fn version() -> i64 {
    syscall(call::VERSION, 0, 0, 0, 0)
}

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    exit(255)
}
