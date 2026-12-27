//! SNAKE.WASM: eat the fruit, do not hit the walls or yourself. Steer with
//! the arrow keys, WASD or by swiping. The best score is kept in /SNAKE.TOP.
#![no_std]

use grassy_rt::pixels::Canvas;
use grassy_rt::{call, color, read_key, sound, syscall, ticks, wait_key, write, Key};

const COLUMNS: i32 = 20;
const ROWS: i32 = 16;
const CELL: i32 = 8;
const HEADER: i32 = 12;
const WIDTH: i32 = COLUMNS * CELL;
const HEIGHT: i32 = HEADER + ROWS * CELL;
const CELLS: usize = (COLUMNS * ROWS) as usize;
const TOP_FILE: &[u8] = b"/SNAKE.TOP";

type Place = (i32, i32);

struct Game {
    /// The body as a ring: `head` is the newest place, `length` go back.
    body: [Place; CELLS],
    head: usize,
    length: usize,
    direction: Place,
    fruit: Place,
    score: u32,
    random: u32,
}

enum Step {
    Moved,
    Ate,
    Crashed,
    Won,
}

impl Game {
    fn new(seed: u32) -> Game {
        let mut game = Game {
            body: [(0, 0); CELLS],
            head: 2,
            length: 3,
            direction: (1, 0),
            fruit: (0, 0),
            score: 0,
            random: seed | 1,
        };
        for i in 0..3 {
            game.body[i as usize] = (4 + i, ROWS / 2);
        }
        game.place_fruit();
        game
    }

    /// The place `back` steps behind the head.
    fn part(&self, back: usize) -> Place {
        self.body[(self.head + CELLS - back) % CELLS]
    }

    fn covers(&self, place: Place, length: usize) -> bool {
        (0..length).any(|i| self.part(i) == place)
    }

    /// Put the fruit on a random free cell.
    fn place_fruit(&mut self) {
        self.random ^= self.random << 13;
        self.random ^= self.random >> 17;
        self.random ^= self.random << 5;
        let start = (self.random % CELLS as u32) as i32;
        for i in 0..CELLS as i32 {
            let at = (start + i) % CELLS as i32;
            let place = (at % COLUMNS, at / COLUMNS);
            if !self.covers(place, self.length) {
                self.fruit = place;
                return;
            }
        }
    }

    fn step(&mut self) -> Step {
        let (x, y) = self.part(0);
        let next = (x + self.direction.0, y + self.direction.1);
        let inside = (0..COLUMNS).contains(&next.0) && (0..ROWS).contains(&next.1);
        let eats = next == self.fruit;
        // The tail moves out of the way unless the snake grows.
        let stays = if eats { self.length } else { self.length - 1 };
        if !inside || self.covers(next, stays) {
            return Step::Crashed;
        }
        self.head = (self.head + 1) % CELLS;
        self.body[self.head] = next;
        if !eats {
            return Step::Moved;
        }
        self.length += 1;
        self.score += 10;
        if self.length == CELLS {
            return Step::Won;
        }
        self.place_fruit();
        Step::Ate
    }

    fn draw(&self, canvas: &mut Canvas, top: u32) {
        canvas.clear(color::BLACK);
        canvas.rect(0, 0, WIDTH, HEADER, color::BLUE);
        let mut digits = [0; 10];
        canvas.text(4, 1, 2, color::WHITE, number(self.score, &mut digits));
        let best = number(top, &mut digits);
        let left = WIDTH - 2 - best.len() as i32 * 8;
        canvas.text(left, 1, 2, color::YELLOW, best);
        canvas.text(left - 18, 4, 1, color::YELLOW, b"TOP");

        let (x, y) = self.fruit;
        canvas.rect(x * CELL + 1, HEADER + y * CELL + 2, 6, 5, color::LIGHT_RED);
        canvas.rect(x * CELL + 4, HEADER + y * CELL, 2, 2, color::GREEN);
        for i in (0..self.length).rev() {
            let (x, y) = self.part(i);
            let shade = if i == 0 { color::YELLOW } else { color::LIGHT_GREEN };
            canvas.rect(x * CELL, HEADER + y * CELL, CELL - 1, CELL - 1, shade);
        }
    }
}

/// Write a number in decimal.
fn number(mut value: u32, buffer: &mut [u8; 10]) -> &[u8] {
    let mut at = buffer.len();
    loop {
        at -= 1;
        buffer[at] = b'0' + (value % 10) as u8;
        value /= 10;
        if value == 0 {
            return &buffer[at..];
        }
    }
}

fn load_top() -> u32 {
    let file = syscall(call::OPEN, TOP_FILE.as_ptr() as i32, TOP_FILE.len() as i32, 0, 0) as i32;
    if file < 0 {
        return 0;
    }
    let mut text = [0u8; 10];
    syscall(call::READ, file, text.as_mut_ptr() as i32, text.len() as i32, 0);
    syscall(call::CLOSE, file, 0, 0, 0);
    text.iter()
        .take_while(|c| c.is_ascii_digit())
        .fold(0u32, |n, c| n.wrapping_mul(10).wrapping_add((c - b'0') as u32))
}

/// Keep the best score. A full disk only means it is forgotten.
fn save_top(top: u32) {
    let file = syscall(call::CREATE, TOP_FILE.as_ptr() as i32, TOP_FILE.len() as i32, 0, 0) as i32;
    if file < 0 {
        return;
    }
    let mut digits = [0; 10];
    let text = number(top, &mut digits);
    syscall(call::WRITE, file, text.as_ptr() as i32, text.len() as i32, 0);
    syscall(call::CLOSE, file, 0, 0, 0);
}

fn is_quit(key: Key) -> bool {
    matches!(key, Key::Escape | Key::Byte(b'q' | b'Q'))
}

fn direction(key: Key) -> Option<Place> {
    match key {
        Key::Up | Key::Byte(b'w' | b'W') => Some((0, -1)),
        Key::Down | Key::Byte(b's' | b'S') => Some((0, 1)),
        Key::Left | Key::Byte(b'a' | b'A') => Some((-1, 0)),
        Key::Right | Key::Byte(b'd' | b'D') => Some((1, 0)),
        _ => None,
    }
}

/// Play one game. `None` means the player quit.
fn play(canvas: &mut Canvas, top: u32) -> Option<u32> {
    let mut game = Game::new(ticks() as u32);
    loop {
        game.draw(canvas, top.max(game.score));
        canvas.show();

        // The snake speeds up as it grows. One turn counts per step; a second
        // quick one waits in the keyboard for the next step.
        let pace = (170 - game.length as i64 * 2).max(70);
        let end = ticks() + pace;
        let mut turned = false;
        loop {
            let left = end - ticks();
            if left <= 0 {
                break;
            }
            if turned {
                grassy_rt::sleep(left as i32);
            } else if wait_key(left as i32) {
                let key = read_key();
                if is_quit(key) {
                    return None;
                }
                if let Some(d) = direction(key) {
                    // Turning straight back would be an instant crash.
                    if d.0 * game.direction.0 + d.1 * game.direction.1 == 0 {
                        game.direction = d;
                        turned = true;
                    }
                }
            }
        }

        match game.step() {
            Step::Moved => {}
            Step::Ate => {
                sound(880, 40);
                sound(1320, 60);
            }
            Step::Crashed => {
                for hertz in [330, 247, 165] {
                    sound(hertz, 120);
                }
                return Some(game.score);
            }
            Step::Won => {
                for hertz in [523, 659, 784, 1047] {
                    sound(hertz, 120);
                }
                return Some(game.score);
            }
        }
    }
}

/// Show the end of a game over its last picture. True to play again.
fn again(canvas: &mut Canvas, score: u32, record: bool) -> bool {
    canvas.rect(20, 40, 120, 64, color::BLUE);
    canvas.text(44, 46, 2, color::WHITE, b"GAME OVER");
    let mut digits = [0; 10];
    let text = number(score, &mut digits);
    canvas.text(80 - text.len() as i32 * 6, 60, 3, color::YELLOW, text);
    if record {
        canvas.text(52, 80, 1, color::LIGHT_GREEN, b"NEW TOP SCORE");
    }
    canvas.text(30, 92, 1, color::WHITE, b"ENTER: AGAIN    Q: QUIT");
    canvas.show();
    // Let a last hurried turn pass before listening.
    grassy_rt::sleep(400);
    loop {
        match read_key() {
            Key::Byte(13 | b' ') => return true,
            key if is_quit(key) => return false,
            _ => {}
        }
    }
}

#[no_mangle]
pub extern "C" fn _start() {
    let mut pixels = [0u8; (WIDTH * HEIGHT) as usize];
    let Some(mut canvas) = Canvas::start(&mut pixels, WIDTH, HEIGHT) else {
        write(b"SNAKE needs a pixel screen.\r\n");
        return;
    };
    let mut top = load_top();
    while let Some(score) = play(&mut canvas, top) {
        let record = score > top;
        if record {
            top = score;
            save_top(top);
        }
        if !again(&mut canvas, score, record) {
            break;
        }
    }
}
