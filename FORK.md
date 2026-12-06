# Fork maintenance

AsyncFabric is a monorepo with two Gradle projects. Their upstreams are
[Fabric Loader](https://github.com/FabricMC/fabric-loader) and
[Fabric API, branch 26.3](https://github.com/FabricMC/fabric-api/tree/26.3).
The project directories are not separate Git repositories.

## Importing upstream changes

Review upstream changes in a separate checkout, apply the relevant changes to the
matching directory here, and retain the package/metadata changes. Do not rebase
this combined repository onto either upstream history.

The rebrand helpers in `_tools/` can reapply mechanical renames to an imported
project. Review their diff before committing. Preserve external Fabric toolchain
contracts, original copyright/license headers, and third-party dependency URLs.
After an import run formatting checks and build both projects in order.

## Build from a clean checkout

The API consumes the loader from `mavenLocal()`. Publish the loader first.
Loom reads dependency classtweakers from dependency JARs, so a clean API checkout
must package providers before compiling their consumers. `AsyncFabricApi/build-api.sh`
orders this bootstrap; the Windows verification wrapper follows the same stages.
A compile task must not depend on an aggregate task containing its own JAR:
that would create a dependency cycle. Per-dependency JAR edges remain in build logic.

```bash
(cd AsyncFabricLoader && ./gradlew build publishToMavenLocal -x javadoc --no-daemon --max-workers=2)
(cd AsyncFabricApi && bash ./build-api.sh)
```

On Windows use `_tools/verify.ps1` as described in `README.md`; it closes child
processes after each build. API checks include build-logic, both nested-JAR
manifests, and headless server tests with actual Minecraft mixins.

## Versions and threading contracts

The loader keeps upstream's numeric version and adds `+async` on CI or
`+async.local` locally. The API loader pin must match the version published into
local Maven. CI aligns that catalog pin explicitly.

API module hashes resolve Git paths relative to the Gradle root, which is a
subdirectory of this repository. Preserve this behavior when editing build logic.
`ASYNC_RELEASE` gives tagged API builds a stable `+async` suffix instead of `+HEAD`.

Ordinary events run on their emitting thread. `AUTO` is an explicit opt-in after
an audit; its phase barriers wait for workers. Future-based `AsyncEvent` contracts
support asynchronous callers. Experimental world ticks require
`-Dasyncfabric.world.parallel=true` and remain off by default. Only `SKIPPED`
permits a complete sequential fallback; `PARTIAL` must not be replayed.

World ownership and already-running lifecycle callbacks still have limits.
`ASYNC_AUDIT.md` records verified paths, failure handling and remaining work.
Do not describe the project as a fully asynchronous Minecraft implementation.

## Releasing

The `Release` workflow runs on a `v*` tag push or manual dispatch with a tag.
A push to `master` runs `Build` and publishes workflow artifacts, not a release.
Before tagging, check both builds and review `.github/release-notes.md`.
The tag labels the release; versions inside JARs come from source properties.

```bash
git tag <new-version-tag>
git push origin <new-version-tag>
```

Release assets contain the loader JAR, its matching installer/library JSON metadata,
and the aggregate API JAR. The aggregate embeds its modules; do not distribute
individual module JARs alongside it. Exclude sources, javadoc, testmod and intermediate
fat JARs from release assets. This repository does not ship a standalone game launcher.
