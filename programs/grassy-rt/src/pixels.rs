//! Pixel pictures. Draw on a [`Canvas`] in the program's own memory, then
//! `show` it.

use crate::{call, syscall};

/// A picture of `width` by `height` pixels, one byte each, holding a color
/// from `grassy_rt::color`.
pub struct Canvas<'a> {
    pixels: &'a mut [u8],
    width: i32,
    height: i32,
}

impl<'a> Canvas<'a> {
    /// Switch the screen to pixels, at most 320 by 320. `None` if `pixels` is
    /// not `width * height` long or the machine has no pixel screen.
    pub fn start(pixels: &'a mut [u8], width: i32, height: i32) -> Option<Self> {
        let fits = pixels.len() as i64 == width as i64 * height as i64;
        if !fits || syscall(call::PIXELS, width, height, 0, 0) < 0 {
            return None;
        }
        Some(Canvas { pixels, width, height })
    }

    /// Put the picture on the screen.
    pub fn show(&self) {
        syscall(call::DRAW, self.pixels.as_ptr() as i32, self.pixels.len() as i32, 0, 0);
    }

    pub fn clear(&mut self, color: i32) {
        self.pixels.fill(color as u8);
    }

    /// Set one pixel. Places outside the picture are ignored.
    pub fn set(&mut self, x: i32, y: i32, color: i32) {
        if (0..self.width).contains(&x) && (0..self.height).contains(&y) {
            self.pixels[(y * self.width + x) as usize] = color as u8;
        }
    }

    /// Fill a rectangle.
    pub fn rect(&mut self, x: i32, y: i32, width: i32, height: i32, color: i32) {
        for row in y..y + height {
            for column in x..x + width {
                self.set(column, row, color);
            }
        }
    }

    /// Write capitals, digits, `-` and `:` in 3 by 5 letters, each pixel
    /// `scale` wide. Letters are `4 * scale` apart. Others leave a gap.
    pub fn text(&mut self, x: i32, y: i32, scale: i32, color: i32, text: &[u8]) {
        for (i, &letter) in text.iter().enumerate() {
            let left = x + i as i32 * 4 * scale;
            let shape = glyph(letter);
            for bit in 0..15 {
                if shape >> (14 - bit) & 1 == 1 {
                    self.rect(left + bit % 3 * scale, y + bit / 3 * scale, scale, scale, color);
                }
            }
        }
    }
}

/// Go back to the text screen. The kernel also does this when a program ends.
pub fn stop() {
    syscall(call::PIXELS, 0, 0, 0, 0);
}

/// A letter's 15 pixels, three to a row from the top.
fn glyph(letter: u8) -> u16 {
    const DIGITS: [u16; 10] = [
        0b111_101_101_101_111,
        0b010_110_010_010_111,
        0b111_001_111_100_111,
        0b111_001_111_001_111,
        0b101_101_111_001_001,
        0b111_100_111_001_111,
        0b111_100_111_101_111,
        0b111_001_001_001_001,
        0b111_101_111_101_111,
        0b111_101_111_001_111,
    ];
    const LETTERS: [u16; 26] = [
        0b010_101_111_101_101, // A
        0b110_101_110_101_110,
        0b011_100_100_100_011,
        0b110_101_101_101_110,
        0b111_100_110_100_111, // E
        0b111_100_110_100_100,
        0b011_100_101_101_011,
        0b101_101_111_101_101,
        0b111_010_010_010_111, // I
        0b001_001_001_101_010,
        0b101_101_110_101_101,
        0b100_100_100_100_111,
        0b101_111_111_101_101, // M
        0b110_101_101_101_101,
        0b010_101_101_101_010,
        0b110_101_110_100_100,
        0b010_101_101_110_011, // Q
        0b110_101_110_101_101,
        0b011_100_010_001_110,
        0b111_010_010_010_010,
        0b101_101_101_101_111, // U
        0b101_101_101_101_010,
        0b101_101_111_111_101,
        0b101_101_010_101_101,
        0b101_101_010_010_010, // Y
        0b111_001_010_100_111,
    ];
    match letter {
        b'0'..=b'9' => DIGITS[(letter - b'0') as usize],
        b'A'..=b'Z' => LETTERS[(letter - b'A') as usize],
        b'-' => 0b000_000_111_000_000,
        b':' => 0b000_010_000_010_000,
        _ => 0,
    }
}
