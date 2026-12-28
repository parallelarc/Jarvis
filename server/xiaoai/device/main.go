// The speaker only forwards addressed, final transcripts and plays text via its own TTS.
package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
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
}

type utterance struct {
	ID   string `json:"id"`
	Text string `json:"text"`
}

func recognize(line []byte, prefix string) (utterance, bool) {
	var event struct {
		Header struct {
			Namespace, Name, ID string
		}
		Payload struct {
			Final   bool `json:"is_final"`
			Results []struct{ Text string }
		}
	}
	if json.Unmarshal(line, &event) != nil || event.Header.Namespace != "SpeechRecognizer" ||
		event.Header.Name != "RecognizeResult" || !event.Payload.Final || len(event.Payload.Results) == 0 {
		return utterance{}, false
	}
	text := strings.TrimSpace(event.Payload.Results[0].Text)
	text = strings.TrimLeft(strings.TrimPrefix(text, "小爱同学"), "，,、 ")
	if prefix == "" || !strings.HasPrefix(text, prefix) || len(text) > 8192 {
		return utterance{}, false
	}
	question := strings.TrimLeft(strings.TrimPrefix(text, prefix), " \t，,。！？、：:")
	if question == "" {
		return utterance{}, false
	}
	var id [16]byte
	if event.Header.ID != "" {
		sum := sha256.Sum256([]byte(event.Header.ID))
		copy(id[:], sum[:16])
	} else if _, err := rand.Read(id[:]); err != nil {
		return utterance{}, false
	}
	return utterance{hex.EncodeToString(id[:]), text}, true
}

type speaker struct {
	config pairing
	client *http.Client
	say    func(context.Context, string) error
}

func newSpeaker(c pairing) (*speaker, error) {
	u, err := url.Parse(c.URL)
	roots := x509.NewCertPool()
	if err != nil || u.Scheme != "https" || u.Host == "" || u.Path != "/utterance" ||
		u.User != nil || len(c.Secret) < 32 || strings.TrimSpace(c.Prefix) == "" ||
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
	// No shell evaluation, dynamic commands or remote choice of executable.
	child, cancel := context.WithTimeout(ctx, 90*time.Second)
	defer cancel()
	return exec.CommandContext(child, tts, text).Run()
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

func (s *speaker) run(ctx context.Context, file string) {
	var cancel context.CancelFunc
	var last string
	var when time.Time
	defer func() {
		if cancel != nil {
			cancel()
		}
	}()
	follow(ctx, file, func(line []byte) {
		input, ok := recognize(line, s.config.Prefix)
		if !ok || (last == input.ID && time.Since(when) < time.Minute) {
			return
		}
		last, when = input.ID, time.Now()
		if cancel != nil {
			cancel()
		}
		if strings.Trim(strings.TrimPrefix(input.Text, s.config.Prefix), " ，,。！？、：:") == "停止播报" {
			return
		}
		var turn context.Context
		turn, cancel = context.WithCancel(ctx)
		go func() {
			if err := s.ask(turn, input); err != nil && turn.Err() == nil {
				_ = s.say(turn, "没有收到完整答复，任务状态未知。")
			}
		}()
	})
}

func main() {
	config := flag.String("config", "speaker.json", "path to Jarvis pairing file")
	check := flag.Bool("check", false, "check local prerequisites without speaking or making a request")
	flag.Parse()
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
	s.run(context.Background(), instructions)
}
