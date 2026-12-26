#!/usr/bin/env python3
"""order_test.py <kernel tree>: the barriers of cohost_shoot_skip, on a machine as weakly ordered as arm64.

What the code does to shared memory is read from the source (ops()), and every order that arm64 may run it in is tried:
one memory that all CPUs see alike (arm64 is multi-copy atomic), and in each thread any two accesses may change places
unless they are to the same place, or a dmb is between them, or the first is a load-acquire or the second a
store-release, or the second is a store behind a branch on the first. That is weaker than arm64 in one thing (an
acquire may come before an earlier release, as with ldapr), so what holds here holds there. Then each barrier is taken
out, and the bad end must be found.
"""
import re, sys
K = sys.argv[1] + '/arch/um/'
rd = lambda p: open(K + p).read()
def body(s, first):
    i = s.index(first); return s[s.index('{', i):s.index('\n}\n', i)]
note = body(rd('include/asm/mmu_context.h'), 'static inline void um_note_cur_mm(')
nowhere = body(rd('kernel/tlb.c'), 'static bool mm_runs_nowhere(')
look = body(rd('kernel/cohost.c'), 'void cohost_exec_user_exit(')
mark = body(rd('include/asm/sync_ranges.h'), 'static inline int um_sync_ranges_add(')

# ('W', where, what, release) ('R', where, wanted, acquire) ('F',): an R that finds something else than what is wanted
# is the harmless way: nothing bad comes of it
def ops(text, mm=None, want=None):
    o = []
    for l in re.sub(r'/\*.*?\*/', '', text, flags=re.S).split('\n'):
        if 'smp_mb()' in l: o.append(('F',))
        elif re.search(r'smp_store_release\(&um_cur_mm', l): o.append(('W', 'cur', mm, 1))
        elif re.search(r'WRITE_ONCE\(um_cur_mm', l): o.append(('W', 'cur', mm, 0))
        elif re.search(r'smp_load_acquire\(&um_cur_mm', l): o.append(('R', 'cur', want, 1))
        elif re.search(r'READ_ONCE\(um_cur_mm', l): o.append(('R', 'cur', want, 0))
        elif re.search(r'smp_load_acquire\(&mm->context\.sync_ranges\.nr', l): o.append(('R', 'nr', 0, 1))
        elif re.search(r'READ_ONCE\(mm->context\.sync_ranges\.nr', l): o.append(('R', 'nr', 0, 0))
        elif re.search(r'WRITE_ONCE\(s->nr', l): o.append(('W', 'nr', 1, 0))
    return o
def before(a, b, between):          # must a come before b?
    if a[0] == 'F' or b[0] == 'F' or any(x[0] == 'F' for x in between): return True
    return a[1] == b[1] or (a[0] == 'R' and a[3]) or (b[0] == 'W' and b[3]) or (a[0] == 'R' and b[0] == 'W')
def bad(threads, mem, end=lambda m: True):  # can every R find what is wanted?
    pre = [[{i for i in range(j) if before(t[i], t[j], t[i + 1:j])} for j in range(len(t))] for t in threads]
    seen, todo = set(), [(tuple(frozenset() for _ in threads), tuple(sorted(mem.items())))]
    while todo:
        st = todo.pop()
        if st in seen: continue
        seen.add(st)
        done, m = st[0], dict(st[1])
        if all(len(d) == len(t) for d, t in zip(done, threads)):
            if end(m): return True
            continue
        for n, t in enumerate(threads):
            for j, op in enumerate(t):
                if j in done[n] or not pre[n][j] <= done[n]: continue
                m2 = dict(m)
                if op[0] == 'R' and m[op[1]] != op[2]: continue
                if op[0] == 'W': m2[op[1]] = op[2]
                d2 = list(done); d2[n] = done[n] | {j}
                todo.append((tuple(d2), tuple(sorted(m2.items()))))
    return False

A, B = 'A', 'B'         # the mm that is flushed, another one
def scenarios(note, nowhere, look):
    shoot = lambda sees: ops(mark) + ops(nowhere, want=sees)
    hand = [('W', 'wake', 1, 1)], [('R', 'wake', 1, 1)]     # os_cohost_switch(), park_wait()
    new = {'cur': B, 'nr': 0, 'wake': 0, 'page': 0}
    old = {'cur': A, 'nr': 0, 'wake': 0, 'page': 0}
    return [
        ('no signal, and the thread that comes sees no range (another host thread)',
         bad([ops(note, mm=A) + hand[0], hand[1] + ops(look), shoot(B)], new)),
        ('no signal, and the thread that comes sees no range (the same host thread)',
         bad([ops(note, mm=A) + ops(look), shoot(B)], new)),
        ('no signal, and the guest that left reads the page of the next owner',
         bad([[('R', 'page', 1, 0)] + ops(note, mm=B), shoot(B) + [('W', 'page', 1, 0)]], old)),
        ('no signal, and the guest that left writes into the page of the next owner',
         bad([[('W', 'page', 7, 0)] + ops(note, mm=B), shoot(B) + [('W', 'page', 1, 0)]], old, lambda m: m['page'] == 7)),
    ]
assert ops(note, mm=A) and len(ops(nowhere, want=B)) == 2 and ops(look) and ops(mark), 'the code does not look as expected'
fail = 0
for what, b in scenarios(note, nowhere, look):
    print(('FAIL: ' if b else 'ok: never: ') + what); fail |= b
def cut(s, a, b=''):
    assert s.count(a) == 1, a
    return s.replace(a, b)
for name, v in (('um_note_cur_mm() without smp_mb()', (cut(note, 'smp_mb();'), nowhere, look)),
                ('um_note_cur_mm() without the release', (note.replace('smp_store_release(&um_cur_mm[cpu].mm,', 'WRITE_ONCE(um_cur_mm[cpu].mm,'), nowhere, look)),
                ('mm_runs_nowhere() without smp_mb()', (note, cut(nowhere, 'smp_mb();'), look))):
    hit = [w for w, b in scenarios(*v) if b]
    print(f'found: {name}: {hit[0]}' if hit else f'BAD: {name}: not found'); fail |= not hit
sys.exit(fail)
