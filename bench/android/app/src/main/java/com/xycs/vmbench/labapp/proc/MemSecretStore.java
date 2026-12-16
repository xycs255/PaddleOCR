package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.GithubApi;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Arrays;

/** 只在内存里的 {@link SecretStore}：测试与降级用，进程一死就没了。 */
public final class MemSecretStore implements SecretStore {
    private String token;
    private byte[] key;

    @Override
    public synchronized boolean hasToken() {
        return token != null;
    }

    @Override
    public synchronized boolean hasKey() {
        return key != null;
    }

    @Override
    public synchronized void putToken(String t) throws IOException {
        checkToken(t);
        token = t;
    }

    static void checkToken(String t) {
        try {
            new GithubApi(t);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("bad_token");
        }
    }

    @Override
    public synchronized String token() {
        return token;
    }

    @Override
    public synchronized String tokenLast4() {
        return token == null ? "" : token.substring(token.length() - 4);
    }

    @Override
    public synchronized void clearToken() {
        token = null;
    }

    @Override
    public synchronized byte[] newKey() {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        if (key != null) Arrays.fill(key, (byte) 0);
        key = k;
        return k.clone();
    }

    @Override
    public synchronized byte[] key() {
        return key == null ? null : key.clone();
    }

    @Override
    public synchronized void clearKey() {
        if (key != null) Arrays.fill(key, (byte) 0);
        key = null;
    }

    @Override
    public synchronized void wipe() {
        clearToken();
        clearKey();
    }

    @Override
    public boolean takeLost() {
        return false;
    }
}
