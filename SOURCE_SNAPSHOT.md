# Source snapshot

This publication tree was prepared from source commit
`817e4d2f0129476df3aa70dd61bbdc426c0992fb` on 2026-09-10.

The publication commit intentionally omits the original `.git` directory,
development branches, `.codex` change records, device-specific screenshots,
device identifiers, signing material, local configuration, logs, build output,
APK/AAB files, and packaged DSH plugins. Release binaries are staged separately
and identified by SHA-256.

## Updates in this publication

- Defer v3 unknown cold sessions without downloading every history at startup.
- Recover an observed cursor gap for the affected session; older-page backfill
  is limited to the selected session.
- Keep exact live notification origins so historical recovery stays silent
  while real completion and interaction notifications remain eligible.
- Add focused coordinator regression coverage.
- Use explicit, overridable publication versions rather than private Git tags.

The development revision passed 48 coordinator tests, formatting, the OSS
debug build and lint. Existing lint warnings and baseline-filtered issues are
not represented as zero issues. Full builds from this sanitized publication
have not been executed; source parity and build prerequisites are checked.
A complete background-sync and multi-host endurance acceptance is still not
claimed, and older server adapters should be updated as a coordinated rollout.
