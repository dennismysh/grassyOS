# grassyOS

A small operating system that runs as an Android app, shaped by the design of
Tim Paterson's 86-DOS 1.00 kernel from April 1981.

It boots to a COMMAND.COM-style prompt on a disk that uses GrassFS, a file
system descended from 86-DOS's FAT, and runs programs written as WebAssembly
modules. The editing keys of 86-DOS's line input sit on a row above the
keyboard.

```
grassyOS 0.1
Shaped by 86-DOS 1.00, written by Tim Paterson in 1981.
Type HELP for commands.

/> hello there
Hello from grassyOS!
Kernel version 0.1
You typed: there
```

## Layout

| Folder | What it holds |
|---|---|
| `spec/haskell` | The GrassFS reference model in Haskell: the byte layout, every operation on the bytes, and QuickCheck properties that the bytes agree with an abstract model. |
| `spec/testdisks` | Disk images written by the model, with the scripts that made them and listings of their files. The Kotlin kernel must produce the same bytes. |
| `kernel` | The kernel in plain Kotlin: GrassFS, the numbered system calls, the 86-DOS line editor, the shell, and the WebAssembly runner (Chasm). No Android code, so it builds and tests on any JDK. |
| `app` | The Android app: a Compose terminal, and the hardware layer (screen and keyboard, share sheet as printer, clipboard as aux, a disk image file). |
| `programs` | `grassy-rt`, the small Rust library a program uses to call the kernel, the HELLO and SPIN programs, and 86-DOS: `i8086` (the processor), `dos86` (the machine around it) and `dos86-disk` (builds its disk). |
| `reference/paterson-listings` | Tim Paterson's 1981 DOS listings, as transcribed by the Paterson Listings project, with their own licence and README. |

## Building

The reference model (GHC 9.4 or newer, with QuickCheck):

```
cd spec/haskell
cabal run grassfs -- test
cabal run grassfs -- check ../testdisks
```

The kernel and its tests (JDK 17 or newer):

```
./gradlew :kernel:test
```

The Android app needs the Android SDK, found through `ANDROID_HOME` or
`local.properties`. Without it, the build leaves the app out.

```
./gradlew :app:assembleDebug
```

The programs (Rust with the `wasm32-unknown-unknown` target):

```
cd programs
cargo build --release --target wasm32-unknown-unknown
```

## Writing a program

A grassyOS program is a WebAssembly module that imports one function,
`grassy.syscall(n, a, b, c, d) -> i64`, exports its memory as `memory`, and
exports `_start`. `n` is the call number; results of zero or more mean
success, negative results are error codes. See `programs/grassy-rt` and the
call table in `kernel/src/main/kotlin/grassyos/kernel/Kernel.kt`.

## 86-DOS

`86DOS` starts the 86-DOS 1.00 kernel of 28 April 1981 on an emulated 8086
with 256 KB of memory and one 616 KB disk. The disk is an ordinary file,
`86DOS.IMG`, made on the first run; `86DOS name.img` starts from another.

```
/> 86DOS
86-DOS version 1.00
Copyright 1980,81 Seattle Computer Products, Inc.
Enter today's date (m-d-y): 12-27-2026

COMMAND for grassyOS. Type HELP for commands.

A:ASM HELLO
A:HEX2BIN HELLO
A:HELLO
Hello from 1981!
```

- The kernel is assembled from Tim Paterson's listing, unchanged, by Seattle
  Computer Products' own assembler. That assembler's bytes are read off its
  printout, and it has to assemble its own source back to the same bytes
  before it is used.
- The listings do not include 86-DOS's `COMMAND.COM`, its hardware layer or
  `HEX2BIN`. The ones here are new, written in the same assembly language, and
  their sources are in `programs/dos86/disk`.
- The disk also holds the assembler and the kernel's source, so 86-DOS can
  rebuild itself: `ASM 86DOS`.
- `AUX` is the clipboard and `PRN` the share sheet. `COPY AUX NOTE.TXT` brings
  text in.
- `EXIT` leaves. Ctrl-C stops the whole machine, like its power switch; use
  `EXIT` so that 86-DOS writes everything to the disk first.

To rebuild it after changing anything in `programs/dos86/disk` or `i8086`:

```
cd programs
cargo run --release -p dos86-disk
cargo build --release --target wasm32-unknown-unknown
cp target/wasm32-unknown-unknown/release/dos86.wasm \
   ../kernel/src/main/resources/grassyos/programs/86DOS.WASM
```

## Credits

The listings in `reference/paterson-listings` are Tim Paterson's, from the
[Paterson Listings](https://github.com/DOS-History/Paterson-Listings) project
by Yufeng Gao and its contributors, released under the MIT licence
(Copyright Microsoft Corporation) kept beside them. grassyOS's own
kernel reads them as a design reference and contains none of their code.
`86DOS.WASM` contains the 86-DOS 1.00 kernel and the ASM 2.43 assembler built
from them, and carries the licence on its disk as `LICENSE.TXT`.

WebAssembly programs run on [Chasm](https://github.com/CharlieTap/chasm),
under its MIT or Apache 2.0 licence.
