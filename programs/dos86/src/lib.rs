//! 86DOS.WASM: the 86-DOS 1.00 kernel of April 1981 on an emulated 8086.
//!
//! This file is the machine: a console, a printer, an aux port and one disk
//! drive, behind the ten hardware entry points 86-DOS calls (see
//! `disk/DOSIO.ASM`). The disk is a file on the grassyOS disk, `86DOS.IMG`
//! unless the command line names another, made on the first run from the disk
//! that `dos86-disk` builds.
#![no_std]

use grassy_rt::{args, call, exit, syscall, write};
use i8086::{Cpu, Stop, AX, BX, CS, CX, DS, DX};

const SECTOR: u32 = 1024;
const DISK_BYTES: usize = 616 * 1024;
/// Sectors loaded at power-on: DOSIO.COM, then 86DOS.COM.
const BOOT_SECTORS: u32 = 10;
const BOOT_SEG: u16 = 0x40;
const RAM: u32 = 256 * 1024;
const END_OF_TEXT: u8 = 0x1A;
const CTRL_N: u8 = 14;
const CTRL_P: u8 = 16;
const CTRL_S: u8 = 19;
/// Stands in the clipboard buffer for a line feed whose CR has been sent.
const LF_OWED: u8 = 0;

static BLANK_DISK: &[u8] = include_bytes!("../disk/86DOS.IMG");

static mut CPU: Cpu = Cpu::new();
// All zeros, so that the buffers take no room in the program file.
static mut MACHINE: Machine = Machine {
    disk: 0,
    screen: Buffer::new(),
    screen_busy: false,
    key: None,
    printer: Buffer::new(),
    aux_out: Buffer::new(),
    aux_in: Buffer::new(),
    aux_next: 0,
};

struct Buffer<const N: usize> {
    bytes: [u8; N],
    len: usize,
}

impl<const N: usize> Buffer<N> {
    const fn new() -> Self {
        Buffer { bytes: [0; N], len: 0 }
    }

    /// Add a byte. True when the buffer is now full.
    fn push(&mut self, b: u8) -> bool {
        if self.len < N {
            self.bytes[self.len] = b;
            self.len += 1;
        }
        self.len == N
    }

    fn take(&mut self) -> &[u8] {
        let n = core::mem::take(&mut self.len);
        &self.bytes[..n]
    }
}

struct Machine {
    disk: i32,
    screen: Buffer<256>,
    /// Something was shown since the last status check.
    screen_busy: bool,
    /// A key read ahead of 86-DOS asking for it.
    key: Option<u8>,
    printer: Buffer<16384>,
    aux_out: Buffer<16384>,
    aux_in: Buffer<65536>,
    aux_next: usize,
}

impl Machine {
    fn show(&mut self) {
        if self.screen.len > 0 {
            write(self.screen.take());
        }
    }

    /// The printer and the clipboard take whole texts, not characters, so
    /// each gets what has gathered once 86-DOS waits for a key.
    fn deliver(&mut self) {
        self.show();
        if self.printer.len > 0 {
            let text = self.printer.take();
            syscall(call::PRINT, text.as_ptr() as i32, text.len() as i32, 0, 0);
        }
        if self.aux_out.len > 0 {
            let text = self.aux_out.take();
            syscall(call::AUX, 1, text.as_ptr() as i32, text.len() as i32, 0);
        }
    }

    /// The next character of the clipboard, then an end-of-text mark.
    fn aux(&mut self) -> u8 {
        if self.aux_next == 0 {
            let room = self.aux_in.bytes.len();
            let n = syscall(call::AUX, 0, self.aux_in.bytes.as_mut_ptr() as i32, room as i32, 0);
            self.aux_in.len = n.clamp(0, room as i64) as usize;
        }
        while self.aux_next < self.aux_in.len {
            let b = self.aux_in.bytes[self.aux_next];
            // The clipboard ends lines with LF alone; 86-DOS wants CR LF.
            if b == b'\n' && (self.aux_next == 0 || self.aux_in.bytes[self.aux_next - 1] != b'\r') {
                // Send the CR now and come back for the LF.
                self.aux_in.bytes[self.aux_next] = LF_OWED;
                return b'\r';
            }
            self.aux_next += 1;
            match b {
                LF_OWED => return b'\n',
                0x80..=0xFF | END_OF_TEXT => {}
                _ => return b,
            }
        }
        self.aux_next = 0;
        END_OF_TEXT
    }

    /// Move CX sectors, from sector DX, to or from DS:BX. On an error the
    /// carry is set and CX has the sectors still to do.
    fn transfer(&mut self, cpu: &mut Cpu, op: i32) {
        let at = Cpu::linear(cpu.s[DS], cpu.r[BX]);
        let bytes = cpu.r[CX] as u32 * SECTOR;
        let from = cpu.r[DX] as u32 * SECTOR;
        let mut done = 0;
        if at + bytes <= RAM && syscall(call::SEEK, self.disk, from as i32, 0, 0) >= 0 {
            let memory = cpu.mem.as_mut_ptr() as i32 + at as i32;
            done = syscall(op, self.disk, memory, bytes as i32, 0).max(0) as u32;
        }
        cpu.r[CX] -= (done / SECTOR) as u16;
        cpu.set_carry(cpu.r[CX] != 0);
    }

    fn trap(&mut self, cpu: &mut Cpu, n: u8) {
        match n {
            1 => {
                // 86-DOS checks for a key after every character it shows, to
                // catch Ctrl-S and the like, and throws any other key away.
                // On a phone, where a whole word can arrive at once, that
                // loses typing, so that check is only told of control keys.
                let after_output = core::mem::take(&mut self.screen_busy);
                if !after_output {
                    self.show();
                }
                if self.key.is_none() && syscall(call::CON_STATUS, 0, 0, 0, 0) > 0 {
                    self.key = Some(read_key());
                }
                let ready = if after_output { matches!(self.key, Some(CTRL_N | CTRL_P | CTRL_S)) } else { self.key.is_some() };
                cpu.set_zero(!ready);
            }
            2 => {
                self.deliver();
                let key = self.key.take().unwrap_or_else(read_key);
                cpu.set_reg8(0, key as u32);
            }
            3 => {
                self.screen_busy = true;
                // The terminals of 1981 showed seven-bit characters.
                if self.screen.push(cpu.r[AX] as u8 & 0x7F) {
                    self.show();
                }
            }
            4 => match cpu.r[AX] as u8 & 0x7F {
                b'\r' | END_OF_TEXT => {}
                b => {
                    if self.printer.push(b) {
                        self.deliver();
                    }
                }
            },
            5 => {
                let b = self.aux();
                cpu.set_reg8(0, b as u32);
            }
            6 => match cpu.r[AX] as u8 & 0x7F {
                b'\r' | END_OF_TEXT => {}
                // The clipboard holds one text, so what does not fit is lost.
                b => {
                    self.aux_out.push(b);
                }
            },
            7 => self.transfer(cpu, call::READ),
            8 => self.transfer(cpu, call::WRITE),
            9 => cpu.set_reg8(4, 1), // the disk has not been changed
            10 => self.off(b"86-DOS is switched off.\r\n"),
            _ => self.off(b"\r\nThe 8086 ran an unknown instruction.\r\n"),
        }
    }

    fn off(&mut self, message: &[u8]) -> ! {
        self.deliver();
        syscall(call::CLOSE, self.disk, 0, 0, 0);
        write(message);
        exit(0)
    }
}

fn read_key() -> u8 {
    syscall(call::CON_READ, 1, 0, 0, 0) as u8 & 0x7F
}

fn fail(message: &[u8]) -> ! {
    write(message);
    exit(1)
}

fn open(name: &[u8]) -> i64 {
    syscall(call::OPEN, name.as_ptr() as i32, name.len() as i32, 2, 0)
}

/// Write a fresh disk to the file `name`.
fn make_disk(name: &[u8]) {
    write(b"Making a new 86-DOS disk.\r\n");
    let (at, len) = (name.as_ptr() as i32, name.len() as i32);
    let file = syscall(call::CREATE, at, len, 0, 0);
    let mut good = file >= 0;
    let zeros = [0u8; 4096];
    let mut left = DISK_BYTES;
    let mut next = BLANK_DISK;
    while good && left > 0 {
        let chunk = if next.is_empty() { &zeros[..zeros.len().min(left)] } else { next };
        good = syscall(call::WRITE, file as i32, chunk.as_ptr() as i32, chunk.len() as i32, 0) == chunk.len() as i64;
        left -= chunk.len();
        next = &[];
    }
    if file >= 0 {
        syscall(call::CLOSE, file as i32, 0, 0, 0);
    }
    if !good {
        if file >= 0 {
            syscall(call::DELETE, at, len, 0, 0);
        }
        fail(b"There is no room for it. It needs 616 KB.\r\n");
    }
}

#[no_mangle]
pub extern "C" fn _start() {
    // SAFETY: the program has one thread and starts once.
    let (cpu, machine) = unsafe { (&mut *(&raw mut CPU), &mut *(&raw mut MACHINE)) };

    let mut line = [0u8; 256];
    let typed = args(&mut line).clamp(0, 256) as usize;
    let name: &[u8] = if typed == 0 { b"/86DOS.IMG" } else { &line[..typed] };
    let mut file = open(name);
    if file < 0 {
        if typed != 0 {
            fail(b"Cannot open that disk file.\r\n");
        }
        make_disk(name);
        file = open(name);
        if file < 0 {
            fail(b"Cannot open the new disk.\r\n");
        }
    }
    machine.disk = file as i32;
    write(b"8086 with 256 KB. Type EXIT to leave.\r\nGive the year in full, as in 4-28-1981.\r\n");

    // Switch on: load the start of the disk and jump to it.
    cpu.ram_top = RAM;
    cpu.s = [BOOT_SEG; 4];
    cpu.r[CX] = BOOT_SECTORS as u16;
    machine.transfer(cpu, call::READ);
    if cpu.r[CX] != 0 {
        fail(b"That is not an 86-DOS disk.\r\n");
    }
    debug_assert!(cpu.s[CS] == BOOT_SEG && cpu.ip == 0);

    loop {
        match cpu.run(100_000) {
            Stop::Trap(n) => machine.trap(cpu, n),
            Stop::Budget => machine.show(),
            Stop::Halt => machine.off(b"\r\nThe 8086 has halted.\r\n"),
        }
    }
}
