//! The heap. Small blocks come in powers of two with a free list for each
//! size; blocks over half a page are whole pages, kept in one first-fit list.
//!
//! It starts where the program's memory ends and only grows, so it needs no
//! setup, and it never touches what the linker or the BASIC compiler put
//! below it.
use core::alloc::{GlobalAlloc, Layout};
use core::arch::wasm32::memory_grow;
use core::cell::UnsafeCell;
use core::ptr::null_mut;

const PAGE: usize = 65536;
const MIN_SHIFT: u32 = 4;
const CLASSES: usize = 12; // 16 bytes to 32 KiB

struct State {
    free: [usize; CLASSES],
    /// Free page runs, each holding [next, bytes] in its first two words.
    large: usize,
    next: usize,
    end: usize,
}

pub struct Heap(UnsafeCell<State>);

// A grassyOS program has one thread.
unsafe impl Sync for Heap {}

impl Heap {
    pub const fn new() -> Self {
        Heap(UnsafeCell::new(State { free: [0; CLASSES], large: 0, next: 0, end: 0 }))
    }
}

fn class_of(size: usize) -> usize {
    (size.max(1 << MIN_SHIFT).next_power_of_two().trailing_zeros() - MIN_SHIFT) as usize
}

fn pages_of(size: usize) -> usize {
    size.div_ceil(PAGE)
}

fn grow(pages: usize) -> usize {
    match memory_grow(0, pages) {
        usize::MAX => 0,
        page => page * PAGE,
    }
}

unsafe fn word(at: usize) -> *mut usize {
    at as *mut usize
}

unsafe impl GlobalAlloc for Heap {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let s = &mut *self.0.get();
        // Blocks are aligned to 16 bytes, which covers every type here.
        let class = class_of(layout.size());
        if class >= CLASSES {
            let want = match layout.size().checked_add(PAGE - 1) {
                Some(n) => n / PAGE * PAGE,
                None => return null_mut(),
            };
            let mut link: *mut usize = &mut s.large;
            while *link != 0 {
                let run = *link;
                let bytes = *word(run + 4);
                if bytes >= want {
                    if bytes > want {
                        // Hand out the front and keep the rest.
                        let rest = run + want;
                        *word(rest) = *word(run);
                        *word(rest + 4) = bytes - want;
                        *link = rest;
                    } else {
                        *link = *word(run);
                    }
                    return run as *mut u8;
                }
                link = word(run);
            }
            return grow(want / PAGE) as *mut u8;
        }
        if s.free[class] != 0 {
            let block = s.free[class];
            s.free[class] = *word(block);
            return block as *mut u8;
        }
        let size = 1usize << (class as u32 + MIN_SHIFT);
        if s.next + size > s.end {
            let at = grow(1);
            if at == 0 {
                return null_mut();
            }
            if at != s.end {
                s.next = at;
            }
            s.end = at + PAGE;
        }
        let block = s.next;
        s.next += size;
        block as *mut u8
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        let s = &mut *self.0.get();
        let at = ptr as usize;
        let class = class_of(layout.size());
        if class >= CLASSES {
            *word(at) = s.large;
            *word(at + 4) = pages_of(layout.size()) * PAGE;
            s.large = at;
        } else {
            *word(at) = s.free[class];
            s.free[class] = at;
        }
    }
}
