#!/bin/bash
# a64link.sh <vmxts.o> <out prefix>: puts the object at a fixed address, with places for the three functions it takes from
# libc (a64.py does those itself), and writes <prefix>.dis and <prefix>.bin for a64.py.
set -euo pipefail
NB="${NDK:-${ANDROID_HOME:-/opt/android-sdk}/ndk/30.0.16248370}/toolchains/llvm/prebuilt/linux-x86_64/bin"
printf '.text\n.globl memcpy, memset, getauxval\nmemcpy: udf #0\nmemset: udf #0\ngetauxval: udf #0\n' > "$2.s"
"$NB/clang" --target=aarch64-linux-android30 -c -o "$2.libc.o" "$2.s"
# no rounding up to page sizes in the flat file: everything in one segment
printf 'SECTIONS { . = 0x10000; .text : { *(.text .text.*) } .rodata : { *(.rodata .rodata.*) } .data : { *(.data .data.* .bss .bss.*) } /DISCARD/ : { *(.eh_frame .comment .note*) } }\n' > "$2.ld"
"$NB/ld.lld" -m aarch64linux --no-relax -e vmx_crypt -T "$2.ld" -o "$2.elf" "$1" "$2.libc.o"
"$NB/llvm-objdump" -d --no-show-raw-insn "$2.elf" > "$2.dis"
"$NB/llvm-objcopy" -O binary "$2.elf" "$2.bin"
