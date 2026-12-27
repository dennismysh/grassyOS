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
| `ai` | The model behind the `AI` device: the download from Hugging Face, and running it with Google's LiteRT-LM. It also runs on a computer, for its tests. |
| `app` | The Android app: a Compose terminal, and the hardware layer (screen and keyboard, share sheet as printer, clipboard as aux, a disk image file). |
| `programs` | `grassy-rt`, the small Rust library a program uses to call the kernel, and the HELLO and SPIN programs. |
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

## The AI device

`AI` is a language model that runs on the phone itself. The network is used
once, to download the model from Hugging Face; questions and answers never
leave the phone.

```
/> AI INSTALL               download a model, after a yes
/> COPY QUESTION.TXT AI     ask what the file says, and see the answer
/> COPY AI ANSWER.TXT       keep the last answer as a file
```

| | Model | Download | For |
|---|---|---|---|
| `AI INSTALL LARGE` | [Gemma 4 E2B](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) | 2.5 GB | phones with 8 GB of memory or more |
| `AI INSTALL SMALL` | [Qwen3.5 0.8B](https://huggingface.co/litert-community/Qwen3.5-0.8B) | 0.5 GB | other 64-bit phones; quicker, but makes more mistakes |

`AI INSTALL` alone picks by the phone's memory. Ctrl-C stops a download, and
the next `AI INSTALL` carries on from there. Each question stands alone, and
can be up to 8 KB. `AI REMOVE` deletes the model.
LiteRT-LM keeps a working copy beside it, about 0.8 GB for the large model.

A program opens `AI` for reading and writing, writes a question, and reads the
answer as it is written.

The tests can ask a real model on a computer (it is downloaded each
time). LiteRT-LM's desktop package needs JDK 25:

```
GRASSYOS_AI_MODEL=SMALL ./gradlew :ai:test
```

## Credits

The listings in `reference/paterson-listings` are Tim Paterson's, from the
[Paterson Listings](https://github.com/DOS-History/Paterson-Listings) project
by Yufeng Gao and its contributors, released under the MIT licence
(Copyright Microsoft Corporation) kept beside them. grassyOS reads them as a
design reference; it contains none of their code.

WebAssembly programs run on [Chasm](https://github.com/CharlieTap/chasm),
under its MIT or Apache 2.0 licence.

The AI device runs [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM),
under the Apache 2.0 licence. The models it can download, Gemma 4 by Google
and Qwen3.5 by Alibaba, are under Apache 2.0 too.
