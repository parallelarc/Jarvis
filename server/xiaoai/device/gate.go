package main

import (
	"bufio"
	"bytes"
	"context"
	"io"
	"os"
	"os/exec"
	"time"
)

// Keep the mixer lease in a separate process. Closing the pipe, including
// when the client dies, releases it. Do not overwrite a later volume change.
const mixerScript = `
set -eu
readvol() {
    "$1" cget name=mysoftvol | sed -n 's/^  : values=\([0-9][0-9]*,[0-9][0-9]*\)$/\1/p'
}
mixer=$1
old=$(readvol "$mixer")
test -n "$old" && test "$old" != 0,0 || exit 1
restore() {
    now=$(readvol "$mixer")
    if test "$now" = 0,0; then
        "$mixer" -q cset name=mysoftvol "$old"
        test "$(readvol "$mixer")" = "$old"
    fi
}
trap restore EXIT
trap 'exit 1' HUP INT TERM
"$mixer" -q cset name=mysoftvol 0,0
test "$(readvol "$mixer")" = 0,0
echo ready
read -r -t 18 release || :
`

type volumeGate struct {
	done    chan struct{}
	release chan struct{}
}

func (g *volumeGate) stop() {
	if g == nil {
		return
	}
	select {
	case <-g.done:
		return
	case g.release <- struct{}{}:
	}
	<-g.done
}

func (g *volumeGate) wait(ctx context.Context) error {
	if g == nil {
		return nil
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-g.done:
		return ctx.Err()
	}
}

func muteUntilFinish(mixer, log string, report func(string)) *volumeGate {
	var cursor tail
	cursor.poll(log, func([]byte) {})
	if cursor.previous == nil {
		return nil
	}
	cmd := exec.Command("/bin/sh", "-c", mixerScript, "jarvis-volume", mixer)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		stdin.Close()
		return nil
	}
	if err = cmd.Start(); err != nil {
		stdin.Close()
		stdout.Close()
		return nil
	}
	if line, _ := bufio.NewReader(stdout).ReadString('\n'); line != "ready\n" {
		stdin.Close()
		cmd.Wait()
		return nil
	}
	g := &volumeGate{make(chan struct{}), make(chan struct{})}
	go g.follow(cmd, stdin, &cursor, log, report)
	return g
}

func (g *volumeGate) follow(cmd *exec.Cmd, stdin io.WriteCloser, cursor *tail, log string, report func(string)) {
	defer close(g.done)
	exited := make(chan error, 1)
	go func() { exited <- cmd.Wait() }()
	defer stdin.Close()
	tick := time.NewTicker(40 * time.Millisecond)
	defer tick.Stop()
	deadline := time.NewTimer(4 * time.Second)
	defer deadline.Stop()
	started, finished := false, false
	release := func() {
		stdin.Close()
		if err := <-exited; err != nil {
			report("restore-failed")
		} else {
			report("released")
		}
	}
	for {
		select {
		case <-g.release:
			release()
			return
		case <-deadline.C:
			report("gate-timeout")
			release()
			return
		case <-exited:
			report("guard-exit")
			return
		case <-tick.C:
			cursor.poll(log, func(line []byte) {
				if !started && bytes.Contains(line, []byte("mico_aivs_lab")) && bytes.Contains(line, []byte("tts_start")) {
					started = true
					deadline.Reset(12 * time.Second)
					report("native-start")
				}
				if bytes.Contains(line, []byte("mipns-xiaomi")) && bytes.Contains(line, []byte("mipns_speech_local_tts_finish")) {
					finished = true
				}
			})
			if finished {
				report("native-end")
				release()
				return
			}
		}
	}
}

func nativeGate(report func(string)) *volumeGate {
	if _, err := os.Stat("/tmp/mipns/mute"); !os.IsNotExist(err) {
		return nil
	}
	return muteUntilFinish("/usr/bin/amixer", "/tmp/log/messages", report)
}
