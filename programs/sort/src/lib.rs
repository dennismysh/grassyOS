//! SORT.WASM: reads lines and writes them in order, ignoring ASCII case.
//! SORT /R writes them in reverse.
#![no_std]

use core::arch::wasm32::{memory_grow, memory_size};
use core::cmp::Ordering;
use grassy_rt::{args, exit, read_line, write};

const PAGE: usize = 65536;

/// Make sure memory reaches `end`. The kernel stops the program if it can't.
fn reserve(end: usize) {
    let have = memory_size(0) * PAGE;
    if end > have {
        memory_grow(0, (end - have).div_ceil(PAGE));
    }
}

fn compare(a: &[u8], b: &[u8]) -> Ordering {
    let (x, y) = (a.iter().map(u8::to_ascii_uppercase), b.iter().map(u8::to_ascii_uppercase));
    x.cmp(y).then_with(|| a.cmp(b))
}

#[no_mangle]
pub extern "C" fn _start() {
    let mut option = [0u8; 8];
    let n = args(&mut option);
    let reverse = n == 2 && option[..2].eq_ignore_ascii_case(b"/R");
    if n > 0 && !reverse {
        write(b"Usage: SORT [/R] < file\r\n");
        exit(2);
    }

    // The text fills memory from its present end up, one line after another.
    // Each line's length goes in front of it, padded to 4 bytes.
    let start = memory_size(0) * PAGE;
    let mut end = start;
    let mut count = 0;
    loop {
        reserve(end + 4 + PAGE);
        let room = unsafe { core::slice::from_raw_parts_mut((end + 4) as *mut u8, PAGE) };
        let n = read_line(room);
        if n < 0 {
            break;
        }
        unsafe { *(end as *mut u32) = n as u32 };
        end += 4 + (n as usize).next_multiple_of(4);
        count += 1;
    }

    // Then a list of the lines, which is what gets sorted.
    reserve(end + count * core::mem::size_of::<&[u8]>());
    let mut at = start;
    for i in 0..count {
        unsafe {
            let n = *(at as *const u32) as usize;
            (end as *mut &[u8]).add(i).write(core::slice::from_raw_parts((at + 4) as *const u8, n));
            at += 4 + n.next_multiple_of(4);
        }
    }
    let lines = unsafe { core::slice::from_raw_parts_mut(end as *mut &[u8], count) };
    lines.sort_unstable_by(|a, b| if reverse { compare(b, a) } else { compare(a, b) });

    for line in lines.iter() {
        if write(line) < 0 || write(b"\r\n") < 0 {
            exit(1);
        }
    }
}
