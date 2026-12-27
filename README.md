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
| `programs` | `grassy-rt`, the small Rust library a program uses to call the kernel, and the HELLO and SPIN programs. |
| `reference/paterson-listings` | Tim Paterson's 1981 DOS listings, as transcribed by the Paterson Listings project, with their own licence and README. |

## Time travel

`SNAP` saves the whole disk and `BACK` puts it back.

| Command | What it does |
|---|---|
| `SNAP [name]` | Save the disk as it is now, under a name or the next number. |
| `SNAPS` | List the snapshots. |
| `BACK [name]` | Put the disk back to a snapshot, or to the newest one. |
| `BACK UNDO` | Return to the disk before the last `BACK` or disk swap. |
| `SNAP /D name` | Delete a snapshot. |
| `GIVE [name]` | Hand a copy of the disk, or of a snapshot, to a friend. |

`GIVE` opens Android's share sheet with a small `.grassy` file. On the other
phone, opening that file or sharing it to grassyOS offers to insert the disk.
Files you deleted are wiped from the copy first. Everything else on the disk
goes with it.

Snapshots live beside the disk image, not on it. A `.grassy` file is the raw
disk image, gzipped.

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

## Credits

The listings in `reference/paterson-listings` are Tim Paterson's, from the
[Paterson Listings](https://github.com/DOS-History/Paterson-Listings) project
by Yufeng Gao and its contributors, released under the MIT licence
(Copyright Microsoft Corporation) kept beside them. grassyOS reads them as a
design reference; it contains none of their code.

WebAssembly programs run on [Chasm](https://github.com/CharlieTap/chasm),
under its MIT or Apache 2.0 licence.
