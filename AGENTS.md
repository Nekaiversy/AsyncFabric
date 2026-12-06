# AsyncFabric — monorepo rules

This Git repository contains two independent Gradle projects:

- `AsyncFabricLoader/`: fork of `FabricMC/fabric-loader`.
- `AsyncFabricApi/`: fork of `FabricMC/fabric-api`, targeting Minecraft 26.3.

Both directories share the repository history. They are not nested Git checkouts.
Do not rebase this repository onto either upstream. Follow `FORK.md` when importing upstream changes.

## Build and verification

Use JDK 25. The API resolves the loader through `mavenLocal()`, so build and publish the loader first.
On Windows run from the repository root:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File _tools/verify.ps1
```

Use `-Project Loader` or `-Project Api` for a single project. The wrapper limits resources,
uses `--no-daemon`, and closes the entire build process tree on completion, failure,
timeout, or termination. After verification check that no build/test Java processes remain;
do not terminate processes owned by other applications.

On Linux/macOS:

```bash
(cd AsyncFabricLoader && ./gradlew build publishToMavenLocal -x javadoc --no-daemon --max-workers=2)
(cd AsyncFabricApi && bash ./build-api.sh)
```

A clean API build must package its classtweaker providers first. Keep the bootstrap
in `build-api.sh` and the Windows wrapper aligned. `-x javadoc` is required in this
environment because external documentation links are unavailable. API verification
includes `:build-logic:check`, nested-JAR validation and headless server mixin tests.

## Contracts

1. Source mod metadata is `asyncfabric.mod.json`. The build-only `fabric.mod.json`
   shim exists for Loom. Installed mods with only Fabric metadata are rejected.
2. Preserve external tooling contracts: `fabric.*` system properties,
   `fabric-api:module-lifecycle`, `Fabric-Loom-*` attributes, installer metadata,
   and third-party `net.fabricmc.{loom,mappingio,tinyremapper,classtweaker}` namespaces.
3. Preserve the loader's `provides: ["fabricloader"]` compatibility alias.
4. Preserve monorepo Git-path versioning and `ASYNC_RELEASE` release suffix behavior.
5. Async support is partial. Ordinary `Event` listeners stay on the emitting thread
   unless explicitly opted into `AUTO`. Experimental world ticking is off by default.
   Cover failures, cancellation, timeout and fallback before adding parallel paths;
   never replay a tick that has partially advanced. See `ASYNC_AUDIT.md`.
6. Keep build output, local caches, run directories and nested `.git` directories out
   of commits. Source and release links belong to `Nekaiversy/AsyncFabric`.
