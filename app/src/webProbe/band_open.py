"""One supervised launch of the lab app using the virtual band, never a blind retry."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import time

RECEIVER = "com.macedonga.visor.lab/com.parallelarc.jarvis.connection.WebProbeReceiver"
ADB = os.getenv("ADB", str(Path.home() / "Library/Android/sdk/platform-tools/adb"))
READY = dict(link="READY", worn="DON", sleep="false", band="true", phase="IDLE",
             hud="IDLE", image="false", cached="false", read="true", reading="false",
             count="1", labIndex="0", appPending="false", devPending="false", saved="true")


def probe(op):
    cmd = [ADB, "shell", "am", "broadcast", "--receiver-foreground",
           "-n", RECEIVER, "--es", "op", op]
    if op == "select":
        cmd += ["--ez", "focusConfirmed", "true"]
    result = subprocess.run(cmd, capture_output=True, text=True, timeout=4, check=True)
    match = re.search(r'Broadcast completed: result=0, data="([^"]+)"', result.stdout)
    if not match:
        raise SystemExit("No lab response")
    return match[1]


def check_ready():
    state = dict(re.findall(r"(\w+)=([\w-]+)", probe("status")))
    invalid = [key for key in READY if state.get(key) != READY[key]]
    if invalid:
        raise SystemExit("Stopped before gesture: " + ", ".join(invalid))


def send(op):
    if probe(op) != "gesture sent":
        raise SystemExit("Stopped at " + op)
    print(time.strftime("%H:%M:%S"), op, "sent", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("apps", "select", "exit", "frame"))
    parser.add_argument("--focus-confirmed", action="store_true",
                        help="Current highlight is Jarvis Lab, verified by sight or mirror.")
    parser.add_argument("--page-confirmed", action="store_true",
                        help="Current page is the lab canvas with no menu.")
    args = parser.parse_args()
    if args.action == "frame":
        # The device serves only the latest keyframe group. Never write video to disk.
        import sys
        data = subprocess.run(
            [ADB, "exec-out", "content", "read", "--uri", "content://com.macedonga.visor.lab.lab.lens/latest"],
            capture_output=True, check=True, timeout=6,
        ).stdout
        if not data or sys.stdout.isatty():
            raise SystemExit("Use an image consumer on stdout and start the lab mirror first")
        p = subprocess.run(
            ["ffmpeg", "-v", "error", "-f", "h264", "-i", "pipe:0", "-c:v", "png",
             "-threads", "1", "-f", "image2pipe", "pipe:1"],
            input=data, capture_output=True, timeout=6,
        )
        offset = p.stdout.rfind(b"\x89PNG\r\n\x1a\n")
        if offset < 0:
            raise SystemExit("No recent decodable frame")
        sys.stdout.buffer.write(p.stdout[offset:])
        return
    check_ready()
    if args.action == "select" and not args.focus_confirmed:
        parser.error("Verify Jarvis Lab is highlighted before selecting")
    if args.action == "exit":
        if not args.page_confirmed:
            parser.error("Check the canvas before sending two Back gestures")
        send("back")
        time.sleep(.34)
        check_ready()
        send("back")
    else:
        send(args.action)


if __name__ == "__main__":
    main()
