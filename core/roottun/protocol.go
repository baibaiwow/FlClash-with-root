package roottun

import "encoding/json"

const ModeTun = "tun"

const (
	MethodStart = "start"
	MethodUid   = "uid"
	MethodStop  = "stop"
)

type Request struct {
	ID     int64           `json:"id"`
	Method string          `json:"method"`
	Params json.RawMessage `json:"params,omitempty"`
}

type Response struct {
	ID     int64  `json:"id"`
	Result any    `json:"result,omitempty"`
	Error  string `json:"error,omitempty"`
}

type StartParams struct {
	Mode                string   `json:"mode"`
	MTU                 uint32   `json:"mtu"`
	Inet4Address        []string `json:"inet4Address"`
	Inet6Address        []string `json:"inet6Address"`
	RouteAddress        []string `json:"routeAddress"`
	RouteExcludeAddress []string `json:"routeExcludeAddress"`
	StrictRoute         bool     `json:"strictRoute"`
	IncludePackage      []string `json:"includePackage"`
	ExcludePackage      []string `json:"excludePackage"`
	OverrideAndroidVPN  bool     `json:"overrideAndroidVpn"`
}

type StartResult struct {
	Name string `json:"name"`
}

type UidParams struct {
	Network string `json:"network"`
	Source  string `json:"source"`
}
