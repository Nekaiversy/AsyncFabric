# AsyncFabric Loader

The loader component of [AsyncFabric](https://github.com/Nekaiversy/AsyncFabric),
a fork of [Fabric Loader](https://github.com/FabricMC/fabric-loader).

AsyncFabric uses `net.asyncfabric.*` packages and `asyncfabric.mod.json` metadata.
Mods built only for Fabric are rejected. Bundled toolchain libraries retain the
compatibility contracts described in the [repository guide](../README.md).
Startup discovery and entrypoints use workers with barriers before later stages.

Build with JDK 25 through the root Windows wrapper, or:

```bash
./gradlew build publishToMavenLocal -x javadoc --no-daemon --max-workers=2
```

Artifacts are written to `build/libs/`. The loader JAR needs the libraries listed
in its matching JSON metadata. Publish locally before building the API.
See [fork maintenance](../FORK.md) and [async limitations](../ASYNC_AUDIT.md).

Licensed under Apache-2.0, as upstream.
