# DSH T-remote `tsnet` Android bridge

`tailscale-bridge` is the first Android Spike for DSH T-remote. It wraps
Tailscale `tsnet` v1.98.8 behind a deliberately small `gomobile` API. The
Android side receives JSON and never receives a Go `net.Conn`, a Tailscale
`LocalAPI` client, or a LocalAPI credential.

## Build prerequisites

From the repository root, with the documented toolchain configured:

```powershell
Set-Location .\tailscale-bridge
.\build-aar.ps1
```

The script runs `go test ./...` first and then the pinned `go tool gomobile bind`.
It resolves toolchain locations from the environment:

- Go: the executable on `PATH`, using the version declared in `go.mod`.
- Android SDK: `ANDROID_SDK_ROOT`, falling back to `ANDROID_HOME`.
- Android NDK: `ANDROID_NDK_HOME`, otherwise `ndk/27.3.13750724` under the SDK.
- gomobile: the tool version pinned by `go.mod` and `go.sum`.

The output is `build/dsh-tsnet.aar`, targeting armv7, arm64, x86, and x86_64.
The AAR is a build artifact and is not tracked. The script uses `-trimpath` to
remove compiler-recorded local paths; rebuild it and scan the final APK before
publishing. A full build of the sanitized publication tree has not been run.
See [development instructions](../docs/development.md) for signing and versioning.

## Android API

The generated Java surface is:

```java
Bridge bridge = new Bridge(noBackupFilesDir, keyFromAndroidKeystore);
String start = bridge.start("");
String status = bridge.statusJSON();
String peers = bridge.listPeersJSON();
String proxy = bridge.loopbackProxyJSON();
String logout = bridge.logout();
String close = bridge.close();
```

The `keyFromAndroidKeystore` argument must be exactly 32 bytes. Android should
create or unwrap this key with Android Keystore and pass it only for the
lifetime of the bridge; this package does not persist or serialize it.
`noBackupFilesDir` is the intended `stateDir` so the encrypted node state is
not included in Android backup data.

### `start`

`start` accepts an empty string or this allow-listed JSON object:

```json
{"hostname":"dsh-phone","controlUrl":"https://controlplane.tailscale.com","ephemeral":true}
```

`authKey`, arbitrary command strings, and arbitrary Tailscale options are not
accepted. Interactive authorization is represented by the `authUrl` value in
`statusJSON`; Android must treat that URL as sensitive UI data and must not
write it to logs or analytics.

### Sanitized status and peers

`statusJSON` contains only backend state, version, login state, Tailscale IPs,
a one-time interactive `authUrl` when Tailscale requests login, health count,
and peer count. It does **not** serialize raw `ipnstate.Status`.

`listPeersJSON` contains only stable peer ID, hostname/DNS name, OS, Tailnet
IPs, online/active flags, and the last handshake timestamp. It intentionally
omits peer capabilities, SSH host keys, endpoints, PeerAPI URLs, and all
credentials.

### SOCKS5 loopback

`loopbackProxyJSON` is the only method that returns a proxy password, because
cbssh needs it to open the SSH route:

```json
{"addr":"127.0.0.1:49231","username":"tsnet","proxyCred":"<runtime-only>"}
```

The values come from `tsnet.Server.Loopback()`. The bridge drops the third
return value (`localAPICred`) and never exposes the LocalAPI listener or
credential. The proxy binds to a loopback address selected by Tailscale.

### Logout and close

- `logout` best-effort logs out the Tailscale identity, closes the backend,
  clears the in-memory proxy state, and removes the encrypted node state.
- `close` shuts down the backend and zeroes the in-memory AES key. It is final
  for that `Bridge` object.
- JSON errors contain stable non-sensitive `code`/`message` fields and do not
  echo input, URLs, keys, or backend error strings.

## Encrypted state store

`state_store.go` implements `ipn.StateStore` with AES-256-GCM. The entire
state map is encoded before encryption; file names, state keys, and values are
not written as plaintext. Each write uses Tailscale's atomic file writer in
the same directory and mode `0600` on POSIX. A wrong external key fails while
opening an existing state file.

The tests cover:

- round-trip persistence through an encrypted file;
- no plaintext state or credential field in the file;
- wrong-key rejection and the exact 32-byte key contract;
- sanitized status and peer JSON;
- rejection of an `authKey` start field without echoing the key.

The Android Keystore integration itself remains on the Kotlin side: this Go
layer accepts opaque key bytes and does not attempt to call Android APIs.

## Tailscale logging and privacy

`tsnet.Server` follows the official Tailscale logging behavior. Tailscale
states that tsnet logs are automatically uploaded to `log.tailscale.com`,
where the logging configuration is stored under the server directory. This
bridge does not add application analytics and sets verbose Go log callbacks to
no-op so they are not copied into the Android app log. Product UI should still
disclose the official Tailscale log upload before the first login and provide
its own privacy/retention explanation.

References:

- [Tailscale tsnet package](https://pkg.go.dev/tailscale.com/tsnet)
- [Tailscale Android source and license](https://github.com/tailscale/tailscale-android)
- [Tailscale `Server.Loopback` source](https://github.com/tailscale/tailscale/blob/v1.98.8/tsnet/tsnet.go)
- [Go mobile bind](https://pkg.go.dev/golang.org/x/mobile/cmd/gomobile)

## Scope of this Spike

This package proves the embedded Tailscale lifecycle, encrypted state, peer
snapshot, and SOCKS5 credential hand-off seam. It does not implement cbssh,
SSH host-key verification, DSH HTTP/SSE, WebView proxying, foreground service,
or Android UI. Those layers must consume only the narrow methods above.
