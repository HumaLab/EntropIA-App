# Third-party notices

EntropIA App is MIT-licensed. This file lists third-party source code copied or adapted into this repository, and the rules for adding more.

## Rules for reusing third-party code

1. Only copy code whose repository ships a license file with an OSI-approved permissive license: MIT, Apache-2.0, BSD-2-Clause or BSD-3-Clause. A `license` field in `Cargo.toml` or `package.json` without the license text is not enough; such code is treated as all rights reserved and is not copied.
2. Do not copy or link copyleft code (GPL, AGPL, LGPL) or code under proprietary terms (for example Google ML Kit or Play services).
3. Take code from its original author. If a project ports code from another project, copy it from the original so the license chain stays clean.
4. Apache-2.0 code keeps its license header, gains a notice saying it was modified, and is listed below together with the upstream `NOTICE` file contents, if any.
5. AI models need the same check: the model card must state a permissive license, and the exact revision and its sha256 are recorded here.
6. Every entry records the upstream repository, the commit, the license, the copied paths and the local paths.

## Copied or adapted code

None yet.

## Dependencies

Gradle, Cargo and npm dependencies are listed in their own manifests and lock files. None of them may be proprietary or copyleft; see `docs/research/2026-11-auditoria-reutilizacion.md` («Licencias») for the review.
