//go:build linux

package roottun

import (
	"fmt"
	"net/netip"

	tun "github.com/metacubex/sing-tun"
	"github.com/metacubex/sing/common/ranges"
)

const (
	InterfaceName = "flclash"
	// Off sing-tun's 2022/9000 defaults, which root mihomo/sing-box modules claim.
	TableIndex = 2088
	RuleIndex  = 8800
)

func parsePrefixes(values []string) ([]netip.Prefix, error) {
	prefixes := make([]netip.Prefix, 0, len(values))
	for _, value := range values {
		prefix, err := netip.ParsePrefix(value)
		if err != nil {
			return nil, fmt.Errorf("parse prefix %q: %w", value, err)
		}
		prefixes = append(prefixes, prefix)
	}
	return prefixes, nil
}

func splitFamilies(prefixes []netip.Prefix) (inet4, inet6 []netip.Prefix) {
	for _, prefix := range prefixes {
		if prefix.Addr().Is4() {
			inet4 = append(inet4, prefix)
		} else {
			inet6 = append(inet6, prefix)
		}
	}
	return inet4, inet6
}

// The in-process Core cannot mark its sockets, so excluding its uid is all that keeps it out of the TUN.
func buildOptions(params StartParams, ownerUid uint32) (tun.Options, error) {
	inet4Address, err := parsePrefixes(params.Inet4Address)
	if err != nil {
		return tun.Options{}, err
	}
	inet6Address, err := parsePrefixes(params.Inet6Address)
	if err != nil {
		return tun.Options{}, err
	}
	if len(inet4Address) == 0 && len(inet6Address) == 0 {
		return tun.Options{}, fmt.Errorf("no TUN address")
	}
	routeAddress, err := parsePrefixes(params.RouteAddress)
	if err != nil {
		return tun.Options{}, err
	}
	routeExcludeAddress, err := parsePrefixes(params.RouteExcludeAddress)
	if err != nil {
		return tun.Options{}, err
	}
	route4, route6 := splitFamilies(routeAddress)
	exclude4, exclude6 := splitFamilies(routeExcludeAddress)
	// The app lists every family it routes, so one missing from a non-empty list routes nothing.
	if len(routeAddress) > 0 {
		if len(route4) == 0 {
			inet4Address = nil
		}
		if len(route6) == 0 {
			inet6Address = nil
		}
	}
	if len(inet6Address) == 0 {
		route6, exclude6 = nil, nil
	}
	if len(inet4Address) == 0 {
		route4, exclude4 = nil, nil
	}
	if len(inet4Address) == 0 && len(inet6Address) == 0 {
		return tun.Options{}, fmt.Errorf("no family is routed")
	}
	mtu := params.MTU
	if mtu == 0 {
		mtu = 9000
	}
	return tun.Options{
		Name:                     InterfaceName,
		Inet4Address:             inet4Address,
		Inet6Address:             inet6Address,
		MTU:                      mtu,
		AutoRoute:                true,
		DNSMode:                  tun.DNSModeDisabled,
		IPRoute2TableIndex:       TableIndex,
		IPRoute2RuleIndex:        RuleIndex,
		StrictRoute:              params.StrictRoute,
		Inet4RouteAddress:        route4,
		Inet6RouteAddress:        route6,
		Inet4RouteExcludeAddress: exclude4,
		Inet6RouteExcludeAddress: exclude6,
		ExcludeUID:               []ranges.Range[uint32]{ranges.NewSingle(ownerUid)},
		IncludePackage:           params.IncludePackage,
		ExcludePackage:           params.ExcludePackage,
	}, nil
}
