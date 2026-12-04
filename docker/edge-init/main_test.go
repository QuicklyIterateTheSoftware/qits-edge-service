package main

import (
	"net"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestParseArgs(t *testing.T) {
	wg, cmd, err := parseArgs([]string{"--wireguard", "--", "/work/edge", "-Da=b"})
	if err != nil || !wg || !reflect.DeepEqual(cmd, []string{"/work/edge", "-Da=b"}) {
		t.Fatalf("got %v %v %v", wg, cmd, err)
	}
	wg, cmd, err = parseArgs([]string{"--", "/work/edge", "--wireguard"})
	if err != nil || wg || !reflect.DeepEqual(cmd, []string{"/work/edge", "--wireguard"}) {
		t.Fatalf("an option after -- belongs to the command: %v %v %v", wg, cmd, err)
	}
	for _, bad := range [][]string{{}, {"--"}, {"--wireguard"}, {"--nope", "--", "x"}, {"/work/edge"}} {
		if _, _, err := parseArgs(bad); err == nil {
			t.Errorf("%q: want an error", bad)
		}
	}
}

func TestParseAddress(t *testing.T) {
	ip, mask, err := parseAddress(" 100.96.0.1/24 ")
	if err != nil || ip != [4]byte{100, 96, 0, 1} || mask != [4]byte{255, 255, 255, 0} {
		t.Fatalf("got %v %v %v", ip, mask, err)
	}
	ip, mask, err = parseAddress("10.1.2.3/20")
	if err != nil || ip != [4]byte{10, 1, 2, 3} || mask != [4]byte{255, 255, 240, 0} {
		t.Fatalf("got %v %v %v", ip, mask, err)
	}
	for _, bad := range []string{"", "100.96.0.1", "fd00::1/64", "100.96.0.1/33", "wg0"} {
		if _, _, err := parseAddress(bad); err == nil {
			t.Errorf("%q: want an error", bad)
		}
	}
}

func TestParseMTU(t *testing.T) {
	if mtu, err := parseMTU("1380"); err != nil || mtu != 1380 {
		t.Fatalf("got %v %v", mtu, err)
	}
	for _, bad := range []string{"", "abc", "575", "65536", "-1"} {
		if _, err := parseMTU(bad); err == nil {
			t.Errorf("%q: want an error", bad)
		}
	}
}

// shortDir is a temp directory whose socket paths stay under the 108-byte unix limit.
func shortDir(t *testing.T) string {
	dir, err := os.MkdirTemp("", "wg")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	return dir
}

func TestOpenUapi(t *testing.T) {
	path := filepath.Join(shortDir(t), "run", "wg0.sock")
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte("stale"), 0o644); err != nil {
		t.Fatal(err)
	}
	f, err := openUapi(path, os.Getuid(), os.Getgid())
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		t.Fatalf("mode %v, want a socket with 0600", info.Mode())
	}
	listener, err := net.FileListener(f)
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	accepted := make(chan error, 1)
	go func() {
		conn, err := listener.Accept()
		if err == nil {
			conn.Close()
		}
		accepted <- err
	}()
	conn, err := net.Dial("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
	select {
	case err := <-accepted:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("the handed-over socket did not accept")
	}
}

// fakeUapi answers one UAPI request on a socket in a short temp dir with reply.
func fakeUapi(t *testing.T, reply string) string {
	path := filepath.Join(shortDir(t), "wg0.sock")
	listener, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		var request []byte
		buf := make([]byte, 64)
		for !strings.HasSuffix(string(request), "\n\n") {
			n, err := conn.Read(buf)
			if err != nil {
				return
			}
			request = append(request, buf[:n]...)
		}
		if string(request) == "get=1\n\n" {
			conn.Write([]byte(reply))
		}
	}()
	return path
}

func TestUapiAlive(t *testing.T) {
	if err := uapiAlive(fakeUapi(t, "listen_port=1\nerrno=0\n\n")); err != nil {
		t.Fatal(err)
	}
	for _, reply := range []string{"errno=1\n\n", "listen_port=1\n\n", "errno=0\n"} {
		if err := uapiAlive(fakeUapi(t, reply)); err == nil {
			t.Errorf("%q: want an error", reply)
		}
	}
	if err := uapiAlive(filepath.Join(shortDir(t), "missing.sock")); err == nil {
		t.Error("a missing socket: want an error")
	}
}

func TestWireguardCommand(t *testing.T) {
	t.Setenv("LOG_LEVEL", "")
	f, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	defer w.Close()
	start := wireguardCommand(f)
	if len(start.ExtraFiles) != 2 || start.ExtraFiles[0] != nil || start.ExtraFiles[1] != f {
		t.Fatalf("ExtraFiles %v: the socket must sit at fd 4, the number wireguard-go's parent hands its child", start.ExtraFiles)
	}
	if !slices.Contains(start.Env, "WG_UAPI_FD=4") || !slices.Contains(start.Env, "LOG_LEVEL=error") {
		t.Fatalf("env %v", start.Env)
	}
}
