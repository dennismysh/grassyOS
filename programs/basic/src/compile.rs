//! The compiler: one pass over the lines to find SUBs, arrays, labels and
//! DATA, then one that writes the code.
use crate::builtins::{find, Kind, CANNOT_FAIL, KEYWORDS};
use crate::lex::{lines, Line, Tok};
use crate::proc::{Label, Proc, Slot};
use crate::wasm::{op, Func, Library, F64, I32};
use alloc::collections::{BTreeMap, BTreeSet};
use alloc::format;
use alloc::string::{String, ToString};
use alloc::vec::Vec;

pub type Res<T> = Result<T, String>;

/// What a SUB or FUNCTION looks like to a caller.
#[derive(Clone)]
pub struct Signature {
    pub params: Vec<(String, Kind)>,
    pub result: Option<Kind>,
    pub index: u32,
}

/// Where an assignment goes. An element's address is already on the stack.
pub enum Target {
    Var(Slot),
    Element,
}

/// A loop, IF or SELECT that has begun and not ended.
pub struct Block {
    pub line: u32,
    pub what: What,
    /// Where EXIT goes, and where the statement ends.
    pub end: Label,
}

pub enum What {
    For { name: String, var: Slot, step: Option<u32>, fixed_step: f64, top: Label },
    While { top: Label },
    Do { top: Label, tested: bool },
    If { next: Label, had_else: bool },
    Select { value: u32, string: bool, next: Label },
}

impl What {
    pub fn name(&self) -> (&'static str, &'static str) {
        match self {
            What::For { .. } => ("FOR", "NEXT"),
            What::While { .. } => ("WHILE", "WEND"),
            What::Do { .. } => ("DO", "LOOP"),
            What::If { .. } => ("IF", "END IF"),
            What::Select { .. } => ("SELECT", "END SELECT"),
        }
    }
}

pub struct Compiler<'a> {
    pub library: Library<'a>,
    pub procs: BTreeMap<String, Signature>,
    /// Variables every SUB can see.
    shared: BTreeSet<String>,
    globals: Vec<u8>,
    global_slots: BTreeMap<String, Slot>,
    /// How many dimensions each array has, by SUB name and array name. An
    /// array shared by all is under the empty SUB name.
    arrays: BTreeMap<(String, String), usize>,
    /// Labels something jumps to.
    targets: BTreeSet<String>,
    /// How many DATA items come before each label.
    pub data_at: BTreeMap<String, usize>,

    pub data: Vec<u8>,
    literals: BTreeMap<Vec<u8>, u32>,

    pub p: Proc,
    pub blocks: Vec<Block>,
    pub toks: Vec<Tok>,
    pub at: usize,
    pub line: u32,
    /// True if the code so far in this part has stored the current line.
    line_stored: bool,
    /// True if this statement has made temporary strings.
    pub temps: bool,
    pub inline_ifs: u32,
    pub nesting: u32,
}

/// The name main code goes by. It cannot clash with a SUB's.
pub const MAIN: &str = "";
const SHARED: &str = "*";

pub fn compile(source: &[u8], library: &[u8]) -> Result<Vec<u8>, (u32, String)> {
    let lines = lines(source)?;
    let mut c = Compiler {
        library: Library::open(library),
        procs: BTreeMap::new(),
        shared: BTreeSet::new(),
        globals: Vec::new(),
        global_slots: BTreeMap::new(),
        arrays: BTreeMap::new(),
        targets: BTreeSet::new(),
        data_at: BTreeMap::new(),
        data: Vec::new(),
        literals: BTreeMap::new(),
        p: Proc::new(MAIN, Vec::new()),
        blocks: Vec::new(),
        toks: Vec::new(),
        at: 0,
        line: 0,
        line_stored: false,
        temps: false,
        inline_ifs: 0,
        nesting: 0,
    };
    let items = c.survey(&lines)?;
    c.program(lines, items)
}

impl Compiler<'_> {
    // ----------------------------------------------------------- survey

    /// Find what later lines define. Returns the DATA items.
    fn survey(&mut self, lines: &[Line]) -> Result<Vec<Vec<u8>>, (u32, String)> {
        let mut items = Vec::new();
        let mut scope = String::from(MAIN);
        for l in lines {
            self.toks = l.toks.clone();
            self.at = 0;
            self.line = l.number;
            self.survey_line(&mut scope, &mut items).map_err(|e| (l.number, e))?;
        }
        Ok(items)
    }

    fn survey_line(&mut self, scope: &mut String, items: &mut Vec<Vec<u8>>) -> Res<()> {
        if let Some(name) = self.label_here() {
            self.data_at.insert(name, items.len());
        }
        let mut previous = String::new();
        while *self.peek() != Tok::End {
            let tok = self.next();
            let Tok::Word(w) = tok else {
                if let Tok::Data(d) = tok {
                    items.push(d);
                }
                previous.clear();
                continue;
            };
            match w.as_str() {
                "GOTO" | "GOSUB" => loop {
                    if let Some(l) = self.target_here() {
                        self.targets.insert(l);
                    }
                    if !self.take(b',') {
                        break;
                    }
                },
                "THEN" | "ELSE" => {
                    if let Tok::Num(_) = self.peek() {
                        if let Some(l) = self.target_here() {
                            self.targets.insert(l);
                        }
                    }
                }
                "SUB" | "FUNCTION" if previous == "END" => *scope = MAIN.into(),
                "SUB" | "FUNCTION" if previous != "EXIT" => {
                    let (name, params) = self.header()?;
                    let result = (w == "FUNCTION").then(|| kind_of(&name));
                    // Function 0 of the program is the main code.
                    let index = self.library.functions + 1 + self.procs.len() as u32;
                    let s = Signature { params, result, index };
                    if self.procs.insert(name.clone(), s).is_some() {
                        return Err(format!("There are two SUBs or FUNCTIONs named {name}"));
                    }
                    *scope = name;
                }
                "DIM" => {
                    let shared = self.take_word("SHARED");
                    let scope: &str = if shared { SHARED } else { scope.as_str() };
                    loop {
                        let name = self.name()?;
                        if self.is(b'(') {
                            let dims = self.skip_parens()?;
                            let known = self.arrays.insert((scope.into(), name.clone()), dims);
                            if known.is_some_and(|d| d != dims) {
                                return Err(format!("{name} has a different number of dimensions elsewhere"));
                            }
                        } else if shared {
                            self.shared.insert(name);
                        }
                        if !self.take(b',') {
                            break;
                        }
                    }
                }
                "CONST" => {
                    let name = self.name()?;
                    self.shared.insert(name);
                }
                _ => {}
            }
            previous = w;
        }
        Ok(())
    }

    /// The rest of a SUB or FUNCTION line: its name and parameters.
    pub fn header(&mut self) -> Res<(String, Vec<(String, Kind)>)> {
        let name = self.name()?;
        let mut params = Vec::new();
        if self.take(b'(') && !self.take(b')') {
            loop {
                let p = self.name()?;
                let kind = kind_of(&p);
                params.push((p, kind));
                if !self.take(b',') {
                    break;
                }
            }
            self.need(b')')?;
        }
        Ok((name, params))
    }

    /// Step over a bracketed list and count what is in it.
    fn skip_parens(&mut self) -> Res<usize> {
        let mut depth = 0;
        let mut count = 1;
        loop {
            match self.next() {
                Tok::Sign(b'(') => depth += 1,
                Tok::Sign(b')') => {
                    depth -= 1;
                    if depth == 0 {
                        break;
                    }
                }
                Tok::Sign(b',') if depth == 1 => count += 1,
                Tok::End => return Err("Missing )".into()),
                _ => {}
            }
        }
        if count > 2 {
            return Err("An array has one or two dimensions here".into());
        }
        Ok(count)
    }

    // ---------------------------------------------------------- program

    fn program(mut self, lines: Vec<Line>, items: Vec<Vec<u8>>) -> Result<Vec<u8>, (u32, String)> {
        let count = self.procs.len();
        let first = self.library.functions;
        let mut funcs: Vec<Option<Func>> = (0..=count).map(|_| None).collect();
        let mut main: Option<Proc> = None;
        let mut proc_line = 0;
        for l in lines {
            self.toks = l.toks;
            self.at = 0;
            self.line = l.number;
            self.line_stored = false;
            let err = |e| (l.number, e);
            let is_proc = matches!(self.peek(), Tok::Word(w) if w == "SUB" || w == "FUNCTION");
            let is_end = matches!((self.peek(), self.toks.get(1)),
                (Tok::Word(a), Some(Tok::Word(b))) if a == "END" && (b == "SUB" || b == "FUNCTION"));
            if is_proc {
                if main.is_some() {
                    return Err(err(format!("{} on line {proc_line} has no END", self.p.name)));
                }
                self.check_blocks()?;
                proc_line = l.number;
                self.next();
                let (name, _) = self.header().map_err(err)?;
                self.end_of_statement().map_err(err)?;
                let new = self.begin(&name);
                main = Some(core::mem::replace(&mut self.p, new));
            } else if is_end {
                self.check_blocks()?;
                let Some(m) = main.take() else { return Err(err("END SUB without SUB".into())) };
                let done = core::mem::replace(&mut self.p, m);
                let index = self.procs[&done.name].index - first;
                funcs[index as usize] = Some(self.end(done)?);
            } else {
                if let Some(name) = self.label_here() {
                    self.place_named(name).map_err(err)?;
                }
                self.statements().map_err(err)?;
                if *self.peek() != Tok::End {
                    return Err(err("ELSE without IF".into()));
                }
            }
        }
        if main.is_some() {
            return Err((proc_line, format!("{} has no END SUB or END FUNCTION", self.p.name)));
        }
        self.check_blocks()?;

        // The DATA items, and a table of where they are.
        let table: Vec<u32> = items.iter().map(|i| self.literal(i)).collect();
        let table_at = self.library.data_start + self.data.len() as u32;
        for a in &table {
            self.data.extend_from_slice(&a.to_le_bytes());
        }
        let mut before = Vec::new();
        if !table.is_empty() {
            let mut b = Proc::new("", Vec::new());
            b.i32(table_at as i32);
            b.i32(table.len() as i32);
            b.op_at(op::CALL, self.library.function("d_table"));
            before = b.code;
        }
        let main = core::mem::replace(&mut self.p, Proc::new(MAIN, Vec::new()));
        self.check_labels(&main)?;
        let mut after = Vec::new();
        after.push(op::CALL);
        crate::wasm::uleb(&mut after, self.library.function("halt"));
        funcs[0] = Some(main.finish(before, after));

        let funcs: Vec<Func> = funcs.into_iter().flatten().collect();
        Ok(self.library.link(&funcs, &self.globals, &self.data, first))
    }

    /// Start a SUB or FUNCTION.
    fn begin(&mut self, name: &str) -> Proc {
        let s = self.procs[name].clone();
        let mut p = Proc::new(name, s.params.iter().map(|(_, k)| wasm_type(*k)).collect());
        for (i, (param, kind)) in s.params.iter().enumerate() {
            p.vars.insert(param.clone(), Slot::Local(i as u32));
            if *kind == Kind::Str {
                p.strings.push(i as u32);
            }
        }
        if let Some(kind) = s.result {
            let local = p.local(wasm_type(kind));
            p.vars.insert(name.into(), Slot::Local(local));
            p.result = Some((local, wasm_type(kind)));
        }
        p
    }

    /// Finish a SUB or FUNCTION: own the string parameters on the way in,
    /// free the strings and arrays on the way out.
    fn end(&mut self, mut p: Proc) -> Result<Func, (u32, String)> {
        self.check_labels(&p)?;
        let lib = |n: &str| self.library.function(n);
        let mut b = Proc::new("", Vec::new());
        for i in 0..p.params.len() as u32 {
            if Proc::is_string_type(p.params[i as usize]) {
                b.i32(0);
                b.op_at(op::LOCAL_GET, i);
                b.op_at(op::CALL, lib("s_set"));
                b.op_at(op::LOCAL_SET, i);
            }
        }
        // The mark comes after, because owning a parameter can take it off
        // the list of temporaries.
        if let Some(mark) = p.mark {
            b.op_at(op::CALL, lib("s_mark"));
            b.op_at(op::LOCAL_SET, mark);
        }
        if let Some(base) = p.gosub_base {
            b.op_at(op::CALL, lib("g_depth"));
            b.op_at(op::LOCAL_SET, base);
        }
        let mut a = Proc::new("", Vec::new());
        if let Some(base) = p.gosub_base {
            a.op_at(op::LOCAL_GET, base);
            a.op_at(op::CALL, lib("g_drop"));
        }
        for (list, drop) in [(&p.strings, "s_drop"), (&p.arrays, "a_drop")] {
            for s in list {
                a.op_at(op::LOCAL_GET, *s);
                a.op_at(op::CALL, lib(drop));
            }
        }
        if let Some((local, ty)) = p.result {
            a.op_at(op::LOCAL_GET, local);
            if Proc::is_string_type(ty) {
                a.op_at(op::CALL, lib("s_give"));
            }
        }
        // EXIT SUB jumps to the end of the last part.
        if let Some((l, _)) = p.names.get(EXIT) {
            let l = *l;
            p.place(l);
        }
        Ok(p.finish(b.code, a.code))
    }

    fn check_blocks(&mut self) -> Result<(), (u32, String)> {
        match self.blocks.pop() {
            Some(b) => {
                let (start, end) = b.what.name();
                Err((b.line, format!("This {start} has no {end}")))
            }
            None => Ok(()),
        }
    }

    fn check_labels(&self, p: &Proc) -> Result<(), (u32, String)> {
        for (name, (label, line)) in &p.names {
            if name != EXIT && !p.is_placed(*label) {
                let place = if p.name.is_empty() { "the main program" } else { &p.name };
                return Err((*line, format!("There is no label {name} in {place}")));
            }
        }
        Ok(())
    }

    // ----------------------------------------------------------- labels

    /// Take a label off the start of a line: a number, or a name and colon.
    fn label_here(&mut self) -> Option<String> {
        if let Tok::Num(_) = self.peek() {
            return self.target_here();
        }
        let Tok::Word(w) = self.peek().clone() else { return None };
        let colon = self.toks.get(self.at + 1) == Some(&Tok::Sign(b':'));
        if !colon || KEYWORDS.contains(&w.as_str()) || self.procs.contains_key(&w) {
            return None;
        }
        self.at += 2;
        Some(w)
    }

    /// Take the label a jump goes to.
    pub fn target_here(&mut self) -> Option<String> {
        let name = match self.peek() {
            Tok::Num(n) => format!("{}", *n as u64),
            Tok::Word(w) => w.clone(),
            _ => return None,
        };
        self.at += 1;
        Some(name)
    }

    pub fn named_label(&mut self, name: String) -> Label {
        if let Some((l, _)) = self.p.names.get(&name) {
            return *l;
        }
        let l = self.p.label();
        self.p.names.insert(name, (l, self.line));
        l
    }

    fn place_named(&mut self, name: String) -> Res<()> {
        if !self.targets.contains(&name) {
            return Ok(());
        }
        let l = self.named_label(name.clone());
        if self.p.is_placed(l) {
            return Err(format!("There are two labels {name}"));
        }
        self.place(l);
        Ok(())
    }

    // ----------------------------------------------------------- tokens

    pub fn peek(&self) -> &Tok {
        self.toks.get(self.at).unwrap_or(&Tok::End)
    }

    pub fn next(&mut self) -> Tok {
        let t = self.peek().clone();
        self.at += 1;
        t
    }

    pub fn is(&self, sign: u8) -> bool {
        *self.peek() == Tok::Sign(sign)
    }

    pub fn take(&mut self, sign: u8) -> bool {
        let yes = self.is(sign);
        self.at += yes as usize;
        yes
    }

    pub fn need(&mut self, sign: u8) -> Res<()> {
        if self.take(sign) {
            Ok(())
        } else {
            Err(format!("Expected {} {}", sign as char, self.found()))
        }
    }

    pub fn is_word(&self, word: &str) -> bool {
        matches!(self.peek(), Tok::Word(w) if w == word)
    }

    pub fn take_word(&mut self, word: &str) -> bool {
        let yes = self.is_word(word);
        self.at += yes as usize;
        yes
    }

    pub fn need_word(&mut self, word: &str) -> Res<()> {
        if self.take_word(word) {
            Ok(())
        } else {
            Err(format!("Expected {word} {}", self.found()))
        }
    }

    pub fn found(&self) -> String {
        match self.peek() {
            Tok::End => "before the end of the line".into(),
            Tok::Word(w) => format!("before {w}"),
            Tok::Num(_) => "before a number".into(),
            Tok::Str(_) | Tok::Data(_) => "before text".into(),
            Tok::Sign(s) => {
                let sign = match s {
                    b'L' => "<=".to_string(),
                    b'G' => ">=".to_string(),
                    b'N' => "<>".to_string(),
                    s => (*s as char).to_string(),
                };
                format!("before {sign}")
            }
        }
    }

    /// Take a name that a program may use for its own things.
    pub fn name(&mut self) -> Res<String> {
        match self.peek().clone() {
            Tok::Word(w) => {
                if KEYWORDS.contains(&w.as_str()) || find(&w).is_some() {
                    return Err(format!("{w} is a BASIC word, so it cannot be a name"));
                }
                self.at += 1;
                Ok(w)
            }
            _ => Err(format!("Expected a name {}", self.found())),
        }
    }

    // ------------------------------------------------------------- code

    /// The address of a string constant.
    pub fn literal(&mut self, s: &[u8]) -> u32 {
        if s.is_empty() {
            return 0;
        }
        if let Some(a) = self.literals.get(s) {
            return *a;
        }
        let at = self.library.data_start + self.data.len() as u32;
        self.data.extend_from_slice(&(s.len() as u32).to_le_bytes());
        self.data.extend_from_slice(s);
        while self.data.len() % 4 != 0 {
            self.data.push(0);
        }
        self.literals.insert(s.to_vec(), at);
        at
    }

    /// Call a function in the run-time library.
    pub fn call(&mut self, name: &str) {
        if !self.line_stored && !CANNOT_FAIL.contains(&name) {
            self.p.i32(self.library.line_at as i32);
            self.p.i32(self.line as i32);
            self.p.memory(op::I32_STORE);
            self.line_stored = true;
        }
        let f = self.library.function(name);
        self.p.op_at(op::CALL, f);
    }

    /// The code from here can be reached another way, or a SUB has run in
    /// between, so the stored line may not be this one.
    pub fn forget_line(&mut self) {
        self.line_stored = false;
    }

    /// Free this statement's temporary strings.
    pub fn free_temps(&mut self) {
        if self.temps {
            self.temps = false;
            // Main code's mark is never set: zero frees them all.
            let mark = match self.p.mark {
                Some(m) => m,
                None => {
                    let m = self.p.local(I32);
                    self.p.mark = Some(m);
                    m
                }
            };
            self.p.op_at(op::LOCAL_GET, mark);
            self.call("s_free");
        }
    }

    pub fn place(&mut self, l: Label) {
        self.free_temps();
        self.p.place(l);
        self.forget_line();
    }

    pub fn jump(&mut self, l: Label) {
        self.free_temps();
        self.p.jump(l);
    }

    pub fn jump_if(&mut self, l: Label) {
        self.free_temps();
        self.p.jump_if(l);
    }

    // -------------------------------------------------------- variables

    /// The variable of this name, made on first use. Arrays are looked up
    /// with a ( after the name.
    pub fn slot(&mut self, name: &str) -> Slot {
        if let Some(s) = self.p.vars.get(name) {
            return *s;
        }
        let array = name.strip_suffix('(');
        let shared = match array {
            Some(a) => self.dims_in(&self.p.name, a).is_none(),
            None => self.shared.contains(name),
        };
        let ty = if array.is_some() { I32 } else { wasm_type(kind_of(name)) };
        if shared {
            if let Some(s) = self.global_slots.get(name) {
                return *s;
            }
            self.globals.push(ty);
            let s = Slot::Global(self.library.globals + self.globals.len() as u32 - 1);
            self.global_slots.insert(name.into(), s);
            return s;
        }
        let i = self.p.local(ty);
        if array.is_some() {
            self.p.arrays.push(i);
        } else if ty == I32 {
            self.p.strings.push(i);
        }
        self.p.vars.insert(name.into(), Slot::Local(i));
        Slot::Local(i)
    }

    fn dims_in(&self, scope: &str, name: &str) -> Option<usize> {
        self.arrays.get(&(scope.into(), name.into())).copied()
    }

    /// How many dimensions the array of this name has here, if there is one.
    pub fn dims(&self, name: &str) -> Option<usize> {
        self.dims_in(&self.p.name, name).or_else(|| self.dims_in(SHARED, name))
    }

    pub fn get(&mut self, s: Slot) {
        match s {
            Slot::Local(i) => self.p.op_at(op::LOCAL_GET, i),
            Slot::Global(i) => self.p.op_at(op::GLOBAL_GET, i),
        }
    }

    pub fn set(&mut self, s: Slot) {
        match s {
            Slot::Local(i) => self.p.op_at(op::LOCAL_SET, i),
            Slot::Global(i) => self.p.op_at(op::GLOBAL_SET, i),
        }
    }

    /// Get ready to assign to the variable or element named here. Push the
    /// value next, then call `store`.
    pub fn target(&mut self) -> Res<(Target, Kind)> {
        let name = self.name()?;
        let kind = kind_of(&name);
        if self.is(b'(') {
            self.element(&name)?;
            if kind != Kind::Str {
                return Ok((Target::Element, kind));
            }
            let keep = self.p.local(I32);
            self.p.op_at(op::LOCAL_TEE, keep);
            self.p.op_at(op::LOCAL_GET, keep);
            self.p.memory(op::I32_LOAD);
            return Ok((Target::Element, kind));
        }
        if self.procs.contains_key(&name) && self.p.name != name {
            return Err(format!("{name} is a SUB or FUNCTION, so it cannot be assigned here"));
        }
        let s = self.slot(&name);
        if kind == Kind::Str {
            self.get(s);
        }
        Ok((Target::Var(s), kind))
    }

    pub fn store(&mut self, t: Target, kind: Kind) {
        if kind == Kind::Str {
            self.call("s_set");
        }
        match t {
            Target::Var(s) => self.set(s),
            Target::Element => {
                self.p.memory(if kind == Kind::Str { op::I32_STORE } else { op::F64_STORE })
            }
        }
    }
}

/// The name EXIT SUB's label goes by. No program can write it.
pub const EXIT: &str = "*EXIT";

pub fn kind_of(name: &str) -> Kind {
    if name.ends_with('$') {
        Kind::Str
    } else {
        Kind::Num
    }
}

pub fn wasm_type(kind: Kind) -> u8 {
    if kind == Kind::Num {
        F64
    } else {
        I32
    }
}
