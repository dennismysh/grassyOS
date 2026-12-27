//! Source text to tokens.
use alloc::string::String;
use alloc::vec::Vec;

#[derive(Clone, Debug, PartialEq)]
pub enum Tok {
    Num(f64),
    Str(Vec<u8>),
    /// A name or keyword in capitals, with its `$` if it has one.
    Word(String),
    /// A sign: one of `+-*/\^=<>(),;:#?`, or L for <=, G for >=, N for <>.
    Sign(u8),
    /// One DATA item, kept as text.
    Data(Vec<u8>),
    End,
}

/// One line of the file, with the line number EDIT shows for it.
pub struct Line {
    pub number: u32,
    pub toks: Vec<Tok>,
}

pub fn lines(source: &[u8]) -> Result<Vec<Line>, (u32, String)> {
    let mut out = Vec::new();
    for (i, raw) in source.split(|b| *b == b'\n').enumerate() {
        let text = raw.strip_suffix(b"\r").unwrap_or(raw);
        let number = i as u32 + 1;
        let toks = tokens(text).map_err(|e| (number, e))?;
        out.push(Line { number, toks });
    }
    Ok(out)
}

fn tokens(s: &[u8]) -> Result<Vec<Tok>, String> {
    let at = |i: usize| s.get(i).copied().unwrap_or(0);
    let mut out = Vec::new();
    let mut i = 0;
    while i < s.len() {
        let c = s[i];
        let start = i;
        match c {
            b' ' | b'\t' | 0x1A => i += 1,
            b'\'' => break,
            b'"' => {
                i += 1;
                while i < s.len() && s[i] != b'"' {
                    i += 1;
                }
                out.push(Tok::Str(s[start + 1..i].to_vec()));
                i += 1;
            }
            b'&' if at(i + 1) | 32 == b'h' => {
                i += 2;
                let digits = i;
                while at(i).is_ascii_hexdigit() {
                    i += 1;
                }
                let text = core::str::from_utf8(&s[digits..i]).unwrap_or("");
                let n = u64::from_str_radix(text, 16).map_err(|_| String::from("Bad hexadecimal number"))?;
                out.push(Tok::Num(n as f64));
            }
            b'0'..=b'9' | b'.' => {
                while at(i).is_ascii_digit() || at(i) == b'.' {
                    i += 1;
                }
                let sign = matches!(at(i + 1), b'+' | b'-') as usize;
                if at(i) | 32 == b'e' && at(i + 1 + sign).is_ascii_digit() {
                    i += 1 + sign;
                    while at(i).is_ascii_digit() {
                        i += 1;
                    }
                }
                let text = core::str::from_utf8(&s[start..i]).unwrap_or("");
                out.push(Tok::Num(text.parse().map_err(|_| alloc::format!("Bad number {text}"))?));
            }
            b'A'..=b'Z' | b'a'..=b'z' | b'_' => {
                while at(i).is_ascii_alphanumeric() || at(i) == b'_' {
                    i += 1;
                }
                if at(i) == b'$' {
                    i += 1;
                }
                if matches!(at(i), b'%' | b'!' | b'&') && !(at(i) == b'&' && at(i + 1) | 32 == b'h') {
                    return Err(String::from("Names of numbers end without a % ! or & sign here"));
                }
                let word = String::from_utf8_lossy(&s[start..i]).to_ascii_uppercase();
                if word == "REM" {
                    break;
                }
                let is_data = word == "DATA";
                out.push(Tok::Word(word));
                if is_data {
                    i = data_items(s, i, &mut out);
                }
            }
            b'<' | b'>' => {
                let two = match (c, at(i + 1)) {
                    (b'<', b'=') => b'L',
                    (b'>', b'=') => b'G',
                    (b'<', b'>') => b'N',
                    _ => 0,
                };
                out.push(Tok::Sign(if two != 0 { two } else { c }));
                i += 1 + (two != 0) as usize;
            }
            b'+' | b'-' | b'*' | b'/' | b'\\' | b'^' | b'=' | b'(' | b')' | b',' | b';' | b':' | b'#' | b'?' => {
                out.push(Tok::Sign(c));
                i += 1;
            }
            _ => {
                let rest = String::from_utf8_lossy(&s[i..]);
                return Err(alloc::format!("Unexpected {}", rest.chars().next().unwrap_or('?')));
            }
        }
    }
    out.push(Tok::End);
    Ok(out)
}

/// DATA items run to the next comma, colon or line end, and need no quotes.
fn data_items(s: &[u8], mut i: usize, out: &mut Vec<Tok>) -> usize {
    let mut item = Vec::new();
    let mut quoted = false;
    let mut was_quoted = false;
    loop {
        let c = s.get(i).copied();
        match c {
            Some(b'"') => {
                quoted = !quoted;
                if !was_quoted {
                    item.clear();
                }
                was_quoted = true;
            }
            Some(b) if quoted || (b != b',' && b != b':') => {
                // Spaces around a quoted item are not part of it.
                if quoted || !was_quoted {
                    item.push(b);
                }
            }
            _ => {
                let bytes = if was_quoted { &item[..] } else { item.trim_ascii() };
                out.push(Tok::Data(bytes.to_vec()));
                item.clear();
                was_quoted = false;
                if c != Some(b',') {
                    return i;
                }
            }
        }
        i += 1;
    }
}
