#!/bin/bash
# Installs app.tgz in a simulator, runs it against the fake hub, keeps evidence in smoke/.
set -u
app=com.digimagi.chaotv.iphone
mkdir -p smoke; tar xzf app.tgz
python3 .github/smoke/fake_hub.py smoke/hub.json & hub=$!
trap 'kill $hub 2>/dev/null' EXIT
udid=$(xcrun simctl list devices available -j | python3 -c 'import json,sys; d=json.load(sys.stdin)["devices"]; print([x["udid"] for k in sorted(d) if "iOS" in k for x in d[k] if "Pro Max" in x["name"]][-1])')

# Answers the "Open in Chao TV?" question ahead of time; nothing here can tap it.
prefs="$HOME/Library/Developer/CoreSimulator/Devices/$udid/data/Library/Preferences"
mkdir -p "$prefs"
python3 -c 'import plistlib,sys; plistlib.dump({"com.apple.CoreSimulator.CoreSimulatorBridge-->chaotv": sys.argv[2]}, open(sys.argv[1], "wb"))' \
  "$prefs/com.apple.launchservices.schemeapproval.plist" "$app"

xcrun simctl boot "$udid"; xcrun simctl bootstatus "$udid" -b
xcrun simctl install "$udid" Nuvio.app

shot() { xcrun simctl io "$udid" screenshot --type=jpeg "smoke/$1.jpg" >/dev/null 2>&1 || true; }
# The console carries Kotlin's error text, which crash reports leave out.
start() { xcrun simctl launch --console-pty "$udid" $app >> "smoke/console-$1.txt" 2>&1 & }
alive() { xcrun simctl spawn "$udid" launchctl list | grep -q $app; }
finish() {
  xcrun simctl spawn "$udid" log show --last 8m --style compact --predicate 'process == "Nuvio"' > smoke/app.log 2>&1 || true
  cp ~/Library/Logs/DiagnosticReports/Nuvio* smoke/ 2>/dev/null || true
  exit "$1"
}
crashed() { echo "CRASHED $1"; tail -60 "smoke/console-$2.txt"; finish 1; }

start first; sleep 8; shot 01-start; sleep 20; shot 02-first-home
alive || crashed "on first launch" first
xcrun simctl openurl "$udid" 'chaotv://addon?url=http%3A%2F%2F127.0.0.1%3A7000%2Fmanifest.json'
for i in $(seq 10 45); do sleep 4; shot "$i"; done
alive || crashed "while running" first
xcrun simctl terminate "$udid" $app || true
start relaunch; sleep 40; shot 90-relaunch
alive || crashed "on relaunch" relaunch
test -s smoke/hub.json || { echo "The app never reached the hub"; finish 1; }
echo "Ran without a crash"; finish 0
