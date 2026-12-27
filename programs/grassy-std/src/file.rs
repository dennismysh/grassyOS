//! Whole files at once, and the kernel's error codes in words.
use alloc::vec::Vec;
use grassy_rt::{call, syscall};

pub const NOT_FOUND: i64 = -1;

fn path_call(n: i32, path: &[u8], c: i32) -> i64 {
    syscall(n, path.as_ptr() as i32, path.len() as i32, c, 0)
}

/// Open a file: mode 0 reads, 1 writes, 2 does both.
pub fn open(path: &[u8], mode: i32) -> i64 {
    path_call(call::OPEN, path, mode)
}

/// Make an empty file, or empty the one that is there.
pub fn create(path: &[u8]) -> i64 {
    path_call(call::CREATE, path, 0)
}

pub fn close(handle: i32) -> i64 {
    syscall(call::CLOSE, handle, 0, 0, 0)
}

pub fn read(path: &[u8]) -> Result<Vec<u8>, i64> {
    let h = open(path, 0);
    if h < 0 {
        return Err(h);
    }
    let h = h as i32;
    let mut out = Vec::new();
    let mut buf = [0u8; 1024];
    loop {
        let n = syscall(call::READ, h, buf.as_mut_ptr() as i32, buf.len() as i32, 0);
        if n <= 0 {
            close(h);
            return if n < 0 { Err(n) } else { Ok(out) };
        }
        out.extend_from_slice(&buf[..n as usize]);
    }
}

pub fn write(path: &[u8], bytes: &[u8]) -> Result<(), i64> {
    let h = create(path);
    if h < 0 {
        return Err(h);
    }
    let h = h as i32;
    let wrote = syscall(call::WRITE, h, bytes.as_ptr() as i32, bytes.len() as i32, 0);
    let closed = close(h);
    if wrote < 0 {
        Err(wrote)
    } else if closed < 0 {
        Err(closed)
    } else {
        Ok(())
    }
}

/// What an error code from a file call means.
pub fn message(code: i64) -> &'static str {
    match code {
        -1 => "File not found",
        -2 => "A file or folder with that name already exists",
        -3 => "That is a folder",
        -4 => "That is not a folder",
        -5 => "Folder not empty",
        -6 => "Bad file name",
        -7 => "Bad path",
        -8 => "Disk full",
        -9 => "Bad file handle",
        -12 => "Too many open files",
        -15 => "The device could not do that",
        -16 => "File is in use",
        _ => "The kernel refused",
    }
}

/// The program's whole command line.
pub fn command_line() -> Vec<u8> {
    let mut buf = [0u8; 256];
    let n = grassy_rt::args(&mut buf).max(0) as usize;
    buf[..n.min(256)].to_vec()
}
