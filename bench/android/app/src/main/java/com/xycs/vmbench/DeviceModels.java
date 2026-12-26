package com.xycs.vmbench;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 内置机型：应用看到的型号、品牌这一组名字。只有名字，不带指纹、IMEI 的前八位、序列号、芯片名。
 *
 * <p>型号、代号、市场名对过谷歌公开的 Play 支持设备表；brand 和 product 对过公开的系统包清单、开源系统的机型配置和应用的崩溃报告；
 * 屏幕对过厂商或公开规格站的参数页。对不到的留空，不猜（Galaxy A55 国行的 product）。
 */
final class DeviceModels {
  static final class Model {
    final String id, title, brand, maker, model, device, product;
    /** 原机的屏幕（竖着，像素），只用来说明 */
    final int w, h;

    Model(String id, String title, String brand, String maker, String model, String device, String product, int w, int h) {
      this.id = id;
      this.title = title;
      this.brand = brand;
      this.maker = maker;
      this.model = model;
      this.device = device;
      this.product = product;
      this.w = w;
      this.h = h;
    }
  }

  static final List<Model> ALL = Collections.unmodifiableList(Arrays.asList(
      new Model("pixel8", "Pixel 8", "google", "Google", "Pixel 8", "shiba", "shiba", 1080, 2400),
      new Model("pixel9", "Pixel 9", "google", "Google", "Pixel 9", "tokay", "tokay", 1080, 2424),
      new Model("s24", "Galaxy S24", "samsung", "samsung", "SM-S9210", "e1q", "e1qzcx", 1080, 2340),
      new Model("a55", "Galaxy A55 5G", "samsung", "samsung", "SM-A5560", "a55x", "", 1080, 2340),
      new Model("mi14", "Xiaomi 14", "Xiaomi", "Xiaomi", "23127PN0CC", "houji", "houji", 1200, 2670),
      new Model("k70", "Redmi K70", "Redmi", "Xiaomi", "23113RKC6C", "vermeer", "vermeer", 1440, 3200),
      new Model("op12", "OnePlus 12", "OnePlus", "OnePlus", "PJD110", "OP5929L1", "PJD110", 1440, 3168),
      new Model("findx8", "OPPO Find X8", "OPPO", "OPPO", "PKB110", "OP5A3DL1", "PKB110", 1256, 2760),
      new Model("x200", "vivo X200", "vivo", "vivo", "V2415A", "PD2415", "PD2415", 1260, 2800),
      new Model("magic6", "HONOR Magic6", "HONOR", "HONOR", "BVL-AN00", "HNBVL-AN00", "BVL-AN00", 1264, 2800),
      new Model("p30pro", "HUAWEI P30 Pro", "HUAWEI", "HUAWEI", "VOG-AL00", "HWVOG", "VOG-AL00", 1080, 2340),
      new Model("phone2", "Nothing Phone (2)", "Nothing", "Nothing", "A065", "Pong", "Pong", 1080, 2412)));

  private DeviceModels() {}

  static Model find(String id) {
    for (Model m : ALL) if (m.id.equals(id)) return m;
    return null;
  }
}
