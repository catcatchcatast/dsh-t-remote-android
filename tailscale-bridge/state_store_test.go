// Copyright 2026 Kenny Root
// SPDX-License-Identifier: Apache-2.0

package dshbridge

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"tailscale.com/ipn"
)

func TestEncryptedStateStoreEncryptsAtRestAndRoundTrips(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "no-backup", "tailscale.state")
	key := bytes.Repeat([]byte{0x42}, 32)
	plain := []byte("tailscale-node-private-material proxyCred localAPI secret")

	store, err := newEncryptedStateStore(path, key)
	if err != nil {
		t.Fatal(err)
	}
	if err := ipn.WriteState(store, ipn.StateKey("private"), plain); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if bytes.Contains(raw, plain) || bytes.Contains(raw, []byte("proxyCred")) || bytes.Contains(raw, []byte("localAPI")) {
		t.Fatalf("encrypted state contains plaintext material: %q", raw)
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := newEncryptedStateStore(path, key)
	if err != nil {
		t.Fatal(err)
	}
	got, err := reopened.ReadState(ipn.StateKey("private"))
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got, plain) {
		t.Fatalf("round trip mismatch: got %q", got)
	}
}

func TestEncryptedStateStoreRejectsWrongKey(t *testing.T) {
	path := filepath.Join(t.TempDir(), "tailscale.state")
	key := bytes.Repeat([]byte{0x11}, 32)
	store, err := newEncryptedStateStore(path, key)
	if err != nil {
		t.Fatal(err)
	}
	if err := store.WriteState(ipn.StateKey("key"), []byte("value")); err != nil {
		t.Fatal(err)
	}
	wrong := bytes.Repeat([]byte{0x22}, 32)
	if _, err := newEncryptedStateStore(path, wrong); err == nil {
		t.Fatal("expected wrong key to fail")
	}
}

func TestEncryptedStateStoreRequiresExternal32ByteKey(t *testing.T) {
	path := filepath.Join(t.TempDir(), "tailscale.state")
	if _, err := newEncryptedStateStore(path, []byte("too short")); err != ErrInvalidStateKey {
		t.Fatalf("expected ErrInvalidStateKey, got %v", err)
	}
}

func TestBridgeStatusJSONIsSanitized(t *testing.T) {
	bridge, err := NewBridge(t.TempDir(), bytes.Repeat([]byte{0x33}, 32))
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close()
	got := bridge.StatusJSON()
	if strings.Contains(got, "proxyCred") || strings.Contains(got, "localAPICred") || strings.Contains(got, "privateKey") || strings.Contains(got, "authKey") {
		t.Fatalf("status JSON leaked credential field: %s", got)
	}
	var view map[string]any
	if err := json.Unmarshal([]byte(got), &view); err != nil {
		t.Fatalf("invalid status JSON %q: %v", got, err)
	}
	if view["state"] != "stopped" {
		t.Fatalf("unexpected status: %s", got)
	}
}

func TestStartRejectsAuthKeyWithoutEchoingIt(t *testing.T) {
	bridge, err := NewBridge(t.TempDir(), bytes.Repeat([]byte{0x44}, 32))
	if err != nil {
		t.Fatal(err)
	}
	defer bridge.Close()
	testAuthKey := "example-auth-key-value"
	got := bridge.Start(`{"authKey":"` + testAuthKey + `"}`)
	if strings.Contains(got, testAuthKey) {
		t.Fatalf("start response echoed auth key: %s", got)
	}
	if !strings.Contains(got, `"code":"invalid_config"`) {
		t.Fatalf("unexpected start response: %s", got)
	}
}

func TestLoopbackProxyJSONDoesNotHaveLocalAPICredentialField(t *testing.T) {
	got := mustJSON(proxyView{Addr: "127.0.0.1:1234", Username: "tsnet", ProxyCred: "proxy-secret"})
	if strings.Contains(got, "localAPICred") || strings.Contains(got, "localApiCred") {
		t.Fatalf("proxy JSON exposed LocalAPI credential field: %s", got)
	}
	if !strings.Contains(got, `"username":"tsnet"`) {
		t.Fatalf("proxy JSON omitted tsnet username: %s", got)
	}
}
