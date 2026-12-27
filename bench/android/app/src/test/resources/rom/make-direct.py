#!/usr/bin/env python3
"""做「系统文件直接映射」单元测试用的小系统镜像。内容全是这里编出来的，没有厂商的文件。

用法（要 root，才能改文件的主人）：python3 -I make-direct.py 一个空目录
要 mke2fs、e2fsck（e2fsprogs）、mkfs.erofs（带 lz4）。做好的 direct-*.xz 拷到这个目录。
得到 direct-system.img（EROFS，lz4，里面有一个没压缩的 APEX 和一个压缩过的）、direct-vendor.img（ext4）；
两个 APEX 里的小镜像也单独留着（direct-payload-*.img，和内核那边对样例时用）。
"""
import hashlib, io, lzma, os, shutil, subprocess, sys, zipfile

out = os.path.abspath(sys.argv[1])
T = 1700000000


def text(seed, size):
    b, x = bytearray(), seed
    while len(b) < size:
        x = (x * 1103515245 + 12345) & 0x7fffffff
        b += b'%d line %x of the test file\n' % (x % 97, x >> 9)
    return bytes(b[:size])


def tree(name, files):
    here = os.path.join(out, name)
    shutil.rmtree(here, ignore_errors=True)
    for path, data in files.items():
        p = os.path.join(here, path)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, 'wb') as f:
            f.write(data)
    # 主人的编号大于 65535 的，EROFS 只能用 64 字节的 inode；别的都是 32 字节
    for d, ds, fs in os.walk(here):
        ds.sort()
        for n in ds + sorted(fs):
            p = os.path.join(d, n)
            os.chown(p, 70000 if 'big-inode' in p or n in ('libtail.so', 'boot.oat') else 0, 0)
            os.utime(p, (T, T))
    os.utime(here, (T, T))
    return here


def run(*a, ok=(0,)):
    r = subprocess.run(a, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=dict(os.environ, E2FSPROGS_FAKE_TIME=str(T)))
    if r.returncode not in ok:
        sys.exit(' '.join(a) + '\n' + r.stdout.decode())


def erofs(name, files, *a):
    p, here = os.path.join(out, name), tree(name + '.d', files)
    run('mkfs.erofs', '--quiet', '-T%d' % T, '-U', '00000000-0000-0000-0000-000000000001', *a, p, here)
    shutil.rmtree(here)
    return p


def ext4(name, files, size):
    p, here = os.path.join(out, name), tree(name + '.d', files)
    with open(p, 'wb') as f:
        f.truncate(size)
    run('mke2fs', '-q', '-F', '-t', 'ext4', '-b', '4096', '-I', '256', '-O', '^has_journal', '-U', '00000000-0000-0000-0000-000000000003',
        '-E', 'hash_seed=00000000-0000-0000-0000-000000000002', '-d', here, p)
    run('e2fsck', '-fy', p, ok=(0, 1))
    shutil.rmtree(here)
    return p


def apex(payload):
    """zip，payload 没压缩、从 4096 开始"""
    b = io.BytesIO()
    with zipfile.ZipFile(b, 'w') as z:
        i = zipfile.ZipInfo('apex_payload.img', (2024, 1, 1, 0, 0, 0))
        i.extra = b'\x35\xd9' + (4096 - 30 - 16 - 4).to_bytes(2, 'little') + bytes(4096 - 30 - 16 - 4)
        z.writestr(i, payload)
        z.writestr(zipfile.ZipInfo('apex_manifest.pb', (2024, 1, 1, 0, 0, 0)), b'\n\x04test')
    b = b.getvalue()
    assert b[4096:4096 + len(payload)] == payload
    return b


def capex(inner):
    b = io.BytesIO()
    with zipfile.ZipFile(b, 'w') as z:
        i = zipfile.ZipInfo('original_apex', (2024, 1, 1, 0, 0, 0))
        i.compress_type = zipfile.ZIP_DEFLATED
        z.writestr(i, inner)
        z.writestr(zipfile.ZipInfo('apex_manifest.pb', (2024, 1, 1, 0, 0, 0)), b'\n\x04test')
    return b.getvalue()


runtime = open(erofs('direct-payload-runtime.img', {
    'lib64/bionic/libc.so': text(21, 90000), 'bin/linker64': text(22, 40960), 'lib/bionic/libc.so': text(23, 9000), 'etc/note': b'x'}, '-zlz4'), 'rb').read()
art = open(ext4('direct-payload-art.img', {
    'lib64/libart.so': text(31, 200000), 'javalib/core-oj.jar': text(32, 50000), 'etc/note': b'x'}, 1 << 20), 'rb').read()
hole = bytearray(text(41, 50000))
hole[8192:40960] = bytes(32768)
erofs('direct-system.img', {
    'system/lib64/libwhole.so': text(1, 8192),
    'system/lib64/libtail.so': text(2, 70001),
    'system/lib64/libtwin.so': text(2, 70001),
    'system/lib64/libsize.so': text(3, 70001),  # 和上面两个一样大，内容不一样
    'system/lib64/libtiny.so': text(4, 4095),
    'system/lib64/libzero.so': bytes(20000),
    'system/lib/libwhole.so': text(5, 8192),
    'system/framework/framework.jar': (text(6, 40000) * 33)[:1300000],
    'system/framework/arm64/boot.oat': text(7, 300000),
    'system/app/Game/Game.apk': text(8, 60000),
    'system/etc/some.conf': text(9, 9000),
    'system/apex/com.android.runtime.apex': apex(runtime),
    'system/apex/com.google.android.art_compressed.apex': capex(apex(art)),
    'system/apex/com.android.broken.apex': text(10, 9000),
}, '-zlz4')
ext4('direct-vendor.img', {'lib64/hw/gralloc.so': bytes(hole), 'lib64/libv.so': text(42, 4097), 'bin/hw/thing': text(43, 12288), 'build.prop': b'a=b\n'}, 1 << 20)
for n in ('direct-system.img', 'direct-vendor.img'):
    with open(os.path.join(out, n), 'rb') as f, open(os.path.join(out, n + '.xz'), 'wb') as g:
        g.write(lzma.compress(f.read(), preset=9))
