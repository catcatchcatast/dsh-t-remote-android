// Copyright 2026 Kenny Root
// SPDX-License-Identifier: Apache-2.0

//go:build android

package dshbridge

import "tailscale.com/net/netmon"

func updateDefaultRouteInterface(name string) {
	netmon.UpdateLastKnownDefaultRouteInterface(name)
}
