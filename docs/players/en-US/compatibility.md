# Ship portals and client compatibility

[Player guide](README.md) · [Building and editing](portals.md) · [Machinery](machines.md) · [Commands and settings](reference.md) · [简体中文](../zh-CN/compatibility.md)

AeroPortal alone can link two fixed locations. **Sable lets a portal move with a structure. Sodium affects client rendering. Iris integration is in development.** The test results below describe specific combinations from earlier project builds. The current development build and other modpacks still need separate verification.

## Choose a setup

| Goal | Where to install | What to expect |
| --- | --- | --- |
| Fixed portals and ordinary views | Install the same AeroPortal build on the client and server | For a baseline, try a client without Sodium or shaders first |
| A portal that moves with a ship | Install matching versions of Sable, a shipbuilding mod such as Create Aeronautics, and their dependencies on both sides | AeroPortal bundles the Sable Companion 1.6.0 library. Building a ship still requires Sable itself and the appropriate gameplay mods |
| Sodium terrain rendering | Client only. Choose a NeoForge build for Minecraft 1.21.1 | Only the two versions below enable the dedicated integration. Do not combine Sodium and Embeddium |
| Iris and shader packs | **In development** | No shader combination is recommended yet. An experimental feature appearing in the log does not establish that portal lighting, shadows or cross-dimensional views work |

### Match Sodium to your other mods

Each row describes a combination from the project records. Sodium alone does not require the other three mods. If you use Sable, keep its bundled Veil and avoid installing a second copy.

| Sodium | Sable | Bundled Veil | Aeronautics version example | Examples of previous checks |
| --- | --- | --- | --- | --- |
| `0.6.13` | `1.2.2` | `4.0.0` | `1.2.1` | Ordinary views, ship portals, same-dimension Create elevators |
| `0.8.12` | `2.0.5` | `4.3.2` | `1.3.1` | Local, distant and cross-dimensional views, nested portals, moving portals |

A separate **0.1.6-Hotfix1** run used NeoForge `21.1.230`, Sodium `0.8.12`, Sable `2.0.1`, Aeronautics `1.3.2` and Create `6.0.10`. The same test world was also checked without Sodium. The checks included Overworld–End round trips, a 512-block portal and reopening the save. The project build target remains NeoForge `21.1.249`.

Sable 2.0.5 rejects Sodium 0.6.13. Sodium 0.8.14 and 0.8.15 both skip the dedicated integration and require a newer NeoForge than the project's 21.1.249 build target. Check the exact versions before updating.

1. In a test world, build two nearby fixed portals. Place a brightly colored solid block next to the exit. Verify that you can see it and walk through both ways.
2. Close the client, add one Sodium file from the table, then restart and compare the same view. Leave Sodium off the server.
3. Press `F3` and find the `AeroPortal … synced` line. The suffix `/ Sodium` means AeroPortal recognized a version with dedicated integration. `/ unsupported Sodium` means the integration was skipped and portal views may be incomplete. With Sodium absent there is no Sodium suffix.

## Link a dock and a ship

This example follows the **Frames** mode in the current source. Use the Spatial Anchor (called **Portal Connector** in the inventory). Build two frames in the same dimension, each with an opening 2 blocks wide and 3 blocks tall. Each takes 14 Portal Frame blocks, for 28 total. Place frame blocks at `#` and at each number. Leave `.` empty. The numbers show the right-click order.

```text
 A                     B
###2                  ###4
#..#                  #..#
#..#       <-->       #..#
#..#                  #..#
1###                  3###
```

1. Build A on the dock and B in the cabin. Follow your shipbuilding mod's assembly procedure so that all of B belongs to one Sable structure. Stop the ship, keep both locations loaded and leave standing room on each side of both openings.
2. Start with an anchor with no draft. Sneak and right-click an ordinary block until the mode reads **Frames**. Face the dock frame from the side you intend to enter. Right-click `1`, then the diagonally opposite corner `2`. Check the dimensions of A in the tooltip.
3. Board the ship with the same anchor. Right-click the actual frame blocks on the ship at `3` and `4`. Wait for the two-way link confirmation. Keep both corners of each opening on the same structure. A corner on the dock and a corner on the ship cannot define one opening.
4. Walk through both ways before moving the ship. Move it slowly a short distance and check that B stays aligned and you can land on the deck. To connect two ships, build A on a second assembled ship and select both corners on each vessel in turn.

For **Three points** and **Quick rectangle**, start by aiming directly at a block on the ship. Starting in the air beside it can leave the portal fixed in the world. Left-click to undo a misplaced point and aim again.

**Stop the ship before changing the installation.** A ship-mounted entrance cannot be the source for **Move entrance** or **Copy one-way entry**. To reposition it on the ship, first review [how removal affects the pair](portals.md), then link the new location. Keep the frame and the assembled ship intact if you still need the existing portal.

Previous checks include same-dimension crossings from a ship to a fixed exit and between two moving structures. Dedicated-server checks used a local connection. High latency, high speeds, scaled structures and moving portals across dimensions need separate verification. A portal moving with a ship does not establish that an entire ship can travel through it or that [machinery for fixed portals](machines.md) works on a ship.

## Watch another ship through a portal

A ship near the exit can appear in the view even if it has no portal of its own. Stand within about 24 blocks of the starting corner of the entrance and let the terrain and hull fill in. Remote views read loaded structures only. Keeping a portal open does not keep those ships permanently loaded.

| What you are looking at | How to check it |
| --- | --- |
| A ship already tracked by your client in the same dimension | Sable draws it directly. Visit the exit and compare the ship's orientation and blocks |
| A ship in another dimension or outside local tracking | Remote views use snapshots of blocks and poses. Chests and other block entities that need a special renderer can be missing from the view. Check the actual location before assuming a block is gone |
| Create machinery on a ship | With Create 6.0.10 on both sides, the remote animation code covers shafts, small and large cogwheels, and mechanical arms. Arms send the held item type without custom components. Check power and output at the machine to confirm it is working |

## Other mods and troubleshooting

| Symptom | What to try first |
| --- | --- |
| The ship moves but the portal stays at the dock | Press `F3`. If you see `sable: absent`, check that the client loaded Sable itself. Otherwise confirm the ship was assembled before linking and that the first point hit the ship. `sable direct/fallback` counts velocity sources and cannot confirm an individual attachment |
| “Dimension or structure unavailable” | Have players approach the ships at both ends and wait for them to load. If even fixed portals refuse ignition or confirmation, check Immersive Portals below |
| You glimpse the exit and snap back | Clear the landing area, stop the ship and compare the AeroPortal builds on the server and client. The camera can cross before the server confirms movement. If this only happens in motion, note the direction of each ship and your network latency |
| Armor stands or chests vanish through a nearby same-dimension portal | With a listed Sodium build and EntityCulling 1.10.5, portal views handle occlusion separately from your main camera. For other versions, compare with EntityCulling disabled in a test client. Distant and cross-dimensional snapshots have the separate limitations above |
| The anchor sits incorrectly in a third-person model's hand | Yes Steve Model (YSM) integration adjusts the grip in both hands. Previous checks covered point selection, dual wielding and hand swaps with YSM 2.6.5 and Sodium 0.8.12. Compare with the default player model, then check the custom model's hand attachment |
| The outer view works but inner portals are black | The default limit is 4 levels. Below 8 FPS the client can step down to 1. Reduce the number of portals in view, let the frame rate recover, then check [recursion settings](reference.md#common-settings) |
| A narrow gap appears briefly on the horizon as you exit | This has occurred with ship portals on Sodium 0.6.13. Stop and let neighboring chunks fill in. If the gap persists, note the location and viewing direction and compare without Sodium |
| The log reports a `veil:light/indirect_sphere` compilation failure | This was recorded on Intel UHD graphics, including runs without Sodium. Record the GPU and driver version. Check ordinary portal views and Veil lighting separately |

### Existing portals stop working after installing Immersive Portals

The default `delegateToImmersivePortals = true` takes effect when AeroPortal detects any of `imm_ptl`, `immersive_portals_core` or `q_misc_util`. AeroPortal then disables its own portal rendering, crossing prediction, teleportation and cross-portal collision. It also rejects frame ignition, anchor confirmation and undoing a deletion. **Immersive Portals does not automatically import your AeroPortal links.**

- To use Immersive Portals, build with its own tools. The AeroPortal rail, elevator and pipe tutorials do not apply to those portals.
- To use AeroPortal, first check a test setup without these modules. If the pack requires them, have the admin and players review the [common settings](reference.md) together. Setting this option to `false` disables delegation. Running both systems together still needs verification.

### Before reporting a rendering problem

Keep the affected portal in view and run the client command `/aeroportal debug dump`. Wait for the next frame to write to `logs/aeroportal-render-debug.log`. Include an `F3` screenshot, mod versions, the dimensions at both ends, which ends move, whether the crossing changes dimensions, and whether it happens without Iris and shaders. For position corrections, include matching excerpts from the client and server logs. Redact personal information before sharing.

[Project Sodium test notes (Chinese)](../../SODIUM.md) · [Back to the player guide](README.md)
