#!/bin/sh
# Build the programs that come with grassyOS and put them in the kernel.
# BASIC carries its run-time library inside it, so that is built first.
set -e
cd "$(dirname "$0")"
target=wasm32-unknown-unknown
cargo build --release --target $target -p basrt
cargo build --release --target $target
for program in basic edit; do
    name=$(echo $program | tr a-z A-Z)
    cp target/$target/release/$program.wasm ../kernel/src/main/resources/grassyos/programs/$name.WASM
done
