//go:build linux

package roottun

import (
	"bufio"
	"encoding/json"
	"fmt"
	"net"
	"net/netip"
	"os"
	"reflect"
	"testing"
	"time"

	tun "github.com/metacubex/sing-tun"
	"github.com/metacubex/sing/common/ranges"
)

func TestBuildOptionsExcludesOwnerAndSplitsFamilies(t *testing.T) {
	options, err := buildOptions(StartParams{
		Inet4Address:        []string{"198.18.0.1/30"},
		Inet6Address:        []string{"fdfe:dcba:9876::1/126"},
		RouteAddress:        []string{"0.0.0.0/1", "::/1"},
		RouteExcludeAddress: []string{"192.168.0.0/16"},
		StrictRoute:         true,
		IncludePackage:      []string{"com.example"},
	}, 10123)
	if err != nil {
		t.Fatal(err)
	}
	if !options.AutoRoute || options.IPRoute2TableIndex != TableIndex || options.IPRoute2RuleIndex != RuleIndex {
		t.Fatalf("route settings: %+v", options)
	}
	if want := []ranges.Range[uint32]{ranges.NewSingle[uint32](10123)}; !reflect.DeepEqual(options.ExcludeUID, want) {
		t.Fatalf("ExcludeUID = %v, want %v", options.ExcludeUID, want)
	}
	if len(options.Inet4RouteAddress) != 1 || len(options.Inet6RouteAddress) != 1 {
		t.Fatalf("routes: %v %v", options.Inet4RouteAddress, options.Inet6RouteAddress)
	}
	if options.Inet4RouteExcludeAddress[0] != netip.MustParsePrefix("192.168.0.0/16") {
		t.Fatalf("exclude: %v", options.Inet4RouteExcludeAddress)
	}
	if options.MTU != 9000 || !options.StrictRoute || options.DNSMode != tun.DNSModeDisabled {
		t.Fatalf("options: %+v", options)
	}
}

func TestBuildOptionsDropsIPv6RoutesWithoutAnIPv6Address(t *testing.T) {
	options, err := buildOptions(StartParams{
		Inet4Address: []string{"198.18.0.1/30"},
		RouteAddress: []string{"0.0.0.0/0", "::/0"},
	}, 1)
	if err != nil {
		t.Fatal(err)
	}
	if len(options.Inet6RouteAddress) != 0 || len(options.Inet6Address) != 0 {
		t.Fatalf("IPv6 leaked into options: %+v", options)
	}
}

func TestBuildOptionsLeavesOutAFamilyWithNoRoutes(t *testing.T) {
	options, err := buildOptions(StartParams{
		Inet4Address: []string{"198.18.0.1/30"},
		Inet6Address: []string{"fdfe:dcba:9876::1/126"},
		RouteAddress: []string{"10.0.0.0/8"},
	}, 1)
	if err != nil {
		t.Fatal(err)
	}
	if len(options.Inet6Address) != 0 || len(options.Inet4Address) != 1 {
		t.Fatalf("families: %v %v", options.Inet4Address, options.Inet6Address)
	}
}

func TestBuildOptionsRejectsBadInput(t *testing.T) {
	for _, params := range []StartParams{
		{},
		{Inet4Address: []string{"198.18.0.1"}},
		{Inet4Address: []string{"198.18.0.1/30"}, RouteAddress: []string{"nope"}},
	} {
		if _, err := buildOptions(params, 1); err == nil {
			t.Fatalf("accepted %+v", params)
		}
	}
}

func TestNativeTunKeepsItsDescriptorField(t *testing.T) {
	field, ok := reflect.TypeOf(tun.NativeTun{}).FieldByName("tunFd")
	if !ok || field.Type.Kind() != reflect.Int {
		t.Fatal("sing-tun's NativeTun no longer has an int tunFd; update deviceFd")
	}
}

func TestDeviceFdRejectsOtherTypes(t *testing.T) {
	if _, err := deviceFd(nil); err == nil {
		t.Fatal("accepted a nil device")
	}
}

func TestLookupUidRejectsBadInput(t *testing.T) {
	if uid := lookupUid(UidParams{Network: "tcp", Source: "bad"}); uid != -1 {
		t.Fatalf("uid = %d", uid)
	}
	if uid := lookupUid(UidParams{Network: "icmp", Source: "127.0.0.1:1"}); uid != -1 {
		t.Fatalf("uid = %d", uid)
	}
}

func listen(t *testing.T) (string, *net.UnixListener) {
	t.Helper()
	name := fmt.Sprintf("flclash-roottun-test-%d-%d", os.Getpid(), time.Now().UnixNano())
	listener, err := net.ListenUnix("unix", &net.UnixAddr{Name: "@" + name, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	return name, listener
}

func TestServeRefusesAnotherOwner(t *testing.T) {
	name, listener := listen(t)
	go func() {
		if conn, err := listener.Accept(); err == nil {
			defer conn.Close()
			_, _ = conn.Read(make([]byte, 1))
		}
	}()
	if err := Serve(name, uint32(os.Getuid())+1, NewStderrLogger()); err == nil {
		t.Fatal("served a peer that is not the owner")
	}
}

func TestServeAnswersAndStops(t *testing.T) {
	name, listener := listen(t)
	done := make(chan error, 1)
	go func() { done <- Serve(name, uint32(os.Getuid()), NewStderrLogger()) }()
	conn, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	reader := bufio.NewReader(conn)
	exchange := func(request string) Response {
		t.Helper()
		if _, err := conn.Write([]byte(request + "\n")); err != nil {
			t.Fatal(err)
		}
		line, err := reader.ReadBytes('\n')
		if err != nil {
			t.Fatal(err)
		}
		var response Response
		if err := json.Unmarshal(line, &response); err != nil {
			t.Fatal(err)
		}
		return response
	}
	if response := exchange(`{"id":1,"method":"nope"}`); response.ID != 1 || response.Error == "" {
		t.Fatalf("unknown method answered %+v", response)
	}
	if response := exchange(`{"id":2,"method":"start","params":{"mode":"tproxy","inet4Address":["198.18.0.1/30"]}}`); response.Error == "" {
		t.Fatalf("unsupported mode answered %+v", response)
	}
	if response := exchange(`{"id":3,"method":"stop"}`); response.ID != 3 || response.Result != true {
		t.Fatalf("stop answered %+v", response)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Serve did not return after stop")
	}
}

func TestShutdownEndsServe(t *testing.T) {
	name, listener := listen(t)
	done := make(chan error, 1)
	go func() { done <- Serve(name, uint32(os.Getuid()), NewStderrLogger()) }()
	conn, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	deadline := time.Now().Add(5 * time.Second)
	for activeConn.Load() == nil && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	Shutdown()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Serve did not return after Shutdown")
	}
}
