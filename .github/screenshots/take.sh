#!/usr/bin/env bash
# Temporary: photographs the phone app's screens on an emulator, with made-up cars.
set -euxo pipefail
pkg=ca.gureet.rustauto
out=$PWD/shots
mkdir -p "$out"
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb root
adb wait-for-device
adb shell pm grant $pkg android.permission.POST_NOTIFICATIONS
adb shell cmd notification allow_listener $pkg/$pkg.media.MediaListenerService

one=$(printf 'demo car one' | sha256sum | cut -c1-16)
two=$(printf 'demo car two' | sha256sum | cut -c1-16)
cat > cars.xml <<XML
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="last">$one</string>
    <set name="ids"><string>$one</string><string>$two</string></set>
    <string name="$one.identity">demo car one</string>
    <string name="$one.user_name">Blue hatchback</string>
    <int name="$one.width" value="1280" />
    <int name="$one.height" value="720" />
    <string name="$two.identity">demo car two</string>
    <string name="$two.user_name">Work van</string>
</map>
XML
cat > host_settings.xml <<XML
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="car:$one:picture">10,0,4,6,110</string>
    <boolean name="car:$one:full_screen_apps" value="true" />
</map>
XML
adb shell am start -W -n $pkg/.MainActivity
adb shell am force-stop $pkg
owner=$(adb shell stat -c %U /data/data/$pkg | tr -d '\r')
adb shell mkdir -p /data/data/$pkg/shared_prefs
for f in cars.xml host_settings.xml; do
    adb push $f /data/data/$pkg/shared_prefs/$f
done
adb shell chown -R "$owner:$owner" /data/data/$pkg/shared_prefs
adb shell restorecon -R /data/data/$pkg

shot() { # name activity [extras...]
    local name=$1 activity=$2
    shift 2
    adb shell am force-stop $pkg
    adb shell am start -W -n "$pkg/$activity" "$@"
    sleep 4
    adb exec-out screencap -p > "$out/$name.png"
}
down() { # name: the same screen, one swipe further
    adb shell input swipe 500 1800 500 500 600
    sleep 2
    adb exec-out screencap -p > "$out/$1.png"
}
car=.carhost.CarSettingsActivity
for mode in light dark; do
    if [ $mode = dark ]; then adb shell cmd uimode night yes; else adb shell cmd uimode night no; fi
    shot $mode-1-home .MainActivity
    down $mode-2-home-more
    shot $mode-3-car $car --es car "$one"
    down $mode-4-car-more
    shot $mode-5-picture $car --es car "$one" --es section PICTURE
    down $mode-6-picture-more
    shot $mode-7-appearance $car --es car "$one" --es section APPEARANCE
    shot $mode-8-controls $car --es car "$one" --es section CONTROLS
done
