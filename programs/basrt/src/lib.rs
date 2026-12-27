//! The run-time library of compiled BASIC programs.
//!
//! The BASIC compiler copies this whole module into every program it writes
//! and adds the program's own functions, which call the exports here by
//! number. The export names are the contract between the two.
//!
//! A string is a pointer to a 4-byte length and its bytes; 0 is the empty
//! string. A variable owns its string. The result of an expression is a
//! temporary, kept on one list, and the compiled code frees back to a mark
//! at the end of each statement, so nothing is ever collected.
#![no_std]
#![allow(clippy::missing_safety_doc)]
extern crate alloc;

mod arrays;
mod io;
mod maths;
mod numbers;
mod strings;

use core::cell::UnsafeCell;
use grassy_rt::{syscall, write};

/// A variable for a program with one thread.
pub struct Cell<T>(UnsafeCell<T>);
unsafe impl<T> Sync for Cell<T> {}

impl<T> Cell<T> {
    pub const fn new(v: T) -> Self {
        Cell(UnsafeCell::new(v))
    }

    /// The caller must not hold two of these to the same variable at once.
    #[allow(clippy::mut_from_ref)]
    pub fn get(&self) -> &mut T {
        unsafe { &mut *self.0.get() }
    }
}

/// The source line being run. Compiled code stores it before anything that
/// can fail, for the error message.
#[no_mangle]
pub static mut LINE: u32 = 0;

/// Stop the program with a message.
pub fn fail(message: &str) -> ! {
    io::finish();
    let line = unsafe { LINE };
    let mut digits = [0u8; 10];
    let mut at = digits.len();
    let mut n = line;
    loop {
        at -= 1;
        digits[at] = b'0' + (n % 10) as u8;
        n /= 10;
        if n == 0 {
            break;
        }
    }
    if io::column() > 0 {
        write(b"\r\n");
    }
    write(message.as_bytes());
    write(b" in line ");
    write(&digits[at..]);
    write(b"\r\n");
    grassy_rt::exit(1)
}

/// END: flush and close everything, then stop.
#[no_mangle]
pub extern "C" fn halt() {
    io::finish();
    grassy_rt::exit(0)
}

#[no_mangle]
pub extern "C" fn no_return_value() {
    fail("RETURN without GOSUB")
}

static GOSUBS: Cell<alloc::vec::Vec<u32>> = Cell::new(alloc::vec::Vec::new());

#[no_mangle]
pub extern "C" fn g_depth() -> u32 {
    GOSUBS.get().len() as u32
}

#[no_mangle]
pub extern "C" fn g_push(block: u32) {
    if GOSUBS.get().len() >= 10_000 {
        fail("Too many GOSUBs without RETURN");
    }
    GOSUBS.get().push(block);
}

/// Where RETURN goes. `base` is the depth when this SUB began, so a RETURN
/// cannot leave it.
#[no_mangle]
pub extern "C" fn g_pop(base: u32) -> u32 {
    if g_depth() <= base {
        no_return_value();
    }
    GOSUBS.get().pop().unwrap_or(0)
}

/// Forget the GOSUBs a SUB left behind when it ended.
#[no_mangle]
pub extern "C" fn g_drop(base: u32) {
    GOSUBS.get().truncate(base as usize);
}

#[no_mangle]
pub extern "C" fn peek(at: f64) -> f64 {
    if !(at >= 0.0 && at < memory_bytes()) {
        fail("Bad address");
    }
    unsafe { *(at as usize as *const u8) as f64 }
}

#[no_mangle]
pub extern "C" fn poke(at: f64, value: f64) {
    if !(at >= 0.0 && at < memory_bytes()) {
        fail("Bad address");
    }
    unsafe { *(at as usize as *mut u8) = value as i64 as u8 }
}

fn memory_bytes() -> f64 {
    core::arch::wasm32::memory_size(0) as f64 * 65536.0
}

/// SYS(n, a, b, c, d): any kernel call.
#[no_mangle]
pub extern "C" fn sys(n: f64, a: f64, b: f64, c: f64, d: f64) -> f64 {
    let i = |x: f64| x as i64 as i32;
    syscall(i(n), i(a), i(b), i(c), i(d)) as f64
}
