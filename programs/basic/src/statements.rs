//! Statements.
use crate::builtins::{Kind, KEYWORDS};
use crate::compile::{Block, Compiler, Res, What, EXIT, MAIN};
use crate::lex::Tok;
use crate::proc::Slot;
use crate::wasm::{op, F64, I32};
use alloc::format;
use alloc::string::String;
use alloc::vec::Vec;

impl Compiler<'_> {
    /// Statements up to the end of the line, or up to an ELSE that belongs
    /// to an IF earlier on the line.
    pub fn statements(&mut self) -> Res<()> {
        loop {
            while self.take(b':') {}
            if *self.peek() == Tok::End || (self.is_word("ELSE") && (self.inline_ifs > 0 || !self.in_block_if())) {
                return Ok(());
            }
            self.statement()?;
            self.free_temps();
            if !self.is_word("ELSE") {
                self.end_of_statement()?;
            }
        }
    }

    fn in_block_if(&self) -> bool {
        matches!(self.blocks.last(), Some(Block { what: What::If { .. }, .. }))
    }

    fn at_end(&self) -> bool {
        matches!(self.peek(), Tok::End | Tok::Sign(b':')) || self.is_word("ELSE")
    }

    pub fn end_of_statement(&mut self) -> Res<()> {
        if self.at_end() {
            Ok(())
        } else {
            Err(format!("Expected the end of the statement {}", self.found()))
        }
    }

    fn statement(&mut self) -> Res<()> {
        if self.take(b'?') {
            return self.print();
        }
        let Tok::Word(w) = self.peek().clone() else {
            return Err(format!("Expected a statement {}", self.found()));
        };
        if !KEYWORDS.contains(&w.as_str()) {
            if self.procs.get(&w).is_some_and(|p| p.result.is_none()) {
                self.at += 1;
                return self.call_sub(&w);
            }
            return self.assign();
        }
        self.at += 1;
        match w.as_str() {
            "LET" => self.assign(),
            "CONST" => self.assign(),
            "PRINT" => self.print(),
            "INPUT" => self.input(),
            "LINE" => {
                self.need_word("INPUT")?;
                self.line_input()
            }
            "IF" => self.if_(),
            "ELSEIF" | "ELSE" => self.else_(w == "ELSEIF"),
            "FOR" => self.for_(),
            "NEXT" => self.next_(),
            "WHILE" => {
                let (top, end) = self.loop_labels();
                self.place(top);
                self.jump_unless(end)?;
                self.open(What::While { top }, end);
                Ok(())
            }
            "WEND" => {
                let b = self.close("WEND")?;
                if let What::While { top } = b.what {
                    self.jump(top);
                }
                self.place(b.end);
                Ok(())
            }
            "DO" => {
                let (top, end) = self.loop_labels();
                self.place(top);
                let tested = !self.at_end();
                if self.take_word("WHILE") {
                    self.jump_unless(end)?;
                } else if self.take_word("UNTIL") {
                    self.condition()?;
                    self.jump_if(end);
                }
                self.open(What::Do { top, tested }, end);
                Ok(())
            }
            "LOOP" => self.loop_(),
            "SELECT" => self.select(),
            "CASE" => self.case(),
            "EXIT" => self.exit(),
            "GOTO" => {
                let l = self.label_named_here()?;
                self.jump(l);
                Ok(())
            }
            "GOSUB" => {
                let l = self.label_named_here()?;
                self.gosub(l);
                Ok(())
            }
            "RETURN" => {
                let base = self.gosub_base();
                self.p.op_at(op::LOCAL_GET, base);
                self.call("g_pop");
                self.p.dispatch();
                Ok(())
            }
            "ON" => self.on(),
            "CALL" => {
                let name = self.name()?;
                if !self.procs.get(&name).is_some_and(|p| p.result.is_none()) {
                    return Err(format!("There is no SUB named {name}"));
                }
                self.call_sub(&name)
            }
            "DIM" => self.dim(),
            "DATA" => {
                while let Tok::Data(_) = self.peek() {
                    self.at += 1;
                }
                Ok(())
            }
            "READ" => loop {
                let (t, kind) = self.target()?;
                self.call(if kind == Kind::Str { "d_str" } else { "d_num" });
                self.store(t, kind);
                if !self.take(b',') {
                    return Ok(());
                }
            },
            "RESTORE" => {
                let mut to = 0;
                if let Some(l) = if self.at_end() { None } else { self.target_here() } {
                    to = *self.data_at.get(&l).ok_or(format!("There is no label {l}"))?;
                }
                self.p.i32(to as i32);
                self.call("d_restore");
                Ok(())
            }
            "END" => {
                for (word, start) in [("IF", "END IF"), ("SELECT", "END SELECT")] {
                    if self.take_word(word) {
                        return self.end_block(start);
                    }
                }
                self.call("halt");
                Ok(())
            }
            "STOP" => {
                self.call("halt");
                Ok(())
            }
            "OPEN" => self.open_file(),
            "CLOSE" => {
                if self.at_end() {
                    self.call("f_close_all");
                    return Ok(());
                }
                loop {
                    self.take(b'#');
                    self.number()?;
                    self.call("f_close");
                    if !self.take(b',') {
                        return Ok(());
                    }
                }
            }
            "KILL" => {
                self.string()?;
                self.call("f_kill");
                Ok(())
            }
            "SHELL" => {
                self.string()?;
                self.call("shell");
                Ok(())
            }
            "CLS" => {
                self.call("cls");
                Ok(())
            }
            "LOCATE" => {
                self.pair(1.0)?;
                self.call("locate");
                Ok(())
            }
            "COLOR" => {
                self.pair(-1.0)?;
                self.call("color");
                Ok(())
            }
            "SLEEP" => {
                self.number()?;
                self.call("sleep");
                Ok(())
            }
            "POKE" => {
                self.number()?;
                self.need(b',')?;
                self.number()?;
                self.call("poke");
                Ok(())
            }
            "RANDOMIZE" => {
                if self.at_end() {
                    self.call("timer");
                } else {
                    self.number()?;
                }
                self.call("m_randomize");
                Ok(())
            }
            "SUB" | "FUNCTION" => Err(format!("{w} must start its line")),
            _ => Err(format!("{w} cannot start a statement")),
        }
    }

    /// One number, and a second that may be left out.
    fn pair(&mut self, second: f64) -> Res<()> {
        self.number()?;
        if self.take(b',') {
            self.number()
        } else {
            self.p.f64(second);
            Ok(())
        }
    }

    fn assign(&mut self) -> Res<()> {
        let start = self.at;
        if let (Tok::Word(w), next) = (self.peek().clone(), self.toks.get(self.at + 1)) {
            if !matches!(next, Some(Tok::Sign(b'=' | b'('))) {
                return Err(format!("I don't know the command {w}"));
            }
        }
        let (t, kind) = self.target()?;
        if !self.is(b'=') {
            self.at = start;
            return Err(format!("Expected = after {}", self.found().trim_start_matches("before ")));
        }
        self.at += 1;
        self.value(kind)?;
        self.store(t, kind);
        Ok(())
    }

    fn call_sub(&mut self, name: &str) -> Res<()> {
        // Brackets hold the whole list only if they close at the end:
        // SHOW (A), B passes two values.
        let mut brackets = self.is(b'(');
        if brackets {
            let mut depth = 0;
            for (i, t) in self.toks[self.at..].iter().enumerate() {
                match t {
                    Tok::Sign(b'(') => depth += 1,
                    Tok::Sign(b')') => depth -= 1,
                    _ => {}
                }
                if depth == 0 {
                    let after = self.toks.get(self.at + i + 1);
                    brackets = matches!(after, None | Some(Tok::End | Tok::Sign(b':')))
                        || after == Some(&Tok::Word("ELSE".into()));
                    break;
                }
            }
        }
        if brackets {
            self.at += 1;
        }
        self.arguments(name, brackets)
    }

    fn dim(&mut self) -> Res<()> {
        self.take_word("SHARED");
        loop {
            let name = self.name()?;
            if self.take(b'(') {
                let s = self.slot(&format!("{name}("));
                self.get(s);
                self.p.i32(name.ends_with('$') as i32);
                self.pair(-1.0)?;
                self.need(b')')?;
                self.call("a_dim");
                self.set(s);
            }
            if self.is_word("AS") {
                return Err("Types come from the name: end it with $ for text, and leave out AS".into());
            }
            if !self.take(b',') {
                return Ok(());
            }
        }
    }

    // --------------------------------------------------------- printing

    fn print(&mut self) -> Res<()> {
        if self.take(b'#') {
            self.number()?;
            self.call("p_file");
            if !self.at_end() {
                self.need(b',')?;
            }
        }
        let mut new_line = true;
        while !self.at_end() {
            if self.take(b';') {
                new_line = false;
                continue;
            }
            if self.take(b',') {
                self.call("p_zone");
                new_line = false;
                continue;
            }
            new_line = true;
            let tab = self.is_word("TAB");
            if tab || self.is_word("SPC") {
                self.at += 1;
                self.need(b'(')?;
                self.number()?;
                self.need(b')')?;
                self.call(if tab { "p_tab" } else { "p_spc" });
                continue;
            }
            match self.expr(0)? {
                Kind::Str => self.call("p_str"),
                k => {
                    self.to_number(k)?;
                    self.call("p_num");
                }
            }
        }
        if new_line {
            self.call("p_line");
        }
        self.call("p_end");
        Ok(())
    }

    /// The question before INPUT's variables, with "? " unless a comma
    /// follows it.
    fn prompt(&mut self, mark: &[u8]) -> Res<u32> {
        self.take(b';');
        let Tok::Str(s) = self.peek().clone() else { return Ok(self.literal(mark)) };
        self.at += 1;
        if self.take(b';') {
            return Ok(self.literal(&[&s[..], mark].concat()));
        }
        self.need(b',')?;
        Ok(self.literal(&s))
    }

    fn input(&mut self) -> Res<()> {
        if self.take(b'#') {
            let file = self.p.local(F64);
            self.number()?;
            self.p.op_at(op::LOCAL_SET, file);
            while self.take(b',') {
                let (t, kind) = self.target()?;
                self.p.op_at(op::LOCAL_GET, file);
                self.call(if kind == Kind::Str { "f_str" } else { "f_num" });
                self.temps |= kind == Kind::Str;
                self.store(t, kind);
            }
            return Ok(());
        }
        let prompt = self.prompt(b"? ")?;
        // Look ahead for the kinds of the variables: the whole line is
        // checked before any of them changes.
        let mut kinds = Vec::new();
        let mut depth = 0;
        let mut fresh = true;
        for t in &self.toks[self.at..] {
            match t {
                Tok::Sign(b'(') => depth += 1,
                Tok::Sign(b')') => depth -= 1,
                Tok::Sign(b',') if depth == 0 => fresh = true,
                Tok::Sign(b':') | Tok::End => break,
                Tok::Word(w) if fresh => {
                    kinds.push(if w.ends_with('$') { b'S' } else { b'N' });
                    fresh = false;
                }
                _ => {}
            }
        }
        let kinds = self.literal(&kinds);
        self.p.i32(prompt as i32);
        self.p.i32(kinds as i32);
        self.call("i_ask");
        loop {
            let (t, kind) = self.target()?;
            self.call(if kind == Kind::Str { "i_str" } else { "i_num" });
            self.temps |= kind == Kind::Str;
            self.store(t, kind);
            if !self.take(b',') {
                return Ok(());
            }
        }
    }

    fn line_input(&mut self) -> Res<()> {
        let mut from = "i_line";
        let mut prompt = 0;
        let file = self.p.local(F64);
        if self.take(b'#') {
            self.number()?;
            self.p.op_at(op::LOCAL_SET, file);
            self.need(b',')?;
            from = "f_line";
        } else {
            prompt = self.prompt(b"")?;
        }
        let (t, kind) = self.target()?;
        if kind != Kind::Str {
            return Err("LINE INPUT needs a text variable, ending in $".into());
        }
        if from == "f_line" {
            self.p.op_at(op::LOCAL_GET, file);
        } else {
            self.p.i32(prompt as i32);
        }
        self.call(from);
        self.temps = true;
        self.store(t, kind);
        Ok(())
    }

    fn open_file(&mut self) -> Res<()> {
        self.string()?;
        self.need_word("FOR")?;
        let mode = match self.next() {
            Tok::Word(w) if w == "INPUT" => 0,
            Tok::Word(w) if w == "OUTPUT" => 1,
            Tok::Word(w) if w == "APPEND" => 2,
            _ => return Err("OPEN file FOR needs INPUT, OUTPUT or APPEND".into()),
        };
        self.p.i32(mode);
        self.need_word("AS")?;
        self.take(b'#');
        self.number()?;
        self.call("f_open");
        Ok(())
    }

    // ------------------------------------------------------------ jumps

    fn label_named_here(&mut self) -> Res<usize> {
        match self.target_here() {
            Some(name) => Ok(self.named_label(name)),
            None => Err(format!("Expected a line number or label {}", self.found())),
        }
    }

    /// Jump if the test that comes next is false.
    fn jump_unless(&mut self, l: usize) -> Res<()> {
        self.condition()?;
        self.p.op(op::I32_EQZ);
        self.jump_if(l);
        Ok(())
    }

    fn gosub_base(&mut self) -> u32 {
        if let Some(b) = self.p.gosub_base {
            return b;
        }
        let b = self.p.local(I32);
        self.p.gosub_base = Some(b);
        b
    }

    fn gosub(&mut self, to: usize) {
        self.gosub_base();
        let back = self.p.label();
        self.p.number_of(back);
        self.call("g_push");
        self.jump(to);
        self.place(back);
    }

    fn on(&mut self) -> Res<()> {
        self.number()?;
        self.p.trunc_i32();
        let which = self.p.local(I32);
        self.p.op_at(op::LOCAL_SET, which);
        let gosub = self.take_word("GOSUB");
        if !gosub {
            self.need_word("GOTO")?;
        }
        let back = self.p.label();
        if gosub {
            self.gosub_base();
        }
        let mut n = 1;
        loop {
            let to = self.label_named_here()?;
            let skip = self.p.label();
            self.p.op_at(op::LOCAL_GET, which);
            self.p.i32(n);
            if gosub {
                self.p.op(op::I32_NE);
                self.jump_if(skip);
                self.p.number_of(back);
                self.call("g_push");
                self.jump(to);
                self.place(skip);
            } else {
                self.p.op(op::I32_EQ);
                self.jump_if(to);
            }
            n += 1;
            if !self.take(b',') {
                break;
            }
        }
        if gosub {
            self.place(back);
        }
        Ok(())
    }

    fn exit(&mut self) -> Res<()> {
        let Tok::Word(w) = self.next() else { return Err("EXIT needs FOR, WHILE, DO, SUB or FUNCTION".into()) };
        let end = match w.as_str() {
            "SUB" | "FUNCTION" => {
                if self.p.name == MAIN || (w == "FUNCTION") != self.p.result.is_some() {
                    return Err(format!("EXIT {w} outside a {w}"));
                }
                self.named_label(EXIT.into())
            }
            "FOR" | "WHILE" | "DO" => {
                match self.blocks.iter().rev().find(|b| b.what.name().0 == w) {
                    Some(b) => b.end,
                    None => return Err(format!("EXIT {w} outside a {w} loop")),
                }
            }
            _ => return Err("EXIT needs FOR, WHILE, DO, SUB or FUNCTION".into()),
        };
        self.jump(end);
        Ok(())
    }

    // ----------------------------------------------------------- blocks

    fn open(&mut self, what: What, end: usize) {
        self.blocks.push(Block { line: self.line, what, end });
    }

    fn close(&mut self, ending: &str) -> Res<Block> {
        match self.blocks.pop() {
            Some(b) if b.what.name().1 == ending => Ok(b),
            Some(b) => {
                let (start, wanted) = b.what.name();
                Err(format!("{ending} here, but the {start} on line {} needs {wanted} first", b.line))
            }
            None => Err(format!("{ending} has nothing to end")),
        }
    }

    fn loop_labels(&mut self) -> (usize, usize) {
        (self.p.label(), self.p.label())
    }

    fn end_block(&mut self, ending: &str) -> Res<()> {
        let b = self.close(ending)?;
        if let What::If { next, .. } | What::Select { next, .. } = b.what {
            if !self.p.is_placed(next) {
                self.place(next);
            }
        }
        self.place(b.end);
        Ok(())
    }

    fn loop_(&mut self) -> Res<()> {
        let b = self.close("LOOP")?;
        let What::Do { top, tested } = b.what else { return Ok(()) };
        if tested && !self.at_end() {
            return Err("DO and LOOP cannot both have a test".into());
        }
        if self.take_word("WHILE") {
            self.condition()?;
            self.jump_if(top);
        } else if self.take_word("UNTIL") {
            self.jump_unless(top)?;
        } else {
            self.jump(top);
        }
        self.place(b.end);
        Ok(())
    }

    fn for_(&mut self) -> Res<()> {
        let name = self.name()?;
        if name.ends_with('$') || self.is(b'(') {
            return Err("FOR needs a plain number variable".into());
        }
        let var = self.slot(&name);
        self.need(b'=')?;
        self.number()?;
        self.set(var);
        self.need_word("TO")?;
        let limit = self.p.local(F64);
        self.number()?;
        self.p.op_at(op::LOCAL_SET, limit);
        let mut step = None;
        let mut fixed_step = 1.0;
        if self.take_word("STEP") {
            let sign = if self.is(b'-') { -1.0 } else { 1.0 };
            let at = self.at + (sign < 0.0) as usize;
            match (self.toks.get(at), self.toks.get(at + 1)) {
                (Some(Tok::Num(n)), None | Some(Tok::End | Tok::Sign(b':'))) => {
                    fixed_step = sign * n;
                    self.at = at + 1;
                }
                _ => {
                    let s = self.p.local(F64);
                    self.number()?;
                    self.p.op_at(op::LOCAL_SET, s);
                    step = Some(s);
                }
            }
        }
        let (top, end) = self.loop_labels();
        self.place(top);
        self.get(var);
        self.p.op_at(op::LOCAL_GET, limit);
        match step {
            // Past the limit in the direction of the step.
            Some(s) => {
                self.p.op(op::F64_SUB);
                self.p.op_at(op::LOCAL_GET, s);
                self.p.op(op::F64_MUL);
                self.p.f64(0.0);
                self.p.op(op::F64_GT);
            }
            None => self.p.op(if fixed_step < 0.0 { op::F64_LT } else { op::F64_GT }),
        }
        self.jump_if(end);
        self.open(What::For { name, var, step, fixed_step, top }, end);
        Ok(())
    }

    fn next_(&mut self) -> Res<()> {
        loop {
            let b = self.close("NEXT")?;
            let What::For { name, var, step, fixed_step, top } = b.what else { return Ok(()) };
            if !self.at_end() {
                let named = self.name()?;
                if named != name {
                    return Err(format!("NEXT {named} here, but the FOR on line {} uses {name}", b.line));
                }
            }
            self.get(var);
            match step {
                Some(s) => self.p.op_at(op::LOCAL_GET, s),
                None => self.p.f64(fixed_step),
            }
            self.p.op(op::F64_ADD);
            self.set(var);
            self.jump(top);
            self.place(b.end);
            if !self.take(b',') {
                return Ok(());
            }
        }
    }

    fn if_(&mut self) -> Res<()> {
        self.condition()?;
        if self.is_word("GOTO") {
            // IF x GOTO 10 needs no THEN.
        } else {
            self.need_word("THEN")?;
            if *self.peek() == Tok::End {
                self.p.op(op::I32_EQZ);
                let (next, end) = self.loop_labels();
                self.jump_if(next);
                self.open(What::If { next, had_else: false }, end);
                return Ok(());
            }
        }
        // An IF on one line becomes a WebAssembly IF, unless something in it
        // needs a place to jump to.
        let plain = !self.toks[self.at..].iter().any(|t| {
            matches!(t, Tok::Word(w) if matches!(w.as_str(),
                "GOSUB" | "FOR" | "WHILE" | "DO" | "SELECT" | "NEXT" | "WEND" | "LOOP" | "CASE" | "ON"))
        });
        let open_before = self.blocks.len();
        self.inline_ifs += 1;
        self.free_temps();
        if plain {
            self.p.code.extend_from_slice(&[op::IF, op::EMPTY]);
            self.p.depth += 1;
            self.branch()?;
            if self.take_word("ELSE") {
                self.p.op(op::ELSE);
                self.forget_line();
                self.branch()?;
            }
            self.p.op(op::END);
            self.p.depth -= 1;
            self.forget_line();
        } else {
            let (other, end) = self.loop_labels();
            self.p.op(op::I32_EQZ);
            self.jump_if(other);
            self.branch()?;
            if self.take_word("ELSE") {
                self.jump(end);
                self.place(other);
                self.branch()?;
            } else {
                self.place(other);
            }
            self.place(end);
        }
        self.inline_ifs -= 1;
        if self.blocks.len() != open_before {
            return Err("A loop inside a one-line IF must start and end inside it".into());
        }
        Ok(())
    }

    /// What follows THEN or ELSE on the same line.
    fn branch(&mut self) -> Res<()> {
        if let Tok::Num(_) = self.peek() {
            let l = self.label_named_here()?;
            self.jump(l);
        }
        self.statements()
    }

    /// ELSE or ELSEIF of an IF that spans lines.
    fn else_(&mut self, test: bool) -> Res<()> {
        let word = if test { "ELSEIF" } else { "ELSE" };
        let Some(Block { what: What::If { next, had_else }, end, .. }) = self.blocks.last_mut() else {
            return Err(format!("{word} without IF"));
        };
        if *had_else {
            return Err(format!("{word} after ELSE"));
        }
        let (old, end) = (*next, *end);
        *had_else = !test;
        self.jump(end);
        self.place(old);
        if test {
            let new = self.p.label();
            self.jump_unless(new)?;
            self.need_word("THEN")?;
            if let Some(Block { what: What::If { next, .. }, .. }) = self.blocks.last_mut() {
                *next = new;
            }
        }
        // More can follow on the same line.
        if !self.at_end() {
            self.statements()?;
        }
        Ok(())
    }

    fn select(&mut self) -> Res<()> {
        self.need_word("CASE")?;
        let kind = self.expr(0)?;
        let string = kind == Kind::Str;
        let value;
        if string {
            // Kept like a variable, so it is freed like one.
            let hidden: String = format!("*SELECT{}$", self.p.locals.len());
            let Slot::Local(l) = self.slot(&hidden) else { return Ok(()) };
            value = l;
            let given = self.p.local(I32);
            self.p.op_at(op::LOCAL_SET, given);
            self.p.op_at(op::LOCAL_GET, value);
            self.p.op_at(op::LOCAL_GET, given);
            self.call("s_set");
        } else {
            self.to_number(kind)?;
            value = self.p.local(F64);
        }
        self.p.op_at(op::LOCAL_SET, value);
        let (next, end) = self.loop_labels();
        self.jump(next);
        self.open(What::Select { value, string, next }, end);
        Ok(())
    }

    fn case(&mut self) -> Res<()> {
        let Some(Block { what: What::Select { value, string, next }, end, .. }) = self.blocks.last() else {
            return Err("CASE without SELECT CASE".into());
        };
        let (value, string, old, end) = (*value, *string, *next, *end);
        if self.p.is_placed(old) {
            return Err("CASE after CASE ELSE".into());
        }
        self.jump(end);
        self.place(old);
        if self.take_word("ELSE") {
            return Ok(());
        }
        let mut first = true;
        loop {
            if self.take_word("IS") {
                let test = match self.next() {
                    Tok::Sign(s) if b"=<>LGN".contains(&s) => s,
                    _ => return Err("CASE IS needs a comparison such as < or >=".into()),
                };
                self.case_test(value, string, test)?;
            } else {
                // A range needs its lower end first: value >= low.
                let start = self.at;
                let from = self.p.code.len();
                self.case_test(value, string, b'=')?;
                if self.is_word("TO") {
                    self.p.code.truncate(from);
                    self.at = start;
                    self.forget_line();
                    self.case_test(value, string, b'G')?;
                    self.need_word("TO")?;
                    self.case_test(value, string, b'L')?;
                    self.p.op(op::I32_AND);
                }
            }
            if !first {
                self.p.op(op::I32_OR);
            }
            first = false;
            if !self.take(b',') {
                break;
            }
        }
        self.p.op(op::I32_EQZ);
        let new = self.p.label();
        self.jump_if(new);
        if let Some(Block { what: What::Select { next, .. }, .. }) = self.blocks.last_mut() {
            *next = new;
        }
        Ok(())
    }

    /// Push whether the SELECT value compares this way with what comes next.
    fn case_test(&mut self, value: u32, string: bool, test: u8) -> Res<()> {
        self.p.op_at(op::LOCAL_GET, value);
        self.value(if string { Kind::Str } else { Kind::Num })?;
        let (text, number) = match test {
            b'=' => (op::I32_EQ, op::F64_EQ),
            b'N' => (op::I32_NE, op::F64_NE),
            b'<' => (op::I32_LT_S, op::F64_LT),
            b'>' => (op::I32_GT_S, op::F64_GT),
            b'L' => (op::I32_LE_S, op::F64_LE),
            _ => (op::I32_GE_S, op::F64_GE),
        };
        if string {
            self.call("s_cmp");
            self.p.i32(0);
            self.p.op(text);
        } else {
            self.p.op(number);
        }
        Ok(())
    }
}
