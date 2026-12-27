//! FIND.WASM: writes the lines that contain a text.
//!
//! FIND "text" [/I] [/V] [/C]: /I ignores ASCII case, /V picks the lines
//! without the text, /C writes only how many there are. Ends with code 0 if
//! any line was picked, 1 if none was, and 2 for a bad command line.
#![no_std]

use grassy_rt::{args, exit, read_line, write};

static mut LINE: [u8; 65536] = [0; 65536];

fn usage() -> ! {
    write(b"Usage: FIND \"text\" [/I] [/V] [/C] < file\r\n");
    exit(2)
}

fn contains(line: &[u8], text: &[u8], any_case: bool) -> bool {
    line.windows(text.len())
        .any(|w| if any_case { w.eq_ignore_ascii_case(text) } else { w == text })
}

fn write_number(mut n: u32) {
    let mut digits = [0u8; 10];
    let mut at = digits.len();
    loop {
        at -= 1;
        digits[at] = b'0' + (n % 10) as u8;
        n /= 10;
        if n == 0 {
            break;
        }
    }
    write(&digits[at..]);
    write(b"\r\n");
}

#[no_mangle]
pub extern "C" fn _start() {
    let mut buf = [0u8; 512];
    let n = args(&mut buf) as usize;
    if n < 3 || n > buf.len() || buf[0] != b'"' {
        usage();
    }
    let rest = &buf[1..n];
    let Some(quote) = rest.iter().position(|&b| b == b'"') else { usage() };
    let text = &rest[..quote];
    if text.is_empty() {
        usage();
    }

    let (mut any_case, mut without, mut count_only) = (false, false, false);
    for option in rest[quote + 1..].split(|&b| b == b' ').filter(|o| !o.is_empty()) {
        match option {
            b"/I" | b"/i" => any_case = true,
            b"/V" | b"/v" => without = true,
            b"/C" | b"/c" => count_only = true,
            _ => usage(),
        }
    }

    let buffer = unsafe { &mut *core::ptr::addr_of_mut!(LINE) };
    let mut count = 0;
    loop {
        let n = read_line(buffer);
        if n < 0 {
            break;
        }
        let line = &buffer[..n as usize];
        if contains(line, text, any_case) != without {
            count += 1;
            if !count_only && (write(line) < 0 || write(b"\r\n") < 0) {
                exit(2);
            }
        }
    }
    if count_only {
        write_number(count);
    }
    exit(if count > 0 { 0 } else { 1 });
}
