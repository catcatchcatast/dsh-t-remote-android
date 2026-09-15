# Development environment

The repository pins Gradle through the wrapper, Android dependency versions in
`gradle/libs.versions.toml`, Android NDK `27.3.13750724` in the app build, and Go
dependencies in `tailscale-bridge/go.mod` plus `go.sum`.

## Prerequisites

- JDK 17
- Android SDK with Platform 37 and Build Tools 36.0.0
- Android NDK 27.3.13750724
- Go version declared by `tailscale-bridge/go.mod`
- PowerShell 7 or Windows PowerShell 5.1

Set `JAVA_HOME` and either `ANDROID_SDK_ROOT` or `ANDROID_HOME`. The bridge build
uses `go` from `PATH` and invokes the pinned gomobile tool through `go tool`.
`ANDROID_NDK_HOME` can override the default NDK location.

Before the first Android build, download `dsh-mobile-session-sync-0.3.2.tgz`
from the companion Remote Hosts GitHub Release and verify/copy it with:

```powershell
.\tools\prepare-plugin-assets.ps1 -ArchivePath C:\Downloads\dsh-mobile-session-sync-0.3.2.tgz
```

The helper requires SHA-256
`ce63c1cce67be22f94e99fe598e79cbae24a28d216242d3002c5d42083950fca`.
Plugin archives are deliberately excluded from source history.
This archive is an isolated bootstrap fallback for older hosts. The formal
DSH `0.1.5-rc.2` deployment uses the current release-profile compatibility packages instead.

```powershell
Push-Location tailscale-bridge
go test ./...
.\build-aar.ps1
Pop-Location
.\gradlew.bat :app:assembleOssDebug
```

The Gradle `preBuild` task builds the bridge automatically. The commands above
show the two layers separately so bridge failures remain clear.

## Release signing

Signing data is external. Put it in the user Gradle properties file or pass the
properties on the command line. Never commit a keystore or real passwords.

```powershell
.\gradlew.bat :app:assembleOssRelease `
  -PkeystoreFile=C:\secure\release.jks `
  -PkeystoreAlias=release `
  -PkeystorePassword='<from-secret-store>'
```

See `gradle-signing.properties.example` for the required property names.

## Publication version metadata

This repository has its own short publication history; original development
Git tags are not exported. Tag-based version generation is disabled for this
snapshot, using Android `defaultConfig` values instead. The defaults are
`publicationVersionCode=11007135` and
`publicationVersionName=1.10.7-135-publication`.

Override both values with `-PpublicationVersionCode=...` and
`-PpublicationVersionName=...` when preparing a new binary release. Increment
the version code for subsequent releases. No local tag creation or access to
the private development repository is required, including in a shallow CI
checkout. See the [app-versioning configuration documentation](https://github.com/ReactiveCircus/app-versioning#disabling-the-plugin).

Dependency locking and build inputs have been reviewed for this publication.
The OSS debug prerelease is built from a neutral checkout path and is accepted
for release staging only after the final APK, embedded plugin archive, and all
native ABIs pass the documented privacy scan. Older local debug APKs remain
excluded because their native Go libraries may contain personal build paths.

## Native build path privacy

The bridge script passes `-trimpath` to the pinned gomobile tool as well as
stripping debug symbols. The pinned [gomobile implementation](https://github.com/golang/mobile/blob/f98cc9b3c733/cmd/gomobile/build.go)
supports this flag for `bind` and forwards it to Go compilation.
This removes compiler-recorded filesystem paths; it does not sanitize strings
explicitly embedded by source or other build tools. In particular, gomobile's
generated module records its local module replacement path in Go build metadata.
Use a neutral build path without personal directory names as well as `-trimpath`.

On Windows, an unused temporary drive mapping can expose a clean checkout under
a neutral path. From the parent of that checkout, for example:

```powershell
if (Get-PSDrive -Name R -ErrorAction SilentlyContinue) { throw 'R: is already in use' }
subst R: (Get-Location).Path
Set-Location R:\dsh-t-remote-android
```

Build from the mapped path, keep it available until the build has finished, and
remove only the mapping created for this build with `subst R: /D` after leaving
that drive. Do not replace an existing mapping. This does not relocate source
files or remove them when the mapping is released. Other operating systems can
use a neutral checkout path directly.

Before publishing an APK, rebuild the bridge from this source (remove stale
bridge output or force its Gradle build task), assemble the intended APK, then
scan the final APK and every native ABI for private paths and credentials. Do
not reuse a previously built AAR. The publication OSS debug prerelease follows
this process and uses the standard Android debug signer; it is not a production
release-signed artifact.
