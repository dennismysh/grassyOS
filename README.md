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

Sunday 2026-12-27
08:30

To do:
Water the plants

/> hello there
Hello from grassyOS!
Kernel version 0.1
You typed: there
```

Type `SNAKE` for a game. Swipe or use the arrow keys to steer, tap or press
Enter to play again, and press Q to quit. The best score is kept in
`SNAKE.TOP`.

## Layout

| Folder | What it holds |
|---|---|
| `spec/haskell` | The GrassFS reference model in Haskell: the byte layout, every operation on the bytes, and QuickCheck properties that the bytes agree with an abstract model. |
| `spec/testdisks` | Disk images written by the model, with the scripts that made them and listings of their files. The Kotlin kernel must produce the same bytes. |
| `kernel` | The kernel in plain Kotlin: GrassFS, the numbered system calls, the 86-DOS line editor, the shell, and the WebAssembly runner (Chasm). No Android code, so it builds and tests on any JDK. |
| `app` | The Android app: a Compose terminal, and the hardware layer (screen and keyboard, share sheet as printer, clipboard as aux, a disk image file). |
| `programs` | `grassy-rt`, the small Rust library a program uses to call the kernel, and the programs: HELLO, SNAKE, SORT, FIND, EDIT, BASIC, and SPIN and CHAIN for the tests. `grassy-std` adds a heap and file helpers, and `basrt` is the library inside every compiled BASIC program. |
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
./build.sh
```

This also copies EDIT and BASIC into the kernel's resources. BASIC carries
`basrt.wasm` inside it, so `basrt` has to be built first, which the script
does.

## Writing a program on the phone

`EDIT` is a line editor after 86-DOS's EDLIN, and `BASIC` is a compiler that
writes ordinary `.WASM` programs. Both run on grassyOS:

```
/> EDIT HI.BAS
New file. Type ? for help, or . to stop adding lines.
  1: FOR I = 1 TO 2
  2: PRINT "Hi"; I
  3: NEXT
  4: .
*E
Saved 3 lines in HI.BAS

/> BASIC HI
Wrote HI.WASM, 30822 bytes

/> HI
Hi 1
Hi 2
```

In EDIT, a line's number edits it: the "Copy all" key brings back the old
text and "Copy to" goes up to a character. `BASIC` alone lists the language.
Line numbers are optional. It has `SUB` and `FUNCTION` with their own
variables, `SELECT CASE`, arrays, `DATA`, files (devices too, so
`OPEN "PRN" FOR OUTPUT AS #1` works) and `SHELL`. Numbers are 64-bit floats,
and names ending in `$` hold text. `SYS(n, a, b, c, d)` makes any kernel call.
`LOCATE`, `COLOR`, `TIMER` and `SLEEP` use calls 49 to 53.

A compiled program is the run-time library in `programs/basrt` with the
program's own functions added, which is why the smallest is about 30 KB.

## Writing a program in another language

A grassyOS program is a WebAssembly module that imports one function,
`grassy.syscall(n, a, b, c, d) -> i64`, exports its memory as `memory`, and
exports `_start`. `n` is the call number; results of zero or more mean
success, negative results are error codes. See `programs/grassy-rt` and the
call table in `kernel/src/main/kotlin/grassyos/kernel/Kernel.kt`.

## Hardware as files

As in 86-DOS, some file names stand for hardware, in every folder. `DEVICES`
lists them. They work with every command and program that takes a file:

```
/> COPY README.TXT PRN      send a file to the share sheet
/> COPY AUX CLIP.TXT        save the clipboard
/> COPY CON NOTES.TXT       type a file in, ending with Ctrl-Z
/> COPY README.TXT VOICE    hear a file read aloud
/> TYPE GPS                 see where you are
/> COPY CAM PHOTO.JPG       take a picture
```

`CON`, `PRN` (also `LST`), `AUX` and `NUL` come with the kernel. The
Android app adds `VOICE`, `GPS` and `CAM` in `PhoneDevices.kt`. To add
another, implement `Device` in `kernel/src/main/kotlin/grassyos/kernel/Device.kt`
and return it from the hardware layer's `Bios.devices`. A program opens a
device with the ordinary open call. To send a request and read the answer, it
opens the device for both, writes, then reads. Error -15 means the device
could not do what was asked.

## Programs that work together

Every command can write to a file or device, read from one, or pass its
output to the next command:

```
/> DIR > LIST.TXT                 save the output (>> adds to the end)
/> SORT < NAMES.TXT > NAMES.TXT   sort a file into itself
/> TYPE NAMES.TXT | FIND "an" | SORT
```

Output meant for a file is kept in memory until the command ends, so a
command never sees its own half-written output, and a full disk leaves the
old file as it was. In "quotes", or after `^`, the signs are plain text.

A `.BAT` file holds commands to run in order, with `%1` to `%9` and `%*` for
its arguments, and `REM`, `PAUSE`, `ECHO ON/OFF`, `@`, `:LABEL`, `GOTO`,
`SHIFT`, `CALL`, `EXIT code` and `IF [NOT] EXIST file`, `ERRORLEVEL n` or
`"a"=="b"`. Unlike in DOS, a batch file that runs another one carries on
afterwards, with or without `CALL`, and an argument in quotes arrives without
them.

`AUTOEXEC.BAT` in the root runs at every start. A disk image opened from
outside asks first, until you say yes. New disks have one that shows
the date, the time and `TODO.TXT`. On an older disk, make it with
`ECHO @MORNING > /AUTOEXEC.BAT`: programs and batch files in
`kernel/src/main/resources/grassyos/programs` run by name even when they are
not on the disk.

A program runs another one with call 32 (`exec` and `shell` in `grassy-rt`).
It keeps its memory and open files while it waits, and gets back the exit
code. Ctrl-C ends the innermost program, or a whole batch file.

Calls 48 to 56 are for the screen, the clock and sound:

| Call | Arguments | What it does |
|---|---|---|
| 48 `screen_size` | | columns * 65536 + rows |
| 49 `cursor` | sub, column, row | 0 moves it, 1 returns column * 65536 + row, 2 hides it, 3 shows it |
| 50 `color` | foreground, background | 0 to 15 as on the IBM PC, or -1 for the screen's own color |
| 51 `erase_line` | | clears from the cursor to the end of the line |
| 52 `clock` | sub | 0 milliseconds for timing, 1 seconds since 1980-01-01 UTC |
| 53 `sleep` | milliseconds, wake | with wake 1, a key ends it early; returns 1 if a key is waiting |
| 54 `pixels` | width, height | shows pictures of this size, up to 320 by 320; 0, 0 goes back to text |
| 55 `draw` | pointer, length | a whole picture, one byte (color 0 to 15) for each pixel |
| 56 `sound` | hertz, milliseconds | queues a tone and returns at once; 0, 0 silences everything |

Arrow keys arrive as ESC and a letter: A up, B down, C right, D left.
`programs/snake` uses most of these. After changing a built-in program, copy
its `.wasm` file to `kernel/src/main/resources/grassyos/programs`.

## Credits

The listings in `reference/paterson-listings` are Tim Paterson's, from the
[Paterson Listings](https://github.com/DOS-History/Paterson-Listings) project
by Yufeng Gao and its contributors, released under the MIT licence
(Copyright Microsoft Corporation) kept beside them. grassyOS reads them as a
design reference; it contains none of their code.

WebAssembly programs run on [Chasm](https://github.com/CharlieTap/chasm),
under its MIT or Apache 2.0 licence.
