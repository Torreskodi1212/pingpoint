#!/usr/bin/env bash
# PingPoint release gate: every test must pass before shipping.
set -e
cd "$(dirname "$0")"
echo "== relay end-to-end + crypto + tile proxy =="
node relay/test-relay.mjs
echo "== web page math + crypto exports =="
python3 - <<'PY'
import re
html = open('pingpoint.html').read()
scripts = re.findall(r'<script(?:\s[^>]*)?>(.*?)</script>', html, re.S)
open('/tmp/pingpoint-page.js', 'w').write(scripts[-1])
ids = set(re.findall(r'id="([^"]+)"', html))
used = set(re.findall(r"\$\('([A-Za-z]+)'\)", scripts[-1]))
assert not (used - ids), f"missing element ids: {used - ids}"
print("element ids ok")
PY
node --check /tmp/pingpoint-page.js
node - <<'JS'
const m = require('/tmp/pingpoint-page.js'); const assert = require('assert');
assert(m.trilaterate([{lat:34.7314,lng:-86.5871,dist:140},{lat:34.7294,lng:-86.5851,dist:140},{lat:34.7312,lng:-86.5848,dist:170}]));
assert.strictEqual(m.fixGrade(5,1,12).grade, 'A');
assert.strictEqual(m.ppNormalizeCode('0123-4567-89ar'), '0123-4567-89AR');
const watched = [];
assert.strictEqual(m.appendTrackPoint(watched,
  {lat:34.7304,lng:-86.5861,acc:5,at:1000,seq:1}), true);
assert.strictEqual(m.appendTrackPoint(watched,
  {lat:34.7314,lng:-86.5861,acc:5,at:11000,speed:11,seq:2}), true);
assert.strictEqual(m.appendTrackPoint(watched,
  {lat:34.7314,lng:-86.5861,acc:5,at:12000,seq:2}), false);
assert.strictEqual(m.appendTrackPoint(watched,
  {lat:34.7324,lng:-86.5861,acc:5,at:21000,speed:11,seq:3}), true);
const ws = m.trackStats(watched, {lat:34.7344,lng:-86.5861});
assert(ws.distanceM > 210 && ws.distanceM < 235, 'watched distance ' + ws.distanceM);
assert(ws.moving && ws.currentSpeedMps > 10, 'watched moving');
assert(ws.etaSec > 15 && ws.etaSec < 25, 'watched eta ' + ws.etaSec);
m.appendTrackPoint(watched, {lat:35.7324,lng:-86.5861,acc:5,at:31000,seq:4});
assert.strictEqual(m.trackStats(watched).excludedJumps, 1);
assert.strictEqual(m.fmtDuration(125), '2 min');
console.log('page math+crypto+track-a-phone ok');
JS
echo "== Kotlin GeoMath + RelayCrypto vectors =="
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk-17.0.21+9}"
unset JDK_JAVA_OPTIONS
KOTLINC="$HOME/workspace/tools/kotlinc/bin/kotlinc"
"$KOTLINC" native/app/src/main/java/app/pingpoint/GeoMath.kt native/tests/GeoMathTest.kt \
  -include-runtime -d /tmp/pp-geomath-test.jar
"$JAVA_HOME/bin/java" -jar /tmp/pp-geomath-test.jar
"$KOTLINC" native/app/src/main/java/app/pingpoint/RelayCrypto.kt native/tests/RelayCryptoTest.kt \
  -include-runtime -d /tmp/pp-relay-test.jar
"$JAVA_HOME/bin/java" -jar /tmp/pp-relay-test.jar
echo "== deploy script syntax =="
bash -n relay/deploy-relay.sh
echo "ALL PINGPOINT TESTS PASS"
