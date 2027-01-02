#!/bin/bash
# Upgrade the existing paired USB installation. Never uninstall, downgrade or clear data.
set +x
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
fail() { echo "$*" >&2; exit 1; }
export JAVA_HOME="${JAVA_HOME:-$HOME/Library/Caches/jarvis-build/jdk21/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
adb="$ANDROID_HOME/platform-tools/adb"
tools="$ANDROID_HOME/build-tools/37.0.0"
package=com.macedonga.visor.lab
build=app/build
if [[ $# == 1 && $1 == --web-probe ]]; then
    build+=/web-probe
    set -- --project-cache-dir .gradle/web-probe -PwebProbe=true
elif [[ $# != 0 ]]; then
    fail "用法为 app/deploy.sh [--web-probe]"
fi
apk="$build/outputs/apk/release/app-release.apk"

serial="$("$adb" -d get-serialno)" || fail "请连接唯一一台已授权的 USB 手机"
[[ -n "$serial" && "$serial" != unknown ]] || fail "无法确认目标手机"
phone() { "$adb" -s "$serial" "$@"; }
base_apk() {
    phone shell pm path "$package" | tr -d '\r' | sed -n 's/^package:\(.*\/base.apk\)$/\1/p'
}
signer() {
    "$tools/apksigner" verify --print-certs "$1" |
        awk '/certificate SHA-256 digest:/ { print $NF }' | sort -u
}
before="$(base_apk)"
[[ -n "$before" && "$before" != *$'\n'* ]] || fail "找不到唯一的 Jarvis 安装包"
work="$(mktemp -d)"
session=""
cleanup() {
    if [[ -n "$session" ]]; then
        phone shell cmd package install-abandon "$session" >/dev/null 2>&1 ||
            echo "无法清理本次暂存的安装会话 $session" >&2
    fi
    rm -rf "$work"
}
trap cleanup EXIT
phone pull "$before" "$work/installed.apk" >/dev/null 2>&1 || fail "读取已安装包失败"
original="$(signer "$work/installed.apk")"
[[ "$original" =~ ^[[:xdigit:]]{64}$ ]] || fail "无法确认原签名"

(
    unset JARVIS_SEED_URL JARVIS_SEED_TOKEN
    export JARVIS_KEYSTORE="$HOME/.android/jarvis-lab/lab.p12"
    JARVIS_KEYSTORE_PASSWORD="$(tr -d '\r\n' < "$HOME/.android/jarvis-lab/lab.pass")"
    export JARVIS_KEYSTORE_PASSWORD
    JARVIS_KEY_ALIAS="$("$JAVA_HOME/bin/keytool" -J-Duser.language=en -list \
        -keystore "$JARVIS_KEYSTORE" -storetype PKCS12 -storepass:env JARVIS_KEYSTORE_PASSWORD |
        awk -F, '/PrivateKeyEntry/ { print $1 }')"
    [[ -n "$JARVIS_KEY_ALIAS" && "$JARVIS_KEY_ALIAS" != *$'\n'* ]] || fail "需要唯一的签名私钥"
    export JARVIS_KEY_ALIAS
    ./gradlew --no-configuration-cache "$@" :app:assembleRelease
)
# Pin the artifact while another build may replace the Gradle output.
cp "$apk" "$work/candidate.apk"
apk="$work/candidate.apk"
identity="$("$tools/aapt" dump badging "$apk" | sed -n '1p')"
[[ "$identity" == "package: name='$package' "* ]] || fail "应用包名不一致"
candidate="$(signer "$apk")"
[[ "$candidate" == "$original" ]] || fail "签名不一致，已保留原安装"
[[ "$(base_apk)" == "$before" ]] || fail "构建期间手机安装发生变化"
expected="$(shasum -a 256 "$apk" | awk '{print $1}')"
if cmp -s "$work/installed.apk" "$apk"; then
    echo "已安装相同 APK，跳过覆盖。"
    exit 0
fi

# GlassesService posts notification 1 on the live channel throughout a turn.
# InteractionPower also covers a worn, idle lens page. Ignore wake lock history.
jarvis_install_state() {
    local channel
    channel="$(phone shell dumpsys notification --package "$package" | awk -v pkg="$package" '
        /^  Notification List:/ { seen=1; list=1; next }
        /^  [[:alpha:]]/ { list=0 }
        list && /NotificationRecord\(/ && index($0, "pkg=" pkg " ") && / id=1 / {
            if (/Notification\(channel=live[ )]/) busy=1
            if (/Notification\(channel=connection[ )]/) idle=1
        }
        END { if (!seen) exit 1; print busy ? "busy" : (idle ? "idle" : "unknown") }
    ')" || return 1
    if [[ "$channel" == busy ]]; then echo busy; return; fi
    if [[ "$channel" == unknown ]]; then
        # A stopped service has no notification. A running service with an
        # unrecognized notification is not sufficient evidence of idleness.
        phone shell dumpsys activity services "$package" | awk '
            /ACTIVITY MANAGER SERVICES/ { ok=1 }
            /ServiceRecord.*\.connection\.GlassesService[ }]/ { running=1 }
            END { exit !(ok && !running) }
        ' || return 1
    fi
    phone shell dumpsys power | awk '
        /^[[:space:]]*Wake Locks: size=[0-9]+/ { seen=1; active=1; next }
        /^[[:space:]]*$/ { active=0 }
        active && /PARTIAL_WAKE_LOCK.*Jarvis:GlassesInteraction/ { busy=1 }
        END { if (!seen) exit 1; print busy ? "busy" : "idle" }
    '
}

# The APK can take seconds to stream. Do that before checking, then commit
# only after consecutive idle samples, with no build or transfer in between.
size="$(wc -c < "$apk" | tr -d '[:space:]')"
created="$(phone shell -T cmd package install-create -r -S "$size" --pkg "$package")"
[[ "$created" =~ \[([0-9]+)\]$ ]] || fail "未能创建安装会话"
session="${BASH_REMATCH[1]}"
phone shell -T cmd package install-write -S "$size" "$session" base.apk - < "$apk"
idle=0
waiting=false
while :; do
    state="$(jarvis_install_state)" || fail "无法核实 Jarvis 是否正在使用，保留当前版本"
    if [[ "$state" == idle ]]; then
        idle=$((idle + 1))
        if (( idle >= 3 )); then break; fi
    else
        if [[ "$waiting" == false ]]; then echo "眼镜页面或对话正在使用，等待空闲后再安装。"; fi
        waiting=true
        idle=0
    fi
    sleep 1
done
[[ "$(base_apk)" == "$before" ]] || fail "等待期间手机安装发生变化"
phone shell -T cmd package install-commit "$session"
session=""
after="$(base_apk)"
[[ -n "$after" ]] || fail "安装后找不到 Jarvis"
actual="$(phone shell sha256sum "$after" | awk '{print $1}')"
[[ "$actual" == "$expected" ]] || fail "手机安装包与本地产物不一致"
echo "已原签名覆盖安装并核对 APK。请继续检查配对和重连。"
