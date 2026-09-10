// Copyright 2026 Kenny Root
// SPDX-License-Identifier: Apache-2.0

package dshbridge

import (
	"net"
	"os"
	"testing"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/netmon"
)

func TestConfigureTailscaleLogsDir(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("TS_LOGS_DIR", "")
	if err := configureTailscaleLogsDir(dir); err != nil {
		t.Fatalf("configureTailscaleLogsDir: %v", err)
	}
	if got := os.Getenv("TS_LOGS_DIR"); got != dir {
		t.Fatalf("TS_LOGS_DIR = %q, want %q", got, dir)
	}
}

func TestConfigureTailscaleProxyAllowsOnlyLoopbackHTTP(t *testing.T) {
	t.Setenv("HTTP_PROXY", "")
	t.Setenv("HTTPS_PROXY", "")
	const proxyURL = "http://127.0.0.1:52198"
	if err := configureTailscaleProxy(proxyURL); err != nil {
		t.Fatalf("configureTailscaleProxy: %v", err)
	}
	if got := os.Getenv("HTTPS_PROXY"); got != proxyURL {
		t.Fatalf("HTTPS_PROXY = %q, want %q", got, proxyURL)
	}

	for _, invalid := range []string{
		"https://127.0.0.1:52198",
		"http://192.0.2.1:52198",
		"http://user:pass@127.0.0.1:52198",
		"http://127.0.0.1",
		"http://127.0.0.1:52198/path",
	} {
		if err := configureTailscaleProxy(invalid); err == nil {
			t.Fatalf("configureTailscaleProxy(%q) succeeded, want rejection", invalid)
		}
	}
}

func TestConfigureNetworkInterfacesUsesProvidedSnapshot(t *testing.T) {
	err := configureNetworkInterfaces([]networkInterfaceConfig{
		{
			Name:              "wlan0",
			Index:             7,
			MTU:               1500,
			Up:                true,
			SupportsMulticast: true,
			Addresses:         []string{"192.0.2.7/24", "2001:db8::7/64"},
		},
	}, "wlan0")
	if err != nil {
		t.Fatalf("configureNetworkInterfaces: %v", err)
	}

	got, err := netmon.GetInterfaceList()
	if err != nil {
		t.Fatalf("GetInterfaceList: %v", err)
	}
	if len(got) != 1 || got[0].Name != "wlan0" || got[0].Index != 7 {
		t.Fatalf("interfaces = %#v, want wlan0 index 7", got)
	}
	if got[0].Flags&net.FlagUp == 0 || got[0].Flags&net.FlagMulticast == 0 {
		t.Fatalf("flags = %v, want up and multicast", got[0].Flags)
	}
	addrs, err := got[0].Addrs()
	if err != nil || len(addrs) != 2 {
		t.Fatalf("addresses = %v, %v, want two addresses", addrs, err)
	}
}

func TestConfigureNetworkInterfacesRejectsInvalidSnapshot(t *testing.T) {
	for _, test := range []struct {
		name string
		cfg  []networkInterfaceConfig
	}{
		{name: "empty"},
		{name: "missing name", cfg: []networkInterfaceConfig{{Index: 1}}},
		{name: "missing index", cfg: []networkInterfaceConfig{{Name: "wlan0"}}},
		{name: "invalid prefix", cfg: []networkInterfaceConfig{{Name: "wlan0", Index: 1, Addresses: []string{"not-an-address"}}}},
	} {
		t.Run(test.name, func(t *testing.T) {
			if err := configureNetworkInterfaces(test.cfg, ""); err == nil {
				t.Fatal("configureNetworkInterfaces succeeded, want rejection")
			}
		})
	}
}

func TestPeerViewContainsOnlySafeFields(t *testing.T) {
	peer := &ipnstate.PeerStatus{
		HostName:      "dell",
		DNSName:       "dell.example.ts.net.",
		OS:            "linux",
		Online:        true,
		Active:        true,
		LastHandshake: time.Unix(1710000000, 0).UTC(),
	}
	got := mustJSON(peerViewFromStatus(peer))
	for _, forbidden := range []string{"Capabilities", "SSH_HostKeys", "PeerAPIURL", "CurAddr", "AuthURL", "localAPI"} {
		if contains(got, forbidden) {
			t.Fatalf("peer JSON contains forbidden field %q: %s", forbidden, got)
		}
	}
}

func contains(s, sub string) bool {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return true
		}
	}
	return false
}
