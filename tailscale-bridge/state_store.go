// Copyright 2026 Kenny Root
// SPDX-License-Identifier: Apache-2.0

package dshbridge

import (
	"crypto/aes"
	"crypto/cipher"
	crand "crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync"

	"tailscale.com/atomicfile"
	"tailscale.com/ipn"
)

const (
	stateFileName = "tailscale.state"
	stateMagic    = "DSH-TSNET-STATE\x01"
)

var (
	ErrInvalidStateKey = errors.New("dshbridge: state key must be exactly 32 bytes")
	ErrStateClosed     = errors.New("dshbridge: state store is closed")
)

// encryptedStateStore is an Android-Keystore-backed state store adapter.
//
// Android owns the 32-byte key and passes it to newEncryptedStateStore after
// unwrapping it with Android Keystore. The adapter never serializes the key and
// only keeps it in memory for the lifetime of the bridge.
//
// The state file is an encrypted AES-GCM envelope. The map payload is JSON
// encoded before encryption so no state keys or values are visible on disk.
type encryptedStateStore struct {
	mu     sync.RWMutex
	path   string
	key    []byte
	items  map[ipn.StateKey][]byte
	closed bool
}

var _ ipn.StateStore = (*encryptedStateStore)(nil)

// newEncryptedStateStore opens an AES-GCM StateStore at statePath.
//
// statePath must be located in the app's no-backup directory. The function
// creates its parent directory with owner-only permissions and loads an
// existing encrypted envelope, if any.
func newEncryptedStateStore(statePath string, key []byte) (*encryptedStateStore, error) {
	if len(key) != 32 {
		return nil, ErrInvalidStateKey
	}
	if statePath == "" {
		return nil, errors.New("dshbridge: state path is empty")
	}
	statePath = filepath.Clean(statePath)
	if err := os.MkdirAll(filepath.Dir(statePath), 0700); err != nil {
		return nil, fmt.Errorf("dshbridge: create state directory: %w", err)
	}
	s := &encryptedStateStore{
		path:  statePath,
		key:   append([]byte(nil), key...),
		items: make(map[ipn.StateKey][]byte),
	}
	if err := s.load(); err != nil {
		zeroBytes(s.key)
		return nil, err
	}
	return s, nil
}

// newEncryptedStateStoreForDir uses the conventional Tailscale state file
// name below stateDir. Android callers should pass Context.noBackupFilesDir.
func newEncryptedStateStoreForDir(stateDir string, key []byte) (*encryptedStateStore, error) {
	if stateDir == "" {
		return nil, errors.New("dshbridge: state directory is empty")
	}
	return newEncryptedStateStore(filepath.Join(stateDir, stateFileName), key)
}

// Path returns the encrypted state file path. It is informational only and
// does not expose any key material.
func (s *encryptedStateStore) Path() string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.path
}

// ReadState implements ipn.StateStore.
func (s *encryptedStateStore) ReadState(id ipn.StateKey) ([]byte, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if s.closed {
		return nil, ErrStateClosed
	}
	value, ok := s.items[id]
	if !ok {
		return nil, ipn.ErrStateNotExist
	}
	return append([]byte(nil), value...), nil
}

// WriteState implements ipn.StateStore.
func (s *encryptedStateStore) WriteState(id ipn.StateKey, value []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return ErrStateClosed
	}
	if old, ok := s.items[id]; ok && bytesEqual(old, value) {
		return nil
	}

	old, hadOld := s.items[id]
	s.items[id] = append([]byte(nil), value...)
	if err := s.persistLocked(); err != nil {
		if hadOld {
			s.items[id] = old
		} else {
			delete(s.items, id)
		}
		return err
	}
	return nil
}

// Reset deletes all persisted state and keeps the store usable for a fresh
// login. It is used by Bridge.Logout after the tsnet server has shut down.
func (s *encryptedStateStore) Reset() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return ErrStateClosed
	}
	for key := range s.items {
		delete(s.items, key)
	}
	if err := os.Remove(s.path); err != nil && !errors.Is(err, os.ErrNotExist) {
		return fmt.Errorf("dshbridge: remove state file: %w", err)
	}
	return nil
}

// Close releases the in-memory key. The store cannot be reused after Close.
func (s *encryptedStateStore) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return nil
	}
	s.closed = true
	zeroBytes(s.key)
	for key := range s.items {
		zeroBytes(s.items[key])
		delete(s.items, key)
	}
	return nil
}

func (s *encryptedStateStore) load() error {
	encoded, err := os.ReadFile(s.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("dshbridge: read encrypted state: %w", err)
	}
	plain, err := s.open(encoded)
	if err != nil {
		return fmt.Errorf("dshbridge: decrypt encrypted state: %w", err)
	}
	var payload statePayload
	if err := json.Unmarshal(plain, &payload); err != nil {
		return fmt.Errorf("dshbridge: decode encrypted state: %w", err)
	}
	if payload.Version != 1 || payload.Entries == nil {
		return errors.New("dshbridge: unsupported encrypted state version")
	}
	for key, value := range payload.Entries {
		s.items[ipn.StateKey(key)] = append([]byte(nil), value...)
	}
	return nil
}

type statePayload struct {
	Version int               `json:"version"`
	Entries map[string][]byte `json:"entries"`
}

func (s *encryptedStateStore) persistLocked() error {
	plain, err := json.Marshal(statePayload{Version: 1, Entries: cloneItems(s.items)})
	if err != nil {
		return fmt.Errorf("dshbridge: encode encrypted state: %w", err)
	}
	sealed, err := s.seal(plain)
	if err != nil {
		return fmt.Errorf("dshbridge: encrypt state: %w", err)
	}
	if err := atomicfile.WriteFile(s.path, sealed, 0600); err != nil {
		return fmt.Errorf("dshbridge: atomically write encrypted state: %w", err)
	}
	return nil
}

func (s *encryptedStateStore) seal(plain []byte) ([]byte, error) {
	block, err := aes.NewCipher(s.key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := crand.Read(nonce); err != nil {
		return nil, err
	}
	ciphertext := gcm.Seal(nil, nonce, plain, []byte(stateMagic))
	out := make([]byte, 0, len(stateMagic)+len(nonce)+len(ciphertext))
	out = append(out, stateMagic...)
	out = append(out, nonce...)
	out = append(out, ciphertext...)
	return out, nil
}

func (s *encryptedStateStore) open(encoded []byte) ([]byte, error) {
	block, err := aes.NewCipher(s.key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	minLen := len(stateMagic) + gcm.NonceSize() + gcm.Overhead()
	if len(encoded) < minLen || string(encoded[:len(stateMagic)]) != stateMagic {
		return nil, errors.New("invalid encrypted state envelope")
	}
	nonceStart := len(stateMagic)
	nonceEnd := nonceStart + gcm.NonceSize()
	return gcm.Open(nil, encoded[nonceStart:nonceEnd], encoded[nonceEnd:], []byte(stateMagic))
}

func cloneItems(src map[ipn.StateKey][]byte) map[string][]byte {
	dst := make(map[string][]byte, len(src))
	for key, value := range src {
		dst[string(key)] = append([]byte(nil), value...)
	}
	return dst
}

func bytesEqual(a, b []byte) bool {
	if len(a) != len(b) {
		return false
	}
	var diff byte
	for i := range a {
		diff |= a[i] ^ b[i]
	}
	return diff == 0
}

func zeroBytes(value []byte) {
	for i := range value {
		value[i] = 0
	}
}
