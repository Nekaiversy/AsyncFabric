# AsyncFabric API

API modules for [AsyncFabric](https://github.com/Nekaiversy/AsyncFabric), derived
from [Fabric API](https://github.com/FabricMC/fabric-api). The target is Minecraft
26.3 with Java 25. Use AsyncFabric Loader and mods built for AsyncFabric.

The aggregate API JAR embeds the runtime modules, including `asyncfabric-async-api-v1`.
Place that aggregate JAR in `mods/`; adding its individual module JARs as well
creates duplicate mods. Downloads belong to the
[AsyncFabric releases](https://github.com/Nekaiversy/AsyncFabric/releases).

Ordinary events stay on the emitting thread. An explicitly audited listener can
opt into `AUTO`; future-based `AsyncEvent` provides asynchronous completion.
World ticking is experimental and disabled by default. See the
[async audit](../ASYNC_AUDIT.md) for remaining ownership and lifecycle limits.

## Building

Publish the loader into local Maven first, then build this project:

```bash
bash ./build-api.sh
```

The script packages classtweaker providers before the full build. On Windows use
`powershell -NoProfile -ExecutionPolicy Bypass -File _tools/verify.ps1` from the repository root.
Build output is in `build/libs/`. The API uses Maven group
`net.asyncfabric.asyncfabric-api` and artifact `asyncfabric-api`; this repository
does not configure a public AsyncFabric Maven service.

Contributions and bug reports belong to
[Nekaiversy/AsyncFabric](https://github.com/Nekaiversy/AsyncFabric/issues).
See [CONTRIBUTING.md](CONTRIBUTING.md) for inherited development conventions.
Licensed under Apache-2.0, as upstream.
