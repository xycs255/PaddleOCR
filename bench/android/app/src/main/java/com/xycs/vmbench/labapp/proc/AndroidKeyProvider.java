package com.xycs.vmbench.labapp.proc;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.UnrecoverableEntryException;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

/**
 * Android 密钥库里的 AES-256-GCM 包装密钥（别名 vmbench.lab.v1）。不要求用户认证、不可导出。
 * SDK 28+ 先试 StrongBox，没有就退回普通的可信执行环境。真机行为（尤其是 root 之后、Android 17）没有在云端验证过，
 * 开启前页面上的「自检」按钮做一次加密到解密的往返来确认。
 */
public final class AndroidKeyProvider implements KeyProvider {
    static final String ALIAS = "vmbench.lab.v1";
    private static final String PROVIDER = "AndroidKeyStore";

    @Override
    public synchronized SecretKey key() throws GeneralSecurityException {
        try {
            KeyStore ks = KeyStore.getInstance(PROVIDER);
            ks.load(null);
            if (ks.containsAlias(ALIAS)) {
                KeyStore.Entry e = null;
                try {
                    e = ks.getEntry(ALIAS, null);
                } catch (UnrecoverableEntryException u) {
                    // 别名在、密钥取不回来（系统升级 / 密钥失效）：旧文件本来就解不开，换一把新的；瞬时错误不会走这里
                }
                if (e instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) e).getSecretKey();
                ks.deleteEntry(ALIAS);
            }
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException("keystore_load");
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                return generate(true);
            } catch (GeneralSecurityException | RuntimeException e) {
                // 没有 StrongBox（或这台机器不支持）：退回普通密钥库
            }
        }
        return generate(false);
    }

    private static SecretKey generate(boolean strongBox) throws GeneralSecurityException {
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER);
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true);
        if (strongBox && Build.VERSION.SDK_INT >= 28) b.setIsStrongBoxBacked(true);
        g.init(b.build());
        return g.generateKey();
    }

    @Override
    public synchronized void delete() {
        try {
            KeyStore ks = KeyStore.getInstance(PROVIDER);
            ks.load(null);
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS);
        } catch (Exception e) {
            // 删不掉就算了：别名里的密钥没有文件就解不出任何东西
        }
    }
}
