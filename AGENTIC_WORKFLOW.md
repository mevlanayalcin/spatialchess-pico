# Agentic Engineering Workflow and `@picoxr/pico-cli` Verification Loop

SpatialChess XR v1.0.0 was planned, implemented and reviewed by a multi-agent workflow built on **Claude Fable 5.2** and **Gemini 4 Neon** agents, with **`@picoxr/pico-cli`** as the emulator verification tool. This document describes the pipeline as it actually ran, the PICO Spatial SDK `6.2.8` rules the agents had to follow, the defects the workflow found and fixed, and the stage that is still ahead.

**Where the project stands:** stages 0 to 4 below are done and verified on the Linux build host (Gradle build, 64 unit tests, 21 Worker tests, live Worker), including two semantic reviews and their fixes. Stage 5, the PICO OS 6 Emulator `6.2.1` loop with screenshots and video, is the next stage. It is owned by the coordinator and has not been run yet.

## 1. Roles

| Role | Who | Responsibility |
| :--- | :--- | :--- |
| Coordinator | Lead orchestrator agent | Holds the brief from the project owner, owns the hosts, runs the emulator loop with `@picoxr/pico-cli`, captures screenshots and video, publishes the repository and the release |
| Planner | Claude Fable 5.2 / Gemini 4 Neon agent | Explores the verified reference project, splits the work into features with concrete steps, acceptance criteria and verification commands |
| Coder | Claude Fable 5.2 / Gemini 4 Neon agent, one run per feature | Implements exactly one feature on the remote build host, builds and tests it, and records exact command outputs, defects and deviations |
| Reviewer | Claude Fable 5.2 / Gemini 4 Neon agent | Semantic review of the finished work against the plan and the brief |

The agents share state through plain JSON files: one task file, one context file (toolchain, verified API surface, constraints) and one file per feature with `steps`, `acceptance_criteria`, `verification`, `status` and `findings`. A coder run starts by reading the findings of the features before it, so a fact discovered once (an SDK signature, a response contract, a renamed function) is not rediscovered or contradicted later.

## 2. Guard rails given to every agent

- All file creation, builds, tests and deploys happen on one remote Linux build host over ssh. Nothing is built on the developer workstation.
- No ADB, no emulator, no `git push`, no GitHub release and no AWS command from a coder agent. Publication and device verification belong to the coordinator.
- Credentials are never read or printed. The Worker is deployed with the stored `wrangler` login and `wrangler.jsonc` carries no account id.
- Other projects on the same host are read-only references.
- A feature is complete only after `./gradlew testDebugUnitTest assembleDebug --no-daemon` passes and the outputs are written down. Failing tests may not be fixed by weakening assertions. Perft node counts are treated as ground truth.
- Documentation may claim only what was measured.

## 3. The pipeline as it ran

### Stage 0: reference-grounded scaffolding

The planner studied OrbitalLab XR, a sibling project that already builds against PICO Spatial SDK `6.2.8` and whose documentation records a full emulator verification. The Gradle wrapper (8.10.2), version catalog (AGP 8.8.2, Kotlin 2.0.0, Spatial BOM `6.2.8`), `app/build.gradle.kts`, resources and manifest structure were copied from it and renamed, so the first build had a known-good toolchain. The context file lists the API surface that is proven to compile (`DefaultWindowContainer`, `Stage`, `Immersion`, `Subwindow`, `SpatialView`, `AttachmentPanel`, `ModelEntity`, `MeshResource`, `PhysicallyBasedMaterial`, `UnlitMaterial`, `DirectionalLightComponent`, `LocalSpatialNavigator`) with the real package prefix `com.pico.spatial.*`. Where the brief and the SDK disagreed, the agents followed what compiles and wrote the difference down: the Stage is registered with `immersion = Immersion(default = 20, min = 0, max = 100)`.

### Stage 1: engine first, gated by perft and tactical tests

The chess engine (`ChessEngine.kt`) and the 3D layout math (`ChessBoardLayout3D.kt`) were written as pure Kotlin with no Android, Compose or SDK imports, so they run in plain JVM unit tests. The gate was a JUnit 4 suite of 30 tests, including:

- perft from the initial position (20 / 400 / 8,902 / 197,281), Kiwipete (48 / 2,039 / 97,862) and a rook endgame position (14 / 191 / 2,812 / 43,238);
- FEN round trips, en passant, promotion, castling rules, pins, Fool's mate, stalemate and draw rules;
- Morphy's mate in two: the search finds `Qb8+` at depth 3, `Nxb8` is the only legal reply and `Rd8#` is mate;
- a replay of the complete 33-ply Opera Game that passes through the scenario position;
- alpha-beta against an independent full-width minimax (same score, no more nodes);
- geometry bounds for all 64 squares, both capture trays and the hint arc.

The UI and the 3D scene were not started until this suite was green.

### Stage 2: Worker deployed and verified with curl

The coach backend is one dependency-free ES module (`backend/spatialchess-ai/index.js`). Before the deploy, a local Node smoke script called the module's `fetch` with mock requests and mock AI bindings (51 checks: both scenarios move by move, invalid FEN, empty and non-JSON bodies, model output that is fenced, truncated, wrongly typed, throwing, or never resolving). After `wrangler deploy`, `GET /health` and `POST /api/chess-coach` were checked with curl from the build host: HTTP 200 and valid JSON for the Opera position, the Lucena position, an empty body, an invalid FEN and a non-JSON body. The response contract and one full example response were recorded for the client author.

### Stage 3: product surfaces on top of the tested core

The shared store, the coach client, the 2D console, the two Subwindows and the 3D stage were written against the recorded engine API and Worker contract. SDK signatures that the reference did not cover were read from the SDK AARs with `javap` (for example the `Subwindow` parameters and the `Text` and `Button` options) instead of being guessed. 15 more unit tests cover the new pure logic (guided demo moves, hint, themes, evaluation formatting, offline coach, piece animation). Two temporary harnesses were used and then removed: one ran the coach client against the live Worker and against an unreachable proxy, the other ran the store on the JVM to check tap-to-move, automatic replies, undo, the puzzle line and the 2.2 second demo interval.

### Stage 4: documentation and final verification

License, README, this file and the submission text were written from the recorded findings and the source files. The build, the test reports, the APK size and checksum, both Worker endpoints, a secrets scan and a dry-run list of tracked files were measured again at the end.

### Stage 4b: semantic review and fix loop

A reviewer agent then read the whole change against the reference project and the SDK signatures and returned `NEEDS_CHANGES` with 14 issues, two of them blocking. It ran nothing on a device; its findings came from reading the code, from grep, and from two live requests to the Worker. A coder agent addressed each issue, recorded a per-issue disposition for the next review pass, and measured the build, the tests, the APK and the Worker again. The fixes are listed in section 5. The test suite grew from 45 to 60 tests, because the review pointed out that the game store had no tests and that several helper tests covered code the app did not run.

### Stage 4c: second review and fix loop

The second review confirmed the 14 fixes and returned `NEEDS_CHANGES` again with seven findings, all in the coach. This time the reviewer ran code: one probe of the Worker module with mock bindings and one of the compiled app classes, both temporary. The probes found a rule that both coaches shared and neither tested, and a comparison of the recorded model answer with the deterministic answer showed that the two were identical. A coder agent fixed the code findings, added a Worker test file that stays in the repository (21 tests on Node's built-in runner), and grew the app suite from 60 to 64 tests. The Workers AI allocation was already used up, so no model answer could be observed in this stage. The redeployed Worker was checked with four single requests: three returned the warning for a failed model call (the Worker log, read for one of them, shows error 4006) and the fourth returned the warning for the pause that follows a failure. Those requests exposed one more defect, number 27 in section 5.

### Stage 5 (next, owned by the coordinator): the `@picoxr/pico-cli` emulator loop

Not done yet. The coordinator will install the APK on the PICO OS 6 Emulator `6.2.1`, drive it through the semantic ids listed in the README with `pico-cli interact query` and `pico-cli interact act`, inspect spatial screenshots of the console, both Subwindows and the Mixed stage, feed any visual defect back to a coder agent, and record the demo video. In the sibling project this loop caught defects that no compiler or unit test could see, which is why section 4 exists.

The two reviews left these points for this stage, because they can only be judged on a frame or on the device: the **Guided opening** row in the right-hand panel, the coach note in the Coach Subwindow and in the HUD, the frame loop stopping after checkmate, whether the 460 dp HUD at scale 1.42 clears the right capture tray, and whether a cancelled coach request closes its connection on the device's HTTP stack as it does on the JVM.

## 4. PICO Spatial SDK `6.2.8` pitfalls encoded as rules

These rules were given to the agents before any 3D code was written. They come from defects seen on real emulator frames in the sibling project. In SpatialChess XR they are applied in advance and checked by grep, and their visual effect is still to be confirmed in stage 5.

| Rule | Why | How it is enforced here |
| :--- | :--- | :--- |
| `MeshResource.createCylinder`, `createCapsule` and `createCone` are always called with named arguments `(height = ..., radius = ...)` | The first parameter is `height`, the second is `radius`. Positional calls in the other order flatten a shape into a disc | The only two raw calls are inside `MeshKit` in `SpatialChess3DStage.kt`, both named, and every `kit.cylinder` and `kit.cone` call site is named as well. `createCapsule` is not used |
| Entities are named with `entity.setName("...")` | There is no assignable `name` property | A grep for `.name =` over `app/src/main/java` finds nothing |
| Stage coordinates use the floor as origin, +Y up | Content placed around Y = 0 ends up on the floor | Board root at `(-0.34f, 1.32f, -1.72f)` pitched `18f`, HUD at `(0.68f, 1.42f, -1.78f)`, yaw `-16f`, scale `1.42f`. The stage and the HUD read these values from the constants in `ChessBoardLayout3D`, and a unit test pins the constants |
| Enter the Mixed stage with `openStage(STAGE_ID, StageStyle.Mixed)`, then `delay(150L)`, then `minimizeWindowContainer()` | Otherwise the planar window stays in front of the 3D scene | `toggle3DMixedStage()` in `SpatialChessUI.kt` |
| Leave with `closeStage()`, then `restoreWindowContainer()` | The console must come back when the stage closes | The console toggle and the HUD `Exit 3D` button both do this |
| Short labels in `Modifier.weight(1f)` rows, `maxLines = 1` | Long labels wrapped and overflowed in the sibling project | Applied in the console and the HUD. Not yet seen on a frame |

## 5. Defects found and fixed in this build

Found by the unit tests:

1. **A wrong expectation in a test, not in the engine.** The first engine run had 29 of 30 tests green. The failing undo test expected 8 plies after a sequence that is 9 plies long. The expected value was corrected. No assertion was removed or weakened. Every perft count passed on the first run.

Caught while writing the Worker:

2. **`OPTIONS` with a body and status 204.** The reference pattern `json({}, 204)` throws in the Fetch API because a 204 response may not carry a body. The Worker returns `new Response(null, { status: 204, headers })`.

Found by the coder's own review pass over the 3D stage, the store and the coach (the compiler accepted all of these, and none has been observed on a rendered frame yet):

3. **Corner radius larger than the box.** Two overlay boxes had a corner radius of 0.004 m on a 0.0012 m thick box. Every `createBox` call now keeps the radius below half of the thinnest side.
4. **`enabled = false` set too early.** Entities were disabled before the scene root was added to the content. They are now disabled after `content.addEntity(root)`, as in the reference.
5. **Parked pool pieces.** Unused piece models are disabled and also shrunk to a speck inside the opaque board core, in case a disabled group entity still draws its children.
6. **A tap could cancel a pending AI reply.** Board taps are now ignored while the engine is thinking.
7. **Coach threat text tied to the wrong fact.** The Opera threat text followed the side to move. It now follows the actual best move.

Found by the semantic review (stage 4b). None of these was caught by the compiler or by the 45 tests that existed at the time:

8. **Stale coach answer after a scenario switch or reset.** The coach answer was cleared, but a request in flight was neither cancelled nor invalidated, so an answer for the old scenario could appear under the new one about four seconds later. Clearing the answer now cancels the request and invalidates it, and an answer is accepted only when its position is still the one on the board.
9. **Coach answer left on screen under later positions.** A move did not clear the answer, so the HUD could show "mate in two" after the mate was on the board. Every move, undo, reset and scenario change now clears it, a cancelled request leaves a short note, and asking the coach pauses the Auto-Play demo.
10. **Stage anchors typed twice.** The scene used literals while the unit test checked constants that no production code read, and the stage id existed in two files. The scene and the HUD now read the constants, and the duplicate id is gone.
11. **A test comment that claimed more than the test proved.** The HUD overlap assertion compares the board edge with the centre of the HUD panel. The comment now says so and names the panel width that would still fit; the real check is left to the emulator pass.
12. **Tests around the store instead of through it.** `nextDemoMove`, `hintMove`, `nextScriptedSan` and `nextScriptedMove` were used only by tests. They were deleted. The store logic became a class with injectable scope, search dispatcher and coach, and 16 new tests drive it on a virtual clock. Reverting the coach, undo and shared-search fixes makes five of them fail.
13. **Offline coach recited the scenario script off the line.** The on-device fallback took its Opera and Lucena text from the scenario id alone. It now checks the position as the Worker does and otherwise gives generic coaching led by a sentence that says the study was left.
14. **Worker scenario lookup on a plain object.** `constructor` and `__proto__` resolved to inherited members and corrupted the `scenario` field. The lookup now accepts own properties only.
15. **Unthrottled model endpoint.** Any caller could reach the 70B model without limit. The first fix used the Workers rate limiting binding with 10 calls per minute per IP. Two live bursts from one host (16 requests in 37 seconds, then 14 inside one clock minute) were not limited at all, because that binding counts approximately. It was replaced by a small Durable Object that counts every model call exactly: 6 per minute and 30 per day per caller IP, 30 per minute and 500 per day for the whole service. A live burst of 8 requests then gave 6 model answers and 2 deterministic answers. A request over a cap still gets HTTP 200. These verification bursts, about 55 model calls from one host, used up the account's daily Workers AI free allocation of 10,000 neurons, which is the exposure the review described. The per-caller day cap was added because of that and was checked live: 30 requests passed the budget over five minutes and every later one was answered deterministically. The caps were lowered later (23).
16. **Body read before the size check, and exception text in responses.** The body is now rejected on `Content-Length` or abandoned at the limit while streaming, and failures return a fixed warning while the detail goes to the Worker log.
17. **The same depth 3 search run twice per position.** The analysis and Best Move, Hint, Auto-Demo and the coach each searched the same position. They now share one search per position.
18. **Undo left the engine's side to move.** After an automatic reply, one Undo removed only the reply. It now takes back the reply together with the move it answered.
19. **Frame loop running forever after mate.** The stage kept ticking 30 times a second on a mated king. The loop now stops once the last hop has landed, and the exit callback of the HUD is created once.
20. **A title that named an opening the app never played.** Classic is titled Italian / Sicilian, but only the Italian line was guided. A **Guided opening** selector now offers the Sicilian Najdorf as the second guided line.

Found by the second semantic review (stage 4c):

21. **A lost rook reported as a completed bridge.** In the Lucena scenario both coaches told a player who had just lost the rook (`1.Rc2 Rxc2`) that "the bridge has done its job". The rule that separates a completed study from an abandoned one did not look at the rooks. The study now counts as complete only when both rooks are gone, and both coaches have a test with unequal rooks.
22. **A model answer that was the deterministic answer.** The prompt handed the model the finished coaching and told it to state nothing else. For the Opera position the model returned that text unchanged, three times out of three, and the Worker labelled it `workers-ai`. The prompt now asks for the model's own wording, the model is told where every piece stands, a field that names a square outside the supplied data is dropped, and an answer whose text fields all repeat the deterministic text is served and labelled as deterministic. The new prompt has not been observed live.
23. **Caps larger than the allocation they protect.** 500 model calls a day were allowed against an allocation that covers roughly 100 (an estimate), and an IPv6 host got a new per-caller budget with every address. The caps are now 6 per minute and 20 per day per caller and 12 per minute and 60 per day overall, an IPv6 caller is its /64 network, and a model answer is stored for the day so that a repeated request costs no call.
24. **Callers paying for a model that is down.** A failing model call used a budget slot, so during an outage every caller spent its day cap on calls that could not succeed. A failed call now pauses the model path for 60 seconds, and a call that threw gets its day slot back.
25. **One model call per coach button.** The three coach buttons each sent a new request for a position whose full answer was already on screen, and a cancelled request kept its connection open until the Worker answered. One position is now asked once, the buttons change the focus only, and a cancelled request closes its connection.
26. **A Worker without a committed test.** `index.js` had grown to 1,312 lines and was checked only with harnesses that were deleted afterwards. Defect 21 sat in exactly that code. `index.test.mjs` now lives next to `index.js`.

Found by a live request after the fix of 24:

27. **Budget state kept in memory.** Two requests 14 seconds apart both reached the failing model, although the first should have paused it. A Durable Object that is idle for a few seconds is removed from memory, and the pause and the minute counters lived in memory. All budget state is now in storage, the Worker tests create a new object for every message, and the pause was then observed live with two requests 20 seconds apart. It follows that the per-minute caps of the first fix (15) held only for requests a few seconds apart, which is how they had been tested.

## 6. Deviations that the agents recorded instead of hiding

- **Play Best Move**, **Hint**, **Auto-Demo** and the evaluation bar analysis search at depth 3. The Club / Master / Tactical selector sets the strength of **AI Reply** and of the automatic counter-move.
- The automatic counter-move plays the scenario's guided reply while the player is still on the guided line.
- An extra toggle, `auto_reply_btn` (**AI answers my moves**), was added.
- An extra selector, `classic_opening_btn` (**Guided opening**: Italian Game or Sicilian Najdorf), is shown in the Classic scenario. Selecting an opening sets the Classic pieces up again.
- A coach answer is cleared by every move, and asking the coach pauses the Auto-Play demo, so an answer always describes the position on the board.
- The Worker deploys one Durable Object class, `CoachBudget`, to cap model calls (6 per minute and 20 per day per caller, 12 per minute and 60 per day overall) and to store the day's model answers. Live observation covers the earlier per-caller caps (6 per minute and 30 per day, with requests a few seconds apart) and the pause after a failing call. The current caps, the /64 caller key, the day slot that is given back, the answer store and the failure path of the budget check are exercised by the Worker tests with mock bindings and a mock clock only.
- The service day cap of 60 rests on an estimate of about 100 neurons per coach call. The estimate has not been measured.
- The Worker drops a model field that names a square outside the position data. Neither the plan nor the review asked for this check. It was added because the new prompt gives the model more freedom and its answers could not be observed.
- The backend directory holds a third file, `index.test.mjs`, by a plan decision after the second review.
- On 2026-11-27 the Workers AI free allocation ran out during the verification of the caps. From 06:49 UTC the live Worker answered with the deterministic coach (HTTP 200, same 17 keys). The last model answers were observed at 06:48 UTC, one Worker version before the per-caller day cap. Every later live request, up to the last check at 07:39 UTC, was answered by the deterministic coach, so no model answer to the current prompt has been seen.
- Two test-only dependencies were added to the build copied from the reference: `kotlinx-coroutines-test` and `org.json`.
- One position is sent to the coach once. The three coach buttons differ in which section of the answer is shown first, and they send nothing while an answer is on screen or on its way.
- The search adds a capture-only quiescence search to the planned minimax with alpha-beta.
- The Worker's fallback for a failing model was first exercised with mock bindings only. It then ran live: from 06:49 UTC on 2026-11-27 every model call failed with error 4006 and the deterministic coach answered. The fallback for a slow model (the 12 second timeout) is exercised with a mock clock only.
- The theme action is named `selectTheme`, because `setTheme` has the same JVM signature as the generated setter of the `theme` property.
- Cone meshes are assumed to be centred with the apex toward +Y. This is unverified until stage 5.

## 7. Frontier models in the product

The same idea runs inside the app: a deterministic component establishes the facts and a model explains them. The Worker's JavaScript coach computes material, phase, king status, loose pieces and scenario knowledge from the FEN. `@cf/meta/llama-3.3-70b-instruct-fp8-fast` on Cloudflare Workers AI is then asked to explain that analysis in its own words within a 12 second budget. The deterministic answer is served when the model is unavailable, when its output fails validation, or when it only repeats the deterministic text.

The model is not trusted blindly. Its text is merged only when `summary` and at least two more fields pass type checks, its best move rationale is dropped unless it names the engine's best move, and a field that names a square outside the supplied position data is dropped. The prompt passes the deterministic analysis as reference, and the model does not pick moves. Free text never reaches the prompt unvalidated: the FEN is re-serialised from the parsed board, moves must match a SAN pattern, and the scenario is mapped to a known id. Model calls are counted exactly by one Durable Object and capped per caller and for the service as a whole, and a request over a cap receives the deterministic answer.

What the model adds is not taken for granted either. The second review compared the recorded model answer for the Opera position with the deterministic answer and found the two identical: the first prompt handed the model a finished explanation and told it to stay within it, and the model returned it. The Worker now labels an answer as the model's only when the text changed. Whether the model writes useful text of its own with the new prompt is open until the daily allocation resets. The check needs three model calls and is described in the README.

The Android client has its own offline coach built on the on-device engine, so the Coach Subwindow always has an answer.
