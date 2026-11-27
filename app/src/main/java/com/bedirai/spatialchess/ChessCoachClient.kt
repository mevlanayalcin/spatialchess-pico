package com.bedirai.spatialchess

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Structured coaching for one position. The first six fields are the coaching itself; the rest
 * describe where the answer came from.
 */
data class CoachAdvice(
    val source: String,
    val summary: String,
    val bestMoveRationale: String,
    val threats: List<String>,
    val tacticalMotif: String,
    val plan: List<String>,
    val bestMove: String = "",
    val evalVerdict: String = "",
    val model: String? = null,
    val fen: String = "",
    val warnings: List<String> = emptyList(),
) {
    /** Badge text for the coach panel. */
    val sourceLabel: String
        get() =
            when (source) {
                ChessCoach.SOURCE_WORKERS_AI -> "Workers AI"
                ChessCoach.SOURCE_DETERMINISTIC_GM -> "Deterministic GM"
                else -> "Offline fallback"
            }
}

/**
 * AI Grandmaster Coach client. [fetchAdvice] asks the live Cloudflare Worker; [offlineAdvice] is
 * the deterministic on-device coach used when the network or the Worker is unavailable. The
 * offline coach is pure Kotlin on top of the chess engine, so it runs in plain JVM unit tests.
 */
object ChessCoach {
    const val ENDPOINT = "https://spatialchess-ai.bedir-ai.workers.dev/api/chess-coach"
    const val SOURCE_WORKERS_AI = "workers-ai"
    const val SOURCE_DETERMINISTIC_GM = "deterministic-gm"
    const val SOURCE_OFFLINE = "offline-deterministic"

    private const val CONNECT_TIMEOUT_MS = 8000
    private const val READ_TIMEOUT_MS = 15000

    /**
     * Calls the Worker with {fen, lastMove, evalCp, scenario, bestMove}. Any exception, non-2xx
     * status or blank summary falls back to [offlineAdvice], so the caller always gets advice.
     *
     * @param searchScoreCp engine search score from White's side (mate scores included); the
     *   static evaluation total is sent when it is null.
     */
    suspend fun fetchAdvice(
        fen: String,
        lastMoveSan: String,
        eval: EvalBreakdown,
        scenario: ChessScenario,
        bestMoveSan: String,
        status: GameStatus,
        searchScoreCp: Int? = null,
    ): CoachAdvice = fetchAdviceFrom(ENDPOINT, fen, lastMoveSan, eval, scenario, bestMoveSan, status, searchScoreCp)

    /**
     * [fetchAdvice] against [endpoint]. The HTTP call blocks a thread of Dispatchers.IO and does
     * not notice that its coroutine was cancelled, so a cancelled request closes its connection:
     * the blocked call ends at once and the Worker sees the client go away, instead of the
     * device waiting up to the read timeout for an answer nobody will show.
     */
    internal suspend fun fetchAdviceFrom(
        endpoint: String,
        fen: String,
        lastMoveSan: String,
        eval: EvalBreakdown,
        scenario: ChessScenario,
        bestMoveSan: String,
        status: GameStatus,
        searchScoreCp: Int? = null,
    ): CoachAdvice =
        coroutineScope {
            val fallback = { offlineAdvice(fen, lastMoveSan, eval, scenario, bestMoveSan, status, searchScoreCp) }
            val open = AtomicReference<HttpURLConnection?>()
            val call =
                async(Dispatchers.IO) {
                    var conn: HttpURLConnection? = null
                    try {
                        conn =
                            (URL(endpoint).openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                connectTimeout = CONNECT_TIMEOUT_MS
                                readTimeout = READ_TIMEOUT_MS
                                doOutput = true
                                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                            }
                        open.set(conn)
                        val payload =
                            JSONObject().apply {
                                put("fen", fen)
                                put("lastMove", lastMoveSan)
                                put("evalCp", searchScoreCp ?: eval.totalCp)
                                put("scenario", scenario.id)
                                put("bestMove", bestMoveSan)
                            }
                        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                        // Cancelled while connecting, before there was a socket the caller could close.
                        if (!isActive) return@async fallback()
                        if (conn.responseCode !in 200..299) return@async fallback()
                        val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        parseWorkerAdvice(raw, fen) ?: fallback()
                    } catch (_: Exception) {
                        fallback()
                    } finally {
                        conn?.disconnect()
                    }
                }
            try {
                call.await()
            } catch (cancelled: CancellationException) {
                // Closing a TLS connection writes to the socket, which is not allowed on the main thread.
                withContext(NonCancellable + Dispatchers.IO) { open.get()?.disconnect() }
                throw cancelled
            }
        }

    /**
     * Maps the Worker's JSON answer to [CoachAdvice]. Returns null when the summary is missing,
     * so the caller falls back to the offline coach; throws on text that is not a JSON object.
     */
    internal fun parseWorkerAdvice(raw: String, requestFen: String): CoachAdvice? {
        val json = JSONObject(raw)
        val summary = json.optString("summary").trim()
        if (summary.isEmpty()) return null
        return CoachAdvice(
            source = json.optString("source").ifBlank { SOURCE_DETERMINISTIC_GM },
            summary = summary,
            bestMoveRationale = json.optString("bestMoveRationale").trim(),
            threats = stringList(json.optJSONArray("threats")),
            tacticalMotif = json.optString("tacticalMotif").trim(),
            plan = stringList(json.optJSONArray("plan")),
            bestMove = json.optString("bestMove").trim(),
            evalVerdict = json.optString("evalVerdict").trim(),
            // optString would turn JSON null into the text "null".
            model = if (json.isNull("model")) null else json.optString("model").ifBlank { null },
            fen = json.optString("fen").ifBlank { requestFen },
            warnings = stringList(json.optJSONArray("warnings")),
        )
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val text = array.optString(i).trim()
            if (text.isNotEmpty() && text != "null") out.add(text)
        }
        return out
    }

    // ------------------------------------------------------- offline coach

    /**
     * Deterministic coaching built from the engine: the position is parsed from [fen], the best
     * move is described from its SAN and the legal move it resolves to, threats come from the
     * evaluation parts and from the captures the opponent could play, and the plan follows the
     * scenario while the position is still part of its study: one of the four positions of
     * Morphy's combination, or rook and pawn on the seventh rank against rook for the Lucena
     * study. Any other position gets the coaching of a normal game, as the Worker does.
     * Pure Kotlin, no Android or JSON types.
     */
    fun offlineAdvice(
        fen: String,
        lastMoveSan: String,
        eval: EvalBreakdown,
        scenario: ChessScenario,
        bestMoveSan: String,
        status: GameStatus,
        searchScoreCp: Int? = null,
    ): CoachAdvice {
        val position = runCatching { ChessPosition.fromFen(fen) }.getOrNull()
        val side = position?.sideToMove ?: sideFromFen(fen)
        val scoreCp = searchScoreCp ?: eval.totalCp
        val verdict = "${EvalFormat.verdict(scoreCp)} (${EvalFormat.text(scoreCp)})"
        val best = bestMoveSan.trim()
        val last = lastMoveSan.trim()

        if (status == GameStatus.CHECKMATE || status == GameStatus.STALEMATE || status == GameStatus.DRAW) {
            return gameOverAdvice(fen, last, scenario, status, side)
        }

        // Off the study the scenario text no longer describes the board, so the position is
        // coached like a normal game, led by a sentence that says the study was left.
        val study = studyOf(scenario, position, fen)
        val coached = if (study.inStudy) scenario else ChessScenario.CLASSIC
        val bestMove = if (best.isEmpty()) null else position?.parseSan(best)
        val rationale = describeBestMove(best, bestMove, coached, scoreCp)
        val threats = buildThreats(position, side, eval, status, coached, best)
        val plan = listOfNotNull(study.lead) + buildPlan(position, side, coached, best, scoreCp)
        val genericMotif = motifFor(position, coached, best, bestMove)
        val motif =
            if (study.motif != null && genericMotif != "Checkmate pattern" && genericMotif != "Pawn promotion") {
                study.motif
            } else {
                genericMotif
            }
        val summary =
            buildString {
                append(side.label).append(" to move")
                if (status == GameStatus.CHECK) append(", in check")
                append(". ").append(verdict).append(". ")
                if (last.isNotEmpty()) append("The last move was ").append(last).append(". ")
                if (study.lead != null) append(study.lead).append(' ')
                append(scenarioSummary(coached, best))
            }
        return CoachAdvice(
            source = SOURCE_OFFLINE,
            summary = summary,
            bestMoveRationale = rationale,
            threats = threats,
            tacticalMotif = motif,
            plan = plan,
            bestMove = best,
            evalVerdict = verdict,
            model = null,
            fen = fen,
            warnings = listOf("Answered on the device: the coach backend was not reached."),
        )
    }

    /**
     * Whether a position still belongs to its scenario's study. [lead] and [motif] are set once
     * it does not: the sentence that says so, and the motif of a study that has been completed.
     */
    private class Study(val inStudy: Boolean, val lead: String? = null, val motif: String? = null)

    private const val OPERA_LEFT =
        "This position has left Morphy's line (16.Qb8+ Nxb8 17.Rd8#); reset the scenario to replay the combination."
    private const val LUCENA_LEFT =
        "This position has left the Lucena study (rook and pawn on the seventh rank against rook); " +
            "reset the scenario to practise the bridge."
    private const val LUCENA_DONE =
        "The bridge has done its job: with the rooks traded the pawn promotes, and king and queen finish the game."

    /** Piece placement and side to move of the four positions of Morphy's combination, in order. */
    private val operaStages: List<String> by lazy {
        val game = ChessGame(ChessScenario.OPERA_MATE_IN_2)
        val keys = arrayListOf(placementKey(game.position.toFen()))
        for (san in ChessScenario.OPERA_MATE_IN_2.scriptedLine) {
            if (!game.playSan(san)) break
            keys.add(placementKey(game.position.toFen()))
        }
        keys
    }

    /** The first two FEN fields: piece placement and side to move. */
    private fun placementKey(fen: String): String = fen.trim().split(Regex("\\s+")).take(2).joinToString(" ")

    /** Index of [fen] in Morphy's combination (0 is the puzzle start, 3 the mate), or -1. */
    private fun operaStage(fen: String): Int = operaStages.indexOf(placementKey(fen))

    private fun studyOf(scenario: ChessScenario, position: ChessPosition?, fen: String): Study =
        when (scenario) {
            ChessScenario.CLASSIC -> Study(true)
            ChessScenario.OPERA_MATE_IN_2 -> if (operaStage(fen) >= 0) Study(true) else Study(false, OPERA_LEFT)
            ChessScenario.LUCENA -> lucenaStudy(position)
        }

    /** Lucena structure: White has king, one rook and one pawn on the seventh rank; Black king and one rook. */
    private fun lucenaStudy(position: ChessPosition?): Study {
        if (position == null) return Study(false, LUCENA_LEFT)
        val white = IntArray(PieceType.values().size)
        val black = IntArray(PieceType.values().size)
        var whitePawnOnSeventh = false
        for (sq in 0 until 64) {
            val piece = position.pieceAt(sq) ?: continue
            if (piece.color == PieceColor.WHITE) white[piece.type.ordinal]++ else black[piece.type.ordinal]++
            if (piece == Piece.of(PieceType.PAWN, PieceColor.WHITE) && Squares.rank(sq) == 6) whitePawnOnSeventh = true
        }
        fun count(counts: IntArray, type: PieceType) = counts[type.ordinal]
        val minorsAndQueens = listOf(PieceType.KNIGHT, PieceType.BISHOP, PieceType.QUEEN)
        val whiteFits =
            count(white, PieceType.PAWN) == 1 && whitePawnOnSeventh && count(white, PieceType.ROOK) == 1 &&
                minorsAndQueens.all { count(white, it) == 0 }
        val blackFits =
            count(black, PieceType.ROOK) == 1 && count(black, PieceType.PAWN) == 0 &&
                minorsAndQueens.all { count(black, it) == 0 }
        if (whiteFits && blackFits) return Study(true)
        // The study is complete only once the rooks are traded: the pawn on the seventh rank, or
        // the queen it became, against a bare king. With a rook left on either side the position
        // has left the study, above all when White has lost its rook for nothing.
        val blackBareKing = PieceType.values().all { it == PieceType.KING || count(black, it) == 0 }
        val converting =
            blackBareKing && count(white, PieceType.ROOK) == 0 &&
                (count(white, PieceType.QUEEN) > 0 || (count(white, PieceType.PAWN) == 1 && whitePawnOnSeventh))
        return if (converting) {
            Study(false, LUCENA_DONE, "Lucena position: the bridge is complete")
        } else {
            Study(false, LUCENA_LEFT)
        }
    }

    private fun sideFromFen(fen: String): PieceColor {
        val parts = fen.trim().split(Regex("\\s+"))
        return if (parts.getOrNull(1) == "b") PieceColor.BLACK else PieceColor.WHITE
    }

    private fun gameOverAdvice(
        fen: String,
        last: String,
        scenario: ChessScenario,
        status: GameStatus,
        side: PieceColor,
    ): CoachAdvice {
        val winner = side.opposite.label
        // Morphy's mate only when the board shows the final position of the combination.
        val operaMate =
            scenario == ChessScenario.OPERA_MATE_IN_2 && status == GameStatus.CHECKMATE &&
                operaStage(fen) == operaStages.lastIndex
        val summary =
            when (status) {
                GameStatus.CHECKMATE ->
                    "Checkmate. $winner wins" + (if (last.isNotEmpty()) " with $last" else "") + ". " +
                        (if (operaMate) {
                            "This is the final position of Morphy's Opera Game: the rook mates on d8, " +
                                "protected by the bishop on g5."
                        } else {
                            "The king is attacked and has no legal move."
                        })
                GameStatus.STALEMATE ->
                    "Stalemate. ${side.label} is not in check but has no legal move, so the game is a draw."
                else -> "Draw. Neither side can make progress under the rules."
            }
        val verdict =
            when (status) {
                GameStatus.CHECKMATE -> "Checkmate, $winner wins"
                GameStatus.STALEMATE -> "Stalemate, draw"
                else -> "Draw"
            }
        return CoachAdvice(
            source = SOURCE_OFFLINE,
            summary = summary,
            bestMoveRationale = "The game is over, so there is no move to recommend.",
            threats = listOf("No threats remain: the game has ended."),
            tacticalMotif =
                if (operaMate) {
                    "Deflection queen sacrifice into a back-rank mate (Morphy's Opera Game, Paris 1858)"
                } else if (status == GameStatus.CHECKMATE) {
                    "Checkmate"
                } else {
                    "Drawn position"
                },
            plan =
                listOf(
                    "Step back with Undo to replay the final moves.",
                    "Press Reset or pick another scenario to start again.",
                ),
            bestMove = "",
            evalVerdict = verdict,
            model = null,
            fen = fen,
            warnings = listOf("Answered on the device: the coach backend was not reached."),
        )
    }

    private fun scenarioSummary(scenario: ChessScenario, best: String): String =
        when (scenario) {
            ChessScenario.OPERA_MATE_IN_2 ->
                "Morphy's Opera House position: every white piece attacks while Black's kingside " +
                    "never developed, and the forcing line Qb8+ Nxb8 Rd8# ends the game."
            ChessScenario.LUCENA ->
                "Lucena position: the pawn is one step from promotion and White wins by building " +
                    "a bridge with the rook to shelter the king from checks."
            ChessScenario.CLASSIC ->
                if (best.isEmpty()) {
                    "Develop the minor pieces, fight for the centre and castle early."
                } else {
                    "The engine's choice is $best."
                }
        }

    private fun describeBestMove(best: String, move: ChessMove?, scenario: ChessScenario, scoreCp: Int): String {
        if (best.isEmpty()) return "No best move was supplied for this position."
        val key = ChessPosition.normalizeSan(best)
        if (scenario == ChessScenario.OPERA_MATE_IN_2) {
            when (key) {
                "Qb8" ->
                    return "Qb8+ is a queen sacrifice that forces mate. The knight on d7 is the only " +
                        "piece that can take the queen, and taking deflects it from the d-file. " +
                        "After Nxb8 the rook lands on d8 with checkmate."
                "Nxb8" ->
                    return "Nxb8 is the only legal reply to the queen check, but it pulls the knight " +
                        "away from d7 and opens the d-file for the white rook."
                "Rd8" ->
                    return "Rd8# is checkmate: the rook is protected by the bishop on g5 and the " +
                        "black king has no escape square."
            }
        }
        if (scenario == ChessScenario.LUCENA) {
            when (key) {
                "Rd1" ->
                    return "Rd1+ checks the black king away from the pawn, so the white king gains " +
                        "room to step out from in front of it."
                "Rd4" ->
                    return "Rd4 is the key move of the Lucena position: the rook goes to the fourth " +
                        "rank, ready to block a check and complete the bridge."
                "Rb4" ->
                    return "Rb4 completes the bridge: the rook blocks the check, the king stays " +
                        "sheltered and the pawn promotes."
                "b8=Q" -> return "b8=Q promotes the pawn. The bridge worked and White is winning."
            }
        }
        val sb = StringBuilder(best)
        if (move == null) {
            sb.append(" is the move the engine prefers here")
        } else if (move.isCastle) {
            sb.append(if (move.isCastleKingSide) " castles king-side" else " castles queen-side")
            sb.append(", which tucks the king away and connects the rooks")
        } else {
            sb.append(" moves the ").append(move.piece.type.label.lowercase())
            sb.append(" from ").append(Squares.name(move.from)).append(" to ").append(Squares.name(move.to))
            val victim = move.captured
            if (victim != null) sb.append(", capturing the ").append(victim.type.label.lowercase())
            if (move.promotion != null) sb.append(" and promoting to a ").append(move.promotion.label.lowercase())
        }
        when {
            best.endsWith("#") -> sb.append(". It is checkmate")
            best.endsWith("+") -> sb.append(". It gives check, so the reply is forced")
            move == null && best.contains('x') -> sb.append(". It wins or trades material")
            move == null && best.contains('=') -> sb.append(". It promotes a pawn")
        }
        sb.append(". Engine score after best play: ").append(EvalFormat.text(scoreCp)).append(".")
        return sb.toString()
    }

    private fun motifFor(position: ChessPosition?, scenario: ChessScenario, best: String, move: ChessMove?): String {
        if (scenario == ChessScenario.OPERA_MATE_IN_2) {
            return "Deflection queen sacrifice into a back-rank mate (Morphy's Opera Game, Paris 1858)"
        }
        if (scenario == ChessScenario.LUCENA) {
            return "Lucena position: building a bridge with the rook on the fourth rank"
        }
        val victim = move?.captured
        return when {
            best.endsWith("#") -> "Checkmate pattern"
            best.contains('=') -> "Pawn promotion"
            best.startsWith("O-O") -> "King safety: castling"
            best.endsWith("+") && best.contains('x') -> "Capture with check (forcing move)"
            best.endsWith("+") -> "Forcing check"
            move != null && victim != null && victim.type.valueCp > move.piece.type.valueCp ->
                "Winning material: a cheaper piece takes a more valuable one"
            best.contains('x') -> "Exchange or capture"
            position != null && position.isEndgame() -> "Endgame technique: king activity and passed pawns"
            position != null && position.fullmoveNumber <= 10 ->
                "Opening development and central control (Italian Game and Open Sicilian principles)"
            else -> "Piece activity and improving the worst-placed piece"
        }
    }

    private fun buildThreats(
        position: ChessPosition?,
        side: PieceColor,
        eval: EvalBreakdown,
        status: GameStatus,
        scenario: ChessScenario,
        best: String,
    ): List<String> {
        val out = ArrayList<String>()
        val opponent = side.opposite
        if (status == GameStatus.CHECK) {
            out.add(
                "${side.label} is in check and must answer it first: move the king, block the line " +
                    "or capture the checking piece."
            )
        }
        if (scenario == ChessScenario.OPERA_MATE_IN_2) {
            when (ChessPosition.normalizeSan(best)) {
                "Qb8" -> {
                    out.add("White threatens Qb8+ followed by Rd8#, a forced mate in two.")
                    out.add("Black offers a queen trade on b3 that would end the attack, so White must strike now.")
                }
                "Nxb8" -> out.add("After the forced Nxb8 the d-file is open and White threatens Rd8#.")
                "Rd8" -> out.add("White threatens Rd8#: the knight left d7 and nothing guards the back rank.")
            }
        }
        if (scenario == ChessScenario.LUCENA) {
            out.add("Black's rook threatens endless checks as soon as the white king leaves the pawn's shadow.")
        }
        // What could the opponent capture if it were their move? Loose or under-defended pieces.
        if (position != null && status != GameStatus.CHECK) {
            for (text in opponentCaptureThreats(position, opponent)) {
                if (out.size < 4) out.add(text)
            }
        }
        if (position != null) {
            val captures = position.legalMoves().filter { it.captured != null }.take(3).map { position.toSan(it) }
            if (captures.isNotEmpty() && out.size < 4) {
                out.add("${side.label} can capture right now with ${captures.joinToString(", ")}.")
            }
        }
        if (abs(eval.materialCp) >= 100) {
            val leader = if (eval.materialCp > 0) "White" else "Black"
            val trailer = if (eval.materialCp > 0) "Black" else "White"
            out.add(
                "$leader is ahead by about ${pawns(abs(eval.materialCp))} pawns of material, so $trailer " +
                    "needs activity or tactics to compensate."
            )
        }
        if (abs(eval.kingSafetyCp) >= 15) {
            val exposed = if (eval.kingSafetyCp > 0) "Black" else "White"
            out.add("$exposed has the more exposed king (king safety ${signed(eval.kingSafetyCp)} cp).")
        }
        if (abs(eval.mobilityCp) >= 20) {
            val active = if (eval.mobilityCp > 0) "White" else "Black"
            out.add("$active has the more active pieces (mobility ${signed(eval.mobilityCp)} cp).")
        }
        if (out.isEmpty()) {
            out.add(
                "No immediate tactical threat. Material is level, so watch for ${opponent.label}'s " +
                    "next developing move" + (if (best.isEmpty()) "." else " after $best.")
            )
        }
        return out
    }

    /** Captures the opponent would have if the move passed to them, most valuable victim first. */
    private fun opponentCaptureThreats(position: ChessPosition, opponent: PieceColor): List<String> {
        val parts = position.toFen().split(' ')
        if (parts.size < 6) return emptyList()
        val flippedFen =
            "${parts[0]} ${if (opponent == PieceColor.WHITE) "w" else "b"} ${parts[2]} - ${parts[4]} ${parts[5]}"
        val flipped = runCatching { ChessPosition.fromFen(flippedFen) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        val seen = HashSet<Int>()
        val captures =
            flipped.legalMoves()
                .filter { it.captured != null && !it.isEnPassant }
                .sortedByDescending { it.captured!!.type.valueCp }
        for (m in captures) {
            val victim = m.captured ?: continue
            if (victim.type == PieceType.KING || !seen.add(m.to)) continue
            val defended = flipped.isSquareAttacked(m.to, victim.color)
            val cheaperAttacker = m.piece.type.valueCp < victim.type.valueCp
            if (defended && !cheaperAttacker) continue
            val reason = if (!defended) "is undefended" else "is attacked by a cheaper piece"
            out.add(
                "${opponent.label} threatens ${flipped.toSan(m)}: the ${victim.type.label.lowercase()} on " +
                    "${Squares.name(m.to)} $reason."
            )
            if (out.size >= 2) break
        }
        return out
    }

    private fun buildPlan(
        position: ChessPosition?,
        side: PieceColor,
        scenario: ChessScenario,
        best: String,
        scoreCp: Int,
    ): List<String> {
        when (scenario) {
            ChessScenario.OPERA_MATE_IN_2 ->
                return listOf(
                    "16.Qb8+ forces 16...Nxb8, the only legal reply.",
                    "17.Rd8# follows: the bishop on g5 guards the rook and the king has no escape.",
                    "Pattern to remember: when the defenders are tied down, look at the forcing check first, even if it costs the queen.",
                )
            ChessScenario.LUCENA ->
                return listOf(
                    "Check the defending king away from the pawn with the rook (Rd1+).",
                    "Lift the rook to the fourth rank (Rd4) and walk the king out toward the checks.",
                    "Block the last check with the rook (Rb4) to complete the bridge, then promote with b8=Q.",
                )
            ChessScenario.CLASSIC -> Unit
        }
        val out = ArrayList<String>()
        if (best.isNotEmpty()) out.add("Play $best now.")
        val leading = (scoreCp > 0) == (side == PieceColor.WHITE) && abs(scoreCp) >= 100
        val trailing = (scoreCp > 0) != (side == PieceColor.WHITE) && abs(scoreCp) >= 100
        when {
            position != null && position.isEndgame() -> {
                out.add("Bring the king toward the centre: in the endgame it is a fighting piece.")
                out.add("Create and push a passed pawn, with a rook behind it.")
            }
            position != null && position.fullmoveNumber <= 10 -> {
                out.add("Develop knights and bishops toward the centre before moving any piece twice.")
                out.add("Castle to bring the king to safety and connect the rooks.")
            }
            else -> {
                out.add("Improve the worst-placed piece and put rooks on open files.")
                out.add("Check every forcing move (checks, captures, threats) before a quiet one.")
            }
        }
        if (leading) out.add("${side.label} is ahead: trade pieces, keep pawns and avoid unnecessary risk.")
        if (trailing) out.add("${side.label} is behind: keep pieces on the board and look for counterplay against the king.")
        return out
    }

    private fun pawns(cp: Int): String = "${cp / 100}.${(cp % 100) / 10}"

    private fun signed(cp: Int): String = if (cp > 0) "+$cp" else cp.toString()
}
