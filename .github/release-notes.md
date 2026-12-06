# AsyncFabric

An experimental fork of Fabric Loader and Fabric API for Minecraft **26.3** and
Java **25**, maintained by [Nekaiversy](https://github.com/Nekaiversy).
Mods target `net.asyncfabric.*` and ship `asyncfabric.mod.json`.
Mods with only Fabric metadata are rejected.

## Files

- `asyncfabric-loader-<version>.jar`: loader distribution.
- Matching loader `.json` files: installer metadata and required libraries.
- `asyncfabric-api-<version>.jar`: aggregate API with runtime modules embedded.

The loader is a component for an installer or launcher profile; these assets are
not a complete Minecraft installation or standalone launcher. Client profiles use
`net.asyncfabric.loader.impl.launch.knot.KnotClient` with the required libraries.
Place the aggregate API JAR and AsyncFabric mods in `mods/`. Do not also install
the individual modules already embedded in the aggregate.

## Async behavior

Loader discovery and entrypoints use worker pools with startup barriers. Ordinary
API events stay on their emitting thread unless explicitly opted into `AUTO`.
Future-based lifecycle and tick events are available through the async API.

Parallel entity, chunk and selected block-entity ticks are experimental and
**disabled by default**. `-Dasyncfabric.world.parallel=true` enables this experiment.
Unsafe block entities and order-sensitive work stay sequential. Failed work is
replayed only when nothing started (`SKIPPED`); a partial tick is not replayed.
World ownership and already-running callbacks still have limitations. Read
[ASYNC_AUDIT.md](https://github.com/Nekaiversy/AsyncFabric/blob/master/ASYNC_AUDIT.md) before enabling parallel world ticking.

## Build from source

Publish the loader to local Maven, then use `AsyncFabricApi/build-api.sh` for the
ordered API bootstrap. On Windows use `_tools/verify.ps1`, which limits resources
and closes its build processes. See [README.md](https://github.com/Nekaiversy/AsyncFabric/blob/master/README.md) and [FORK.md](https://github.com/Nekaiversy/AsyncFabric/blob/master/FORK.md).

Apache-2.0, as the upstream Fabric projects.
