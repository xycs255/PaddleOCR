#!/usr/bin/env python3
"""把第一阶段 ramdisk（vinit.cpio）做成安卓 init_boot 镜像（boot 镜像头 v4，只有 ramdisk）。

真手机（安卓 13 起）的 init_boot 分区就是这个格式：4096 字节的头，后面是 lz4 legacy 压缩的 ramdisk。
虚拟机里它是一块可写的裸盘（/dev/block/by-name/init_boot），App 开机时从里面取出 ramdisk 交给内核
（内核自己会解 lz4/gzip）；KernelSU 的 ksud boot-patch 改的就是这个镜像：把 /init 换成 ksuinit、
加进 kernelsu.ko，再刷回分区。

用法：mkinitboot.py <ramdisk.cpio> <输出 init_boot.img> [--raw]
  --raw  ramdisk 不压缩（默认用系统的 lz4 -l 压成 lz4 legacy，和真机一样）
"""
import struct
import subprocess
import sys

PAGE = 4096


def lz4_legacy(data: bytes) -> bytes:
    return subprocess.run(["lz4", "-l", "-12", "-c"], input=data, stdout=subprocess.PIPE, check=True).stdout


def build(ramdisk: bytes) -> bytes:
    hdr = struct.pack(
        "<8s4I4I I 1536s I",
        b"ANDROID!",
        0,                 # kernel_size：init_boot 没有内核
        len(ramdisk),
        0,                 # os_version
        PAGE,              # header_size（v3/v4 固定 4096）
        0, 0, 0, 0,        # reserved
        4,                 # header_version
        b"",               # cmdline
        0,                 # signature_size（v4）
    )
    out = hdr.ljust(PAGE, b"\0") + ramdisk
    return out.ljust((len(out) + PAGE - 1) // PAGE * PAGE, b"\0")


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if len(args) != 2:
        sys.exit(__doc__)
    data = open(args[0], "rb").read()
    if "--raw" not in sys.argv:
        data = lz4_legacy(data)
    open(args[1], "wb").write(build(data))


if __name__ == "__main__":
    main()
