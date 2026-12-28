# Release Process

## Before creating a release

`main` carries a `-SNAPSHOT` version between releases. In `gradle.properties`, set `version` to the version being released (no `-SNAPSHOT`) and merge that before creating the tag. `compiler/gradle.properties` is a symlink to the same file.

## After publishing a release

1. In `gradle.properties`, set `version` to the next patch version with `-SNAPSHOT` (after 1.1.7, `1.1.8-SNAPSHOT`) and `releasedVersion` to the just-published version. This keeps local builds of `main` off the released coordinate, and the docs install snippets on a published version.
2. In `gradle/libs.versions.toml`, bump `ksrpctest` to the just-published version.
3. Build the jvm jars at the new version, then run the compiler tests. Expected: all tests pass against the new runtime.

   ```sh
   ./gradlew :ksrpc-api:jvmJar :ksrpc-core:jvmJar :ksrpc-flow:jvmJar :ksrpc-packets:jvmJar :ksrpc-binary-ktor:jvmJar :ksrpc-binary-kotlinx-io:jvmJar :ksrpc-binary-okio:jvmJar
   ./gradlew :compiler:ksrpc-compiler-plugin:test
   ```

   The tests find the local jars by the version in `gradle.properties` and don't build them. Missing jars are left off the classpath without an error, which shows up as many unrelated test failures.
4. If tests fail, investigate plugin-runtime skew. Either fix the plugin to handle both versions (soft-fallback pattern — see PR #24's `metadataSupported` check) or bump the minimum runtime requirement.
5. Commit the bumps. They should only touch those three lines (+ any compat fixes).

## Why this matters

The plugin's unit tests compile synthetic services against a published ksrpc-core. Keeping that pin current ensures the plugin's generated code is exercised against the runtime shape consumers will use. See #29.
