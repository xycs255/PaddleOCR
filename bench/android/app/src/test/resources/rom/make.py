#!/usr/bin/env python3
"""做「ROM 检查」单元测试用的小镜像。内容全是这里编出来的，没有厂商的文件。

用法（要 root，才能写 SELinux 标签）：python3 -I make.py 一个空目录
要 mke2fs、e2fsck、debugfs（e2fsprogs）、mkfs.erofs 1.7 以上（带 lz4、lzma、deflate）、libzstd，
mkfs.f2fs、sload.f2fs（f2fs-tools。发行版里编好的多半不带 lz4，要自己编一份放在 PATH 前面）。
做好的 *.xz、*.zst 和 tree.txt 拷到这个目录。改了内容要全部重做，几个镜像里装的是同一棵树。
"""
import ctypes, hashlib, lzma, os, shutil, subprocess, sys

out = os.path.abspath(sys.argv[1])
here = os.path.join(out, 'tree')
T = 1700000000


def text(seed, size):
    """能压缩、又不会全一样的内容"""
    b, x = bytearray(), seed
    while len(b) < size:
        x = (x * 1103515245 + 12345) & 0x7fffffff
        b += b'%d line %x of the test file\n' % (x % 97, x >> 9)
    return bytes(b[:size])


def noise(seed, size):
    b, i = b'', 0
    while len(b) < size:
        b += hashlib.sha256(b'%d %d' % (seed, i)).digest()
        i += 1
    return b[:size]


def put(path, data):
    p = os.path.join(here, path)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, 'wb') as f:
        f.write(data)


def link(path, to):
    p = os.path.join(here, path)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    os.symlink(to, p)


shutil.rmtree(here, ignore_errors=True)
os.makedirs(here)
put('system/build.prop', b'''# mini
ro.build.version.sdk=35
ro.build.version.release=15
ro.system.product.cpu.abilist=arm64-v8a
ro.build.version.oplusrom.display=15.0.1
''')
put('system/etc/selinux/plat_sepolicy.cil', b'(type init)\n(type maker_prop)\n(typeattribute domain)\n' + b'; note\n' * 50)
put('system/etc/selinux/mapping/34.0.cil', b'(typeattributeset init_34_0 (init))\n(typeattributeset gone_34_0 (init))\n')
put('system/etc/selinux/plat_property_contexts', b'ro.maker. u:object_r:maker_prop:s0\nro.other. u:object_r:nobody_prop:s0\n')
put('system/etc/vintf/compatibility_matrix.7.xml', b'<compatibility-matrix version="8.0" type="framework" level="7"></compatibility-matrix>\n')
put('system/etc/init/maker.rc', b'service makerd /system/bin/makerd\n    class core\n    critical\n')
put('data/empty', b'')
put('data/tiny', b'x')
put('data/block', text(1, 4096))
put('data/text', text(2, 70001))
put('data/noise', noise(3, 9000))
put('data/mixed', text(4, 12000) + noise(5, 20000) + b'\0' * 40000 + text(4, 12000))
put('data/same', text(2, 70001))
p = os.path.join(here, 'data/hole')
with open(p, 'wb') as f:
    f.write(b'begin')
    f.seek(300000)
    f.write(b'end')
for i in range(260):
    put('many/file-with-a-rather-long-name-%03d' % i, b'%d\n' % i)
link('short', 'data/text')
link('abs', '/data/tiny')
link('long', './' * 60 + 'data/tiny')
link('loop', 'loop2')
link('loop2', 'loop')
link('data/up', '../../../data/tiny')

lines = []
for d, ds, fs in os.walk(here):
    ds.sort()
    for n in sorted(ds + fs):
        p = os.path.join(d, n)
        r = p[len(here):]
        label = 'u:object_r:test_%s_file:s0' % ('dir' if os.path.isdir(p) and not os.path.islink(p) else n.replace('-', '_')[:20])
        os.setxattr(p, 'security.selinux', label.encode() + b'\0', follow_symlinks=False)
        os.utime(p, (T, T), follow_symlinks=False)
        if os.path.islink(p):
            lines.append('L %s %s %s' % (r, label, os.readlink(p)))
        elif os.path.isdir(p):
            lines.append('D %s %s' % (r, label))
        else:
            b = open(p, 'rb').read()
            lines.append('F %s %s %d %s' % (r, label, len(b), hashlib.md5(b).hexdigest()))
with open(os.path.join(out, 'tree.txt'), 'w') as f:
    f.write('\n'.join(sorted(lines)) + '\n')


def run(*a, ok=(0,)):
    e = dict(os.environ, E2FSPROGS_FAKE_TIME=str(T))
    r = subprocess.run(a, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=e)
    if r.returncode not in ok:
        sys.exit(' '.join(a) + '\n' + r.stdout.decode())


def done(name):
    p = os.path.join(out, name)
    with open(p, 'rb') as f, open(p + '.xz', 'wb') as g:
        g.write(lzma.compress(f.read(), preset=9))
    os.remove(p)


def ext4(name, size, *a):
    p = os.path.join(out, name)
    with open(p, 'wb') as f:
        f.truncate(size)
    run('mke2fs', '-q', '-F', '-t', 'ext4', '-U', '00000000-0000-0000-0000-000000000001', '-E', 'hash_seed=00000000-0000-0000-0000-000000000002',
        *a, '-d', here, p)
    run('e2fsck', '-fyD', p, ok=(0, 1))  # -D：大目录改成带索引的
    done(name)


def erofs(name, *a):
    p = os.path.join(out, name)
    run('mkfs.erofs', '--quiet', '-T%d' % T, '-U', '00000000-0000-0000-0000-000000000001', *a, p, here)
    done(name)


ext4('ext4.img', 4 << 20, '-b', '4096', '-I', '256', '-O', 'inline_data,^has_journal')
ext4('ext4-1k.img', 3 << 20, '-b', '1024', '-I', '128', '-O', '^has_journal,^64bit')
# bigalloc：超级块里写的第一块是 0，超级块却在第 1 块
ext4('ext4-1k-big.img', 4 << 20, '-b', '1024', '-I', '256', '-O', 'bigalloc,^has_journal', '-C', '4096')
erofs('erofs.img')
# mkfs.erofs 1.7.1 把有空洞的文件分块时会写错（它自己的 fsck 读出来也不对），所以这个镜像里不放
erofs('erofs-chunk.img', '--exclude-path=data/hole', '--chunksize=4096', '-Eforce-inode-extended')
erofs('erofs-lz4.img', '-zlz4')
erofs('erofs-lz4-full.img', '-zlz4hc', '-C65536', '-Elegacy-compress,ztailpacking')
erofs('erofs-lz4-big.img', '-zlz4hc', '-C65536', '-Eztailpacking')
erofs('erofs-lz4-frag.img', '-zlz4hc', '-C32768', '-Eall-fragments,dedupe')
erofs('erofs-lzma.img', '-zlzma', '-C65536', '-Efragments')
erofs('erofs-deflate.img', '-zdeflate', '-C16384')



def f2fs(name, size, feature, *a, src=here):
    p, fc = os.path.join(out, name), os.path.join(out, 'fc')
    with open(p, 'wb') as f:
        f.truncate(size)
    with open(fc, 'w') as f:
        for l in lines:
            w = l.split(' ')
            f.write('%s\t%s\n' % (w[1].replace('.', '[.]') or '/', w[2]))
    run('mkfs.f2fs', '-q', '-f', '-r', '-T', str(T), '-U', '00000000-0000-0000-0000-000000000001', '-O', feature, p)
    run('sload.f2fs', '-f', src, '-t', '/', '-s', fc, '-T', str(T), *a, p)
    run('fsck.f2fs', '-f', p, ok=(0, 1, 255))  # sload 不记哪些块用过了，补上
    os.remove(fc)
    done(name)


f2fs('f2fs.img', 64 << 20, 'extra_attr,inode_checksum,inode_crtime')
f2fs('f2fs-old.img', 64 << 20, 'sb_checksum')
f2fs('f2fs-lz4.img', 64 << 20, 'extra_attr,compression', '-c', '-a', 'lz4', '-L', '3')
f2fs('f2fs-ro.img', 32 << 20, 'ro,extra_attr,compression', '-c', '-a', 'lz4', '-r')
# 大到要用间接块的一个文件：每 4 KB 写着自己是第几块
big = os.path.join(out, 'big')
os.makedirs(big)
with open(os.path.join(big, 'big'), 'wb') as f:
    for i in range(4200):
        f.write(b'%08d' % i * 512)
f2fs('f2fs-big.img', 96 << 20, 'extra_attr', src=big)
f2fs('f2fs-bigz.img', 96 << 20, 'extra_attr,compression', '-c', '-a', 'lz4', src=big)
shutil.rmtree(big)

# zstd：内容和 data/text、data/mixed 一样
z = ctypes.CDLL('libzstd.so.1')
z.ZSTD_compressBound.restype = z.ZSTD_compress.restype = ctypes.c_size_t


def zstd(name, data, level):
    n = z.ZSTD_compressBound(ctypes.c_size_t(len(data)))
    o = ctypes.create_string_buffer(n)
    n = z.ZSTD_compress(o, ctypes.c_size_t(n), data, ctypes.c_size_t(len(data)), level)
    with open(os.path.join(out, name), 'wb') as f:
        f.write(o.raw[:n])


zstd('text-1.zst', text(2, 70001), 1)
zstd('text-19.zst', text(2, 70001), 19)
zstd('mixed-3.zst', open(os.path.join(here, 'data/mixed'), 'rb').read(), 3)
zstd('big-5.zst', text(6, 400000), 5)
shutil.rmtree(here)
