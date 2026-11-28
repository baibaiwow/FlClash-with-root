//go:build linux

package roottun

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync/atomic"

	"core/platform"

	"github.com/metacubex/sing/common/logger"
	"golang.org/x/sys/unix"
)

const maxRequestSize = 1 << 20

var activeConn atomic.Pointer[net.UnixConn]

type server struct {
	conn     *net.UnixConn
	ownerUid uint32
	logger   logger.Logger
	session  *session
}

// Serve connects to the app's abstract socket and holds the takeover for as
// long as that connection lives: whatever ends it, the routes go with it.
func Serve(socketName string, ownerUid uint32, log logger.Logger) error {
	conn, err := net.DialUnix("unix", nil, &net.UnixAddr{Name: "@" + socketName, Net: "unix"})
	if err != nil {
		return fmt.Errorf("connect to app: %w", err)
	}
	defer conn.Close()
	activeConn.Store(conn)
	defer activeConn.CompareAndSwap(conn, nil)
	if err := verifyPeer(conn, ownerUid); err != nil {
		return err
	}
	s := &server{conn: conn, ownerUid: ownerUid, logger: log}
	defer s.closeSession()
	return s.loop(conn)
}

// Shutdown ends a running Serve, which then tears the takeover down itself.
func Shutdown() {
	if conn := activeConn.Load(); conn != nil {
		_ = conn.Close()
	}
}

func verifyPeer(conn *net.UnixConn, ownerUid uint32) error {
	raw, err := conn.SyscallConn()
	if err != nil {
		return err
	}
	var credentials *unix.Ucred
	var credentialsErr error
	if err := raw.Control(func(fd uintptr) {
		credentials, credentialsErr = unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED)
	}); err != nil {
		return err
	}
	if credentialsErr != nil {
		return fmt.Errorf("read peer credentials: %w", credentialsErr)
	}
	if credentials.Uid != ownerUid {
		return fmt.Errorf("peer uid %d is not the owner %d", credentials.Uid, ownerUid)
	}
	return nil
}

func (s *server) loop(r io.Reader) error {
	reader := bufio.NewReaderSize(r, 64*1024)
	for {
		line, err := readLine(reader)
		if errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed) {
			return nil
		}
		if err != nil {
			return err
		}
		var request Request
		if err := json.Unmarshal(line, &request); err != nil {
			return fmt.Errorf("decode request: %w", err)
		}
		if stop := s.handle(request); stop {
			return nil
		}
	}
}

func readLine(reader *bufio.Reader) ([]byte, error) {
	var line []byte
	for {
		chunk, isPrefix, err := reader.ReadLine()
		if err != nil {
			return nil, err
		}
		line = append(line, chunk...)
		if len(line) > maxRequestSize {
			return nil, fmt.Errorf("request exceeds %d bytes", maxRequestSize)
		}
		if !isPrefix {
			return line, nil
		}
	}
}

func (s *server) handle(request Request) (stop bool) {
	switch request.Method {
	case MethodStart:
		s.handleStart(request)
	case MethodUid:
		var params UidParams
		if err := json.Unmarshal(request.Params, &params); err != nil {
			s.reply(Response{ID: request.ID, Error: err.Error()}, -1)
			return false
		}
		s.reply(Response{ID: request.ID, Result: lookupUid(params)}, -1)
	case MethodStop:
		s.closeSession()
		s.reply(Response{ID: request.ID, Result: true}, -1)
		return true
	default:
		s.reply(Response{ID: request.ID, Error: fmt.Sprintf("unknown method %q", request.Method)}, -1)
	}
	return false
}

func (s *server) handleStart(request Request) {
	var params StartParams
	if err := json.Unmarshal(request.Params, &params); err != nil {
		s.reply(Response{ID: request.ID, Error: err.Error()}, -1)
		return
	}
	s.closeSession()
	opened, fd, err := openSession(params, s.ownerUid, s.logger)
	if err != nil {
		s.reply(Response{ID: request.ID, Error: err.Error()}, -1)
		return
	}
	s.session = opened
	s.reply(Response{ID: request.ID, Result: StartResult{Name: InterfaceName}}, fd)
}

func (s *server) closeSession() {
	if s.session != nil {
		s.session.close()
		s.session = nil
	}
}

func (s *server) reply(response Response, fd int) {
	data, err := json.Marshal(response)
	if err != nil {
		s.logger.Error("encode response: ", err)
		return
	}
	data = append(data, '\n')
	var oob []byte
	if fd >= 0 {
		oob = unix.UnixRights(fd)
	}
	if _, _, err := s.conn.WriteMsgUnix(data, oob, nil); err != nil {
		s.logger.Error("write response: ", err)
	}
}

func lookupUid(params UidParams) int {
	source, err := netip.ParseAddrPort(params.Source)
	if err != nil {
		return -1
	}
	ip := net.IP(source.Addr().Unmap().AsSlice())
	port := int(source.Port())
	switch params.Network {
	case "tcp":
		return platform.QuerySocketUidFromProcFs(&net.TCPAddr{IP: ip, Port: port}, nil)
	case "udp":
		return platform.QuerySocketUidFromProcFs(&net.UDPAddr{IP: ip, Port: port}, nil)
	}
	return -1
}
