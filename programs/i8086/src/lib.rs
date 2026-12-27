//! An Intel 8086 with one megabyte of address space.
//!
//! The processor knows nothing about the machine around it. Opcode 0F, which
//! no 8086 program uses (it was POP CS), stops [`Cpu::run`] with
//! [`Stop::Trap`] so that the caller can act as the hardware, then carry on.
//!
//! Everything here runs inside grassyOS's WebAssembly interpreter, so the code
//! favours few operations per instruction: flags are kept as the values they
//! derive from and only worked out when something asks for them.
#![no_std]

pub const AX: usize = 0;
pub const CX: usize = 1;
pub const DX: usize = 2;
pub const BX: usize = 3;
pub const SP: usize = 4;
pub const BP: usize = 5;
pub const SI: usize = 6;
pub const DI: usize = 7;

pub const ES: usize = 0;
pub const CS: usize = 1;
pub const SS: usize = 2;
pub const DS: usize = 3;

/// Address space, plus room for a word that starts at the last byte.
pub const MEM_SIZE: usize = 0x10_0000 + 16;
const MASK: u32 = 0xF_FFFF;
const NO_OVERRIDE: usize = 4;

const CF: u16 = 0x001;
const PF: u16 = 0x004;
const AF: u16 = 0x010;
const ZF: u16 = 0x040;
const SF: u16 = 0x080;
const TF: u16 = 0x100;
const IF: u16 = 0x200;
const DF: u16 = 0x400;
const OF: u16 = 0x800;

/// Why [`Cpu::run`] returned.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Stop {
    /// The instruction budget ran out.
    Budget,
    /// The program ran `0F nn`; the instruction pointer is past it.
    Trap(u8),
    /// The program ran HLT.
    Halt,
}

pub struct Cpu {
    pub r: [u16; 8],
    pub s: [u16; 4],
    pub ip: u16,
    /// Writes at or above this address are lost, as on a machine with less
    /// than a megabyte fitted. 86-DOS finds the end of memory this way. Zero
    /// in a new processor, so set it before running anything.
    pub ram_top: u32,

    // Flags, as the values they come from.
    carry: u32,    // 0 or 1
    zero: i32,     // ZF is zero == 0
    sign: i32,     // SF is sign < 0; PF is the parity of its low byte
    overflow: u32, // OF is bit 15
    aux: u32,      // AF is bit 4
    control: u16,  // TF, IF and DF as they sit in the flag word

    over: usize, // segment override, or NO_OVERRIDE
    modrm: u8,
    ea: u32,     // address of a memory operand
    ea_off: u16, // the same, as an offset, for LEA
    pub mem: [u8; MEM_SIZE],
}

impl Cpu {
    /// A processor with everything zero, so that one in a `static` takes no
    /// room in the program file.
    pub const fn new() -> Self {
        Cpu {
            r: [0; 8],
            s: [0; 4],
            ip: 0,
            ram_top: 0,
            carry: 0,
            zero: 0,
            sign: 0,
            overflow: 0,
            aux: 0,
            control: 0,
            over: 0,
            modrm: 0,
            ea: 0,
            ea_off: 0,
            mem: [0; MEM_SIZE],
        }
    }

    // ----------------------------------------------------------- memory

    #[inline(always)]
    pub fn linear(seg: u16, off: u16) -> u32 {
        (((seg as u32) << 4) + off as u32) & MASK
    }

    #[inline(always)]
    pub fn rd8(&self, a: u32) -> u32 {
        // SAFETY: the mask keeps the address inside `mem`.
        unsafe { *self.mem.get_unchecked((a & MASK) as usize) as u32 }
    }

    #[inline(always)]
    pub fn rd16(&self, a: u32) -> u32 {
        // SAFETY: masked, and `mem` has room past the last address.
        unsafe {
            let p = self.mem.as_ptr().add((a & MASK) as usize) as *const u16;
            u16::from_le(p.read_unaligned()) as u32
        }
    }

    #[inline(always)]
    pub fn wr8(&mut self, a: u32, v: u32) {
        let a = a & MASK;
        if a < self.ram_top {
            // SAFETY: masked.
            unsafe { *self.mem.get_unchecked_mut(a as usize) = v as u8 }
        }
    }

    #[inline(always)]
    pub fn wr16(&mut self, a: u32, v: u32) {
        let a = a & MASK;
        if a < self.ram_top {
            // SAFETY: masked, and `mem` has room past the last address.
            unsafe {
                let p = self.mem.as_mut_ptr().add(a as usize) as *mut u16;
                p.write_unaligned((v as u16).to_le())
            }
        }
    }

    #[inline(always)]
    fn fetch8(&mut self) -> u32 {
        let v = self.rd8(((self.s[CS] as u32) << 4) + self.ip as u32);
        self.ip = self.ip.wrapping_add(1);
        v
    }

    #[inline(always)]
    fn fetch16(&mut self) -> u32 {
        let v = self.rd16(((self.s[CS] as u32) << 4) + self.ip as u32);
        self.ip = self.ip.wrapping_add(2);
        v
    }

    #[inline(always)]
    fn fetch_s8(&mut self) -> u32 {
        self.fetch8() as i8 as i32 as u32
    }

    #[inline(always)]
    pub fn push(&mut self, v: u32) {
        let sp = self.r[SP].wrapping_sub(2);
        self.r[SP] = sp;
        self.wr16(((self.s[SS] as u32) << 4) + sp as u32, v);
    }

    #[inline(always)]
    pub fn pop(&mut self) -> u32 {
        let sp = self.r[SP];
        self.r[SP] = sp.wrapping_add(2);
        self.rd16(((self.s[SS] as u32) << 4) + sp as u32)
    }

    // -------------------------------------------------------- registers

    #[inline(always)]
    fn reg(&self, n: u32) -> u32 {
        self.r[(n & 7) as usize] as u32
    }

    #[inline(always)]
    fn set_reg(&mut self, n: u32, v: u32) {
        self.r[(n & 7) as usize] = v as u16;
    }

    /// AL CL DL BL AH CH DH BH
    #[inline(always)]
    pub fn reg8(&self, n: u32) -> u32 {
        let w = self.r[(n & 3) as usize] as u32;
        if n & 4 == 0 { w & 0xFF } else { w >> 8 }
    }

    #[inline(always)]
    pub fn set_reg8(&mut self, n: u32, v: u32) {
        let w = &mut self.r[(n & 3) as usize];
        *w = if n & 4 == 0 { (*w & 0xFF00) | (v as u16 & 0xFF) } else { (*w & 0xFF) | ((v as u16) << 8) };
    }

    // ------------------------------------------------------------ flags

    #[inline(always)]
    fn zf(&self) -> bool {
        self.zero == 0
    }

    #[inline(always)]
    fn sf(&self) -> bool {
        self.sign < 0
    }

    #[inline(always)]
    fn of(&self) -> bool {
        self.overflow & 0x8000 != 0
    }

    #[inline(always)]
    fn pf(&self) -> bool {
        (self.sign as u8).count_ones() & 1 == 0
    }

    pub fn flags(&self) -> u16 {
        let bit = |on: bool, f: u16| if on { f } else { 0 };
        0xF002
            | self.control
            | self.carry as u16
            | bit(self.pf(), PF)
            | bit(self.aux & 0x10 != 0, AF)
            | bit(self.zf(), ZF)
            | bit(self.sf(), SF)
            | bit(self.of(), OF)
    }

    pub fn set_flags(&mut self, f: u16) {
        self.carry = (f & CF) as u32;
        self.zero = (f & ZF == 0) as i32;
        // A low byte of 0 has even parity, of 1 has odd.
        self.sign = (if f & SF != 0 { i32::MIN } else { 0 }) | (f & PF == 0) as i32;
        self.overflow = if f & OF != 0 { 0x8000 } else { 0 };
        self.aux = (f & AF) as u32;
        self.control = f & (TF | IF | DF);
    }

    pub fn set_carry(&mut self, on: bool) {
        self.carry = on as u32;
    }

    pub fn set_zero(&mut self, on: bool) {
        self.zero = !on as i32;
    }

    #[inline(always)]
    fn result(&mut self, r: u32, word: bool) {
        let v = if word { r as i16 as i32 } else { r as i8 as i32 };
        self.zero = v;
        self.sign = v;
    }

    #[inline(always)]
    fn add(&mut self, a: u32, b: u32, c: u32, word: bool) -> u32 {
        let r = a + b + c;
        let o = (r ^ a) & (r ^ b);
        if word {
            self.carry = r >> 16;
            self.overflow = o;
        } else {
            self.carry = r >> 8;
            self.overflow = o << 8;
        }
        self.aux = a ^ b ^ r;
        self.result(r, word);
        r
    }

    #[inline(always)]
    fn sub(&mut self, a: u32, b: u32, c: u32, word: bool) -> u32 {
        let r = a.wrapping_sub(b).wrapping_sub(c);
        let o = (a ^ b) & (a ^ r);
        self.carry = r >> 31;
        self.overflow = if word { o } else { o << 8 };
        self.aux = a ^ b ^ r;
        self.result(r, word);
        r
    }

    #[inline(always)]
    fn logic(&mut self, r: u32, word: bool) -> u32 {
        self.carry = 0;
        self.overflow = 0;
        self.aux = 0;
        self.result(r, word);
        r
    }

    /// ADD OR ADC SBB AND SUB XOR CMP. CMP's result must not be stored.
    #[inline(always)]
    fn alu(&mut self, op: u32, a: u32, b: u32, word: bool) -> u32 {
        match op & 7 {
            0 => self.add(a, b, 0, word),
            1 => self.logic(a | b, word),
            2 => self.add(a, b, self.carry, word),
            3 => self.sub(a, b, self.carry, word),
            4 => self.logic(a & b, word),
            6 => self.logic(a ^ b, word),
            _ => self.sub(a, b, 0, word),
        }
    }

    /// INC and DEC leave the carry alone.
    #[inline(always)]
    fn inc(&mut self, a: u32, word: bool) -> u32 {
        let c = self.carry;
        let r = self.add(a, 1, 0, word);
        self.carry = c;
        r
    }

    #[inline(always)]
    fn dec(&mut self, a: u32, word: bool) -> u32 {
        let c = self.carry;
        let r = self.sub(a, 1, 0, word);
        self.carry = c;
        r
    }

    /// ROL ROR RCL RCR SHL SHR SHL SAR. The 8086 used the whole count.
    fn shift(&mut self, op: u32, a: u32, count: u32, word: bool) -> u32 {
        let bits = if word { 16 } else { 8 };
        let top = 1u32 << (bits - 1);
        let mask = (top << 1) - 1;
        let mut v = a;
        if count == 0 {
            return v;
        }
        for _ in 0..count {
            let before = v;
            match op {
                0 => {
                    self.carry = (v & top != 0) as u32;
                    v = (v << 1 | self.carry) & mask;
                }
                1 => {
                    self.carry = v & 1;
                    v = v >> 1 | self.carry * top;
                }
                2 => {
                    let c = self.carry;
                    self.carry = (v & top != 0) as u32;
                    v = (v << 1 | c) & mask;
                }
                3 => {
                    let c = self.carry;
                    self.carry = v & 1;
                    v = v >> 1 | c * top;
                }
                5 => {
                    self.carry = v & 1;
                    v >>= 1;
                }
                7 => {
                    self.carry = v & 1;
                    v = v >> 1 | v & top;
                }
                _ => {
                    self.carry = (v & top != 0) as u32;
                    v = v << 1 & mask;
                }
            }
            // The sign bit changed on the last step.
            self.overflow = if (before ^ v) & top != 0 { 0x8000 } else { 0 };
        }
        if op >= 4 {
            self.aux = 0;
            self.result(v, word);
        }
        v
    }

    // --------------------------------------------------------- operands

    #[inline(always)]
    fn data_seg(&self, default: usize) -> u32 {
        let n = if self.over == NO_OVERRIDE { default } else { self.over };
        (self.s[n & 3] as u32) << 4
    }

    /// Read the mode byte and work out the memory address, if there is one.
    #[inline(always)]
    fn decode(&mut self) -> u32 {
        let m = self.fetch8();
        self.modrm = m as u8;
        if m < 0xC0 {
            self.address(m);
        }
        m >> 3 & 7
    }

    fn address(&mut self, m: u32) {
        let r = |n: usize| self.r[n] as u32;
        let (mut off, mut seg) = match m & 7 {
            0 => (r(BX) + r(SI), DS),
            1 => (r(BX) + r(DI), DS),
            2 => (r(BP) + r(SI), SS),
            3 => (r(BP) + r(DI), SS),
            4 => (r(SI), DS),
            5 => (r(DI), DS),
            6 => (r(BP), SS),
            _ => (r(BX), DS),
        };
        if m & 0xC7 == 0x06 {
            off = self.fetch16();
            seg = DS;
        } else if m & 0xC0 == 0x40 {
            off = off.wrapping_add(self.fetch_s8());
        } else if m & 0xC0 == 0x80 {
            off += self.fetch16();
        }
        self.ea_off = off as u16;
        self.ea = self.data_seg(seg) + (off & 0xFFFF);
    }

    #[inline(always)]
    fn get_rm16(&self) -> u32 {
        if self.modrm >= 0xC0 { self.reg(self.modrm as u32) } else { self.rd16(self.ea) }
    }

    #[inline(always)]
    fn get_rm8(&self) -> u32 {
        if self.modrm >= 0xC0 { self.reg8(self.modrm as u32) } else { self.rd8(self.ea) }
    }

    #[inline(always)]
    fn set_rm16(&mut self, v: u32) {
        if self.modrm >= 0xC0 { self.set_reg(self.modrm as u32, v) } else { self.wr16(self.ea, v) }
    }

    #[inline(always)]
    fn set_rm8(&mut self, v: u32) {
        if self.modrm >= 0xC0 { self.set_reg8(self.modrm as u32, v) } else { self.wr8(self.ea, v) }
    }

    // ---------------------------------------------------------- control

    #[inline(always)]
    fn jump_if(&mut self, on: bool) {
        let d = self.fetch_s8();
        if on {
            self.ip = self.ip.wrapping_add(d as u16);
        }
    }

    fn condition(&self, n: u32) -> bool {
        let c = match n >> 1 & 7 {
            0 => self.of(),
            1 => self.carry != 0,
            2 => self.zf(),
            3 => self.carry != 0 || self.zf(),
            4 => self.sf(),
            5 => self.pf(),
            6 => self.sf() != self.of(),
            _ => self.zf() || self.sf() != self.of(),
        };
        c != (n & 1 != 0)
    }

    pub fn interrupt(&mut self, n: u32) {
        let f = self.flags();
        self.push(f as u32);
        self.control &= !(IF | TF);
        self.push(self.s[CS] as u32);
        self.push(self.ip as u32);
        self.ip = self.rd16(n * 4) as u16;
        self.s[CS] = self.rd16(n * 4 + 2) as u16;
    }

    // ---------------------------------------------------------- strings

    /// MOVS CMPS STOS LODS SCAS, once or repeated. `rep` is the prefix byte
    /// (F2 or F3), or 0.
    fn string(&mut self, op: u32, rep: u32) {
        let word = op & 1 != 0;
        let size = 1 + word as u16;
        let step = if self.control & DF != 0 { size.wrapping_neg() } else { size };
        let src = self.data_seg(DS);
        let dst = (self.s[ES] as u32) << 4;
        let kind = op & 0xFE;
        let (mut si, mut di) = (self.r[SI], self.r[DI]);
        let mut left = if rep != 0 { self.r[CX] } else { 1 };
        while left != 0 {
            left -= 1;
            let (from, to) = (src + si as u32, dst + di as u32);
            match kind {
                0xA4 => {
                    if word {
                        self.wr16(to, self.rd16(from));
                    } else {
                        self.wr8(to, self.rd8(from));
                    }
                    si = si.wrapping_add(step);
                    di = di.wrapping_add(step);
                }
                0xAA => {
                    if word {
                        self.wr16(to, self.r[AX] as u32);
                    } else {
                        self.wr8(to, self.r[AX] as u32);
                    }
                    di = di.wrapping_add(step);
                }
                0xAC => {
                    if word {
                        self.r[AX] = self.rd16(from) as u16;
                    } else {
                        self.set_reg8(0, self.rd8(from));
                    }
                    si = si.wrapping_add(step);
                }
                _ => {
                    let a = if kind == 0xA6 {
                        si = si.wrapping_add(step);
                        if word { self.rd16(from) } else { self.rd8(from) }
                    } else if word {
                        self.r[AX] as u32
                    } else {
                        self.reg8(0)
                    };
                    let b = if word { self.rd16(to) } else { self.rd8(to) };
                    di = di.wrapping_add(step);
                    self.sub(a, b, 0, word);
                    // REPE goes on while equal, REPNE while different.
                    if rep != 0 && self.zf() != (rep == 0xF3) {
                        break;
                    }
                }
            }
        }
        self.r[SI] = si;
        self.r[DI] = di;
        if rep != 0 {
            self.r[CX] = left;
        }
    }

    // ------------------------------------------------------- arithmetic

    /// Opcodes F6 and F7: TEST NOT NEG MUL IMUL DIV IDIV.
    fn group3(&mut self, word: bool) {
        let op = self.decode();
        let a = if word { self.get_rm16() } else { self.get_rm8() };
        match op {
            0 | 1 => {
                let b = if word { self.fetch16() } else { self.fetch8() };
                self.logic(a & b, word);
            }
            2 => {
                if word { self.set_rm16(!a) } else { self.set_rm8(!a) }
            }
            3 => {
                let r = self.sub(0, a, 0, word);
                if word { self.set_rm16(r) } else { self.set_rm8(r) }
            }
            4 | 5 => {
                let big = if word {
                    let ax = self.r[AX];
                    let p = if op == 4 { ax as u32 * a } else { (ax as i16 as i32 * a as i16 as i32) as u32 };
                    self.r[AX] = p as u16;
                    self.r[DX] = (p >> 16) as u16;
                    self.result(p, true);
                    if op == 4 { p >> 16 != 0 } else { p as i32 != p as i16 as i32 }
                } else {
                    let al = self.reg8(0);
                    let p = if op == 4 { al * a } else { (al as i8 as i32 * a as i8 as i32) as u32 };
                    self.r[AX] = p as u16;
                    self.result(p, false);
                    if op == 4 { p >> 8 != 0 } else { p as i16 as i32 != p as i8 as i32 }
                };
                self.carry = big as u32;
                self.overflow = if big { 0x8000 } else { 0 };
            }
            _ => {
                // DIV 6, IDIV 7. A quotient that does not fit is interrupt 0.
                // The 8086 returns past the instruction, unlike later ones.
                if a == 0 {
                    return self.interrupt(0);
                }
                if word {
                    let n = (self.r[DX] as u32) << 16 | self.r[AX] as u32;
                    let (q, r) = if op == 6 {
                        (n / a, n % a)
                    } else {
                        let (n, d) = (n as i32, a as i16 as i32);
                        let q = n.wrapping_div(d);
                        if q as i16 as i32 != q {
                            return self.interrupt(0);
                        }
                        (q as u32 & 0xFFFF, n.wrapping_rem(d) as u32)
                    };
                    if q > 0xFFFF {
                        return self.interrupt(0);
                    }
                    self.r[AX] = q as u16;
                    self.r[DX] = r as u16;
                } else {
                    let n = self.r[AX] as u32;
                    let (q, r) = if op == 6 {
                        (n / a, n % a)
                    } else {
                        let (n, d) = (n as i16 as i32, a as i8 as i32);
                        let q = n / d;
                        if q as i8 as i32 != q {
                            return self.interrupt(0);
                        }
                        (q as u32 & 0xFF, (n % d) as u32)
                    };
                    if q > 0xFF {
                        return self.interrupt(0);
                    }
                    self.r[AX] = (q | (r & 0xFF) << 8) as u16;
                }
            }
        }
    }

    /// DAA and DAS.
    fn decimal(&mut self, subtract: bool) {
        let al = self.reg8(0);
        let mut v = al;
        let mut fix = 0;
        let low = al & 15 > 9 || self.aux & 0x10 != 0;
        let high = al > 0x99 || self.carry != 0;
        if low {
            fix += 6;
        }
        if high {
            fix += 0x60;
        }
        v = if subtract { v.wrapping_sub(fix) } else { v + fix };
        self.set_reg8(0, v);
        self.result(v, false);
        self.aux = (low as u32) << 4;
        self.carry = (high || (subtract && low && al < 6)) as u32;
    }

    /// AAA and AAS.
    fn ascii(&mut self, subtract: bool) {
        let al = self.reg8(0);
        let fix = al & 15 > 9 || self.aux & 0x10 != 0;
        let mut v = al;
        if fix {
            let ah = self.reg8(4);
            if subtract {
                v = al.wrapping_sub(6);
                self.set_reg8(4, ah.wrapping_sub(1));
            } else {
                v = al + 6;
                self.set_reg8(4, ah + 1);
            }
        }
        self.set_reg8(0, v & 15);
        self.aux = (fix as u32) << 4;
        self.carry = fix as u32;
    }

    // ------------------------------------------------------ instructions

    /// Run up to `budget` instructions. A repeated string instruction counts
    /// as one.
    pub fn run(&mut self, budget: u32) -> Stop {
        let mut budget = budget;
        self.over = NO_OVERRIDE;
        let mut rep = 0;
        let mut prefixed = false;
        while budget != 0 {
            budget -= 1;
            let op = self.fetch8();
            match op {
                // Prefixes hold for the next instruction only.
                0x26 | 0x2E | 0x36 | 0x3E => {
                    self.over = (op >> 3 & 3) as usize;
                    prefixed = true;
                    budget += 1;
                    continue;
                }
                0xF0..=0xF3 => {
                    if op >= 0xF2 {
                        rep = op;
                    }
                    prefixed = true;
                    budget += 1;
                    continue;
                }
                0x0F => return Stop::Trap(self.fetch8() as u8),
                0x00..=0x3F => match op & 7 {
                    0 => {
                        let b = self.decode();
                        let (a, b) = (self.get_rm8(), self.reg8(b));
                        let r = self.alu(op >> 3, a, b, false);
                        if op < 0x38 {
                            self.set_rm8(r);
                        }
                    }
                    1 => {
                        let b = self.decode();
                        let (a, b) = (self.get_rm16(), self.reg(b));
                        let r = self.alu(op >> 3, a, b, true);
                        if op < 0x38 {
                            self.set_rm16(r);
                        }
                    }
                    2 => {
                        let d = self.decode();
                        let (a, b) = (self.reg8(d), self.get_rm8());
                        let r = self.alu(op >> 3, a, b, false);
                        if op < 0x38 {
                            self.set_reg8(d, r);
                        }
                    }
                    3 => {
                        let d = self.decode();
                        let (a, b) = (self.reg(d), self.get_rm16());
                        let r = self.alu(op >> 3, a, b, true);
                        if op < 0x38 {
                            self.set_reg(d, r);
                        }
                    }
                    4 => {
                        let b = self.fetch8();
                        let r = self.alu(op >> 3, self.reg8(0), b, false);
                        if op < 0x38 {
                            self.set_reg8(0, r);
                        }
                    }
                    5 => {
                        let b = self.fetch16();
                        let r = self.alu(op >> 3, self.reg(0), b, true);
                        if op < 0x38 {
                            self.set_reg(0, r);
                        }
                    }
                    6 => match op {
                        0x06 | 0x0E | 0x16 | 0x1E => self.push(self.s[(op >> 3 & 3) as usize] as u32),
                        _ => {}
                    },
                    _ => match op {
                        0x07 | 0x17 | 0x1F => self.s[(op >> 3 & 3) as usize] = self.pop() as u16,
                        0x27 => self.decimal(false),
                        0x2F => self.decimal(true),
                        0x37 => self.ascii(false),
                        _ => self.ascii(true),
                    },
                },
                0x40..=0x47 => {
                    let r = self.inc(self.reg(op), true);
                    self.set_reg(op, r);
                }
                0x48..=0x4F => {
                    let r = self.dec(self.reg(op), true);
                    self.set_reg(op, r);
                }
                // The 8086 stored SP after taking the two bytes off.
                0x54 => self.push((self.r[SP].wrapping_sub(2)) as u32),
                0x50..=0x57 => self.push(self.reg(op)),
                0x58..=0x5F => {
                    let v = self.pop();
                    self.set_reg(op, v);
                }
                0x72 => self.jump_if(self.carry != 0),
                0x73 => self.jump_if(self.carry == 0),
                0x74 => self.jump_if(self.zf()),
                0x75 => self.jump_if(!self.zf()),
                0x60..=0x7F => self.jump_if(self.condition(op)),
                0x80 | 0x82 => {
                    let k = self.decode();
                    let b = self.fetch8();
                    let r = self.alu(k, self.get_rm8(), b, false);
                    if k != 7 {
                        self.set_rm8(r);
                    }
                }
                0x81 | 0x83 => {
                    let k = self.decode();
                    let b = if op == 0x81 { self.fetch16() } else { self.fetch_s8() & 0xFFFF };
                    let r = self.alu(k, self.get_rm16(), b, true);
                    if k != 7 {
                        self.set_rm16(r);
                    }
                }
                0x84 => {
                    let b = self.decode();
                    self.logic(self.get_rm8() & self.reg8(b), false);
                }
                0x85 => {
                    let b = self.decode();
                    self.logic(self.get_rm16() & self.reg(b), true);
                }
                0x86 => {
                    let n = self.decode();
                    let (a, b) = (self.get_rm8(), self.reg8(n));
                    self.set_rm8(b);
                    self.set_reg8(n, a);
                }
                0x87 => {
                    let n = self.decode();
                    let (a, b) = (self.get_rm16(), self.reg(n));
                    self.set_rm16(b);
                    self.set_reg(n, a);
                }
                0x88 => {
                    let n = self.decode();
                    self.set_rm8(self.reg8(n));
                }
                0x89 => {
                    let n = self.decode();
                    self.set_rm16(self.reg(n));
                }
                0x8A => {
                    let n = self.decode();
                    self.set_reg8(n, self.get_rm8());
                }
                0x8B => {
                    let n = self.decode();
                    self.set_reg(n, self.get_rm16());
                }
                0x8C => {
                    let n = self.decode();
                    self.set_rm16(self.s[(n & 3) as usize] as u32);
                }
                0x8D => {
                    let n = self.decode();
                    self.set_reg(n, self.ea_off as u32);
                }
                0x8E => {
                    let n = self.decode();
                    self.s[(n & 3) as usize] = self.get_rm16() as u16;
                }
                0x8F => {
                    // The address is worked out before the pop moves SP.
                    self.decode();
                    let v = self.pop();
                    self.set_rm16(v);
                }
                0x90..=0x97 => {
                    let v = self.reg(op);
                    self.set_reg(op, self.r[AX] as u32);
                    self.r[AX] = v as u16;
                }
                0x98 => self.r[AX] = self.r[AX] as i8 as i16 as u16,
                0x99 => self.r[DX] = ((self.r[AX] as i16) >> 15) as u16,
                0x9A => {
                    let ip = self.fetch16();
                    let cs = self.fetch16();
                    self.push(self.s[CS] as u32);
                    self.push(self.ip as u32);
                    self.ip = ip as u16;
                    self.s[CS] = cs as u16;
                }
                0x9B => {}
                0x9C => self.push(self.flags() as u32),
                0x9D => {
                    let f = self.pop();
                    self.set_flags(f as u16);
                }
                0x9E => {
                    let f = (self.flags() & 0xFF00) | self.reg8(4) as u16;
                    self.set_flags(f);
                }
                0x9F => self.set_reg8(4, self.flags() as u32 & 0xFF),
                0xA0..=0xA3 => {
                    let a = self.fetch16();
                    let a = self.data_seg(DS) + a;
                    match op {
                        0xA0 => self.set_reg8(0, self.rd8(a)),
                        0xA1 => self.r[AX] = self.rd16(a) as u16,
                        0xA2 => self.wr8(a, self.r[AX] as u32),
                        _ => self.wr16(a, self.r[AX] as u32),
                    }
                }
                0xA8 => {
                    let b = self.fetch8();
                    self.logic(self.reg8(0) & b, false);
                }
                0xA9 => {
                    let b = self.fetch16();
                    self.logic(self.reg(0) & b, true);
                }
                0xA4..=0xAF => self.string(op, rep),
                0xB0..=0xB7 => {
                    let v = self.fetch8();
                    self.set_reg8(op, v);
                }
                0xB8..=0xBF => {
                    let v = self.fetch16();
                    self.set_reg(op, v);
                }
                0xC3 | 0xC1 => self.ip = self.pop() as u16,
                0xC2 | 0xC0 => {
                    let n = self.fetch16();
                    self.ip = self.pop() as u16;
                    self.r[SP] = self.r[SP].wrapping_add(n as u16);
                }
                0xC4 | 0xC5 => {
                    let n = self.decode();
                    self.set_reg(n, self.rd16(self.ea));
                    self.s[if op == 0xC4 { ES } else { DS }] = self.rd16(self.ea + 2) as u16;
                }
                0xC6 => {
                    self.decode();
                    let v = self.fetch8();
                    self.set_rm8(v);
                }
                0xC7 => {
                    self.decode();
                    let v = self.fetch16();
                    self.set_rm16(v);
                }
                0xC8..=0xCB => {
                    let n = if op & 1 == 0 { self.fetch16() } else { 0 };
                    self.ip = self.pop() as u16;
                    self.s[CS] = self.pop() as u16;
                    self.r[SP] = self.r[SP].wrapping_add(n as u16);
                }
                0xCC => self.interrupt(3),
                0xCD => {
                    let n = self.fetch8();
                    self.interrupt(n);
                }
                0xCE => {
                    if self.of() {
                        self.interrupt(4);
                    }
                }
                0xCF => {
                    self.ip = self.pop() as u16;
                    self.s[CS] = self.pop() as u16;
                    let f = self.pop();
                    self.set_flags(f as u16);
                }
                0xD0..=0xD3 => {
                    let k = self.decode();
                    let count = if op & 2 != 0 { self.reg8(1) } else { 1 };
                    if op & 1 != 0 {
                        let r = self.shift(k, self.get_rm16(), count, true);
                        self.set_rm16(r);
                    } else {
                        let r = self.shift(k, self.get_rm8(), count, false);
                        self.set_rm8(r);
                    }
                }
                0xD4 => {
                    let base = self.fetch8();
                    if base == 0 {
                        self.interrupt(0);
                    } else {
                        let al = self.reg8(0);
                        self.r[AX] = (al / base << 8 | al % base) as u16;
                        self.logic(al % base, false);
                    }
                }
                0xD5 => {
                    let base = self.fetch8();
                    let v = (self.reg8(0) + self.reg8(4) * base) & 0xFF;
                    self.r[AX] = v as u16;
                    self.logic(v, false);
                }
                0xD6 => self.set_reg8(0, self.carry.wrapping_neg()),
                0xD7 => {
                    let off = self.r[BX].wrapping_add(self.reg8(0) as u16);
                    self.set_reg8(0, self.rd8(self.data_seg(DS) + off as u32));
                }
                // No 8087 is fitted: its instructions do nothing.
                0xD8..=0xDF => {
                    self.decode();
                }
                0xE0..=0xE2 => {
                    let left = self.r[CX].wrapping_sub(1);
                    self.r[CX] = left;
                    let on = match op {
                        0xE0 => !self.zf(),
                        0xE1 => self.zf(),
                        _ => true,
                    };
                    self.jump_if(on && left != 0);
                }
                0xE3 => self.jump_if(self.r[CX] == 0),
                // No ports are fitted: reads float high and writes are lost.
                0xE4 | 0xE5 => {
                    self.fetch8();
                    self.float_bus(op);
                }
                0xE6 | 0xE7 => {
                    self.fetch8();
                }
                0xEC | 0xED => self.float_bus(op),
                0xEE | 0xEF => {}
                0xE8 => {
                    let d = self.fetch16();
                    self.push(self.ip as u32);
                    self.ip = self.ip.wrapping_add(d as u16);
                }
                0xE9 => {
                    let d = self.fetch16();
                    self.ip = self.ip.wrapping_add(d as u16);
                }
                0xEA => {
                    let ip = self.fetch16();
                    let cs = self.fetch16();
                    self.ip = ip as u16;
                    self.s[CS] = cs as u16;
                }
                0xEB => self.jump_if(true),
                0xF4 => return Stop::Halt,
                0xF5 => self.carry ^= 1,
                0xF6 => self.group3(false),
                0xF7 => self.group3(true),
                0xF8 => self.carry = 0,
                0xF9 => self.carry = 1,
                0xFA => self.control &= !IF,
                0xFB => self.control |= IF,
                0xFC => self.control &= !DF,
                0xFD => self.control |= DF,
                0xFE => {
                    let k = self.decode();
                    let a = self.get_rm8();
                    let r = if k & 1 == 0 { self.inc(a, false) } else { self.dec(a, false) };
                    self.set_rm8(r);
                }
                _ => self.group5(),
            }
            if prefixed {
                prefixed = false;
                rep = 0;
                self.over = NO_OVERRIDE;
            }
        }
        Stop::Budget
    }

    fn float_bus(&mut self, op: u32) {
        if op & 1 == 0 {
            self.set_reg8(0, 0xFF);
        } else {
            self.r[AX] = 0xFFFF;
        }
    }

    /// Opcode FF: INC DEC CALL CALL-far JMP JMP-far PUSH.
    fn group5(&mut self) {
        let k = self.decode();
        let a = self.get_rm16();
        match k {
            0 => {
                let r = self.inc(a, true);
                self.set_rm16(r);
            }
            1 => {
                let r = self.dec(a, true);
                self.set_rm16(r);
            }
            2 => {
                self.push(self.ip as u32);
                self.ip = a as u16;
            }
            3 => {
                let cs = self.rd16(self.ea + 2);
                self.push(self.s[CS] as u32);
                self.push(self.ip as u32);
                self.ip = a as u16;
                self.s[CS] = cs as u16;
            }
            4 => self.ip = a as u16,
            5 => {
                self.s[CS] = self.rd16(self.ea + 2) as u16;
                self.ip = a as u16;
            }
            // PUSH SP by this route stores the lowered value too.
            _ if self.modrm & 0xC7 == 0xC4 => self.push(self.r[SP].wrapping_sub(2) as u32),
            _ => self.push(a),
        }
    }
}

impl Default for Cpu {
    fn default() -> Self {
        Self::new()
    }
}
