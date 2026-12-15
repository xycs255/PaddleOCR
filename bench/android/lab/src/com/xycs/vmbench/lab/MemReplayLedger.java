package com.xycs.vmbench.lab;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/** 内存版登记库：测试和 lab.selftest 的内置夹具用（不碰磁盘）。 */
public final class MemReplayLedger implements ReplayLedger {
    private final Set<String> ids = new HashSet<String>();
    private final Set<String> nonces = new HashSet<String>();

    @Override
    public synchronized Admit admit(String id, String nonce, long expires, long nowSec) throws IOException {
        if (ids.contains(id)) return Admit.DUP_ID;
        boolean dupNonce = !"-".equals(nonce) && nonces.contains(nonce);
        ids.add(id);
        if (dupNonce) return Admit.DUP_NONCE;
        if (!"-".equals(nonce)) nonces.add(nonce);
        return Admit.NEW;
    }

    @Override
    public synchronized boolean knowsId(String id) {
        return ids.contains(id);
    }

    @Override
    public synchronized int size() {
        return ids.size();
    }
}
