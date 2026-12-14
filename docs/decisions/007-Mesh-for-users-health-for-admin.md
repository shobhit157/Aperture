# 007 · Mesh for users, health for admin

**Date:** 2026-12-14 · **Status:** accepted · **Affects:** Dashboard (D2–D4), Phase U, future scale work

## Context

The dashboard's main picture has been the live mesh: peers on a ring, lines between them.
While designing for more transfers and more users (mockups made on 2026-12-13), three problems showed up:

1. **Transfers are the wrong thing to draw.** Two peers share **one Iroh connection**; transfers and chat ride on it.
   Ten transfers between the same two bots should be one line, not ten.
2. **A mesh stops being readable at scale.** Up to ~150 peers it works. At ~200 it only works with problems highlighted.
   At 1,000+ it becomes a "hairball": lines cover each other and a broken connection can't be found. 3D doesn't fix this.
3. **The admin's questions aren't answered by a picture of the network.** "Is it healthy? Did it get worse? Who is affected and why?"
   need numbers, trends and breakdowns, not lines.

## Decision

**The mesh is a user feature. The admin dashboard is health-first.**

| | User app (Phase U) | Admin dashboard (D2–D4) |
|---|---|---|
| Main question | "Where is my file going, and am I connected well?" | "Is the network healthy, and if not, where and why?" |
| Main view | **My mesh**: my connections only, direct vs relay, live speed, flowing dots, hole-punch replay, proof card | **Health**: key numbers with targets, what changed, needs attention, events, charts with deploy markers, server health |
| Mesh | The star feature (always small: one person's world) | A small **test-lab view** for our ~20 bots, not the main screen |
| Unit drawn | Connections (one line per peer pair) | Connections, only in the lab view and the single-peer lookup |

### Admin: what replaces "watch the mesh"

1. **Key numbers with targets**: hole-punch success, bytes on relay, time to connect, transfer success, RTT, broken connections per minute.
   Green / amber / red against a target.
2. **What changed**: an automatic summary of the last 10 minutes (joins, leaves, relay share, failures, deploys).
3. **Needs attention**: only transfers and connections a person must look at (failed, stuck, retrying, slow), with the rule that flagged each.
4. **Transfer cards**: one horizontal card per transfer, opened for stage bar, timeline and speed graph (detail loaded on click).
5. **Charts with markers**: deploys and incidents drawn on the timeline.
6. **Server health**: pods, Redis, CPU/memory, errors.
7. **Single-peer lookup**: search one bot or user to see only its connections. This is the one place the admin gets a mesh at any scale.

### Later, at large scale (not planned yet)

Slices by group (pod, NAT type, app version, region), "what's different about the bad ones", alerts in Grafana,
metrics without user IDs, full detail kept only for failures plus a small sample of healthy connections,
and the connection matrix / group flow (chord) views instead of a mesh.

## Consequences

- **D2** focuses on health and transfer cards. The ring mesh stays as the lab view for B4 bot tests.
- **peer-app** should report **connection events** (opened, path changed, broke, closed, RTT sample), not only transfer progress.
  Needed by both sides: the user's mesh and the admin's numbers.
- **Phase U** gets the mesh work: "my connections", live speed, hole-punch replay, proof card.
- The 3D mesh stays an optional **learning / showcase** view.

## Mockups (claude.ai artifacts, 2026-12-13)

- *Aperture control room*: health-first home for ~20 bots (tiles, what changed, time travel, deploy markers, chaos tests, cost meter)
- *Aperture transfer cards*, *Aperture transfers at scale*: transfer cards and the 1,000+ transfer view
- *Aperture connection views*: matrix vs chord vs mesh with the same 240 peers
- *Aperture at 20,000 users*: key numbers, slices, what's different, single-user lookup
- *Aperture user app simulation*: two users with the per-user mesh
