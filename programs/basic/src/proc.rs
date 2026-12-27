//! The code of one SUB, FUNCTION or main program as it is being written.
//!
//! BASIC can GOTO anywhere, but WebAssembly only has nested blocks. So the
//! code is cut into numbered parts at every place something can jump to, and
//! laid out like this:
//!
//! ```text
//! loop
//!   block block block
//!     br_table part        ; go to the part whose number is in `part`
//!   end  part 0
//!   end  part 1
//!   end  part 2
//! end
//! ```
//!
//! A jump forward leaves the right number of blocks. A jump back sets `part`
//! and goes round the loop. Where the parts are is only known at the end, so
//! jumps are kept as fixups until then.
use crate::wasm::{op, sleb, uleb, Func, F64, I32};
use alloc::collections::BTreeMap;
use alloc::string::String;
use alloc::vec;
use alloc::vec::Vec;

pub type Label = usize;

#[derive(Clone, Copy)]
enum Fix {
    Jump(Label),
    /// Jump if the i32 on the stack is not zero.
    JumpIf(Label),
    /// Push the label's part number.
    Number(Label),
    /// Go to the part whose number is in `part`.
    Dispatch,
}

#[derive(Clone, Copy)]
pub enum Slot {
    Local(u32),
    Global(u32),
}

#[derive(Default)]
pub struct Proc {
    pub name: String,
    pub params: Vec<u8>,
    /// The local that holds a FUNCTION's result, and its type.
    pub result: Option<(u32, u8)>,
    pub locals: Vec<u8>,
    pub vars: BTreeMap<String, Slot>,
    pub code: Vec<u8>,
    fixes: Vec<(usize, u32, Fix)>,
    /// Where each part after the first begins: its code, and its jumps.
    parts: Vec<(usize, usize)>,
    /// The part each label begins, once it is placed.
    placed: Vec<Option<u32>>,
    /// How many WebAssembly IFs the code being written is inside.
    pub depth: u32,
    /// Labels written in the program: number, and the line that first used
    /// or placed each.
    pub names: BTreeMap<String, (Label, u32)>,
    /// Strings and arrays to free at the end.
    pub strings: Vec<u32>,
    pub arrays: Vec<u32>,
    pub mark: Option<u32>,
    pub gosub_base: Option<u32>,
}

impl Proc {
    pub fn local(&mut self, ty: u8) -> u32 {
        self.locals.push(ty);
        (self.params.len() + self.locals.len() - 1) as u32
    }

    pub fn op(&mut self, op: u8) {
        self.code.push(op);
    }

    /// An instruction with an index, such as a call or a local.
    pub fn op_at(&mut self, op: u8, index: u32) {
        self.code.push(op);
        uleb(&mut self.code, index);
    }

    pub fn i32(&mut self, n: i32) {
        self.code.push(op::I32_CONST);
        sleb(&mut self.code, n);
    }

    pub fn f64(&mut self, n: f64) {
        self.code.push(op::F64_CONST);
        self.code.extend_from_slice(&n.to_le_bytes());
    }

    /// A load or store at the address on the stack.
    pub fn memory(&mut self, op: u8) {
        let align = if op == op::F64_LOAD || op == op::F64_STORE { 3 } else { 2 };
        self.code.extend_from_slice(&[op, align, 0]);
    }

    pub fn trunc_i32(&mut self) {
        self.code.extend_from_slice(&[0xFC, 2]); // i32.trunc_sat_f64_s
    }

    pub fn trunc_i64(&mut self) {
        self.code.extend_from_slice(&[0xFC, 6]); // i64.trunc_sat_f64_s
    }

    pub fn label(&mut self) -> Label {
        self.placed.push(None);
        self.placed.len() - 1
    }

    pub fn place(&mut self, l: Label) {
        // Two labels in one spot share a part.
        let here = (self.code.len(), self.fixes.len());
        if self.parts.last() != Some(&here) {
            self.parts.push(here);
        }
        self.placed[l] = Some(self.parts.len() as u32);
    }

    pub fn is_placed(&self, l: Label) -> bool {
        self.placed[l].is_some()
    }

    fn fix(&mut self, f: Fix) {
        self.fixes.push((self.code.len(), self.depth, f));
    }

    pub fn jump(&mut self, l: Label) {
        self.fix(Fix::Jump(l));
    }

    pub fn jump_if(&mut self, l: Label) {
        self.fix(Fix::JumpIf(l));
    }

    pub fn number_of(&mut self, l: Label) {
        self.fix(Fix::Number(l));
    }

    /// Jump to the part number on the stack. `part` is the first local.
    pub fn dispatch(&mut self) {
        let part = self.params.len() as u32;
        self.op_at(op::LOCAL_SET, part);
        self.fix(Fix::Dispatch);
    }

    /// Put the parts together between `before` and `after`.
    pub fn finish(self, before: Vec<u8>, after: Vec<u8>) -> Func {
        let part = self.params.len() as u32;
        let last = self.parts.len();
        let mut out = before;
        if last > 0 {
            out.extend_from_slice(&[op::LOOP, op::EMPTY]);
            for _ in 0..=last {
                out.extend_from_slice(&[op::BLOCK, op::EMPTY]);
            }
            out.push(op::LOCAL_GET);
            uleb(&mut out, part);
            out.push(op::BR_TABLE);
            uleb(&mut out, last as u32);
            for i in 0..=last {
                uleb(&mut out, i as u32);
            }
            out.push(op::END);
        }
        let (mut at, mut fixed) = (0, 0);
        for i in 0..=last {
            let (to, fixed_to) = self.parts.get(i).copied().unwrap_or((self.code.len(), self.fixes.len()));
            for (where_, depth, fix) in &self.fixes[fixed..fixed_to] {
                out.extend_from_slice(&self.code[at..*where_]);
                at = *where_;
                let target = |l: Label| self.placed[l].unwrap_or(0) as usize;
                let round = (last - i) as u32 + depth;
                match *fix {
                    Fix::Number(l) => {
                        out.push(op::I32_CONST);
                        sleb(&mut out, target(l) as i32);
                    }
                    Fix::Dispatch => {
                        out.push(op::BR);
                        uleb(&mut out, round);
                    }
                    Fix::Jump(l) | Fix::JumpIf(l) if target(l) > i => {
                        out.push(if matches!(fix, Fix::Jump(_)) { op::BR } else { op::BR_IF });
                        uleb(&mut out, (target(l) - i - 1) as u32 + depth);
                    }
                    Fix::Jump(l) | Fix::JumpIf(l) => {
                        let test = matches!(fix, Fix::JumpIf(_));
                        if test {
                            out.extend_from_slice(&[op::IF, op::EMPTY]);
                        }
                        out.push(op::I32_CONST);
                        sleb(&mut out, target(l) as i32);
                        out.push(op::LOCAL_SET);
                        uleb(&mut out, part);
                        out.push(op::BR);
                        uleb(&mut out, round + test as u32);
                        if test {
                            out.push(op::END);
                        }
                    }
                }
            }
            out.extend_from_slice(&self.code[at..to]);
            (at, fixed) = (to, fixed_to);
            if last > 0 {
                // Closes the block that part i + 1 follows, or the loop.
                out.push(op::END);
            }
        }
        out.extend_from_slice(&after);
        Func { params: self.params, result: self.result.map(|r| r.1), locals: self.locals, code: out }
    }

    pub fn new(name: &str, params: Vec<u8>) -> Proc {
        Proc { name: name.into(), params, locals: vec![I32], ..Default::default() }
    }

    pub fn is_string_type(ty: u8) -> bool {
        ty != F64
    }
}
