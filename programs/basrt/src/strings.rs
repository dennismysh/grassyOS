//! Strings, and the list of temporaries.
use crate::{fail, numbers, Cell};
use alloc::alloc::{alloc, dealloc, Layout};

pub type Str = *mut u32;

/// Before each string: the next temporary, and the block's size.
const HEAD: usize = 8;

static TEMPS: Cell<Str> = Cell::new(core::ptr::null_mut());

pub fn bytes<'a>(s: Str) -> &'a [u8] {
    if s.is_null() {
        return &[];
    }
    unsafe { core::slice::from_raw_parts(s.add(1) as *const u8, *s as usize) }
}

fn body<'a>(s: Str) -> &'a mut [u8] {
    if s.is_null() {
        return &mut [];
    }
    unsafe { core::slice::from_raw_parts_mut(s.add(1) as *mut u8, *s as usize) }
}

fn next(s: Str) -> &'static mut Str {
    unsafe { &mut *(s.sub(2) as *mut Str) }
}

/// A string no list knows about, with room for `len` bytes.
fn new(len: usize) -> Str {
    if len == 0 {
        return core::ptr::null_mut();
    }
    unsafe {
        let size = HEAD + 4 + len;
        let block = alloc(Layout::from_size_align_unchecked(size, 4)) as *mut u32;
        if block.is_null() {
            fail("Out of memory");
        }
        *block = 0;
        *block.add(1) = size as u32;
        *block.add(2) = len as u32;
        block.add(2)
    }
}

/// Free a string a variable owned.
#[no_mangle]
pub extern "C" fn s_drop(s: Str) {
    if !s.is_null() {
        unsafe {
            let block = s.sub(2);
            dealloc(block as *mut u8, Layout::from_size_align_unchecked(*block.add(1) as usize, 4));
        }
    }
}

/// Put a string on the list of temporaries: how a FUNCTION hands back its
/// result.
#[no_mangle]
pub extern "C" fn s_give(s: Str) -> Str {
    if !s.is_null() {
        *next(s) = *TEMPS.get();
        *TEMPS.get() = s;
    }
    s
}

pub fn temp(len: usize) -> (Str, &'static mut [u8]) {
    let s = s_give(new(len));
    (s, body(s))
}

pub fn temp_from(b: &[u8]) -> Str {
    let (s, to) = temp(b.len());
    to.copy_from_slice(b);
    s
}

#[no_mangle]
pub extern "C" fn s_mark() -> Str {
    *TEMPS.get()
}

/// Free the temporaries made since the mark.
#[no_mangle]
pub extern "C" fn s_free(mark: Str) {
    let head = TEMPS.get();
    while *head != mark && !head.is_null() {
        let s = *head;
        *head = *next(s);
        s_drop(s);
    }
}

/// Assign: free the variable's old string and return its new one. The newest
/// temporary is taken over; anything else is copied.
#[no_mangle]
pub extern "C" fn s_set(old: Str, value: Str) -> Str {
    let new = if value.is_null() {
        value
    } else if value == *TEMPS.get() {
        *TEMPS.get() = *next(value);
        value
    } else {
        let s = new(bytes(value).len());
        body(s).copy_from_slice(bytes(value));
        s
    };
    s_drop(old);
    new
}

/// An i32 length or position from a BASIC number.
fn count(n: f64) -> usize {
    if n.is_nan() || n < 0.0 {
        fail("Bad length or position");
    }
    n as u32 as usize
}

#[no_mangle]
pub extern "C" fn s_cat(a: Str, b: Str) -> Str {
    let (x, y) = (bytes(a), bytes(b));
    let (s, to) = temp(x.len() + y.len());
    to[..x.len()].copy_from_slice(x);
    to[x.len()..].copy_from_slice(y);
    s
}

/// Below, at or above zero as a is before, the same as or after b.
#[no_mangle]
pub extern "C" fn s_cmp(a: Str, b: Str) -> i32 {
    bytes(a).cmp(bytes(b)) as i32
}

#[no_mangle]
pub extern "C" fn s_len(s: Str) -> f64 {
    bytes(s).len() as f64
}

#[no_mangle]
pub extern "C" fn s_asc(s: Str) -> f64 {
    match bytes(s).first() {
        Some(b) => *b as f64,
        None => fail("ASC of an empty string"),
    }
}

#[no_mangle]
pub extern "C" fn s_chr(n: f64) -> Str {
    if !(0.0..256.0).contains(&n) {
        fail("CHR$ needs 0 to 255");
    }
    temp_from(&[n as u8])
}

#[no_mangle]
pub extern "C" fn s_left(s: Str, n: f64) -> Str {
    let b = bytes(s);
    temp_from(&b[..count(n).min(b.len())])
}

#[no_mangle]
pub extern "C" fn s_right(s: Str, n: f64) -> Str {
    let b = bytes(s);
    temp_from(&b[b.len() - count(n).min(b.len())..])
}

#[no_mangle]
pub extern "C" fn s_mid(s: Str, start: f64, len: f64) -> Str {
    let b = bytes(s);
    let from = count(start);
    if from == 0 {
        fail("MID$ counts from 1");
    }
    let from = (from - 1).min(b.len());
    let len = count(len).min(b.len() - from);
    temp_from(&b[from..from + len])
}

#[no_mangle]
pub extern "C" fn s_instr(start: f64, s: Str, find: Str) -> f64 {
    let (b, f) = (bytes(s), bytes(find));
    let mut at = count(start).max(1) - 1;
    while at + f.len() <= b.len() {
        if &b[at..at + f.len()] == f {
            return at as f64 + 1.0;
        }
        at += 1;
    }
    0.0
}

#[no_mangle]
pub extern "C" fn s_upper(s: Str) -> Str {
    let t = temp_from(bytes(s));
    body(t).make_ascii_uppercase();
    t
}

#[no_mangle]
pub extern "C" fn s_lower(s: Str) -> Str {
    let t = temp_from(bytes(s));
    body(t).make_ascii_lowercase();
    t
}

/// Trim spaces: side 1 is the left, 2 the right, 3 both.
#[no_mangle]
pub extern "C" fn s_trim(s: Str, side: i32) -> Str {
    let mut b = bytes(s);
    if side & 1 != 0 {
        while let [b' ', rest @ ..] = b {
            b = rest;
        }
    }
    if side & 2 != 0 {
        while let [rest @ .., b' '] = b {
            b = rest;
        }
    }
    temp_from(b)
}

/// STRING$ and SPACE$: `n` copies of one byte.
#[no_mangle]
pub extern "C" fn s_fill(n: f64, byte: f64) -> Str {
    let (s, to) = temp(count(n));
    to.fill(byte as i64 as u8);
    s
}

#[no_mangle]
pub extern "C" fn s_val(s: Str) -> f64 {
    numbers::parse(bytes(s)).0
}

/// STR$: a space stands where a minus sign would.
#[no_mangle]
pub extern "C" fn s_str(n: f64) -> Str {
    let mut buf = [0u8; numbers::WIDTH];
    temp_from(numbers::format(n, &mut buf))
}

#[no_mangle]
pub extern "C" fn s_hex(n: f64) -> Str {
    let mut v = n as i64 as u64;
    // Small negative numbers show as 32 bits, the way the kernel sees them.
    if n < 0.0 && n >= -2_147_483_648.0 {
        v &= 0xFFFF_FFFF;
    }
    let mut buf = [0u8; 16];
    let mut at = buf.len();
    loop {
        at -= 1;
        buf[at] = b"0123456789ABCDEF"[(v & 15) as usize];
        v >>= 4;
        if v == 0 {
            return temp_from(&buf[at..]);
        }
    }
}

#[no_mangle]
pub extern "C" fn s_ptr(s: Str) -> f64 {
    if s.is_null() {
        0.0
    } else {
        (s as usize + 4) as f64
    }
}
