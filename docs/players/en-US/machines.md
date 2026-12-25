# Create and Mekanism through portals

[Player guide](README.md) · [Portals and the anchor](portals.md) · [Mod compatibility](compatibility.md) · [Commands and settings](reference.md) · [简体中文](../zh-CN/machines.md)

Start with two stationary upright AeroPortal openings of equal size. Walk through and back before adding machinery. Prepare a safe landing before approaching a horizontal opening over a drop. For an existing build, jump to [troubleshooting](#troubleshooting). These examples use Minecraft 1.21.1, a full build of AeroPortal and the relevant gameplay mod. The reference versions are Create 6.0.10 and Mekanism 10.7.19.85. Install the mod you use and its dependencies. To transfer fluid between the two mods, install both.

| Build | Portal layout | Where to put the connection |
| --- | --- | --- |
| [Train tracks](#trains) | Upright, two-way, within or between dimensions | Run straight track up to the portal face |
| [Elevator](#lifts) | Horizontal, within or between dimensions, including multiple pairs | Put the entrance directly below the pulley and continue the shaft below the exit |
| [Rope Pulley](#lifts) | One horizontal pair in the same dimension | Lower the platform through the opening from above |
| [Rotational power](#kinetics) | Same dimension only, start with parallel upright portals | Place the shafts inside the openings |
| [Create fluids](#pipes) and [Mekanism lines](#mekanism) | Aligned to the block grid, within or between dimensions | Start with an empty opening and a pipe touching each portal face |

Build these portals in the fixed world, off any [Sable structure](compatibility.md), even one that is parked. When Immersive Portals takes over, AeroPortal disables its rail, lift and pipe connections.

> **Shut down before editing a portal.** Drive trains completely clear, return the elevator to the pulley side, stop pumps, drain lines and recover equipment from both openings. With the default settings, removing a stationary same-dimension portal can clear blocks inside the opening without dropping them. The anchor's undo restores the portals and their links only.

<a id="trains"></a>

## Train tracks

### Start with a straight approach

1. Build two upright frames with room for the entire train and its passengers. A 5 × 5 opening uses 24 frame blocks, or 48 for the pair. Light each frame from the side where you plan to lay track and complete the two-way link.
2. Bring the top of the track bed level with the top of the bottom frame blocks. Lay Create **Train Track** along the centerline. Keep the last piece horizontal and perpendicular to the portal face. Leave the opening itself empty.
3. Check the matching position at the same height above the other sill. An empty spot can receive an exit track. An existing unbound straight track on the correct axis can also link up. Extend the line from there to your station. If B turns 90°, turn the track with it.

```text
Top view. Each frame was lit from the track side. Arrows show travel.

Station A ── [track][last piece] → | A |  ···  | B | → [exit track][track] ── Station B
```

4. Assemble one short carriage at a Train Station on the A side. Add bogeys, a deck, Train Controls and a seat facing the controls. Secure the body with Super Glue. Sit down, use the controls with an empty hand and approach slowly. Stop once the whole carriage is clear, reverse through the portal, then stop and sneak to dismount.
5. Check that you can drive in both directions before adding more carriages. If you ride or drive standing up, keep your feet on the deck. During a dimension change the train may pause while the exit chunks, seat or deck load. Let the view settle before using the controls again.

### Run a curve through the opening

Lay a complete Create curve in the entry world. Plan for the arc to cross the future portal plane once, inside the opening. Then use the Spatial Anchor to link two upright portals in both directions. Leave the mapped end of the curve empty or provide matching track there. The route splits at the intersection and retains the original connection. **Keep the far end of the original curve in the entry world.**

A curve that grazes the plane in the middle, crosses it repeatedly, maps its end off the block grid or uses extra smoothing may fail to connect. There is separate handling for a tangent at the end of a curve. For a first build, aim for a clear crossing. To isolate a problem, move the bend back and use a short straight approach.

<a id="lifts"></a>

## Elevators and Rope Pulleys

```text
Side view                       Top view at a landing

   [Elevator Pulley]               +-----------+
           ↓                       | .   .   . |
     [car] →← [upper contact]      | .   R   C>|<F
   ===== portal A =====            | .   .   . |
                                   +-----------+
   ===== portal B =====            R rope center    C car contact
           ↓                       F fixed landing contact
              [lower contact]
```

1. Set anchor snapping to `1/1`. Use three points on block edges at the same height to draw a horizontal portal. Try a 5 × 5 opening for a 3 × 3 car. Draw a horizontal exit as well. The center of the rope must map to a block center. You can rotate the exit horizontally in 90° steps. If only one side shows a `+0.5` offset, check for a half-block mismatch. Redraw both openings over clear shafts if needed.
2. Center the **Elevator Pulley** over the entrance. Build the car between them. Glue together the deck, a Redstone Contact at its edge, Contraption Controls and an optional seat. Leave clearance for both the car and its passengers.
3. At each landing, place a fixed Redstone Contact F just outside the car. It should be **at the same height as C, one block over, facing C head-on**. Keep F out of the glue area. If the exit turns the car’s east side south, move F to the south side and face it north.
4. Supply rotation and use the pulley with an empty hand to assemble. Once both ends load and the shafts bind, correctly placed landing contacts convert to Elevator Contacts. Add them before or after assembly. Right-click to give each stop a distinct short name, such as `2`, `1` or `B`.
5. Stand on the deck or sit down. Aim at the Contraption Controls, scroll to a floor and press Use to confirm. Ride between adjacent floors and back. Then send a redstone pulse to a fixed contact at a remote landing to call the car. On first use or after upgrading an old installation, run it near the pulley first to establish the link.

**Multiple shafts.** The rope continues down from B. Place the next entrance below that exit. Floors follow the total length of rope paid out, so comparing Y coordinates between dimensions can be misleading. A repeated portal pair, Create’s maximum rope length or an opening too small for the rotated car can cut the route short. A registered remote call can temporarily wake the pulley chunk and wait up to 600 server ticks (about 30 seconds at 20 TPS).

**Ordinary Rope Pulley.** Glue a platform together below the pulley, lower it through the opening and reverse the pulley to bring it back. Use a single horizontal pair in the same dimension. For floor selection, multiple pairs or travel between dimensions, use an Elevator Pulley.

<a id="kinetics"></a>

## Transmit rotation with shafts

Face each upright portal from the side where you stood when lighting it. Reverse the column order and keep the row. In an opening three blocks wide, `1 ↔ 3` and `2 ↔ 2`. The shafts marked `S` sit **in the same block layer as the frame**.

```text
     A                  B
   [1] ──────────────→ [3]
   [2] ──────────────→ [2]
   [3] ──────────────→ [1]

Center lane    Source ── [S in A] ··· [S in B] ── Encased Fan
```

1. Use two parallel portals within one dimension. Keep both chunks loaded. Place a Shaft in the center column of A with its axis pointing through the opening.
2. Check the corresponding cell at B. With default aperture mirroring, a matching shaft may already be there. If it is missing, check the portals and chunks, then add a shaft on the correct axis. Removing a block can also remove its counterpart. Keep valuable equipment outside the opening.
3. Connect a power source at A and a load such as an Encased Fan at B. Check for rotation, then check Create’s stress and overload indicators. Both shafts turn at the same speed (1:1). The sign depends on the portal and shaft orientations. Add gears outside the portal for a speed change or reversal.

Shafts placed only in front of the frame will not couple this way. The two axes must align after the portal’s rotation. Mekanism Universal Cables can carry electrical energy between dimensions, but do not carry Create shaft speed.

<a id="pipes"></a>

## Create Fluid Pipes and Mechanical Pumps

Use equal openings with whole-block widths and heights, aligned to the block axes. Start with an odd width and place the pipes in the center to avoid left-right mistakes. Off-center pipes use the same column mapping as shafts. For a turn or a wall-to-floor connection, turn the pipe ends to face the new plane.

```text
Top view. Arrows show water flow. Each ○ is an empty opening cell.

[full tank] → [pump] → [pipe] → ○A  ···  B○ → [pipe] → [empty tank]
```

1. Place one Fluid Pipe immediately outside each opening, facing the portal. Alternatively, put both pipes inside their openings. Keep the faces used for transfer clear. A local machine, tank or pipe already connected to that face takes priority.
2. Connect two Fluid Tanks as shown. Add a **Mechanical Pump** at A pointing toward the portal and supply rotation. Test with a little water. Look for a drop at A and a rise at B. Flip the pump to draw water back from B.
3. Add Smart Fluid Pipes or Fluid Valves after the basic test. The route checks filter and valve states. Contain any open outlet at the far end before pumping. To chain pairs, lay physical pipes from the first exit to the next entrance in the intermediate world.

The search on the far side is limited by Create’s pump range and a maximum of 1,024 visited nodes. Shorten the line, remove branches and filters, then restore one section at a time.

<a id="mekanism"></a>

## Five Mekanism lines

Use the same pipe positions as above. Check each connection with the **Configurator**. Start with both portal-facing ends on Normal. None disconnects a face. To extract items from a chest, set the **face touching the source chest** to Pull. Set the receiving machine’s attached face to input for the right resource type.

```text
Logistical Transporters. Parentheses mark the connection on each end.

[Source chest] → (Pull)[line](Normal) → A  ···  B → (Normal)[line](Normal) → [Empty chest]
```

Test this short route with one item. When you substitute a machine, also enable input or output on the connected side in its side configuration. For fluids or chemicals, enable ejection on the source tank or set the pipe face against that tank to Pull.

| Line | First transfer | If nothing arrives |
| --- | --- | --- |
| Mechanical Pipe | Run water from a full tank through pipes and the portal into an empty tank. Either end can instead use a Create Fluid Pipe with a Mechanical Pump to push or draw fluid | Check for incompatible residual fluids, especially water and lava |
| Logistical Transporter | Put one item in the source chest and an empty chest at the far end. Check both counts | If both ends are colored, match the colors. The far network needs a reachable destination with free space. Loops and routing probes beyond 32 network levels are rejected |
| Pressurized Tube | Send a single chemical to an empty Chemical Tank | Check the input side and existing contents. Hydrogen and oxygen cannot share the line |
| Universal Cable | Connect a power source and an Energy Cube with spare capacity | Check the input side, free capacity and one-way settings. A Push face only sends |
| Thermodynamic Conductor | Attach a heat source at one end and a receiver at the other. Watch the receiving temperature | Check the connections and temperature difference. Heat still dissipates into the environment |

Each side keeps its own network ID. Fluids, chemicals and energy favor networks with receivers. When both directions are open and neither side has priority, the networks tend to balance by proportion of capacity filled. Check the contents of the receiving machine to confirm delivery.

<a id="troubleshooting"></a>

## Troubleshoot a connection

| Symptom | Checks, in order |
| --- | --- |
| Players can cross but no machinery works | Check the AeroPortal build and gameplay mods on the server and client. A development build may omit integrations. Check Immersive Portals delegation in [settings](reference.md) and `enableCrossDimension` for pipes between dimensions |
| Train stops at the portal | Allow the exit to load. Check that the pair is still two-way and both end tracks face their portals at matching heights. Clear obstructions, overlapping portals and adjacent competing portals. Track inside the opening alone cannot replace the approach track |
| Elevator stops or a floor is missing | Check the space below the exit, headroom, rope length, contact direction and whether a landing contact was glued to the car. Load the pulley and exit chunks together and check for a second elevator using the same column. After switching dimensions, wait for the car and passengers to arrive before selecting another floor |
| The car reaches the floor but the camera lags behind | Check the versions actually loaded on the client. Only Create `6.0.10` with Flywheel `1.0.6` activates the dedicated lift camera and projection adjustments. Look for `Leaving the lift camera unchanged` in the log |
| Drive shaft turns but the load stays still | Check that both gates are fixed in the same dimension. Inspect the shafts inside both openings, their axes, chunk loading and stress. Retry with parallel portals |
| Changing a pipe face seems to do nothing | Give the network time to recalculate. It normally rescans every 10 server ticks. Match the line types or use two fluid lines and give each port just one partner |
| Flow stops when you walk away | Retest within 64 blocks of a pipe end. A nearby living player or an independently force-loaded starting chunk can trigger temporary loading of remote chunks. These lines do not keep the entire route loaded permanently |

### Verification scope

Historical 0.1.3 client runs covered a single carriage on straight track between dimensions, two carriages on a same-dimension turn, a single carriage on a same-dimension oblique curve, and standing and seated elevator rides. Scripts prepared the scenes and inserted the curve connection. Rotation and pipe networks have server test records. Pipe visuals, filters and valves were not individually checked by hand. This guide follows the current source. The development build has not been retested for this guide. Iris compatibility is still in development.
