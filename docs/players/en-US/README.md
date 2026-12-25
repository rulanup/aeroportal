# Aero Portals player guide

[简体中文](../zh-CN/README.md) · [Contents](../../README.md) · [Spatial Anchor](portals.md) · [Machines](machines.md) · [Compatibility](compatibility.md) · [Commands and fixes](reference.md)

For your first round trip, gather **32 iron ingots, 4 ender pearls and a flint and steel**. That gives you enough frames for two portals with 2 × 3 openings. To make a floor portal, tilt a doorway or undo a deletion, go to the [Spatial Anchor guide](portals.md).

## Installation and dependencies

This guide follows the `0.1.7` development source. Unless a test is identified, instructions describe the code. Check your particular combination in a test world. Look for **Aero Portals** in the mod list, with the ID `aeroportal`. The versions below describe the project setup. A development version number does not establish release availability or compatibility with other combinations.

| What you want | What to install | Where it goes |
| --- | --- | --- |
| Build, see through and cross portals | Minecraft **1.21.1**, Java **21**, NeoForge **21.1.249** and the full AeroPortal JAR | Install in your single-player instance. For multiplayer, use matching builds on the server and every client |
| Railways, lifts, rotation and fluid pipes | Create **6.0.10** and its dependencies | Both sides if used. See [Machines](machines.md) |
| Mekanism networks | Mekanism **10.7.19.85** and its dependencies | Both sides if used. You can choose it independently of Create |
| Moving structures | Sable and the vehicle mods required by your pack | Match [versions](compatibility.md) on both sides. The full AeroPortal JAR bundles the Sable Companion **1.6.0** library. Sable and your vehicle mods provide the actual structures |
| Client rendering | Optional Sodium **0.6.13** or **0.8.12** for NeoForge 1.21.1 | Client only. Check Sable and Veil first. **Iris compatibility is in development. Shader behavior remains unverified** |

1. Exit Minecraft and stop the server if you run one. Select the instance you actually play and check its game and Java versions. Try a new test world first. Back up an existing save before upgrading it.
2. Put the full AeroPortal `.jar` in the instance's `mods/` folder. Keep one matching copy and skip source archives, `-dev` builds and duplicates. On a multiplayer server, put the same build in its own `mods/` folder.
3. Start with the base setup. Check the mod list and find **Portal Frame** and **Portal Connector** on the **Aero Portals** creative tab. The connector is the tool called **Spatial Anchor** on its settings screen.
4. Check both directions using the walkthrough below. Then add the optional mods you need along with their dependencies. If your pack includes Immersive Portals, read about [delegation](compatibility.md) first. By default it can prevent native AeroPortal ignition and anchor operations.

With permission, you can get the tools for a test world directly.

```mcfunction
/give @s aeroportal:portal_frame 28
/give @s minecraft:flint_and_steel 1
/give @s aeroportal:portal_connector 1
```

## Crafting recipes

Use a 3 × 3 crafting table. Picking up an iron ingot unlocks the frame recipe in the recipe book. An eye of ender unlocks the connector recipe.

```text
Portal Frame × 8          Spatial Anchor × 1
┌───┬───┬───┐             ┌───┬───┬───┐
│ I │ I │ I │             │ A │ E │ A │
├───┼───┼───┤             ├───┼───┼───┤
│ I │ P │ I │             │ N │ S │ N │
├───┼───┼───┤             ├───┼───┼───┤
│ I │ I │ I │             │ A │ R │ A │
└───┴───┴───┘             └───┴───┴───┘
```

| Output | Ingredients per craft |
| --- | --- |
| `aeroportal:portal_frame` × 8 | I = 8 iron ingots, P = 1 ender pearl |
| `aeroportal:portal_connector` × 1 | A = 4 amethyst shards, E = 1 eye of ender, N = 2 netherite ingots, S = 1 nether star, R = 1 echo shard |

Use an **ender pearl** in the center of the frame recipe. The anchor takes an **eye of ender** at the top and an echo shard at the bottom. You can skip the anchor entirely for the ignition method.

## Light your first pair

**Build both frames before lighting either one.** Find two flat sites with room to step away from each exit. They can be in the same dimension or in different dimensions. For the latter, plan a route that gets you to the second frame in under five minutes.

```text
Front of A        Front of B         #  Portal Frame
# # # #           # # # #           .  Air
# . . #           # . . #           ↑  Click the top face of the sill
# . . #           # . . #
# ↑ . #           # ↑ . #
# # # #           # # # #

Light A inside  →  Pulsing frame  →  Same player lights B  →  Wait  →  A ↔ B
```

1. Build two upright rectangles of **Portal Frame** blocks. Each example measures 4 wide by 5 tall outside, **including all four corners**, with a 2 × 3 opening. Each takes 14 blocks. Four crafts give 32, leaving 4 spare after building both.
2. Stand on the side you intend to enter from. Without sneaking, use vanilla flint and steel on the top of the sill or the face of a side post that points into the opening. Look for a pulsing light and the opening dimensions. Avoid the front, outside and corner faces.
3. Have **the same player** light B within **5 minutes**. Match both clear dimensions. Swapping width and height won't work. You can switch tools between frames. Once the opening sequence starts, keep the second flint and steel in your inventory or off hand for about 26 game ticks (about 1.3 seconds at normal speed).
4. Wait for the two-way opening message. Walk through the middle, step clear of the exit, pause and return. Check both directions before attaching machinery. If terrain is still appearing, stay near the entrance and give the remote view time to fill in.

| Rule | What to do |
| --- | --- |
| Size | Clear width 1–19 blocks, clear height 2–19. Outside dimensions are 3–21 by 4–21. Each frame takes `2 × (clear width + clear height) + 4` blocks |
| Opening | Leave every interior cell as air. Remove grass, torches, fluids, tracks and equipment first. Keep each entire frame on one structure |
| Durability | Lighting A and successfully opening B each cost 1 base durability. Creative mode is free. Canceling does not refund A |
| Cancel | While waiting for B, sneak-use flint and steel on a frame block or log out. A timeout or broken frame also cancels the selection. Once opening starts, wait for the result |
| Pairing failed | Fix a mismatched B and retry within the time limit. If occupied, check for other players' pending frames, active portals and intersecting openings |

> **Stop machinery and retrieve equipment and contents from both openings before removing a portal.** Removing a static link in one dimension can silently clear blocks in the openings without drops. Breaking a Portal Frame breaks the pair. To keep the option to restore it, use [Remove entrance and undo](portals.md#remove-entrance-and-undo).

## Where to go next

| Goal or symptom | Guide |
| --- | --- |
| Make a frameless portal, floor portal or one-way shortcut, or open a chest through a portal | [Six modes and remote interaction](portals.md) |
| Rails fail to connect, a lift stops, a shaft stalls or a pipe carries nothing | [Build and troubleshoot machines](machines.md) |
| A ship leaves its portal behind, the view is black or terrain is missing | [Sable and rendering compatibility](compatibility.md) |
| A visible portal won't let you cross, you can't edit an old link, or you want to adjust visuals | [Commands, configuration and troubleshooting](reference.md) |
