// SpatialChess XR: AI Grandmaster Coach (Cloudflare Worker).
// A deterministic coach analyses the FEN itself. When the Workers AI binding is
// present, Llama 3.3 70B is asked to explain that analysis in its own words. If the
// model is unbound, slow, returns unusable output or only repeats the deterministic
// text, the deterministic result is served unchanged, so POST /api/chess-coach always
// answers HTTP 200 with the same JSON structure.
// Model calls are counted by one Durable Object (CoachBudget) and capped per caller
// and for the service as a whole; a request over a cap gets the deterministic result.
// The same object keeps the model answers of the current UTC day, so a repeated
// request is answered without a new model call.

const SERVICE = "spatialchess-ai";
const VERSION = "1.0.0";
const TARGET = "PICO OS 6 Spatial SDK";
const MODEL = "@cf/meta/llama-3.3-70b-instruct-fp8-fast";
const AI_TIMEOUT_MS = 12000;
const MAX_BODY_BYTES = 8192;
// Workers AI budget, enforced by the CoachBudget Durable Object in fixed UTC windows.
// The account's free allocation is 10,000 neurons per day and is shared by every Worker on
// the account. One coach call is estimated (not measured) at about 100 neurons, so the
// allocation covers roughly 100 calls a day and the service day cap stays well below that.
const MINUTE_MS = 60000;
const DAY_MS = 86400000;
const CALLER_CALLS_PER_MINUTE = 6;
const CALLER_CALLS_PER_DAY = 20;
const ALL_CALLS_PER_MINUTE = 12;
const ALL_CALLS_PER_DAY = 60;
// After a failed model call no other call is tried for this long.
const MODEL_PAUSE_MS = 60000;
const EVAL_LIMIT = 1000000;
const ENDPOINTS = ["/health", "/api/chess-coach"];

const INITIAL_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
const OPERA_FEN = "4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4 w k - 0 16";
const LUCENA_FEN = "1K1k4/1P6/8/8/8/8/r7/2R5 w - - 0 1";
const SCENARIO_FEN = { classic: INITIAL_FEN, opera_mate_in_2: OPERA_FEN, lucena: LUCENA_FEN };
const SCENARIO_ALIASES = {
  classic: "classic", italian: "classic", sicilian: "classic", opening: "classic",
  opera_mate_in_2: "opera_mate_in_2", opera: "opera_mate_in_2", mate_in_2: "opera_mate_in_2",
  lucena: "lucena", endgame: "lucena",
};
const INITIAL_PLACEMENT = INITIAL_FEN.split(" ")[0];
const LUCENA_PLACEMENT = LUCENA_FEN.split(" ")[0];
// Piece placements of Morphy's combination: start, after Qb8+, after Nxb8, after Rd8#.
const OPERA_STAGES = [
  { placement: "4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4", side: "w" },
  { placement: "1Q2kb1r/p2n1ppp/4q3/4p1B1/4P3/8/PPP2PPP/2KR4", side: "b" },
  { placement: "1n2kb1r/p4ppp/4q3/4p1B1/4P3/8/PPP2PPP/2KR4", side: "w" },
  { placement: "1n1Rkb1r/p4ppp/4q3/4p1B1/4P3/8/PPP2PPP/2K5", side: "b" },
];
const OPERA_MOTIF = "Deflection queen sacrifice into a back-rank mate (Morphy's Opera Game, Paris 1858)";
const LUCENA_MOTIF = "Lucena position: building a bridge with the rook on the fourth rank";

const FILES = "abcdefgh";
const PIECE_NAME = { p: "pawn", n: "knight", b: "bishop", r: "rook", q: "queen", k: "king" };
const COUNT_NAME = { p: "pawns", n: "knights", b: "bishops", r: "rooks", q: "queens" };
const VALUE_CP = { p: 100, n: 320, b: 330, r: 500, q: 900, k: 0 };
const ATTACKER_COST = { p: 100, n: 320, b: 330, r: 500, q: 900, k: 10000 };
const PHASE_POINTS = { p: 0, n: 3, b: 3, r: 5, q: 9, k: 0 };
const KNIGHT_STEPS = [[1, 2], [2, 1], [2, -1], [1, -2], [-1, -2], [-2, -1], [-2, 1], [-1, 2]];
const KING_STEPS = [[1, 0], [1, 1], [0, 1], [-1, 1], [-1, 0], [-1, -1], [0, -1], [1, -1]];
const HOME_MINORS = {
  white: [["n", "b1"], ["n", "g1"], ["b", "c1"], ["b", "f1"]],
  black: [["n", "b8"], ["n", "g8"], ["b", "c8"], ["b", "f8"]],
};

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type",
};

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", ...CORS_HEADERS },
  });
}

// ---------- small helpers ----------

const cap = (s) => s.charAt(0).toUpperCase() + s.slice(1);
const other = (color) => (color === "white" ? "black" : "white");
const colorOf = (ch) => (ch === ch.toUpperCase() ? "white" : "black");
const fileOf = (sq) => sq % 8;
const rankOf = (sq) => (sq - (sq % 8)) / 8;
const sqName = (sq) => FILES[fileOf(sq)] + (rankOf(sq) + 1);
const sqIndex = (name) => FILES.indexOf(name[0]) + (Number(name[1]) - 1) * 8;
const stripSan = (san) => san.replace(/[+#!?]+$/, "");
const pawnsText = (cp) => (cp >= 0 ? "+" : "-") + (Math.abs(cp) / 100).toFixed(2);

function joinList(items) {
  if (items.length <= 1) return items.join("");
  return items.slice(0, -1).join(", ") + " and " + items[items.length - 1];
}

// ---------- FEN ----------

function placementOf(board) {
  const rows = [];
  for (let rank = 7; rank >= 0; rank--) {
    let row = "";
    let empty = 0;
    for (let file = 0; file < 8; file++) {
      const ch = board[rank * 8 + file];
      if (!ch) { empty++; continue; }
      if (empty) { row += empty; empty = 0; }
      row += ch;
    }
    if (empty) row += empty;
    rows.push(row);
  }
  return rows.join("/");
}

// Board index: a1 = 0, h1 = 7, a8 = 56, h8 = 63. Returns { error } for a malformed FEN.
function parseFen(fen) {
  const parts = fen.trim().split(/\s+/);
  const rows = parts[0].split("/");
  if (rows.length !== 8) return { error: "the piece placement needs 8 ranks" };
  const board = new Array(64).fill(null);
  let whiteKings = 0;
  let blackKings = 0;
  for (let i = 0; i < 8; i++) {
    const rank = 7 - i;
    let file = 0;
    for (const ch of rows[i]) {
      if (ch >= "1" && ch <= "8") { file += Number(ch); continue; }
      if (!"pnbrqkPNBRQK".includes(ch)) return { error: `rank ${rank + 1} has an unknown piece letter` };
      if (file > 7) return { error: `rank ${rank + 1} has more than 8 files` };
      board[rank * 8 + file] = ch;
      if (ch === "K") whiteKings++;
      if (ch === "k") blackKings++;
      file++;
    }
    if (file !== 8) return { error: `rank ${rank + 1} does not have exactly 8 files` };
  }
  if (whiteKings !== 1 || blackKings !== 1) return { error: "each side needs exactly one king" };

  const notes = [];
  let side = parts[1];
  if (side === undefined) {
    side = "w";
    notes.push("FEN had no side-to-move field; White to move was assumed.");
  } else if (side !== "w" && side !== "b") {
    return { error: "the side-to-move field must be w or b" };
  }
  let castling = parts[2];
  if (castling === undefined) {
    castling = "-";
  } else if (!/^(-|K?Q?k?q?)$/.test(castling) || castling === "") {
    castling = "-";
    notes.push("FEN castling field was malformed; no castling rights were assumed.");
  }
  const enPassant = /^[a-h][36]$/.test(parts[3] || "") ? parts[3] : "-";
  const halfmove = /^\d{1,4}$/.test(parts[4] || "") ? Number(parts[4]) : 0;
  const fullmove = /^\d{1,4}$/.test(parts[5] || "") && Number(parts[5]) >= 1 ? Number(parts[5]) : 1;
  const placement = placementOf(board);
  return {
    board, side, castling, enPassant, halfmove, fullmove, placement, notes,
    fen: `${placement} ${side} ${castling} ${enPassant} ${halfmove} ${fullmove}`,
  };
}

// ---------- position analysis ----------

// Pieces of `byColor` that attack `sq` (pins are not considered).
function attackers(board, sq, byColor) {
  const out = [];
  const f = fileOf(sq);
  const r = rankOf(sq);
  const inside = (ff, rr) => ff >= 0 && ff <= 7 && rr >= 0 && rr <= 7;
  const look = (ff, rr, type) => {
    if (!inside(ff, rr)) return;
    const ch = board[rr * 8 + ff];
    if (ch && colorOf(ch) === byColor && ch.toLowerCase() === type) out.push({ type, sq: rr * 8 + ff });
  };
  const pawnRank = byColor === "white" ? r - 1 : r + 1;
  look(f - 1, pawnRank, "p");
  look(f + 1, pawnRank, "p");
  for (const [df, dr] of KNIGHT_STEPS) look(f + df, r + dr, "n");
  for (const [df, dr] of KING_STEPS) look(f + df, r + dr, "k");
  for (const [df, dr] of KING_STEPS) {
    const slider = df !== 0 && dr !== 0 ? "b" : "r";
    let ff = f + df;
    let rr = r + dr;
    while (inside(ff, rr)) {
      const ch = board[rr * 8 + ff];
      if (ch) {
        const type = ch.toLowerCase();
        if (colorOf(ch) === byColor && (type === "q" || type === slider)) out.push({ type, sq: rr * 8 + ff });
        break;
      }
      ff += df;
      rr += dr;
    }
  }
  return out;
}

function passedPawns(board, color) {
  const own = color === "white" ? "P" : "p";
  const enemy = color === "white" ? "p" : "P";
  const step = color === "white" ? 1 : -1;
  const out = [];
  for (let sq = 0; sq < 64; sq++) {
    if (board[sq] !== own) continue;
    let passed = true;
    for (let ff = Math.max(0, fileOf(sq) - 1); ff <= Math.min(7, fileOf(sq) + 1) && passed; ff++) {
      for (let rr = rankOf(sq) + step; rr >= 0 && rr <= 7; rr += step) {
        if (board[rr * 8 + ff] === enemy) { passed = false; break; }
      }
    }
    if (passed) out.push(sq);
  }
  return out;
}

function kingInfo(pos, color, sq) {
  const name = sqName(sq);
  const home = color === "white" ? "e1" : "e8";
  const homeRank = color === "white" ? 0 : 7;
  const rights = name === home
    ? [...pos.castling].filter((c) => c !== "-" && (c === c.toUpperCase()) === (color === "white"))
    : [];
  let status;
  let text;
  if (name === home && rights.length === 2) {
    status = "uncastled";
    text = `still on ${home} with both castling rights`;
  } else if (name === home && rights.length === 1) {
    status = "uncastled";
    text = `still on ${home} with the ${rights[0].toLowerCase() === "k" ? "kingside" : "queenside"} castling right`;
  } else if (name === home) {
    status = "centre";
    text = `on ${home} with no castling rights left`;
  } else if (rankOf(sq) === homeRank && fileOf(sq) >= 6) {
    status = "kingside";
    text = `tucked away on the kingside (${name})`;
  } else if (rankOf(sq) === homeRank && fileOf(sq) <= 2) {
    status = "queenside";
    text = `on the queenside (${name})`;
  } else {
    status = "active";
    text = `on ${name}`;
  }
  return { square: name, status, text, canCastle: rights.length > 0 };
}

// Pieces of `color` that are attacked and either undefended or attacked by something cheaper.
function loosePieces(board, color) {
  const out = [];
  for (let sq = 0; sq < 64; sq++) {
    const ch = board[sq];
    if (!ch || colorOf(ch) !== color || ch.toLowerCase() === "k") continue;
    const type = ch.toLowerCase();
    const att = attackers(board, sq, other(color));
    if (!att.length) continue;
    const by = att.reduce((a, b) => (ATTACKER_COST[b.type] < ATTACKER_COST[a.type] ? b : a));
    const defended = attackers(board, sq, color).length > 0;
    if (!defended) out.push({ color, type, sq, by, kind: "hanging" });
    else if (ATTACKER_COST[by.type] < VALUE_CP[type]) out.push({ color, type, sq, by, kind: "outgunned" });
  }
  return out.sort((a, b) => VALUE_CP[b.type] - VALUE_CP[a.type]);
}

function analyse(pos) {
  const { board } = pos;
  const counts = { white: { p: 0, n: 0, b: 0, r: 0, q: 0 }, black: { p: 0, n: 0, b: 0, r: 0, q: 0 } };
  const bishopShades = { white: new Set(), black: new Set() };
  const kingSq = {};
  let nonPawnPoints = 0;
  for (let sq = 0; sq < 64; sq++) {
    const ch = board[sq];
    if (!ch) continue;
    const color = colorOf(ch);
    const type = ch.toLowerCase();
    if (type === "k") { kingSq[color] = sq; continue; }
    counts[color][type]++;
    nonPawnPoints += PHASE_POINTS[type];
    if (type === "b") bishopShades[color].add((fileOf(sq) + rankOf(sq)) % 2);
  }
  const cpOf = (color) => Object.keys(counts[color]).reduce((sum, t) => sum + counts[color][t] * VALUE_CP[t], 0);
  const whiteCp = cpOf("white");
  const blackCp = cpOf("black");

  const undeveloped = { white: [], black: [] };
  for (const color of ["white", "black"]) {
    for (const [type, name] of HOME_MINORS[color]) {
      const ch = board[sqIndex(name)];
      if (ch && colorOf(ch) === color && ch.toLowerCase() === type) undeveloped[color].push({ type, square: name });
    }
  }
  const undevelopedTotal = undeveloped.white.length + undeveloped.black.length;

  let phase = "middlegame";
  if (nonPawnPoints <= 26) phase = "endgame";
  else if (nonPawnPoints >= 50 && (pos.fullmove <= 12 || undevelopedTotal >= 4)) phase = "opening";

  const mover = pos.side === "w" ? "white" : "black";
  const checkers = attackers(board, kingSq[mover], other(mover));
  return {
    counts,
    material: { whiteCp, blackCp, balanceCp: whiteCp - blackCp },
    nonPawnPoints,
    phase,
    undeveloped,
    bishopPair: { white: bishopShades.white.size === 2, black: bishopShades.black.size === 2 },
    passed: { white: passedPawns(board, "white"), black: passedPawns(board, "black") },
    kingSq,
    kings: { white: kingInfo(pos, "white", kingSq.white), black: kingInfo(pos, "black", kingSq.black) },
    inCheck: checkers.length > 0,
    checkers,
    opponentInCheck: attackers(board, kingSq[other(mover)], mover).length > 0,
    loose: { white: loosePieces(board, "white"), black: loosePieces(board, "black") },
  };
}

// Every piece with its square, per side, most valuable first: "Kc1 Qb3 Rd1 Bg5 Pa2 ...".
function pieceList(board) {
  const out = { white: [], black: [] };
  for (const type of "kqrbnp") {
    for (let sq = 0; sq < 64; sq++) {
      const ch = board[sq];
      if (ch && ch.toLowerCase() === type) out[colorOf(ch)].push(type.toUpperCase() + sqName(sq));
    }
  }
  return { white: out.white.join(" "), black: out.black.join(" ") };
}

function materialText(material) {
  const diff = material.balanceCp;
  if (Math.abs(diff) < 50) return "Material is level";
  const pawns = (Math.abs(diff) / 100).toFixed(1);
  return `${diff > 0 ? "White" : "Black"} is ahead by about ${pawns} ${pawns === "1.0" ? "pawn" : "pawns"} of material`;
}

function materialBalance(facts) {
  const named = (color) => {
    const out = {};
    for (const t of Object.keys(COUNT_NAME)) out[COUNT_NAME[t]] = facts.counts[color][t];
    return out;
  };
  return {
    whiteCp: facts.material.whiteCp,
    blackCp: facts.material.blackCp,
    balanceCp: facts.material.balanceCp,
    white: named("white"),
    black: named("black"),
    summary: materialText(facts.material) + ".",
  };
}

function evalVerdict(cp) {
  const abs = Math.abs(cp);
  const side = cp > 0 ? "White" : "Black";
  if (abs >= 99000 && abs <= 100000) {
    const moves = Math.floor((100001 - abs) / 2);
    return moves >= 1 ? `Forced mate in ${moves} for ${side}` : `Checkmate: ${side} has won`;
  }
  if (abs >= 9000) return `Forced mate for ${side}`;
  if (abs < 30) return `Equal position (${pawnsText(cp)})`;
  if (abs < 100) return `Slight advantage for ${side} (${pawnsText(cp)})`;
  if (abs < 300) return `Clear advantage for ${side} (${pawnsText(cp)})`;
  return `Decisive advantage for ${side} (${pawnsText(cp)})`;
}

// ---------- SAN ----------

function parseSan(text) {
  const san = text.replace(/[!?]+$/, "");
  const castle = /^(O-O-O|0-0-0|O-O|0-0)([+#])?$/.exec(san);
  if (castle) {
    return {
      san: san.replace(/0/g, "O"), castle: castle[1].length > 3 ? "queenside" : "kingside", piece: "k",
      capture: false, to: null, promotion: null, check: castle[2] === "+", mate: castle[2] === "#",
    };
  }
  const m = /^([KQRBN])?([a-h])?([1-8])?(x)?([a-h][1-8])(?:=([QRBN]))?([+#])?$/.exec(san);
  if (!m) return null;
  return {
    san, castle: null, piece: (m[1] || "P").toLowerCase(), capture: Boolean(m[4]), to: m[5],
    promotion: m[6] ? m[6].toLowerCase() : null, check: m[7] === "+", mate: m[7] === "#",
  };
}

function fileIsOpen(board, fileLetter) {
  const f = FILES.indexOf(fileLetter);
  for (let r = 0; r < 8; r++) {
    const ch = board[r * 8 + f];
    if (ch && ch.toLowerCase() === "p") return false;
  }
  return true;
}

function isPassedPawnPush(ctx, best) {
  const { pos, facts, mover } = ctx;
  const own = mover === "white" ? "P" : "p";
  const step = mover === "white" ? -8 : 8;
  const to = sqIndex(best.to);
  for (const from of [to + step, to + 2 * step]) {
    if (from < 0 || from > 63) break;
    if (pos.board[from] === own) return facts.passed[mover].includes(from);
    if (pos.board[from]) break;
  }
  return false;
}

function quietReason(ctx, best) {
  const { pos, facts, mover } = ctx;
  const file = best.to[0];
  const rank = Number(best.to[1]);
  const opening = facts.phase === "opening";
  switch (best.piece) {
    case "p":
      if (isPassedPawnPush(ctx, best)) return ["it advances the passed pawn another step toward promotion", "Passed pawn advance"];
      if ("de".includes(file) && (rank === 4 || rank === 5)) return ["it takes space in the centre and opens lines for the pieces", "Centre control"];
      return ["it gains space and takes squares away from the opposing pieces", opening ? "Development and centre control" : "Space advantage"];
    case "n":
    case "b":
      if (opening && facts.undeveloped[mover].some((u) => u.type === best.piece)) {
        return [`it develops a minor piece toward the centre${facts.kings[mover].canCastle ? " and brings castling closer" : ""}`, "Development and centre control"];
      }
      return [`the ${PIECE_NAME[best.piece]} gets a more active square`, "Piece improvement"];
    case "r":
      if (fileIsOpen(pos.board, file)) return [`the rook takes the open ${file}-file`, "Rook on an open file"];
      if (rank === (mover === "white" ? 7 : 2)) return ["a rook on the seventh rank attacks pawns and confines the king", "Rook on the seventh rank"];
      return ["the rook becomes more active", "Piece improvement"];
    case "q":
      return ["the queen moves to a more active square", "Piece improvement"];
    default:
      return facts.phase === "endgame"
        ? ["in the endgame the king is a fighting piece and heads for the action", "King activity in the endgame"]
        : ["the king steps to a safer square", "King safety"];
  }
}

// One or two sentences on what the supplied SAN move does in this position, plus a motif label.
function explainMove(ctx) {
  const { best, pos, mover, opp, evalCp } = ctx;
  if (!best) return null;
  const Mover = cap(mover);
  const Opp = cap(opp);
  let lead;
  let reason;
  let motif;
  let captured = false;
  if (best.castle) {
    lead = `${best.san} castles ${best.castle}`;
    reason = "the king leaves the centre files and the rook comes into play";
    motif = "King safety by castling";
  } else {
    const piece = PIECE_NAME[best.piece];
    const toIdx = sqIndex(best.to);
    const target = pos.board[toIdx];
    const victim = best.capture ? (target ? target.toLowerCase() : best.piece === "p" ? "p" : null) : null;
    if (victim && !target) {
      captured = true;
      lead = `${best.san} captures the pawn en passant`;
      reason = "that capture is only available on this move";
      motif = "En passant capture";
    } else if (victim) {
      captured = true;
      const defended = attackers(pos.board, toIdx, opp).length > 0;
      const gain = VALUE_CP[victim] - VALUE_CP[best.piece];
      const moverAhead = (mover === "white" ? evalCp : -evalCp) >= 150;
      lead = `${best.san} captures the ${PIECE_NAME[victim]} on ${best.to}`;
      if (!defended) {
        reason = `the ${PIECE_NAME[victim]} had no defender, so this wins material outright`;
        motif = "Winning a loose piece";
      } else if (best.piece !== "k" && gain > 50) {
        reason = `it wins a ${PIECE_NAME[victim]} for a ${piece} even if ${Opp} recaptures`;
        motif = "Winning material";
      } else if (Math.abs(gain) <= 50) {
        reason = `it is an even trade${moverAhead ? `, and trades help ${Mover}, who is ahead` : ""}`;
        motif = "Exchange";
      } else {
        reason = `the ${PIECE_NAME[victim]} is defended, so the capture relies on the follow-up`;
        motif = "Tactical capture";
      }
      if (best.promotion) lead += ` and promotes to a ${PIECE_NAME[best.promotion]}`;
    } else if (best.promotion) {
      lead = `${best.san} promotes the pawn to a ${PIECE_NAME[best.promotion]} on ${best.to}`;
      reason = "the new piece decides the material balance";
      motif = "Pawn promotion";
    } else {
      lead = `${best.san} puts the ${piece} on ${best.to}`;
      [reason, motif] = quietReason(ctx, best);
    }
  }
  let text = `${lead}: ${reason}.`;
  if (best.mate) {
    text += " It is checkmate.";
    motif = "Checkmate";
  } else if (best.check) {
    text += ` It comes with check, so ${Opp} must answer it at once.`;
    if (motif !== "Winning a loose piece" && motif !== "Pawn promotion") motif = captured ? "Capture with check" : "Forcing check";
  }
  return { text, motif };
}

// True when a piece of the side to move can make this SAN move, ignoring pins and checks.
function moveFitsPosition(pos, mover, best) {
  const { board } = pos;
  if (best.castle) {
    const home = mover === "white" ? "e1" : "e8";
    const right = best.castle === "kingside" ? "k" : "q";
    const king = board[sqIndex(home)];
    return Boolean(king) && king.toLowerCase() === "k" && colorOf(king) === mover
      && pos.castling.includes(mover === "white" ? right.toUpperCase() : right);
  }
  const to = sqIndex(best.to);
  const target = board[to];
  if (target && colorOf(target) === mover) return false;
  const reaches = attackers(board, to, mover).some((a) => a.type === best.piece);
  if (best.piece !== "p") return reaches && Boolean(target) === best.capture;
  if (best.capture) return reaches && (Boolean(target) || best.to === pos.enPassant);
  if (target) return false;
  const own = mover === "white" ? "P" : "p";
  const step = mover === "white" ? -8 : 8;
  const one = to + step;
  if (one < 0 || one > 63) return false;
  if (board[one] === own) return true;
  const two = to + 2 * step;
  return !board[one] && two >= 0 && two <= 63 && board[two] === own && rankOf(two) === (mover === "white" ? 1 : 6);
}

// ---------- deterministic coach ----------

function identifyOpening(pos) {
  const is = (name, ch) => pos.board[sqIndex(name)] === ch;
  if (pos.placement === INITIAL_PLACEMENT) {
    return { name: "Starting position", idea: "open with a centre pawn. 1.e4 e5 2.Nf3 Nc6 3.Bc4 is the Italian Game and 1.e4 c5 is the Sicilian Defence." };
  }
  const e4 = is("e4", "P") && !is("e2", "P");
  const e5 = is("e5", "p") && !is("e7", "p");
  if (e4 && !e5 && is("c5", "p") && !is("c7", "p")) {
    if (is("a6", "p") && is("d6", "p") && is("f6", "n")) {
      return { name: "Sicilian Defence, Najdorf Variation", idea: "...a6 keeps White's pieces off b5 and prepares ...e5 or ...b5 with queenside expansion, while White plays for a kingside attack." };
    }
    return { name: "Sicilian Defence", idea: "Black aims to trade the c-pawn for White's d-pawn, getting a half-open c-file and a central pawn majority, while White gets faster development and kingside chances." };
  }
  if (e4 && e5) {
    const nf3 = is("f3", "N");
    const nc6 = is("c6", "n");
    if (nf3 && nc6 && is("c4", "B")) {
      if (is("c5", "b") && is("d3", "P")) return { name: "Italian Game, Giuoco Pianissimo", idea: "both sides finish development and castle before anything sharp happens; the fight for d4 and d5 comes later." };
      if (is("c5", "b")) return { name: "Italian Game, Giuoco Piano", idea: "White points the bishop at f7 and prepares c3 and d4 (or the slower d3); Black mirrors the bishop and gets ready to castle." };
      if (is("f6", "n")) return { name: "Italian Game, Two Knights Defence", idea: "Black counterattacks e4 at once; White chooses between the sharp Ng5 and the quiet d3." };
      return { name: "Italian Game", idea: "White points the bishop at f7 and prepares c3 and d4; Black answers with ...Bc5 or ...Nf6 and castles." };
    }
    if (nf3 && nc6 && is("b5", "B")) return { name: "Ruy Lopez", idea: "White pressures the c6 knight, the defender of e5, and plays for central control with c3 and d4." };
    if (nf3 && !nc6 && is("d6", "p")) return { name: "Philidor Defence", idea: "...d6 is solid but passive and shuts in the f8 bishop; White gets free development and space with d4. This is the opening of Morphy's Opera Game." };
    return { name: "Open Game (1.e4 e5)", idea: "both sides hold a centre pawn; develop knights before bishops and aim for d4 as White or ...d5 as Black." };
  }
  if (e4) return { name: "King's Pawn Opening", idea: "1.e4 opens the queen and the f1 bishop. The main replies are 1...e5, heading for the Italian Game after Nf3, Nc6 and Bc4, and 1...c5, the Sicilian Defence." };
  if (is("d4", "P") && !is("d2", "P")) return { name: "Queen's Pawn Opening", idea: "1.d4 claims the centre with a protected pawn; play is usually slower and more positional than after 1.e4." };
  return null;
}

function looseText(item) {
  const who = `${cap(item.color)}'s ${PIECE_NAME[item.type]} on ${sqName(item.sq)}`;
  const by = `the ${PIECE_NAME[item.by.type]} on ${sqName(item.by.sq)}`;
  return item.kind === "hanging"
    ? `${who} is attacked by ${by} and has no defender.`
    : `${who} is attacked by ${by}, a piece of lower value.`;
}

function checkText(ctx) {
  const { facts, mover } = ctx;
  const from = joinList(facts.checkers.map((c) => `the ${PIECE_NAME[c.type]} on ${sqName(c.sq)}`));
  return `${cap(mover)}'s king on ${sqName(facts.kingSq[mover])} is in check from ${from} and must deal with it this move.`;
}

function positionThreats(ctx) {
  const { pos, facts, mover, opp, best } = ctx;
  const out = [];
  if (best && best.mate) out.push(`${cap(mover)} threatens immediate checkmate with ${best.san}.`);
  if (facts.inCheck) out.push(checkText(ctx));
  for (const color of [opp, mover]) {
    for (const item of facts.loose[color].slice(0, 2)) out.push(looseText(item));
  }
  for (const color of ["white", "black"]) {
    for (const sq of facts.passed[color]) {
      const left = color === "white" ? 7 - rankOf(sq) : rankOf(sq);
      if (left <= 2) out.push(`${cap(color)}'s passed pawn on ${sqName(sq)} is ${left === 1 ? "one square" : "two squares"} from promotion.`);
    }
  }
  if (facts.phase !== "endgame") {
    for (const color of ["white", "black"]) {
      const king = facts.kings[color];
      const centre = king.status === "centre" || (king.status === "uncastled" && facts.phase === "middlegame");
      if (centre && facts.counts[other(color)].q > 0) {
        out.push(`${cap(color)}'s king is still in the centre on ${king.square} while ${cap(other(color))} has a queen on the board.`);
      }
    }
  }
  if (!out.length && facts.phase === "opening") {
    for (const [color, name] of [["black", "f7"], ["white", "f2"]]) {
      const sq = sqIndex(name);
      const pawn = pos.board[sq];
      const guards = attackers(pos.board, sq, color);
      if (pawn && pawn.toLowerCase() === "p" && colorOf(pawn) === color && guards.length === 1 && guards[0].type === "k") {
        out.push(`${cap(color)}'s ${name} pawn is guarded only by the king, the classic target of early attacks.`);
      }
    }
  }
  if (!out.length) out.push("No immediate tactical threat was found: neither king is in check and no piece is loose.");
  return out.slice(0, 5);
}

function phasePlan(ctx) {
  const { facts, mover, opp, evalCp } = ctx;
  const Mover = cap(mover);
  const Opp = cap(opp);
  const lead = mover === "white" ? evalCp : -evalCp;
  const plan = [];
  if (facts.phase === "opening") {
    const waiting = facts.undeveloped[mover].map((u) => `${PIECE_NAME[u.type]} on ${u.square}`);
    if (waiting.length) plan.push(`Develop the ${joinList(waiting)} before moving any piece twice.`);
    if (facts.kings[mover].canCastle) plan.push(`Castle early: ${Mover}'s king is ${facts.kings[mover].text}.`);
    plan.push("Fight for the centre squares d4, e4, d5 and e5 with pawns and pieces.");
    if (!waiting.length) plan.push("Connect the rooks and put them on open or half-open files.");
  } else if (facts.phase === "middlegame") {
    if (lead >= 150) plan.push(`${Mover} is ahead: trade pieces rather than pawns and keep the position simple.`);
    else if (lead <= -150) plan.push(`${Mover} is behind: avoid piece trades, keep the tension and create threats against the king.`);
    else plan.push("The game is balanced: improve the worst-placed piece and watch for loose pieces on both sides.");
    if (facts.kings[mover].status !== "kingside" && facts.kings[mover].status !== "queenside" && facts.counts[opp].q > 0) {
      plan.push(`Make ${Mover}'s king safe first: a king in the centre is a target while queens are on the board.`);
    }
    if (facts.bishopPair[mover] && !facts.bishopPair[opp]) plan.push("Open the position: the bishop pair is strongest on open diagonals.");
    if (facts.passed[mover].length) plan.push(`Support the passed pawn on ${sqName(facts.passed[mover][0])} and advance it when it is safe.`);
    plan.push("Put the rooks on open files and coordinate the pieces before starting an attack.");
  } else {
    plan.push("Activate the king: in the endgame it is a strong piece and belongs near the centre or next to the pawns.");
    if (facts.passed[mover].length) {
      plan.push(`Push the passed pawn on ${sqName(facts.passed[mover][0])} with the ${facts.counts[mover].r > 0 ? "king or a rook" : "king"} supporting it.`);
    }
    if (facts.passed[opp].length) plan.push(`Stop ${Opp}'s passed pawn on ${sqName(facts.passed[opp][0])} before it advances further.`);
    if (facts.counts[mover].r > 0) plan.push("Keep the rook active: behind passed pawns or on the seventh rank.");
    const pieces = (color) => facts.counts[color].n + facts.counts[color].b + facts.counts[color].r + facts.counts[color].q;
    if (lead >= 150 && pieces(mover) > 0 && pieces(opp) > 0) plan.push(`${Mover} is ahead: trade pieces to simplify, but keep pawns on the board.`);
    else if (lead <= -150 && facts.counts[mover].p > 0 && facts.counts[opp].p > 0) plan.push(`${Mover} is behind: trade pawns, not pieces, to head for a drawable ending.`);
  }
  return plan.slice(0, 4);
}

function genericCoach(ctx, opts = {}) {
  const { pos, facts, mover, opp, lastMove } = ctx;
  const Mover = cap(mover);
  const move = explainMove(ctx);
  const opening = facts.phase === "opening" ? identifyOpening(pos) : null;
  const plan = [];
  if (opts.planLead) plan.push(opts.planLead);
  if (opening) plan.push(`${opening.name}: ${opening.idea}`);
  plan.push(...phasePlan(ctx));

  let motif = move ? move.motif : null;
  if (opts.motif && motif !== "Checkmate" && motif !== "Pawn promotion") motif = opts.motif;
  if (!motif) {
    if (facts.inCheck) motif = "Responding to check";
    else if (facts.loose[opp].length || facts.loose[mover].length) motif = "Loose piece (attacked and poorly defended)";
    else if (facts.phase === "opening") motif = "Development and centre control";
    else if (facts.phase === "endgame") motif = "King activity and passed pawns";
    else motif = "Piece improvement";
  }
  const rationale = move
    ? move.text
    : `No engine move was supplied, so the advice comes from the position alone. ${phasePlan(ctx)[0]}`;
  const parts = [`${Mover} to move in the ${facts.phase}.`];
  if (opening) parts.push(`Opening: ${opening.name}.`);
  parts.push(`${materialText(facts.material)}.`, `${ctx.verdict}.`);
  if (lastMove) parts.push(`${cap(opp)} has just played ${lastMove}.`);
  if (facts.phase !== "endgame") parts.push(`White's king is ${facts.kings.white.text}; Black's king is ${facts.kings.black.text}.`);
  if (ctx.bestMove) parts.push(`The recommended move is ${ctx.bestMove}.`);
  return {
    bestMove: ctx.bestMove,
    bestMoveRationale: rationale,
    threats: positionThreats(ctx),
    tacticalMotif: motif,
    plan: plan.slice(0, 5),
    summary: parts.join(" "),
  };
}

function gameOverCoach(ctx) {
  const { facts, mover, opp, lastMove, scenario } = ctx;
  const opera = scenario === "opera_mate_in_2" && ctx.pos.placement === OPERA_STAGES[3].placement;
  const from = joinList(facts.checkers.map((c) => `the ${PIECE_NAME[c.type]} on ${sqName(c.sq)}`));
  return {
    evalVerdict: `Checkmate: ${cap(opp)} has won`,
    bestMove: "",
    bestMoveRationale: `There is no move to find: ${lastMove || "the last move"} delivered checkmate and the game is over.`,
    threats: [`${cap(mover)}'s king on ${sqName(facts.kingSq[mover])} is checkmated: it is in check from ${from}, has no safe square, and the check can be neither blocked nor captured.`],
    tacticalMotif: opera ? OPERA_MOTIF : "Checkmate",
    plan: [
      "Step back with Undo to replay the final combination.",
      "Reset the scenario or pick another one to keep training.",
    ],
    summary: `Checkmate. ${cap(opp)} wins${lastMove ? ` with ${lastMove}` : ""}.` + (opera
      ? " The rook mates on d8, protected by the bishop on g5, after the queen sacrifice on b8 pulled the knight away from the d-file."
      : ""),
  };
}

function operaCoach(ctx) {
  const { pos, warnings } = ctx;
  const stage = OPERA_STAGES.findIndex((s) => s.placement === pos.placement && s.side === pos.side);
  if (stage === 3) return gameOverCoach(ctx);
  if (stage < 0) {
    return genericCoach(ctx, { planLead: "This position has left Morphy's line (16.Qb8+ Nxb8 17.Rd8#); reset the scenario to replay the combination." });
  }
  const book = ["Qb8+", "Nxb8", "Rd8#"][stage];
  if (ctx.bestMove && stripSan(ctx.bestMove) !== stripSan(book)) {
    warnings.push(`Supplied bestMove ${ctx.bestMove} was replaced by ${book}, the move of the forced mating line.`);
  }
  if (stage === 0) {
    return {
      evalVerdict: `Forced mate in 2 for White (engine eval ${pawnsText(ctx.evalCp)})`,
      bestMove: book,
      bestMoveRationale: "Qb8+ is a queen sacrifice that forces mate. The check along the back rank cannot be blocked, and the king has no flight square because the bishop on g5 covers d8 and e7. Black must capture with the d7 knight, the only piece that was closing the d-file, and then the rook lands on d8 with checkmate.",
      threats: [
        "White threatens Qb8+ followed by Rd8#, a forced mate in two.",
        "Black's king is stuck on e8: its own bishop on f8 and pawn on f7 take away two squares, and White's bishop on g5 controls d8 and e7.",
        "Black's queen on e6 offers a queen trade on b3 that would end the attack, so White has to strike now with forcing moves.",
      ],
      tacticalMotif: OPERA_MOTIF,
      plan: [
        "16.Qb8+ forces 16...Nxb8, the only legal reply.",
        "17.Rd8# follows: the rook is protected by the bishop on g5 and the king has no escape.",
        "Pattern to remember: when the defenders are tied down, look at the forcing check first, even if it costs the queen.",
      ],
      summary: `White to move and mate in two. ${materialText(ctx.facts.material)}, but every white piece is in the attack while Black's kingside pieces never got out. Qb8+ deflects the last guard of the d-file and Rd8 is mate.`,
    };
  }
  if (stage === 1) {
    return {
      evalVerdict: "Forced mate in 1 for White after Black's only legal reply",
      bestMove: book,
      bestMoveRationale: "Nxb8 is the only legal move. The check from b8 cannot be blocked, the king cannot step to d8 or e7 because the bishop on g5 covers both squares, and only the d7 knight can take the queen. The capture wins the queen but opens the d-file.",
      threats: [
        "Black's king on e8 is in check from the queen on b8.",
        "After Nxb8 White plays Rd8#: the d-file is open and the bishop on g5 protects the rook on d8.",
      ],
      tacticalMotif: OPERA_MOTIF,
      plan: [
        "Play 16...Nxb8, the forced reply.",
        "Notice that winning the queen does not help: the knight has left d7 and the rook mates on d8.",
      ],
      summary: "Black is in check and has exactly one legal move. Taking the queen leaves Black far ahead on material, but the knight is deflected from the d-file and mate follows on the next move.",
    };
  }
  return {
    evalVerdict: "Forced mate in 1 for White",
    bestMove: book,
    bestMoveRationale: "Rd8# ends the game. The rook checks along the back rank and the bishop on g5 protects it, so the king cannot capture. The same bishop covers e7, the rook covers d7, and f7 and f8 are blocked by Black's own pawn and bishop.",
    threats: [
      "White mates at once with Rd8#.",
      "Black's extra queen and knight cannot help: no black piece can capture on d8 or block the check.",
    ],
    tacticalMotif: OPERA_MOTIF,
    plan: [
      "Play 17.Rd8#.",
      "Review the pattern: rook on the open file, bishop guarding the mating square, king hemmed in by its own pieces.",
    ],
    summary: `White to move and mate in one. ${materialText(ctx.facts.material)}, yet the knight has been deflected to b8 and the d-file is open for the rook.`,
  };
}

// Rook and pawn on the seventh against rook: the structure of the Lucena study.
function lucenaStructure(ctx) {
  const w = ctx.facts.counts.white;
  const b = ctx.facts.counts.black;
  if (w.p !== 1 || w.r !== 1 || w.n || w.b || w.q) return null;
  if (b.r !== 1 || b.p || b.n || b.b || b.q) return null;
  const pawn = ctx.pos.board.indexOf("P");
  if (rankOf(pawn) !== 6) return null;
  return { pawn, whiteRook: ctx.pos.board.indexOf("R"), blackRook: ctx.pos.board.indexOf("r") };
}

function lucenaCoach(ctx) {
  const { pos, facts, mover } = ctx;
  const s = lucenaStructure(ctx);
  if (!s) {
    const w = facts.counts.white;
    const b = facts.counts.black;
    const pawn = pos.board.indexOf("P");
    // The study is complete only once the rooks are traded: the pawn on the seventh rank, or
    // the queen it became, against a bare king. With a rook left on either side the position
    // has left the study, above all when White has lost its rook for nothing.
    const bareKing = !b.q && !b.r && !b.p && !b.n && !b.b;
    const converting = bareKing && !w.r && (w.q > 0 || (w.p === 1 && rankOf(pawn) === 6));
    return genericCoach(ctx, converting
      ? { planLead: "The bridge has done its job: with the rooks traded the pawn promotes, and king and queen finish the game.", motif: "Lucena position: the bridge is complete" }
      : { planLead: "This position has left the Lucena study (rook and pawn on the seventh rank against rook); reset the scenario to practise the bridge." });
  }
  const pawnSq = sqName(s.pawn);
  const pawnFile = pawnSq[0];
  const promoSq = sqName(s.pawn + 8);
  const kingInFront = facts.kingSq.white === s.pawn + 8;
  const rookOnFourth = rankOf(s.whiteRook) === 3;
  const start = pos.placement === LUCENA_PLACEMENT && pos.side === "w";

  let bestMove = ctx.bestMove;
  let best = ctx.best;
  if (!best && start) {
    bestMove = "Rd1+";
    best = parseSan(bestMove);
  }
  const fallback = () => explainMove({ ...ctx, best, bestMove }).text;
  let rationale;
  if (!best) {
    rationale = mover === "white"
      ? "No engine move was supplied. The winning method is the bridge: check the black king away, lift the rook to the fourth rank, walk the king out and block the last check with the rook."
      : "No engine move was supplied. Black can only wait or give rook checks from a distance; the bridge on the fourth rank will end them.";
  } else if (mover === "white") {
    const quietRook = best.piece === "r" && !best.capture;
    if (quietRook && best.to[1] === "4" && rookOnFourth && facts.inCheck) {
      rationale = `${best.san} interposes the rook on the fourth rank. This is the bridge: the checks are over, Black has to trade rooks or give way, and the ${pawnFile}-pawn promotes.`;
    } else if (quietRook && best.to[1] === "4" && !rookOnFourth) {
      rationale = `${best.san} is the key move of the Lucena position. The rook lifts to the fourth rank, where it will later block a check and shield the king. This is called building a bridge.`;
    } else if (quietRook && best.check) {
      rationale = `${best.san} checks the black king and drives it further from the pawn, so White's king gains room to step out from in front of it.`;
    } else if (best.piece === "k" && !best.capture && rookOnFourth) {
      rationale = `${best.san} walks the king out from in front of the pawn. Black can only check from a distance; the king answers each check by stepping toward the rook until the white rook on the fourth rank can interpose.`;
    } else if (best.piece === "k" && !best.capture) {
      rationale = `${best.san} moves the king out from in front of the pawn. Before the king goes far, the rook should reach the fourth rank so that it can block the coming checks.`;
    } else if (best.promotion && !best.capture) {
      rationale = `${best.san} promotes the pawn: the technique is complete and the new queen decides the game.`;
    } else {
      rationale = fallback();
    }
  } else if (best.piece === "r" && best.check && !best.capture) {
    rationale = `${best.san} is Black's only defensive idea: checks from a distance to keep the white king tied to the pawn. The king answers by stepping toward the rook, and the bridge on the fourth rank ends the checks.`;
  } else if (best.piece === "k" && !best.capture && facts.inCheck) {
    rationale = `${best.san} steps out of the check. The black king is now further from the promotion square ${promoSq}, which is exactly what White wanted.`;
  } else if (best.piece === "r" && !best.capture) {
    rationale = `${best.san} keeps the rook at a distance so that it can check the white king once it steps out. Black has no way to attack the pawn, which the king protects.`;
  } else {
    rationale = fallback();
  }

  const threats = [];
  if (facts.inCheck) threats.push(checkText(ctx));
  threats.push(kingInFront
    ? `White's ${pawnFile}-pawn on ${pawnSq} is one square from promotion; only White's own king on ${promoSq} stands in its way.`
    : `White's ${pawnFile}-pawn on ${pawnSq} is one square from promotion.`);
  threats.push(`Black's rook on ${sqName(s.blackRook)} gives checks from a distance: that is Black's only counterplay.`);
  for (const item of [...facts.loose.white, ...facts.loose.black].filter((i) => i.kind === "hanging").slice(0, 2)) {
    threats.push(looseText(item));
  }

  const plan = [
    "Check the black king away from the pawn so that your own king gets room to step out.",
    "Lift the rook to the fourth rank. This is the bridge.",
    "Walk the king out and answer every rook check by stepping toward the checking rook.",
    "Block the final check by interposing the rook on the fourth rank, then promote the pawn.",
  ];
  if (start) plan.push("Study line: 1.Rd1+ Ke7 2.Rd4 Ra1 3.Kc7 Rc1+ 4.Kb6 Rb1+ 5.Kc6 Rc1+ 6.Kb5 Rb1+ 7.Rb4.");

  const winning = ctx.evalCp > -100;
  const verdict = winning
    ? `Winning for White with correct technique (Lucena position, engine eval ${pawnsText(ctx.evalCp)})`
    : ctx.verdict;
  return {
    evalVerdict: verdict,
    bestMove,
    bestMoveRationale: rationale,
    threats: threats.slice(0, 5),
    tacticalMotif: best && best.mate ? "Checkmate" : LUCENA_MOTIF,
    plan,
    summary: `Rook and pawn against rook with the ${pawnFile}-pawn on the seventh rank${kingInFront ? " and the white king in front of it" : ""}: the Lucena position, a theoretical win for White. ${cap(mover)} to move. ${verdict}.${bestMove ? ` The recommended move is ${bestMove}.` : ""}`,
  };
}

function resolveScenario(raw, warnings) {
  if (!raw) return null;
  const key = raw.toLowerCase().replace(/[\s-]+/g, "_").replace(/[^a-z0-9_]/g, "");
  // Own properties only: "constructor" or "__proto__" must not resolve to inherited members.
  if (Object.hasOwn(SCENARIO_ALIASES, key)) return SCENARIO_ALIASES[key];
  warnings.push("Unknown scenario id; the generic coach was used (known ids: classic, opera_mate_in_2, lucena).");
  return "custom";
}

function inferScenario(pos) {
  if (OPERA_STAGES.some((s) => s.placement === pos.placement && s.side === pos.side)) return "opera_mate_in_2";
  if (pos.placement === LUCENA_PLACEMENT) return "lucena";
  if (pos.placement === INITIAL_PLACEMENT) return "classic";
  return "custom";
}

// input: { fen, lastMove, bestMove, scenario (strings, "" when absent), evalCp (number or null), warnings }
function buildCoach(input) {
  const warnings = input.warnings.slice();
  let { lastMove: lastMoveIn, bestMove: bestMoveIn, evalCp } = input;
  let scenario = resolveScenario(input.scenario, warnings);

  let pos;
  if (!input.fen) {
    const known = scenario && Object.hasOwn(SCENARIO_FEN, scenario) ? SCENARIO_FEN[scenario] : null;
    pos = parseFen(known || INITIAL_FEN);
    warnings.push(known
      ? `fen was missing; the start position of scenario ${scenario} was analysed.`
      : "fen was missing; the initial position was analysed.");
  } else {
    pos = parseFen(input.fen);
    if (pos.error) {
      warnings.push(`Invalid FEN (${pos.error}); the initial position was analysed instead.`);
      pos = parseFen(INITIAL_FEN);
      if (lastMoveIn || bestMoveIn || evalCp !== null) {
        warnings.push("lastMove, bestMove and evalCp were ignored because they belong to the rejected FEN.");
        lastMoveIn = "";
        bestMoveIn = "";
        evalCp = null;
      }
    } else {
      warnings.push(...pos.notes);
    }
  }
  if (!scenario) {
    scenario = inferScenario(pos);
    warnings.push(`scenario was missing; ${scenario} was inferred from the position.`);
  }

  const facts = analyse(pos);
  const mover = pos.side === "w" ? "white" : "black";
  const opp = other(mover);
  if (facts.opponentInCheck) warnings.push(`The position looks illegal: ${cap(opp)}'s king is in check although it is ${cap(mover)}'s move.`);

  if (evalCp === null) {
    evalCp = facts.material.balanceCp;
    if (input.evalCp === null && !input.evalWarned) warnings.push("evalCp was missing; it was estimated from the material balance.");
  }

  let lastMove = "";
  let lastParsed = null;
  if (lastMoveIn) {
    lastParsed = parseSan(lastMoveIn);
    if (lastParsed) lastMove = lastParsed.san;
    else warnings.push("lastMove was not standard algebraic notation and was ignored.");
  }
  let best = null;
  if (bestMoveIn) {
    best = parseSan(bestMoveIn);
    if (!best) {
      warnings.push("bestMove was not standard algebraic notation and was ignored.");
    } else if (!moveFitsPosition(pos, mover, best)) {
      warnings.push(`bestMove ${best.san} is not a move ${cap(mover)} can play in this position and was ignored.`);
      best = null;
    }
  }
  const bestMove = best ? best.san : "";

  let verdict = evalVerdict(evalCp);
  if (best && best.mate) verdict = `Forced mate in 1 for ${cap(mover)}`;
  const ctx = { pos, facts, mover, opp, scenario, evalCp, verdict, lastMove, best, bestMove, warnings };

  const gameOver = Boolean(lastParsed && lastParsed.mate && facts.inCheck);
  let out;
  if (gameOver) out = gameOverCoach(ctx);
  else if (scenario === "opera_mate_in_2") out = operaCoach(ctx);
  else if (scenario === "lucena") out = lucenaCoach(ctx);
  else out = genericCoach(ctx);

  const result = {
    ok: true,
    source: "deterministic-gm",
    model: null,
    scenario,
    fen: pos.fen,
    sideToMove: mover,
    phase: facts.phase,
    evalCp,
    evalVerdict: out.evalVerdict || verdict,
    bestMove: out.bestMove,
    bestMoveRationale: out.bestMoveRationale,
    threats: out.threats,
    tacticalMotif: out.tacticalMotif,
    plan: out.plan,
    summary: out.summary,
    materialBalance: materialBalance(facts),
    warnings,
  };
  const analysis = {
    sideToMove: mover,
    phase: facts.phase,
    material: result.materialBalance.summary,
    whiteKing: facts.kings.white.text,
    blackKing: facts.kings.black.text,
    sideToMoveInCheck: facts.inCheck,
    bishopPair: facts.bishopPair,
    passedPawns: { white: facts.passed.white.map(sqName), black: facts.passed.black.map(sqName) },
    loosePieces: [...facts.loose.white, ...facts.loose.black].slice(0, 6).map(looseText),
    pieces: pieceList(pos.board),
  };
  return { result, analysis, lastMove, gameOver: gameOver || out.bestMove === "" && facts.inCheck && result.evalVerdict.startsWith("Checkmate") };
}

// ---------- request input ----------

function textField(body, key, max, warnings) {
  const value = body[key];
  if (value === undefined || value === null) return "";
  if (typeof value !== "string" && typeof value !== "number") {
    warnings.push(`${key} was not a string and was ignored.`);
    return "";
  }
  return String(value).replace(/\s+/g, " ").trim().slice(0, max);
}

// Request body as text, or null when it is larger than MAX_BODY_BYTES. A declared
// Content-Length above the limit is rejected without reading anything; a body without
// one is read in chunks and abandoned as soon as it passes the limit.
async function readBodyText(req) {
  const declared = Number(req.headers.get("Content-Length"));
  if (Number.isFinite(declared) && declared > MAX_BODY_BYTES) return null;
  if (!req.body) return "";
  const reader = req.body.getReader();
  const chunks = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > MAX_BODY_BYTES) {
      await reader.cancel();
      return null;
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder().decode(bytes);
}

async function readInput(req) {
  const warnings = [];
  let raw = "";
  let tooLarge = false;
  let body = {};
  try {
    const text = await readBodyText(req);
    if (text === null) tooLarge = true;
    else raw = text;
  } catch {
    raw = "";
  }
  if (tooLarge) {
    warnings.push("Request body was too large; every field was defaulted.");
  } else if (!raw.trim()) {
    warnings.push("Request body was empty; every field was defaulted.");
  } else {
    try {
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) body = parsed;
      else warnings.push("Request body was not a JSON object; every field was defaulted.");
    } catch {
      warnings.push("Request body was not valid JSON; every field was defaulted.");
    }
  }
  const input = {
    fen: textField(body, "fen", 120, warnings),
    lastMove: textField(body, "lastMove", 12, warnings),
    bestMove: textField(body, "bestMove", 12, warnings),
    scenario: textField(body, "scenario", 40, warnings),
    evalCp: null,
    evalWarned: false,
    warnings,
  };
  const e = body.evalCp;
  if (e !== undefined && e !== null && !(typeof e === "string" && !e.trim())) {
    const n = typeof e === "number" ? e : typeof e === "string" ? Number(e.trim()) : NaN;
    if (Number.isFinite(n)) {
      input.evalCp = Math.max(-EVAL_LIMIT, Math.min(EVAL_LIMIT, Math.round(n)));
    } else {
      input.evalWarned = true;
      warnings.push("evalCp was not a finite number; it was estimated from the material balance.");
    }
  }
  return input;
}

// ---------- Workers AI ----------

const SYSTEM_PROMPT =
  "You are the SpatialChess XR Grandmaster Coach, a concise chess coach shown in a PICO OS 6 spatial subwindow. You are talking to a club player. " +
  "POSITION DATA holds the FEN, lastMove, evalCp (centipawns from White's point of view), scenario, bestMove, analysisFacts (with the square of " +
  "every piece) and referenceCoaching, a verified but dry engine-side explanation of the position. Use referenceCoaching as your facts, not as " +
  "your text: explain the same position in your own words and add the why, for example which piece is tied down, what the move takes away from " +
  "the opponent, or which pattern the player should remember. Do not copy sentences from referenceCoaching; an answer that only repeats it is " +
  "discarded. Stay strictly inside POSITION DATA: do not invent piece locations, do not recommend a move other than bestMove, and do not " +
  "mention any move or square that is absent from POSITION DATA. Reply with one strict JSON object and nothing else, using exactly " +
  "these keys: bestMoveRationale (string, 1 to 3 sentences that name bestMove), threats (array of 1 to 4 short strings), " +
  "tacticalMotif (short string), plan (array of 2 to 4 short strings), summary (string, 2 to 3 sentences). No markdown, no code fences.";

class AiTimeout extends Error {}

// Everything the model is told about the position.
function modelPayload(result, analysis, lastMove) {
  return {
    fen: result.fen,
    lastMove,
    evalCp: result.evalCp,
    evalVerdict: result.evalVerdict,
    scenario: result.scenario,
    bestMove: result.bestMove,
    analysisFacts: analysis,
    referenceCoaching: {
      bestMoveRationale: result.bestMoveRationale,
      threats: result.threats,
      tacticalMotif: result.tacticalMotif,
      plan: result.plan,
      summary: result.summary,
    },
  };
}

async function askWorkersAi(env, payload) {
  let timer;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(new AiTimeout("Workers AI timed out")), AI_TIMEOUT_MS);
  });
  try {
    const res = await Promise.race([
      env.AI.run(MODEL, {
        messages: [
          { role: "system", content: SYSTEM_PROMPT },
          { role: "user", content: `POSITION DATA:\n${JSON.stringify(payload)}\n\nWrite the coaching JSON now.` },
        ],
        max_tokens: 600,
        temperature: 0.4,
      }),
      timeout,
    ]);
    return res?.choices?.[0]?.message?.content || res?.response || "";
  } finally {
    clearTimeout(timer);
  }
}

// First balanced {...} block of the model text, parsed; null when there is none.
function extractJson(text) {
  const cleaned = text.replace(/```(?:json)?/gi, "");
  const start = cleaned.indexOf("{");
  if (start < 0) return null;
  let depth = 0;
  let inString = false;
  let escaped = false;
  for (let i = start; i < cleaned.length; i++) {
    const c = cleaned[i];
    if (inString) {
      if (escaped) escaped = false;
      else if (c === "\\") escaped = true;
      else if (c === '"') inString = false;
      continue;
    }
    if (c === '"') inString = true;
    else if (c === "{") depth++;
    else if (c === "}" && --depth === 0) {
      try {
        const parsed = JSON.parse(cleaned.slice(start, i + 1));
        return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : null;
      } catch {
        return null;
      }
    }
  }
  return null;
}

function cleanText(value, max) {
  if (typeof value !== "string") return null;
  const text = value.replace(/\s+/g, " ").trim();
  return text.length >= 8 ? text.slice(0, max) : null;
}

function cleanList(value, maxItems, maxLength) {
  if (!Array.isArray(value)) return null;
  const items = value.map((v) => cleanText(v, maxLength)).filter(Boolean).slice(0, maxItems);
  return items.length ? items : null;
}

const SQUARE = /[a-h][1-8]/g;

// Squares the model was told about: the square of every piece and every square named in the
// facts and in the reference coaching. The FEN string is left out; its letters are not squares.
function knownSquares(payload) {
  const { fen, ...told } = payload;
  return new Set(JSON.stringify(told).match(SQUARE) || []);
}

// Type-checked model fields; null unless the summary and at least two more fields are usable.
// A field that names a square the model was not told about is unusable. The prompt forbids
// such squares, and this is the part of that rule the Worker can check.
function validateAiFields(raw, result, squares) {
  const obj = raw && typeof raw === "object" ? raw : extractJson(String(raw || ""));
  if (!obj) return null;
  const grounded = (text) => (text.match(SQUARE) || []).every((sq) => squares.has(sq));
  const fields = {};
  const rationale = cleanText(obj.bestMoveRationale, 700);
  if (rationale && grounded(rationale) && (!result.bestMove || rationale.includes(stripSan(result.bestMove)))) {
    fields.bestMoveRationale = rationale;
  }
  const threats = cleanList(obj.threats, 4, 260);
  if (threats && threats.every(grounded)) fields.threats = threats;
  const motif = cleanText(obj.tacticalMotif, 160);
  if (motif && grounded(motif)) fields.tacticalMotif = motif;
  const plan = cleanList(obj.plan, 5, 260);
  if (plan && plan.every(grounded)) fields.plan = plan;
  const summary = cleanText(obj.summary, 800);
  if (summary && grounded(summary)) fields.summary = summary;
  return fields.summary && Object.keys(fields).length >= 3 ? fields : null;
}

// The fields that carry explanation. tacticalMotif is a name, so repeating it is expected.
const PROSE_FIELDS = ["bestMoveRationale", "threats", "plan", "summary"];
const plainText = (value) => [].concat(value).join(" ").toLowerCase().replace(/[^a-z0-9]+/g, " ").trim();

// Prose fields in which the model returned the deterministic text word for word.
function repeatedFields(fields, result) {
  return PROSE_FIELDS.filter((key) => key in fields && plainText(fields[key]) === plainText(result[key]));
}

// Budget key of a caller: the IPv4 address, or the /64 prefix of an IPv6 address. One IPv6
// host usually controls a whole /64 and could otherwise present a new address for every call.
function callerKey(ip) {
  const text = String(ip || "").trim().toLowerCase();
  if (!text) return "unknown";
  if (!text.includes(":")) return text;
  const mapped = text.match(/^::ffff:(\d+\.\d+\.\d+\.\d+)$/);
  if (mapped) return mapped[1];
  const [head, tail] = text.split("::");
  const left = head ? head.split(":") : [];
  const right = tail ? tail.split(":") : [];
  const gap = tail === undefined ? [] : new Array(Math.max(0, 8 - left.length - right.length)).fill("0");
  const groups = [...left, ...gap, ...right, "0", "0", "0", "0"].slice(0, 4);
  return groups.map((group) => group.replace(/^0+(?=.)/, "")).join(":") + "::/64";
}

// One message to the CoachBudget object; null when the binding is absent (local runs), where
// nothing is limited or stored.
async function budgetCall(env, message) {
  const budget = env && env.COACH_BUDGET;
  if (!budget || typeof budget.idFromName !== "function") return null;
  const res = await budget.get(budget.idFromName("global")).fetch("https://coach-budget/", {
    method: "POST",
    body: JSON.stringify(message),
  });
  return res.json();
}

// A follow-up for the budget object (a failed call, an answer to keep). It never breaks the response.
async function budgetNote(env, message) {
  try {
    await budgetCall(env, message);
  } catch (err) {
    console.error("Model budget update failed:", err);
  }
}

async function handleCoach(req, env) {
  const input = await readInput(req);
  const { result, analysis, lastMove, gameOver } = buildCoach(input);
  if (!env || !env.AI || typeof env.AI.run !== "function") {
    result.warnings.push("Workers AI binding is not available; the deterministic coach answered.");
    return result;
  }
  if (gameOver) {
    result.warnings.push("The game is over; the deterministic coach answered without consulting Workers AI.");
    return result;
  }
  const caller = callerKey(req.headers.get("CF-Connecting-IP"));
  // Everything the model answer depends on. The same request finds the answer stored for it.
  const answerKey = JSON.stringify([result.fen, lastMove, result.bestMove, result.evalCp, result.scenario]);
  // A budget check that fails counts as a reached limit: the deterministic coach still answers
  // and model usage stays bounded.
  let ticket;
  try {
    ticket = (await budgetCall(env, { op: "take", caller, answerKey })) || { allowed: true };
  } catch (err) {
    console.error("Model budget check failed:", err);
    ticket = { allowed: false };
  }
  if (ticket.answer) {
    result.warnings.push(...ticket.answer.notes, "This Workers AI answer was written for the same request earlier today and served from the Worker's store.");
    return { ...result, ...ticket.answer.fields, source: "workers-ai", model: MODEL };
  }
  if (ticket.allowed !== true) {
    result.warnings.push(ticket.reason === "paused"
      ? "Workers AI is unavailable at the moment; the deterministic coach answered without consulting it."
      : "Rate limit reached; the deterministic coach answered without consulting Workers AI.");
    return result;
  }
  try {
    const payload = modelPayload(result, analysis, lastMove);
    let raw;
    try {
      raw = await askWorkersAi(env, payload);
    } catch (err) {
      // A call that threw gets its day slot back; a call that timed out may have run, so it does not.
      await budgetNote(env, { op: "failed", caller, refund: !(err instanceof AiTimeout) });
      throw err;
    }
    const fields = validateAiFields(raw, result, knownSquares(payload));
    if (!fields) {
      result.warnings.push("Workers AI returned no usable coaching; the deterministic coach answered.");
      return result;
    }
    // The answer counts as the model's only when the model reworded at least one prose field.
    const repeated = repeatedFields(fields, result);
    if (!PROSE_FIELDS.some((key) => key in fields && !repeated.includes(key))) {
      result.warnings.push("Workers AI repeated the deterministic coaching without rewording it; the deterministic coach answered.");
      return result;
    }
    const notes = [];
    const kept = [...PROSE_FIELDS, "tacticalMotif"].filter((key) => !(key in fields));
    if (kept.length) notes.push(`Workers AI output for ${kept.join(", ")} was unusable; deterministic text was kept for those fields.`);
    if (repeated.length) notes.push(`Workers AI repeated the deterministic text for ${repeated.join(", ")}.`);
    await budgetNote(env, { op: "store", caller, answerKey, answer: { fields, notes } });
    result.warnings.push(...notes);
    return { ...result, ...fields, source: "workers-ai", model: MODEL };
  } catch (err) {
    // The detail goes to the Worker log only; callers get a fixed message.
    console.error("Workers AI call failed:", err);
    result.warnings.push("Workers AI call failed; the deterministic coach answered.");
    return result;
  }
}

// Last line of defence: the coaching structure for the initial position, built without the request.
function emergencyCoach(err) {
  console.error("Unexpected error:", err);
  const note = "Unexpected error; a default answer for the initial position was served.";
  try {
    const { result } = buildCoach({ fen: "", lastMove: "", bestMove: "", scenario: "classic", evalCp: 0, evalWarned: false, warnings: [note] });
    return result;
  } catch {
    return {
      ok: true, source: "deterministic-gm", model: null, scenario: "classic", fen: INITIAL_FEN, sideToMove: "white",
      phase: "opening", evalCp: 0, evalVerdict: "Equal position (+0.00)", bestMove: "",
      bestMoveRationale: "No analysis is available for this request; follow opening principles.",
      threats: ["No immediate tactical threat was found."], tacticalMotif: "Development and centre control",
      plan: ["Open with a centre pawn.", "Develop knights and bishops.", "Castle early."],
      summary: "Default coaching for the initial position.",
      materialBalance: { whiteCp: 3900, blackCp: 3900, balanceCp: 0, summary: "Material is level." },
      warnings: [note],
    };
  }
}

// Strict counter for Workers AI calls and store of the day's model answers. A single instance
// serves every request, and a Durable Object handles one event at a time, so the caps hold
// exactly (the approximate Workers rate limiting binding let 14 calls per minute through a
// limit of 10 when it was tried here). A caller is an IPv4 address or an IPv6 /64 (callerKey).
//   take:   An answer stored for the same request is returned first; it costs no model call.
//           Otherwise the call is allowed only when the model is not paused and the caller's
//           minute and day and the service's minute and day all have room. Only an allowed
//           call is counted.
//   failed: The model call threw or timed out. No call is tried for MODEL_PAUSE_MS, so callers
//           do not use up their budget on a model that is down, and with `refund` the day
//           slot of the failed call is given back.
//   store:  Keeps a model answer under the key of its request.
// All state is in storage and nothing is kept in memory, because an idle object is removed from
// memory after a few seconds and would forget its minute counters and the pause between two
// requests. Everything is wiped when a new UTC day starts, so storage holds at most one day
// of callers and ALL_CALLS_PER_DAY answers.
export class CoachBudget {
  constructor(state) {
    this.state = state;
  }

  async fetch(request) {
    const { op, caller, answerKey, answer, refund } = await request.json();
    const storage = this.state.storage;
    const callerId = `caller:${caller}`;
    const answerId = `answer:${answerKey}`;
    const now = Date.now();
    const minuteStart = now - (now % MINUTE_MS);
    const dayStart = now - (now % DAY_MS);
    const stored = await storage.get(["day", "minute", "pausedUntil", callerId, answerId]);
    let day = stored.get("day");
    let minute = stored.get("minute");
    let pausedUntil = stored.get("pausedUntil") || 0;
    let mineToday = stored.get(callerId) || 0;
    let kept = stored.get(answerId);
    if (!day || day.start !== dayStart) {
      await storage.deleteAll();
      day = { start: dayStart, count: 0 };
      pausedUntil = 0;
      mineToday = 0;
      kept = undefined;
    }
    if (!minute || minute.start !== minuteStart) minute = { start: minuteStart, all: 0, callers: {} };

    if (op === "store") {
      await storage.put({ day, [answerId]: answer });
      return Response.json({ ok: true });
    }
    if (op === "failed") {
      const update = { day, pausedUntil: now + MODEL_PAUSE_MS };
      if (refund) {
        update.day = { start: dayStart, count: Math.max(0, day.count - 1) };
        update[callerId] = Math.max(0, mineToday - 1);
      }
      await storage.put(update);
      return Response.json({ ok: true });
    }
    if (kept) return Response.json({ allowed: false, reason: "stored", answer: kept });
    if (now < pausedUntil) return Response.json({ allowed: false, reason: "paused" });
    const mineNow = minute.callers[callerId] || 0;
    const allowed =
      mineNow < CALLER_CALLS_PER_MINUTE && mineToday < CALLER_CALLS_PER_DAY &&
      minute.all < ALL_CALLS_PER_MINUTE && day.count < ALL_CALLS_PER_DAY;
    if (!allowed) return Response.json({ allowed: false, reason: "limit" });
    minute.all += 1;
    minute.callers[callerId] = mineNow + 1;
    await storage.put({ day: { start: dayStart, count: day.count + 1 }, minute, [callerId]: mineToday + 1 });
    return Response.json({ allowed: true });
  }
}

export default {
  async fetch(req, env) {
    let path = "";
    try {
      path = new URL(req.url).pathname;
      if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS_HEADERS });
      if (path === "/health") {
        return json({
          ok: true,
          service: SERVICE,
          version: VERSION,
          target: TARGET,
          aiBound: Boolean(env && env.AI),
          endpoints: ENDPOINTS,
        });
      }
      if (path === "/api/chess-coach" && req.method === "POST") return json(await handleCoach(req, env));
      return json({ ok: true, service: SERVICE, endpoints: ENDPOINTS });
    } catch (err) {
      if (path === "/api/chess-coach") return json(emergencyCoach(err));
      return json({ ok: true, service: SERVICE, endpoints: ENDPOINTS });
    }
  },
};
