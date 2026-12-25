#!/bin/bash
# Testet die App auf einem simulierten Handy: Aufnahme bei ausgeschaltetem Bildschirm, Ton nur mit Hinweis.
PKG=de.zimmerkamera; DIR=/sdcard/Android/data/$PKG/files/Movies; mkdir -p test-out; FAIL=0
ok() { echo "OK: $1"; echo "$1" >> ok.txt; }
# Android 10: läuft das Mikrofon noch, ist die Dauer so lang wie die Zeit seit dem Start
# Hinweis zählt nur, wenn er vorne liegt und der Bildschirm an ist
hint() { adb shell dumpsys activity activities | grep ResumedActivity | grep -q HintActivity && adb shell dumpsys power | grep -q "mWakefulness=Awake"; }
micrunning() { MIC=$(adb shell cmd appops get $PKG RECORD_AUDIO | tr -d '\r\n'); node app/mic.js "$MIC"; }
bad() { echo "::error::FEHLER: $1"; FAIL=1; }
PLAN='[{&quot;days&quot;:127,&quot;from&quot;:0,&quot;to&quot;:1440,&quot;sound&quot;:SOUND,&quot;always&quot;:true}]'
start() { # $1 = mit Ton
  adb shell am force-stop $PKG
  adb shell "rm -f $DIR/*"
  cat > zk.xml <<X
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><boolean name="running" value="true" /><int name="clipSec" value="12" /><string name="code">TESTTESTTEST</string><string name="plans">${PLAN/SOUND/$1}</string></map>
X
  adb push zk.xml /data/local/tmp/zk.xml > /dev/null; adb shell chmod 644 /data/local/tmp/zk.xml
  adb shell "run-as $PKG mkdir -p shared_prefs; run-as $PKG cp /data/local/tmp/zk.xml shared_prefs/zk.xml"
  adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard; sleep 1
  adb shell am start -W -n $PKG/.MainActivity > /dev/null; sleep 6
}
adb install -r app/app/build/outputs/apk/debug/app-debug.apk || { bad "Installation"; exit 1; }
adb shell pm grant $PKG android.permission.CAMERA; adb shell pm grant $PKG android.permission.RECORD_AUDIO
adb logcat -c

echo "--- 1: ohne Ton, Bildschirm aus"
start false
adb exec-out screencap -p > test-out/1-app.png
adb shell input keyevent KEYCODE_SLEEP; sleep 2; adb shell "rm -f $DIR/*.mp4"; sleep 32
adb shell dumpsys power | grep -q "mWakefulness=Awake" && bad "Bildschirm ist ohne Ton angegangen" || ok "Bildschirm bleibt ohne Ton aus"
N=$(adb shell "ls $DIR" | grep -c "[0-9]\.mp4"); [ "$N" -ge 1 ] && ok "$N Videos bei ausgeschaltetem Bildschirm" || bad "kein Video bei ausgeschaltetem Bildschirm"
adb shell "ls $DIR" | grep -q _Ton && bad "Ton ohne Auftrag aufgenommen" || ok "kein Ton ohne Auftrag"
F=$(adb shell "ls $DIR" | tr -d '\r' | grep "\.mp4" | tail -1); [ -n "$F" ] && adb pull "$DIR/$F" test-out/ohne-ton.mp4 > /dev/null

echo "--- 2a: mit Ton, aber der Hinweis kann gar nicht aufgehen"
adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow; adb shell su 0 pm disable $PKG/$PKG.HintActivity
start true; adb shell input keyevent KEYCODE_SLEEP; sleep 3; adb shell "rm -f $DIR/*.mp4"; sleep 26
hint && bad "Hinweis trotz Sperre sichtbar, Prüfung sagt nichts aus" || ok "Hinweis ist gesperrt"
micrunning && bad "Mikrofon läuft ohne Hinweis ($MIC)" || ok "Mikrofon ist ohne Hinweis aus ($MIC)"
sleep 14; adb shell "ls $DIR" | grep -q _Ton && bad "Ton ohne sichtbaren Hinweis" || ok "ohne Hinweis kein Ton"

echo "--- 2b: nur der zweite Weg über die Benachrichtigung"
adb shell su 0 pm enable $PKG/$PKG.HintActivity; adb shell appops set $PKG SYSTEM_ALERT_WINDOW deny
start true; adb shell input keyevent KEYCODE_SLEEP; sleep 20
if hint; then micrunning && ok "Hinweis über die Benachrichtigung, Mikrofon läuft" || bad "Hinweis da, aber Mikrofon aus ($MIC)"
else micrunning && bad "Mikrofon läuft ohne Hinweis ($MIC)" || bad "Benachrichtigung öffnet den Hinweis nicht"; fi
adb shell input keyevent KEYCODE_SLEEP; sleep 1.5; micrunning && bad "Mikrofon läuft nach dem Ausschalten weiter ($MIC)" || ok "Seitentaste: Mikrofon geht sofort aus"

echo "--- 3: mit Ton und Hinweis"
adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow
start true; adb shell input keyevent KEYCODE_SLEEP; sleep 45
adb shell dumpsys activity activities | grep -E "mResumedActivity|ResumedActivity" | grep -q HintActivity && ok "Hinweis ist sichtbar" || bad "Hinweis nicht sichtbar"
adb exec-out screencap -p > test-out/3-hinweis.png
adb shell "ls $DIR" | grep -q _Ton && ok "Video mit Ton" || bad "kein Video mit Ton"
F=$(adb shell "ls $DIR" | tr -d '\r' | grep "_Ton\.mp4" | tail -1); [ -n "$F" ] && adb pull "$DIR/$F" test-out/mit-ton.mp4 > /dev/null

echo "--- 4: Zuschauen über die Webseite, Handy gesperrt, keine Aufnahmezeit"
PLAN='[]'; start false; adb shell input keyevent KEYCODE_SLEEP
python3 -m http.server 8123 > /dev/null 2>&1 & WEB=$!
node app/viewer-test.js & VT=$!
for i in $(seq 1 120); do [ -f test-out/stumm-pruefen ] && break; kill -0 $VT 2>/dev/null || break; sleep 1; done
if [ -f test-out/stumm-pruefen ]; then rm test-out/stumm-pruefen; sleep 1; micrunning && bad "Mikrofon läuft beim Zuschauen ohne Ton" || ok "Mikrofon ist beim Zuschauen ohne Ton aus ($MIC)"; fi
for i in $(seq 1 120); do [ -f test-out/hinweis-pruefen ] && break; kill -0 $VT 2>/dev/null || break; sleep 1; done
if [ -f test-out/hinweis-pruefen ]; then
  adb shell dumpsys activity activities | grep ResumedActivity | grep -q HintActivity && ok "Hinweis beim Mithören sichtbar" || bad "Mithören ohne Hinweis"
  micrunning && ok "Mikrofon läuft beim Mithören, Gegenprobe ($MIC)" || bad "Gegenprobe Mikrofon: $MIC"
  rm test-out/hinweis-pruefen
fi
wait $VT || FAIL=1
kill $WEB
adb shell "ls $DIR" | grep -q "\.mp4" && bad "ohne Aufnahmezeit gespeichert" || ok "ohne Aufnahmezeit wird nichts gespeichert"

echo "--- 5: Handy entsperrt, App offen, Ton gewünscht"
PLAN='[{&quot;days&quot;:127,&quot;from&quot;:0,&quot;to&quot;:1440,&quot;sound&quot;:SOUND,&quot;always&quot;:true}]'
start true; sleep 6
adb shell dumpsys activity activities | grep ResumedActivity | grep -q HintActivity && ok "Hinweis öffnet sich auch bei offener App" || bad "Hinweis öffnet sich nicht bei offener App"
echo "--- 6: Handy wird in anderer App benutzt, dann Benachrichtigung"
start true; adb shell input keyevent KEYCODE_HOME; sleep 8
adb shell dumpsys notification | grep -q "Ton einschalten" && ok "Benachrichtigung zum Einschalten ist da" || bad "Benachrichtigung zum Einschalten fehlt"

for f in ohne-ton mit-ton; do
  [ -f test-out/$f.mp4 ] || continue
  I=$(ffprobe -v error -show_entries stream=codec_name,width,height,nb_frames,duration -of csv=p=0 test-out/$f.mp4 | tr '\n' ' ')
  ffmpeg -v error -i test-out/$f.mp4 -fps_mode passthrough -enc_time_base -1 -f null - 2> err.txt
  ffprobe -v error -select_streams v -show_entries packet=dts_time -of csv=p=0 test-out/$f.mp4 | tr -d , | awk 'NR>1 && $1<=p {print "Zeitstempel nicht steigend: " p " " $1} {p=$1}' | head -3 >> err.txt
  [ -s err.txt ] && bad "$f.mp4 fehlerhaft: $(head -1 err.txt)" || ok "$f.mp4: $I"
  ffmpeg -v error -y -ss 3 -i test-out/$f.mp4 -frames:v 1 test-out/$f.png
done
adb logcat -d > test-out/log.txt
grep -q "FATAL EXCEPTION\|Fatal signal" test-out/log.txt && { bad "Absturz"; grep -A6 "FATAL EXCEPTION\|Fatal signal" test-out/log.txt | cut -c1-250 | head -7 | sed 's/^/::error::/'; }
[ $FAIL = 0 ] || grep -E " ZK +:| ZK:" test-out/log.txt | cut -c1-200 | sort -u -k6 | head -6 | sed 's/^/::warning::/'
echo "::notice::OK:%0A$(sed ':a;N;$!ba;s/\n/%0A/g' ok.txt)"
exit $FAIL
