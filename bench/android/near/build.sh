#!/bin/bash
# 编 near.apk：「和真机对比」装进虚拟机的测试 App（源码 src/，主 App 也编同一份）。只用 SDK 自带的工具，不走 Gradle，几秒。
#   build.sh <输出的 near.apk>
# android/build-app.sh 会调它，产物在 app/src/uml/assets/ 里，不进 git。同样的源码、同一把钥匙，编两次一模一样。
# 签名用 ~/.android/debug.keystore（主 App 也是它）；没有就临时造一把，只影响虚拟机里要不要先删掉旧的再装，gap.sh 会处理。
set -euo pipefail
[ $# = 1 ] || { echo "用法：$0 <输出的 near.apk>"; exit 2; }
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-/opt/android-sdk}"
BT="$(ls -d "$SDK"/build-tools/[0-9]* | sort -V | tail -1)"
JAR="$SDK/platforms/android-36/android.jar"
for f in "$BT/aapt2" "$BT/zipalign" "$BT/lib/d8.jar" "$BT/lib/apksigner.jar" "$JAR"; do [ -e "$f" ] || { echo "缺 $f"; exit 1; }; done
T="$(mktemp -d)"
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/cls" "$T/dex" "$(dirname "$1")"
javac -nowarn -Xlint:-options -encoding UTF-8 -source 11 -target 11 -classpath "$JAR" -d "$T/cls" "$HERE"/src/com/xycs/vmbench/*.java
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib "$JAR" --output "$T/dex" $(find "$T/cls" -name '*.class' | sort)
"$BT/aapt2" link -o "$T/a.apk" -I "$JAR" --manifest "$HERE/AndroidManifest.xml"
python3 -I - "$T/a.apk" "$T/dex/classes.dex" "$T/b.apk" <<'P'
import sys, zipfile
src, dex, dst = sys.argv[1:]
with zipfile.ZipFile(src) as z, zipfile.ZipFile(dst, 'w') as o:
    parts = [(n, z.read(n)) for n in sorted(z.namelist())] + [('classes.dex', open(dex, 'rb').read())]
    for n, b in parts:  # 时间写死，编两次才一样
        i = zipfile.ZipInfo(n, (2020, 1, 1, 0, 0, 0))
        i.compress_type = zipfile.ZIP_STORED if n == 'resources.arsc' else zipfile.ZIP_DEFLATED
        o.writestr(i, b)
P
"$BT/zipalign" -p -f 4 "$T/b.apk" "$T/c.apk"
KEY="$HOME/.android/debug.keystore"
if [ ! -f "$KEY" ]; then
  echo "没有 $KEY，临时造一把钥匙"
  KEY="$T/k"
  keytool -genkeypair -keystore "$KEY" -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=near" 2>/dev/null
fi
java -jar "$BT/lib/apksigner.jar" sign --ks "$KEY" --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android \
  --v4-signing-enabled false --min-sdk-version 26 --out "$T/near.apk" "$T/c.apk"
java -jar "$BT/lib/apksigner.jar" verify --min-sdk-version 26 "$T/near.apk"
mv "$T/near.apk" "$1"
ls -l "$1"
