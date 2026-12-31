package main

import (
	"bytes"
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"syscall"
)

// Some speaker images ship a shell fragment without a shebang. Its last
// conditional reports the previous media state, not the player's exit status.
// Only the fixed firmware command is sourced. The speech stays in argv.
const nativeFragment = `
jarvis_player_rc=1
miplayer() {
    [ "$#" -eq 2 ] && [ "$1" = "-f" ] && [ -s "$2" ] || return 1
    command miplayer "$@"
    jarvis_player_rc=$?
    return "$jarvis_player_rc"
}
. "$0"
exit "$jarvis_player_rc"
`

func playNative(ctx context.Context, script, text string) error {
	src, err := os.ReadFile(script)
	if err != nil {
		return err
	}
	cmd := exec.CommandContext(ctx, script, text)
	if !bytes.HasPrefix(src, []byte("#!")) && bytes.Contains(src, []byte("ubus call mibrain text_to_speech")) &&
		bytes.Contains(src, []byte("miplayer -f $_path")) {
		// The script interpolates its first argument into an existing JSON string.
		quoted, err := json.Marshal(text)
		if err != nil {
			return err
		}
		cmd = exec.CommandContext(ctx, "/bin/sh", "-c", nativeFragment, script, string(quoted[1:len(quoted)-1]))
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return os.ErrProcessDone
		}
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	return cmd.Run()
}
