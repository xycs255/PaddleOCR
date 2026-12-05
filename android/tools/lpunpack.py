#!/usr/bin/env python3
"""把安卓的 super 分区（动态分区）拆成一个个分区镜像（system.img、product.img……）。

用法：lpunpack.py <super 镜像或整盘镜像> <输出目录> [--offset 字节]
整盘镜像（GPT，比如模拟器的 system.img）会自动找名为 super 的分区。
格式见 AOSP system/core/fs_mgr/liblp/include/liblp/metadata_format.h。
"""
import os
import struct
import sys

GEOMETRY_MAGIC = 0x616C4467
HEADER_MAGIC = 0x414C5030
RESERVED = 4096  # 分区开头保留的 4 KB
SECTOR = 512


def find_super_offset(f):
    f.seek(512)
    if f.read(8) != b"EFI PART":
        return 0
    f.seek(512 + 72)
    entries_lba, count, size = struct.unpack("<QII", f.read(16))
    for i in range(count):
        f.seek(entries_lba * 512 + i * size)
        e = f.read(size)
        first = struct.unpack("<Q", e[32:40])[0]
        name = e[56:128].decode("utf-16-le").rstrip("\0")
        if name == "super":
            return first * 512
    raise SystemExit("GPT 里没有 super 分区")


def main():
    src, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    with open(src, "rb") as f:
        base = int(sys.argv[4]) if len(sys.argv) > 4 and sys.argv[3] == "--offset" else find_super_offset(f)
        f.seek(base + RESERVED)
        magic, _size = struct.unpack("<II", f.read(8))
        if magic != GEOMETRY_MAGIC:
            raise SystemExit("不是 super 分区（几何信息的标记不对）")
        f.seek(base + RESERVED + 8 + 32)
        metadata_max, _slots, _block = struct.unpack("<III", f.read(12))
        meta = base + RESERVED + 2 * 4096  # 主、备两份几何信息之后是第一份元数据
        f.seek(meta)
        hdr = f.read(256)
        magic, major, minor, header_size = struct.unpack("<IHHI", hdr[:12])
        if magic != HEADER_MAGIC:
            raise SystemExit("元数据标记不对")
        tables_size = struct.unpack("<I", hdr[44:48])[0]
        descs = struct.unpack("<12I", hdr[80:128])
        f.seek(meta + header_size)
        tables = f.read(tables_size)

        def table(i):
            off, n, sz = descs[i * 3:i * 3 + 3]
            return [tables[off + k * sz: off + (k + 1) * sz] for k in range(n)]

        parts, extents = table(0), table(1)
        print(f"元数据版本 {major}.{minor}，{len(parts)} 个分区")
        for p in parts:
            name = p[:36].rstrip(b"\0").decode()
            _attr, first, num, _group = struct.unpack("<IIII", p[36:52])
            total = 0
            with open(os.path.join(out, name + ".img"), "wb") as o:
                for e in extents[first:first + num]:
                    sectors, ttype, data, _src = struct.unpack("<QIQI", e)
                    if ttype == 0:  # 线性：直接拷贝
                        f.seek(base + data * SECTOR)
                        left = sectors * SECTOR
                        while left:
                            chunk = f.read(min(left, 1 << 22))
                            o.write(chunk)
                            left -= len(chunk)
                    else:  # 零填充
                        o.seek(sectors * SECTOR, 1)
                    total += sectors * SECTOR
                o.truncate(total)
            print(f"  {name}: {total / 1048576:.1f} MB")


if __name__ == "__main__":
    main()
