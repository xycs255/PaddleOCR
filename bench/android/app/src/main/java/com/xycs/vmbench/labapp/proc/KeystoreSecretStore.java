package com.xycs.vmbench.labapp.proc;

import android.security.keystore.KeyPermanentlyInvalidatedException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.util.Arrays;
import javax.crypto.AEADBadTagException;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 令牌 + K 一起加密成一个文件：{@code "VLS1" || iv(12) || 密文+标签}，AAD 固定。包装密钥由 {@link KeyProvider} 给
 * （真机是 Android 密钥库里的 AES-256-GCM，不要求用户认证）。写入先写临时文件再改名；
 * 确定的永久失败（文件被改 / 损坏 / 包装密钥换了：标签校验失败、格式非法、密钥已失效）当作「不存在」并删掉文件，同时记一次
 * {@link #takeLost()}；密钥库的瞬时故障（取不到密钥、ProviderException 之类）保留文件、本次当作「读不到」（{@code unavailable}），
 * 此时一切写操作都以 keystore_unavailable 失败，免得拿一份空内容覆盖掉还好好的令牌和 K。
 * 加密时不传 IV（密钥库的包装密钥要求随机 IV 由它自己生成，调用方给 IV 会被拒），加密后用 {@code getIV()} 取出写进文件。
 *
 * 明文布局：{@code [tokenLen:2][token][keyLen:2][key]}（长度大端；都可以是 0）。
 */
public final class KeystoreSecretStore implements SecretStore {
    static final byte[] MAGIC = {'V', 'L', 'S', '1'};
    static final byte[] AAD = "vmbench-lab-secrets-v1".getBytes(StandardCharsets.US_ASCII);
    private static final int IV_LEN = 12, TAG_BITS = 128, MAX_FILE = 4096;

    private final File file;
    private final KeyProvider kp;
    private final SecureRandom rnd = new SecureRandom();
    private boolean lost;

    public KeystoreSecretStore(File dir, KeyProvider kp) {
        this.file = new File(dir, "secrets.bin");
        this.kp = kp;
    }

    File file() {
        return file;
    }

    // ---------------------------------------------------------------- 内容

    private static final class Plain {
        String token;
        byte[] key;
        /** 密钥库暂时不可用（文件还在、没动）：不能在这个基础上写。 */
        boolean unavailable;

        void wipe() {
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    private Plain load() {
        if (!file.isFile()) return new Plain();
        byte[] raw = null, pt = null;
        boolean permanent = true;
        try {
            long len = file.length();
            if (len < MAGIC.length + IV_LEN + 16 || len > MAX_FILE) throw new GeneralSecurityException("size");
            raw = new byte[(int) len];
            FileInputStream in = new FileInputStream(file);
            try {
                int off = 0;
                while (off < raw.length) {
                    int n = in.read(raw, off, raw.length - off);
                    if (n < 0) throw new IOException("short");
                    off += n;
                }
            } finally {
                in.close();
            }
            for (int i = 0; i < MAGIC.length; i++) if (raw[i] != MAGIC[i]) throw new GeneralSecurityException("magic");
            permanent = false;   // 往下的失败要看是哪一种
            SecretKey wk = kp.key();
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, wk, new GCMParameterSpec(TAG_BITS, raw, MAGIC.length, IV_LEN));
            c.updateAAD(AAD);
            pt = c.doFinal(raw, MAGIC.length + IV_LEN, raw.length - MAGIC.length - IV_LEN);
            permanent = true;    // 解出来之后再解析失败 = 内容非法
            return parse(pt);
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            // 永久：文件本身不对（上面的 size/magic/解析）、标签校验失败、密钥已失效。其余（取不到密钥、密钥库瞬时错误、读文件的 IO 错误）保留文件。
            if (permanent || isPermanentFailure(e)) {
                lost = true;
                file.delete();
                return new Plain();
            }
            Plain p = new Plain();
            p.unavailable = true;
            return p;
        } finally {
            if (pt != null) Arrays.fill(pt, (byte) 0);
        }
    }

    /** 密钥库侧确定的永久失败：标签校验失败（密钥换了 / 文件被改）、密钥已失效 / 不可恢复。 */
    private static boolean isPermanentFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof AEADBadTagException || t instanceof BadPaddingException || t instanceof IllegalBlockSizeException
                    || t instanceof UnrecoverableKeyException || t instanceof KeyPermanentlyInvalidatedException) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    private static void requireAvailable(Plain p) throws IOException {
        if (p.unavailable) throw new IOException("keystore_unavailable");
    }

    private static Plain parse(byte[] pt) throws GeneralSecurityException {
        Plain p = new Plain();
        int o = 0;
        if (pt.length < 4) throw new GeneralSecurityException("short");
        int tl = ((pt[o] & 255) << 8) | (pt[o + 1] & 255);
        o += 2;
        if (o + tl + 2 > pt.length) throw new GeneralSecurityException("tl");
        if (tl > 0) p.token = new String(pt, o, tl, StandardCharsets.US_ASCII);
        o += tl;
        int kl = ((pt[o] & 255) << 8) | (pt[o + 1] & 255);
        o += 2;
        if (o + kl != pt.length) throw new GeneralSecurityException("kl");
        if (kl > 0) p.key = Arrays.copyOfRange(pt, o, o + kl);
        return p;
    }

    private void store(Plain p) throws IOException {
        if (p.token == null && p.key == null) {
            if (file.exists() && !file.delete()) throw new IOException("delete");
            return;
        }
        byte[] tb = p.token == null ? new byte[0] : p.token.getBytes(StandardCharsets.US_ASCII);
        byte[] kb = p.key == null ? new byte[0] : p.key;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bo.write(tb.length >> 8);
        bo.write(tb.length);
        bo.write(tb, 0, tb.length);
        bo.write(kb.length >> 8);
        bo.write(kb.length);
        bo.write(kb, 0, kb.length);
        byte[] pt = bo.toByteArray();
        byte[] iv;
        byte[] ct;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, kp.key());   // 不传 IV：密钥库要求随机 IV 由它生成
            iv = c.getIV();
            if (iv == null || iv.length != IV_LEN) throw new GeneralSecurityException("iv");
            c.updateAAD(AAD);
            ct = c.doFinal(pt);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("encrypt_failed");
        } finally {
            Arrays.fill(pt, (byte) 0);
            Arrays.fill(tb, (byte) 0);
        }
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir");
        File tmp = new File(file.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(MAGIC);
            out.write(iv);
            out.write(ct);
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
        tmp.setReadable(false, false);
        tmp.setReadable(true, true);
        tmp.setWritable(false, false);
        tmp.setWritable(true, true);
        if (!tmp.renameTo(file)) {
            tmp.delete();
            throw new IOException("rename");
        }
    }

    // ---------------------------------------------------------------- SecretStore

    @Override
    public synchronized boolean hasToken() {
        Plain p = load();
        boolean r = p.token != null;
        p.wipe();
        return r;
    }

    @Override
    public synchronized boolean hasKey() {
        Plain p = load();
        boolean r = p.key != null;
        p.wipe();
        return r;
    }

    @Override
    public synchronized void putToken(String token) throws IOException {
        MemSecretStore.checkToken(token);
        Plain p = load();
        try {
            requireAvailable(p);
            p.token = token;
            store(p);
        } finally {
            p.wipe();
        }
    }

    @Override
    public synchronized String token() {
        Plain p = load();
        try {
            return p.token;
        } finally {
            p.wipe();
        }
    }

    @Override
    public synchronized String tokenLast4() {
        String t = token();
        return t == null ? "" : t.substring(t.length() - 4);
    }

    @Override
    public synchronized void clearToken() throws IOException {
        Plain p = load();
        try {
            requireAvailable(p);
            p.token = null;
            store(p);
        } finally {
            p.wipe();
        }
    }

    @Override
    public synchronized byte[] newKey() throws IOException {
        Plain p = load();
        byte[] k = new byte[32];
        rnd.nextBytes(k);
        try {
            requireAvailable(p);
            p.wipe();
            p.key = k.clone();
            store(p);
        } catch (IOException | RuntimeException e) {
            Arrays.fill(k, (byte) 0);
            throw e;
        } finally {
            p.wipe();
        }
        return k;
    }

    @Override
    public synchronized byte[] key() {
        Plain p = load();
        return p.key;
    }

    @Override
    public synchronized void clearKey() throws IOException {
        Plain p = load();
        try {
            requireAvailable(p);
            p.wipe();
            p.key = null;
            store(p);
        } finally {
            p.wipe();
        }
    }

    @Override
    public synchronized void wipe() {
        file.delete();
        new File(file.getPath() + ".tmp").delete();
        kp.delete();
    }

    @Override
    public synchronized boolean takeLost() {
        boolean r = lost;
        lost = false;
        return r;
    }
}
