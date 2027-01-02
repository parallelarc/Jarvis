#!/bin/bash
# Exercise the real deployment script without a device, SDK or signing key.
set -euo pipefail
cd "$(dirname "$0")"
root="$(mktemp -d)"
trap 'rm -rf "$root"' EXIT
export HOME="$root" ANDROID_HOME="$root/sdk" JAVA_HOME="$root/jdk"
export PATH="$root/bin:$PATH"
tools="$ANDROID_HOME/build-tools/37.0.0"
mkdir -p "$root/app" "$tools" "$ANDROID_HOME/platform-tools" "$JAVA_HOME/bin" "$root/.android/jarvis-lab" "$root/bin"
cp deploy.sh "$root/app/"
cd "$root"
touch .android/jarvis-lab/lab.pass
cat > stub <<'STUB'
#!/bin/bash
set -eu
pkg=com.macedonga.visor.lab
case "$(basename "$0")" in
    sleep) exit 0 ;;
    keytool) echo "fake, PrivateKeyEntry,"; exit ;;
    gradlew)
        out=app/build/outputs/apk/release
        mkdir -p "$out"
        printf new > "$out/app-release.apk"
        exit ;;
    aapt) echo "package: name='$pkg' versionCode='1'"; exit ;;
    apksigner) printf 'certificate SHA-256 digest: %064d\n' 1; exit ;;
esac

if [[ "$*" == "-d get-serialno" ]]; then echo fake; exit; fi
[[ "$1 $2" == "-s fake" ]] || exit 1
shift 2
case "$*" in
    "shell pm path $pkg")
        if [[ "$scenario" == replaced && -e staged ]]; then echo package:/changed/base.apk
        else echo package:/original/base.apk; fi ;;
    "pull /original/base.apk "*)
        if [[ "$scenario" == same ]]; then printf new; else printf old; fi > "$3" ;;
    "shell -T cmd package install-create -r -S 3 --pkg $pkg")
        echo "Success: created install session [42]" ;;
    "shell -T cmd package install-write -S 3 42 base.apk -")
        cat > staged
        [[ "$(cat staged)" == new ]]
        echo stage >> events
        if [[ "$scenario" == write_error ]]; then exit 1; fi ;;
    "shell dumpsys notification --package $pkg")
        n=$(wc -l < events | tr -d ' ')
        (( n > 0 && n < 12 )) || exit 1
        state=idle
        case "$scenario:$n" in
            interrupt:2) state=live ;;
            interrupt:4) state=lock ;;
            stopped:*|unknown:*) state=missing ;;
            bad_dump:*) echo "Permission Denial"; exit ;;
        esac
        echo "$state" >> events
        echo '  Notification List:'
        channel=connection
        if [[ "$state" == live ]]; then channel=live; fi
        if [[ "$state" != missing ]]; then
            echo "    NotificationRecord(0x1: pkg=$pkg user=UserHandle{0} id=1 tag=null Notification(channel=$channel shortcut=null))"
        fi
        echo '  Historical notifications:'
        echo "    NotificationRecord(0x2: pkg=$pkg user=UserHandle{0} id=1 tag=null Notification(channel=live shortcut=null))" ;;
    "shell dumpsys activity services $pkg")
        echo 'ACTIVITY MANAGER SERVICES (dumpsys activity services)'
        if [[ "$scenario" != stopped ]]; then echo "  * ServiceRecord{xx u0 $pkg/com.parallelarc.jarvis.connection.GlassesService c:$pkg}"; fi ;;
    "shell dumpsys power")
        if [[ "$scenario" == power_error ]]; then exit 1; fi
        echo 'Wake Locks: size=1'
        if [[ "$(tail -1 events)" == lock ]]; then echo "  PARTIAL_WAKE_LOCK 'Jarvis:GlassesInteraction'"; fi
        echo
        echo "  ACQ PARTIAL_WAKE_LOCK 'Jarvis:GlassesInteraction'" ;;
    "shell -T cmd package install-commit 42") echo commit >> events ;;
    "shell cmd package install-abandon 42") echo abandon >> events ;;
    "shell sha256sum /original/base.apk") shasum -a 256 staged ;;
    *) echo "Unexpected ADB command: $*" >&2; exit 1 ;;
esac
STUB
chmod +x stub
for command in bin/sleep jdk/bin/keytool gradlew "$tools/aapt" "$tools/apksigner" sdk/platform-tools/adb; do
    ln -s "$root/stub" "$command"
done

check_deployment() {
    local scenario="$1" result=success
    export scenario
    : > events
    rm -f staged
    /bin/bash app/deploy.sh > log 2>&1 || result=failed
    if [[ "$result" != "$2" || "$(paste -sd ' ' events)" != "$3" ]]; then
        echo "$scenario: unexpected $result" >&2
        cat log events >&2
        exit 1
    fi
    echo "PASS $scenario"
}
check_deployment interrupt success 'stage idle live idle lock idle idle idle commit'
check_deployment same success ''
check_deployment stopped success 'stage missing missing missing commit'
check_deployment unknown failed 'stage missing abandon'
check_deployment bad_dump failed 'stage abandon'
check_deployment power_error failed 'stage idle abandon'
check_deployment replaced failed 'stage idle idle idle abandon'
check_deployment write_error failed 'stage abandon'
