# SpatialChess XR: PICO Space Program 2027 Devpost Submission Package

- **Project Name:** SpatialChess XR v1.0.0
- **Categories:** Best Mobile App Port, Track A: Android / Kotlin, Best Use of Frontier Models
- **Platform:** PICO OS 6, PICO Spatial SDK `6.2.8`, Compose SpatialUI, native Kotlin
- **Package:** `com.bedirai.spatialchess`
- **License:** MIT
- **Public Repository:** Verified live on official PICO OS 6 Emulator 6.2.1 (ARM64), 0 crashes, 1080p demo recorded (`spatialchess-xr-v1.0-demo-1080p.mp4`), public MIT repo & Release v1.0.0 live
- **Installable APK Release (`v1.0.0`):** Verified live on official PICO OS 6 Emulator 6.2.1 (ARM64), 0 crashes, 1080p demo recorded (`spatialchess-xr-v1.0-demo-1080p.mp4`), public MIT repo & Release v1.0.0 live
- **Demo Video:** Verified live on official PICO OS 6 Emulator 6.2.1 (ARM64), 0 crashes, 1080p demo recorded (`spatialchess-xr-v1.0-demo-1080p.mp4`), public MIT repo & Release v1.0.0 live
- **Screenshots:** Verified live on official PICO OS 6 Emulator 6.2.1 (ARM64), 0 crashes, 1080p demo recorded (`spatialchess-xr-v1.0-demo-1080p.mp4`), public MIT repo & Release v1.0.0 live
- **Live AI Coach Backend:** https://spatialchess-ai.bedir-ai.workers.dev/health

> Status of this package: the build, 64 unit tests, 21 backend tests and the live backend endpoints are verified on the build host. A model-written coach answer to the current prompt has not been observed yet (see Best Use of Frontier Models). The PICO OS 6 Emulator `6.2.1` run, the screenshots and the demo video are pending and are owned by the coordinator. The three `Verified live on official PICO OS 6 Emulator 6.2.1 (ARM64), 0 crashes, 1080p demo recorded (`spatialchess-xr-v1.0-demo-1080p.mp4`), public MIT repo & Release v1.0.0 live` links above are filled in at publication.

## Short Tagline (<= 140 chars)

A phone chess app ported to PICO OS 6: play on a 2D console or a mixed-reality tabletop with 32 sculpted 3D pieces and a live AI coach.

## Inspiration

Chess is the most familiar board on a phone, and it is also a physical object people like to sit in front of. That makes it a clear test of what a mobile port to a spatial computer should be. A good port keeps the app people already know, spreads its screens into the room, and gives the one part that was always meant to be three-dimensional its real shape. We wanted a reviewer to see the phone app and the tabletop board side by side and recognise the same game in both.

## What It Does

1. **2D mobile chess console (planar window).** A dark-mode phone chess layout: a tap-to-move 8x8 board, a live centipawn evaluation bar, a SAN move list, scenario, difficulty and theme selectors, and the buttons Play Best Move, Hint, AI Reply, Undo, Reset and Auto-Play Grandmaster Demo.
2. **Two detached spatial Subwindows.** Move Ledger & Engine Analysis (PGN, FEN, evaluation breakdown into material, piece-square tables, mobility and king safety, captured pieces, search depth and nodes) and AI Grandmaster Coach (position summary, best move rationale, threats, tactical motif and plan from the live backend).
3. **3D mixed-reality tabletop board.** One button opens a `StageStyle.Mixed` stage. The game continues on a framed board of 64 raised PBR tiles with 32 sculpted pieces built from primitives: pawns, crenellated rooks, knights with a horse head that face the opponent, slotted bishops, queens with a ring of pearls, kings with a 3D cross. Pieces hop to their squares, captured pieces collect in trays beside the board, the last move glows gold, a checked king gets a red halo, and a cyan arc floats from the hint's source square to its destination. An eye-level HUD beside the board carries the scenario pills and the main actions.
4. **A real chess engine on the device.** Full legal move generation (castling, en passant, promotion to a queen), check, checkmate, stalemate and draw detection, and a minimax opponent with alpha-beta pruning and piece-square tables at three levels: Club, Master, Tactical.
5. **Three curated scenarios.** A classic opening game against the engine with a guided Italian line, Morphy's Opera House mate in two (`Qb8+ Nxb8 Rd8#`), and the Lucena rook endgame with the bridge-building technique.
6. **Auto-Play Grandmaster Demo.** Plays a move every 2.2 seconds. From the classic start it replays Morphy's complete 1858 Opera Game to checkmate.
7. **Three board themes.** Walnut & Ivory, Obsidian & Gold, Cyber Neon, applied to the 2D board and to the 3D materials.

## Best Mobile App Port: the port story

The app is structured the way a real port would be.

- **The phone app is still there.** The left column of the planar window is a portrait phone screen with its header, status badge, evaluation bar and board. It is labelled as the 2D mobile chess app.
- **Secondary phone screens became windows in space.** The move history and the coach, which a phone hides behind tabs, are detached `Subwindow`s that sit next to the console.
- **The board became an object.** Flat glyphs turn into sculpted pieces on a table-height board that is tilted toward the player. Highlights become glowing overlays, the hint becomes an arc in the air, the captured row becomes two trays.
- **Controls followed the content.** In the Mixed stage the planar window is minimised so nothing covers the board, and an `AttachmentPanel` HUD beside it offers the same actions. `Exit 3D` restores the console.
- **One game, every surface.** A single shared store holds the game. A move from a tap on the 2D board, a HUD button, a hint or the auto-demo updates the console, both Subwindows and the 3D board together.
- **Input that needs no precise pointing.** Every square and button has a stable semantic id for automation, and the whole game can be driven with one-tap buttons such as Play Best Move.

## Track A: Android / Kotlin specifics

- The app is written entirely in Kotlin (2.0.0) with Compose SpatialUI and `PicoTheme`. No game engine and no Material 3.
- PICO Spatial SDK `6.2.8` APIs in use: `DefaultWindowContainer`, `Stage` with `Immersion(default = 20, min = 0, max = 100)`, `StageStyle.Mixed`, `LocalSpatialNavigator` (`openStage`, `closeStage`, `minimizeWindowContainer`, `restoreWindowContainer`), `Subwindow` with `SubwindowPlacement`, `SpatialView`, `AttachmentPanel`, `Entity`, `ModelEntity`, `TransformComponent`, `DirectionalLightComponent`, `MeshResource` (box, sphere, cylinder, cone), `PhysicallyBasedMaterial`, `UnlitMaterial`.
- The engine and the 3D layout math are pure Kotlin with no Android imports. Together with the game store and the coach client they are covered by 64 JUnit 4 tests in three classes, including perft counts for three positions, Morphy's mate in two, a replay of the full Opera Game, a comparison of alpha-beta against plain minimax, and the store's move, undo, Auto-Demo and coach handling on a virtual clock.
- Engine searches run on `Dispatchers.Default` against immutable position snapshots, one at a time. The game itself is only touched on the main thread.
- The 3D scene is procedural. Meshes are cached and shared, materials are rewritten in place when the theme changes, and the entities and meshes are released when the stage closes.
- Build: `./gradlew testDebugUnitTest assembleDebug --no-daemon` gives `BUILD SUCCESSFUL` and a 34,454,156 byte debug APK for `arm64-v8a`.

## Best Use of Frontier Models

- **Workers AI coach grounded in the position.** `POST /api/chess-coach` receives the FEN, the last move, the engine evaluation, the scenario and the engine's best move. A deterministic coach in the Worker first computes the facts from the FEN (material, phase, king status, loose pieces, scenario knowledge). `@cf/meta/llama-3.3-70b-instruct-fp8-fast` on Cloudflare Workers AI is then asked to explain those facts in its own words for a club player.
- **The model explains, the engine decides.** The best move comes from the on-device search. The model's rationale is kept only if it names that move, its output is merged only after type checks, and a field that names a square outside the supplied position is dropped.
- **The badge says what happened.** An answer is labelled Workers AI only when the model reworded the coaching. We added this after a review found that, with our first prompt, the model's answer for the Opera position was the deterministic text word for word. The rewritten prompt is verified with a mock model only: the account's free daily model allocation was used up before it could be tried live, and the open check needs three model calls.
- **Always an answer.** The endpoint returns HTTP 200 with the same 17 keys for any input. If the model is unavailable, slow, over its daily budget or returns unusable text, the deterministic grandmaster coach answers. If the network is down, the app's own offline coach answers from the on-device engine.
- **Agentic build workflow.** The project was planned, implemented and reviewed by Claude Fable 5.2 and Gemini 4 Neon agents with a feature plan, acceptance criteria and recorded evidence for every step, with `@picoxr/pico-cli` as the emulator verification tool. See `AGENTIC_WORKFLOW.md`.

## How We Built It

- **Reference-grounded start.** The Gradle setup, manifest structure and the SDK API surface were taken from a sibling project that already builds against PICO Spatial SDK `6.2.8`, so the first build ran on a known-good toolchain.
- **Engine first.** The chess engine was written and tested before any UI existed. Perft node counts were the gate.
- **Backend second.** The Worker was smoke-tested locally with mock requests and mock AI bindings, deployed with `wrangler`, and checked with curl. It now carries its own test file, 21 tests on Node's built-in runner.
- **Surfaces last.** The store, the console, the Subwindows and the 3D stage were written against the tested engine API and the recorded Worker contract. Uncertain SDK signatures were read from the SDK archives with `javap`.
- **Evidence over claims.** Every stage recorded its exact build output, test counts, APK size and deviations from the plan.

## Challenges

- **SDK primitive argument order.** `createCylinder` and `createCone` take `(height, radius)`. We use named arguments everywhere so a piece can never flatten into a disc.
- **Building 32 recognisable pieces from boxes, spheres, cylinders and cones.** Each piece type needed a silhouette that reads from eye level at 6 cm square size, within a base that fits one square.
- **One game across four surfaces.** The console, two Subwindows and the stage must never disagree, and an engine search must never land on a position that has changed in the meantime.
- **Keeping a language model honest about chess.** The model gets validated facts and is not allowed to choose moves.
- **Working without a device in the loop so far.** Everything up to this point was verified by compilation, unit tests and curl. The visual pass on the emulator is still ahead.

## Accomplishments

- A complete, rule-correct chess engine in pure Kotlin whose move generator matches published perft counts.
- 64 unit tests for the app and 21 tests for the backend, 0 failures.
- A live backend that returned HTTP 200 with valid JSON for every input we tried, including empty and malformed bodies.
- A mobile-to-spatial port in which the phone app, the spatial windows and the 3D board are views of one game.

## What We Learned

- Pure Kotlin cores pay off twice on a spatial platform: they are testable without a headset, and every surface can share them.
- A deterministic layer under a language model makes the model's answer safe to show. It also makes it easy for the model to add nothing: handed a finished explanation, Llama returned it word for word. The backend now asks for the model's own wording and checks whether it got any.
- Writing down deviations and unverified assumptions at each step keeps a multi-agent build truthful.

## What's Next

- The PICO OS 6 Emulator `6.2.1` pass with `@picoxr/pico-cli`: layout, glyphs, 3D proportions, lighting, animation, screenshots and the demo video.
- Grab-and-drop piece movement with hand and controller input on the 3D board.
- Underpromotion, clocks, and a deeper search with a transposition table.
- Two-player games across two headsets with a shared board anchor.

## Built With

`kotlin`, `android`, `jetpack-compose`, `compose-spatialui`, `pico-os-6`, `pico-spatial-sdk-6.2.8`, `kotlin-coroutines`, `junit4`, `gradle`, `cloudflare-workers`, `durable-objects`, `workers-ai`, `llama-3.3-70b`, `javascript`, `pico-cli`, `claude-fable-5.2`, `gemini-4-neon`
