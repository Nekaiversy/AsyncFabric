# AsyncFabric

An experimental fork of [Fabric](https://fabricmc.net), maintained by [Nekaiversy](https://github.com/Nekaiversy). This repository contains two independent Gradle builds:

| Project | Upstream | Purpose |
| --- | --- | --- |
| [`AsyncFabricLoader/`](AsyncFabricLoader) | [FabricMC/fabric-loader](https://github.com/FabricMC/fabric-loader) | Mod loader. Artifact `net.asyncfabric:asyncfabric-loader` |
| [`AsyncFabricApi/`](AsyncFabricApi) | [FabricMC/fabric-api](https://github.com/FabricMC/fabric-api) (branch `26.3`) | API modules. Group `net.asyncfabric.asyncfabric-api` |

Minecraft target for the API is **26.3** (`minecraft_version=26.3` in both
`gradle.properties` and the upstream branch the API was cloned from).

## What is rebranded

The fork is a full rebrand — namespaces, mod ids and Maven coordinates:

| | Upstream | AsyncFabric |
| --- | --- | --- |
| Java packages | `net.fabricmc.loader`, `net.fabricmc.fabric.api`, `net.fabricmc.api` | `net.asyncfabric.loader`, `net.asyncfabric.api` |
| Loader mod id | `fabricloader` | `asyncfabricloader` (declares `provides: ["fabricloader"]`) |
| Loader artifact | `net.fabricmc:fabric-loader` | `net.asyncfabric:asyncfabric-loader` |
| API group | `net.fabricmc.fabric-api` | `net.asyncfabric.asyncfabric-api` |
| API modules | `fabric-api-base`, `fabric-networking-api-v1`, … | `asyncfabric-api-base`, `asyncfabric-networking-api-v1`, … |
| Gradle plugins | `fabric-api.module` | `asyncfabric-api.module` |
| Version | `0.20.1` | `0.20.1+async` (`+async.local` outside CI) |

Deliberately **not** renamed, because they are contracts with external tooling
rather than branding:

- `fabric.mod.json` — no longer read. AsyncFabric mods use `asyncfabric.mod.json`;
  a jar shipping only `fabric.mod.json` is rejected as a wrong mod loader.
- `fabric.*` system properties (`fabric.development`, `fabric.side`, …) — injected by Loom.
- `fabric-api:module-lifecycle` — custom metadata key read by build tooling.
- `fabric-installer.json` / `fabric-server-launcher.properties` — installer contracts.
- `Fabric-Loom-*` manifest attributes.
- Third-party namespaces: `net.fabricmc.loom`, `mappingio`, `tinyremapper`,
  `classtweaker`, `net.fabricmc:sponge-mixin`, `mixinextras-fabric`.

Because the loader declares `provides: ["fabricloader"]`, third-party libraries
that declare a `fabricloader` dependency (MixinExtras, for example) still
resolve.

## Wrong mod loader handling

Mods in the `mods` folder must ship `asyncfabric.mod.json`. If one does not:

- **Regular Fabric mod** (`fabric.mod.json` only) or **foreign loader mod**
  (Forge `META-INF/mods.toml`, NeoForge `META-INF/neoforge.mods.toml`, Quilt
  `quilt.mod.json`, Rift, LiteLoader) → the game refuses to start and the
  AsyncFabric error GUI shows:

  - heading: `Oops, Wrong ModLoader buddy!`
  - sub-heading: `You trying to start <loader> mod in AsyncFabric! AsyncFabric doesn't support <loader> mods`
  - details tab: which mod file belongs to which loader

- **Mod with an AsyncFabric manifest but also foreign metadata** → it loads
  normally. If the game crashes, the error heading gets ` + Wrong ModLoader`
  appended and the details list the offending mod.

Plain library jars with no loader metadata are still ignored silently.

Jars loaded from the class path (bundled dependencies such as MixinExtras, which
ships `fabric.mod.json`) are still accepted through the legacy manifest, because
they are dependencies rather than mods the player installed.

`fabric.mod.json` is emitted into build output only, as a shim for upstream Loom
(`JarNester`, `RemapJarTask` hardcode that name). Sources carry only
`asyncfabric.mod.json`.

## Building

Requires JDK 21+ (loader) / JDK 25 (API, `release = 25`). JDK 25 is installed here.

On Windows, run from this directory:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File _tools/verify.ps1
```

The script builds and publishes the loader before building the API. Use
`-Project Loader` or `-Project Api` for one repository. It limits Gradle to two
workers, uses `--no-daemon`, and places the build in a Windows Job Object so
child processes are terminated on completion, failure, timeout, or termination
of the wrapper process. Each build writes its log under that repository's `build/`.
The API verification packages classtweaker providers before the full build,
checks its build logic, and validates nested module declarations against the
contents of the aggregate and testmod archives.

Loaders must be published locally first — the API consumes it from `mavenLocal()`:

```bash
cd AsyncFabricLoader
./gradlew build publishToMavenLocal -x javadoc --no-daemon

cd ../AsyncFabricApi
bash ./build-api.sh
```

Artifacts:

- `AsyncFabricLoader/build/libs/asyncfabric-loader-<version>.jar` and matching `.json` metadata
- `AsyncFabricApi/build/libs/asyncfabric-api-<version>.jar` (aggregate, nests all modules)

## Syncing with upstream

The two project directories share this repository's Git history. Keep upstream
merges in a separate upstream checkout and import reviewed changes into the
corresponding directory; do not rebase this monorepo onto either upstream. See
[FORK.md](FORK.md) for the integration and release workflow.

Expect conflicts on package moves. The migration is scripted in
`_tools/rebrand.py` (loader) and `_tools/rebrand_api.py` (API); re-running them
after a rebase is the fastest way to re-apply the rename. `_tools/sort_imports.py`
re-fixes checkstyle import grouping after packages move. See `FORK.md` for the
conflict-resolution drill and the full list of protected contracts.

## Javadoc

`build` includes a javadoc task that fetches `docs.oracle.com` link targets.
In this environment that fails, so both projects are built with `-x javadoc`.
Jars for IDE/dev use are unaffected.

## Async work

Async support is partially implemented; the project name does not mean that
all loader, API, or Minecraft work runs asynchronously.

The loader uses worker pools for candidate enumeration and mod-jar scanning,
classpath library classification, and entrypoint construction/invocation. Its
startup pipeline still has required completion barriers before resolution,
remapping, and game launch. Candidate enumeration and scanning share the
configured discovery timeout.

The API includes `asyncfabric-async-api-v1`, with a scheduler, future-based
ordered and parallel events, and lifecycle/tick events. Ordinary `Event`
callbacks run on the emitting thread unless their listener interface explicitly
opts into `@EventDispatch(EventThreadMode.AUTO)` after a thread-safety audit.
Parallel server-side entity, chunk, and selected block-entity ticking is
experimental and opt-in with `-Dasyncfabric.world.parallel=true`; unsafe block
entities and order-sensitive world work remain on the game thread.
Block-entity types require explicit `BlockEntitySafety.registerSafe` registration;
a `minecraft:` namespace alone does not make a ticker safe.

Use `AsyncEvent` when the caller can continue from a future instead of waiting
for listeners. `AUTO` dispatches opted-in `void` listeners on workers and waits
at each phase; value-returning listeners stay inline.

World state remains on the game thread unless its ownership and failure paths
are covered by a tested parallel path. Parallel entity ticking still needs a
complete guard for world and cross-entity mutations before it is safe to enable
by default.

See [ASYNC_AUDIT.md](ASYNC_AUDIT.md) for the verified execution paths, fixes,
remaining ownership limits, and reproduction commands.

## License

Apache License 2.0, as upstream. See `AsyncFabricLoader/LICENSE` and
`AsyncFabricApi/LICENSE`.
