//! SPIN.WASM: prints one line, then loops until Ctrl-C stops it. Used to
//! test that the shell can interrupt a running program.
#![no_std]

use grassy_rt::write;

#[no_mangle]
pub extern "C" fn _start() {
    write(b"Spinning. Press Ctrl-C to stop.\r\n");
    let mut n: u64 = 0;
    loop {
        n = n.wrapping_add(1);
        core::hint::black_box(n);
    }
}
