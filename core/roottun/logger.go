//go:build linux

package roottun

import (
	"fmt"
	"io"
	"os"
	"sync"
)

type StderrLogger struct {
	mu  sync.Mutex
	out io.Writer
}

func NewStderrLogger() *StderrLogger {
	return &StderrLogger{out: os.Stderr}
}

func (l *StderrLogger) write(level string, args []any) {
	l.mu.Lock()
	defer l.mu.Unlock()
	_, _ = fmt.Fprintln(l.out, "["+level+"] "+fmt.Sprint(args...))
}

func (l *StderrLogger) Trace(args ...any) {}
func (l *StderrLogger) Debug(args ...any) {}
func (l *StderrLogger) Info(args ...any)  { l.write("INFO", args) }
func (l *StderrLogger) Warn(args ...any)  { l.write("WARN", args) }
func (l *StderrLogger) Error(args ...any) { l.write("ERROR", args) }
func (l *StderrLogger) Fatal(args ...any) { l.write("FATAL", args) }
func (l *StderrLogger) Panic(args ...any) { l.write("PANIC", args) }
