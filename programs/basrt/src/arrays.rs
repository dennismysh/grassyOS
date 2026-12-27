//! Arrays: a header of [string elements?, first size, second size or 0],
//! padded to 16 bytes, then the elements.
use crate::fail;
use crate::strings::{s_drop, Str};
use alloc::alloc::{alloc_zeroed, dealloc, Layout};

type Array = *mut u32;
const HEAD: usize = 16;

fn parts(a: Array) -> (bool, usize, usize) {
    unsafe { (*a != 0, *a.add(1) as usize, *a.add(2) as usize) }
}

fn layout(strings: bool, elements: usize) -> Layout {
    unsafe { Layout::from_size_align_unchecked(HEAD + elements * if strings { 4 } else { 8 }, 8) }
}

/// DIM. `n2` below zero means one dimension. Indexes run from 0 to n.
#[no_mangle]
pub extern "C" fn a_dim(old: Array, strings: i32, n1: f64, n2: f64) -> Array {
    a_drop(old);
    if !(n1 >= 0.0) || n2.is_nan() {
        fail("Bad array size");
    }
    let one = n1 as u32 as f64 + 1.0;
    let two = if n2 < 0.0 { 0.0 } else { n2 as u32 as f64 + 1.0 };
    let elements = one * if two == 0.0 { 1.0 } else { two };
    if elements > 2_000_000.0 {
        fail("Array too big");
    }
    unsafe {
        let a = alloc_zeroed(layout(strings != 0, elements as usize)) as Array;
        if a.is_null() {
            fail("Out of memory");
        }
        *a = strings as u32;
        *a.add(1) = one as u32;
        *a.add(2) = two as u32;
        a
    }
}

#[no_mangle]
pub extern "C" fn a_drop(a: Array) {
    if a.is_null() {
        return;
    }
    let (strings, one, two) = parts(a);
    let elements = one * two.max(1);
    unsafe {
        if strings {
            for i in 0..elements {
                s_drop(*(a.add(4 + i) as *mut Str));
            }
        }
        dealloc(a as *mut u8, layout(strings, elements));
    }
}

fn address(a: Array, strings: bool, index: usize) -> usize {
    a as usize + HEAD + index * if strings { 4 } else { 8 }
}

/// The address of one element.
#[no_mangle]
pub extern "C" fn a_at(a: Array, i: f64) -> usize {
    if a.is_null() {
        fail("Array used before its DIM");
    }
    let (strings, one, _) = parts(a);
    let n = i as i32;
    if n < 0 || n as usize >= one || i < 0.0 {
        fail("Subscript out of range");
    }
    address(a, strings, n as usize)
}

#[no_mangle]
pub extern "C" fn a_at2(a: Array, i: f64, j: f64) -> usize {
    if a.is_null() {
        fail("Array used before its DIM");
    }
    let (strings, one, two) = parts(a);
    let (n, m) = (i as i32, j as i32);
    if i < 0.0 || j < 0.0 || n as usize >= one || m as usize >= two {
        fail("Subscript out of range");
    }
    address(a, strings, n as usize * two + m as usize)
}
