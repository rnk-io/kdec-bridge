package tsbridge

import "tailscale.com/net/netmon"

// setDefaultRouteInterface tells the network monitor which interface carries
// the default route. Android does not let it find out by itself.
func setDefaultRouteInterface(ifName string) {
	netmon.UpdateLastKnownDefaultRouteInterface(ifName)
}
