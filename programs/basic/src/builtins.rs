//! The built-in functions. `args` has one letter per argument, n or s;
//! arguments after a `?` may be left out.
use crate::wasm::op;

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Kind {
    Num,
    /// An i32 that is 0 or 1. BASIC sees it as 0 or -1.
    Bool,
    Str,
}

pub enum How {
    /// Call this function in the run-time library.
    Call(&'static str),
    /// One WebAssembly instruction.
    Op(u8),
    /// The compiler handles it by name.
    Special,
}

pub struct Builtin {
    pub name: &'static str,
    pub args: &'static str,
    pub result: Kind,
    pub how: How,
}

const fn call(name: &'static str, args: &'static str, result: Kind, f: &'static str) -> Builtin {
    Builtin { name, args, result, how: How::Call(f) }
}

const fn inline(name: &'static str, args: &'static str, op: u8) -> Builtin {
    Builtin { name, args, result: Kind::Num, how: How::Op(op) }
}

const fn special(name: &'static str, args: &'static str, result: Kind) -> Builtin {
    Builtin { name, args, result, how: How::Special }
}

use Kind::{Bool, Num, Str};

pub static BUILTINS: &[Builtin] = &[
    inline("ABS", "n", op::F64_ABS),
    inline("INT", "n", op::F64_FLOOR),
    inline("FIX", "n", op::F64_TRUNC),
    inline("MIN", "nn", 0xA4),
    inline("MAX", "nn", 0xA5),
    call("SGN", "n", Num, "m_sgn"),
    call("SQR", "n", Num, "m_sqr"),
    call("SIN", "n", Num, "m_sin"),
    call("COS", "n", Num, "m_cos"),
    call("TAN", "n", Num, "m_tan"),
    call("ATN", "n", Num, "m_atn"),
    call("EXP", "n", Num, "m_exp"),
    call("LOG", "n", Num, "m_log"),
    special("RND", "?n", Num),
    call("TIMER", "", Num, "timer"),
    call("LEN", "s", Num, "s_len"),
    call("ASC", "s", Num, "s_asc"),
    call("VAL", "s", Num, "s_val"),
    special("INSTR", "", Num),
    call("CHR$", "n", Str, "s_chr"),
    call("STR$", "n", Str, "s_str"),
    call("HEX$", "n", Str, "s_hex"),
    call("LEFT$", "sn", Str, "s_left"),
    call("RIGHT$", "sn", Str, "s_right"),
    special("MID$", "sn?n", Str),
    call("UCASE$", "s", Str, "s_upper"),
    call("LCASE$", "s", Str, "s_lower"),
    special("TRIM$", "s", Str),
    special("LTRIM$", "s", Str),
    special("RTRIM$", "s", Str),
    special("SPACE$", "n", Str),
    special("STRING$", "", Str),
    call("INKEY$", "", Str, "k_inkey"),
    call("INPUT$", "n", Str, "k_keys"),
    call("COMMAND$", "", Str, "command"),
    call("EOF", "n", Bool, "f_eof"),
    call("EXISTS", "s", Bool, "f_exists"),
    call("PEEK", "n", Num, "peek"),
    call("PTR", "s", Num, "s_ptr"),
    special("SYS", "n?nnnn", Num),
];

pub fn find(name: &str) -> Option<&'static Builtin> {
    BUILTINS.iter().find(|b| b.name == name)
}

/// Words that cannot name a variable.
pub static KEYWORDS: &[&str] = &[
    "AND", "APPEND", "AS", "CALL", "CASE", "CLOSE", "CLS", "COLOR", "CONST", "DATA", "DIM", "DO", "ELSE", "ELSEIF",
    "END", "EXIT", "FOR", "FUNCTION", "GOSUB", "GOTO", "IF", "INPUT", "IS", "KILL", "LET", "LINE", "LOCATE", "LOOP",
    "MOD", "NEXT", "NOT", "ON", "OPEN", "OR", "OUTPUT", "POKE", "PRINT", "RANDOMIZE", "READ", "RESTORE", "RETURN",
    "SELECT", "SHARED", "SHELL", "SLEEP", "SPC", "STEP", "STOP", "SUB", "TAB", "THEN", "TO", "UNTIL", "WEND", "WHILE",
    "XOR",
];

/// Library calls that can neither fail nor report a line.
pub static CANNOT_FAIL: &[&str] = &[
    "m_sgn", "m_sin", "m_cos", "m_tan", "m_atn", "m_exp", "m_rnd", "timer", "s_len", "s_val", "s_cmp", "s_ptr",
    "s_free", "p_str", "p_num", "p_line", "p_zone", "halt",
];
