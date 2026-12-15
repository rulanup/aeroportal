# Cross-Dimension Portal Rendering Specification

- Date: 2026-12-04
- Status: Approved for implementation planning
- Target platform: Minecraft 1.21.1 / NeoForge 21.1.249 / Java 21
- Branch: `fix/prediction-crossing-20261203`

## Goal

Render the destination dimension's real block terrain, biome tint, block and sky light, sky, and fog through cross-dimension portals. Source- and destination-dimension data at the same coordinates must remain isolated.

## Root Cause

- `PortalRenderHook` routes cross-dimension portals around the off-screen portal view and draws only the coarse `PortalTerrainPayload` height wireframe.
- `PortalViewStreamer` disables full chunk NBT streaming for cross-dimension destinations. Its same-dimension distance predicate also compares coordinates that belong to different dimensions.
- `RemoteTerrainRenderer` uses the current `minecraft.level` for its dimension key, build-height limits, local-chunk fallback, and biome/light lookups. Enabling chunk streaming alone would therefore allow source-dimension data to appear in destination-dimension views.
- Existing remote caches use dimension strings, but the render call does not consistently use the destination dimension. No target-dimension sky/fog rendering context currently exists.

## Approved Architecture

Use an isolated remote render context instead of constructing or populating a destination `ClientLevel`/`ClientChunkCache`.

1. When a player is within the portal activation range, stream full destination chunk snapshots regardless of coordinate distance between the two dimensions. Keep the existing radius and per-tick serialization budgets.
2. Send the destination dimension's render metadata: build-height range, dimension type/effects identity and lighting properties, plus the target world's time and weather state needed for sky/fog rendering.
3. Parse dimension identifiers at the network boundary into `ResourceKey<Level>`. Key remote chunk data, meshes, and environment state by that key.
4. Decode block sections using the destination dimension's height range. A cross-dimension `RemoteBlockView` reads the remote snapshot and shared registries, never the current level's chunks.
5. Render cross-dimension views into the existing portal FBO/compositor using the target portal camera and clipping. Do not render the source `LevelRenderer` as if it were the destination world. Draw destination terrain and destination sky/fog using the isolated render context.

## Scope

- Replace the cross-dimension height-wireframe-only path with target-dimension terrain rendering.
- Preserve current same-dimension streaming and rendering behavior.
- Keep destination data out of the active `ClientChunkCache` and entity/light engines.
- Retain existing portal camera transforms, FBO composition, and portal screen clipping.
- Reuse existing chunk serialization, chunk mesh baking, and biome palette data where compatible.

## Acceptance Criteria

1. A cross-dimension portal shows destination block geometry and its biome tint, block light, and sky light.
2. Destination sky/fog behavior follows the destination dimension type/effects and target world environment state.
3. If source and destination contain different blocks at identical coordinates, the portal shows only destination blocks.
4. Cross-dimension streaming is triggered by portal proximity, not by comparing coordinates across dimensions.
5. Destination dimensions with different build-height ranges decode and render blocks at their valid Y coordinates.
6. Leaving the portal area, unlinking it, or switching target removes only remote data no longer held by another active portal.
7. Remote chunk and dimension caches are cleared on client disconnect/world replacement.
8. Unit tests and feasible cross-dimension GameTests pass; the Xvfb client smoke with its cross-dimension demo enabled proves that target chunks arrive and remote terrain is drawn inside the portal view.

## Repository and Delivery Constraints

- Work on `fix/prediction-crossing-20261203`.
- Preserve the five reserved untracked files: `.vscode/`, `ip_ref.txt`, `ssh_config.json`, `SectionRenderDispatcherTimingMixin.java`, and `ServerChunkCacheTimingMixin.java`.
- Explicitly stage only source files for the implementation commit.
- Run the remote gates in order: `./gradlew test`, cold-world `./gradlew runGameTestServer`, `./gradlew runGameTestServer -PsableMod`, then `./gradlew build`.
- Verify Build and manually dispatched Client (Xvfb) CI on the exact pushed commit.
- Deploy only after confirming no local Java processes; compare JAR sizes and SHA256 at the remote build, download, and installed paths.
- Leave no task artifacts in the repository root or system `/tmp`; preserve the remote world's existing world and mods.
