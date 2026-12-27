//! BASIC.WASM: compiles a BASIC program into a grassyOS program.
//!
//! `BASIC GAME` reads GAME.BAS and writes GAME.WASM, which then runs by name.
#![no_std]
extern crate alloc;

mod builtins;
mod compile;
mod expr;
mod lex;
mod proc;
mod statements;
mod wasm;

use alloc::string::String;
use alloc::vec::Vec;
use grassy_rt::{exit, write};
use grassy_std::file;

/// The run-time library, which `build.sh` makes first.
static LIBRARY: &[u8] = include_bytes!("../../target/wasm32-unknown-unknown/release/basrt.wasm");

static HELP: &str = include_str!("help.txt");

fn say(s: &str) {
    write(s.as_bytes());
}

#[no_mangle]
pub extern "C" fn _start() {
    let args = file::command_line();
    let name = args.trim_ascii();
    if name.is_empty() || name == b"/?" || name == b"?" {
        for line in HELP.lines() {
            say(line);
            say("\r\n");
        }
        return;
    }
    let (source_name, program_name) = names(name);
    let source = match file::read(&source_name) {
        Ok(s) => s,
        Err(e) => {
            say(file::message(e));
            say(": ");
            write(&source_name);
            say("\r\n");
            exit(1)
        }
    };
    let program = match compile::compile(&source, LIBRARY) {
        Ok(p) => p,
        Err((line, message)) => {
            let text = source.split(|b| *b == b'\n').nth(line as usize - 1).unwrap_or(b"");
            say(&alloc::format!("{line}: {}\r\n", String::from_utf8_lossy(text.trim_ascii())));
            say(&alloc::format!("Line {line}: {message}\r\n"));
            exit(1)
        }
    };
    if let Err(e) = file::write(&program_name, &program) {
        say(file::message(e));
        say("\r\n");
        exit(1)
    }
    say("Wrote ");
    write(&program_name);
    say(&alloc::format!(", {} bytes\r\n", program.len()));
}

/// GAME or GAME.BAS gives GAME.BAS and GAME.WASM.
fn names(typed: &[u8]) -> (Vec<u8>, Vec<u8>) {
    let file_at = typed.iter().rposition(|b| matches!(b, b'/' | b'\\')).map_or(0, |i| i + 1);
    let dot = typed[file_at..].iter().rposition(|b| *b == b'.').map(|i| i + file_at);
    let stem = &typed[..dot.unwrap_or(typed.len())];
    let source = if dot.is_some() { typed.to_vec() } else { [stem, b".BAS"].concat() };
    (source, [stem, b".WASM"].concat())
}
