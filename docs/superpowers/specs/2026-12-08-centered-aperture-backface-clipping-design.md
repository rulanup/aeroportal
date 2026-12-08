# Centered Aperture Back-Face Clipping

## Goal

Prevent blocks mirrored into centered (`d = 0`) portal aperture cells from protruding through the back of the obsidian frame, while preserving their front-side geometry and Create kinetic visuals.

## Static section meshes

The client derives an immutable snapshot from every same-dimension portal link. For each endpoint whose resolved `PortalGeometry` is centered on a block layer, enumerate its aperture cells with `PortalApertureCells.blockAt` and associate each cell with that endpoint's world-space plane. Endpoints are handled independently; their matching block positions need not be equal.

During baked-model emission for section compilation, only vertices belonging to a position in this snapshot are clipped against that cell's plane. The plane is `n·x + w = 0`, where `n = geometry.normal()` and `w = -n·geometry.origin()`. Retain the `d >= 0` half-space, including vertices exactly on the plane. Non-aperture blocks and non-centered portals are emitted unchanged.

When the snapshot changes, mark sections containing positions in both the old and new snapshots for rebuild. Missing or ambiguous clipping data must fail open and retain the original geometry. The clipping must preserve interpolated baked-vertex attributes and must not leak render state between models or threads.

## Create and Flywheel visuals

The optional Create compatibility source set adds client-only mixins for the non-Flywheel kinetic block-entity renderer and Flywheel visual/instance path. Before a matching dynamic aperture visual is submitted, compare the active render camera with the aperture plane; hide that visual only when `signedDistance(camera) < 0`. A zero distance remains visible.

Create/Flywheel references remain confined to `src/createCompat`. Renderer mixins are listed under the optional mixin configuration's `client` section and are not loaded when Create is absent. The main source set exposes only Minecraft/AeroPortals types through a small client-safe query facade.

## State and lifecycle

Build snapshot data from the current client dimension and resolved endpoint geometry on the render/client thread. Publish an immutable snapshot for section compilation workers and dynamic render hooks. Refresh it when synchronized links change and when resolved endpoint geometry changes. Rebuild affected sections on snapshot replacement. Clear the snapshot on client-level teardown.

If multiple centered portal planes claim the same block with incompatible orientations, do not clip that block or hide its dynamic visual; preserving the original model is safer than cutting against an arbitrary portal. Same-orientation duplicate planes may be coalesced.

## Verification

Unit tests cover centered endpoint cell enumeration, plane coefficients, signed-distance orientation, clipping of a quad against both sides of the plane (including an on-plane vertex), dynamic backside visibility, non-matching positions, and ambiguous overlapping planes. Run the required clean test/build serially without Create, optionally validate the Create-enabled client mixins, remove temporary runtime Create jars, then deploy the built jar and verify matching SHA-256 hashes.
