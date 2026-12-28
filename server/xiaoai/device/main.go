// The speaker routes final transcripts locally and plays text via its own TTS.
package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"strings"
	"time"
)

const (
	instructions = "/tmp/mico_aivs_lab/instruction.log"
	tts          = "/usr/sbin/tts_play.sh"
)

type pairing struct {
	URL    string
	Cert   string
	Secret string
	Prefix string
	Mode   string
}

type utterance struct {
	ID   string `json:"id"`
	Text string `json:"text"`
}

type speaker struct {
	config pairing
	client *http.Client
	say    func(context.Context, string) error
}

func (c pairing) validRoute() bool {
	return (c.Mode == "direct" && c.Prefix == "") || (c.Mode == "" && strings.TrimSpace(c.Prefix) != "")
}

func newSpeaker(c pairing) (*speaker, error) {
	u, err := url.Parse(c.URL)
	roots := x509.NewCertPool()
	if err != nil || u.Scheme != "https" || u.Host == "" || u.Path != "/utterance" ||
		u.User != nil || len(c.Secret) < 32 || !c.validRoute() ||
		!roots.AppendCertsFromPEM([]byte(c.Cert)) {
		return nil, errors.New("invalid speaker pairing")
	}
	client := &http.Client{
		Transport: &http.Transport{
			TLSClientConfig:       &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12},
			ResponseHeaderTimeout: 10 * time.Second,
			DisableKeepAlives:     true,
		},
		Timeout:       6 * time.Minute,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	return &speaker{c, client, play}, nil
}

func play(ctx context.Context, text string) error {
	child, cancel := context.WithTimeout(ctx, 90*time.Second)
	defer cancel()
	return playNative(child, tts, text)
}

func (s *speaker) ask(ctx context.Context, input utterance) error {
	data, err := json.Marshal(input)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, "POST", s.config.URL, bytes.NewReader(data))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+s.config.Secret)
	resp, err := s.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case 409:
		return nil // an already delivered event
	case 429:
		return s.say(ctx, "主对话正在忙，请稍后再问。")
	case 200:
	default:
		return errors.New("gateway unavailable")
	}
	lines := bufio.NewScanner(resp.Body)
	for lines.Scan() {
		if err := ctx.Err(); err != nil {
			return err
		}
		var m struct {
			Say, Error string
			Done       bool
		}
		if json.Unmarshal(lines.Bytes(), &m) != nil {
			return errors.New("invalid reply")
		}
		if m.Error == "busy" {
			return s.say(ctx, "主对话正在忙，请稍后再问。")
		}
		if m.Error != "" {
			return errors.New("turn outcome unknown")
		}
		if m.Done {
			return nil
		}
		if m.Say == "" || len(m.Say) > 2048 {
			return errors.New("invalid sentence")
		}
		if err := s.say(ctx, m.Say); err != nil {
			return err
		}
	}
	return io.ErrUnexpectedEOF
}

func (s *speaker) newRouter(ctx context.Context) *router {
	var cancel context.CancelFunc
	var r *router
	stop := func() {
		if cancel != nil {
			cancel()
			cancel = nil
		}
	}
	r = &router{prefix: s.config.Prefix, stop: stop, send: func(input utterance) {
		turn, closeTurn := context.WithCancel(ctx)
		cancel = closeTurn
		gate := r.gate
		current := *s
		current.say = func(ctx context.Context, text string) error {
			if err := gate.wait(ctx); err != nil {
				return err
			}
			return s.say(ctx, text)
		}
		go func() {
			defer closeTurn()
			if err := current.ask(turn, input); err != nil && turn.Err() == nil {
				_ = current.say(turn, "没有收到完整答复，任务状态未知。")
			}
		}()
	}}
	return r
}

func main() {
	config := flag.String("config", "speaker.json", "path to Jarvis pairing file")
	check := flag.Bool("check", false, "check local prerequisites without speaking or making a request")
	observe := flag.Bool("observe", false, "show direct routing decisions locally without network, transcript output or TTS")
	gate := flag.Bool("quiet-native", false, "temporarily silence native answers on compatible speakers")
	trace := flag.Bool("trace", false, "report timing and categories only")
	flag.Parse()
	if *observe {
		f, err := os.Open(instructions)
		if err != nil {
			fmt.Fprintln(os.Stderr, "recognition events unavailable")
			os.Exit(1)
		}
		f.Close()
		start := time.Now()
		r := router{stop: func() {}, send: func(utterance) {}, report: func(label string) {
			fmt.Printf("%dms %s\n", time.Since(start).Milliseconds(), label)
		}}
		follow(context.Background(), instructions, &r)
		return
	}
	data, err := os.ReadFile(*config)
	var c pairing
	if err != nil || json.Unmarshal(data, &c) != nil {
		fmt.Fprintln(os.Stderr, "cannot load pairing")
		os.Exit(1)
	}
	s, err := newSpeaker(c)
	if err != nil {
		fmt.Fprintln(os.Stderr, "invalid pairing")
		os.Exit(1)
	}
	if _, err = exec.LookPath(tts); err != nil {
		fmt.Fprintln(os.Stderr, "native TTS unavailable")
		os.Exit(1)
	}
	if *check {
		file, e := os.Open(instructions)
		if e != nil {
			fmt.Fprintln(os.Stderr, "recognition events unavailable")
			os.Exit(1)
		}
		file.Close()
		fmt.Println("Local inputs available. No voice or network test performed.")
		return
	}
	ctx := context.Background()
	var report func(string)
	if *trace {
		start := time.Now()
		report = func(label string) { fmt.Fprintf(os.Stderr, "%dms %s\n", time.Since(start).Milliseconds(), label) }
		s.say = func(ctx context.Context, text string) error {
			err := play(ctx, text)
			if err == nil {
				report("player-ok")
			} else if ctx.Err() == nil {
				report("player-failed")
			}
			return err
		}
	}
	r := s.newRouter(ctx)
	r.report = report
	if *gate && c.Mode == "direct" {
		r.quiet = nativeGate
	}
	defer r.cancelTurn()
	follow(ctx, instructions, r)
}
