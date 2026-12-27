//! For programs that need strings, vectors and whole files. Linking this
//! crate gives a program a heap, so `alloc` works.
#![no_std]
extern crate alloc;

pub mod file;
pub mod heap;

#[global_allocator]
static HEAP: heap::Heap = heap::Heap::new();
