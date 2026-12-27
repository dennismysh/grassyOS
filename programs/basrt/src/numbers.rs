//! Numbers to text and back. Numbers print with up to 15 digits, which hides
//! binary rounding: 0.1 + 0.2 prints as 0.3.
use crate::maths::ten_to;

pub const WIDTH: usize = 40;
const DIGITS: i32 = 15;

/// Write `x` with a leading space or minus sign.
pub fn format(x: f64, buf: &mut [u8; WIDTH]) -> &[u8] {
    let mut len = 0;
    let mut put = |b: u8| {
        buf[len] = b;
        len += 1;
    };
    put(if x < 0.0 { b'-' } else { b' ' });
    let x = libm::fabs(x);
    if x.is_nan() || x.is_infinite() {
        let word: &[u8] = if x.is_nan() { b"NaN" } else { b"Infinity" };
        word.iter().for_each(|b| put(*b));
        return &buf[..len];
    }

    // x = mantissa * 10^(exponent - 14), with 15 digits in the mantissa.
    let mut mantissa = 0u64;
    let mut exponent = 0;
    if x > 0.0 {
        exponent = libm::floor(libm::log10(x)) as i32;
        let scaled = |e: i32| {
            let shift = DIGITS - 1 - e;
            if shift > 300 {
                libm::round(x * ten_to(300) * ten_to(shift - 300)) as u64
            } else if shift >= 0 {
                libm::round(x * ten_to(shift)) as u64
            } else {
                libm::round(x / ten_to(-shift)) as u64
            }
        };
        mantissa = scaled(exponent);
        // log10 can be out by one next to a power of ten.
        if mantissa >= 1_000_000_000_000_000 {
            exponent += 1;
            mantissa = scaled(exponent);
        } else if mantissa < 100_000_000_000_000 {
            exponent -= 1;
            mantissa = scaled(exponent);
        }
    }
    let mut digits = [0u8; DIGITS as usize];
    for d in digits.iter_mut().rev() {
        *d = b'0' + (mantissa % 10) as u8;
        mantissa /= 10;
    }
    let used = digits.iter().rposition(|d| *d != b'0').map_or(1, |i| i + 1);

    if (-7..DIGITS).contains(&exponent) {
        let whole = exponent + 1;
        if whole <= 0 {
            put(b'0');
        }
        for i in 0..whole {
            put(digits[i as usize]);
        }
        if used as i32 > whole {
            put(b'.');
            for _ in whole..0 {
                put(b'0');
            }
            digits[whole.max(0) as usize..used].iter().for_each(|d| put(*d));
        }
    } else {
        put(digits[0]);
        if used > 1 {
            put(b'.');
            digits[1..used].iter().for_each(|d| put(*d));
        }
        put(b'E');
        put(if exponent < 0 { b'-' } else { b'+' });
        let e = exponent.unsigned_abs();
        if e >= 100 {
            put(b'0' + (e / 100) as u8);
        }
        put(b'0' + (e / 10 % 10) as u8);
        put(b'0' + (e % 10) as u8);
    }
    &buf[..len]
}

/// Read a number from the start of `b`, after any spaces. Returns it and how
/// many bytes it took; 0 bytes means there was no number.
pub fn parse(b: &[u8]) -> (f64, usize) {
    let at = |i: usize| b.get(i).copied().unwrap_or(0);
    let mut i = 0;
    while at(i) == b' ' {
        i += 1;
    }
    let negative = at(i) == b'-';
    if negative || at(i) == b'+' {
        i += 1;
    }
    let mut mantissa = 0u64;
    let mut exponent = 0i32;
    let mut any = false;
    let mut point = false;
    loop {
        match at(i) {
            d @ b'0'..=b'9' => {
                any = true;
                if mantissa < 100_000_000_000_000_000 {
                    mantissa = mantissa * 10 + (d - b'0') as u64;
                    exponent -= point as i32;
                } else {
                    exponent += !point as i32;
                }
            }
            b'.' if !point => point = true,
            _ => break,
        }
        i += 1;
    }
    if !any {
        return (0.0, 0);
    }
    if at(i) | 32 == b'e' {
        let signed = matches!(at(i + 1), b'+' | b'-') as usize;
        if at(i + 1 + signed).is_ascii_digit() {
            let minus = at(i + 1) == b'-';
            i += 1 + signed;
            let mut e = 0i32;
            while at(i).is_ascii_digit() {
                e = (e * 10 + (at(i) - b'0') as i32).min(9999);
                i += 1;
            }
            exponent += if minus { -e } else { e };
        }
    }
    let m = mantissa as f64;
    let x = if exponent < -300 {
        m / ten_to(300) / ten_to((-300 - exponent).min(300))
    } else if exponent < 0 {
        m / ten_to(-exponent)
    } else if mantissa == 0 {
        0.0
    } else {
        m * ten_to(exponent)
    };
    (if negative { -x } else { x }, i)
}
