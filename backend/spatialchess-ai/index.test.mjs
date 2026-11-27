// Tests for the SpatialChess XR coach Worker (index.js).
// Run with `node --test` in this directory (Node 22 or newer). No dependencies and no network:
// the Workers AI binding, the Durable Object namespace and its storage are in-memory fakes,
// and the clock is the node:test mock clock.

import test from "node:test";
import assert from "node:assert/strict";
import worker, { CoachBudget } from "./index.js";

const URL_COACH = "https://worker.test/api/chess-coach";
const MODEL = "@cf/meta/llama-3.3-70b-instruct-fp8-fast";
const NOON = Date.UTC(2026, 10, 27, 12, 0, 0);
const MINUTE = 60000;
const DAY = 86400000;

const OPERA_FEN = "4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4 w k - 0 16";
const OPERA = { fen: OPERA_FEN, lastMove: "Nxd7", evalCp: 900, scenario: "opera_mate_in_2", bestMove: "Qb8+" };
const LUCENA_FEN = "1K1k4/1P6/8/8/8/8/r7/2R5 w - - 0 1";
const KEYS = [
  "ok", "source", "model", "scenario", "fen", "sideToMove", "phase", "evalCp", "evalVerdict", "bestMove",
  "bestMoveRationale", "threats", "tacticalMotif", "plan", "summary", "materialBalance", "warnings",
];
const PROSE = ["bestMoveRationale", "threats", "plan", "summary"];

const LIMITED = "Rate limit reached; the deterministic coach answered without consulting Workers AI.";
const PAUSED = "Workers AI is unavailable at the moment; the deterministic coach answered without consulting it.";
const FAILED = "Workers AI call failed; the deterministic coach answered.";
const UNUSABLE = "Workers AI returned no usable coaching; the deterministic coach answered.";
const ECHO = "Workers AI repeated the deterministic coaching without rewording it; the deterministic coach answered.";
const STORED = "This Workers AI answer was written for the same request earlier today and served from the Worker's store.";

// A model answer for the Opera position in words of its own. Every square it names is a
// square of POSITION DATA (d1 only through the piece list).
const OWN_WORDS = {
  bestMoveRationale: "Qb8+ gives the queen away on purpose. The knight on d7 is the only guard of the d-file, and taking on b8 pulls it off that file.",
  threats: [
    "The rook on d1 is waiting to land on d8 as soon as the knight leaves d7.",
    "Black's king on e8 cannot run: the bishop on g5 watches d8 and e7.",
  ],
  tacticalMotif: "Deflection: a queen sacrifice that removes the guard",
  plan: [
    "Give the check on b8 and let the knight take.",
    "Mate with the rook on d8.",
    "Remember the idea: remove the one defender that holds the position together.",
  ],
  summary: "White mates in two by giving up the queen. Black's position hangs on the knight on d7, so White forces it away and the rook finishes the game on d8.",
};

// ---------- fakes ----------

function memoryStorage() {
  const data = new Map();
  return {
    data,
    async get(keys) {
      const found = new Map();
      for (const key of keys) if (data.has(key)) found.set(key, structuredClone(data.get(key)));
      return found;
    },
    async put(entries) {
      for (const [key, value] of Object.entries(entries)) data.set(key, structuredClone(value));
    },
    async deleteAll() {
      data.clear();
    },
  };
}

// The COACH_BUDGET namespace. Every message goes to a new CoachBudget instance on the same
// storage, as if the Durable Object had been removed from memory between any two requests:
// nothing the object keeps in memory may matter.
function budgetBinding() {
  const storage = memoryStorage();
  return {
    storage,
    idFromName: (name) => name,
    get: () => ({ fetch: (url, init) => new CoachBudget({ storage }).fetch(new Request(url, init)) }),
  };
}

// The AI binding. `reply` is the value run() resolves to, or a function of the position data
// the model was sent; `calls` records every call.
function modelBinding(reply = { response: JSON.stringify(OWN_WORDS) }) {
  const calls = [];
  return {
    calls,
    async run(model, options) {
      const data = JSON.parse(options.messages[1].content.split("\n")[1]);
      calls.push({ model, options, data });
      return typeof reply === "function" ? reply(data, calls.length) : reply;
    },
  };
}

function liveEnv(reply) {
  return { AI: modelBinding(reply), COACH_BUDGET: budgetBinding() };
}

async function coach(body, env = {}, ip = "198.51.100.7") {
  const headers = { "Content-Type": "application/json" };
  if (ip) headers["CF-Connecting-IP"] = ip;
  const res = await worker.fetch(
    new Request(URL_COACH, { method: "POST", headers, body: typeof body === "string" ? body : JSON.stringify(body) }),
    env,
  );
  assert.equal(res.status, 200);
  assert.match(res.headers.get("Content-Type"), /^application\/json/);
  assert.equal(res.headers.get("Access-Control-Allow-Origin"), "*");
  const answer = await res.json();
  assert.deepEqual(Object.keys(answer), KEYS);
  assert.equal(answer.ok, true);
  return answer;
}

// The Opera request with a different evalCp each time: a new request for the answer store.
let serial = 0;
const fresh = () => ({ ...OPERA, evalCp: 900 + ++serial });

// What happened to one request, read from the answer.
function outcome(answer) {
  if (answer.warnings.includes(STORED)) return "stored";
  if (answer.source === "workers-ai") return "model";
  for (const [text, name] of [[LIMITED, "limited"], [PAUSED, "paused"], [FAILED, "failed"], [ECHO, "echo"], [UNUSABLE, "unusable"]]) {
    if (answer.warnings.includes(text)) return name;
  }
  return "deterministic";
}

async function outcomes(env, count, ip) {
  const seen = [];
  for (let i = 0; i < count; i++) seen.push(outcome(await coach(fresh(), env, typeof ip === "function" ? ip(i) : ip)));
  return seen;
}

const times = (count, value) => new Array(count).fill(value);
const withoutBinding = async (body) => {
  const answer = await coach(body);
  assert.equal(answer.source, "deterministic-gm");
  assert.equal(answer.model, null);
  return answer;
};

// ---------- routing and contract ----------

test("GET /health, OPTIONS and unknown paths answer without touching the model", async () => {
  const env = liveEnv();
  const health = await worker.fetch(new Request("https://worker.test/health"), env);
  assert.equal(health.status, 200);
  assert.deepEqual(await health.json(), {
    ok: true, service: "spatialchess-ai", version: "1.0.0", target: "PICO OS 6 Spatial SDK", aiBound: true,
    endpoints: ["/health", "/api/chess-coach"],
  });
  assert.equal((await (await worker.fetch(new Request("https://worker.test/health"), {})).json()).aiBound, false);

  const options = await worker.fetch(new Request(URL_COACH, { method: "OPTIONS" }), env);
  assert.equal(options.status, 204);
  assert.equal(options.headers.get("Access-Control-Allow-Methods"), "GET, POST, OPTIONS");

  for (const request of [new Request("https://worker.test/nothing"), new Request(URL_COACH)]) {
    const res = await worker.fetch(request, env);
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), { ok: true, service: "spatialchess-ai", endpoints: ["/health", "/api/chess-coach"] });
  }
  assert.equal(env.AI.calls.length, 0);
});

test("without the AI binding the deterministic coach answers with the 17 keys", async () => {
  const answer = await withoutBinding(OPERA);
  assert.equal(answer.scenario, "opera_mate_in_2");
  assert.equal(answer.fen, OPERA_FEN);
  assert.equal(answer.sideToMove, "white");
  assert.equal(answer.evalCp, 900);
  assert.equal(answer.evalVerdict, "Forced mate in 2 for White (engine eval +9.00)");
  assert.equal(answer.bestMove, "Qb8+");
  assert.match(answer.bestMoveRationale, /^Qb8\+ is a queen sacrifice that forces mate\./);
  assert.equal(answer.threats.length, 3);
  assert.equal(answer.plan.length, 3);
  assert.equal(answer.tacticalMotif, "Deflection queen sacrifice into a back-rank mate (Morphy's Opera Game, Paris 1858)");
  assert.equal(answer.materialBalance.balanceCp, -120);
  assert.deepEqual(answer.materialBalance.white, { pawns: 7, knights: 0, bishops: 1, rooks: 1, queens: 1 });
  assert.deepEqual(answer.warnings, ["Workers AI binding is not available; the deterministic coach answered."]);
});

// ---------- study classifiers ----------

test("Opera: each position of Morphy's combination gets its move, and other positions say the line was left", async () => {
  const afterQb8 = await withoutBinding({ ...OPERA, fen: "1Q2kb1r/p2n1ppp/4q3/4p1B1/4P3/8/PPP2PPP/2KR4 b k - 1 16", lastMove: "Qb8+", bestMove: "Nxb8" });
  assert.equal(afterQb8.bestMove, "Nxb8");
  assert.match(afterQb8.bestMoveRationale, /only legal move/);

  const afterNxb8 = await withoutBinding({ ...OPERA, fen: "1n2kb1r/p4ppp/4q3/4p1B1/4P3/8/PPP2PPP/2KR4 w k - 0 17", lastMove: "Nxb8", bestMove: "Rd8#" });
  assert.equal(afterNxb8.bestMove, "Rd8#");
  assert.equal(afterNxb8.evalVerdict, "Forced mate in 1 for White");

  // A move the engine prefers over the book move is replaced by the book move, with a warning.
  const other = await withoutBinding({ ...OPERA, bestMove: "Qb7" });
  assert.equal(other.bestMove, "Qb8+");
  assert.ok(other.warnings.some((w) => w.startsWith("Supplied bestMove Qb7 was replaced by Qb8+")));

  const left = await withoutBinding({ fen: "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1", lastMove: "e4", evalCp: 30, scenario: "opera_mate_in_2", bestMove: "e5" });
  assert.match(left.plan[0], /^This position has left Morphy's line/);
  assert.ok(!left.tacticalMotif.includes("Morphy"));
  assert.equal(left.bestMove, "e5");
});

test("a finished game is coached without the model and without spending budget", async () => {
  const env = liveEnv();
  const mate = await coach({ ...OPERA, fen: "1n1Rkb1r/p4ppp/4q3/4p1B1/4P3/8/PPP2PPP/2K5 b k - 1 17", lastMove: "Rd8#", bestMove: "" }, env);
  assert.equal(mate.source, "deterministic-gm");
  assert.equal(mate.evalVerdict, "Checkmate: White has won");
  assert.equal(mate.bestMove, "");
  assert.match(mate.summary, /^Checkmate\. White wins with Rd8#\./);
  assert.ok(mate.tacticalMotif.includes("Morphy"));
  assert.deepEqual(mate.warnings, ["The game is over; the deterministic coach answered without consulting Workers AI."]);
  assert.equal(env.AI.calls.length, 0);
  assert.equal(env.COACH_BUDGET.storage.data.size, 0);
});

test("Lucena: the bridge is coached for rook and pawn on the seventh against rook", async () => {
  const start = await withoutBinding({ fen: LUCENA_FEN, scenario: "lucena", evalCp: 250, bestMove: "Rd1+" });
  assert.equal(start.tacticalMotif, "Lucena position: building a bridge with the rook on the fourth rank");
  assert.match(start.evalVerdict, /^Winning for White with correct technique/);
  assert.match(start.bestMoveRationale, /^Rd1\+ checks the black king/);
  assert.match(start.plan.at(-1), /^Study line: 1\.Rd1\+ Ke7 2\.Rd4/);

  // Without a supplied move the start position still recommends the first move of the study.
  const bare = await withoutBinding({ scenario: "lucena" });
  assert.equal(bare.fen, LUCENA_FEN);
  assert.equal(bare.bestMove, "Rd1+");

  const bridge = await withoutBinding({ fen: "8/1P2k3/8/8/3R4/8/8/rK6 w - - 0 3", scenario: "lucena", evalCp: 300, bestMove: "Kb2" });
  assert.ok(bridge.tacticalMotif.includes("bridge"));
  assert.ok(!bridge.plan[0].includes("has left"));
});

test("Lucena: only a rook trade completes the bridge; a lost rook has left the study", async () => {
  const done = "The bridge has done its job";
  const left = "This position has left the Lucena study";
  const complete = "Lucena position: the bridge is complete";

  // The rook trade of the study line (7.Rb4 Rxb4+ 8.Kxb4) and the promotion after it.
  const traded = await withoutBinding({ fen: "8/1P2k3/8/8/1K6/8/8/8 b - - 0 8", scenario: "lucena", lastMove: "Kxb4", evalCp: 800, bestMove: "Kd7" });
  assert.ok(traded.plan[0].startsWith(done));
  assert.equal(traded.tacticalMotif, complete);
  const promoted = await withoutBinding({ fen: "1Q6/3k4/8/8/1K6/8/8/8 b - - 0 9", scenario: "lucena", lastMove: "b8=Q", evalCp: 900, bestMove: "Ke6" });
  assert.ok(promoted.plan[0].startsWith(done));
  assert.equal(promoted.tacticalMotif, complete);

  // 1.Rc2 Rxc2: White has lost the rook for nothing. King and pawn against king and rook.
  const lost = await withoutBinding({ fen: "1K1k4/1P6/8/8/8/8/2r5/8 w - - 0 2", scenario: "lucena", lastMove: "Rxc2", evalCp: -400, bestMove: "Ka7" });
  assert.ok(lost.plan[0].startsWith(left), lost.plan[0]);
  assert.ok(!lost.tacticalMotif.includes("bridge"), lost.tacticalMotif);
  for (const text of [lost.summary, lost.bestMoveRationale, ...lost.plan, ...lost.threats]) assert.ok(!text.includes(done), text);
  assert.match(lost.summary, /advantage for Black/);

  // A queen against a rook, or a rook that Black lost: no rook trade happened, so none is claimed.
  const queenAndRook = await withoutBinding({ fen: "1Q6/3k4/8/8/1K6/8/8/2r5 b - - 0 9", scenario: "lucena", lastMove: "b8=Q", evalCp: 400, bestMove: "Rb1+" });
  assert.ok(queenAndRook.plan[0].startsWith(left));
  assert.ok(!queenAndRook.tacticalMotif.includes("complete"));
  const rookUp = await withoutBinding({ fen: "1K1k4/1P6/8/8/8/8/8/2R5 w - - 0 2", scenario: "lucena", evalCp: 900, bestMove: "Rd1+" });
  assert.ok(rookUp.plan[0].startsWith(left));
  assert.ok(!rookUp.tacticalMotif.includes("complete"));

  // The pawn still on the sixth rank is not the Lucena position either.
  const early = await withoutBinding({ fen: "1K6/4k3/1P6/8/8/8/r7/3R4 w - - 0 1", scenario: "lucena", evalCp: 200, bestMove: "Rd4" });
  assert.ok(early.plan[0].startsWith(left));
  assert.ok(!early.tacticalMotif.includes("bridge"));
});

// ---------- request input ----------

test("scenario ids resolve through own properties only", async () => {
  for (const scenario of ["constructor", "__proto__", "toString", "hasOwnProperty"]) {
    const answer = await withoutBinding({ scenario });
    assert.equal(answer.scenario, "custom");
    assert.ok(answer.warnings.includes("Unknown scenario id; the generic coach was used (known ids: classic, opera_mate_in_2, lucena)."));
  }
  assert.equal((await withoutBinding({ scenario: "Mate in 2" })).scenario, "opera_mate_in_2");
  assert.equal((await withoutBinding({ scenario: "endgame" })).fen, LUCENA_FEN);
  const inferred = await withoutBinding({ fen: OPERA_FEN });
  assert.equal(inferred.scenario, "opera_mate_in_2");
  assert.ok(inferred.warnings.includes("scenario was missing; opera_mate_in_2 was inferred from the position."));
});

test("unusable input is defaulted and named in warnings, never an error", async () => {
  const initial = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
  const cases = [
    ["", "Request body was empty; every field was defaulted."],
    ["{not json", "Request body was not valid JSON; every field was defaulted."],
    ["[1,2]", "Request body was not a JSON object; every field was defaulted."],
    ['"text"', "Request body was not a JSON object; every field was defaulted."],
  ];
  for (const [body, warning] of cases) {
    const answer = await withoutBinding(body);
    assert.equal(answer.fen, initial);
    assert.ok(answer.warnings.includes(warning), warning);
  }

  const badFen = await withoutBinding({ fen: "8/8/8 w - - 0 1", lastMove: "e4", evalCp: 50, bestMove: "e5", scenario: "classic" });
  assert.equal(badFen.fen, initial);
  assert.equal(badFen.bestMove, "");
  assert.ok(badFen.warnings.some((w) => w.startsWith("Invalid FEN (the piece placement needs 8 ranks)")));
  assert.ok(badFen.warnings.includes("lastMove, bestMove and evalCp were ignored because they belong to the rejected FEN."));

  const odd = await withoutBinding({ fen: OPERA_FEN, scenario: "opera", lastMove: { a: 1 }, bestMove: ["Qb8+"], evalCp: "abc" });
  assert.ok(odd.warnings.includes("lastMove was not a string and was ignored."));
  assert.ok(odd.warnings.includes("bestMove was not a string and was ignored."));
  assert.ok(odd.warnings.includes("evalCp was not a finite number; it was estimated from the material balance."));
  assert.equal(odd.evalCp, -120);

  // A best move the side to move cannot play is dropped, not explained.
  const impossible = await withoutBinding({ fen: initial, scenario: "classic", evalCp: 0, bestMove: "Qh5" });
  assert.equal(impossible.bestMove, "");
  assert.ok(impossible.warnings.includes("bestMove Qh5 is not a move White can play in this position and was ignored."));

  assert.equal((await withoutBinding({ ...OPERA, evalCp: 1e12 })).evalCp, 1000000);
  assert.equal((await withoutBinding({ ...OPERA, evalCp: "  -35.4 " })).evalCp, -35);
});

test("a body over 8,192 bytes is refused before it is read in full", async () => {
  const tooLarge = "Request body was too large; every field was defaulted.";

  // Declared length over the limit: the body is not read at all.
  const declared = {
    url: URL_COACH,
    method: "POST",
    headers: new Headers({ "Content-Length": "9000" }),
    get body() {
      throw new Error("the body must not be read");
    },
  };
  const first = await (await worker.fetch(declared, {})).json();
  assert.ok(first.warnings.includes(tooLarge));
  assert.deepEqual(Object.keys(first), KEYS);

  // No declared length: 200 chunks of 1 KiB are offered, and reading stops just past the limit.
  let pulled = 0;
  let cancelled = false;
  const stream = new ReadableStream({
    pull(controller) {
      if (++pulled > 200) controller.close();
      else controller.enqueue(new Uint8Array(1024).fill(32));
    },
    cancel() {
      cancelled = true;
    },
  }, { highWaterMark: 0 });
  const chunked = { url: URL_COACH, method: "POST", headers: new Headers(), body: stream };
  const second = await (await worker.fetch(chunked, {})).json();
  assert.ok(second.warnings.includes(tooLarge));
  assert.ok(cancelled);
  assert.equal(pulled, 9);

  // A body of exactly the limit is read and parsed.
  const padded = JSON.stringify(OPERA).padEnd(8192, " ");
  assert.equal((await withoutBinding(padded)).bestMove, "Qb8+");
  assert.ok((await withoutBinding(padded + " ")).warnings.includes(tooLarge));
});

// ---------- Workers AI path ----------

test("a model answer in its own words is merged and labelled workers-ai", async () => {
  const env = liveEnv();
  const answer = await coach(OPERA, env);
  assert.equal(answer.source, "workers-ai");
  assert.equal(answer.model, MODEL);
  for (const key of [...PROSE, "tacticalMotif"]) assert.deepEqual(answer[key], OWN_WORDS[key]);
  assert.deepEqual(answer.warnings, []);
  // Moves, evaluation and material stay the deterministic ones.
  assert.equal(answer.bestMove, "Qb8+");
  assert.equal(answer.evalVerdict, "Forced mate in 2 for White (engine eval +9.00)");
  assert.equal(answer.materialBalance.balanceCp, -120);

  // What the model was sent.
  assert.equal(env.AI.calls.length, 1);
  const { model, options, data } = env.AI.calls[0];
  assert.equal(model, MODEL);
  assert.equal(options.temperature, 0.4);
  assert.equal(options.max_tokens, 600);
  assert.match(options.messages[0].content, /in your own words/);
  assert.match(options.messages[0].content, /Do not copy sentences from referenceCoaching/);
  assert.match(options.messages[0].content, /do not recommend a move other than bestMove/);
  assert.equal(data.fen, OPERA_FEN);
  assert.equal(data.bestMove, "Qb8+");
  assert.equal(data.lastMove, "Nxd7");
  assert.deepEqual(data.analysisFacts.pieces, {
    white: "Kc1 Qb3 Rd1 Bg5 Pa2 Pb2 Pc2 Pf2 Pg2 Ph2 Pe4",
    black: "Ke8 Qe6 Rh8 Bf8 Nd7 Pe5 Pa7 Pf7 Pg7 Ph7",
  });
  const deterministic = await withoutBinding(OPERA);
  for (const key of [...PROSE, "tacticalMotif"]) assert.deepEqual(data.referenceCoaching[key], deterministic[key]);
});

test("a model that returns the reference coaching unchanged is not labelled workers-ai", async () => {
  const deterministic = await withoutBinding(OPERA);

  // The recorded behaviour of the first prompt: the reference comes back field for field.
  const echo = liveEnv((data) => ({ response: JSON.stringify(data.referenceCoaching) }));
  const echoed = await coach(OPERA, echo);
  assert.equal(echo.AI.calls.length, 1);
  assert.equal(echoed.source, "deterministic-gm");
  assert.equal(echoed.model, null);
  assert.deepEqual(echoed.warnings, [ECHO]);
  for (const key of [...PROSE, "tacticalMotif"]) assert.deepEqual(echoed[key], deterministic[key]);
  // The call was made, so it is counted, and the echo is not kept for later requests.
  assert.equal(echo.COACH_BUDGET.storage.data.get("day").count, 1);
  assert.equal([...echo.COACH_BUDGET.storage.data.keys()].filter((k) => k.startsWith("answer:")).length, 0);

  // Changed case, spacing and punctuation is still the same text, and a new motif alone is not coaching.
  const disguised = liveEnv((data) => ({
    response: JSON.stringify({
      ...data.referenceCoaching,
      summary: `  ${data.referenceCoaching.summary.toUpperCase().replaceAll(".", " !")}  `,
      tacticalMotif: "A brand new name for the motif",
    }),
  }));
  assert.deepEqual((await coach(OPERA, disguised)).warnings, [ECHO]);

  // One reworded field makes it a model answer; the fields that were only repeated are named.
  const partial = liveEnv((data) => ({ response: JSON.stringify({ ...data.referenceCoaching, summary: OWN_WORDS.summary }) }));
  const mixed = await coach(OPERA, partial);
  assert.equal(mixed.source, "workers-ai");
  assert.equal(mixed.summary, OWN_WORDS.summary);
  assert.deepEqual(mixed.warnings, ["Workers AI repeated the deterministic text for bestMoveRationale, threats, plan."]);
});

test("model text that names a square outside the position data is not used", async () => {
  // c4 and f6 are empty squares that no fact and no reference sentence mentions.
  const oneField = liveEnv({ response: JSON.stringify({ ...OWN_WORDS, threats: ["The bishop will come to c4 next."] }) });
  const answer = await coach(OPERA, oneField);
  const deterministic = await withoutBinding(OPERA);
  assert.equal(answer.source, "workers-ai");
  assert.deepEqual(answer.threats, deterministic.threats);
  assert.equal(answer.summary, OWN_WORDS.summary);
  assert.deepEqual(answer.warnings, ["Workers AI output for threats was unusable; deterministic text was kept for those fields."]);

  // The summary is required, so an invented square there discards the whole answer.
  const summary = liveEnv({ response: JSON.stringify({ ...OWN_WORDS, summary: "White should bring the knight to f6 and win slowly." }) });
  const rejected = await coach(OPERA, summary);
  assert.equal(rejected.source, "deterministic-gm");
  assert.deepEqual(rejected.warnings, [UNUSABLE]);
  assert.equal(rejected.summary, deterministic.summary);

  // A rationale that does not name the best move is not used either.
  const unnamed = liveEnv({ response: JSON.stringify({ ...OWN_WORDS, bestMoveRationale: "The queen sacrifice wins by force here." }) });
  const kept = await coach(OPERA, unnamed);
  assert.equal(kept.bestMoveRationale, deterministic.bestMoveRationale);
  assert.deepEqual(kept.warnings, ["Workers AI output for bestMoveRationale was unusable; deterministic text was kept for those fields."]);
});

test("model output in the shapes Workers AI returns is read; anything else falls back", async () => {
  const fenced = "Here is the coaching:\n```json\n" + JSON.stringify(OWN_WORDS) + "\n```\nGood luck!";
  for (const reply of [{ response: fenced }, { choices: [{ message: { content: JSON.stringify(OWN_WORDS) } }] }, { response: OWN_WORDS }]) {
    const answer = await coach(OPERA, liveEnv(reply));
    assert.equal(answer.source, "workers-ai");
    assert.equal(answer.summary, OWN_WORDS.summary);
  }

  const unusable = [
    { response: "I cannot help with that." },
    { response: "" },
    {},
    null,
    { response: '{"summary": "unterminated' },
    { response: JSON.stringify({ summary: OWN_WORDS.summary, plan: "not a list", threats: [1, 2] }) },
    { response: JSON.stringify({ ...OWN_WORDS, summary: 42 }) },
  ];
  for (const reply of unusable) {
    const answer = await coach(OPERA, liveEnv(reply));
    assert.equal(answer.source, "deterministic-gm", JSON.stringify(reply));
    assert.deepEqual(answer.warnings, [UNUSABLE]);
  }

  // Lists and strings are trimmed to the documented sizes.
  const long = await coach(OPERA, liveEnv({ response: JSON.stringify({ ...OWN_WORDS, threats: times(9, OWN_WORDS.threats[0]), summary: OWN_WORDS.summary.padEnd(2000, " and so on") }) }));
  assert.equal(long.threats.length, 4);
  assert.equal(long.summary.length, 800);
});

test("a failing model call returns a fixed message, keeps the detail in the log and pauses the model", async (t) => {
  t.mock.timers.enable({ apis: ["Date"], now: NOON });
  const logged = t.mock.method(console, "error", () => {});
  const env = liveEnv(() => {
    throw new Error("AiError 4006: upstream detail that belongs in the log");
  });

  const failed = await coach(fresh(), env);
  assert.equal(failed.source, "deterministic-gm");
  assert.deepEqual(failed.warnings, [FAILED]);
  assert.ok(!JSON.stringify(failed).includes("4006"));
  assert.match(String(logged.mock.calls[0].arguments[1]), /4006/);
  // The call threw, so its day slot is given back.
  assert.equal(env.COACH_BUDGET.storage.data.get("day").count, 0);
  assert.equal(env.COACH_BUDGET.storage.data.get("caller:198.51.100.7"), 0);

  // For the next 60 seconds no caller reaches the model, and nobody spends budget.
  assert.deepEqual(await outcomes(env, 8, (i) => `203.0.113.${i}`), times(8, "paused"));
  assert.equal(env.AI.calls.length, 1);
  t.mock.timers.setTime(NOON + MINUTE - 1);
  assert.deepEqual(await outcomes(env, 1), ["paused"]);

  // After the pause one call is tried again; while the model stays down that is one call a minute.
  t.mock.timers.setTime(NOON + MINUTE);
  assert.deepEqual(await outcomes(env, 3), ["failed", "paused", "paused"]);
  assert.equal(env.AI.calls.length, 2);
  for (let minute = 2; minute <= 30; minute++) {
    t.mock.timers.setTime(NOON + minute * MINUTE);
    assert.deepEqual(await outcomes(env, 2), ["failed", "paused"]);
  }
  assert.equal(env.AI.calls.length, 31);
  assert.equal(env.COACH_BUDGET.storage.data.get("day").count, 0);
  assert.equal(env.COACH_BUDGET.storage.data.get("caller:198.51.100.7"), 0);
});

test("a model call that does not answer in 12 seconds times out and keeps its slot", async (t) => {
  t.mock.timers.enable({ apis: ["Date", "setTimeout"], now: NOON });
  t.mock.method(console, "error", () => {});
  const env = { AI: { calls: 0, run() { this.calls++; return new Promise(() => {}); } }, COACH_BUDGET: budgetBinding() };

  const pending = coach(fresh(), env);
  let settled = false;
  pending.then(() => { settled = true; });
  const turn = () => new Promise((resolve) => setImmediate(resolve));
  while (env.AI.calls === 0) await turn();
  t.mock.timers.tick(11999);
  await turn();
  assert.equal(settled, false);
  t.mock.timers.tick(1);
  const answer = await pending;
  assert.deepEqual(answer.warnings, [FAILED]);
  // The model may have run, so the slot stays used; the pause applies as for any failure.
  assert.equal(env.COACH_BUDGET.storage.data.get("day").count, 1);
  assert.deepEqual(await outcomes(env, 1), ["paused"]);
});

// ---------- model budget ----------

test("one caller gets 6 model calls a minute and 20 a day", async (t) => {
  t.mock.timers.enable({ apis: ["Date"], now: NOON });
  const env = liveEnv();

  assert.deepEqual(await outcomes(env, 8), [...times(6, "model"), "limited", "limited"]);
  // Another caller is not affected, and a limited request costs no model call.
  assert.deepEqual(await outcomes(env, 1, "198.51.100.8"), ["model"]);
  assert.equal(env.AI.calls.length, 7);

  // The minute window is the UTC clock minute.
  t.mock.timers.setTime(NOON + MINUTE - 1);
  assert.deepEqual(await outcomes(env, 1), ["limited"]);
  t.mock.timers.setTime(NOON + MINUTE);
  assert.deepEqual(await outcomes(env, 7), [...times(6, "model"), "limited"]);
  t.mock.timers.setTime(NOON + 2 * MINUTE);
  assert.deepEqual(await outcomes(env, 7), [...times(6, "model"), "limited"]);

  // 18 used. In the fourth minute the day cap of 20 stops the caller after two more calls.
  t.mock.timers.setTime(NOON + 3 * MINUTE);
  assert.deepEqual(await outcomes(env, 4), ["model", "model", "limited", "limited"]);
  assert.equal(env.COACH_BUDGET.storage.data.get("caller:198.51.100.7"), 20);

  // The day cap holds for the rest of the UTC day.
  t.mock.timers.setTime(NOON + 11 * 60 * MINUTE + 59 * MINUTE);
  assert.deepEqual(await outcomes(env, 2), ["limited", "limited"]);
  assert.deepEqual(await outcomes(env, 1, "198.51.100.8"), ["model"]);

  // At 00:00 UTC everything is wiped: counters and stored answers.
  t.mock.timers.setTime(NOON + DAY / 2);
  assert.deepEqual(await outcomes(env, 1), ["model"]);
  assert.deepEqual(env.COACH_BUDGET.storage.data.get("day"), { start: NOON + DAY / 2, count: 1 });
  assert.equal(env.COACH_BUDGET.storage.data.get("caller:198.51.100.7"), 1);
  assert.equal(env.COACH_BUDGET.storage.data.has("caller:198.51.100.8"), false);
  assert.equal([...env.COACH_BUDGET.storage.data.keys()].filter((k) => k.startsWith("answer:")).length, 1);
});

test("the whole service gets 12 model calls a minute and 60 a day", async (t) => {
  t.mock.timers.enable({ apis: ["Date"], now: NOON });
  const env = liveEnv();
  let host = 0;
  const newCaller = () => `10.${Math.floor(host / 250)}.${host++ % 250}.1`;

  // Every request comes from a caller that has not asked before.
  for (let minute = 0; minute < 5; minute++) {
    t.mock.timers.setTime(NOON + minute * MINUTE);
    assert.deepEqual(await outcomes(env, 14, newCaller), [...times(12, "model"), "limited", "limited"]);
  }
  assert.equal(env.AI.calls.length, 60);
  assert.equal(env.COACH_BUDGET.storage.data.get("day").count, 60);

  // The day is used up for everybody, in a new minute and hours later as well.
  t.mock.timers.setTime(NOON + 5 * MINUTE);
  assert.deepEqual(await outcomes(env, 3, newCaller), times(3, "limited"));
  t.mock.timers.setTime(NOON + 6 * 60 * MINUTE);
  assert.deepEqual(await outcomes(env, 3, newCaller), times(3, "limited"));
  assert.equal(env.AI.calls.length, 60);

  t.mock.timers.setTime(NOON + DAY / 2);
  assert.deepEqual(await outcomes(env, 1, newCaller), ["model"]);
});

test("IPv6 callers are counted per /64, IPv4 callers per address", async (t) => {
  t.mock.timers.enable({ apis: ["Date"], now: NOON });
  const env = liveEnv();
  const sameNetwork = [
    "2001:db8:1:2::1", "2001:db8:1:2:ffff:ffff:ffff:ffff", "2001:0db8:0001:0002:0000:0000:0000:0003",
    "2001:DB8:1:2:a:b:c:d", "2001:db8:1:2::", "2001:db8:1:2:1::9",
  ];
  assert.deepEqual(await outcomes(env, 6, (i) => sameNetwork[i]), times(6, "model"));
  // 40 more addresses of the same /64 in the same minute: none is allowed.
  assert.deepEqual(await outcomes(env, 40, (i) => `2001:db8:1:2::${(i + 16).toString(16)}`), times(40, "limited"));
  assert.equal(env.AI.calls.length, 6);
  assert.equal(env.COACH_BUDGET.storage.data.get("caller:2001:db8:1:2::/64"), 6);

  // Other networks have their own budget.
  assert.deepEqual(await outcomes(env, 1, "2001:db8:1:3::1"), ["model"]);
  assert.deepEqual(await outcomes(env, 1, "2001:db8::1"), ["model"]);
  assert.deepEqual(await outcomes(env, 1, "::1"), ["model"]);
  for (const key of ["caller:2001:db8:1:3::/64", "caller:2001:db8:0:0::/64", "caller:0:0:0:0::/64"]) {
    assert.equal(env.COACH_BUDGET.storage.data.get(key), 1, key);
  }

  // An IPv4-mapped address is the IPv4 caller; a request without the header is the caller "unknown".
  assert.deepEqual(await outcomes(env, 1, "192.0.2.7"), ["model"]);
  assert.deepEqual(await outcomes(env, 1, "::ffff:192.0.2.7"), ["model"]);
  assert.equal(env.COACH_BUDGET.storage.data.get("caller:192.0.2.7"), 2);
  assert.deepEqual(await outcomes(env, 1, null), ["model"]);
  assert.equal(env.COACH_BUDGET.storage.data.get("caller:unknown"), 1);
});

test("a repeated request is answered from the store without a model call", async (t) => {
  t.mock.timers.enable({ apis: ["Date"], now: NOON });
  // An answer that names no square besides the best move, so it is usable for every request below.
  const plain = (data, call) => ({
    bestMoveRationale: `${data.bestMove} drags the last defender away from the file the rook needs.`,
    threats: ["The back rank has no defender left once the knight moves."],
    tacticalMotif: "Deflection",
    plan: ["Force matters with checks.", "Finish on the back rank."],
    summary: `White wins by force because every black defender is tied down. This is model call ${call}.`,
  });
  const env = liveEnv((data, call) => ({ response: JSON.stringify(plain(data, call)) }));

  const first = await coach(OPERA, env);
  assert.equal(outcome(first), "model");
  const again = await coach(OPERA, env, "203.0.113.50");
  assert.equal(outcome(again), "stored");
  assert.equal(again.source, "workers-ai");
  assert.equal(again.model, MODEL);
  assert.deepEqual(again.warnings, [STORED]);
  for (const key of [...PROSE, "tacticalMotif"]) assert.deepEqual(again[key], first[key]);
  assert.equal(env.AI.calls.length, 1);
  assert.equal(env.COACH_BUDGET.storage.data.get("day").count, 1);
  assert.equal(env.COACH_BUDGET.storage.data.has("caller:203.0.113.50"), false);

  // Any change of the request is a new request: evaluation, last move, best move, scenario, position.
  const variants = [{ evalCp: 901 }, { lastMove: "Bxd7+" }, { scenario: "classic" }, { fen: "1n2kb1r/p4ppp/4q3/4p1B1/4P3/8/PPP2PPP/2KR4 w k - 0 17", bestMove: "Rd8#" }];
  for (const change of variants) assert.equal(outcome(await coach({ ...OPERA, ...change }, env, "203.0.113.51")), "model", JSON.stringify(change));
  assert.equal(env.AI.calls.length, 5);

  // A caller over its own limit, and a paused model, still get the stored answer.
  assert.deepEqual(await outcomes(env, 3, "203.0.113.51"), ["model", "model", "limited"]);
  assert.equal(outcome(await coach(OPERA, env, "203.0.113.51")), "stored");
  // The notes of the first answer come back with the stored one.
  const partial = { ...OPERA, evalCp: 5 };
  env.AI.run = async () => ({ response: JSON.stringify({ ...OWN_WORDS, plan: ["Play it on c4."] }) });
  assert.equal(outcome(await coach(OPERA, env, "203.0.113.52")), "stored");
  const noted = await coach(partial, env, "203.0.113.52");
  assert.deepEqual(noted.warnings, ["Workers AI output for plan was unusable; deterministic text was kept for those fields."]);
  assert.deepEqual((await coach(partial, env, "203.0.113.53")).warnings, [...noted.warnings, STORED]);
  t.mock.method(console, "error", () => {});
  env.AI.run = async () => {
    throw new Error("down");
  };
  assert.equal(outcome(await coach(fresh(), env, "203.0.113.54")), "failed");
  assert.equal(outcome(await coach(fresh(), env, "203.0.113.54")), "paused");
  assert.equal(outcome(await coach(OPERA, env, "203.0.113.54")), "stored");

  // The store is emptied with the counters at 00:00 UTC.
  t.mock.timers.setTime(NOON + DAY / 2);
  assert.equal(outcome(await coach(OPERA, env, "203.0.113.55")), "failed");
});

test("a budget check that fails keeps the model unused; without the binding nothing is limited", async (t) => {
  const logged = t.mock.method(console, "error", () => {});
  const broken = {
    AI: modelBinding(),
    COACH_BUDGET: { idFromName: (name) => name, get: () => ({ fetch: async () => { throw new Error("object unavailable"); } }) },
  };
  const answer = await coach(OPERA, broken);
  assert.equal(answer.source, "deterministic-gm");
  assert.deepEqual(answer.warnings, [LIMITED]);
  assert.equal(broken.AI.calls.length, 0);
  assert.equal(logged.mock.calls.length, 1);

  // A store that cannot be written does not break a model answer.
  let messages = 0;
  const budget = budgetBinding();
  const halfBroken = {
    AI: modelBinding(),
    COACH_BUDGET: {
      idFromName: (name) => name,
      get: () => ({ fetch: (url, init) => (++messages === 1 ? budget.get().fetch(url, init) : Promise.reject(new Error("write failed"))) }),
    },
  };
  assert.equal((await coach(OPERA, halfBroken)).source, "workers-ai");
  assert.equal(logged.mock.calls.length, 2);

  // Local runs without the Durable Object binding: every request reaches the model.
  const local = { AI: modelBinding() };
  assert.deepEqual(await outcomes(local, 10), times(10, "model"));
  assert.equal(local.AI.calls.length, 10);
});

test("an unexpected error still answers HTTP 200 with the coaching structure", async (t) => {
  t.mock.method(console, "error", () => {});
  const headers = {
    get(name) {
      if (name === "CF-Connecting-IP") throw new Error("no caller address");
      return null;
    },
  };
  const env = liveEnv();
  const res = await worker.fetch({ url: URL_COACH, method: "POST", headers, body: null }, env);
  assert.equal(res.status, 200);
  const answer = await res.json();
  assert.deepEqual(Object.keys(answer), KEYS);
  assert.equal(answer.warnings[0], "Unexpected error; a default answer for the initial position was served.");
  assert.equal(answer.fen, "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1");
  assert.equal(answer.source, "deterministic-gm");
  assert.equal(env.AI.calls.length, 0);
});
