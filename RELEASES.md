# Release artifacts

The older public release is `v0.1.2-preview`, compatible with DSH
`0.1.2-rc.1`. It must be marked as a GitHub prerelease and must not be marked
Latest. The current preview release is `v0.1.5-rc.2-preview`, targeting DSH `0.1.5-rc.2`; it is a prerelease, not Latest. Final DSH 0.1.5 compatibility is not claimed. Existing `v0.1.2-preview` assets retain their original compatibility and hashes.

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

The current preview APK version is `1.10.7-135-publication-oss`, uses the standard
Android debug signer, and is intended only for preview and testing. Each
release also includes `NOTICE` and an archive containing the project and
third-party license materials. Questions use GitHub Issues; private logs and
security reports go to `catcatchcatast@gmail.com`.
