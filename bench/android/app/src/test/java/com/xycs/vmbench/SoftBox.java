package com.xycs.vmbench;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/** 单测里的手机 Keystore：软件的。换一个 key = 换了手机、密钥库清掉了；down = 一时没有回应 */
final class SoftBox implements TeeKeys.Box {
  byte[] key = TeeKeys.random(32);
  int down, opened;
  boolean works = true;

  static SoftBox use() {
    SoftBox b = new SoftBox();
    TeeKeys.box = b;
    return b;
  }

  @Override public byte[] seal(byte[] plain) throws GeneralSecurityException {
    byte[] in = Arrays.copyOf(TeeKeys.random(12), 12 + plain.length);
    System.arraycopy(plain, 0, in, 12, plain.length);
    return TeeKeys.gcm(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), in, new byte[] {1});
  }

  @Override public byte[] open(byte[] sealed) throws GeneralSecurityException, IOException {
    opened++;
    if (down > 0) {
      down--;
      throw new GeneralSecurityException("busy");
    }
    try {
      return TeeKeys.gcm(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), sealed, new byte[] {1});
    } catch (AEADBadTagException e) {
      throw new TeeKeys.Lost(e);
    }
  }

  @Override public boolean works() {
    return works;
  }
}
