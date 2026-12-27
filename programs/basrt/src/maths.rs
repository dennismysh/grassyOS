use crate::{fail, Cell};
use grassy_rt::{call, syscall};

/// 10^n for n >= 0, exact up to 10^22.
pub fn ten_to(n: i32) -> f64 {
    whole_power(10.0, n as u32)
}

fn whole_power(mut base: f64, mut n: u32) -> f64 {
    let mut out = 1.0;
    while n > 0 {
        if n & 1 == 1 {
            out *= base;
        }
        base *= base;
        n >>= 1;
    }
    out
}

#[no_mangle]
pub extern "C" fn m_pow(x: f64, y: f64) -> f64 {
    let n = libm::fabs(y);
    if y == libm::trunc(y) && n < 1024.0 {
        let p = whole_power(x, n as u32);
        return if y < 0.0 { m_div(1.0, p) } else { p };
    }
    if x < 0.0 {
        fail("A negative number has no fractional power");
    }
    libm::pow(x, y)
}

#[no_mangle]
pub extern "C" fn m_div(a: f64, b: f64) -> f64 {
    if b == 0.0 {
        fail("Division by zero");
    }
    a / b
}

/// `\`: divide and drop the fraction.
#[no_mangle]
pub extern "C" fn m_idiv(a: f64, b: f64) -> f64 {
    libm::trunc(m_div(a, b))
}

#[no_mangle]
pub extern "C" fn m_mod(a: f64, b: f64) -> f64 {
    if b == 0.0 {
        fail("Division by zero");
    }
    if libm::fabs(a) < 9e15 && libm::fabs(b) < 9e15 && a == a as i64 as f64 && b == b as i64 as f64 {
        return (a as i64 % b as i64) as f64;
    }
    libm::fmod(a, b)
}

#[no_mangle]
pub extern "C" fn m_sqr(x: f64) -> f64 {
    if x < 0.0 {
        fail("SQR of a negative number");
    }
    libm::sqrt(x)
}

#[no_mangle]
pub extern "C" fn m_log(x: f64) -> f64 {
    if x <= 0.0 {
        fail("LOG needs a number above zero");
    }
    libm::log(x)
}

#[no_mangle]
pub extern "C" fn m_exp(x: f64) -> f64 {
    libm::exp(x)
}

#[no_mangle]
pub extern "C" fn m_sin(x: f64) -> f64 {
    libm::sin(x)
}

#[no_mangle]
pub extern "C" fn m_cos(x: f64) -> f64 {
    libm::cos(x)
}

#[no_mangle]
pub extern "C" fn m_tan(x: f64) -> f64 {
    libm::tan(x)
}

#[no_mangle]
pub extern "C" fn m_atn(x: f64) -> f64 {
    libm::atan(x)
}

#[no_mangle]
pub extern "C" fn m_sgn(x: f64) -> f64 {
    (x > 0.0) as i32 as f64 - (x < 0.0) as i32 as f64
}

// ------------------------------------------------------- random numbers

static SEED: Cell<u64> = Cell::new(0x9E37_79B9_7F4A_7C15);
static LAST: Cell<f64> = Cell::new(0.0);
static SEEDED: Cell<bool> = Cell::new(false);

/// Stir something unpredictable into the seed.
pub fn stir(n: u64) {
    let s = SEED.get();
    *s = (*s ^ n).wrapping_mul(0xBF58_476D_1CE4_E5B9).rotate_left(31);
}

#[no_mangle]
pub extern "C" fn m_randomize(n: f64) {
    *SEEDED.get() = true;
    *SEED.get() = 0x9E37_79B9_7F4A_7C15;
    stir(n.to_bits());
}

/// RND: a number from 0 up to but not including 1. RND(0) repeats the last.
/// Without RANDOMIZE the clock picks the numbers, so every run is different.
#[no_mangle]
pub extern "C" fn m_rnd(n: f64) -> f64 {
    if !*SEEDED.get() {
        *SEEDED.get() = true;
        stir(syscall(call::CLOCK, 0, 0, 0, 0) as u64);
        stir(syscall(call::CLOCK, 1, 0, 0, 0) as u64);
    }
    if n != 0.0 {
        // SplitMix64.
        let s = SEED.get();
        *s = s.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = *s;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^= z >> 31;
        *LAST.get() = (z >> 11) as f64 / (1u64 << 53) as f64;
    }
    *LAST.get()
}
