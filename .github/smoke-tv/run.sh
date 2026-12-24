#!/bin/bash
# Fills the Apple TV app from the fake hub, empties its storage the way tvOS may,
# starts it again and checks that the hub still has everything. Evidence in smoke/.
set -u
app=com.digimagi.chaotv
mkdir -p smoke; tar xzf app.tgz
app=$(/usr/libexec/PlistBuddy -c "Print :CFBundleIdentifier" NuvioTV.app/Info.plist)
python3 .github/smoke-tv/fake_hub.py smoke/hub.json & hub=$!
trap 'kill $hub 2>/dev/null' EXIT
xcrun simctl list runtimes | grep -q tvOS || xcodebuild -downloadPlatform tvOS
udid=$(xcrun simctl list devices available -j | python3 -c 'import json,sys; d=json.load(sys.stdin)["devices"]; l=[x["udid"] for k in sorted(d) if "tvOS" in k for x in d[k]]; print(l[-1] if l else "")')
if [ -z "$udid" ]; then
  rt=$(xcrun simctl list runtimes -j | python3 -c 'import json,sys; print([r["identifier"] for r in json.load(sys.stdin)["runtimes"] if "tvOS" in r["identifier"]][-1])')
  udid=$(xcrun simctl create tv com.apple.CoreSimulator.SimDeviceType.Apple-TV-4K-3rd-generation-4K "$rt")
fi
# Answers the "Open in Chao TV?" question ahead of time; nothing here can press it.
prefs="$HOME/Library/Developer/CoreSimulator/Devices/$udid/data/Library/Preferences"
mkdir -p "$prefs"
python3 -c 'import plistlib,sys; plistlib.dump({"com.apple.CoreSimulator.CoreSimulatorBridge-->chaotv": sys.argv[2]}, open(sys.argv[1], "wb"))' \
  "$prefs/com.apple.launchservices.schemeapproval.plist" "$app"
xcrun simctl boot "$udid"; xcrun simctl bootstatus "$udid" -b
xcrun simctl install "$udid" NuvioTV.app
shot() { xcrun simctl io "$udid" screenshot --type=jpeg "smoke/$1.jpg" >/dev/null 2>&1 || true; }
start() { xcrun simctl launch --console-pty "$udid" "$app" >> "smoke/console-$1.txt" 2>&1 & }
alive() { xcrun simctl spawn "$udid" launchctl list | grep -q "$app"; }
box() { xcrun simctl get_app_container "$udid" "$app" data; }
stores() { find "$(box)/Library" \( -path '*LibraryStore*' -o -path '*WatchedStore*' -o -path '*WatchProgressLedger*' \) -type f 2>/dev/null; }
rows() { python3 - "$@" <<'P'
import base64, json, sys
for f in sys.argv[1:]:
    if open(f, 'rb').read(8) == b'chaosync': continue  # the sync's marker file
    d = json.load(open(f)); d = d.get('items', d) if isinstance(d, dict) else d
    print(f.split('/')[-2], len(d))
P
}
start first; sleep 25; shot 01-first
alive || { echo "CRASHED on first launch"; tail -60 smoke/console-first.txt; exit 1; }
xcrun simctl openurl "$udid" 'chaotv://addon?url=http%3A%2F%2F127.0.0.1%3A7000%2Fmanifest.json'
sleep 100; shot 02-filled
alive || { echo "CRASHED while filling"; tail -60 smoke/console-first.txt; exit 1; }
echo "== after the first sync"; IFS=$'\n'; rows $(stores) | tee smoke/filled.txt
xcrun simctl terminate "$udid" "$app"; sleep 3
echo "== emptying the stores"; stores | tee smoke/emptied.txt | while read -r f; do rm -f "$f"; done
[ -s smoke/emptied.txt ] || { echo "The app stored nothing, so there was nothing to test"; exit 1; }
start again; sleep 170; shot 03-after
alive || { echo "CRASHED after the purge"; tail -60 smoke/console-again.txt; exit 1; }
echo "== after the purge"; rows $(stores) | tee smoke/after.txt
python3 - <<'P'
import json, sys
d = json.load(open('smoke/hub.json'))
gone = sum(len(p['deleted']) for p in d['puts'])
print('seeded', d['seeded'], '| still on the hub', d['live'], '| removals sent', gone)
sys.exit(0 if gone == 0 and all(d['live'][t] >= n for t, n in d['seeded'].items()) else 1)
P
code=$?
[ $code = 0 ] && echo "PASS: the hub kept everything" || echo "FAIL: the emptied device removed rows from the hub"
want=$(sort smoke/filled.txt); got=$(sort smoke/after.txt)
[ "$want" = "$got" ] && echo "PASS: the device got everything back" || { echo "FAIL: not everything came back"; code=1; }
exit $code
