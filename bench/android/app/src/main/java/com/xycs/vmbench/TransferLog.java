package com.xycs.vmbench;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一台虚拟手机的传输记录（files/vms/&lt;编号&gt;/transfers.json，新的在前，最多 {@link #MAX} 条）。
 * 只在这里存，不进日志、不进诊断摘要：里面有文件名。剪贴板不记。
 */
public final class TransferLog {
  static final int MAX = 100;
  /** 发到虚拟机 / 从虚拟机取回 / 装 APK */
  public static final String SEND = "send", FETCH = "fetch", APK = "apk";
  /** 进行中（含排队） / 完成 / 失败 / 取消 / 中断（做到一半 App 没了） */
  public static final String RUN = "run", OK = "ok", FAIL = "fail", CANCEL = "cancel", BROKEN = "broken";

  public static final class Item {
    public long id;
    /** 毫秒 */
    public long time;
    public String kind = SEND, name = "", state = RUN;
    /** 失败的原因，或者补充说明（放在哪） */
    public String note = "";
    /** -1 = 不知道 */
    public long size = -1;
    /** 取回的：手机上那个文件 */
    public String uri = "", mime = "";

    private JSONObject json() throws JSONException {
      return new JSONObject().put("id", id).put("time", time).put("kind", kind).put("name", name).put("state", state)
          .put("note", note).put("size", size).put("uri", uri).put("mime", mime);
    }

    private static Item of(JSONObject o) {
      Item i = new Item();
      i.id = o.optLong("id");
      i.time = o.optLong("time");
      i.kind = o.optString("kind", SEND);
      i.name = o.optString("name");
      i.state = o.optString("state", BROKEN);
      i.note = o.optString("note");
      i.size = o.optLong("size", -1);
      i.uri = o.optString("uri");
      i.mime = o.optString("mime");
      return i;
    }

    private Item copy() {
      Item i = new Item();
      i.id = id;
      i.time = time;
      i.kind = kind;
      i.name = name;
      i.state = state;
      i.note = note;
      i.size = size;
      i.uri = uri;
      i.mime = mime;
      return i;
    }
  }

  /** 改一条 */
  public interface Edit {
    void on(Item i);
  }

  private static final Map<String, TransferLog> OPEN = new HashMap<>();

  private final File file;
  private final List<Item> items = new ArrayList<>();
  private boolean saved;

  /** 每台只有一份对象：界面和后台活看到的是同一个 */
  public static synchronized TransferLog of(File vmDir) {
    File f = new File(vmDir, "transfers.json");
    TransferLog l = OPEN.get(f.getPath());
    // 存过、文件却没了 = 那台删掉了；编号会被新建的一台重新用，不能把旧记录带过去
    if (l == null || l.saved && !f.exists()) OPEN.put(f.getPath(), l = new TransferLog(f));
    return l;
  }

  TransferLog(File f) {
    file = f;
    if (!f.exists()) return;
    boolean broken = false;
    try (FileInputStream in = new FileInputStream(f)) {
      byte[] b = new byte[(int) Math.min(f.length(), 4 << 20)];
      int n = 0;
      for (int k; n < b.length && (k = in.read(b, n, b.length - n)) > 0; ) n += k;
      JSONArray a = new JSONArray(new String(b, 0, n, StandardCharsets.UTF_8));
      for (int i = 0; i < a.length() && items.size() < MAX; i++) {
        JSONObject o = a.optJSONObject(i);
        if (o == null) continue;
        Item it = Item.of(o);
        if (it.state.equals(RUN)) {  // 刚打开 App 不可能有进行中的：上次做到一半进程没了
          it.state = BROKEN;
          it.note = "做到一半 App 被关掉了";
          broken = true;
        }
        items.add(it);
      }
    } catch (IOException | JSONException e) {  // 坏了就当没有，下次写会换成好的
      items.clear();
    }
    saved = true;
    if (broken) save();
  }

  /** 新的在前；拿到的是副本 */
  public synchronized List<Item> list() {
    List<Item> l = new ArrayList<>(items.size());
    for (Item i : items) l.add(i.copy());
    return l;
  }

  /** 记一条进行中的，返回编号 */
  public long add(String kind, String name, long size) {
    return addAll(kind, new String[] {name}, new long[] {size})[0];
  }

  /** 一次记一批进行中的（只存一次盘）；列表里按给的顺序排在最前面 */
  public synchronized long[] addAll(String kind, String[] names, long[] sizes) {
    long next = System.currentTimeMillis();
    for (Item i : items) next = Math.max(next, i.id + 1);
    long[] ids = new long[names.length];
    for (int k = 0; k < names.length; k++) {
      Item i = new Item();
      i.id = ids[k] = next++;
      i.time = System.currentTimeMillis();
      i.kind = kind;
      i.name = names[k];
      i.size = sizes[k];
      items.add(k, i);
    }
    while (items.size() > MAX) items.remove(items.size() - 1);
    save();
    return ids;
  }

  /** 已经被挤掉或清空的就什么也不做 */
  public synchronized void edit(long id, Edit e) {
    for (Item i : items)
      if (i.id == id) {
        e.on(i);
        save();
        return;
      }
  }

  public void end(long id, String state, String note) {
    edit(id, i -> {
      i.state = state;
      i.note = note;
    });
  }

  public synchronized void remove(long id) {
    for (int k = 0; k < items.size(); k++)
      if (items.get(k).id == id) {
        items.remove(k);
        save();
        return;
      }
  }

  /** 清空（进行中的留着） */
  public synchronized void clear() {
    for (int k = items.size() - 1; k >= 0; k--) if (!items.get(k).state.equals(RUN)) items.remove(k);
    save();
  }

  /** 先写临时文件再改名：写到一半断电也不会把旧记录弄坏。存不了（空间满）就只在这次运行里有 */
  private void save() {
    File dir = file.getParentFile(), tmp = new File(dir, file.getName() + ".tmp");
    if (!dir.isDirectory()) return;  // 那台已经删了：别把目录建回来
    try (FileOutputStream o = new FileOutputStream(tmp)) {
      JSONArray a = new JSONArray();
      for (Item i : items) a.put(i.json());
      o.write(a.toString().getBytes(StandardCharsets.UTF_8));
      o.getFD().sync();
    } catch (IOException | JSONException e) {
      tmp.delete();
      return;
    }
    if (tmp.renameTo(file)) saved = true;
    else tmp.delete();
  }
}
