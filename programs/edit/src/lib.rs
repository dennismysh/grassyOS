//! EDIT.WASM: a line editor after 86-DOS's EDLIN.
//!
//! It needs only a screen that scrolls. Lines have numbers; typing a number
//! edits that line with the same editing keys as the prompt.
#![no_std]
extern crate alloc;

use alloc::format;
use alloc::string::String;
use alloc::vec::Vec;
use grassy_rt::{edit_line, error, exit, write};
use grassy_std::file;

/// A line can be longer than one typed at the prompt.
const LONGEST: usize = 1000;
/// How many lines L shows when it is given no range.
const PAGE: usize = 20;

static HELP: &str = "\
5            edit line 5: Copy all brings back the old text
L            list from the current line
L 5  L 5,9   list from line 5, or lines 5 to 9
I  I 5       insert before the current line, or line 5
A            add lines at the end
             a line with only . ends I and A
D 5  D 5,9   delete lines
F text       find the next line with this text
R old/new    replace text in every line
M 5,9,2      move lines 5 to 9 to before line 2
C 5,9,2      copy them instead
W  W name    save, or save under another name
E            save and leave
Q            leave without saving";

struct Editor {
    path: Vec<u8>,
    lines: Vec<Vec<u8>>,
    /// The current line, counted from 0. It can be one past the last.
    at: usize,
    changed: bool,
}

/// What reading a line gave.
enum Typed {
    Line(Vec<u8>),
    CtrlC,
    NoMore,
}

fn say(s: &str) {
    write(s.as_bytes());
}

fn read(prompt: &str, template: &[u8]) -> Typed {
    say(prompt);
    let mut buf = [0u8; LONGEST];
    match edit_line(&mut buf, template) {
        n if n >= 0 => Typed::Line(buf[..n as usize].to_vec()),
        error::INTERRUPTED => Typed::CtrlC,
        _ => Typed::NoMore,
    }
}

#[no_mangle]
pub extern "C" fn _start() {
    let args = file::command_line();
    let path = args.trim_ascii();
    if path.is_empty() || path == b"/?" {
        say("Usage: EDIT file\r\n");
        return;
    }
    let mut e = Editor { path: path.to_vec(), lines: Vec::new(), at: 0, changed: false };
    match file::read(path) {
        Ok(bytes) => {
            e.lines = split(&bytes);
            say(&format!("{} lines. Type ? for help.\r\n", e.lines.len()));
        }
        Err(file::NOT_FOUND) => {
            say("New file. Type ? for help, or . to stop adding lines.\r\n");
            e.insert(0);
        }
        Err(code) => {
            say(file::message(code));
            say("\r\n");
            exit(1)
        }
    }
    loop {
        match read("*", b"") {
            Typed::Line(line) => {
                if e.command(line.trim_ascii()) {
                    return;
                }
            }
            Typed::CtrlC => say("Type E to save and leave, or Q to leave without saving.\r\n"),
            Typed::NoMore => exit(1),
        }
    }
}

fn split(bytes: &[u8]) -> Vec<Vec<u8>> {
    // Ctrl-Z marked the end of a text file in 86-DOS.
    let text = bytes.split(|b| *b == 0x1A).next().unwrap_or(&[]);
    let mut lines: Vec<Vec<u8>> =
        text.split(|b| *b == b'\n').map(|l| l.strip_suffix(b"\r").unwrap_or(l).to_vec()).collect();
    if lines.last().is_some_and(|l| l.is_empty()) {
        lines.pop();
    }
    lines
}

/// Up to three numbers with commas between them. Returns None if there is
/// anything else.
fn numbers(s: &[u8]) -> Option<Vec<usize>> {
    if s.is_empty() {
        return Some(Vec::new());
    }
    s.split(|b| *b == b',').map(|n| core::str::from_utf8(n.trim_ascii()).ok()?.parse().ok()).collect()
}

fn find(line: &[u8], text: &[u8]) -> Option<usize> {
    line.windows(text.len()).position(|w| w.eq_ignore_ascii_case(text))
}

impl Editor {
    /// Run one command. Returns true to leave.
    fn command(&mut self, c: &[u8]) -> bool {
        let Some(first) = c.first() else { return false };
        if first.is_ascii_digit() {
            match numbers(c).as_deref() {
                Some([n]) => self.edit(*n),
                _ => say("Type one line number, or ? for help.\r\n"),
            }
            return false;
        }
        let letter = first.to_ascii_uppercase();
        let rest = c[1..].trim_ascii();
        // "FIND" or "LIST" is not F or L with an argument.
        let word = c.get(1).is_some_and(|b| b.is_ascii_alphabetic());
        if word {
            say("Commands are one letter. Type ? for help.\r\n");
            return false;
        }
        match letter {
            b'?' => {
                for l in HELP.lines() {
                    say(l);
                    say("\r\n");
                }
            }
            b'F' => self.find(rest),
            b'R' => self.replace(rest),
            b'W' => {
                self.save(rest);
            }
            b'E' => return self.save(rest),
            b'Q' => return self.quit(),
            b'L' | b'I' | b'A' | b'D' | b'M' | b'C' => match numbers(rest) {
                Some(n) => self.with_numbers(letter, &n),
                None => say("That needs line numbers. Type ? for help.\r\n"),
            },
            _ => say("Unknown command. Type ? for help.\r\n"),
        }
        false
    }

    fn with_numbers(&mut self, letter: u8, n: &[usize]) {
        let count = self.lines.len();
        match (letter, n) {
            (b'A', []) => self.insert(count),
            (b'I', []) => self.insert(self.at),
            (b'I', [n]) => {
                if *n == 0 || *n > count + 1 {
                    return self.no_line(*n);
                }
                self.insert(n - 1);
            }
            (b'L', []) => {
                // Past the end, start again from the top.
                let from = if self.at < count { self.at } else { 0 };
                self.list(from, (from + PAGE).min(count));
            }
            (b'L', [a]) => {
                if let Some((from, _)) = self.range(*a, *a) {
                    self.list(from, (from + PAGE).min(count));
                }
            }
            (b'L', [a, b]) => {
                if let Some((from, to)) = self.range(*a, *b) {
                    self.list(from, to);
                }
            }
            (b'D', [a] | [a, _]) => {
                let (a, b) = (*a, *n.last().unwrap_or(a));
                if let Some((from, to)) = self.range(a, b) {
                    self.lines.drain(from..to);
                    self.at = from;
                    self.changed = true;
                    say(&format!("Deleted {}. {} left.\r\n", to - from, self.lines.len()));
                }
            }
            (b'M' | b'C', [a, b, before]) => {
                let Some((from, to)) = self.range(*a, *b) else { return };
                if *before == 0 || *before > count + 1 {
                    return self.no_line(*before);
                }
                let mut target = before - 1;
                let block = self.lines[from..to].to_vec();
                if letter == b'M' {
                    if target > from && target < to {
                        return say("Lines cannot move into themselves.\r\n");
                    }
                    self.lines.drain(from..to);
                    if target >= to {
                        target -= to - from;
                    }
                }
                self.lines.splice(target..target, block);
                self.at = target;
                self.changed = true;
            }
            _ => say("Wrong number of line numbers. Type ? for help.\r\n"),
        }
    }

    fn no_line(&self, n: usize) {
        say(&format!("There is no line {n}. The last is {}.\r\n", self.lines.len()));
    }

    /// Lines `a` to `b` as typed, as a range from 0. A `b` past the end
    /// means the end.
    fn range(&self, a: usize, b: usize) -> Option<(usize, usize)> {
        if a == 0 || a > self.lines.len() {
            self.no_line(a);
            return None;
        }
        if b < a {
            say("The first line number must be the smaller one.\r\n");
            return None;
        }
        Some((a - 1, b.min(self.lines.len())))
    }

    fn show(&self, i: usize) {
        say(&number(i));
        write(&self.lines[i]);
        say("\r\n");
    }

    fn list(&mut self, from: usize, to: usize) {
        for i in from..to {
            self.show(i);
        }
        self.at = to;
        if to < self.lines.len() {
            say(&format!("L shows more, up to line {}.\r\n", self.lines.len()));
        }
    }

    fn edit(&mut self, n: usize) {
        if n == 0 || n > self.lines.len() {
            return self.no_line(n);
        }
        let i = n - 1;
        self.at = i;
        self.show(i);
        // Enter alone, or Ctrl-C, leaves the line as it was.
        if let Typed::Line(new) = read(&number(i), &self.lines[i]) {
            if !new.is_empty() && new != self.lines[i] {
                self.lines[i] = new;
                self.changed = true;
            }
        }
    }

    fn insert(&mut self, mut at: usize) {
        loop {
            // The line before is the template, for lines much like it.
            let above = at.checked_sub(1).map_or(&[][..], |i| &self.lines[i]);
            match read(&number(at), above) {
                Typed::Line(line) if line != b"." => {
                    self.lines.insert(at, line);
                    self.changed = true;
                    at += 1;
                    self.at = at;
                }
                _ => return,
            }
        }
    }

    fn find(&mut self, text: &[u8]) {
        if text.is_empty() {
            return say("Type F and the text to find.\r\n");
        }
        let count = self.lines.len();
        // From the line after the current one, and round to it again.
        for step in 1..=count {
            let i = (self.at + step) % count;
            if find(&self.lines[i], text).is_some() {
                self.at = i;
                return self.show(i);
            }
        }
        say("Not found.\r\n");
    }

    fn replace(&mut self, what: &[u8]) {
        let Some(slash) = what.iter().position(|b| *b == b'/').filter(|i| *i > 0) else {
            return say("Type R old/new.\r\n");
        };
        let (old, new) = (&what[..slash], &what[slash + 1..]);
        let mut count = 0;
        for i in 0..self.lines.len() {
            let mut out = Vec::new();
            let mut rest = &self.lines[i][..];
            while let Some(p) = find(rest, old) {
                out.extend_from_slice(&rest[..p]);
                out.extend_from_slice(new);
                rest = &rest[p + old.len()..];
                count += 1;
            }
            if !out.is_empty() || rest.len() != self.lines[i].len() {
                out.extend_from_slice(rest);
                self.lines[i] = out;
                self.show(i);
            }
        }
        self.changed |= count > 0;
        say(&format!("Replaced {count}.\r\n"));
    }

    /// Returns true if the file was written.
    fn save(&mut self, name: &[u8]) -> bool {
        if !name.is_empty() {
            self.path = name.to_vec();
        }
        let mut bytes = Vec::new();
        for l in &self.lines {
            bytes.extend_from_slice(l);
            bytes.extend_from_slice(b"\r\n");
        }
        if let Err(code) = file::write(&self.path, &bytes) {
            say(&format!("Not saved: {}\r\n", file::message(code)));
            return false;
        }
        self.changed = false;
        say(&format!("Saved {} lines in {}\r\n", self.lines.len(), String::from_utf8_lossy(&self.path)));
        true
    }

    fn quit(&self) -> bool {
        if !self.changed {
            return true;
        }
        matches!(read("Leave without saving (Y/N)? ", b""), Typed::Line(l) if l.eq_ignore_ascii_case(b"Y"))
    }
}

/// A line number and the space before the text.
fn number(i: usize) -> String {
    format!("{:>3}: ", i + 1)
}
