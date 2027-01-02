# JSJ experimental patches
For code changes, warm up first via [.agents/skills/blacksmith-testbox/SKILL.md](.agents/skills/blacksmith-testbox/SKILL.md).
Run builds, packaging, lint and automated checks (including browser/device tests) only there. On infrastructure failure stop and report; never fall back locally.
Manual browser/device work, screenshots, recordings, visual review, research, read-only inspection and docs-only edits can stay local.

Keep NOTICE and fork attribution. Never enable upstream publishing. Signed APKs belong in JSJ-Experiments/morphe-builder.

When fixing archive extractor, redaction, or schema quirks that alter stored fields for the same upstream item, never mutate historical `events`/`spans` rows; instead record the cutoff and non-destructive per-row tags in `../archive-server/data_flags.py` and document the era in `../archive-server/DATA_PROVENANCE.md` so future diffs and refetches stay accurate.
