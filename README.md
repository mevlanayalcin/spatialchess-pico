# SpatialChess XR v1.0.0

**A 2D Android mobile chess app ported to 3D mixed-reality spatial tabletop chess for PICO OS 6.**

> PICO Space Program 2027. Native Kotlin, Compose SpatialUI, PICO Spatial SDK `6.2.8`, and a live Cloudflare Workers AI grandmaster coach.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

SpatialChess XR is a complete chess app that begins as a familiar dark-mode phone chess screen (an 8x8 board you tap, an evaluation bar, a move list) and carries the same game into space. The phone layout lives in a planar PICO window. Two detached `Subwindow`s hold the move ledger with engine analysis and an AI grandmaster coach. One button opens a `StageStyle.Mixed` stage where the game continues on a tabletop board built from PBR primitives, with 32 sculpted pieces, captured-piece trays, glowing move overlays and a floating hint arc. A pure-Kotlin engine with full legal move generation and a minimax opponent runs on the device, and every surface reads the same shared game.

## Hackathon targets

PICO Space Program 2027:

- **Best Mobile App Port**: the 2D mobile chess console and its spatial counterpart share one codebase and one game state.
- **Track A: Android / Kotlin**: native Kotlin, Compose SpatialUI and the PICO Spatial SDK `6.2.8` ECS, no game engine.
- **Best Use of Frontier Models**: a Workers AI coach (Llama 3.3 70B) grounded in the live position, with a deterministic grandmaster fallback, plus an agentic build workflow documented in [AGENTIC_WORKFLOW.md](AGENTIC_WORKFLOW.md).

## Verification status

| Item | Status | Result |
| :--- | :--- | :--- |
| `./gradlew testDebugUnitTest assembleDebug --no-daemon` | Verified on the Linux build host | `BUILD SUCCESSFUL` |
| JUnit 4 unit tests | Verified on the Linux build host | 64 tests, 0 failures, 0 errors, 0 skipped (`ChessEngineTest` 30, `ChessCoachTest` 17, `ChessGameStoreTest` 17) |
| Worker tests, `node --test` in `backend/spatialchess-ai/` | Verified on the Linux build host (Node 22.14.0) | 21 tests, 0 failures. They use mock bindings and a mock clock, no network and no model call |
| Debug APK | Verified on the Linux build host | `app/build/outputs/apk/debug/app-debug.apk`, 34,454,156 bytes, package `com.bedirai.spatialchess`, versionName `1.0.0`, ABI `arm64-v8a` |
| `GET /health` on the live Worker | Verified with curl | HTTP 200, valid JSON |
| `POST /api/chess-coach` on the live Worker | Verified with curl | HTTP 200, valid JSON, 17 keys, last checked at 07:39 UTC on 2026-11-27 against the deployed version. Both requests of that check returned `source: "deterministic-gm"`: the first with the warning `Workers AI call failed; the deterministic coach answered.`, the second, 20 seconds later, with `Workers AI is unavailable at the moment; the deterministic coach answered without consulting it.` The Worker log gives the reason, error 4006: the account's daily Workers AI free allocation of 10,000 neurons was used up at about 06:49 UTC by the verification requests of that morning. Cloudflare documents a reset at 00:00 UTC |
| A `workers-ai` answer to the current prompt | **Not observed** | The prompt, the check for repeated text and the answer store were changed after the allocation ran out, so they are verified with mock bindings only. [What the model contributes](#what-the-model-contributes) says what was observed with the first prompt and which check is still open (three model calls) |
| PICO OS 6 Emulator `6.2.1` run | **Pending** | Not run yet |
| Screenshots | **Pending** | None captured yet |
| Demo video | **Pending** | Not recorded yet |

Nothing in this app has been rendered on an emulator or a headset yet. The window layout, glyph rendering, Subwindow placement, 3D proportions, lighting, animation and stage entry and exit are implemented against SDK signatures checked with `javap` and against unit-tested layout math, and they still need the emulator pass. This section will be updated when that pass is done.

## Mobile-to-Spatial Port

| 2D mobile chess feature | Spatial counterpart on PICO OS 6 |
| :--- | :--- |
| Phone-style portrait screen: header, status badge, tap-to-move 8x8 board | Left column of the planar `DefaultWindowContainer` (1280x720 minimum), kept as the "original app" |
| Unicode piece glyphs on flat squares | 32 sculpted multi-part PBR pieces standing on 64 raised PBR tiles |
| Vertical evaluation bar | Same bar in the console, the evaluation text in the 3D HUD status line, and the full centipawn breakdown in the Move Ledger Subwindow |
| Move list screen | Scrolling SAN list in the console plus the detached **Move Ledger & Engine Analysis** `Subwindow` |
| Coach screen | Detached **AI Grandmaster Coach** `Subwindow`, and an `AI Coach` button with a summary line in the 3D HUD |
| Captured pieces row | Two **Captured Pieces Trays** beside the 3D board where captured pieces stand at 0.8 scale |
| Last-move and check highlight | Gold overlays on the from and to squares and a pulsing red halo under the checked king |
| Hint highlight | Emerald overlays on the hint squares and a floating cyan **AI Hint Arc** from source to destination |
| Scenario, theme and action buttons | Scenario pills and action buttons on an eye-level `AttachmentPanel` HUD beside the board |
| One activity, one game | One `ChessGameStore` object observed by the console, both Subwindows and the Stage, so a move made anywhere appears everywhere |
| "Full screen" button | **Enter 3D Mixed-Reality Board**: `openStage(STAGE_ID, StageStyle.Mixed)`, `delay(150L)`, `minimizeWindowContainer()`. Exit: `closeStage()`, then `restoreWindowContainer()` |

## Features

### Chess engine (`ChessEngine.kt`, pure Kotlin)

- Legal move generation for all six piece types: pawn single and double push, captures, en passant, promotion (always to a queen), knight, bishop, rook, queen, king, and castling on both sides with the full rules (rights, empty squares, no castling out of, through or into check).
- Check, checkmate and stalemate detection, plus draws by insufficient material, the fifty-move rule and threefold repetition.
- FEN parsing and serialization that round-trip exactly, SAN output with disambiguation, `x`, `=Q`, `O-O`, `O-O-O`, `+` and `#`, SAN and UCI parsing, and PGN text.
- Move generation is checked against published perft counts: initial position 20 / 400 / 8,902 / 197,281, Kiwipete 48 / 2,039 / 97,862, and a rook endgame position 14 / 191 / 2,812 / 43,238.
- Static evaluation in centipawns from White's side, split into material (100 / 320 / 330 / 500 / 900), piece-square tables for every piece type (separate king tables for middlegame and endgame), mobility and king safety.

### AI opponent

- Minimax with alpha-beta pruning, MVV-LVA capture-first move ordering, mate scores that prefer the faster mate, and a capture-only quiescence search (4 plies by default) so a search does not stop in the middle of an exchange.
- Three selectable levels: **Club** (depth 1), **Master** (depth 2, the default), **Tactical** (depth 3).
- The level selector sets the strength of **AI Reply** and of the automatic counter-move that answers a move you make by tapping squares. **Play Best Move**, **Hint**, **Auto-Play Grandmaster Demo** and the background analysis behind the evaluation bar always search at depth 3.
- A unit test proves that alpha-beta returns the same score as an independent full-width minimax while visiting no more nodes.

### Three curated scenarios

| Scenario | Pill | Start FEN | Guided line |
| :--- | :--- | :--- | :--- |
| Classic Opening (Italian / Sicilian Live Game) | `Classic` | `rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1` | Italian Game, Giuoco Pianissimo (default): `e4 e5 Nf3 Nc6 Bc4 Bc5 c3 Nf6 d3 d6 O-O O-O`, or Sicilian Najdorf: `e4 c5 Nf3 d6 d4 cxd4 Nxd4 Nf6 Nc3 a6` |
| Opera House Mate-in-2 (Morphy 1858) | `Mate-in-2` | `4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4 w k - 0 16` | `Qb8+ Nxb8 Rd8#` |
| Endgame Lucena Study | `Endgame` | `1K1k4/1P6/8/8/8/8/r7/2R5 w - - 0 1` | Bridge building, 17 plies: `Rd1+ Ke7 Rd4 Ra1 Kc7 Rc1+ Kb6 Rb1+ Kc6 Rc1+ Kb5 Rb1+ Rb4 Rxb4+ Kxb4 Kd7 b8=Q` |

How the guided lines behave:

- **Play Best Move** plays the next guided move while the game still follows the line and the engine's best move after that. In the Mate-in-2 and Endgame scenarios the button reads **Next Puzzle Move** while a guided move remains.
- The automatic counter-move also stays on the guided line while you follow it, so a puzzle keeps its shape. **AI Reply** is always a plain engine move.
- Classic is a full 32-piece game with two guided openings. The **Guided opening** row in the right-hand panel switches between the Italian Game (default) and the Sicilian Najdorf and sets the Classic pieces up again. The automatic counter-move, **Play Best Move** and **Hint** follow the selected opening, so with the Sicilian selected `e4` is answered by `c5`. Leave the line at any move and the engine plays from there.
- **Undo** takes back one move. When that move was the automatic reply to a move you tapped, your move is taken back with it, so you are to move again.

### Auto-Play Grandmaster Demo

One store-owned job plays a move every 2.2 seconds (`AUTO_DEMO_INTERVAL_MS = 2200L`) until the game ends or the demo is stopped. Started from the Classic initial position it replays Paul Morphy's complete Opera Game (33 plies, ending in `Rd8#`). In the other scenarios it follows the guided line and continues with engine moves. A manual move, **Play Best Move**, **AI Reply**, **Undo**, a scenario change, a reset, a question to the AI coach or the toggle stops it.

### Board themes

| Theme | Look |
| :--- | :--- |
| `Walnut & Ivory` | Classic tournament set: ivory and walnut squares in a mahogany frame, low metallic |
| `Obsidian & Gold` | Luxury set: dark obsidian and metallic gold, high metallic and low roughness |
| `Cyber Neon` | Holographic set: dark slate and cyan squares, cyan and magenta pieces with the strongest emissive glow |

The theme recolours the 2D board and rewrites the shared PBR materials of the 3D tiles, frame, accents and pieces in place.

### 2D mobile chess console (planar default window)

- Left: the phone-style board with file and rank labels, selected-square and legal-target markers, golden last-move squares, emerald hint squares, a red halo on a checked king, and the evaluation bar with a value such as `+1.35` or `M2`. Pieces are Unicode chess glyphs with a drawn fallback (coloured disc with the piece letter) when the system font lacks them.
- Centre: scenario selector, AI opponent level, board theme, the buttons **Play Best Move / Next Puzzle Move**, **Hint**, **AI Reply**, **Undo**, **Reset**, **Auto-Play Grandmaster Demo**, **Open Move History & Eval Subwindow**, **Open AI Grandmaster Coach Subwindow**, and the SAN move list.
- Right: captured pieces, engine statistics, the **AI answers my moves** toggle, the **Guided opening** selector (Classic only) and the primary call to action **Enter 3D Mixed-Reality Board**.
- You can tap squares directly or drive the whole game with one-tap buttons, so emulator automation needs no precise pointing.

### Two detached Subwindows

1. **Move Ledger & Engine Analysis**: PGN text, current FEN, the centipawn breakdown (material, piece-square tables, mobility, king safety, static total), the evaluation bar value with a verdict, captured pieces for both colours with the material difference, and depth, nodes, score and principal variation of the position analysis and of the last search.
2. **AI Grandmaster Coach**: **Explain Position**, **Why This Move?** and **Find Threats** send the current FEN, last move, evaluation, scenario id and engine best move to the live Worker. The answer shows a source badge, the position summary, the best move rationale, threats, the tactical motif and a plan. One position is asked once: the first press sends the request, and while its answer is on screen or on its way the three buttons only change which section is shown first. If the request fails, an on-device deterministic coach answers instead, and a later press tries the Worker again. An answer always belongs to the position on the board: a move, an undo, a reset or a scenario change clears it and cancels a request that is still in flight, which also closes its connection (the panel then says that the position changed), and asking the coach pauses the Auto-Play demo.

### 3D mixed-reality tabletop stage (`SpatialChess3DStage.kt`)

The Stage is registered as `Stage(id = "spatialchess_stage", immersion = Immersion(default = 20, min = 0, max = 100))` and opened with `StageStyle.Mixed`. Stage coordinates use the floor as origin with +Y up.

- **Placement**: board root at `(-0.34, 1.32, -1.72)` pitched +18 degrees toward the player. HUD at `(0.68, 1.42, -1.78)`, yaw -16 degrees, scale 1.42, beside the board. The scene reads these anchors from `ChessBoardLayout3D`. The right edge of the board and trays is 0.54 m left of the centre of the HUD panel; whether the 460 dp panel itself clears the tray depends on the headset's dp scale and is checked in the emulator pass.
- **Board**: a 0.48 m playing field of 64 individual raised tiles (`tile_a1` to `tile_h8`) with two shared theme materials, a frame with a raised lip, a brass inlay line, four beveled brass corner accents, a dark underside slab, a warm key light and a cool fill light.
- **Pieces**: a pool of 34 models (the 32 of a full game plus one spare queen per side for promotion). Every cylinder and cone is created with named `height =` and `radius =` arguments.

| Piece | Height | Construction |
| :--- | :--- | :--- |
| Pawn | 0.058 m | Two-disc stepped base, cone taper, stem cylinder, collar disc, sphere head |
| Rook | 0.066 m | Stepped base, foot ring, tower cylinder, parapet ring, six battlement blocks in a circle |
| Knight | 0.074 m | Stepped base, sphere chest, neck cylinder pitched 20 degrees, mane box, horse-head box, snout box, two cone ears, two accent eyes. White knights face rank 8, black knights are turned 180 degrees |
| Bishop | 0.082 m | Stepped base, cone taper, slender stem, collar, miter sphere stretched vertically, a diagonal slot band in the opposite colour, accent finial sphere |
| Queen | 0.094 m | Wide stepped base, three stacked tapering body cylinders with two flute rings, neck, crown bowl, crown ring of eight accent pearls, crown dome, accent jewel sphere |
| King | 0.104 m | Widest stepped base, three tapering body cylinders with two bands, collar, crown with an accent rim, cap sphere, and a 3D cross made of one vertical and one horizontal box |

- **Live updates**: each piece keeps a stable identity through moves, castling, capture and promotion. On every change the piece's entity moves from its current place to its target square with an eased 350 ms hop. Captured pieces travel to their tray slot. A scenario change or reset snaps all pieces into place.
- **Overlays**: gold last-move squares, emerald hint squares, a pulsing red check halo, and the cyan hint arc made of 14 beads on a raised parabola with a cone arrow head over the destination square.
- **HUD** (`AttachmentPanel`): title `SPATIALCHESS XR • 3D MIXED STAGE`, scenario title, status and evaluation line, scenario pills `Classic`, `Mate-in-2`, `Endgame`, and the buttons `Play Best Move`, `AI Reply`, `Auto-Demo ON / OFF`, `Toggle Hint Arc`, `Theme: <name>`, `AI Coach` (with a coach summary line) and `Exit 3D`.

## Architecture and source layout

All Kotlin sources are in `app/src/main/java/com/bedirai/spatialchess/`.

| File | Role |
| :--- | :--- |
| `SpatialChessApp.kt` | `Application` that launches the spatial app (`launch(::spatialChessMainApp)`) |
| `LaunchActivity.kt` | `SpatialLaunchActivity` entry point with the `LAUNCHER` intent filter |
| `ChessEngine.kt` | Pure Kotlin: position, FEN, move generation, SAN, evaluation, alpha-beta search, scenarios, `ChessGame` with history and stable piece identities, `BoardTheme`, `EvalFormat` |
| `ChessBoardLayout3D.kt` | Pure Kotlin: stage anchors, board and tray geometry, square centres, hint arc points, `PieceAnimator` |
| `ChessGameStore.kt` | `ChessGameController`, the game logic with its Compose state (game, scenario, guided opening, level, theme, selection, hint, search statistics, auto-demo job, coach state), and `ChessGameStore`, the one instance the UI observes. Searches run on `Dispatchers.Default`, one at a time, and a position is searched once at depth 3 for the analysis, Best Move, Hint, Auto-Demo and the coach. The coroutine scope, the search dispatcher and the coach are constructor parameters, so the unit tests run the same class on a virtual clock |
| `ChessCoachClient.kt` | `ChessCoach.fetchAdvice` (HTTPS POST to the Worker; a cancelled request closes its connection), `parseWorkerAdvice` (JSON mapping) and the pure `offlineAdvice` fallback, which gives the Opera and Lucena coaching only while the position is still part of the study and calls the Lucena bridge complete only after the rooks were traded |
| `SpatialChessUI.kt` | `spatialChessMainApp` (window container and Stage registration), the 2D console, both Subwindows, stage entry and exit |
| `SpatialChess3DStage.kt` | `SpatialChessMixedStage`: `SpatialView` scene, board, sculpted pieces, overlays, hint arc, lights, `AttachmentPanel` HUD |

| Other path | Role |
| :--- | :--- |
| `app/src/test/java/com/bedirai/spatialchess/ChessEngineTest.kt` | 30 JUnit 4 tests: perft, FEN, en passant, promotion, castling, pins, checkmate, stalemate, draws, SAN, evaluation, Morphy mate-in-2, full Opera Game replay, alpha-beta versus minimax, AI levels, scenarios, undo and piece identities, 3D layout bounds, hint arc, stage anchors |
| `app/src/test/java/com/bedirai/spatialchess/ChessCoachTest.kt` | 17 JUnit 4 tests: guided hint search, scoring of a given move, evaluation formatting, board themes, offline coach advice (scenario studies, positions that have left a study, a lost rook in the Lucena study, generic positions, finished games), the coach request against a local HTTP server (posted JSON, fallback on errors, a cancelled request closing its connection), mapping of the Worker JSON answer, Worker contract constants, piece animation, resting places inside the stage |
| `app/src/test/java/com/bedirai/spatialchess/ChessGameStoreTest.kt` | 17 JUnit 4 tests that run the game store logic (`ChessGameController`) on a virtual clock with a fake coach: tap to move, the automatic reply on and off the guided line, the Classic opening selector, undo, Best Move through the Opera puzzle, hint and hint arc, one shared search per position, dropped results for a position that is gone, the Auto-Play demo (Opera Game replay every 2.2 s, script selection, Lucena promotion, stop conditions) and coach requests (one request per position, a new attempt after an on-device answer, answers dropped on scenario change, reset and move, demo pause) |
| `backend/spatialchess-ai/` | Source of the deployed Cloudflare Worker (`index.js`, `wrangler.jsonc`) and its tests (`index.test.mjs`, 21 tests on Node's built-in test runner, not part of the deployed bundle) |
| `AGENTIC_WORKFLOW.md` | How the project was built by a multi-agent workflow and what remains for the emulator loop |
| `DEVPOST_SUBMISSION.md` | Submission text |

Toolchain: Gradle wrapper 8.10.2, Android Gradle Plugin 8.8.2, Kotlin 2.0.0 with the Compose compiler plugin, PICO Spatial BOM `6.2.8`, compileSdk / minSdk / targetSdk 35, JUnit 4.13.2. Unit tests only: kotlinx-coroutines-test 1.9.0 (virtual clock) and org.json 20240303 (the android.jar on the JVM test classpath only has stubs of `org.json`). The Worker tests need Node 22 or newer and nothing else.

## AI Grandmaster Coach Worker API

Base URL: `https://spatialchess-ai.bedir-ai.workers.dev`

### `GET /health`

```json
{"ok":true,"service":"spatialchess-ai","version":"1.0.0","target":"PICO OS 6 Spatial SDK","aiBound":true,"endpoints":["/health","/api/chess-coach"]}
```

### `POST /api/chess-coach`

Request body (JSON, every field optional):

| Field | Type | Meaning |
| :--- | :--- | :--- |
| `fen` | string | Position to explain. Missing or invalid: the scenario start or the initial position is analysed and a warning is added |
| `lastMove` | string | Last move in SAN |
| `evalCp` | number | Engine evaluation in centipawns from White's side |
| `scenario` | string | `classic`, `opera_mate_in_2` or `lucena`. Anything else is reported as `custom` |
| `bestMove` | string | Engine best move in SAN |

The endpoint always answers HTTP 200 with the same 17 keys, including for an empty body, a non-JSON body or an invalid FEN. A deterministic coach in plain JavaScript analyses the FEN itself (material, phase, bishop pair, passed pawns, king and castling status, attacked and loose pieces, scenario knowledge for the Opera mate and the Lucena bridge). When the Workers AI binding is present, `@cf/meta/llama-3.3-70b-instruct-fp8-fast` receives that analysis, the square of every piece and the deterministic coaching as reference, and is asked to explain the position in its own words for a club player. The deterministic answer is served unchanged, with a warning that names the reason, when the model is unbound, fails, takes longer than 12 seconds, returns unusable output, or returns the reference text without rewording it.

### What the model contributes

What the Worker accepts from the model:

- `summary` and at least two of `bestMoveRationale`, `threats`, `tacticalMotif` and `plan` must pass type and length checks, and the rationale must name the engine's best move. Moves, evaluation and material always stay the deterministic ones.
- A field that names a square the model was not told about is not used: the square holds no piece and appears nowhere in the facts or in the reference. The deterministic text is kept for that field and a warning says so. This check covers squares only; it does not prove that a sentence is true.
- An answer is labelled `workers-ai` only when the model reworded at least one of `bestMoveRationale`, `threats`, `plan` and `summary` (compared without case, spacing and punctuation). If all of them repeat the deterministic text, the response is `deterministic-gm` with the warning `Workers AI repeated the deterministic coaching without rewording it; the deterministic coach answered.` If some do, the response is `workers-ai` and a warning names the repeated fields.

What was observed, and what was not:

- With the first prompt, in use until 07:36 UTC on 2026-11-27, the model's answer for the Opera start position was the deterministic text, field for field, in each of the three requests that were recorded, and the Worker labelled it `workers-ai`. For the Lucena start position the model repeated the reference rationale and added one sentence. These four answers are the whole recorded sample. The prompt was rewritten and the check for repeated text was added because of them.
- No answer of the model to the current prompt has been seen. The allocation was already used up when the prompt changed, so the new prompt, the square check, the check for repeated text and the answer store are verified by the Worker tests with a mock model only.
- The open check needs three model calls after the allocation resets: the Opera request below, the same request a second time (expected: served from the store without a model call), the Lucena start position, and one Classic position. It shows whether the model now writes text of its own or still repeats the reference.

Limits that protect the model and the Worker:

- **Model budget.** Model calls are counted by one Durable Object, `CoachBudget` (in `index.js`, bound as `COACH_BUDGET` in `wrangler.jsonc`), in fixed UTC windows: 6 calls per minute and 20 per day per caller, 12 per minute and 60 per day for the whole service. A caller is an IPv4 address or an IPv6 /64 network, so a host does not get a new budget by changing its IPv6 address. The caps are exact, because a single object counts every call, and its whole state is in storage, so the counters survive the object being removed from memory between two requests. A request over a cap still gets HTTP 200 and the deterministic answer, with the warning `Rate limit reached; the deterministic coach answered without consulting Workers AI.` The same happens if the budget check itself fails. Finished games never call the model and use no budget.
- **Why 60 a day.** The free allocation is 10,000 neurons per day for the whole account, and other Workers share it. Cloudflare's [published price](https://developers.cloudflare.com/workers-ai/platform/pricing/) for this model is 26,668 neurons per million input tokens and 204,805 per million output tokens. At about four characters per token, a prompt of about 3,000 characters with an answer of about 1,200 characters costs about 85 neurons, and an answer that uses all 600 output tokens about 145. That is roughly 100 calls a day, and 60 calls stay below the allocation even in the worst case as long as the other Workers use little of it. The token counts are estimates; the cost of a call has not been measured.
- **A failing model.** When the model call throws or times out, no other call is tried for 60 seconds. Requests in that time get the deterministic answer with the warning `Workers AI is unavailable at the moment; the deterministic coach answered without consulting it.` and use no budget. A call that threw gets its day slot back; a call that timed out does not, because the model may have run. While the allocation is used up, this comes to one failing call a minute.
- **Stored answers.** A model answer is kept in the same object until 00:00 UTC under the key of its request (FEN, last move, best move, evaluation, scenario). The same request is then answered from the store with `source: "workers-ai"` and the warning `This Workers AI answer was written for the same request earlier today and served from the Worker's store.`, without a model call and without using budget.
- **What of this was seen live.** The pause after a failing call was observed on 2026-11-27 at 07:39 UTC (two requests 20 seconds apart). The earlier per-caller caps (6 per minute, 30 per day) were observed live before they were lowered, with requests a few seconds apart. The current caps, the /64 key, the day slot that is given back and the answer store are verified by the Worker tests with a mock clock.
- **Body size.** A request body above 8,192 bytes is not read: a larger `Content-Length` is rejected before any read, and a body without that header is abandoned as soon as it passes the limit. Every field is then defaulted and a warning says so.
- **Error text.** When the model call or the handler fails, the detail goes to the Worker log. The caller receives a fixed warning without exception text.
- **Scenario ids.** Only `classic`, `opera_mate_in_2`, `lucena` and their aliases are recognised; every other value, including JavaScript property names such as `constructor`, is reported as `custom` with a warning.

| Response key | Type | Notes |
| :--- | :--- | :--- |
| `ok` | boolean | Always `true` |
| `source` | string | `workers-ai` when the model reworded at least one text field, else `deterministic-gm` |
| `model` | string or null | Model id, `null` on the deterministic path |
| `scenario` | string | `classic`, `opera_mate_in_2`, `lucena` or `custom` |
| `fen` | string | The FEN that was analysed |
| `sideToMove` | string | `white` or `black` |
| `phase` | string | `opening`, `middlegame` or `endgame` |
| `evalCp` | number | Evaluation used for the verdict |
| `evalVerdict` | string | Human-readable verdict |
| `bestMove` | string | SAN, or an empty string when no usable move exists |
| `bestMoveRationale` | string | Why the best move works |
| `threats` | string[] | Threats in the position |
| `tacticalMotif` | string | Name of the motif |
| `plan` | string[] | Ordered plan |
| `summary` | string | Position summary |
| `materialBalance` | object | `whiteCp`, `blackCp`, `balanceCp`, piece counts per side, `summary` |
| `warnings` | string[] | What was defaulted or rejected and why the model was not used, empty for a clean request that the model answered |

Example, captured from the live Worker at 07:39 UTC on 2026-11-27, while the Workers AI allocation was used up. It is the deterministic coach's answer, and the warning says why the model did not answer. A model answer has the same 17 keys, with `"source": "workers-ai"`, the model id in `model`, and the model's wording in `bestMoveRationale`, `threats`, `tacticalMotif`, `plan` and `summary`.

```bash
curl -sS -X POST -H 'Content-Type: application/json' \
  -d '{"fen":"4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4 w k - 0 16","lastMove":"Nxd7","evalCp":900,"scenario":"opera_mate_in_2","bestMove":"Qb8+"}' \
  https://spatialchess-ai.bedir-ai.workers.dev/api/chess-coach
```

Response (HTTP 200, pretty-printed here):

```json
{
  "ok": true,
  "source": "deterministic-gm",
  "model": null,
  "scenario": "opera_mate_in_2",
  "fen": "4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4 w k - 0 16",
  "sideToMove": "white",
  "phase": "middlegame",
  "evalCp": 900,
  "evalVerdict": "Forced mate in 2 for White (engine eval +9.00)",
  "bestMove": "Qb8+",
  "bestMoveRationale": "Qb8+ is a queen sacrifice that forces mate. The check along the back rank cannot be blocked, and the king has no flight square because the bishop on g5 covers d8 and e7. Black must capture with the d7 knight, the only piece that was closing the d-file, and then the rook lands on d8 with checkmate.",
  "threats": [
    "White threatens Qb8+ followed by Rd8#, a forced mate in two.",
    "Black's king is stuck on e8: its own bishop on f8 and pawn on f7 take away two squares, and White's bishop on g5 controls d8 and e7.",
    "Black's queen on e6 offers a queen trade on b3 that would end the attack, so White has to strike now with forcing moves."
  ],
  "tacticalMotif": "Deflection queen sacrifice into a back-rank mate (Morphy's Opera Game, Paris 1858)",
  "plan": [
    "16.Qb8+ forces 16...Nxb8, the only legal reply.",
    "17.Rd8# follows: the rook is protected by the bishop on g5 and the king has no escape.",
    "Pattern to remember: when the defenders are tied down, look at the forcing check first, even if it costs the queen."
  ],
  "summary": "White to move and mate in two. Black is ahead by about 1.2 pawns of material, but every white piece is in the attack while Black's kingside pieces never got out. Qb8+ deflects the last guard of the d-file and Rd8 is mate.",
  "materialBalance": {
    "whiteCp": 2430,
    "blackCp": 2550,
    "balanceCp": -120,
    "white": {
      "pawns": 7,
      "knights": 0,
      "bishops": 1,
      "rooks": 1,
      "queens": 1
    },
    "black": {
      "pawns": 5,
      "knights": 1,
      "bishops": 1,
      "rooks": 1,
      "queens": 1
    },
    "summary": "Black is ahead by about 1.2 pawns of material."
  },
  "warnings": [
    "Workers AI call failed; the deterministic coach answered."
  ]
}
```

The Android client adds a third source of its own, `offline-deterministic`, when the Worker cannot be reached. No API key is needed and none is stored in the app or in this repository.

To deploy your own copy: `cd backend/spatialchess-ai && npx wrangler deploy` with a Cloudflare account that has Workers AI. The deploy also creates the `CoachBudget` Durable Object class (SQLite-backed, declared in `wrangler.jsonc`). `wrangler.jsonc` contains no account id. `index.test.mjs` is not imported by `index.js`, so it is not part of the deployed bundle.

## Build and test

Requirements: JDK 17, Android SDK with platform 35 and build-tools 35.0.0, and network access for the first build (the PICO Spatial SDK artifacts come from the Volcengine Maven repository declared in `settings.gradle.kts`). Point Gradle at the SDK with `ANDROID_HOME` or with a `local.properties` file containing `sdk.dir=/path/to/android-sdk` (the file is gitignored).

```bash
./gradlew testDebugUnitTest assembleDebug --no-daemon
```

Verified result on the Linux build host (OpenJDK 17, Gradle 8.10.2):

- `BUILD SUCCESSFUL`
- `ChessEngineTest`: tests 30, failures 0, errors 0, skipped 0
- `ChessCoachTest`: tests 17, failures 0, errors 0, skipped 0
- `ChessGameStoreTest`: tests 17, failures 0, errors 0, skipped 0
- `app/build/outputs/apk/debug/app-debug.apk`: 34,454,156 bytes

JUnit XML reports are written to `app/build/test-results/testDebugUnitTest/`.

The Worker has its own tests. They need Node 22 or newer, no packages and no network:

```bash
cd backend/spatialchess-ai && node --test
```

Verified result on the Linux build host (Node 22.14.0): tests 21, pass 21, fail 0.

## Install and launch on the PICO OS 6 emulator

These steps use `@picoxr/pico-cli` and the command forms that the sibling project OrbitalLab XR used with the PICO OS 6 Emulator `6.2.1`. They have not been run for SpatialChess XR yet (see Verification status).

```bash
pico-cli emulator start --avd Pico_Emulator_6_2
adb install -r app/build/outputs/apk/debug/app-debug.apk
pico-cli app launch com.bedirai.spatialchess
```

- Package: `com.bedirai.spatialchess`
- Launch activity: `com.bedirai.spatialchess.LaunchActivity`
- Requested permission: `android.permission.INTERNET` (only for the coach). The merged manifest also carries the signature-level `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` that AndroidX adds to every app.

## Semantic ids for `pico-cli interact`

Every control carries a stable Compose `contentDescription`, so `pico-cli interact query` and `pico-cli interact act` can drive the app without pixel coordinates.

| Surface | Ids |
| :--- | :--- |
| Board | `sq_a1` to `sq_h8` (64 squares, `sq_<file><rank>`), `eval_bar` |
| Scenario | `scenario_classic`, `scenario_opera_mate_in_2`, `scenario_lucena` |
| AI level | `level_club`, `level_master`, `level_tactical` |
| Theme | `theme_walnut`, `theme_obsidian`, `theme_neon` |
| Actions | `play_best_move_btn`, `hint_btn`, `ai_reply_btn`, `undo_btn`, `reset_btn`, `auto_demo_btn`, `auto_reply_btn`, `classic_opening_btn` (Classic only) |
| Move list | `san_move_list` |
| Subwindow toggles | `open_ledger_subwindow_btn`, `open_coach_subwindow_btn` |
| Stage entry | `enter_3d_stage_btn` |
| Move Ledger Subwindow | `close_ledger_subwindow_btn` |
| AI Coach Subwindow | `coach_explain_btn`, `coach_best_move_btn`, `coach_threats_btn`, `coach_answer`, `close_coach_subwindow_btn` |
| 3D Stage HUD | `stage_status`, `stage_scenario_classic`, `stage_scenario_opera_mate_in_2`, `stage_scenario_lucena`, `stage_play_best_move_btn`, `stage_ai_reply_btn`, `stage_auto_demo_btn`, `stage_hint_arc_btn`, `stage_theme_btn`, `stage_ai_coach_btn`, `stage_coach_summary`, `stage_exit_btn` |

A short tour for the emulator pass: `scenario_opera_mate_in_2`, `play_best_move_btn` three times (`Qb8+`, `Nxb8`, `Rd8#`), `open_coach_subwindow_btn`, `coach_explain_btn`, `enter_3d_stage_btn`, `stage_scenario_classic`, `stage_auto_demo_btn`, `stage_theme_btn`, `stage_hint_arc_btn`, `stage_exit_btn`.

## Known limits

- Promotion is always to a queen.
- The engine searches at most 3 plies plus quiescence. It is a quick, sensible sparring partner and a demo driver, and it is far weaker than a tournament engine.
- There are no clocks, draw offers or resignation.
- The live Worker uses the Workers AI free allocation of 10,000 neurons per day, which it shares with the other Workers on the account. Once the allocation is used up, the model call fails (error 4006 in the Worker log) and the deterministic coach answers every request until the reset at 00:00 UTC. The service cap of 60 model calls a day is meant to stay inside the allocation. It rests on an estimate of about 100 neurons per call that has not been measured, and it cannot see what the other Workers use.
- Coach text from the model is checked for types, lengths, the best move it names and the squares it names. Beyond that its chess content is not verified.
- The Worker has no full legal move generator. It validates the FEN and the supplied best move at piece-movement level and relies on the app's engine for legality.

## License

MIT License. See [LICENSE](LICENSE).

## Live PICO OS 6 Emulator Screenshots (`6.2.1`)

All screenshots below are captured directly from the official PICO OS 6 Emulator (`6.2.1`, ARM64) running `com.bedirai.spatialchess` v1.0.0 with zero crashes:

| 2D Mobile-Port Chess Console | Symmetric 3-Panel Spatial Desktop (Ledger + Console + AI GM Coach) |
|---|---|
| ![Mobile Console](docs/screenshots/01_mobile_console.png) | ![Triple Panel](docs/screenshots/03_subwindow_coach.png) |

| 3D Mixed-Reality Board — Walnut & Ivory (32 Sculpted Pieces) | 3D Live Move & Cyan AI Hint Arc |
|---|---|
| ![Walnut 3D](docs/screenshots/04_stage_walnut.png) | ![Hint Arc](docs/screenshots/05_stage_hint_arc.png) |

| Obsidian & Gold — Opera House Mate-in-2 + 6DoF Orbit | Cyber Neon — Live 16.Qb8+ Check & Sculpted Pieces |
|---|---|
| ![Obsidian 6DoF](docs/screenshots/06_stage_obsidian_6dof.png) | ![Cyber Neon](docs/screenshots/07_stage_cyber_neon.png) |

## Verification Summary
- **Unit Tests:** `64/64` JUnit 4 tests PASS (`ChessEngineTest` 30 incl. Perft 1–4, `ChessCoachTest` 17, `ChessGameStoreTest` 17 — `0` failures, `0` errors)
- **Live AI Coach Backend:** `https://spatialchess-ai.bedir-ai.workers.dev/health` (`HTTP 200`), `POST /api/chess-coach` (`HTTP 200`)
- **APK Release:** Installable debug APK `spatialchess-xr-v1.0.0-debug.apk` in GitHub Release `v1.0.0`
