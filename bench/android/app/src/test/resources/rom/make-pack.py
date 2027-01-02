#!/usr/bin/env python3
"""ext4.img 压成 Java 自己不会压的几种，给 RomStageTest 用。要 brotli、zstandard、lz4 三个库。用法：make-pack.py ext4.img 输出目录"""
import struct
import sys

import brotli
import lz4.block
import lz4.frame
import zstandard

d = open(sys.argv[1], "rb").read()
out = sys.argv[2] + "/ext4.img."


def put(ext, b):
    with open(out + ext, "wb") as f:
        f.write(b)


z = zstandard.ZstdCompressor(compression_params=zstandard.ZstdCompressionParameters.from_level(19, write_checksum=1, write_content_size=0, window_log=20))
c = z.compressobj()
put("zst", c.compress(d) + c.flush())
put("br", brotli.compress(d, quality=11, lgwin=22))
c = lz4.frame.LZ4FrameCompressor(block_size=lz4.frame.BLOCKSIZE_MAX64KB, block_linked=True, compression_level=12, content_checksum=True, block_checksum=True)
put("lz4", c.begin(len(d)) + c.compress(d) + c.flush())
old = struct.pack("<I", 0x184C2102)
for i in range(0, len(d), 8 << 20):
    x = lz4.block.compress(d[i:i + (8 << 20)], store_size=False, mode="high_compression", compression=12)
    old += struct.pack("<I", len(x)) + x
put("old.lz4", old)
