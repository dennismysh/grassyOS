//! CHAIN.WASM: runs its command line through call 32, for the kernel tests.
//!
//! CHAIN 0 name args runs a program, CHAIN 1 line a shell command line. It
//! keeps CHAIN.LOG open meanwhile, writing a line before and one after, and
//! ends by showing the result as [code].
#![no_std]

use grassy_rt::{args, call, exec, shell, syscall, write};

fn log(handle: i32, text: &[u8]) {
    syscall(call::WRITE, handle, text.as_ptr() as i32, text.len() as i32, 0);
}

#[no_mangle]
pub extern "C" fn _start() {
    let mut buf = [0u8; 256];
    let n = core::cmp::min(args(&mut buf) as usize, buf.len());
    let name = b"CHAIN.LOG";
    let handle = syscall(call::CREATE, name.as_ptr() as i32, name.len() as i32, 0, 0) as i32;
    log(handle, b"before\r\n");
    let line = &buf[core::cmp::min(2, n)..n];
    let code = if buf[0] == b'0' { exec(line) } else { shell(line) };
    log(handle, b"after\r\n");
    syscall(call::CLOSE, handle, 0, 0, 0);

    let shown = code.unsigned_abs() as u32;
    let sign: &[u8] = if code < 0 { b"[-" } else { b"[" };
    write(sign);
    write(&[b'0' + (shown / 100 % 10) as u8, b'0' + (shown / 10 % 10) as u8, b'0' + (shown % 10) as u8]);
    write(b"]\r\n");
}
