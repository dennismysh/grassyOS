//! HELLO.WASM: the first grassyOS program. Prints a greeting, the kernel
//! version and whatever followed its name on the command line.
#![no_std]

use grassy_rt::{args, version, write};

#[no_mangle]
pub extern "C" fn _start() {
    write(b"Hello from grassyOS!\r\n");

    let v = version();
    let mut line = *b"Kernel version 0.0\r\n";
    line[15] = b'0' + ((v >> 16) % 10) as u8;
    line[17] = b'0' + ((v & 0xFFFF) % 10) as u8;
    write(&line);

    let mut buf = [0u8; 128];
    let n = args(&mut buf);
    if n > 0 {
        let shown = core::cmp::min(n as usize, buf.len());
        write(b"You typed: ");
        write(&buf[..shown]);
        write(b"\r\n");
    }
}
