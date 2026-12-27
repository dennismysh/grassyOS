//! PRINT, INPUT, files, DATA and the keyboard.
use crate::strings::{bytes, temp_from, Str};
use crate::{fail, maths, numbers, Cell};
use alloc::vec::Vec;
use grassy_rt::{call, syscall, write};
use grassy_std::file;

// --------------------------------------------------------------- output

const FILES: usize = 9; // #1 to #8; slot 0 is unused
const FILE_ERROR: i64 = -10_000;

struct Open {
    handle: i32,
    writing: bool,
    /// Bytes read ahead, or not yet written.
    buf: Vec<u8>,
    at: usize,
    ended: bool,
    column: usize,
}

static OPEN: Cell<[Option<Open>; FILES]> = Cell::new([const { None }; FILES]);

/// Where PRINT is writing: a file number, or 0 for the console.
static TO: Cell<usize> = Cell::new(0);
static CONSOLE: Cell<Vec<u8>> = Cell::new(Vec::new());
static COLUMN: Cell<usize> = Cell::new(0);

pub fn column() -> usize {
    *COLUMN.get()
}

fn stop(code: i64) -> ! {
    fail(if code == FILE_ERROR { "File not open" } else { file::message(code) })
}

fn file_at(n: f64) -> &'static mut Open {
    let slot = n as i32 as usize;
    match OPEN.get().get_mut(slot) {
        Some(Some(f)) => f,
        _ => stop(FILE_ERROR),
    }
}

fn flush_file(f: &mut Open) -> i64 {
    let mut done = 0;
    while f.writing && done < f.buf.len() {
        let rest = &f.buf[done..];
        let n = syscall(call::WRITE, f.handle, rest.as_ptr() as i32, rest.len() as i32, 0);
        if n <= 0 {
            f.buf.clear();
            return if n < 0 { n } else { -8 };
        }
        done += n as usize;
    }
    if f.writing {
        f.buf.clear();
    }
    0
}

fn flush_console() {
    let c = CONSOLE.get();
    if !c.is_empty() {
        write(c);
        c.clear();
    }
}

/// Send bytes to the current output, keeping count of the column. Characters
/// count once however many bytes they take.
fn emit(b: &[u8]) {
    let (buf, column) = match *TO.get() {
        0 => (CONSOLE.get(), COLUMN.get()),
        n => {
            let f = file_at(n as f64);
            (&mut f.buf, &mut f.column)
        }
    };
    buf.extend_from_slice(b);
    for c in b {
        match c {
            b'\n' | b'\r' | 12 => *column = 0,
            8 => *column = column.saturating_sub(1),
            0x80..=0xBF => {}
            _ => *column += 1,
        }
    }
}

#[no_mangle]
pub extern "C" fn p_file(n: f64) {
    if !file_at(n).writing {
        fail("File open for INPUT");
    }
    *TO.get() = n as usize;
}

#[no_mangle]
pub extern "C" fn p_str(s: Str) {
    emit(bytes(s));
}

#[no_mangle]
pub extern "C" fn p_num(n: f64) {
    let mut buf = [0u8; numbers::WIDTH];
    emit(numbers::format(n, &mut buf));
    emit(b" ");
}

#[no_mangle]
pub extern "C" fn p_line() {
    emit(b"\r\n");
}

fn here() -> usize {
    match *TO.get() {
        0 => *COLUMN.get(),
        n => file_at(n as f64).column,
    }
}

fn spaces(n: usize) {
    for _ in 0..n.min(255) {
        emit(b" ");
    }
}

/// A comma in PRINT: on to the next 14-column zone.
#[no_mangle]
pub extern "C" fn p_zone() {
    spaces(14 - here() % 14);
}

/// TAB(n): on to column n, counted from 1.
#[no_mangle]
pub extern "C" fn p_tab(n: f64) {
    let want = (n as usize).max(1) - 1;
    if want < here() {
        p_line();
    }
    spaces(want - here());
}

#[no_mangle]
pub extern "C" fn p_spc(n: f64) {
    spaces(n as usize);
}

/// The end of a PRINT statement: show it, and point output at the console
/// again. A file is written a line at a time, so a device gets whole lines.
#[no_mangle]
pub extern "C" fn p_end() {
    match *TO.get() {
        0 => flush_console(),
        n => {
            let f = file_at(n as f64);
            if f.column == 0 || f.buf.len() > 1024 {
                let r = flush_file(f);
                if r < 0 {
                    *TO.get() = 0;
                    stop(r);
                }
            }
        }
    }
    *TO.get() = 0;
}

#[no_mangle]
pub extern "C" fn cls() {
    emit(b"\x0c");
    flush_console();
}

/// LOCATE: rows and columns count from 1, as in other BASICs.
#[no_mangle]
pub extern "C" fn locate(row: f64, col: f64) {
    let col = (col as i32).max(1) - 1;
    if syscall(call::CURSOR, 0, col, (row as i32).max(1) - 1, 0) >= 0 {
        *COLUMN.get() = col as usize;
    }
}

#[no_mangle]
pub extern "C" fn color(text: f64, back: f64) {
    syscall(call::COLOR, text as i32, back as i32, 0, 0);
}

/// TIMER: seconds, for measuring how long something takes.
#[no_mangle]
pub extern "C" fn timer() -> f64 {
    syscall(call::CLOCK, 0, 0, 0, 0).max(0) as f64 / 1000.0
}

/// SLEEP: wait this many seconds.
#[no_mangle]
pub extern "C" fn sleep(seconds: f64) {
    syscall(call::SLEEP, (seconds * 1000.0) as i32, 0, 0, 0);
}

/// SHELL: run a command line, as if it had been typed.
#[no_mangle]
pub extern "C" fn shell(line: Str) {
    let b = bytes(line);
    if syscall(call::EXEC, 1, b.as_ptr() as i32, b.len() as i32, 0) < 0 {
        fail("SHELL could not run that");
    }
    *COLUMN.get() = 0;
}

/// Write everything out as the program ends.
pub fn finish() {
    *TO.get() = 0;
    flush_console();
    f_close_all();
}

// --------------------------------------------------------------- files

/// OPEN: mode 0 is INPUT, 1 OUTPUT, 2 APPEND.
#[no_mangle]
pub extern "C" fn f_open(name: Str, mode: i32, n: f64) {
    let slot = n as i32 as usize;
    if slot == 0 || slot >= FILES {
        fail("File numbers go from 1 to 8");
    }
    if OPEN.get()[slot].is_some() {
        fail("File already open");
    }
    let name = bytes(name);
    let mut h = match mode {
        0 => file::open(name, 0),
        1 => file::create(name),
        _ => file::open(name, 1),
    };
    if mode == 2 {
        if h == file::NOT_FOUND {
            h = file::create(name);
        } else if h >= 0 {
            syscall(call::SEEK, h as i32, 0, 2, 0);
        }
    }
    if h < 0 {
        stop(h);
    }
    OPEN.get()[slot] =
        Some(Open { handle: h as i32, writing: mode != 0, buf: Vec::new(), at: 0, ended: false, column: 0 });
}

fn close_slot(slot: usize) -> i64 {
    match OPEN.get().get_mut(slot).and_then(|f| f.take()) {
        Some(mut f) => {
            let flushed = flush_file(&mut f);
            let closed = file::close(f.handle);
            if flushed < 0 {
                flushed
            } else {
                closed
            }
        }
        None => 0,
    }
}

#[no_mangle]
pub extern "C" fn f_close(n: f64) {
    let r = close_slot(n as i32 as usize);
    if r < 0 {
        stop(r);
    }
}

#[no_mangle]
pub extern "C" fn f_close_all() {
    for slot in 1..FILES {
        close_slot(slot);
    }
}

#[no_mangle]
pub extern "C" fn f_kill(name: Str) {
    let b = bytes(name);
    let r = syscall(call::DELETE, b.as_ptr() as i32, b.len() as i32, 0, 0);
    if r < 0 {
        stop(r);
    }
}

#[no_mangle]
pub extern "C" fn f_exists(name: Str) -> i32 {
    let b = bytes(name);
    let mut record = [0u8; 64];
    (syscall(call::STAT, b.as_ptr() as i32, b.len() as i32, record.as_mut_ptr() as i32, 0) >= 0) as i32
}

/// The next byte of an input file, without taking it.
fn peek_byte(f: &mut Open) -> Option<u8> {
    if f.writing {
        fail("File open for OUTPUT");
    }
    if f.at == f.buf.len() && !f.ended {
        f.buf.resize(512, 0);
        let n = syscall(call::READ, f.handle, f.buf.as_mut_ptr() as i32, 512, 0);
        if n < 0 {
            stop(n);
        }
        f.buf.truncate(n as usize);
        f.at = 0;
        f.ended = n == 0;
    }
    f.buf.get(f.at).copied()
}

fn next_byte(f: &mut Open) -> Option<u8> {
    let b = peek_byte(f);
    f.at += b.is_some() as usize;
    b
}

#[no_mangle]
pub extern "C" fn f_eof(n: f64) -> i32 {
    peek_byte(file_at(n)).is_none() as i32
}

/// Read up to a line end, or also up to a comma.
fn read_item(n: f64, commas: bool) -> Vec<u8> {
    let f = file_at(n);
    if peek_byte(f).is_none() {
        fail("Input past the end of the file");
    }
    let mut out = Vec::new();
    let mut quoted = false;
    while let Some(b) = next_byte(f) {
        match b {
            b'\r' => {
                if peek_byte(f) == Some(b'\n') {
                    next_byte(f);
                }
                break;
            }
            b'\n' => break,
            b',' if commas && !quoted => break,
            b'"' if commas => quoted = !quoted,
            _ => out.push(b),
        }
    }
    out
}

#[no_mangle]
pub extern "C" fn f_line(n: f64) -> Str {
    temp_from(&read_item(n, false))
}

#[no_mangle]
pub extern "C" fn f_str(n: f64) -> Str {
    temp_from(read_item(n, true).trim_ascii())
}

#[no_mangle]
pub extern "C" fn f_num(n: f64) -> f64 {
    numbers::parse(&read_item(n, true)).0
}

// ------------------------------------------------------------- keyboard

static ITEMS: Cell<Vec<Vec<u8>>> = Cell::new(Vec::new());

fn console_line() -> Vec<u8> {
    flush_console();
    let mut buf = [0u8; 255];
    let n = grassy_rt::read_line(&mut buf);
    if n < 0 {
        fail("INPUT found no more to read");
    }
    let n = n as usize;
    *COLUMN.get() = 0;
    // Any line typed makes later random numbers harder to guess.
    for b in &buf[..n] {
        maths::stir(*b as u64);
    }
    buf[..n].to_vec()
}

/// Split at commas outside quotes, dropping the quotes.
fn split(line: &[u8]) -> Vec<Vec<u8>> {
    let mut out = Vec::new();
    let mut item = Vec::new();
    let mut quoted = false;
    for b in line {
        match b {
            b'"' => quoted = !quoted,
            b',' if !quoted => out.push(core::mem::take(&mut item)),
            _ => item.push(*b),
        }
    }
    out.push(item);
    out
}

/// INPUT: ask until the line fits `kinds`, a string with N or S for each
/// variable. Then i_num and i_str hand over the items in order.
#[no_mangle]
pub extern "C" fn i_ask(prompt: Str, kinds: Str) {
    let kinds = bytes(kinds);
    loop {
        emit(bytes(prompt));
        let line = console_line();
        // One string variable takes the whole line, commas and all.
        let mut items = if kinds == b"S" { alloc::vec![line] } else { split(&line) };
        let fits = items.len() == kinds.len()
            && kinds.iter().zip(&items).all(|(k, item)| {
                let t = item.trim_ascii();
                *k == b'S' || t.is_empty() || numbers::parse(t).1 == t.len()
            });
        if fits {
            items.reverse();
            *ITEMS.get() = items;
            return;
        }
        emit(b"?Redo from start\r\n");
    }
}

#[no_mangle]
pub extern "C" fn i_num() -> f64 {
    numbers::parse(&ITEMS.get().pop().unwrap_or_default()).0
}

#[no_mangle]
pub extern "C" fn i_str() -> Str {
    temp_from(ITEMS.get().pop().unwrap_or_default().trim_ascii())
}

#[no_mangle]
pub extern "C" fn i_line(prompt: Str) -> Str {
    emit(bytes(prompt));
    temp_from(&console_line())
}

/// INKEY$: a key if one is waiting, or an empty string. An arrow key is one
/// key that sends two bytes: ESC, then A up, B down, C right or D left.
#[no_mangle]
pub extern "C" fn k_inkey() -> Str {
    maths::stir(1);
    if !key_waiting() {
        return core::ptr::null_mut();
    }
    match read_key() {
        None => core::ptr::null_mut(),
        Some(27) if key_waiting() => temp_from(&[27, read_key().unwrap_or(0)]),
        Some(key) => temp_from(&[key]),
    }
}

fn key_waiting() -> bool {
    syscall(call::CON_STATUS, 0, 0, 0, 0) == 1
}

/// The next key, or None at the end of redirected input.
fn read_key() -> Option<u8> {
    u8::try_from(syscall(call::CON_READ, 1, 0, 0, 0)).ok()
}

/// INPUT$(n): wait for n keys, without showing them.
#[no_mangle]
pub extern "C" fn k_keys(n: f64) -> Str {
    let mut out = Vec::new();
    for _ in 0..n as usize {
        match read_key() {
            Some(key) => out.push(key),
            None => fail("INPUT$ found no more to read"),
        }
    }
    temp_from(&out)
}

#[no_mangle]
pub extern "C" fn command() -> Str {
    temp_from(&file::command_line())
}

// ----------------------------------------------------------------- DATA

static DATA: Cell<(*const Str, usize, usize)> = Cell::new((core::ptr::null(), 0, 0));

/// Tell the library where the program's DATA items are.
#[no_mangle]
pub extern "C" fn d_table(items: *const Str, count: usize) {
    *DATA.get() = (items, count, 0);
}

#[no_mangle]
pub extern "C" fn d_restore(at: usize) {
    DATA.get().2 = at;
}

#[no_mangle]
pub extern "C" fn d_str() -> Str {
    let (items, count, at) = *DATA.get();
    if at >= count {
        fail("READ past the last DATA");
    }
    DATA.get().2 = at + 1;
    unsafe { *items.add(at) }
}

#[no_mangle]
pub extern "C" fn d_num() -> f64 {
    let item = bytes(d_str());
    let (n, used) = numbers::parse(item);
    if used != item.len() || used == 0 {
        fail("READ wanted a number");
    }
    n
}
