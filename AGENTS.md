# JSJ experimental patches
Use JDK 21, Android SDK (ANDROID_HOME) and the wrapper. From this directory:
- Quick check: `./gradlew :patches:checkStringResources :patches:test`. Filter with `:patches:test --tests '*ClassName*'`.
- Extension edits: also run `./gradlew :extensions:youtube:testDebugUnitTest` or substitute music, shared:library, etc. Full test list in .github/workflows/build_pull_request.yml.
- Package LAST: `./gradlew :patches:buildAndroid` (JVM tasks can overwrite DEX). The .mpp in patches/build/libs is consumed by ../builder/build.sh.
- Private APK pipeline: see JSJ-Experiments/morphe-builder. Test locally before pushing; never sign unreviewed branches with release credentials.
- Keep NOTICE, attribution and fork identification. Do not enable upstream publishing or translation automation when merging upstream/main.
