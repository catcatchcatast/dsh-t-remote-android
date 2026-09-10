# Native V1 gate status

Historical development snapshot. This is not a fresh acceptance report for the
publication build; personal device and network details are omitted.

## Build-host gates passed

- Go bridge tests and pinned multi-ABI `gomobile` AAR build.
- Direct/Tailnet SSH routing, authenticated SOCKS5, stable peer identity, and
  credential-clearing tests.
- Host-scoped DSH HTTP and WebSocket/SSE client tests, compound identity tests,
  reconnect generation handling, fixed launcher tests, and Room v9-to-v10
  migration tests.
- Native Compose session/history/prompt/model/approval/question integration.
- OSS unit suite and `assembleOssDebug`.
- Production static gate finds no `android.webkit`, `WebView`, iframe, or
  `DSH_WEB_SURFACE` reference.

## Android 9 / API 28 compatibility evidence

The development smoke sequence covered Android 9 / API 28. Device identity and
raw evidence are not published. `artifacts/device/` is ignored by Git.

Passed:

1. Upgrade-installed the OSS debug APK and launched the native home screen.
2. Room v10 opened the existing Host database without a migration crash.
3. Restored the embedded Tailnet state, enumerated peers, and connected to
   Remote Linux through its Tailnet peer address.
4. Verified the displayed SSH SHA256 host fingerprint against Remote Linux's
   Ed25519 host key before accepting it, then completed public-key SSH
   authentication from the phone.
5. Established the SSH loopback forward and reached the remote DSH API without
   using the Android system HTTP proxy. The Host card and top-level online
   count both changed to online.
6. Loaded Remote Linux workspaces and sessions, opened native history, created a
   new session, selected the reported model, and sent a native prompt.
7. Received live DSH events and rendered both `Reply only ANDROID_NATIVE_OK`
   and the final assistant response `ANDROID_NATIVE_OK` in the Compose UI.
8. The four native tabs rendered; no embedded remote Web surface was present.
9. No app `FATAL EXCEPTION` was observed during the smoke sequence.

Still requiring a prepared fixture or a destructive network/security test:

1. Exercise steer and cancel against a deliberately long-running DSH task.
2. Trigger live approval and structured-question requests and respond from the
   native cards.
3. Exercise direct SSH fingerprint-change rejection without replacing the saved
   trusted key.
4. Complete Tailnet revocation and Wi-Fi/mobile handover recovery. Existing
   authenticated Tailnet state restoration is verified; a fresh browser login
   was not repeated.
5. Verify two concurrent PTYs return the expected remote `hostname` values and
   that the foreground service stops after all work closes.

These remaining items are not reported as passed merely because the code builds
or an SSH control connection is online.
