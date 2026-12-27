//! Writing WebAssembly: byte helpers, and linking a program's functions into
//! a copy of the run-time library.
use alloc::collections::BTreeMap;
use alloc::vec::Vec;

pub const I32: u8 = 0x7F;
pub const I64: u8 = 0x7E;
pub const F64: u8 = 0x7C;

/// The instructions the compiler uses.
pub mod op {
    pub const LOOP: u8 = 0x03;
    pub const BLOCK: u8 = 0x02;
    pub const IF: u8 = 0x04;
    pub const ELSE: u8 = 0x05;
    pub const END: u8 = 0x0B;
    pub const BR: u8 = 0x0C;
    pub const BR_IF: u8 = 0x0D;
    pub const BR_TABLE: u8 = 0x0E;
    pub const CALL: u8 = 0x10;
    pub const LOCAL_GET: u8 = 0x20;
    pub const LOCAL_SET: u8 = 0x21;
    pub const LOCAL_TEE: u8 = 0x22;
    pub const GLOBAL_GET: u8 = 0x23;
    pub const GLOBAL_SET: u8 = 0x24;
    pub const I32_LOAD: u8 = 0x28;
    pub const F64_LOAD: u8 = 0x2B;
    pub const I32_STORE: u8 = 0x36;
    pub const F64_STORE: u8 = 0x39;
    pub const I32_CONST: u8 = 0x41;
    pub const F64_CONST: u8 = 0x44;
    pub const I32_EQZ: u8 = 0x45;
    pub const I32_EQ: u8 = 0x46;
    pub const I32_NE: u8 = 0x47;
    pub const I32_LT_S: u8 = 0x48;
    pub const I32_GT_S: u8 = 0x4A;
    pub const I32_LE_S: u8 = 0x4C;
    pub const I32_GE_S: u8 = 0x4E;
    pub const F64_EQ: u8 = 0x61;
    pub const F64_NE: u8 = 0x62;
    pub const F64_LT: u8 = 0x63;
    pub const F64_GT: u8 = 0x64;
    pub const F64_LE: u8 = 0x65;
    pub const F64_GE: u8 = 0x66;
    pub const I32_AND: u8 = 0x71;
    pub const I32_OR: u8 = 0x72;
    pub const I32_XOR: u8 = 0x73;
    pub const I64_AND: u8 = 0x83;
    pub const I64_OR: u8 = 0x84;
    pub const I64_XOR: u8 = 0x85;
    pub const F64_ABS: u8 = 0x99;
    pub const F64_NEG: u8 = 0x9A;
    pub const F64_FLOOR: u8 = 0x9C;
    pub const F64_TRUNC: u8 = 0x9D;
    pub const F64_ADD: u8 = 0xA0;
    pub const F64_SUB: u8 = 0xA1;
    pub const F64_MUL: u8 = 0xA2;
    pub const F64_DIV: u8 = 0xA3;
    pub const F64_CONVERT_I32_S: u8 = 0xB7;
    pub const F64_CONVERT_I64_S: u8 = 0xB9;
    pub const EMPTY: u8 = 0x40;
}

pub fn uleb(out: &mut Vec<u8>, mut n: u32) {
    while n >= 0x80 {
        out.push(n as u8 | 0x80);
        n >>= 7;
    }
    out.push(n as u8);
}

pub fn sleb(out: &mut Vec<u8>, mut n: i32) {
    loop {
        let b = n as u8 & 0x7F;
        n >>= 7;
        if (n == 0 && b & 0x40 == 0) || (n == -1 && b & 0x40 != 0) {
            return out.push(b);
        }
        out.push(b | 0x80);
    }
}

/// One finished function.
pub struct Func {
    pub params: Vec<u8>,
    pub result: Option<u8>,
    pub locals: Vec<u8>,
    pub code: Vec<u8>,
}

struct Reader<'a> {
    b: &'a [u8],
    at: usize,
}

impl<'a> Reader<'a> {
    fn new(b: &'a [u8]) -> Self {
        Reader { b, at: 0 }
    }
    fn byte(&mut self) -> u8 {
        self.at += 1;
        self.b[self.at - 1]
    }
    fn u32(&mut self) -> u32 {
        let (mut n, mut shift) = (0, 0);
        loop {
            let b = self.byte();
            n |= ((b & 0x7F) as u32) << shift;
            shift += 7;
            if b & 0x80 == 0 {
                return n;
            }
        }
    }
    fn i32(&mut self) -> i32 {
        let from = self.at;
        let n = self.u32();
        let bits = 7 * (self.at - from) as u32;
        if bits < 32 {
            ((n << (32 - bits)) as i32) >> (32 - bits)
        } else {
            n as i32
        }
    }
    fn take(&mut self, n: usize) -> &'a [u8] {
        self.at += n;
        &self.b[self.at - n..self.at]
    }
    fn name(&mut self) -> &'a [u8] {
        let n = self.u32() as usize;
        self.take(n)
    }
    fn rest(&self) -> &'a [u8] {
        &self.b[self.at..]
    }
}

const TYPE: usize = 1;
const FUNCTION: usize = 3;
const MEMORY: usize = 5;
const GLOBAL: usize = 6;
const EXPORT: usize = 7;
const CODE: usize = 10;
const DATA: usize = 11;
const DATA_COUNT: usize = 12;

/// The order sections must come in: the data count goes before the code.
const ORDER: [usize; 12] = [1, 2, 3, 4, 5, 6, 7, 8, 9, DATA_COUNT, CODE, DATA];

/// The run-time library, taken apart.
pub struct Library<'a> {
    sections: [&'a [u8]; 13],
    exports: BTreeMap<&'a [u8], (u8, u32)>,
    /// The library's functions, its import included.
    pub functions: u32,
    pub globals: u32,
    /// Where the program's constants can start.
    pub data_start: u32,
    /// The address of the current line number.
    pub line_at: u32,
}

impl<'a> Library<'a> {
    pub fn open(module: &'a [u8]) -> Library<'a> {
        let mut sections: [&[u8]; 13] = [&[]; 13];
        let mut r = Reader::new(module);
        r.take(8);
        while r.at < module.len() {
            let id = r.byte() as usize;
            let body = r.name();
            if id != 0 && id < sections.len() {
                sections[id] = body;
            }
        }
        let mut exports = BTreeMap::new();
        let mut r = Reader::new(sections[EXPORT]);
        for _ in 0..r.u32() {
            let name = r.name();
            exports.insert(name, (r.byte(), r.u32()));
        }
        // Its only import is grassy.syscall.
        let functions = Reader::new(sections[FUNCTION]).u32() + 1;
        // Its globals are all i32 constants: type, mutability, i32.const n, end.
        let mut r = Reader::new(sections[GLOBAL]);
        let globals = r.u32();
        let mut values = Vec::new();
        for _ in 0..globals {
            r.take(3);
            values.push(r.i32() as u32);
            r.take(1);
        }
        let value = |name: &[u8]| values[exports[name].1 as usize];
        Library {
            data_start: value(b"__heap_base"),
            line_at: value(b"LINE"),
            sections,
            exports,
            functions,
            globals,
        }
    }

    pub fn function(&self, name: &str) -> u32 {
        match self.exports.get(name.as_bytes()) {
            Some((0, i)) => *i,
            _ => panic!(),
        }
    }

    /// Write a program: the library, the program's `funcs` numbered on from
    /// the library's, `globals` of the given types starting at zero, and
    /// `data` placed at `data_start`. `start` becomes `_start`.
    pub fn link(&self, funcs: &[Func], globals: &[u8], data: &[u8], start: u32) -> Vec<u8> {
        let mut out = b"\0asm\x01\0\0\0".to_vec();
        for id in ORDER {
            let old = self.sections[id];
            let mut new = Vec::new();
            // Vector sections: a count, then the items. Ours go at the end.
            let mut r = Reader::new(old);
            let mut extend = |added: u32| {
                uleb(&mut new, if old.is_empty() { 0 } else { r.u32() } + added);
                new.extend_from_slice(r.rest());
            };
            match id {
                TYPE => {
                    extend(funcs.len() as u32);
                    for f in funcs {
                        new.push(0x60);
                        uleb(&mut new, f.params.len() as u32);
                        new.extend_from_slice(&f.params);
                        uleb(&mut new, f.result.is_some() as u32);
                        new.extend(f.result);
                    }
                }
                FUNCTION => {
                    let types = Reader::new(self.sections[TYPE]).u32();
                    extend(funcs.len() as u32);
                    for i in 0..funcs.len() as u32 {
                        uleb(&mut new, types + i);
                    }
                }
                MEMORY => {
                    let bytes = self.data_start + data.len() as u32;
                    new.extend_from_slice(&[1, 0]);
                    uleb(&mut new, bytes.div_ceil(65536));
                }
                GLOBAL => {
                    extend(globals.len() as u32);
                    for t in globals {
                        new.extend_from_slice(&[*t, 1]);
                        if *t == F64 {
                            new.push(op::F64_CONST);
                            new.extend_from_slice(&[0; 8]);
                        } else {
                            new.extend_from_slice(&[op::I32_CONST, 0]);
                        }
                        new.push(op::END);
                    }
                }
                EXPORT => {
                    uleb(&mut new, 2);
                    for (name, kind, index) in [("memory", 2, 0), ("_start", 0, start)] {
                        uleb(&mut new, name.len() as u32);
                        new.extend_from_slice(name.as_bytes());
                        new.push(kind);
                        uleb(&mut new, index);
                    }
                }
                CODE => {
                    extend(funcs.len() as u32);
                    for f in funcs {
                        let mut body = Vec::new();
                        uleb(&mut body, f.locals.len() as u32);
                        for t in &f.locals {
                            body.extend_from_slice(&[1, *t]);
                        }
                        body.extend_from_slice(&f.code);
                        body.push(op::END);
                        uleb(&mut new, body.len() as u32);
                        new.extend_from_slice(&body);
                    }
                }
                DATA if !data.is_empty() => {
                    extend(1);
                    new.extend_from_slice(&[0, op::I32_CONST]);
                    sleb(&mut new, self.data_start as i32);
                    new.push(op::END);
                    uleb(&mut new, data.len() as u32);
                    new.extend_from_slice(data);
                }
                DATA_COUNT if !old.is_empty() && !data.is_empty() => extend(1),
                _ => new.extend_from_slice(old),
            }
            if !new.is_empty() {
                out.push(id as u8);
                uleb(&mut out, new.len() as u32);
                out.extend_from_slice(&new);
            }
        }
        out
    }
}


