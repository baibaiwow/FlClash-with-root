//go:build linux

package roottun

import (
	"errors"

	"github.com/sagernet/netlink"
)

// Cleanup removes the rules, routes and device of a helper that died without closing.
func Cleanup() error {
	var errs []error
	rules, err := netlink.RuleList(netlink.FAMILY_ALL)
	if err != nil {
		errs = append(errs, err)
	}
	for _, rule := range rules {
		if rule.Priority < RuleIndex || rule.Priority > RuleIndex+10 {
			continue
		}
		stale := netlink.NewRule()
		stale.Family = rule.Family
		stale.Priority = rule.Priority
		if err := netlink.RuleDel(stale); err != nil {
			errs = append(errs, err)
		}
	}
	routes, err := netlink.RouteListFiltered(netlink.FAMILY_ALL, &netlink.Route{Table: TableIndex}, netlink.RT_FILTER_TABLE)
	if err != nil {
		errs = append(errs, err)
	}
	for _, route := range routes {
		if err := netlink.RouteDel(&route); err != nil {
			errs = append(errs, err)
		}
	}
	if link, err := netlink.LinkByName(InterfaceName); err == nil {
		if err := netlink.LinkDel(link); err != nil {
			errs = append(errs, err)
		}
	}
	return errors.Join(errs...)
}
