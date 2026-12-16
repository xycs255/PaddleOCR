package com.xycs.vmbench.labapp.proc;

import java.security.GeneralSecurityException;
import javax.crypto.SecretKey;

/** 包装密钥的来源。真机是 Android 密钥库里的 AES-GCM 密钥（{@link AndroidKeyProvider}），测试里换成软件密钥。 */
public interface KeyProvider {
    /** 取包装密钥；不存在就生成。取不到抛 GeneralSecurityException。 */
    SecretKey key() throws GeneralSecurityException;

    /** 删掉包装密钥（清除全部密钥材料时用）。不抛异常。 */
    void delete();
}
