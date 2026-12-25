#!/usr/bin/env python3
"""The key's way in: `ubd_test --serve` takes the frame as linux_main() does, and this gives it good and bad ones.

A bad one: exit code 98, one line, nothing started, no disk opened or changed. A good one: the disk works, the bytes
after the frame are left for the console, and a copy of the process, made like a co-hosted guest process, has the key
nowhere in its memory -- neither the key itself nor any of its round keys.

usage: keyframe.py <tests dir> <ubd_test> <cipher_test> <dir for files>"""
import hashlib, os, random, re, subprocess, sys, threading, time

HERE, TEST, CIPHER, DIR = sys.argv[1:5]
IMG = DIR + '/key.img'
checks = bad = 0


def ok(c, what):
    global checks, bad
    checks += 1
    if not c:
        bad += 1
        print('FAIL', what)


def sha():
    return hashlib.sha256(open(IMG, 'rb').read()).hexdigest()


def good(key):
    r = subprocess.run([CIPHER, '--check', key.hex()], capture_output=True, text=True, check=True)
    return b'VMUBDK1\n' + (96).to_bytes(4, 'little') + bytes(4) + key + bytes.fromhex(r.stdout.strip())


rng = random.Random(5)
KEY = rng.randbytes(64)
F = good(KEY)
ARGS = ['mem=1M', 'ubd5de=' + IMG, 'ubd_key=stdin']


def refused(name, data, args=ARGS, shut=True, stdin=None, env=None, least=0, most=5):
    before, size = sha(), os.stat(IMG).st_blocks
    t = time.monotonic()
    cmd = [TEST, '--serve'] + args
    if stdin == 'closed':
        cmd, stdin = ['/bin/sh', '-c', 'exec "$0" "$@" <&-'] + cmd, subprocess.DEVNULL
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE if stdin is None else stdin, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                         env=dict(os.environ, **(env or {})))
    if p.stdin:
        for part in data if isinstance(data, list) else [data]:
            if isinstance(part, (int, float)):
                time.sleep(part)
                continue
            try:
                p.stdin.write(part)
                p.stdin.flush()
            except BrokenPipeError:
                pass
        if shut:
            try:
                p.stdin.close()
            except BrokenPipeError:
                pass
            p.stdin = None
    code = p.wait(30)
    if p.stdin:
        try:
            p.stdin.close()
        except BrokenPipeError:
            pass
    out, err = p.stdout.read(), p.stderr.read()
    took = time.monotonic() - t
    ok(code == 98, '%s: exit code %d' % (name, code))
    ok(re.fullmatch(rb'ubd: no disk key, not starting: [^\n]+\n', err), '%s: said %r' % (name, err))
    ok(b'guest started' not in out and b'disk 5' not in out, name + ': something was started')
    ok(sha() == before and os.stat(IMG).st_blocks == size, name + ': the image changed')
    ok(least <= took <= most, '%s: took %.1f s' % (name, took))
    ok(not any(KEY[i:i + 8].hex().encode() in (out + err).lower() or KEY[i:i + 8] in out + err for i in range(57)), name + ': key bytes in what it says')
    return err


def with_(at, new):
    return F[:at] + new + F[at + len(new):]


def rounds(key):
    """the round keys of AES-256 (FIPS 197, 5.2)"""
    sys.path.insert(0, HERE)
    import a64
    w = [bytearray(key[i:i + 4]) for i in range(0, 32, 4)]
    rc = 1
    for i in range(8, 60):
        t = bytearray(w[-1])
        if i % 8 == 0:
            t = bytearray(a64.SB[b] for b in t[1:] + t[:1])
            t[0] ^= rc
            rc <<= 1
        elif i % 8 == 4:
            t = bytearray(a64.SB[b] for b in t)
        w.append(bytearray(a ^ b for a, b in zip(w[-8], t)))
    k = [b''.join(bytes(x) for x in w[i:i + 4]) for i in range(0, 60, 4)]
    inv = [a64.b16(a64.imc(a64.num(x))) for x in k[1:14]]
    return k + inv


def search(pid, needles):
    """how many places in all the memory of a process have one of these"""
    n = 0
    with open('/proc/%d/maps' % pid) as maps, open('/proc/%d/mem' % pid, 'rb', 0) as mem:
        for l in maps:
            a, b = (int(x, 16) for x in l.split()[0].split('-'))
            if l.split()[1][0] != 'r' or 'vvar' in l or 'vsyscall' in l:
                continue
            mem.seek(a)
            d = mem.read(b - a)
            n += sum(d.count(x) for x in needles)
    return n


def main():
    with open(IMG, 'wb') as f:
        f.write(rng.randbytes(2 << 20))
    # ---- refused
    refused('nothing, and the pipe closed', b'')
    refused('/dev/null', None, stdin=subprocess.DEVNULL)
    refused('standard input closed', None, stdin='closed')
    for n in (1, 8, 15, 16, 79, 80, 95):
        refused('%d bytes' % n, F[:n])
    refused('wrong magic', with_(0, b'VMUBDK2\n'))
    refused('magic one off', b'\n' + F[:95])
    refused('wrong length', with_(8, b'\x61'))
    refused('length in the other order', with_(8, b'\0\0\0\x60'))
    refused('a flag', with_(12, b'\x01'))
    refused('a high flag', with_(15, b'\x80'))
    for i in range(16, 96, 5):
        refused('byte %d with a bit changed' % i, with_(i, bytes([F[i] ^ 1 << i % 8])))
    refused('all zero', bytes(96))
    refused('wiped key with its own check value', good(bytes(64)))
    refused('both halves the same', good(KEY[:32] * 2))
    refused('halves swapped', with_(16, KEY[32:] + KEY[:32]))
    refused('something else first', b'\n' * 200)
    e = refused("'e' without ubd_key", F, args=ARGS[:2])
    ok(b'no ubd_key=stdin' in e, 'which is wrong')
    # one key for two disks: refused, whether or not a key comes
    for a in (ARGS + ['ubd6e=' + IMG], ARGS + ['ubd5e=' + IMG], [ARGS[1], 'ubdge=' + IMG]):
        e = refused('two encrypted disks, %d arguments' % len(a), F, args=a)
        ok(b'more than one encrypted disk' in e, 'which is wrong: %r' % e)
    for a in ('ubd5de=', 'ubd5e=', 'ubd12rde=', 'ubdfe=', 'ubd0sme='):
        refused('%s without ubd_key' % a, F, args=[a + IMG])
    refused('ubd_key=something', F, args=ARGS[:2] + ['ubd_key=/etc/passwd'])
    refused('ubd_key= and nothing', F, args=ARGS[:2] + ['ubd_key='])
    refused('a CPU without AES', F, env={'NO_AES': '1'})
    refused('a bad frame though no disk needs it', F[:50], args=['ubd5d=' + IMG, 'ubd_key=stdin'])
    # ---- 10 s, all at once: they only wait
    slow = [('silence', [b''], ), ('silence after 95 bytes', [F[:95]]), ('a byte now and then', [x for i in range(13) for x in (F[i:i + 1], 1.0)])]
    ts = [threading.Thread(target=refused, args=(n, d), kwargs=dict(shut=False, least=9.9, most=14)) for n, d in slow]
    for t in ts:
        t.start()
    for t in ts:
        t.join()

    # ---- taken: in pieces, and with something for the console right behind it
    for pieces in ([F + b'ls\n'], [F[:3], 0.2, F[3:90], 0.2, F[90:] + b'ls\n'], [2.0, F + b'ls\n']):
        p = subprocess.Popen([TEST, '--serve'] + ARGS, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=False)
        for x in pieces:
            if isinstance(x, float):
                time.sleep(x)
            else:
                p.stdin.write(x)
                p.stdin.flush()
        out = b''
        while b'copy ' not in out:
            l = p.stdout.readline()
            if not l:
                break
            out += l
        ok(b'guest started\n' in out and b'disk 5 works\n' in out and b'I/O error' not in out, 'a good frame: %r' % out)
        ok(b'for the console: ls\n\n' in out, 'what follows the frame is for the console: %r' % out)
        ok(b'guest sees ubd5de=' in out and b'guest sees ubd_key' not in out, "the guest's command line")
        copy = int(re.search(rb'copy (\d+)', out)[1])
        rk = rounds(KEY[:32]) + rounds(KEY[32:])
        ok(rk[0] == KEY[:16] and len(set(rk)) == 56, 'the round keys')
        ok(search(p.pid, rk) >= 30, 'the search finds the key where it has to be')
        ok(search(p.pid, [F[:96]]) == 0 and search(p.pid, [F[80:96]]) == 0, 'the frame is wiped')
        ok(search(copy, rk) == 0, 'a copy of the process has key material in %d places' % search(copy, rk))
        # and in the process itself only in mappings that neither a copy ("dc") nor a core dump ("dd") gets
        n = 0
        with open('/proc/%d/smaps' % p.pid) as f:
            maps = re.findall(r'^([0-9a-f]+)-([0-9a-f]+) (r\S+)[^\n]*\n(?:[A-Z][^\n]*\n)*?VmFlags: ([^\n]*)', f.read(), re.M)
        ok(len(maps) > 10, 'smaps')
        for lo, hi, _, flags in maps:
            if 'io' in flags.split() or 'pf' in flags.split():
                continue
            with open('/proc/%d/mem' % p.pid, 'rb', 0) as mem:
                mem.seek(int(lo, 16))
                d = mem.read(int(hi, 16) - int(lo, 16))
            if any(x in d for x in rk):
                n += 1
                ok({'dc', 'dd'} <= set(flags.split()), 'key material in a mapping with the flags ' + flags)
        ok(n >= 1, 'the private memory')
        ok(os.popen('grep "core file" /proc/%d/limits' % p.pid).read().split()[4:6] == ['0', '0'], 'core dumps')
        for f in ('cmdline', 'environ'):
            d = open('/proc/%d/%s' % (p.pid, f), 'rb').read()
            ok(KEY[:8] not in d and KEY[:8].hex().encode() not in d, 'the key is in ' + f)
        p.stdin.close()
        ok(p.wait(10) == 0, 'the end')
        try:
            os.kill(copy, 9)
        except ProcessLookupError:
            pass
    d = open(IMG, 'rb').read()
    ok(len(d) == 2 << 20, 'the size of the image')
    print('key frames: %d checks, %d wrong' % (checks, bad))
    os.unlink(IMG)
    return 1 if bad else 0


sys.exit(main())
