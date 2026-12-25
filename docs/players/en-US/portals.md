# Spatial Anchor and interaction through portals

[Player guide](README.md) · [Machines](machines.md) · [Compatibility](compatibility.md) · [Commands and configuration](reference.md) · [简体中文](../zh-CN/portals.md)

Find **Portal Connector** (`aeroportal:portal_connector`) in your inventory. Hold it in your main hand, or put it in your off hand with an empty main hand. The main hand takes priority if you hold two. Each tool stores its own mode and draft. Put the anchor away before mining, attacking or using a block through a portal.

## Controls and modes

The steps below use the default controls. If you changed your bindings, right-click means Use, left-click means Attack and Shift means Sneak. Sneak-use an ordinary block to advance one mode. Check the tooltip for the current mode.

| Order | Mode | What to right-click |
| --- | --- | --- |
| 1 | [Three points](#three-points) | Pick an origin, a base edge and a height direction on each side. Good for tilted portals |
| 2 | [Quick rectangle](#quick-rectangle) | Pick opposite corners on each side. Good for walls and floors |
| 3 | [Frames](#frames) | Select outer corners or scan a closed obsidian ring |
| 4 | [Move entrance](#move-entrance) | Select a fixed entrance, slide it into position and place it |
| 5 | [Copy one-way entry](#copy-one-way-entry) | Select a fixed entrance and place another one leading to the same destination |
| 6 | [Remove entrance](#remove-entrance-and-undo) | Select an entrance, then aim at it again to confirm. The next mode is Three points |

- **Left-click** to undo one point or cancel a selection. Once the pair is complete, the draft ends. A left-click will not remove the new portal.
- **Sneak + left-click** opens Snapping. The default is `1/2` block. Buttons offer `1/1` through `1/10`, `1/16`, `1/32`, `1/64` and Free. Free disables grid and edge snapping. Air distance sets how far away you aim when no block is hit. It defaults to 5 blocks and ranges from 2 to 32. Choose **Done** to save.
- **Clear draft** takes two clicks in settings. This discards the locked A side and your current selection. Cycling modes preserves construction progress and cancels an editing target. If you see “Draft saved,” cycle back to the original mode or left-click to step back.
- **Awaiting server…** means the previous action is pending. Wait for the prompt to change before clicking again. Check the tooltip after switching slots or dimensions.

At the top of the screen, the first line shows mode, grid and dimensions. The second gives the next action. In Three points, `B  2/3` means A is locked and you should choose the direction of B's base. Cyan progress segments mark completed steps. A red warning means you need to adjust the current action.

## Before you draw

A is the first completed surface. B is the second. **Finish each side in one dimension on one structure.** Once A locks, take the same tool to another location or dimension for B. The last valid click creates `A ↔ B` automatically. No extra sneak-click is needed. You can switch construction modes after completing A if the clear width and height still match individually.

Free-built portals can be **0.5–32 blocks** wide and high. Editing reach is **64 blocks**. Stay in loaded areas, inside the world border and within build height. The two surfaces cannot overlap. A small drawing may be too small for a player. Start with 2 × 3 blocks and leave a safe landing on both sides.

### Three points

```text
       A                         B
  3 ─────────┐             6 ─────────┐
  ↑          │             ↑          │
  │          │             │          │
  1 ───────→ 2             4 ───────→ 5
  Start    Width           Start    Direction
```

1. Right-click `1` at the lower left. Aim 2 blocks to the right and click `2` to set the width.
2. Click `3` about 3 blocks above `1`. Only the distance perpendicular to the base counts. Keep the point off the line through `1` and `2`. Aim farther forward or back to tilt the surface. For a horizontal portal, use three points at the same elevation.
3. Check the locked dimensions of A. At the other site, click `4`, point along the desired base and click `5`. Aim on the gold ring to choose the top edge and click `6`. B takes its width and height from A. Using the same point order on both sides helps keep the exit oriented as expected.

### Quick rectangle

```text
  ┌──────── 2              ┌──────── 4
  │       ↗ │              │       ↗ │
  │   ↗     │              │   ↗     │
  1 ────────┘              3 ────────┘
```

1. Face a wall or look down at a floor. Right-click `1` to set the plane. Starting in air uses the coordinate axis closest to your line of sight as the surface normal.
2. Move the crosshair diagonally to `2` on that plane and click again. Move in both directions along the surface. Two separate clicks are enough.
3. At B, click `3` and aim toward the quadrant where you want the rectangle to extend, then click `4`. A sets the size. **Wall +0.5** means the tool moved the surface half a block into the adjacent air layer toward you. Check where it actually landed before aligning machines.

### Frames

| Material | How to select each side | Size and checks |
| --- | --- | --- |
| Portal Frame | Stand on the entrance side. Click the bottom-left and top-right **outer corner blocks**, then repeat at the other site | Use opposite corners in one vertical plane. Outside width 3–21 and height 4–21 give a clear width of 1–19 and height of 2–19. The anchor derives size from corners. Flint and steel checks the entire rim |
| Regular obsidian | Complete all four edges and clear the inside. Click a side block adjacent to the opening once per side, preferably on the inside face | The scanner allows missing outer corners. Vertical openings can be 1–21 wide and 2–21 high. Both horizontal spans can be 1–21. Select with the anchor to avoid lighting a vanilla Nether portal |

For a ship, see the [dock and cabin example](compatibility.md). Assemble the structure before clicking blocks on its hull.

## Edit an existing entrance

The creator and operators with permission level 2 or higher can edit with the anchor. An operator can [assign an unowned legacy portal](reference.md#administration-commands). Arrows show which way you can enter. `A ↔ B` consists of two records, `A → B` and `B → A`.

### Move entrance

1. Face the fixed entrance A and right-click to grab a point. The coordinate axis closest to your initial line of sight sets the normal of the movement plane. Facing a vertical entrance squarely usually lets you slide it sideways or up and down.
2. Follow the preview and right-click again to place it. You can also hold Use, drag and release once the preview is valid. Left-click to cancel. To change the plane, cancel and grab from another angle.
3. Check `A′ ↔ B`. The entrance keeps its size and orientation. The matching return updates, while physical frames and machinery stay put. Move within the original dimension. Keep the old and new centers within reach and both sites loaded. Remove chests, machines and other block entities from the openings first.

### Copy one-way entry

Right-click A, then aim at a new site C and right-click to place it. Aim at the bottom midpoint for a vertical surface or the center for a horizontal one. The copy keeps the dimensions and faces according to the placement surface. The original pair stays intact. A ship-bound entrance cannot be the source of a move or copy.

```text
Before       A ↔ B
After        A ↔ B ← C
Enter C      C → B     Going back through B takes you to A
```

The copy is a separate link. Plan a way home from C before changing the original pair, especially if the exit is in an enclosed room.

### Remove entrance and undo

> **Stop machines, empty containers and recover any equipment you want to keep.** With default settings, deleting a static link within one dimension can silently clear loaded opening cells at either end when no other link shares them. Check both sides even when removing one entrance. Undo restores links and ownership only. It cannot recover blocks, machines or items.

1. Select **Remove entrance**. Right-click A and check the red outlines in your current dimension. Left-click cancels. The remote outline may be invisible across dimensions, but the default action still affects both entrances.
2. Aim at **the same entrance** again. **Sneaking at confirmation determines the scope.** For one side only, you can hold Sneak throughout selection and confirmation.

| Crosshair target | Action | Result |
| --- | --- | --- |
| Selected A of a two-way pair | Right-click to confirm | Remove both entrances of this pair |
| Selected A of a two-way pair | Sneak + right-click to confirm | Remove only `A → B`. B still leads to A's former location. There is no entrance back at A |
| Selected one-way entrance C | Right-click to confirm | Remove C alone. Independent links to the same destination remain |
| Open air with no block or portal targeted | Sneak + right-click | Restore your most recent confirmed anchor deletion |
| Ordinary block with no portal in front | Sneak + right-click | Cycle to the next mode |

**The restore window is 6,000 game ticks**, about 5 minutes at normal speed. Each player gets one record. A new confirmed deletion replaces the last, and stopping the server clears it. Aim at empty sky away from portals. The original frames, moving structures, permissions and remaining return link must still be valid. If the site is occupied, remove new obstructions, resolve overlapping portals or pending ignition attempts and retry before time runs out.

Breaking a Portal Frame unlinks the pair. **Breaking blocks, using removal commands, retargeting and moving an entrance do not create an undo record.**

## Interact through a portal

Put the anchor away, stand near the entrance and aim at a block just beyond the exit. Try a lever with empty hands first. Then try opening a chest, placing a block or holding Attack to mine. To place a block next to an interactive block, hold the building material and sneak-use the target. Wait for a stable view and block outline. The server may reject an action while distant or cross-dimensional terrain is loading.

```text
Eye ── 1.5 blocks ── A  →  B ── 2 blocks ── Target block center
                   Total reach used = 3.5 blocks
```

The two distances together must fit your block interaction reach, capped at 8 blocks. The anchor's 64-block reach applies only to editing. Move if a nearer block or entity obscures the target. Food, bows and shields can start their own actions first, so try emptying both hands. Custom machine menus and interactions through multiple nested portals need separate verification.
