package main

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"math"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	tcpPort       = 47293
	udpPort       = 47294
	monitorName   = "HYPERDESK"
	pktVideo      = 0x01
	pktTouch      = 0x02
	pktConfig     = 0x03
	pktPing       = 0x04
	actDown       = 0
	actMove       = 1
	actUp         = 2
	actRightClick = 3
	actScroll     = 4
	actMoveWin    = 5
	actDisconnect = 6
)

type hyprMonitor struct {
	Name   string  `json:"name"`
	Width  int     `json:"width"`
	Height int     `json:"height"`
	X      int     `json:"x"`
	Y      int     `json:"y"`
	Scale  float64 `json:"scale"`
}

type DeskServer struct {
	mu       sync.Mutex
	clients  map[*Client]bool
	mon      hyprMonitor
	monAlive bool
	wfCmd    *exec.Cmd
	wfCancel func()
	spsBuf   []byte
	ppsBuf   []byte
	mouse    *VirtualMouse
	hyprSock string
}

type Client struct {
	conn net.Conn
	wmu  sync.Mutex
	addr string
}

func (c *Client) sendFrame(pktType byte, payload []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	_ = c.conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
	var hdr [5]byte
	hdr[0] = pktType
	binary.BigEndian.PutUint32(hdr[1:5], uint32(len(payload)))
	if _, err := c.conn.Write(hdr[:]); err != nil {
		return err
	}
	if len(payload) > 0 {
		if _, err := c.conn.Write(payload); err != nil {
			return err
		}
	}
	return nil
}

func detectHyprRuntime() (sig string, sockPath string, waylandDisp string) {
	rdir := os.Getenv("XDG_RUNTIME_DIR")
	if rdir == "" {
		rdir = fmt.Sprintf("/run/user/%d", os.Getuid())
	}
	// Always prefer the newest live Hyprland socket in XDG_RUNTIME_DIR/hypr/
	matches, _ := filepath.Glob(filepath.Join(rdir, "hypr", "*", ".socket.sock"))
	var newestTime time.Time
	for _, m := range matches {
		if fi, err := os.Stat(m); err == nil {
			if fi.ModTime().After(newestTime) {
				newestTime = fi.ModTime()
				sockPath = m
				sig = filepath.Base(filepath.Dir(m))
			}
		}
	}
	if sig == "" {
		sig = os.Getenv("HYPRLAND_INSTANCE_SIGNATURE")
		if sig != "" {
			sockPath = filepath.Join(rdir, "hypr", sig, ".socket.sock")
		}
	}

	// Find active Wayland display socket (wayland-1, wayland-0, ...)
	waylandDisp = os.Getenv("WAYLAND_DISPLAY")
	if waylandDisp == "" || !fileExists(filepath.Join(rdir, waylandDisp)) {
		wMatches, _ := filepath.Glob(filepath.Join(rdir, "wayland-*"))
		var wNewest time.Time
		for _, w := range wMatches {
			base := filepath.Base(w)
			if strings.HasSuffix(base, ".lock") {
				continue
			}
			if fi, err := os.Stat(w); err == nil {
				if fi.ModTime().After(wNewest) {
					wNewest = fi.ModTime()
					waylandDisp = base
				}
			}
		}
	}
	return sig, sockPath, waylandDisp
}

func fileExists(p string) bool {
	_, err := os.Stat(p)
	return err == nil
}

func hyprExecEnv() []string {
	sig, _, wdisp := detectHyprRuntime()
	rdir := os.Getenv("XDG_RUNTIME_DIR")
	if rdir == "" {
		rdir = fmt.Sprintf("/run/user/%d", os.Getuid())
	}
	env := os.Environ()
	out := make([]string, 0, len(env)+3)
	for _, kv := range env {
		if strings.HasPrefix(kv, "HYPRLAND_INSTANCE_SIGNATURE=") ||
			strings.HasPrefix(kv, "WAYLAND_DISPLAY=") ||
			strings.HasPrefix(kv, "XDG_RUNTIME_DIR=") {
			continue
		}
		out = append(out, kv)
	}
	out = append(out, "XDG_RUNTIME_DIR="+rdir)
	if sig != "" {
		out = append(out, "HYPRLAND_INSTANCE_SIGNATURE="+sig)
	}
	if wdisp != "" {
		out = append(out, "WAYLAND_DISPLAY="+wdisp)
	}
	return out
}

func hyprCmd(args ...string) *exec.Cmd {
	c := exec.Command("hyprctl", args...)
	c.Env = hyprExecEnv()
	return c
}

func (s *DeskServer) hyprDispatch(cmd string) {
	_, sock, _ := detectHyprRuntime()
	if sock != "" {
		conn, err := net.DialTimeout("unix", sock, 150*time.Millisecond)
		if err == nil {
			_, _ = conn.Write([]byte(cmd))
			_ = conn.Close()
			return
		}
	}
	parts := strings.Fields(cmd)
	if len(parts) > 0 {
		_ = hyprCmd(parts...).Run()
	}
}

func (s *DeskServer) queryHyperdeskMonitor() (hyprMonitor, bool) {
	out, err := hyprCmd("monitors", "-j").Output()
	if err != nil {
		return hyprMonitor{}, false
	}
	var mons []hyprMonitor
	if err := json.Unmarshal(out, &mons); err != nil {
		return hyprMonitor{}, false
	}
	for _, m := range mons {
		if m.Name == monitorName {
			return m, true
		}
	}
	return hyprMonitor{}, false
}

func (s *DeskServer) ensureMonitorAndStream() error {
	s.mu.Lock()
	defer s.mu.Unlock()

	m, ok := s.queryHyperdeskMonitor()
	if !ok {
		log.Printf("[hyperdeskd] creating headless Hyprland output %s", monitorName)
		if out, err := hyprCmd("output", "create", "headless", monitorName).CombinedOutput(); err != nil {
			return fmt.Errorf("create headless output: %v (%s)", err, strings.TrimSpace(string(out)))
		}
		time.Sleep(280 * time.Millisecond)
		m, ok = s.queryHyperdeskMonitor()
		if !ok {
			return fmt.Errorf("headless monitor %s did not appear", monitorName)
		}
	}
	s.mon = m
	s.monAlive = true
	log.Printf("[hyperdeskd] output %s ready: %dx%d at (%d,%d)", m.Name, m.Width, m.Height, m.X, m.Y)

	if s.wfCmd == nil {
		s.startRecorderLocked()
	}
	return nil
}

func (s *DeskServer) teardownIfIdle() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.clients) > 0 {
		return
	}
	s.stopRecorderLocked()
	if _, ok := s.queryHyperdeskMonitor(); ok {
		log.Printf("[hyperdeskd] removing headless output %s", monitorName)
		_ = hyprCmd("output", "remove", monitorName).Run()
	}
	s.monAlive = false
}

func (s *DeskServer) forceStop() {
	s.mu.Lock()
	for c := range s.clients {
		_ = c.conn.Close()
		delete(s.clients, c)
	}
	s.stopRecorderLocked()
	if _, ok := s.queryHyperdeskMonitor(); ok {
		log.Printf("[hyperdeskd] removing headless output %s", monitorName)
		_ = hyprCmd("output", "remove", monitorName).Run()
	}
	s.monAlive = false
	s.mu.Unlock()
}

func (s *DeskServer) stopRecorderLocked() {
	if s.wfCancel != nil {
		s.wfCancel()
		s.wfCancel = nil
	}
	if s.wfCmd != nil && s.wfCmd.Process != nil {
		_ = s.wfCmd.Process.Signal(syscall.SIGINT)
		done := make(chan struct{})
		cmd := s.wfCmd
		go func() {
			_ = cmd.Wait()
			close(done)
		}()
		select {
		case <-done:
		case <-time.After(700 * time.Millisecond):
			_ = cmd.Process.Kill()
		}
	}
	s.wfCmd = nil
	s.spsBuf = nil
	s.ppsBuf = nil
}

func (s *DeskServer) startRecorderLocked() {
	cmd := exec.Command(
		"wf-recorder",
		"-y", "-D",
		"-o", monitorName,
		"-r", "60",
		"--no-dmabuf",
		"-x", "yuv420p",
		"-c", "libx264",
		"-p", "preset=ultrafast",
		"-p", "tune=zerolatency",
		"-p", "profile=high",
		"-p", "bframes=0",
		"-p", "crf=20",
		"-p", "x264-params=aud=1:keyint=60:min-keyint=60:scenecut=0:repeat-headers=1:annexb=1:sliced-threads=1:threads=6:sync-lookahead=0:rc-lookahead=0:bframes=0:vbv-maxrate=14000:vbv-bufsize=3500:colorprim=bt709:transfer=bt709:colormatrix=bt709",
		"-m", "h264",
		"-f", "/dev/stdout",
	)
	cmd.Env = hyprExecEnv()
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		log.Printf("[hyperdeskd] stdout pipe err: %v", err)
		return
	}
	cmd.Stderr = io.Discard
	if err := cmd.Start(); err != nil {
		log.Printf("[hyperdeskd] wf-recorder start err: %v", err)
		return
	}
	s.wfCmd = cmd
	stopCh := make(chan struct{})
	s.wfCancel = func() {
		select {
		case <-stopCh:
		default:
			close(stopCh)
		}
	}

	go s.streamAnnexB(stdout, stopCh)
}

var startCode4 = []byte{0x00, 0x00, 0x00, 0x01}

// findStartCode finds the earliest Annex-B start code (00 00 00 01 or 00 00 01) in b[from:].
// Returns (index, startCodeLen) or (-1, 0) if none found.
func findStartCode(b []byte, from int) (int, int) {
	n := len(b)
	for i := from; i+2 < n; i++ {
		if b[i] == 0x00 && b[i+1] == 0x00 {
			if b[i+2] == 0x01 {
				return i, 3
			}
			if i+3 < n && b[i+2] == 0x00 && b[i+3] == 0x01 {
				return i, 4
			}
		}
	}
	return -1, 0
}

func (s *DeskServer) streamAnnexB(r io.Reader, stopCh <-chan struct{}) {
	buf := make([]byte, 64*1024)
	var acc bytes.Buffer
	var frameBuf bytes.Buffer

	flushFrame := func() {
		if frameBuf.Len() == 0 {
			return
		}
		au := make([]byte, frameBuf.Len())
		copy(au, frameBuf.Bytes())
		frameBuf.Reset()
		s.broadcastVideoPacket(au, false)
	}

	for {
		select {
		case <-stopCh:
			return
		default:
		}
		n, err := r.Read(buf)
		if n > 0 {
			acc.Write(buf[:n])
			data := acc.Bytes()
			pos, scLen := findStartCode(data, 0)
			if pos < 0 {
				if acc.Len() > 2*1024*1024 {
					acc.Reset()
				}
				continue
			}
			for {
				nextPos, nextScLen := findStartCode(data, pos+scLen)
				if nextPos < 0 {
					break
				}
				nalBody := data[pos+scLen : nextPos]
				if len(nalBody) > 0 {
					nalType := nalBody[0] & 0x1F
					switch nalType {
					case 9: // AUD (Access Unit Delimiter) -> complete frame boundary!
						flushFrame()
					case 6: // SEI metadata -> skip
					case 7, 8: // SPS / PPS -> flush previous frame, cache & emit standalone config NAL
						flushFrame()
						nal := make([]byte, 4+len(nalBody))
						copy(nal[0:4], startCode4)
						copy(nal[4:], nalBody)
						s.broadcastVideoPacket(nal, true)
					case 1, 5: // P-slice or IDR-slice -> combine all slices of this frame into 1 complete Access Unit!
						frameBuf.Write(startCode4)
						frameBuf.Write(nalBody)
					}
				}
				pos = nextPos
				scLen = nextScLen
			}
			if pos > 0 {
				rem := make([]byte, len(data)-pos)
				copy(rem, data[pos:])
				acc.Reset()
				acc.Write(rem)
			}
		}
		if err != nil {
			if err != io.EOF {
				log.Printf("[hyperdeskd] stream read ended: %v", err)
			}
			return
		}
	}
}

func (s *DeskServer) broadcastVideoPacket(pkt []byte, isConfig bool) {
	if len(pkt) < 5 {
		return
	}
	nalType := pkt[4] & 0x1F

	s.mu.Lock()
	if isConfig {
		if nalType == 7 {
			s.spsBuf = append([]byte(nil), pkt...)
		} else if nalType == 8 {
			s.ppsBuf = append([]byte(nil), pkt...)
		}
	}
	clients := make([]*Client, 0, len(s.clients))
	for c := range s.clients {
		clients = append(clients, c)
	}
	s.mu.Unlock()

	for _, c := range clients {
		if err := c.sendFrame(pktVideo, pkt); err != nil {
			_ = c.conn.Close()
		}
	}
}

func (s *DeskServer) handleClient(conn net.Conn) {
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		_ = tc.SetKeepAlive(true)
		_ = tc.SetKeepAlivePeriod(5 * time.Second)
	}
	client := &Client{conn: conn, addr: conn.RemoteAddr().String()}
	log.Printf("[hyperdeskd] Sidecar phone connected: %s", client.addr)

	if err := s.ensureMonitorAndStream(); err != nil {
		log.Printf("[hyperdeskd] failed ensuring monitor: %v", err)
		_ = conn.Close()
		return
	}

	s.mu.Lock()
	s.clients[client] = true
	mon := s.mon
	sps := append([]byte(nil), s.spsBuf...)
	pps := append([]byte(nil), s.ppsBuf...)
	s.mu.Unlock()

	// Send monitor dimensions config packet
	var cfg [8]byte
	binary.BigEndian.PutUint32(cfg[0:4], uint32(mon.Width))
	binary.BigEndian.PutUint32(cfg[4:8], uint32(mon.Height))
	_ = client.sendFrame(pktConfig, cfg[:])
	if len(sps) > 0 {
		_ = client.sendFrame(pktVideo, sps)
	}
	if len(pps) > 0 {
		_ = client.sendFrame(pktVideo, pps)
	}

	defer func() {
		log.Printf("[hyperdeskd] Sidecar phone disconnected: %s", client.addr)
		_ = conn.Close()
		s.mu.Lock()
		delete(s.clients, client)
		s.mu.Unlock()
		if s.mouse != nil {
			s.mouse.LeftUp()
		}
		// Give 2s grace period before tearing down virtual monitor in case of instant reconnect
		time.AfterFunc(2*time.Second, s.teardownIfIdle)
	}()

	// Read incoming touch / control frames from phone
	reader := bufio.NewReader(conn)
	var hdr [5]byte
	for {
		if _, err := io.ReadFull(reader, hdr[:]); err != nil {
			return
		}
		pktType := hdr[0]
		plen := binary.BigEndian.Uint32(hdr[1:5])
		if plen > 65536 {
			return
		}
		var payload []byte
		if plen > 0 {
			payload = make([]byte, plen)
			if _, err := io.ReadFull(reader, payload); err != nil {
				return
			}
		}
		if pktType == pktPing {
			_ = client.sendFrame(pktPing, payload)
			continue
		}
		if pktType == pktTouch && len(payload) >= 13 {
			action := payload[0]
			nx := math.Float32frombits(binary.BigEndian.Uint32(payload[1:5]))
			ny := math.Float32frombits(binary.BigEndian.Uint32(payload[5:9]))
			dy := math.Float32frombits(binary.BigEndian.Uint32(payload[9:13]))
			s.handleTouch(action, nx, ny, dy)
		}
	}
}

func (s *DeskServer) handleTouch(action byte, nx, ny, dy float32) {
	if action == actMoveWin {
		s.hyprDispatch("dispatch movewindow mon:" + monitorName)
		return
	}
	if action == actDisconnect {
		go s.forceStop()
		return
	}

	s.mu.Lock()
	mon := s.mon
	s.mu.Unlock()
	if mon.Width <= 0 || mon.Height <= 0 {
		return
	}
	if nx < 0 {
		nx = 0
	} else if nx > 1 {
		nx = 1
	}
	if ny < 0 {
		ny = 0
	} else if ny > 1 {
		ny = 1
	}
	gx := mon.X + int(math.Round(float64(nx)*float64(mon.Width-1)))
	gy := mon.Y + int(math.Round(float64(ny)*float64(mon.Height-1)))

	s.hyprDispatch(fmt.Sprintf("dispatch movecursor %d %d", gx, gy))

	switch action {
	case actDown:
		if s.mouse != nil {
			s.mouse.LeftDown()
		}
	case actMove:
		// cursor already moved
	case actUp:
		if s.mouse != nil {
			s.mouse.LeftUp()
		}
	case actRightClick:
		if s.mouse != nil {
			s.mouse.RightClick()
		}
	case actScroll:
		if s.mouse != nil {
			steps := int32(math.Round(float64(dy)))
			if steps != 0 {
				s.mouse.Scroll(steps)
			}
		}
	}
}

func (s *DeskServer) startUnixControl() {
	rdir := os.Getenv("XDG_RUNTIME_DIR")
	if rdir == "" {
		rdir = fmt.Sprintf("/run/user/%d", os.Getuid())
	}
	sockPath := filepath.Join(rdir, "hyperdeskd.sock")
	_ = os.Remove(sockPath)
	ln, err := net.Listen("unix", sockPath)
	if err != nil {
		log.Printf("[hyperdeskd] unix sock err: %v", err)
		return
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				line, _ := bufio.NewReader(conn).ReadString('\n')
				cmd := strings.TrimSpace(line)
				switch cmd {
				case "start":
					if err := s.ensureMonitorAndStream(); err != nil {
						_, _ = conn.Write([]byte("ERR:" + err.Error() + "\n"))
					} else {
						_, _ = conn.Write([]byte("OK\n"))
					}
				case "stop":
					s.forceStop()
					_, _ = conn.Write([]byte("OK\n"))
				case "move_win":
					s.hyprDispatch("dispatch movewindow mon:" + monitorName)
					_, _ = conn.Write([]byte("OK\n"))
				default:
					s.mu.Lock()
					st := map[string]any{
						"active":  s.monAlive,
						"clients": len(s.clients),
						"width":   s.mon.Width,
						"height":  s.mon.Height,
					}
					s.mu.Unlock()
					b, _ := json.Marshal(st)
					_, _ = conn.Write(append(b, '\n'))
				}
			}(c)
		}
	}()
}

func startUDPBeacon() {
	host, _ := os.Hostname()
	msg := fmt.Sprintf("HYPERDESK|%s|%d", host, tcpPort)
	go func() {
		addr, err := net.ResolveUDPAddr("udp4", fmt.Sprintf("255.255.255.255:%d", udpPort))
		if err != nil {
			return
		}
		for {
			conn, err := net.DialUDP("udp4", nil, addr)
			if err == nil {
				_, _ = conn.Write([]byte(msg))
				_ = conn.Close()
			}
			time.Sleep(2500 * time.Millisecond)
		}
	}()
}

func main() {
	mouse, err := OpenVirtualMouse()
	if err != nil {
		log.Printf("[hyperdeskd] WARN uinput unavailable (%v) — cursor move still works", err)
	} else {
		defer mouse.Close()
	}

	srv := &DeskServer{
		clients: make(map[*Client]bool),
		mouse:   mouse,
	}
	srv.startUnixControl()
	startUDPBeacon()

	ln, err := net.Listen("tcp", fmt.Sprintf("0.0.0.0:%d", tcpPort))
	if err != nil {
		log.Fatalf("[hyperdeskd] listen :%d failed: %v", tcpPort, err)
	}
	log.Printf("[hyperdeskd] Sidecar server listening on :%d (UDP beacon :%d)", tcpPort, udpPort)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		<-sigCh
		srv.forceStop()
		os.Exit(0)
	}()

	for {
		conn, err := ln.Accept()
		if err != nil {
			continue
		}
		go srv.handleClient(conn)
	}
}
