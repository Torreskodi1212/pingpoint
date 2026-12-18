#!/bin/bash
# Manual APK build — no Gradle daemon, no dependency downloads.
# kotlinc + aapt2 + d8 + zipalign + apksigner, same pipeline as Merlin Battery.
set -e
unset JDK_JAVA_OPTIONS
export JAVA_HOME=$HOME/workspace/tools/jdk-17.0.21+9
export PATH=$JAVA_HOME/bin:$HOME/workspace/tools/kotlinc/bin:$PATH
SDK=$HOME/workspace/tools/android-sdk
AJAR=$SDK/platforms/android-33/android.jar
BT=$SDK/build-tools/33.0.2
APP=$HOME/workspace/phone-location-map/native
OUT=/tmp/pingpoint-build
rm -rf $OUT && mkdir -p $OUT/classes $OUT/dex
echo "== kotlinc =="
kotlinc $APP/app/src/main/java/app/pingpoint/*.kt -classpath $AJAR -jvm-target 1.8 -d $OUT/classes
echo "== aapt2 link =="
$BT/aapt2 link -o $OUT/base.apk --manifest $APP/app/src/main/AndroidManifest.xml \
  -I $AJAR --version-code 10005 --version-name 2.1.0 --auto-add-overlay
echo "== jar + d8 =="
$JAVA_HOME/bin/jar cf $OUT/classes.jar -C $OUT/classes .
$BT/d8 --lib $AJAR --release --output $OUT/dex $OUT/classes.jar $HOME/workspace/tools/kotlinc/lib/kotlin-stdlib.jar
python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(sys.argv[2], 'classes.dex')
print("added classes.dex")
PY
echo "== zipalign + sign =="
$BT/zipalign -f -p 4 $OUT/base.apk $OUT/aligned.apk
base64 -d $APP/app/pingpoint.keystore.b64 > /tmp/pingpoint-key.keystore
$BT/apksigner sign --ks /tmp/pingpoint-key.keystore \
  --ks-pass pass:pingpoint --key-pass pass:pingpoint \
  --out $APP/pingpoint.apk $OUT/aligned.apk
rm -f /tmp/pingpoint-key.keystore
echo "== verify =="
$BT/apksigner verify --verbose $APP/pingpoint.apk | head -5
$BT/aapt2 dump badging $APP/pingpoint.apk | head -8
ls -lh $APP/pingpoint.apk
echo "BUILD OK"
