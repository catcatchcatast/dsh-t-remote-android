# Release artifacts

APK and AAB files are published through GitHub Releases, not committed to the
source repository. Release notes must record the version, variant, source
commit, minimum Android version, and SHA-256 for every file.

Example checksum command:

```powershell
Get-FileHash .\app-oss-release.apk -Algorithm SHA256
```

Release signing uses external Gradle properties described in
`docs/development.md`. GitHub source workflows do not contain signing keys or
passwords.

The publication OSS debug prerelease is distributed through GitHub Releases
after a fresh bridge build with the documented `-trimpath` option and privacy
inspection of the APK, embedded plugin archive, and every native ABI. It uses
the standard Android debug signer and must be marked as a prerelease. Release
notes provide the exact source commit, variant, version, and SHA-256; older APKs
and their previous checksums are not approved upload candidates.
