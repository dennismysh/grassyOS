//! Builds the disk that 86DOS.WASM carries, `dos86/disk/86DOS.IMG`.
//!
//! No modern assembler is involved. The printouts in Tim Paterson's listings
//! show every byte of Seattle Computer Products' 8086 assembler beside its
//! source, so this program reads ASM.COM 2.43 off the printout, runs it on the same
//! emulated 8086 that 86-DOS will run on, and has it assemble the 86-DOS 1.00
//! kernel and the files in `dos86/disk`. As a check, the recovered assembler
//! must first assemble its own source to exactly the bytes on the printout.
//!
//! Run it from the `programs` folder: `cargo run --release -p dos86-disk`.

use i8086::{Cpu, Stop, AX, CS, CX, DS, DX, ES, SP, SS};
use std::collections::HashMap;
use std::path::Path;

const LISTINGS: &str = "../reference/paterson-listings";

// The disk, as DOSIO.ASM describes it to 86-DOS.
const SECTOR: usize = 1024;
const SECTORS: usize = 616;
const RESERVED: usize = 10;
const DIR_ENTRIES: usize = 96;
const FAT_SECTORS: usize = 1;
const FAT_COPIES: usize = 2;

fn main() {
    let listing = read(&format!("{LISTINGS}/2_printed_files/bundle_06/ASM.PRN"));
    let printed = bytes_on_printout(&listing);
    let asm_source = text(&read(&format!("{LISTINGS}/3_source_code/SCP_ASM/ASM_2.43.ASM")));
    let dos_source = text(&read(&format!("{LISTINGS}/3_source_code/86-DOS_1.00/86DOS.ASM")));

    let asm = printed;
    let again = assemble(&asm, "ASM", &asm_source);
    assert!(again == asm, "the recovered assembler does not reproduce itself");
    println!("ASM.COM      {:6} bytes, and it assembles itself to the same bytes", asm.len());

    let own = |name: &str| text(&read(&format!("dos86/disk/{name}.ASM")));
    let build = |name: &str, source: &[u8]| {
        let out = assemble(&asm, name, source);
        println!("{:12} {:6} bytes", format!("{name}.COM"), out.len());
        out
    };
    let dosio = build("DOSIO", &own("DOSIO"));
    let dos = build("86DOS", &dos_source);
    let command = build("COMMAND", &own("COMMAND"));
    let hex2bin = build("HEX2BIN", &own("HEX2BIN"));

    // DOSIO fills the first sector and 86-DOS the rest of the reserved ones.
    assert!(dosio.len() <= SECTOR && dos.len() <= (RESERVED - 1) * SECTOR);
    let mut disk = Disk::new();
    disk.image[..dosio.len()].copy_from_slice(&dosio);
    disk.image[SECTOR..SECTOR + dos.len()].copy_from_slice(&dos);

    disk.add("COMMAND", "COM", &command, (1981, 4, 28));
    disk.add("ASM", "COM", &asm, (1983, 1, 5));
    disk.add("HEX2BIN", "COM", &hex2bin, (1981, 4, 28));
    disk.add("HELLO", "ASM", &own("HELLO"), (1981, 4, 28));
    // The licence that 86-DOS and ASM are given out under goes with them.
    disk.add("LICENSE", "TXT", &text(&read(&format!("{LISTINGS}/LICENSE"))), (1981, 4, 28));
    disk.add("86DOS", "ASM", &dos_source, (1981, 4, 28));

    let used = disk.image.iter().rposition(|&b| b != 0).unwrap() + 1;
    let used = used.div_ceil(SECTOR) * SECTOR;
    std::fs::write("dos86/disk/86DOS.IMG", &disk.image[..used]).unwrap();
    println!("86DOS.IMG    {used:6} bytes, then empty to {}", SECTORS * SECTOR);
}

fn read(path: &str) -> Vec<u8> {
    std::fs::read(Path::new(path)).unwrap_or_else(|e| panic!("{path}: {e}. Run this from the programs folder."))
}

/// CR LF line ends and an end-of-text mark, as 86-DOS programs expect,
/// however git checked the file out.
fn text(raw: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    for &b in raw.iter().filter(|&&b| b != b'\r' && b != 0x1A) {
        if b == b'\n' {
            out.push(b'\r');
        }
        out.push(b);
    }
    out.push(0x1A);
    out
}

/// Read the program off an ASM listing. Columns: address, up to seven bytes,
/// then the line number and source; a line of code that needs more bytes goes
/// on below, indented.
fn bytes_on_printout(listing: &[u8]) -> Vec<u8> {
    let mut memory = vec![0u8; 0x1_0000];
    let (mut at, mut top) = (0usize, 0x100);
    for line in String::from_utf8_lossy(listing).lines() {
        let Some(columns) = line.get(..26.min(line.len())) else { continue };
        if columns.contains("Error") {
            break;
        }
        let continued = columns.starts_with("     ");
        if !continued {
            let Some(address) = columns.get(..4).and_then(|a| usize::from_str_radix(a, 16).ok()) else { continue };
            at = address;
        }
        for byte in columns.get(5..).unwrap_or("").split_whitespace() {
            memory[at] = u8::from_str_radix(byte, 16).unwrap_or_else(|_| panic!("odd line in the printout: {line}"));
            at += 1;
            top = top.max(at);
        }
    }
    memory[0x100..top].to_vec()
}

/// Run ASM on `source` and turn its hex file into a binary.
fn assemble(asm: &[u8], name: &str, source: &[u8]) -> Vec<u8> {
    let mut machine = Machine::new(asm, name);
    machine.files.insert(format!("{name:8}ASM"), source.to_vec());
    let screen = machine.run();
    assert!(screen.contains("Error Count =    0"), "{name}.ASM did not assemble:\n{screen}");
    let hex = &machine.files[&format!("{name:8}HEX")];
    hex_to_binary(std::str::from_utf8(hex).unwrap().trim_end_matches('\x1a'))
}

fn hex_to_binary(hex: &str) -> Vec<u8> {
    let mut memory = vec![0u8; 0x1_0000];
    let mut top = 0x100;
    for record in hex.lines().filter_map(|l| l.trim().strip_prefix(':')) {
        let bytes: Vec<u8> =
            (0..record.len() / 2).map(|i| u8::from_str_radix(&record[i * 2..i * 2 + 2], 16).unwrap()).collect();
        let (length, address) = (bytes[0] as usize, (bytes[1] as usize) << 8 | bytes[2] as usize);
        if length == 0 {
            break;
        }
        assert_eq!(bytes.iter().fold(0u8, |s, b| s.wrapping_add(*b)), 0, "bad checksum in the hex file");
        memory[address..address + length].copy_from_slice(&bytes[4..4 + length]);
        top = top.max(address + length);
    }
    memory[0x100..top].to_vec()
}

/// Just enough of 86-DOS to run ASM.COM before there is an 86-DOS.
struct Machine {
    cpu: Box<Cpu>,
    files: HashMap<String, Vec<u8>>,
    transfer: u32,
}

const BASE: u16 = 0x1000;

impl Machine {
    fn new(program: &[u8], name: &str) -> Self {
        // SAFETY: a processor is all plain numbers, for which zero is valid.
        // It is made on the heap because its memory does not fit on the stack.
        let mut cpu: Box<Cpu> = unsafe { Box::new_zeroed().assume_init() };
        cpu.ram_top = 0x10_0000;
        let base = Cpu::linear(BASE, 0) as usize;
        cpu.mem[base..base + 2].copy_from_slice(&[0xCD, 0x20]);
        cpu.mem[base + 6..base + 8].copy_from_slice(&0xFFF0u16.to_le_bytes());
        cpu.mem[base + 0x5C..base + 0x68].copy_from_slice(format!("\0{name:8}   ").as_bytes());
        cpu.mem[base + 0x6C..base + 0x78].copy_from_slice(b"\0           ");
        cpu.mem[base + 0x100..base + 0x100 + program.len()].copy_from_slice(program);
        // Interrupts 20H and 21H stop the processor with their own number.
        for n in [0x20usize, 0x21] {
            let handler = 0x500 + n * 4;
            cpu.mem[n * 4..n * 4 + 4].copy_from_slice(&[handler as u8, (handler >> 8) as u8, 0, 0]);
            cpu.mem[handler..handler + 3].copy_from_slice(&[0x0F, n as u8, 0xCF]);
        }
        cpu.s = [BASE; 4];
        cpu.r[SP] = 0xFFEE;
        cpu.ip = 0x100;
        Machine { cpu, files: HashMap::new(), transfer: base as u32 + 0x80 }
    }

    fn run(&mut self) -> String {
        let mut screen = String::new();
        loop {
            match self.cpu.run(50_000_000) {
                Stop::Trap(0x20) => return screen,
                Stop::Trap(0x21) => {
                    let status = self.call(&mut screen);
                    self.cpu.set_reg8(0, status as u32);
                }
                other => panic!("the assembler stopped: {other:?}\n{screen}"),
            }
        }
    }

    fn call(&mut self, screen: &mut String) -> u8 {
        let at = Cpu::linear(self.cpu.s[DS], self.cpu.r[DX]) as usize;
        let name = String::from_utf8_lossy(&self.cpu.mem[at + 1..at + 12]).to_uppercase();
        match self.cpu.reg8(4) {
            2 => {
                screen.push(self.cpu.reg8(2) as u8 as char);
                0
            }
            9 => {
                let text = self.cpu.mem[at..].iter().take_while(|&&b| b != b'$');
                screen.extend(text.map(|&b| b as char));
                b'$'
            }
            15 | 22 => {
                if self.cpu.reg8(4) == 22 {
                    self.files.insert(name.clone(), Vec::new());
                }
                let Some(file) = self.files.get(&name) else { return 0xFF };
                let size = (file.len() as u32).to_le_bytes();
                self.cpu.mem[at + 12..at + 14].fill(0);
                self.cpu.mem[at + 14..at + 16].copy_from_slice(&128u16.to_le_bytes());
                self.cpu.mem[at + 16..at + 20].copy_from_slice(&size);
                0
            }
            16 => 0,
            // Sequential read, for as many records as the file still has.
            20 => {
                let record = self.word(at + 14);
                let index = self.word(at + 12) * 128 + self.cpu.mem[at + 32] as usize;
                let file = &self.files[&name];
                let from = (index * record).min(file.len());
                let chunk = &file[from..file.len().min(from + record)];
                let to = self.transfer as usize;
                self.cpu.mem[to..to + record].fill(0);
                self.cpu.mem[to..to + chunk.len()].copy_from_slice(chunk);
                let status = if chunk.is_empty() { 1 } else if chunk.len() < record { 3 } else { 0 };
                self.cpu.mem[at + 32] = ((index + 1) % 128) as u8;
                let extent = (((index + 1) / 128) as u16).to_le_bytes();
                self.cpu.mem[at + 12..at + 14].copy_from_slice(&extent);
                status
            }
            26 => {
                self.transfer = at as u32;
                0
            }
            // Block write. ASM only ever adds to the end, in one-byte records.
            40 => {
                assert_eq!(self.word(at + 14), 1);
                let (from, count) = (self.transfer as usize, self.cpu.r[CX] as usize);
                let bytes = self.cpu.mem[from..from + count].to_vec();
                self.files.get_mut(&name).expect("written before it was made").extend(bytes);
                0
            }
            n => panic!("the assembler made call {n}: AX={:04X} CS={:04X} ES={:04X} SS={:04X}",
                self.cpu.r[AX], self.cpu.s[CS], self.cpu.s[ES], self.cpu.s[SS]),
        }
    }

    fn word(&self, at: usize) -> usize {
        self.cpu.mem[at] as usize | (self.cpu.mem[at + 1] as usize) << 8
    }
}

struct Disk {
    image: Vec<u8>,
    files: usize,
    next: usize,
}

impl Disk {
    const DIRECTORY: usize = (RESERVED + FAT_COPIES * FAT_SECTORS) * SECTOR;
    const DATA: usize = Self::DIRECTORY + DIR_ENTRIES * 32;

    fn new() -> Self {
        let mut disk = Disk { image: vec![0; SECTORS * SECTOR], files: 0, next: 2 };
        // An empty directory entry starts with E5.
        for entry in 0..DIR_ENTRIES {
            disk.image[Self::DIRECTORY + entry * 32] = 0xE5;
        }
        // FE, not FF, in the first byte: the new 32-byte directory entries.
        disk.link(0, 0xFFE);
        disk.link(1, 0xFFF);
        disk
    }

    fn link(&mut self, cluster: usize, to: usize) {
        for copy in 0..FAT_COPIES {
            let at = (RESERVED + copy * FAT_SECTORS) * SECTOR + cluster * 3 / 2;
            if cluster % 2 == 0 {
                self.image[at] = to as u8;
                self.image[at + 1] = self.image[at + 1] & 0xF0 | (to >> 8) as u8;
            } else {
                self.image[at] = self.image[at] & 0x0F | (to << 4) as u8;
                self.image[at + 1] = (to >> 4) as u8;
            }
        }
    }

    fn add(&mut self, name: &str, ext: &str, bytes: &[u8], (year, month, day): (u16, u16, u16)) {
        let entry = Self::DIRECTORY + self.files * 32;
        let date = (year - 1980) << 9 | month << 5 | day;
        self.image[entry..entry + 11].copy_from_slice(format!("{name:8}{ext:3}").as_bytes());
        self.image[entry + 24..entry + 26].copy_from_slice(&date.to_le_bytes());
        self.image[entry + 26..entry + 28].copy_from_slice(&(self.next as u16).to_le_bytes());
        self.image[entry + 28..entry + 32].copy_from_slice(&(bytes.len() as u32).to_le_bytes());
        self.files += 1;
        let clusters = bytes.len().div_ceil(SECTOR);
        for (n, chunk) in bytes.chunks(SECTOR).enumerate() {
            let at = Self::DATA + (self.next - 2) * SECTOR;
            self.image[at..at + chunk.len()].copy_from_slice(chunk);
            let to = if n + 1 == clusters { 0xFFF } else { self.next + 1 };
            self.link(self.next, to);
            self.next += 1;
        }
    }
}
