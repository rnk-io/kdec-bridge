//go:build !android

package tsbridge

// setDefaultRouteInterface is a no-op off Android, where the network monitor
// finds the default route itself. It lets the package build for host tests.
func setDefaultRouteInterface(string) {}
