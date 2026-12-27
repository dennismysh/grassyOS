//! The grassyOS program library.
//!
//! A grassyOS program is a WebAssembly module that imports one function,
//! `grassy.syscall`, exports its memory as `memory`, and exports `_start`.
//! This crate wraps the call numbers from the spec's system call table.
//! Results of zero or more mean success; negative results are error codes.
#![no_std]

pub mod pixels;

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
    pub const CON_EDIT: i32 = 8;
    pub const OPEN: i32 = 16;
    pub const CLOSE: i32 = 17;
    pub const CREATE: i32 = 18;
    pub const READ: i32 = 19;
    pub const WRITE: i32 = 20;
    pub const SEEK: i32 = 21;
    pub const DELETE: i32 = 22;
    pub const STAT: i32 = 25;
    pub const ARGS: i32 = 31;
    pub const EXEC: i32 = 32;
    pub const SCREEN_SIZE: i32 = 48;
    pub const CURSOR: i32 = 49;
    pub const COLOR: i32 = 50;
    pub const ERASE_LINE: i32 = 51;
    pub const CLOCK: i32 = 52;
    pub const SLEEP: i32 = 53;
    pub const PIXELS: i32 = 54;
    pub const DRAW: i32 = 55;
    pub const SOUND: i32 = 56;
}

pub mod error {
    /// Input redirected with `<` or `|` has no more to read.
    pub const END_OF_INPUT: i64 = -17;
    /// Ctrl-C ended a program started with `exec` or `shell`.
    pub const INTERRUPTED: i64 = -18;
    pub const CRASHED: i64 = -19;
    pub const NOT_A_PROGRAM: i64 = -20;
    pub const TOO_DEEP: i64 = -21;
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

/// Read a line from the console into `buf`. Returns its length, or
/// `error::END_OF_INPUT` when redirected input has ended. A redirected line
/// longer than `buf` comes in pieces.
pub fn read_line(buf: &mut [u8]) -> i64 {
    syscall(call::CON_LINE, buf.as_mut_ptr() as i32, buf.len() as i32, 0, 0)
}

/// Read an edited line into `buf`, starting from `template`: the editing keys
/// copy from it instead of from the last line typed. Returns the length, or
/// `error::INTERRUPTED` on Ctrl-C, which does not end the program here.
pub fn edit_line(buf: &mut [u8], template: &[u8]) -> i64 {
    syscall(
        call::CON_EDIT,
        buf.as_mut_ptr() as i32,
        buf.len() as i32,
        template.as_ptr() as i32,
        template.len() as i32,
    )
}

/// Copy the program's command line into `buf`. Returns the full length,
/// which can be more than `buf` holds.
pub fn args(buf: &mut [u8]) -> i64 {
    syscall(call::ARGS, buf.as_mut_ptr() as i32, buf.len() as i32, 0, 0)
}

/// Run another program or batch file, given as its name and arguments, and
/// wait for it. Returns its exit code (0 to 255) or an error.
pub fn exec(line: &[u8]) -> i64 {
    syscall(call::EXEC, 0, line.as_ptr() as i32, line.len() as i32, 0)
}

/// Run a whole shell command line, with `>` and `|` if you like.
pub fn shell(line: &[u8]) -> i64 {
    syscall(call::EXEC, 1, line.as_ptr() as i32, line.len() as i32, 0)
}

/// Kernel version as major * 65536 + minor.
pub fn version() -> i64 {
    syscall(call::VERSION, 0, 0, 0, 0)
}

/// Columns and rows that fit on the screen. They change when the phone turns
/// or its keyboard opens.
pub fn screen_size() -> (i32, i32) {
    let v = syscall(call::SCREEN_SIZE, 0, 0, 0, 0);
    ((v >> 16) as i32, (v & 0xFFFF) as i32)
}

/// Clear the screen and put the cursor at the top left.
pub fn clear_screen() {
    write(b"\x0c");
}

/// Move the cursor. The top left is column 0, row 0.
pub fn move_to(column: i32, row: i32) {
    syscall(call::CURSOR, 0, column, row, 0);
}

/// The cursor's column and row.
pub fn cursor() -> (i32, i32) {
    let v = syscall(call::CURSOR, 1, 0, 0, 0);
    ((v >> 16) as i32, (v & 0xFFFF) as i32)
}

pub fn show_cursor(show: bool) {
    syscall(call::CURSOR, if show { 3 } else { 2 }, 0, 0, 0);
}

/// The sixteen colors, numbered as on the IBM PC.
pub mod color {
    /// The screen's own color.
    pub const DEFAULT: i32 = -1;
    pub const BLACK: i32 = 0;
    pub const BLUE: i32 = 1;
    pub const GREEN: i32 = 2;
    pub const CYAN: i32 = 3;
    pub const RED: i32 = 4;
    pub const MAGENTA: i32 = 5;
    pub const BROWN: i32 = 6;
    pub const LIGHT_GRAY: i32 = 7;
    pub const DARK_GRAY: i32 = 8;
    pub const LIGHT_BLUE: i32 = 9;
    pub const LIGHT_GREEN: i32 = 10;
    pub const LIGHT_CYAN: i32 = 11;
    pub const LIGHT_RED: i32 = 12;
    pub const LIGHT_MAGENTA: i32 = 13;
    pub const YELLOW: i32 = 14;
    pub const WHITE: i32 = 15;
}

/// Set the colors of text written from now on.
pub fn set_color(foreground: i32, background: i32) {
    syscall(call::COLOR, foreground, background, 0, 0);
}

/// Erase from the cursor to the end of its line.
pub fn erase_line() {
    syscall(call::ERASE_LINE, 0, 0, 0, 0);
}

/// Milliseconds from a fixed moment, for timing.
pub fn ticks() -> i64 {
    syscall(call::CLOCK, 0, 0, 0, 0)
}

/// Seconds since 1980-01-01 00:00 UTC.
pub fn clock() -> i64 {
    syscall(call::CLOCK, 1, 0, 0, 0)
}

pub fn sleep(milliseconds: i32) {
    syscall(call::SLEEP, milliseconds, 0, 0, 0);
}

/// Wait up to this long for a key, without reading it. True when one is
/// waiting.
pub fn wait_key(milliseconds: i32) -> bool {
    syscall(call::SLEEP, milliseconds, 1, 0, 0) == 1
}

/// Play a tone after those already waiting, and return at once. A frequency
/// of 0 is a rest.
pub fn sound(hertz: i32, milliseconds: i32) {
    syscall(call::SOUND, hertz, milliseconds, 0, 0);
}

/// Stop the sound and forget the tones still waiting.
pub fn silence() {
    syscall(call::SOUND, 0, 0, 0, 0);
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Key {
    Up,
    Down,
    Left,
    Right,
    Escape,
    /// ESC and a letter that is not an arrow: one of the 86-DOS editing keys.
    Edit(u8),
    /// Any other byte: a character, 13 for Enter or 8 for backspace.
    Byte(u8),
}

/// Wait for a key and read it, without showing it.
pub fn read_key() -> Key {
    let next = || syscall(call::CON_READ, 1, 0, 0, 0) as u8;
    match next() {
        // An arrow's letter follows its ESC at once; a lone ESC has none.
        27 if wait_key(20) => match next() {
            b'A' => Key::Up,
            b'B' => Key::Down,
            b'C' => Key::Right,
            b'D' => Key::Left,
            letter => Key::Edit(letter),
        },
        27 => Key::Escape,
        byte => Key::Byte(byte),
    }
}

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    exit(255)
}
