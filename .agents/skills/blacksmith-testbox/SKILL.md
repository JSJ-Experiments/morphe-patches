---
name: blacksmith-testbox
description: Use before coding or debugging and for every build, test, lint or verification command.
---

From this Git repo root only (sync mirrors the current directory):
1. Start `blacksmith testbox warmup blacksmith-testbox.yml --ref main` before editing. Save the returned ID; edit while it boots.
2. Reuse `blacksmith testbox run --id "$ID" 'source .testbox-env && <command>'` for every iteration. It syncs and waits; no polling. Run targeted checks first, then relevant broader checks. Require exit 0.
3. Always finish with `blacksmith testbox stop --id "$ID"`. On auth, sync or infrastructure failure report the error; no local fallback. Never sync credentials.

- Iterate: `./gradlew :patches:test --tests '*ClassName*'`.
- Verify: `./gradlew :patches:checkStringResources :patches:test`; add affected extension tests from .github/workflows/build_pull_request.yml.
- Package last: `./gradlew :patches:buildAndroid` (JVM tasks can overwrite DEX).
