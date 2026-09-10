// Copyright 2026 Kenny Root
// SPDX-License-Identifier: Apache-2.0

// Package dshbridge contains the narrow Go/mobile boundary used by DSH
// T-remote. It intentionally returns JSON and never exports net.Conn,
// LocalAPI clients, or LocalAPI credentials.
package dshbridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"net/url"
	"os"
	"sort"
	"strings"
	"sync"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

const (
	statusTimeout = 5 * time.Second
)

// Bridge owns one embedded tsnet server and its encrypted state store.
// A Bridge instance represents one Tailscale identity. Create one instance
// per Android installation; do not share it between hosts or activities.
type Bridge struct {
	mu        sync.Mutex
	stateDir  string
	state     *encryptedStateStore
	server    *tsnet.Server
	closed    bool
	startSeen bool
}

// NewBridge creates an embedded Tailscale bridge. key must be the 32-byte
// value unwrapped by Android Keystore. stateDir should be
// Context.noBackupFilesDir; the bridge stores only an encrypted state file
// below that directory.
func NewBridge(stateDir string, key []byte) (*Bridge, error) {
	store, err := newEncryptedStateStoreForDir(stateDir, key)
	if err != nil {
		return nil, err
	}
	return &Bridge{
		stateDir: stateDir,
		state:    store,
	}, nil
}

// Start starts the tsnet backend or refreshes its Android network snapshot.
// configJSON contains only fixed startup settings and sanitized interface
// metadata supplied by the Android platform APIs.
// Auth keys are deliberately not accepted by this mobile API; interactive
// authorization is exposed through the sanitized status authUrl field.
func (b *Bridge) Start(configJSON string) string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.closed {
		return errorJSON("closed", "bridge is closed")
	}
	cfg, err := parseStartConfig(configJSON)
	if err != nil {
		return errorJSON("invalid_config", err.Error())
	}
	if err := configureNetworkInterfaces(cfg.NetworkInterfaces, cfg.DefaultInterface); err != nil {
		return errorJSON("invalid_config", "android network state is invalid")
	}
	if b.server != nil {
		return b.statusJSONLocked()
	}
	if err := configureTailscaleLogsDir(b.stateDir); err != nil {
		return errorJSON("start_failed", "tailscale log storage could not be initialized")
	}
	if err := configureTailscaleProxy(cfg.ProxyURL); err != nil {
		return errorJSON("invalid_config", "tailscale proxy configuration is invalid")
	}
	server := &tsnet.Server{
		Dir:        b.stateDir,
		Store:      b.state,
		Hostname:   cfg.Hostname,
		ControlURL: cfg.ControlURL,
		Ephemeral:  cfg.Ephemeral,
		// Do not write verbose Tailscale logs to the Android app log. tsnet's
		// official logtail handling remains enabled by tsnet itself; see README.
		Logf:     func(string, ...any) {},
		UserLogf: func(string, ...any) {},
	}
	b.server = server
	b.startSeen = true
	if err := server.Start(); err != nil {
		// Keep the server reference so Close can perform the required final
		// shutdown when initialization partially succeeded.
		return errorJSON("start_failed", "tailscale backend failed to start")
	}
	return b.statusJSONLocked()
}

func configureTailscaleProxy(proxyURL string) error {
	if proxyURL == "" {
		return nil
	}
	parsed, err := url.Parse(proxyURL)
	if err != nil || parsed.Scheme != "http" || parsed.User != nil || parsed.Path != "" || parsed.RawQuery != "" || parsed.Fragment != "" {
		return errors.New("dshbridge: invalid proxy URL")
	}
	host := parsed.Hostname()
	port := parsed.Port()
	address := net.ParseIP(host)
	if port == "" || !(strings.EqualFold(host, "localhost") || address != nil && address.IsLoopback()) {
		return errors.New("dshbridge: proxy must be loopback with an explicit port")
	}
	if _, err := net.LookupPort("tcp", port); err != nil {
		return errors.New("dshbridge: invalid proxy port")
	}
	if err := os.Setenv("HTTP_PROXY", proxyURL); err != nil {
		return err
	}
	return os.Setenv("HTTPS_PROXY", proxyURL)
}

// configureTailscaleLogsDir gives Tailscale's auxiliary loggers an explicit
// app-private location. Android's Go runtime has no usable UserCacheDir,
// working directory, or conventional temp directory; without this override,
// ipnlocal's sockstat logger panics before tsnet can return an error.
func configureTailscaleLogsDir(stateDir string) error {
	if stateDir == "" {
		return errors.New("dshbridge: log directory is empty")
	}
	if err := os.MkdirAll(stateDir, 0700); err != nil {
		return fmt.Errorf("dshbridge: create log directory: %w", err)
	}
	return os.Setenv("TS_LOGS_DIR", stateDir)
}

// StatusJSON returns a sanitized status snapshot. It contains no SOCKS
// password, LocalAPI password, private key, auth key, or raw PeerStatus.
func (b *Bridge) StatusJSON() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.closed {
		return errorJSON("closed", "bridge is closed")
	}
	return b.statusJSONLocked()
}

// ListPeersJSON returns a sanitized, stable-sorted peer list. It does not
// expose Tailscale capabilities, SSH host keys, endpoints, or credentials.
func (b *Bridge) ListPeersJSON() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.closed {
		return errorJSON("closed", "bridge is closed")
	}
	st, err := b.statusLocked()
	if err != nil {
		return errorJSON("status_failed", "tailscale status unavailable")
	}
	peers := make([]peerView, 0, len(st.Peer))
	for _, peer := range st.Peer {
		peers = append(peers, peerViewFromStatus(peer))
	}
	sort.Slice(peers, func(i, j int) bool {
		if peers[i].StableID == peers[j].StableID {
			return peers[i].Hostname < peers[j].Hostname
		}
		return peers[i].StableID < peers[j].StableID
	})
	return mustJSON(peers)
}

// LoopbackProxyJSON starts tsnet's loopback SOCKS5 proxy and returns only the
// data needed by cbssh: addr, username=tsnet, and proxyCred. The LocalAPI
// credential returned internally by Server.Loopback is intentionally dropped.
func (b *Bridge) LoopbackProxyJSON() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.closed {
		return errorJSON("closed", "bridge is closed")
	}
	if b.server == nil {
		return errorJSON("not_started", "tailscale backend is not started")
	}
	addr, proxyCred, _, err := b.server.Loopback()
	if err != nil {
		return errorJSON("proxy_failed", "tailscale SOCKS proxy unavailable")
	}
	return mustJSON(proxyView{
		Addr:      addr,
		Username:  "tsnet",
		ProxyCred: proxyCred,
	})
}

// Logout logs out the current Tailscale identity, shuts down the backend, and
// removes the encrypted node state so a future login starts cleanly. Errors
// are represented by a stable, non-sensitive JSON error code.
func (b *Bridge) Logout() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.closed {
		return errorJSON("closed", "bridge is closed")
	}

	logoutErr := error(nil)
	if b.server != nil {
		if client, err := b.server.LocalClient(); err != nil {
			logoutErr = err
		} else {
			ctx, cancel := context.WithTimeout(context.Background(), statusTimeout)
			logoutErr = client.Logout(ctx)
			cancel()
		}
		if err := b.closeServerLocked(); logoutErr == nil && err != nil {
			logoutErr = err
		}
	}
	if err := b.state.Reset(); logoutErr == nil && err != nil {
		logoutErr = err
	}
	if logoutErr != nil {
		return errorJSON("logout_failed", "tailscale logout did not complete")
	}
	return mustJSON(operationView{OK: true})
}

// Close shuts down the server and releases the in-memory AES key. It is safe
// to call more than once; after Close, the Bridge cannot be restarted.
func (b *Bridge) Close() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.closed {
		return mustJSON(operationView{OK: true})
	}
	var closeErr error
	if b.server != nil {
		closeErr = b.closeServerLocked()
	}
	if err := b.state.Close(); closeErr == nil && err != nil {
		closeErr = err
	}
	b.closed = true
	if closeErr != nil {
		return errorJSON("close_failed", "tailscale bridge did not close cleanly")
	}
	return mustJSON(operationView{OK: true})
}

type startConfig struct {
	Hostname          string                   `json:"hostname,omitempty"`
	ControlURL        string                   `json:"controlUrl,omitempty"`
	Ephemeral         bool                     `json:"ephemeral,omitempty"`
	ProxyURL          string                   `json:"proxyUrl,omitempty"`
	DefaultInterface  string                   `json:"defaultInterface,omitempty"`
	NetworkInterfaces []networkInterfaceConfig `json:"networkInterfaces,omitempty"`
}

type networkInterfaceConfig struct {
	Name              string   `json:"name"`
	Index             int      `json:"index"`
	MTU               int      `json:"mtu,omitempty"`
	Up                bool     `json:"up,omitempty"`
	Loopback          bool     `json:"loopback,omitempty"`
	PointToPoint      bool     `json:"pointToPoint,omitempty"`
	SupportsMulticast bool     `json:"supportsMulticast,omitempty"`
	Addresses         []string `json:"addresses,omitempty"`
}

// configureNetworkInterfaces installs the Android-provided network snapshot
// into Tailscale's documented alternate interface seam. Android 14 and newer
// reject the netlink socket used by Go's net.Interfaces, while Java's
// NetworkInterface API remains available to ordinary apps.
func configureNetworkInterfaces(configs []networkInterfaceConfig, defaultInterface string) error {
	if len(configs) == 0 {
		return errors.New("network interface snapshot is empty")
	}
	if len(configs) > 64 || len(defaultInterface) > 128 {
		return errors.New("network interface snapshot is too large")
	}

	interfaces := make([]netmon.Interface, 0, len(configs))
	for _, cfg := range configs {
		cfg.Name = strings.TrimSpace(cfg.Name)
		if cfg.Name == "" || len(cfg.Name) > 128 || cfg.Index <= 0 || cfg.MTU < 0 || cfg.MTU > 1_000_000 || len(cfg.Addresses) > 64 {
			return errors.New("invalid network interface")
		}
		flags := net.Flags(0)
		if cfg.Up {
			flags |= net.FlagUp
		}
		if cfg.Loopback {
			flags |= net.FlagLoopback
		}
		if cfg.PointToPoint {
			flags |= net.FlagPointToPoint
		}
		if cfg.SupportsMulticast {
			flags |= net.FlagMulticast
		}

		addresses := make([]net.Addr, 0, len(cfg.Addresses))
		for _, raw := range cfg.Addresses {
			prefix, err := netip.ParsePrefix(raw)
			if err != nil {
				return errors.New("invalid network interface address")
			}
			address := prefix.Addr().Unmap()
			bits := 128
			if address.Is4() {
				bits = 32
			}
			addresses = append(addresses, &net.IPNet{
				IP:   net.IP(address.AsSlice()),
				Mask: net.CIDRMask(prefix.Bits(), bits),
			})
		}
		std := &net.Interface{Index: cfg.Index, MTU: cfg.MTU, Name: cfg.Name, Flags: flags}
		interfaces = append(interfaces, netmon.Interface{Interface: std, AltAddrs: addresses})
	}

	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		return append([]netmon.Interface(nil), interfaces...), nil
	})
	updateDefaultRouteInterface(strings.TrimSpace(defaultInterface))
	return nil
}

func parseStartConfig(raw string) (startConfig, error) {
	var cfg startConfig
	if strings.TrimSpace(raw) == "" {
		return cfg, nil
	}
	dec := json.NewDecoder(strings.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&cfg); err != nil {
		return cfg, fmt.Errorf("invalid start configuration")
	}
	if err := dec.Decode(&struct{}{}); err != io.EOF {
		return cfg, errors.New("invalid start configuration")
	}
	return cfg, nil
}

func (b *Bridge) statusJSONLocked() string {
	st, err := b.statusLocked()
	if err != nil {
		if b.server == nil {
			return mustJSON(statusView{State: "stopped"})
		}
		return errorJSON("status_failed", "tailscale status unavailable")
	}
	view := statusView{
		State:        backendState(st.BackendState),
		BackendState: st.BackendState,
		Version:      st.Version,
		LoggedIn:     st.HaveNodeKey && st.BackendState == "Running",
		TailscaleIPs: ipStrings(st.TailscaleIPs),
		AuthURL:      st.AuthURL,
		HealthCount:  len(st.Health),
		PeerCount:    len(st.Peer),
	}
	return mustJSON(view)
}

func (b *Bridge) statusLocked() (*ipnstate.Status, error) {
	if b.server == nil {
		return nil, errors.New("tailscale backend is not started")
	}
	client, err := b.server.LocalClient()
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), statusTimeout)
	defer cancel()
	return client.Status(ctx)
}

func (b *Bridge) closeServerLocked() error {
	if b.server == nil {
		return nil
	}
	server := b.server
	b.server = nil
	return server.Close()
}

type statusView struct {
	State        string   `json:"state"`
	BackendState string   `json:"backendState,omitempty"`
	Version      string   `json:"version,omitempty"`
	LoggedIn     bool     `json:"loggedIn"`
	TailscaleIPs []string `json:"tailscaleIps,omitempty"`
	AuthURL      string   `json:"authUrl,omitempty"`
	HealthCount  int      `json:"healthCount,omitempty"`
	PeerCount    int      `json:"peerCount,omitempty"`
}

type peerView struct {
	StableID      string   `json:"stableId"`
	Hostname      string   `json:"hostname,omitempty"`
	DNSName       string   `json:"dnsName,omitempty"`
	OS            string   `json:"os,omitempty"`
	TailscaleIPs  []string `json:"tailscaleIps,omitempty"`
	Online        bool     `json:"online"`
	Active        bool     `json:"active"`
	LastHandshake string   `json:"lastHandshake,omitempty"`
}

func peerViewFromStatus(peer *ipnstate.PeerStatus) peerView {
	if peer == nil {
		return peerView{}
	}
	view := peerView{
		StableID:     string(peer.ID),
		Hostname:     peer.HostName,
		DNSName:      peer.DNSName,
		TailscaleIPs: ipStrings(peer.TailscaleIPs),
		Online:       peer.Online,
		Active:       peer.Active,
	}
	if !peer.LastHandshake.IsZero() {
		view.LastHandshake = peer.LastHandshake.UTC().Format(time.RFC3339)
	}
	return view
}

func ipStrings(values []netip.Addr) []string {
	out := make([]string, 0, len(values))
	for _, value := range values {
		if value.IsValid() {
			out = append(out, value.String())
		}
	}
	return out
}

func backendState(raw string) string {
	switch raw {
	case "Running":
		return "running"
	case "NeedsLogin":
		return "needs_login"
	case "NeedsMachineAuth":
		return "needs_machine_auth"
	case "Starting":
		return "starting"
	case "Stopped":
		return "stopped"
	case "NoState":
		return "no_state"
	default:
		if raw == "" {
			return "unknown"
		}
		return "unknown"
	}
}

type proxyView struct {
	Addr      string `json:"addr"`
	Username  string `json:"username"`
	ProxyCred string `json:"proxyCred"`
}

type operationView struct {
	OK bool `json:"ok"`
}

type errorView struct {
	OK      bool   `json:"ok"`
	Code    string `json:"code"`
	Message string `json:"message"`
}

func mustJSON(value any) string {
	encoded, err := json.Marshal(value)
	if err != nil {
		return errorJSON("json_failed", "bridge response could not be encoded")
	}
	return string(encoded)
}

func errorJSON(code, message string) string {
	return mustJSON(errorView{Code: code, Message: message})
}
