package com.xycs.vmbench;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.UnrecoverableKeyException;
import java.security.spec.ECGenParameterSpec;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一台虚拟手机自己的根密钥（android/docs/tee.md）：虚拟机里的安全密钥服务用它包住所有密钥，锁屏密码的核对也用它。虚拟机那一半在 vinit/tee.h。
 *
 * <p>{@link #FILE} 在虚拟机的目录里，和 userdata.img 同生共死：快照、复制、备份一起带，恢复出厂一起清。里面的根密钥用手机的 Keystore 包着，
 * 拷到别的手机上打不开；备份里另用密码包一份。这把密钥一换，/data 里存着的密钥和锁屏密码就全作废，所以已有的虚拟机不补、不换，
 * 只在 /data 还是空白时生成；没有这个文件的虚拟机和以前一样。
 *
 * <p>认证证书是这台自己签的软件证书，名字就叫软件认证：不冒充谁，也通不过要硬件认证的检查。
 */
final class TeeKeys {
  static final String FILE = "keys.bin";
  /** 刚生成、还没到过桌面；这台不用它（清数据以前都不用）；上次开机看出它起不来；用户点了清除锁屏。前两个之外，里面写的编号和 keys.bin 对得上才算 */
  static final String FRESH = "keys.new", OFF = "keys.off", BAD = "keys.bad", RESCUE = "keys.rescue";
  private static final String[] ALL = {FILE, FRESH, OFF, BAD, RESCUE};

  static final String TAG = "安全密钥：";
  static final int PASS_MIN = 6;
  /** 引擎说给人听的，界面上有英文（SayTable） */
  static final String LOST = "这台的密钥打不开了，手机的密钥库换过", BUSY = "手机的密钥库没有回应，稍后再开", BASE = "这个系统读不了这台的密钥，请换回原来的系统", FAILED = "虚拟机没收到密钥，请再开一次", ODD = "安全密钥没有装好，请分享日志";

  private static final byte[] BOX = ascii("vm keys.bin 1"), PACK = ascii("vm backup keys 1");
  private static final int ROUNDS = 600_000, ROUNDS_MAX = 5_000_000;
  private static final SecureRandom RND = new SecureRandom();

  /** 再试也没用了：包它的那把密钥没了，或者文件坏了 */
  static final class Lost extends IOException {
    Lost(Throwable why) {
      super(LOST, why);
    }
  }

  /** 用手机的 Keystore 包起来 / 打开。单测里没有 AndroidKeyStore，换成软件的 */
  interface Box {
    byte[] seal(byte[] plain) throws GeneralSecurityException, IOException;

    /** 打不开：{@link Lost} = 再试也没用 */
    byte[] open(byte[] sealed) throws GeneralSecurityException, IOException;

    /** 现在新建一把存取得了：那打不开的就是那一把真坏了，不是 Keystore 一时没有回应 */
    boolean works();
  }

  static volatile Box box = new PhoneBox();

  private TeeKeys() {}

  // ---- 手机的 Keystore ----

  /**
   * 每包一份用一把新的 AES-256-GCM，不可导出，不要求解锁手机。包好的前 4 字节是它的名字：一把坏了只连累那一台，
   * 复制出来的、快照里的认的是同一把，所以从来不删。打开时找不到就是丢了，不另建
   */
  private static final class PhoneBox implements Box {
    private static final String NAME = "vmkeys1-", STORE = "AndroidKeyStore";

    @Override
    public byte[] seal(byte[] plain) throws GeneralSecurityException, IOException {
      byte[] id = random(4);
      KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
      g.init(new KeyGenParameterSpec.Builder(NAME + hex(id), KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
          .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.ENCRYPT_MODE, g.generateKey());
      c.updateAAD(BOX);
      return join(id, c.getIV(), c.doFinal(plain));
    }

    @Override
    public byte[] open(byte[] in) throws GeneralSecurityException, IOException {
      if (in.length < 4) throw new Lost(null);
      KeyStore s = KeyStore.getInstance(STORE);
      s.load(null);
      try {
        java.security.Key k = s.getKey(NAME + hex(Arrays.copyOf(in, 4)), null);
        if (k == null) throw new Lost(null);
        return gcm(Cipher.DECRYPT_MODE, k, Arrays.copyOfRange(in, 4, in.length), BOX);
      } catch (AEADBadTagException | KeyPermanentlyInvalidatedException | UnrecoverableKeyException e) {
        throw new Lost(e);
      }
    }

    @Override
    public boolean works() {
      try {
        byte[] x = random(32), in = seal(x);
        boolean ok = Arrays.equals(x, open(in));
        KeyStore s = KeyStore.getInstance(STORE);
        s.load(null);
        s.deleteEntry(NAME + hex(Arrays.copyOf(in, 4)));
        return ok;
      } catch (GeneralSecurityException | IOException | RuntimeException e) {
        return false;
      }
    }
  }

  /** 前 12 字节是 iv。解开返回明文；加密返回 iv + 密文 */
  static byte[] gcm(int mode, java.security.Key k, byte[] in, byte[] aad) throws GeneralSecurityException {
    if (in.length < 12) throw new AEADBadTagException();
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(mode, k, new GCMParameterSpec(128, in, 0, 12));
    c.updateAAD(aad);
    byte[] out = c.doFinal(in, 12, in.length - 12);
    return mode == Cipher.ENCRYPT_MODE ? join(Arrays.copyOf(in, 12), out) : out;
  }

  // ---- 文件 ----

  /** 一把根密钥和它那份证书（已经用根密钥推出来的密钥包好，虚拟机里才打开） */
  static final class Keys {
    final byte[] root, att;

    Keys(byte[] root, byte[] att) {
      this.root = root;
      this.att = att;
    }

    /** 哪一把：根密钥的 SHA-256 的前 4 字节，也用来核对控制台上有没有传岔 */
    String id() {
      return hex(Arrays.copyOf(sha256(root), 4));
    }
  }

  static boolean has(File dir) {
    return new File(dir, FILE).exists();
  }

  /** 不打开就知道是哪一把；没有、坏了是空的 */
  static String id(File dir) {
    try {
      return has(dir) ? SnapshotStore.read(new File(dir, FILE)).optString("id") : "";
    } catch (IOException e) {
      return "";
    }
  }

  static Keys make() throws IOException {
    byte[] root = random(32);
    try {
      return new Keys(root, sealAtt(root, Certs.bundle()));
    } catch (GeneralSecurityException e) {
      throw new IOException("生成不了密钥：" + e, e);
    }
  }

  static void save(File dir, Keys k) throws IOException {
    try {
      JSONObject o = new JSONObject().put("v", 1).put("id", k.id()).put("box", b64(box.seal(k.root))).put("att", b64(k.att));
      if (!Arrays.equals(box.open(unb64(o, "box")), k.root)) throw new IOException("手机的密钥库存进去的和读出来的不一样");
      SparseFiles.writeAtomic(new File(dir, FILE), SnapshotStore.bytes(o));
    } catch (GeneralSecurityException | JSONException | RuntimeException e) {
      throw new IOException("手机的密钥库用不了：" + e, e);
    }
  }

  /** 打开。Keystore 偶尔会一时没有回应：多试几次 */
  static Keys load(File dir) throws IOException {
    JSONObject o;
    byte[] sealed, att;
    try {
      o = SnapshotStore.read(new File(dir, FILE));
      sealed = unb64(o, "box");
      att = unb64(o, "att");
    } catch (IOException e) {
      throw String.valueOf(e.getMessage()).endsWith(" 坏了") ? new Lost(e) : e;
    } catch (IllegalArgumentException e) {
      throw new Lost(e);
    }
    for (int i = 0; ; i++) {
      try {
        Keys k = new Keys(box.open(sealed), att);
        if (k.root.length != 32 || !k.id().equals(o.optString("id"))) throw new Lost(null);
        return k;
      } catch (Lost e) {
        throw e;
      } catch (GeneralSecurityException | RuntimeException | IOException e) {
        if (i == 3) throw box.works() ? new Lost(e) : new IOException(BUSY, e);
        android.os.SystemClock.sleep(200L << i);
      }
    }
  }

  /** 密钥在，可是再也打不开了。要问 Keystore，别在界面线程里调 */
  static boolean lost(File dir) {
    if (!has(dir) || marked(dir, RESCUE)) return false;
    try {
      Arrays.fill(load(dir).root, (byte) 0);
      return false;
    } catch (IOException e) {
      return e instanceof Lost;
    }
  }

  /** 复制一台：和 /data 一起拷过去；那边没有就不做。「刚生成」不带：新的一台里已经有用户的东西了 */
  static void copy(File from, File to) throws IOException {
    for (String f : new String[] {FILE, RESCUE})
      if (new File(from, f).exists()) SparseFiles.writeAtomic(new File(to, f), Files.readAllBytes(new File(from, f).toPath()));
  }

  /** /data 已经删掉了：密钥也不要了，新的 /data 用新的 */
  static void forget(File dir) throws IOException {
    for (String f : ALL) if (new File(dir, f).exists() && !new File(dir, f).delete()) throw new IOException("删不掉 " + f);
  }

  /** 恢复了快照：/data 和密钥都换成了那一份的（{@link SnapshotStore}），原来那份记着的事不算了 */
  static void dataChanged(File dir) {
    for (String f : new String[] {FRESH, OFF, BAD}) new File(dir, f).delete();
  }

  static boolean rescuing(File dir) {
    return marked(dir, RESCUE);
  }

  private static boolean marked(File dir, String f) {
    File m = new File(dir, f);
    try {
      String id = id(dir);
      return m.exists() && !id.isEmpty() && id.equals(new String(Files.readAllBytes(m.toPath()), StandardCharsets.US_ASCII).trim());
    } catch (IOException e) {
      return false;
    }
  }

  private static void mark(File dir, String f) throws IOException {
    SparseFiles.writeAtomic(new File(dir, f), ascii(id(dir)));
  }

  /** /data 还是空白的：没写过东西，也没有文件系统。读不出来算不是 */
  static boolean blank(File userdata) {
    if (!userdata.exists() || VmStore.usedBytes(userdata) > 1 << 20) return false;
    byte[] b = new byte[1 << 16];
    try (RandomAccessFile r = new RandomAccessFile(userdata, "r")) {
      r.readFully(b);
    } catch (IOException e) {
      return false;
    }
    for (byte x : b) if (x != 0) return false;
    return true;
  }

  /** 这份 /data 还没到过桌面，里面没有用户的东西 */
  static boolean fresh(VmConfig c) {
    return has(c.dir) && (marked(c.dir, FRESH) || blank(c.userdata()));
  }

  /** 到桌面了：从此以后这把密钥说什么也不能丢 */
  static void reached(File dir) {
    new File(dir, FRESH).delete();
    new File(dir, BAD).delete();
  }

  /** 它在这个系统上起不来：新的一台下次开机从空白的 /data 重新来、不再用它。到过桌面的不动。返回下次会不会这么做 */
  static boolean bad(VmConfig c) {
    if (!fresh(c)) return false;
    try {
      mark(c.dir, BAD);
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  /** 还没格式化过的：马上就不用它 */
  static boolean skip(VmConfig c) throws IOException {
    if (!has(c.dir) || !blank(c.userdata())) return false;
    SparseFiles.writeAtomic(new File(c.dir, OFF), new byte[] {'1'});
    for (String f : ALL) if (!f.equals(OFF)) new File(c.dir, f).delete();
    return true;
  }

  // ---- 开机 ----

  /** 开机以前、/data 的文件建好以前：上次看出来它起不来的那台，这次换成不用它。返回 true = 换了，/data 删掉了 */
  static boolean drop(VmConfig c) throws IOException {
    File b = new File(c.dir, BAD);
    if (!b.exists()) return false;
    if (!marked(c.dir, BAD) || !fresh(c)) {
      b.delete();
      return false;
    }
    if (c.userdata().exists() && !c.userdata().delete()) throw new IOException("删不掉 /data");
    SparseFiles.writeAtomic(new File(c.dir, OFF), new byte[] {'1'});
    for (String f : ALL) if (!f.equals(OFF)) new File(c.dir, f).delete();
    return true;
  }

  /**
   * 这次开机要带的；这台不用它是 null。已经有密钥的每次都带，不管哪种运行模式：/data 里的东西离不开它。
   * make = 还没有的可以新建（只在空白的 /data 上）；新建不成不耽误开机，和没有一样
   */
  static Boot boot(VmConfig c, boolean make, java.util.function.Consumer<String> note) throws IOException {
    if (!has(c.dir)) {
      if (!make || new File(c.dir, OFF).exists() || !blank(c.userdata())) return null;
      try {
        save(c.dir, make());
        mark(c.dir, FRESH);
      } catch (IOException e) {
        new File(c.dir, FILE).delete();
        note.accept(TAG + "这次没用上，" + e.getMessage());
        return null;
      }
    }
    return new Boot(load(c.dir), marked(c.dir, RESCUE));
  }

  /** 一次开机。根密钥只从控制台给，命令行、日志、ramdisk 里都没有；虚拟机收下以后这边马上抹掉，后来再有人问也不给 */
  static final class Boot {
    private final Keys k;
    final boolean rescue;
    private int asked;
    private boolean over;
    /** 虚拟机里说的：成了（带着哪几样）、没成的原因、这个底座不认识的原因；没有是 null */
    volatile String ok, fail, no;

    Boot(Keys k, boolean rescue) {
      this.k = k;
      this.rescue = rescue;
    }

    byte[] att() {
      return k.att;
    }

    /** 控制台的一行，去掉了时间。返回要回的那一行，不用回是 null */
    synchronized String line(String l) {
      if (over || !l.startsWith("vinit: TEE ")) {
        if (l.startsWith("init: init second stage")) end();
        return null;
      }
      String s = l.substring(11);
      if (s.startsWith("ask ")) return ++asked > 3 ? null : "tee-key " + hex(k.root) + k.id();
      if (s.startsWith("no ")) no = s.substring(3).trim();
      else if (s.startsWith("ok")) ok = s.substring(2).trim();
      else if (s.startsWith("FAIL ")) fail = s.substring(5).trim();
      if (ok != null || fail != null || s.equals("skipped")) end();
      return null;
    }

    /** 已经给完、或者用不着了：以后控制台上再出现这些话都不是 vinit 说的 */
    synchronized boolean over() {
      return over;
    }

    synchronized void end() {
      over = true;
      Arrays.fill(k.root, (byte) 0);
    }
  }

  // ---- 密钥打不开了：重新开始用 ----

  /** 换一把新的，下次开机时虚拟机清掉锁屏密码和存着的旧密钥（反正都解不开了）；应用、照片都在 */
  static void rescue(VmConfig c) throws IOException {
    if (!lost(c.dir)) throw new IOException("这台的密钥没有坏");
    startOver(c.dir);
  }

  /** dir 里的 /data 配一把新的。导入备份时忘了密码也走这里 */
  static void startOver(File dir) throws IOException {
    Keys k = make();
    // 先写标记：里面是新那把的编号，新的没换上以前不算数
    SparseFiles.writeAtomic(new File(dir, RESCUE), ascii(k.id()));
    save(dir, k);
  }

  static void rescued(File dir) {
    new File(dir, RESCUE).delete();
  }

  // ---- 备份 ----

  /** 备份里用密码包的一份 */
  static JSONObject pack(Keys k, String pass) throws IOException {
    byte[] salt = random(16);
    try {
      byte[] in = join(random(12), k.root);
      return new JSONObject().put("kdf", "pbkdf2-sha256").put("rounds", ROUNDS).put("salt", b64(salt)).put("box", b64(gcm(Cipher.ENCRYPT_MODE, stretch(pass, salt, ROUNDS), in, PACK)))
          .put("att", b64(k.att));
    } catch (GeneralSecurityException | JSONException e) {
      throw new IOException("密钥包不进备份：" + e, e);
    }
  }

  /** 密码不对返回 null */
  static Keys unpack(JSONObject o, String pass) throws IOException {
    try {
      int n = o.optInt("rounds");
      byte[] salt = unb64(o, "salt"), att = unb64(o, "att"), in = unb64(o, "box");
      if (!"pbkdf2-sha256".equals(o.optString("kdf")) || n < 1000 || n > ROUNDS_MAX || salt.length < 8 || salt.length > 64 || in.length != 12 + 32 + 16) throw new IOException("备份里的密钥坏了");
      Keys k;
      try {
        k = new Keys(gcm(Cipher.DECRYPT_MODE, stretch(pass, salt, n), in, PACK), att);
      } catch (AEADBadTagException e) {
        return null;
      }
      openAtt(k.root, att);  // 证书那份对不上的话虚拟机里的服务起不来，要在写 /data 以前知道
      return k;
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      throw new IOException("备份里的密钥坏了", e);
    }
  }

  private static SecretKeySpec stretch(String pass, byte[] salt, int rounds) throws GeneralSecurityException {
    PBEKeySpec s = new PBEKeySpec(Normalizer.normalize(pass, Normalizer.Form.NFC).toCharArray(), salt, rounds, 256);
    try {
      return new SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(s).getEncoded(), "AES");
    } finally {
      s.clearPassword();
    }
  }

  // ---- 证书那份（格式和 vinit/vmkeys.c、vmcrypt.h 说好的） ----

  private static final byte[] ATT = {'V', 'M', 'A', 1};

  /** 从根密钥推出来的：名字和 vinit/tee.h 里的一样，不许改 */
  static byte[] derive(byte[] root, String name) throws GeneralSecurityException {
    Mac m = Mac.getInstance("HmacSHA256");
    m.init(new SecretKeySpec(root, "HmacSHA256"));
    m.update(ascii(name));
    m.update((byte) 1);
    return m.doFinal();
  }

  static byte[] sealAtt(byte[] root, byte[] body) throws GeneralSecurityException {
    return join(ATT, gcm(Cipher.ENCRYPT_MODE, new SecretKeySpec(derive(root, "vm keymint att 1"), "AES"), join(random(12), body), ATT));
  }

  static byte[] openAtt(byte[] root, byte[] att) throws GeneralSecurityException {
    if (att.length < 4 || !Arrays.equals(Arrays.copyOf(att, 4), ATT)) throw new GeneralSecurityException("att");
    try {
      return gcm(Cipher.DECRYPT_MODE, new SecretKeySpec(derive(root, "vm keymint att 1"), "AES"), Arrays.copyOfRange(att, 4, att.length), ATT);
    } catch (AEADBadTagException e) {
      throw new GeneralSecurityException("att", e);
    }
  }

  /** 这台自己的软件认证证书：一个根，下面一把 EC、一把 RSA。根的私钥签完就扔，谁也不能再用它签别的 */
  static final class Certs {
    private static final byte[] ECDSA = {0x30, 0x0a, 0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02};

    private Certs() {}

    /** 依次是 RSA 私钥、RSA 证书、EC 私钥、EC 证书、根证书，每项前面 4 字节长度（高位在前） */
    static byte[] bundle() throws GeneralSecurityException, IOException {
      KeyPair top = ec(), ec = ec();
      KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
      g.initialize(2048);
      KeyPair rsa = g.generateKeyPair();
      String root = "Numen Software Attestation Root";
      ByteArrayOutputStream o = new ByteArrayOutputStream();
      for (byte[] x : new byte[][] {
          rsa.getPrivate().getEncoded(), cert(root, "Numen Software Attestation RSA", rsa.getPublic(), top, false), ec.getPrivate().getEncoded(),
          cert(root, "Numen Software Attestation EC", ec.getPublic(), top, false), cert(root, root, top.getPublic(), top, true)}) {
        o.write(new byte[] {(byte) (x.length >> 24), (byte) (x.length >> 16), (byte) (x.length >> 8), (byte) x.length});
        o.write(x);
      }
      return o.toByteArray();
    }

    private static KeyPair ec() throws GeneralSecurityException {
      KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
      g.initialize(new ECGenParameterSpec("secp256r1"));
      return g.generateKeyPair();
    }

    private static byte[] cert(String issuer, String subject, PublicKey pub, KeyPair by, boolean root) throws GeneralSecurityException {
      byte[] serial = random(16);
      serial[0] = (byte) (serial[0] & 0x3f | 0x40);  // 正数，长度固定
      byte[] limit = root ? new byte[0] : tlv(2, new byte[] {0});
      byte[] ext = tlv(0x30,
          ext(0x0e, false, tlv(4, keyId(pub))), ext(0x23, false, tlv(0x30, tlv(0x80, keyId(by.getPublic())))),
          ext(0x13, true, tlv(0x30, tlv(1, new byte[] {(byte) 0xff}), limit)), ext(0x0f, true, tlv(3, new byte[] {2, 4})));  // 只能签证书
      byte[] tbs = tlv(0x30, tlv(0xa0, tlv(2, new byte[] {2})), tlv(2, serial), ECDSA, name(issuer), tlv(0x30, tlv(0x17, ascii("200101000000Z")), tlv(0x17, ascii("491231235959Z"))),
          name(subject), pub.getEncoded(), tlv(0xa3, ext));
      Signature s = Signature.getInstance("SHA256withECDSA");
      PrivateKey k = by.getPrivate();
      s.initSign(k);
      s.update(tbs);
      return tlv(0x30, tbs, ECDSA, tlv(3, new byte[] {0}, s.sign()));
    }

    private static byte[] keyId(PublicKey p) {
      return Arrays.copyOf(sha256(p.getEncoded()), 20);
    }

    private static byte[] ext(int id, boolean critical, byte[] value) {
      return tlv(0x30, tlv(6, new byte[] {0x55, 0x1d, (byte) id}), critical ? tlv(1, new byte[] {(byte) 0xff}) : new byte[0], tlv(4, value));
    }

    private static byte[] name(String s) {
      return tlv(0x30, tlv(0x31, tlv(0x30, tlv(6, new byte[] {0x55, 4, 3}), tlv(0x0c, ascii(s)))));
    }

    private static byte[] tlv(int tag, byte[]... parts) {
      byte[] v = join(parts);
      int n = v.length;
      byte[] h = n < 0x80 ? new byte[] {(byte) tag, (byte) n} : n < 0x100 ? new byte[] {(byte) tag, (byte) 0x81, (byte) n}
          : new byte[] {(byte) tag, (byte) 0x82, (byte) (n >> 8), (byte) n};
      return join(h, v);
    }
  }

  // ---- 小工具 ----

  static byte[] random(int n) {
    byte[] b = new byte[n];
    RND.nextBytes(b);
    return b;
  }

  static byte[] sha256(byte[] b) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(b);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  static String hex(byte[] b) {
    StringBuilder s = new StringBuilder();
    for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x & 0xff));
    return s.toString();
  }

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  private static byte[] join(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) n += p.length;
    byte[] out = new byte[n];
    n = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, n, p.length);
      n += p.length;
    }
    return out;
  }

  private static String b64(byte[] b) {
    return Base64.encodeToString(b, Base64.NO_WRAP);
  }

  private static byte[] unb64(JSONObject o, String k) {
    return Base64.decode(o.optString(k), Base64.NO_WRAP);
  }
}
