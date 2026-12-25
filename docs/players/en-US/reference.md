# Commands, configuration and troubleshooting

[Player guide](README.md) · [Spatial Anchor](portals.md) · [Machines](machines.md) · [Compatibility](compatibility.md) · [简体中文](../zh-CN/reference.md)

[Troubleshooting](#troubleshooting) · [Administration commands](#administration-commands) · [Configuration files](#configuration-files) · [Collect rendering diagnostics](#collect-rendering-diagnostics)

## Troubleshooting

| Symptom | What to try first |
| --- | --- |
| No Spatial Anchor in Creative search | Search for **Portal Connector** and check for Aero Portals in the mod list. Verify the [instance and dependencies](README.md#installation-and-dependencies) if missing |
| Startup fails or you cannot join a server | Compare AeroPortal and gameplay mod versions in both `mods/` folders. Confirm NeoForge for Minecraft 1.21.1. Look for the first missing dependency or version conflict in `logs/latest.log`. Keep Sodium on the client only |
| Flint and steel reports an incomplete or blocked frame | Follow the [ignition diagram](README.md#light-your-first-pair). Fill all four corners, clear every interior cell and click the inside face of the sill. The same player must light both frames |
| A click adds no point or a draft is stuck | Hold the same tool in the main hand and wait for confirmation. Return to the original dimension or mode if you switched mid-surface. Left-click to step back, or sneak + left-click to open settings and clear the draft |
| Only one entrance works | Check for a one-way copy or a removed entrance. An operator can use `list` to look for both directions. If you deleted one by mistake, [restore it promptly](portals.md#remove-entrance-and-undo) |
| You can see the exit but cannot cross | Walk through the middle of the opening. Step clear before returning. Check the landing, the target structure, versions on both sides and `enableCrossDimension` on the server. Rendering and travel have separate controls |
| You cannot edit an old portal | Check ownership and area permissions. An operator can assign unowned links with `assignlegacy`. Move and copy require a fixed source entrance |
| Lighting and editing stopped after installing Immersive Portals | Check `delegateToImmersivePortals` on both sides and read about [delegation](compatibility.md). Existing links do not convert automatically |
| Inner portals are black or some portals show no view | Approach the entrance and wait for terrain. Check `nestedRenderDepth`, `maxVisiblePortals` and the low-FPS fallback. Check FPS before removing an otherwise functional portal |
| Terrain, chests or ships seem missing beyond the portal | Wait within about 24 blocks of the entrance, then check at the destination. Snapshots carry limited data. Rule out shaders first and check the [Sodium and Sable guide](compatibility.md) |
| Crossing feels disorienting | Set `enableCameraRoll` to `false` locally. This controls visual roll during crossings |
| Rails disconnect, a lift ignores calls or a machine or pipe stalls | Compare your layout with [railways](machines.md#trains), [lifts](machines.md#lifts), [rotation](machines.md#kinetics), [Create pipes](machines.md#pipes) or [Mekanism](machines.md#mekanism) |

## Administration commands

Server-side `/aeroportal` commands require **permission level 2 or higher**. The diagnostic command `/aeroportal debug dump` is registered separately on the client. Replace `<…>` with required arguments and `[…]` with optional ones. Omit the brackets when typing.

### Identify the correct entrance

Run `/aeroportal list`. Each row represents **one direction**. It shows a short ID, source dimension and coordinates, target dimension and coordinates, size, an optional `*cross*` marker for different dimensions, and the full link UUID in brackets. Ship coordinates may be local to the structure. Check the entrance on the left of the arrow first.

```text
Example only, IDs are generated for each link
1a2b3c4d    A → B    Enter at A
9abc0123    B → A    Enter at B
```

- `remove` and `settarget` take a link ID. A unique hexadecimal prefix works, usually the first 8 digits. Case and hyphens are ignored. Use 1–32 digits after removing hyphens. For `ambiguous id`, supply more digits or the full UUID.
- `pair=` in the `create` response identifies the group. Use an entrance ID from `list` for removal. `assignlegacy` requires a full link UUID. Short IDs and group IDs won't work for assignment.

### Create, retarget and assign ownership

| Command | Effect |
| --- | --- |
| `/aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing] [dimA] [dimB]` | Create a two-way pair of fixed vertical 2 × 3 portals with the same facing. Each coordinate triple identifies the block whose center becomes the starting corner of one surface |
| `/aeroportal settarget <id> <dimension> [x y z]` | Keep the selected record's source, orientation and dimensions. Change the destination on the right of the arrow. Omit coordinates to keep them or supply all three integers. The old group is removed and rebuilt as a two-way pair, even for a one-way entry |
| `/aeroportal assignlegacy <link> <owner>` | Assign a whole unowned group to one online player. For `<link>` use the full UUID at the end of the `list` row. For `<owner>` use a name or selector matching one player. Assignment fails if any member already has an owner |

`create` and `settarget` require absolute integer coordinates. They reject `~`, `^` and decimal coordinates. Choose `north` (default), `south`, `east` or `west` for `facing`. Each omitted dimension defaults independently to the executor's dimension. **A single dimension argument sets A.** Use lowercase IDs such as `minecraft:overworld`, `minecraft:the_nether` and `minecraft:the_end`. Check both locations for safety before creating a pair.

This example connects the Overworld and the Nether in a test world, then lists both directions. Adjust the coordinates to suit your terrain.

```mcfunction
/aeroportal create 10 70 10 40 75 30 north minecraft:overworld minecraft:the_nether
/aeroportal list
```

**Stop machines and retrieve equipment before retargeting.** `settarget` changes the IDs and does not transfer ownership to the new records. Look up the new UUID with `list` and assign it if needed. Portals made with `create` also start without an owner. A ship-bound destination retains its coordinate system. Avoid using world coordinates to reposition it.

For example, `/aeroportal settarget 1a2b3c4d minecraft:the_end 20 80 20` would redirect the example `A → B` link to the End. Check the landing first and substitute your own link ID. To claim an unowned group as an operator in game, use `/aeroportal assignlegacy <full-link-UUID> @s`.

### Remove portals

> **Check the default scope.** `/aeroportal remove` removes one direction by default. `/aeroportal remove <id>` removes the whole pair. None of these commands offers the anchor's 5-minute undo. Stop machines and recover items and equipment from both openings. Check that your save can be restored before a bulk clear.

| Command | Scope |
| --- | --- |
| `/aeroportal remove` | Player only. Look up to 8 blocks along the crosshair. If nothing is hit, select the nearest entrance center within 6 blocks of your feet. Remove only the selected direction |
| `/aeroportal remove cascade` | Use the same targeting and remove the matching return as well |
| `/aeroportal remove <id>` or `/aeroportal remove <id> cascade` | Remove the whole group by link ID, including a matching return in another dimension |
| `/aeroportal remove <id> unbind` | Remove only that direction. Removing `A → B` leaves `B → A` leading to A's former location |
| `/aeroportal clear <radius>` | Player only. Select entrance centers within the given 3D distance from you in your dimension and remove their entire groups. Accepts 0–1024 blocks, including decimals |
| `/aeroportal clear` | Player only. Select every locatable entrance in your dimension and remove each entire group. Paired entrances in other dimensions are removed too |

## Configuration files

After the first launch, look in the appropriate instance's `config/` folder. Close the client or stop the server before editing, save and restart that side. The server controls travel rules and each client controls visuals. Both sides have a `common` file. Changing your local copy will not change the rules on a dedicated server.

### Common settings

All keys in `config/aeroportal-common.toml` go under `[aeroportal]`. Boolean values are `true` or `false`.

| Key | Default | Range and side | Effect |
| --- | --- | --- | --- |
| `enableCrossDimension` | `true` | Boolean, server | Controls entity travel between dimensions. Cross-dimensional pipe links also check it. Turning it off leaves same-dimension travel and existing records intact. It is not a global switch for every cross-dimensional machine |
| `viewRadiusChunks` | `8` | 1–32, client | Used when clearing cached views. Normal remote terrain streaming uses a fixed server radius of 4 chunks around the exit. Raising this value won't extend the stream |
| `maxVisiblePortals` | `4` | 1–32, client | Caps the number of views drawn per rendering pass. Reducing it may leave some visible portals without a view |
| `nestedRenderDepth` | `4` | 0–5, client | Caps portal nesting. Legacy migration maps `0` and `1` to `4`. Try `2` to reduce rendering work |
| `adaptiveRecursionMinFps` | `8` | 0–240, client | Low FPS progressively reduces nesting down to the outer view. Depth recovers as FPS rises. `0` disables adaptation. Legacy `45` becomes `8` at runtime |
| `teleportCooldownTicks` | `10` | 1–200, server | Base cooldown for the same entity. An additional exit guard helps prevent bounce-back. Step clear before returning |
| `portalFaceParticles` | `false` | Boolean, client | Show persistent purple particles across the surface |
| `debugRenderLog` | `false` | Boolean, client | Write continuous rendering diagnostics at most once per second. Turn it off after troubleshooting |
| `playTeleportSound` | `false` | Boolean, server | Play the travel sound on crossing |
| `enableCameraRoll` | `true` | Boolean, client | Apply camera roll and recovery during crossings |
| `delegateToImmersivePortals` | `true` | Boolean, both | Yield when Immersive Portals modules are detected. Keep both sides consistent. Disabling delegation does not guarantee both renderers can work together |

### Anchor settings

The two keys in `config/aeroportal-client.toml` go at the top level. You can also sneak + left-click while holding the anchor to adjust them.

| Key | Default | Range | Effect |
| --- | --- | --- | --- |
| `anchorGrid` | `2` | 0–64 | Divisions per block. `2` gives half blocks. `0` disables grid and edge snapping |
| `anchorAirDistance` | `5` | 2–32 | Target distance in blocks when aiming into air |

## Collect rendering diagnostics

1. Stand where the issue occurs. Press `F3` and note `AeroPortal … synced`, the Sodium indicator, both dimensions and the direction you were traveling.
2. Enter `/aeroportal debug dump` on the client. Let the game render one more frame, then check the local `logs/aeroportal-render-debug.log`. A single capture works with `debugRenderLog` off.
3. Include mod versions, reproduction steps, a screenshot and relevant log excerpts in a report. Hide personal data, server addresses and private coordinates. **Iris is in development.** Note whether the problem also occurs with shaders disabled or Iris removed.
