# Contributing

Thank you for helping improve DSH T-remote.

1. Search this repository's Issues before opening a focused bug,
   compatibility report, or feature discussion.
2. Branch from `main`; keep the change focused and explain user-visible and
   compatibility effects. Do not submit DSH-specific changes to the ConnectBot
   upstream repository.
3. Follow `docs/development.md`, build the Go bridge from pinned sources, and
   run the relevant Gradle tests and lint checks.
4. Complete the pull request checklist, including supported DSH and Android
   versions, privacy review, license impact, and screenshot redaction.

Contributions to this project are accepted under Apache-2.0. Preserve
ConnectBot, Tailscale, Go, and all other third-party licenses and attribution.
Original source files may use `SPDX-License-Identifier: Apache-2.0` where a
file header is appropriate.

Never publish tokens, keys, authorization URLs, real IP addresses, hostnames,
device serial numbers, session text, private logs, signing files, or
unredacted screenshots. Use `catcatchcatast@gmail.com` for sensitive reports
and follow [SECURITY.md](SECURITY.md).
