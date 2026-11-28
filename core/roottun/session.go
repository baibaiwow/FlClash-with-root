//go:build linux

package roottun

import (
	"context"
	"fmt"
	"reflect"

	tun "github.com/metacubex/sing-tun"
	"github.com/metacubex/sing/common/control"
	"github.com/metacubex/sing/common/logger"
)

type session struct {
	device           tun.Tun
	networkMonitor   tun.NetworkUpdateMonitor
	interfaceMonitor tun.DefaultInterfaceMonitor
	packageManager   tun.PackageManager
}

type packagesCallback struct{}

func (packagesCallback) OnPackagesUpdated(int, int) {}

type errorLogger struct {
	logger logger.Logger
}

func (h errorLogger) NewError(_ context.Context, err error) {
	h.logger.Warn(err)
}

func openSession(params StartParams, ownerUid uint32, log logger.Logger) (_ *session, fd int, err error) {
	if params.Mode != "" && params.Mode != ModeTun {
		return nil, 0, fmt.Errorf("unsupported takeover mode %q", params.Mode)
	}
	options, err := buildOptions(params, ownerUid)
	if err != nil {
		return nil, 0, err
	}
	s := &session{}
	defer func() {
		if err != nil {
			s.close()
		}
	}()
	s.networkMonitor, err = tun.NewNetworkUpdateMonitor(log)
	if err != nil {
		return nil, 0, fmt.Errorf("create network monitor: %w", err)
	}
	if err = s.networkMonitor.Start(); err != nil {
		return nil, 0, fmt.Errorf("start network monitor: %w", err)
	}
	s.interfaceMonitor, err = tun.NewDefaultInterfaceMonitor(s.networkMonitor, log, tun.DefaultInterfaceMonitorOptions{
		InterfaceFinder:    control.NewDefaultInterfaceFinder(),
		OverrideAndroidVPN: params.OverrideAndroidVPN,
	})
	if err != nil {
		return nil, 0, fmt.Errorf("create interface monitor: %w", err)
	}
	if err = s.interfaceMonitor.Start(); err != nil {
		return nil, 0, fmt.Errorf("start interface monitor: %w", err)
	}
	options.InterfaceMonitor = s.interfaceMonitor
	options.Logger = log
	if len(options.IncludePackage) > 0 || len(options.ExcludePackage) > 0 {
		s.packageManager, err = tun.NewPackageManager(tun.PackageManagerOptions{
			Callback: packagesCallback{},
			Logger:   log,
		})
		if err != nil {
			return nil, 0, fmt.Errorf("create package manager: %w", err)
		}
		if err = s.packageManager.Start(); err != nil {
			return nil, 0, fmt.Errorf("start package manager: %w", err)
		}
		options.BuildAndroidRules(s.packageManager, errorLogger{log})
	}
	s.device, err = tun.New(options)
	if err != nil {
		return nil, 0, fmt.Errorf("create tun: %w", err)
	}
	fd, err = deviceFd(s.device)
	if err != nil {
		return nil, 0, err
	}
	return s, fd, nil
}

// sing-tun keeps the descriptor of a device it opened to itself.
func deviceFd(device tun.Tun) (int, error) {
	value := reflect.ValueOf(device)
	if value.Kind() == reflect.Pointer {
		value = value.Elem()
	}
	if value.Kind() != reflect.Struct {
		return 0, fmt.Errorf("unexpected tun type %T", device)
	}
	field := value.FieldByName("tunFd")
	if !field.IsValid() || field.Kind() != reflect.Int {
		return 0, fmt.Errorf("tun type %T has no descriptor field", device)
	}
	return int(field.Int()), nil
}

func (s *session) close() {
	if s.device != nil {
		_ = s.device.Close()
	}
	if s.packageManager != nil {
		_ = s.packageManager.Close()
	}
	if s.interfaceMonitor != nil {
		_ = s.interfaceMonitor.Close()
	}
	if s.networkMonitor != nil {
		_ = s.networkMonitor.Close()
	}
}
