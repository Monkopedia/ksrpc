# Release Process

## Before creating a release

`main` carries a `-SNAPSHOT` version between releases. In `gradle.properties`, set `version` to the version being released (no `-SNAPSHOT`) and merge that before creating the tag. `compiler/gradle.properties` is a symlink to the same file.

## After publishing a release

1. In `gradle.properties`, set `version` to the next patch version with `-SNAPSHOT` (after 1.1.7, `1.1.8-SNAPSHOT`) and `releasedVersion` to the just-published version. This keeps local builds of `main` off the released coordinate, and the docs install snippets on a published version.
2. In `gradle/libs.versions.toml`, bump `ksrpctest` to the just-published version.
3. Run `./gradlew :compiler:ksrpc-compiler-plugin:test`. Expected: all tests pass against the new runtime.
4. If tests fail, investigate plugin-runtime skew. Either fix the plugin to handle both versions (soft-fallback pattern — see PR #24's `metadataSupported` check) or bump the minimum runtime requirement.
5. Commit the bumps. They should only touch those three lines (+ any compat fixes).

## Why this matters

The plugin's unit tests compile synthetic services against a published ksrpc-core. Keeping that pin current ensures the plugin's generated code is exercised against the runtime shape consumers will use. See #29.
