//go:build linux

package main

import (
	"core/roottun"
	"fmt"
	"os"
	"os/signal"
	"strconv"
	"syscall"
)

const usage = "usage: roottun serve <socket-name> <owner-uid> | roottun cleanup"

func main() {
	if len(os.Args) < 2 {
		fail(usage)
	}
	switch os.Args[1] {
	case "serve":
		if len(os.Args) != 4 {
			fail(usage)
		}
		uid, err := strconv.ParseUint(os.Args[3], 10, 32)
		if err != nil {
			fail("invalid owner uid: " + os.Args[3])
		}
		serve(os.Args[2], uint32(uid))
	case "cleanup":
		if err := roottun.Cleanup(); err != nil {
			fail(err.Error())
		}
	default:
		fail(usage)
	}
}

// A signal exits through Serve's own teardown, so the routes never outlive it.
func serve(socketName string, uid uint32) {
	result := make(chan error, 1)
	go func() {
		result <- roottun.Serve(socketName, uid, roottun.NewStderrLogger())
	}()
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGTERM, syscall.SIGINT, syscall.SIGHUP)
	select {
	case err := <-result:
		if err != nil {
			fail(err.Error())
		}
	case <-signals:
		roottun.Shutdown()
		if err := <-result; err != nil {
			fail(err.Error())
		}
	}
}

func fail(message string) {
	fmt.Fprintln(os.Stderr, message)
	os.Exit(1)
}
