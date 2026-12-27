//! Expressions. Each one's code leaves its value on the WebAssembly stack.
use crate::builtins::{find, Builtin, How, Kind};
use crate::compile::{kind_of, Compiler, Res};
use crate::lex::Tok;
use crate::wasm::{op, I64};
use alloc::format;

/// Binary operators, loosest first.
fn level(t: &Tok) -> Option<u32> {
    Some(match t {
        Tok::Word(w) => match w.as_str() {
            "XOR" => 1,
            "OR" => 2,
            "AND" => 3,
            "MOD" => 7,
            _ => return None,
        },
        Tok::Sign(s) => match s {
            b'=' | b'<' | b'>' | b'L' | b'G' | b'N' => 5,
            b'+' | b'-' => 6,
            b'\\' => 8,
            b'*' | b'/' => 9,
            b'^' => 11,
            _ => return None,
        },
        _ => return None,
    })
}
const NOT: u32 = 4;
const NEGATE: u32 = 10;
const DEEPEST: u32 = 60;

impl Compiler<'_> {
    pub fn number(&mut self) -> Res<()> {
        let k = self.expr(0)?;
        self.to_number(k)
    }

    pub fn string(&mut self) -> Res<()> {
        let at = self.at;
        if self.expr(0)? != Kind::Str {
            self.at = at;
            return Err(format!("Expected text {}", self.found()));
        }
        Ok(())
    }

    pub fn value(&mut self, kind: Kind) -> Res<()> {
        if kind == Kind::Str {
            self.string()
        } else {
            self.number()
        }
    }

    /// A test: leaves an i32 that is not zero when it is true.
    pub fn condition(&mut self) -> Res<()> {
        match self.expr(0)? {
            Kind::Bool => {}
            Kind::Num => {
                self.p.f64(0.0);
                self.p.op(op::F64_NE);
            }
            Kind::Str => return Err("A test needs a comparison, not text".into()),
        }
        Ok(())
    }

    pub fn to_number(&mut self, k: Kind) -> Res<()> {
        match k {
            Kind::Num => {}
            Kind::Bool => {
                self.p.op(op::F64_CONVERT_I32_S);
                self.p.op(op::F64_NEG);
            }
            Kind::Str => return Err("Expected a number, not text".into()),
        }
        Ok(())
    }

    /// For AND, OR, XOR and NOT, which work on the bits of whole numbers.
    fn to_bits(&mut self, k: Kind) -> Res<()> {
        self.to_number(k)?;
        self.p.trunc_i64();
        Ok(())
    }

    pub fn expr(&mut self, min: u32) -> Res<Kind> {
        self.nesting += 1;
        if self.nesting > DEEPEST {
            return Err("This expression is too deep".into());
        }
        let mut left = self.prefix()?;
        while let Some(l) = level(self.peek()) {
            if l < min {
                break;
            }
            let operator = self.next();
            left = self.binary(left, &operator, l)?;
        }
        self.nesting -= 1;
        Ok(left)
    }

    fn binary(&mut self, left: Kind, operator: &Tok, l: u32) -> Res<Kind> {
        if let Tok::Word(w) = operator {
            if w != "MOD" {
                return self.logic(left, w, l);
            }
        }
        let sign = match operator {
            Tok::Sign(s) => *s,
            _ => b'%', // MOD
        };
        if left == Kind::Str {
            let right = self.expr(l + 1)?;
            if right != Kind::Str {
                return Err("Text and a number cannot be mixed here".into());
            }
            if sign == b'+' {
                self.call("s_cat");
                self.temps = true;
                return Ok(Kind::Str);
            }
            let compare = match sign {
                b'=' => op::I32_EQ,
                b'N' => op::I32_NE,
                b'<' => op::I32_LT_S,
                b'>' => op::I32_GT_S,
                b'L' => op::I32_LE_S,
                b'G' => op::I32_GE_S,
                _ => return Err("Text can only be joined with + or compared".into()),
            };
            self.call("s_cmp");
            self.p.i32(0);
            self.p.op(compare);
            return Ok(Kind::Bool);
        }
        self.to_number(left)?;
        // Dividing by a constant needs no check for zero.
        let safe = matches!((self.peek(), self.toks.get(self.at + 1)),
            (Tok::Num(n), next) if *n != 0.0 && next.and_then(level).is_none_or(|x| x <= l));
        let right = self.expr(l + 1)?;
        if right == Kind::Str {
            return Err("Text and a number cannot be mixed here".into());
        }
        self.to_number(right)?;
        let code = match sign {
            b'+' => op::F64_ADD,
            b'-' => op::F64_SUB,
            b'*' => op::F64_MUL,
            b'/' if safe => op::F64_DIV,
            b'=' => op::F64_EQ,
            b'N' => op::F64_NE,
            b'<' => op::F64_LT,
            b'>' => op::F64_GT,
            b'L' => op::F64_LE,
            b'G' => op::F64_GE,
            _ => {
                self.call(match sign {
                    b'/' => "m_div",
                    b'\\' => "m_idiv",
                    b'^' => "m_pow",
                    _ => "m_mod",
                });
                return Ok(Kind::Num);
            }
        };
        self.p.op(code);
        Ok(if l == 5 { Kind::Bool } else { Kind::Num })
    }

    fn logic(&mut self, left: Kind, word: &str, l: u32) -> Res<Kind> {
        if left != Kind::Bool {
            self.to_bits(left)?;
        }
        let right = self.expr(l + 1)?;
        let (small, wide) = match word {
            "AND" => (op::I32_AND, op::I64_AND),
            "OR" => (op::I32_OR, op::I64_OR),
            _ => (op::I32_XOR, op::I64_XOR),
        };
        if left == Kind::Bool {
            if right == Kind::Bool {
                self.p.op(small);
                return Ok(Kind::Bool);
            }
            // The left side is a 0 or 1 under the right: widen it too.
            self.to_bits(right)?;
            let keep = self.p.local(I64);
            self.p.op_at(op::LOCAL_SET, keep);
            self.to_bits(Kind::Bool)?;
            self.p.op_at(op::LOCAL_GET, keep);
        } else {
            self.to_bits(right)?;
        }
        self.p.op(wide);
        self.p.op(op::F64_CONVERT_I64_S);
        Ok(Kind::Num)
    }

    fn prefix(&mut self) -> Res<Kind> {
        if self.take(b'-') {
            // A negative constant, unless ^ binds the number first.
            if let Tok::Num(n) = *self.peek() {
                if self.toks.get(self.at + 1) != Some(&Tok::Sign(b'^')) {
                    self.at += 1;
                    self.p.f64(-n);
                    return Ok(Kind::Num);
                }
            }
            let k = self.expr(NEGATE)?;
            self.to_number(k)?;
            self.p.op(op::F64_NEG);
            return Ok(Kind::Num);
        }
        if self.take(b'+') {
            let k = self.expr(NEGATE)?;
            self.to_number(k)?;
            return Ok(Kind::Num);
        }
        if self.take_word("NOT") {
            let k = self.expr(NOT)?;
            if k == Kind::Bool {
                self.p.op(op::I32_EQZ);
                return Ok(Kind::Bool);
            }
            // NOT x is -1 - x on whole numbers.
            self.to_number(k)?;
            self.p.op(op::F64_TRUNC);
            self.p.op(op::F64_NEG);
            self.p.f64(1.0);
            self.p.op(op::F64_SUB);
            return Ok(Kind::Num);
        }
        self.primary()
    }

    fn primary(&mut self) -> Res<Kind> {
        match self.peek().clone() {
            Tok::Num(n) => {
                self.at += 1;
                self.p.f64(n);
                Ok(Kind::Num)
            }
            Tok::Str(s) => {
                self.at += 1;
                let a = self.literal(&s);
                self.p.i32(a as i32);
                Ok(Kind::Str)
            }
            Tok::Sign(b'(') => {
                self.at += 1;
                let k = self.expr(0)?;
                self.need(b')')?;
                Ok(k)
            }
            Tok::Word(w) => {
                if let Some(b) = find(&w) {
                    self.at += 1;
                    return self.builtin(b);
                }
                let name = self.name()?;
                if let Some(s) = self.procs.get(&name) {
                    let own_result = self.p.name == name && !self.is(b'(');
                    if !own_result {
                        let Some(result) = s.result else {
                            return Err(format!("{name} is a SUB, which has no value"));
                        };
                        let brackets = self.take(b'(');
                        self.arguments(&name, brackets)?;
                        self.temps |= result == Kind::Str;
                        return Ok(result);
                    }
                }
                let kind = kind_of(&name);
                if self.is(b'(') {
                    self.element(&name)?;
                    self.p.memory(if kind == Kind::Str { op::I32_LOAD } else { op::F64_LOAD });
                } else {
                    let s = self.slot(&name);
                    self.get(s);
                }
                Ok(kind)
            }
            _ => Err(format!("Expected a value {}", self.found())),
        }
    }

    /// Push the address of an array element. The ( comes next.
    pub fn element(&mut self, name: &str) -> Res<()> {
        let Some(dims) = self.dims(name) else {
            return Err(format!("There is no array or FUNCTION named {name}. Arrays need a DIM."));
        };
        self.need(b'(')?;
        let s = self.slot(&format!("{name}("));
        self.get(s);
        self.number()?;
        if dims == 2 {
            if !self.take(b',') {
                return Err(format!("{name} has two dimensions"));
            }
            self.number()?;
        }
        if self.is(b',') {
            return Err(format!("{name} has {dims} dimension{}", if dims == 1 { "" } else { "s" }));
        }
        self.need(b')')?;
        self.call(if dims == 2 { "a_at2" } else { "a_at" });
        Ok(())
    }

    /// The arguments of a SUB or FUNCTION, and the call. A ( has been taken
    /// already if `brackets`.
    pub fn arguments(&mut self, name: &str, brackets: bool) -> Res<()> {
        let s = self.procs[name].clone();
        for (i, (_, kind)) in s.params.iter().enumerate() {
            if i > 0 && !self.take(b',') {
                return Err(format!("{name} needs {} values", s.params.len()));
            }
            self.value(*kind)?;
        }
        if self.is(b',') {
            return Err(format!("{name} needs {} values", s.params.len()));
        }
        if brackets {
            self.need(b')')?;
        }
        self.p.op_at(op::CALL, s.index);
        self.forget_line();
        Ok(())
    }

    fn builtin(&mut self, b: &'static Builtin) -> Res<Kind> {
        let brackets = self.take(b'(');
        let mut given = 0;
        if brackets && !b.args.is_empty() {
            let mut optional = false;
            for a in b.args.bytes() {
                if a == b'?' {
                    optional = true;
                    continue;
                }
                if (optional && self.is(b')')) || (given > 0 && !self.take(b',')) {
                    break;
                }
                self.value(if a == b's' { Kind::Str } else { Kind::Num })?;
                given += 1;
            }
        }
        let least = b.args.split('?').next().unwrap_or("").len();
        if given < least {
            return Err(format!("{} needs {least} value{}", b.name, if least == 1 { "" } else { "s" }));
        }
        match b.how {
            How::Op(code) => self.p.op(code),
            How::Call(f) => self.call(f),
            How::Special => match b.name {
                "RND" => {
                    if given == 0 {
                        self.p.f64(1.0);
                    }
                    self.call("m_rnd");
                }
                "MID$" => {
                    if given == 2 {
                        self.p.f64(4e9);
                    }
                    self.call("s_mid");
                }
                "TRIM$" | "LTRIM$" | "RTRIM$" => {
                    self.p.i32(match b.name {
                        "LTRIM$" => 1,
                        "RTRIM$" => 2,
                        _ => 3,
                    });
                    self.call("s_trim");
                }
                "SPACE$" => {
                    self.p.f64(32.0);
                    self.call("s_fill");
                }
                // STRING$(n, code) or STRING$(n, text), which repeats the
                // text's first character.
                "STRING$" => {
                    self.number()?;
                    self.need(b',')?;
                    match self.expr(0)? {
                        Kind::Str => self.call("s_asc"),
                        k => self.to_number(k)?,
                    }
                    self.call("s_fill");
                }
                // INSTR(text, find) or INSTR(start, text, find)
                "INSTR" => {
                    match self.expr(0)? {
                        Kind::Str => {
                            // The start goes under the text already there.
                            let text = self.p.local(crate::wasm::I32);
                            self.p.op_at(op::LOCAL_SET, text);
                            self.p.f64(1.0);
                            self.p.op_at(op::LOCAL_GET, text);
                        }
                        k => {
                            self.to_number(k)?;
                            self.need(b',')?;
                            self.string()?;
                        }
                    }
                    self.need(b',')?;
                    self.string()?;
                    self.call("s_instr");
                }
                _ => {
                    for _ in given..5 {
                        self.p.f64(0.0);
                    }
                    self.call("sys");
                }
            },
        }
        if brackets {
            self.need(b')')?;
        }
        self.temps |= b.result == Kind::Str;
        Ok(b.result)
    }
}
