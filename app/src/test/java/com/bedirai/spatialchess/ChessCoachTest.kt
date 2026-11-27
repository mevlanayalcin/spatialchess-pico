package com.bedirai.spatialchess

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests for the guided hints, the evaluation text, the themes, the coach and the 3D animation. */
class ChessCoachTest {

    private val operaFen = "4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4 w k - 0 16"
    private val lucenaFen = "1K1k4/1P6/8/8/8/8/r7/2R5 w - - 0 1"

    private fun san(game: ChessGame, move: ChessMove?): String? = move?.let { game.position.toSan(it) }

    private fun advice(
        fen: String,
        scenario: ChessScenario,
        best: String,
        last: String = "",
        searchScoreCp: Int? = null,
    ): CoachAdvice {
        val position = ChessPosition.fromFen(fen)
        return ChessCoach.offlineAdvice(fen, last, position.evaluate(), scenario, best, position.status(), searchScoreCp)
    }

    // ------------------------------------------------------------ guided hints

    @Test
    fun scriptedHintOnTheOperaPositionIsQb8WithMateInTwo() {
        // The same calls the game store makes for a hint: the guided move, searched for its score.
        val game = ChessGame(ChessScenario.OPERA_MATE_IN_2)
        val line = ChessScenario.OPERA_MATE_IN_2.scriptedLine
        val hint = ChessAi.hintFor(game.position, game.nextLineMove(line), AiLevel.TACTICAL.depth)
        assertEquals("Qb8+", san(game, hint.bestMove))
        assertTrue("mate score expected, got ${hint.scoreCp}", hint.isMate)
        assertEquals(2, hint.mateInMoves)
        assertTrue(hint.whiteScoreCp > 0)
        assertEquals("M2", EvalFormat.text(hint.whiteScoreCp))
        assertEquals(listOf("Qb8+", "Nxb8", "Rd8#"), ChessAi.lineToSan(game.position, hint.principalVariation))
        // The scripted hint and the free search agree on the move and on the score here.
        val free = ChessAi.findBestMove(game.position, AiLevel.TACTICAL)
        assertEquals(free.bestMove, hint.bestMove)
        assertEquals(free.scoreCp, hint.scoreCp)

        // Off the script there is no guided move and the hint is the plain engine best move.
        assertTrue(game.playSan("Kb1"))
        assertFalse(game.followsLine(line))
        assertNull(game.nextLineMove(line))
        val offScript = ChessAi.hintFor(game.position, game.nextLineMove(line), AiLevel.MASTER.depth)
        assertEquals(ChessAi.findBestMove(game.position, AiLevel.MASTER).bestMove, offScript.bestMove)
        assertEquals(PieceColor.BLACK, offScript.sideToMove)
    }

    @Test
    fun searchMoveScoresAGivenMoveFromTheMoversSide() {
        // Scoring the engine's own best move reproduces the engine's score.
        val italian = ChessPosition.fromFen("r1bqk1nr/pppp1ppp/2n5/2b1p3/2B1P3/5N2/PPPP1PPP/RNBQK2R w KQkq - 4 4")
        val best = ChessAi.findBestMove(italian, 3)
        val rescored = ChessAi.searchMove(italian, best.bestMove!!, 3)
        assertEquals(best.bestMove, rescored.bestMove)
        assertEquals(best.scoreCp, rescored.scoreCp)
        assertEquals(PieceColor.WHITE, rescored.sideToMove)

        // A mate in one scores as mate in one, from Black's side.
        val beforeFoolsMate = ChessPosition.fromFen("rnbqkbnr/pppp1ppp/8/4p3/6P1/5P2/PPPPP2P/RNBQKBNR b KQkq g3 0 2")
        val mate = ChessAi.searchMove(beforeFoolsMate, beforeFoolsMate.parseSan("Qh4#")!!, 2)
        assertTrue(mate.isMate)
        assertEquals(1, mate.mateInMoves)
        assertTrue(mate.scoreCp > 0)
        assertTrue(mate.whiteScoreCp < 0)
        assertEquals("-M1", EvalFormat.text(mate.whiteScoreCp))

        // Hanging the queen is scored as a loss for the mover.
        val blunder = ChessAi.searchMove(italian, italian.parseSan("Bxf7+")!!, 3)
        assertTrue("Bxf7+ loses a piece, score ${blunder.scoreCp}", blunder.scoreCp < best.scoreCp)
        assertEquals(italian.parseSan("Bxf7+"), ChessAi.hintFor(italian, italian.parseSan("Bxf7+"), 2).bestMove)
        assertEquals(ChessAi.findBestMove(italian, 2).bestMove, ChessAi.hintFor(italian, null, 2).bestMove)
    }

    // ------------------------------------------------------------ evaluation text

    @Test
    fun evalFormatShowsPawnsMatesAndTheBarShare() {
        assertEquals("0.00", EvalFormat.text(0))
        assertEquals("+1.35", EvalFormat.text(135))
        assertEquals("-0.40", EvalFormat.text(-40))
        assertEquals("+0.05", EvalFormat.text(5))
        assertEquals("+12.00", EvalFormat.text(1200))
        assertEquals("M2", EvalFormat.text(ChessAi.MATE_SCORE - 3))
        assertEquals("M1", EvalFormat.text(ChessAi.MATE_SCORE - 1))
        assertEquals("-M3", EvalFormat.text(-(ChessAi.MATE_SCORE - 5)))
        assertEquals("#", EvalFormat.text(ChessAi.MATE_SCORE))
        assertEquals("-#", EvalFormat.text(-ChessAi.MATE_SCORE))

        assertEquals(0.5f, EvalFormat.whiteShare(0), 1e-6f)
        assertEquals(1f, EvalFormat.whiteShare(1000), 1e-6f)
        assertEquals(1f, EvalFormat.whiteShare(ChessAi.MATE_SCORE), 1e-6f)
        assertEquals(0f, EvalFormat.whiteShare(-5000), 1e-6f)
        assertEquals(0.75f, EvalFormat.whiteShare(500), 1e-6f)
        assertTrue(EvalFormat.whiteShare(135) > 0.5f && EvalFormat.whiteShare(-135) < 0.5f)

        assertEquals("Equal position", EvalFormat.verdict(10))
        assertEquals("Slight advantage for White", EvalFormat.verdict(60))
        assertEquals("Clear advantage for Black", EvalFormat.verdict(-180))
        assertEquals("Decisive advantage for White", EvalFormat.verdict(900))
        assertEquals("Forced mate in 2 for White", EvalFormat.verdict(ChessAi.MATE_SCORE - 3))
        assertEquals("Forced mate in 1 for Black", EvalFormat.verdict(-(ChessAi.MATE_SCORE - 1)))
    }

    // ------------------------------------------------------------ themes

    @Test
    fun boardThemeHasExactlyThreeNamedThemesWithContrastAndCycles() {
        val themes = BoardTheme.values()
        assertEquals(3, themes.size)
        assertEquals(listOf("Walnut & Ivory", "Obsidian & Gold", "Cyber Neon"), themes.map { it.displayName })
        assertEquals(listOf("walnut", "obsidian", "neon"), themes.map { it.id })
        for (theme in themes) {
            assertTrue("${theme.displayName}: tiles must differ", theme.lightTile != theme.darkTile)
            assertTrue("${theme.displayName}: pieces must differ", theme.whitePiece != theme.blackPiece)
            // Light tiles are brighter than dark tiles, white pieces brighter than black pieces.
            assertTrue(luma(theme.lightTile) > luma(theme.darkTile) + 0.2f)
            assertTrue(luma(theme.whitePiece) > luma(theme.blackPiece) + 0.2f)
            for (argb in listOf(theme.lightTile, theme.darkTile, theme.frame, theme.accent, theme.whitePiece, theme.blackPiece)) {
                assertEquals("colours are opaque", 0xFF, (argb ushr 24) and 0xFF)
            }
            for (value in listOf(theme.tileMetallic, theme.tileRoughness, theme.pieceMetallic, theme.pieceRoughness, theme.glow)) {
                assertTrue(value in 0f..1f)
            }
            assertEquals(theme, BoardTheme.fromId(theme.id))
        }
        assertEquals(BoardTheme.OBSIDIAN_GOLD, BoardTheme.WALNUT_IVORY.next())
        assertEquals(BoardTheme.CYBER_NEON, BoardTheme.OBSIDIAN_GOLD.next())
        assertEquals(BoardTheme.WALNUT_IVORY, BoardTheme.CYBER_NEON.next())
        val seen = HashSet<BoardTheme>()
        var theme = BoardTheme.WALNUT_IVORY
        repeat(3) {
            seen.add(theme)
            theme = theme.next()
        }
        assertEquals(3, seen.size)
        assertEquals(1f, BoardTheme.red(0xFFFF0000.toInt()), 1e-6f)
        assertEquals(0f, BoardTheme.green(0xFFFF0000.toInt()), 1e-6f)
        assertEquals(128f / 255f, BoardTheme.blue(0xFF000080.toInt()), 1e-6f)
        assertNull(BoardTheme.fromId("marble"))
    }

    private fun luma(argb: Int): Float =
        0.2126f * BoardTheme.red(argb) + 0.7152f * BoardTheme.green(argb) + 0.0722f * BoardTheme.blue(argb)

    // ------------------------------------------------------------ offline coach

    @Test
    fun offlineAdviceForTheOperaScenarioExplainsTheDeflectionMate() {
        val start = advice(operaFen, ChessScenario.OPERA_MATE_IN_2, "Qb8+", "Nxd7", ChessAi.MATE_SCORE - 3)
        assertEquals(ChessCoach.SOURCE_OFFLINE, start.source)
        assertEquals("offline-deterministic", start.source)
        assertEquals("Offline fallback", start.sourceLabel)
        assertEquals("Qb8+", start.bestMove)
        assertTrue(start.bestMoveRationale.contains("Qb8+"))
        assertTrue(start.bestMoveRationale.contains("mate", ignoreCase = true))
        assertTrue(start.tacticalMotif.contains("Deflection"))
        assertTrue(start.tacticalMotif.contains("mate"))
        assertTrue(start.summary.contains("White to move"))
        assertTrue(start.summary.contains("Forced mate in 2 for White"))
        assertTrue(start.summary.contains("Nxd7"))
        assertTrue(start.evalVerdict.contains("M2"))
        assertTrue(start.threats.any { it.contains("Rd8#") })
        assertEquals(3, start.plan.size)
        assertTrue(start.plan[0].contains("Qb8+") && start.plan[1].contains("Rd8#"))
        assertNull(start.model)
        assertEquals(operaFen, start.fen)

        // The other two moves of the line get their own explanation.
        val game = ChessGame(ChessScenario.OPERA_MATE_IN_2)
        assertTrue(game.playSan("Qb8+"))
        val reply = advice(game.position.toFen(), ChessScenario.OPERA_MATE_IN_2, "Nxb8", "Qb8+")
        assertTrue(reply.summary.contains("Black to move, in check"))
        assertTrue(reply.bestMoveRationale.contains("only legal reply"))
        assertTrue(reply.threats.first().contains("in check"))
        assertTrue(game.playSan("Nxb8"))
        val finish = advice(game.position.toFen(), ChessScenario.OPERA_MATE_IN_2, "Rd8#", "Nxb8")
        assertTrue(finish.bestMoveRationale.contains("checkmate"))
    }

    @Test
    fun offlineAdviceForLucenaTeachesTheBridge() {
        val start = advice(lucenaFen, ChessScenario.LUCENA, "Rd1+")
        assertTrue(start.tacticalMotif.contains("bridge"))
        assertTrue(start.summary.contains("bridge"))
        assertTrue(start.bestMoveRationale.contains("Rd1+"))
        assertTrue(start.plan.any { it.contains("fourth rank") })
        assertTrue(start.plan.any { it.contains("bridge") })
        assertTrue(start.threats.isNotEmpty())
        assertTrue("Lucena favours White: ${start.evalVerdict}", start.evalVerdict.contains("White"))

        val lift = advice("1K6/1P2k3/8/8/8/8/r7/3R4 w - - 2 2", ChessScenario.LUCENA, "Rd4")
        assertTrue(lift.bestMoveRationale.contains("fourth"))
        assertTrue(lift.bestMoveRationale.contains("bridge"))
    }

    @Test
    fun offlineAdviceForGenericPositionsHasThreatsPlanAndTheSignOfTheEvaluation() {
        // Scandinavian: the e4 pawn is attacked and undefended.
        val scandinavian = advice("rnbqkbnr/ppp1pppp/8/3p4/4P3/8/PPPP1PPP/RNBQKBNR w KQkq d6 0 2", ChessScenario.CLASSIC, "exd5")
        assertTrue(scandinavian.threats.isNotEmpty())
        assertTrue(scandinavian.threats.any { it.contains("dxe4") && it.contains("undefended") })
        assertTrue(scandinavian.threats.any { it.contains("exd5") })
        assertTrue(scandinavian.plan.isNotEmpty())
        assertEquals("Play exd5 now.", scandinavian.plan.first())
        assertTrue(scandinavian.plan.any { it.contains("Castle") })
        assertTrue(scandinavian.bestMoveRationale.contains("pawn from e4 to d5"))
        assertTrue(scandinavian.bestMoveRationale.contains("capturing the pawn"))
        assertEquals("Exchange or capture", scandinavian.tacticalMotif)

        // White is a queen up, then the mirrored position with Black a queen up.
        val whiteUp = advice("rnb1kbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 3", ChessScenario.CLASSIC, "Nf3")
        val blackUp = advice("rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNB1KBNR b KQkq - 0 3", ChessScenario.CLASSIC, "Nf6")
        assertTrue(whiteUp.evalVerdict.startsWith("Decisive advantage for White"))
        assertTrue(blackUp.evalVerdict.startsWith("Decisive advantage for Black"))
        assertTrue(whiteUp.evalVerdict.contains("+"))
        assertTrue(blackUp.evalVerdict.contains("-"))
        assertTrue(whiteUp.summary.contains("White to move") && blackUp.summary.contains("Black to move"))
        assertTrue(whiteUp.threats.any { it.contains("White is ahead") })
        assertTrue(blackUp.threats.any { it.contains("Black is ahead") })
        assertTrue(whiteUp.plan.any { it.contains("White is ahead") })
        assertTrue(blackUp.plan.any { it.contains("Black is ahead") })
        assertTrue(whiteUp.bestMoveRationale.contains("knight from g1 to f3"))
        assertTrue(whiteUp.tacticalMotif.contains("Opening"))

        // Every field is filled for every scenario start, with or without a best move.
        for (scenario in ChessScenario.values()) {
            for (best in listOf("", scenario.scriptedLine.first())) {
                val a = advice(scenario.startFen, scenario, best)
                assertTrue(a.summary.isNotBlank())
                assertTrue(a.bestMoveRationale.isNotBlank())
                assertTrue(a.tacticalMotif.isNotBlank())
                assertTrue(a.threats.isNotEmpty() && a.threats.all { it.isNotBlank() })
                assertTrue(a.plan.isNotEmpty() && a.plan.all { it.isNotBlank() })
                assertEquals(best, a.bestMove)
            }
        }

        // An unreadable FEN still produces advice instead of throwing.
        val broken =
            ChessCoach.offlineAdvice("not a fen", "", EvalBreakdown(0, 0, 0, 0, 0), ChessScenario.CLASSIC, "e4", GameStatus.ONGOING)
        assertTrue(broken.summary.contains("White to move"))
        assertTrue(broken.threats.isNotEmpty() && broken.plan.isNotEmpty())
    }

    @Test
    fun offlineAdviceForFinishedGamesReportsTheResult() {
        val game = ChessGame(ChessScenario.OPERA_MATE_IN_2)
        assertEquals(3, game.playLine(listOf("Qb8+", "Nxb8", "Rd8#")))
        val mate =
            ChessCoach.offlineAdvice(
                game.position.toFen(), "Rd8#", game.position.evaluate(), ChessScenario.OPERA_MATE_IN_2, "", game.status()
            )
        assertTrue(mate.summary.startsWith("Checkmate. White wins with Rd8#"))
        assertEquals("", mate.bestMove)
        assertTrue(mate.evalVerdict.contains("White wins"))
        assertTrue(mate.tacticalMotif.contains("back-rank mate"))
        assertTrue(mate.threats.isNotEmpty() && mate.plan.isNotEmpty())

        val stalemateFen = "7k/5Q2/6K1/8/8/8/8/8 b - - 0 1"
        val stalemate = advice(stalemateFen, ChessScenario.CLASSIC, "")
        assertTrue(stalemate.summary.startsWith("Stalemate"))
        assertTrue(stalemate.evalVerdict.contains("draw"))
    }

    @Test
    fun offlineAdviceStopsRecitingMorphysLineOnceThePositionHasLeftIt() {
        // 16.Kb1 instead of the queen sacrifice: the mating line is gone.
        val game = ChessGame(ChessScenario.OPERA_MATE_IN_2)
        assertTrue(game.playSan("Kb1"))
        val position = game.position
        val best = position.toSan(ChessAi.findBestMove(position, 2).bestMove!!)
        val left = advice(position.toFen(), ChessScenario.OPERA_MATE_IN_2, best, "Kb1")
        assertTrue(left.summary.contains("Black to move"))
        assertTrue(left.summary.contains("has left Morphy's line"))
        assertFalse(left.summary.contains("ends the game"))
        assertTrue("the first plan item says the study was left", left.plan.first().contains("has left Morphy's line"))
        assertTrue(left.plan.none { it.startsWith("16.Qb8+ forces") || it.startsWith("17.Rd8#") })
        assertTrue(left.plan.size >= 3)
        assertFalse(left.tacticalMotif.contains("Deflection"))
        assertTrue(left.threats.none { it.contains("Rd8#") })
        assertTrue(left.bestMoveRationale.startsWith(best))
        assertEquals(best, left.bestMove)

        // A queen move that is spelled like the sacrifice gets no sacrifice text off the line.
        val other = ChessPosition.fromFen("4k3/8/8/8/8/1Q6/8/4K3 w - - 0 1")
        val plain = ChessCoach.offlineAdvice(
            other.toFen(), "", other.evaluate(), ChessScenario.OPERA_MATE_IN_2, "Qb8+", other.status()
        )
        assertFalse(plain.bestMoveRationale.contains("sacrifice"))
        assertTrue(plain.bestMoveRationale.contains("queen from b3 to b8"))

        // A mate that is not Morphy's final position is reported as a plain checkmate.
        val foolsMate = ChessGame()
        assertEquals(4, foolsMate.playLine(listOf("f3", "e5", "g4", "Qh4#")))
        val mate = ChessCoach.offlineAdvice(
            foolsMate.position.toFen(), "Qh4#", foolsMate.position.evaluate(),
            ChessScenario.OPERA_MATE_IN_2, "", foolsMate.status()
        )
        assertEquals("Checkmate", mate.tacticalMotif)
        assertFalse(mate.summary.contains("Morphy"))

        // Every position of the combination itself still gets the scripted coaching.
        val onLine = ChessGame(ChessScenario.OPERA_MATE_IN_2)
        for (san in listOf("Qb8+", "Nxb8", "Rd8#")) {
            val a = advice(onLine.position.toFen(), ChessScenario.OPERA_MATE_IN_2, san)
            assertTrue("$san: ${a.tacticalMotif}", a.tacticalMotif.contains("Deflection"))
            assertFalse(a.summary.contains("has left"))
            assertTrue(onLine.playSan(san))
        }
    }

    @Test
    fun offlineAdviceForLucenaFollowsTheStructureNotTheScenarioId() {
        // Pawn still on the sixth rank: not the Lucena position, so no bridge is recited.
        val early = advice("1K6/4k3/1P6/8/8/8/r7/3R4 w - - 0 1", ChessScenario.LUCENA, "Rd4")
        assertTrue(early.summary.contains("has left the Lucena study"))
        assertTrue(early.plan.first().contains("has left the Lucena study"))
        assertFalse(early.tacticalMotif.contains("bridge"))
        assertFalse(early.bestMoveRationale.contains("bridge"))
        assertTrue(early.bestMoveRationale.contains("rook from d1 to d4"))
        assertTrue(early.threats.none { it.contains("endless checks") })
        assertEquals("Endgame technique: king activity and passed pawns", early.tacticalMotif)

        // After the rook trade of the study line the bridge is complete, not abandoned.
        val game = ChessGame(ChessScenario.LUCENA)
        val line = ChessScenario.LUCENA.scriptedLine
        assertEquals(15, game.playLine(line.take(15)))
        assertEquals("Kxb4", game.lastRecord!!.san)
        val traded = advice(game.position.toFen(), ChessScenario.LUCENA, "Kd7", "Kxb4")
        assertTrue(traded.summary.contains("The bridge has done its job"))
        assertEquals("Lucena position: the bridge is complete", traded.tacticalMotif)
        assertTrue(game.playSan("Kd7"))
        val promote = advice(game.position.toFen(), ChessScenario.LUCENA, "b8=Q", "Kd7")
        assertEquals("Pawn promotion", promote.tacticalMotif)
        assertTrue(promote.plan.first().contains("The bridge has done its job"))

        // Every rook-and-pawn position of the study line keeps the bridge coaching.
        val study = ChessGame(ChessScenario.LUCENA)
        for (san in line.take(13)) {
            val a = advice(study.position.toFen(), ChessScenario.LUCENA, san)
            assertTrue("$san: ${a.tacticalMotif}", a.tacticalMotif.contains("bridge"))
            assertFalse(a.summary.contains("has left"))
            assertTrue(study.playSan(san))
        }
    }

    @Test
    fun offlineAdviceDoesNotCallALostRookACompletedBridge() {
        val done = "The bridge has done its job"
        val left = "has left the Lucena study"

        // 1.Rc2 loses the rook: the engine at the default level takes it.
        val game = ChessGame(ChessScenario.LUCENA)
        assertTrue(game.playSan("Rc2"))
        val reply = ChessAi.hintFor(game.position, null, AiLevel.MASTER.depth)
        assertEquals("Rxc2", san(game, reply.bestMove))
        assertTrue(game.playSan("Rxc2"))
        assertEquals("1K1k4/1P6/8/8/8/8/2r5/8 w - - 0 2", game.position.toFen())

        // King and pawn against king and rook: the study was left, nothing was completed.
        val lost = advice(game.position.toFen(), ChessScenario.LUCENA, "Ka7", "Rxc2", searchScoreCp = -263)
        assertTrue(lost.summary, lost.summary.contains(left))
        assertTrue(lost.plan.first().contains(left))
        assertFalse(lost.tacticalMotif, lost.tacticalMotif.contains("bridge"))
        for (text in listOf(lost.summary, lost.bestMoveRationale) + lost.plan + lost.threats) {
            assertFalse(text, text.contains(done))
        }
        assertTrue(lost.summary, lost.summary.contains("advantage for Black"))

        // A queen against a rook, or White a rook up: no rook trade happened, so none is claimed.
        val queenAndRook = advice("1Q6/3k4/8/8/1K6/8/8/2r5 b - - 0 9", ChessScenario.LUCENA, "Rb1+", "b8=Q")
        assertTrue(queenAndRook.summary.contains(left))
        assertFalse(queenAndRook.summary.contains(done))
        assertFalse(queenAndRook.tacticalMotif.contains("complete"))
        val rookUp = advice("1K1k4/1P6/8/8/8/8/8/2R5 w - - 0 2", ChessScenario.LUCENA, "Rd1+")
        assertTrue(rookUp.summary.contains(left))
        assertFalse(rookUp.tacticalMotif.contains("complete"))

        // The queen the pawn became against a bare king is the completed study.
        val promoted = advice("1Q6/3k4/8/8/1K6/8/8/8 b - - 0 9", ChessScenario.LUCENA, "Ke6", "b8=Q")
        assertTrue(promoted.summary.contains(done))
        assertEquals("Lucena position: the bridge is complete", promoted.tacticalMotif)
    }

    // ------------------------------------------------------------ coach request over HTTP

    /**
     * A one-connection HTTP server on the loopback interface. [answer] runs once the JSON body
     * of the request has arrived; the request text is in [request] afterwards.
     */
    private class CoachServer(answer: (Socket) -> Unit) : AutoCloseable {
        private val socket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val url = "http://${socket.inetAddress.hostAddress}:${socket.localPort}/api/chess-coach"
        val request = StringBuilder()
        val requestSeen = CountDownLatch(1)
        val done = CountDownLatch(1)

        init {
            thread(isDaemon = true) {
                try {
                    socket.accept().use { client ->
                        val input = client.getInputStream()
                        val buffer = ByteArray(4096)
                        while (!request.endsWith("}")) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            request.append(String(buffer, 0, read, Charsets.UTF_8))
                        }
                        requestSeen.countDown()
                        answer(client)
                    }
                } catch (_: IOException) {
                } finally {
                    requestSeen.countDown()
                    done.countDown()
                }
            }
        }

        override fun close() = socket.close()
    }

    private fun respond(client: Socket, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.UTF_8))
            write(bytes)
            flush()
        }
    }

    private suspend fun askCoachAt(url: String): CoachAdvice {
        val position = ChessPosition.fromFen(operaFen)
        return ChessCoach.fetchAdviceFrom(
            url, operaFen, "Nxd7", position.evaluate(), ChessScenario.OPERA_MATE_IN_2, "Qb8+", position.status(), 900,
        )
    }

    private fun fetchFrom(url: String): CoachAdvice = runBlocking { askCoachAt(url) }

    @Test
    fun theCoachRequestIsPostedAsJsonAndAFailingBackendFallsBackToTheDevice() {
        val workerJson = """{"source":"deterministic-gm","model":null,"summary":"White mates in two.","bestMove":"Qb8+"}"""
        CoachServer { respond(it, "200 OK", workerJson) }.use { server ->
            val advice = fetchFrom(server.url)
            assertEquals("Deterministic GM", advice.sourceLabel)
            assertEquals("White mates in two.", advice.summary)
            assertEquals(operaFen, advice.fen)
            assertTrue(server.done.await(5, TimeUnit.SECONDS))
            val request = server.request.toString()
            assertTrue(request, request.startsWith("POST /api/chess-coach HTTP/1.1"))
            assertTrue(request, request.contains("Content-Type: application/json; charset=utf-8"))
            val body = org.json.JSONObject(request.substring(request.indexOf("\r\n\r\n") + 4))
            assertEquals(setOf("fen", "lastMove", "evalCp", "scenario", "bestMove"), body.keySet())
            assertEquals(operaFen, body.getString("fen"))
            assertEquals("Nxd7", body.getString("lastMove"))
            assertEquals(900, body.getInt("evalCp"))
            assertEquals("opera_mate_in_2", body.getString("scenario"))
            assertEquals("Qb8+", body.getString("bestMove"))
        }

        // An HTTP error, an answer without a summary and a refused connection: the device answers.
        CoachServer { respond(it, "503 Service Unavailable", """{"summary":"down"}""") }.use { server ->
            assertEquals("Offline fallback", fetchFrom(server.url).sourceLabel)
        }
        CoachServer { respond(it, "200 OK", """{"ok":true}""") }.use { server ->
            assertEquals("Offline fallback", fetchFrom(server.url).sourceLabel)
        }
        val closedUrl = CoachServer { }.use { it.url }
        val offline = fetchFrom(closedUrl)
        assertEquals("Offline fallback", offline.sourceLabel)
        assertEquals("Qb8+", offline.bestMove)
    }

    @Test
    fun aCancelledCoachRequestClosesItsConnectionInsteadOfWaitingForTheAnswer() {
        val connectionClosed = CountDownLatch(1)
        // This server never answers; its read ends when the client closes the connection.
        val silent =
            CoachServer { client ->
                val buffer = ByteArray(1024)
                try {
                    while (client.getInputStream().read(buffer) >= 0) Unit
                } catch (_: IOException) {
                }
                connectionClosed.countDown()
            }
        silent.use { server ->
            val started = System.nanoTime()
            runBlocking {
                val job = launch(Dispatchers.Default) { askCoachAt(server.url) }
                assertTrue("the request reached the server", server.requestSeen.await(10, TimeUnit.SECONDS))
                assertTrue(server.request.contains("\"bestMove\":\"Qb8+\""))
                job.cancelAndJoin()
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("the server saw the connection close", connectionClosed.await(5, TimeUnit.SECONDS))
            // Without the fix the call would sit in the socket read until the 15 s read timeout.
            assertTrue("cancelled after $elapsedMs ms", elapsedMs < 8_000L)
        }
    }

    @Test
    fun workerAnswerIsMappedFieldByFieldAndRejectedWithoutASummary() {
        val raw =
            """
            {"ok":true,"source":"workers-ai","model":"@cf/meta/llama-3.3-70b-instruct-fp8-fast",
             "scenario":"opera_mate_in_2","fen":"$operaFen","sideToMove":"white","phase":"middlegame",
             "evalCp":900,"evalVerdict":" Forced mate in 2 for White ","bestMove":"Qb8+",
             "bestMoveRationale":"Qb8+ forces mate.","threats":["Rd8# follows.","", null, "  Back rank.  "],
             "tacticalMotif":"Deflection","plan":["16.Qb8+","17.Rd8#"],"summary":"  White mates in two.  ",
             "materialBalance":{"balanceCp":-120},"warnings":["note"]}
            """.trimIndent()
        val advice = ChessCoach.parseWorkerAdvice(raw, "request fen")!!
        assertEquals("workers-ai", advice.source)
        assertEquals("Workers AI", advice.sourceLabel)
        assertEquals("@cf/meta/llama-3.3-70b-instruct-fp8-fast", advice.model)
        assertEquals("White mates in two.", advice.summary)
        assertEquals("Qb8+ forces mate.", advice.bestMoveRationale)
        assertEquals(listOf("Rd8# follows.", "Back rank."), advice.threats)
        assertEquals("Deflection", advice.tacticalMotif)
        assertEquals(listOf("16.Qb8+", "17.Rd8#"), advice.plan)
        assertEquals("Qb8+", advice.bestMove)
        assertEquals("Forced mate in 2 for White", advice.evalVerdict)
        assertEquals(operaFen, advice.fen)
        assertEquals(listOf("note"), advice.warnings)

        // The deterministic Worker answer: JSON null model, missing optional fields, request FEN kept.
        val minimal = ChessCoach.parseWorkerAdvice("""{"model":null,"summary":"Level game."}""", "request fen")!!
        assertEquals(ChessCoach.SOURCE_DETERMINISTIC_GM, minimal.source)
        assertNull(minimal.model)
        assertEquals("request fen", minimal.fen)
        assertEquals("", minimal.bestMove)
        assertTrue(minimal.threats.isEmpty() && minimal.plan.isEmpty() && minimal.warnings.isEmpty())

        // No usable summary means no advice, so fetchAdvice falls back to the offline coach.
        assertNull(ChessCoach.parseWorkerAdvice("""{"source":"workers-ai","summary":"   "}""", "f"))
        assertNull(ChessCoach.parseWorkerAdvice("{}", "f"))
        try {
            ChessCoach.parseWorkerAdvice("<html>502</html>", "f")
            org.junit.Assert.fail("text that is not JSON must throw")
        } catch (_: Exception) {
        }
    }

    @Test
    fun coachContractConstantsMatchTheWorker() {
        assertEquals("https://spatialchess-ai.bedir-ai.workers.dev/api/chess-coach", ChessCoach.ENDPOINT)
        assertEquals("workers-ai", ChessCoach.SOURCE_WORKERS_AI)
        assertEquals("deterministic-gm", ChessCoach.SOURCE_DETERMINISTIC_GM)
        val base = CoachAdvice("workers-ai", "s", "r", listOf("t"), "m", listOf("p"))
        assertEquals("Workers AI", base.sourceLabel)
        assertEquals("Deterministic GM", base.copy(source = "deterministic-gm").sourceLabel)
        assertEquals("Offline fallback", base.copy(source = "offline-deterministic").sourceLabel)
        assertEquals(listOf("classic", "opera_mate_in_2", "lucena"), ChessScenario.values().map { it.id })
    }

    // ------------------------------------------------------------ 3D piece animation

    @Test
    fun pieceAnimatorHopsBetweenSquaresAndSnapsOnANewSetup() {
        val animator = PieceAnimator()
        assertEquals(350L, animator.durationMs)
        val e2 = ChessBoardLayout3D.squareCenter(Squares.parse("e2"))
        val e4 = ChessBoardLayout3D.squareCenter(Squares.parse("e4"))
        assertNull(animator.pose(7, 0L))

        // First sighting places the piece at once.
        animator.retarget(7, e2, 1f, nowMs = 1000L)
        assertEquals(PiecePose(e2, 1f, false), animator.pose(7, 1000L))
        assertFalse(animator.isAnimating(1000L))

        // A move starts a hop: start at e2, lifted in the middle, exactly on e4 after 350 ms.
        animator.retarget(7, e4, 1f, nowMs = 2000L)
        assertTrue(animator.isAnimating(2000L))
        val start = animator.pose(7, 2000L)!!
        assertTrue(start.moving)
        assertEquals(0f, ChessBoardLayout3D.distance(start.position, e2), 1e-6f)
        val middle = animator.pose(7, 2175L)!!
        assertTrue(middle.moving)
        assertEquals((e2.z + e4.z) / 2f, middle.position.z, 1e-5f)
        assertEquals(e2.y + ChessBoardLayout3D.PIECE_HOP_LIFT, middle.position.y, 1e-5f)
        assertEquals(PiecePose(e4, 1f, false), animator.pose(7, 2350L))
        assertFalse(animator.isAnimating(2350L))

        // Retargeting to the same place does not restart the motion.
        animator.retarget(7, e4, 1f, nowMs = 3000L)
        assertFalse(animator.isAnimating(3000L))

        // A capture sends the piece to its tray slot at reduced scale.
        val captured = TrackedPiece(7, Piece.of(PieceType.PAWN, PieceColor.WHITE), -1, 2)
        val (slot, scale) = PieceAnimator.restingPlace(captured)
        assertEquals(ChessBoardLayout3D.traySlot(PieceColor.WHITE, 2), slot)
        assertEquals(PieceAnimator.CAPTURED_SCALE, scale, 1e-6f)
        animator.retarget(7, slot, scale, nowMs = 4000L)
        val shrinking = animator.pose(7, 4175L)!!
        assertTrue(shrinking.scale < 1f && shrinking.scale > PieceAnimator.CAPTURED_SCALE)
        assertEquals(PiecePose(slot, PieceAnimator.CAPTURED_SCALE, false), animator.pose(7, 4400L))
        val onBoard = TrackedPiece(3, Piece.of(PieceType.KING, PieceColor.BLACK), Squares.parse("e8"), -1)
        assertEquals(ChessBoardLayout3D.squareCenter(Squares.parse("e8")) to 1f, PieceAnimator.restingPlace(onBoard))

        // Interrupting a hop continues from where the piece is, and a snap jumps.
        animator.retarget(7, e2, 1f, nowMs = 5000L)
        val midway = animator.pose(7, 5100L)!!.position
        animator.retarget(7, e4, 1f, nowMs = 5100L)
        assertEquals(0f, ChessBoardLayout3D.distance(midway, animator.pose(7, 5100L)!!.position), 1e-6f)
        animator.retarget(7, e2, 1f, nowMs = 5150L, snap = true)
        assertEquals(PiecePose(e2, 1f, false), animator.pose(7, 5150L))

        animator.retarget(8, e4, 1f, nowMs = 6000L)
        animator.retainOnly(setOf(8))
        assertNull(animator.pose(7, 6000L))
        assertNotNull(animator.pose(8, 6000L))
        animator.clear()
        assertNull(animator.pose(8, 6000L))
    }

    @Test
    fun everyTrackedPieceOfEveryScenarioHasARestingPlaceInsideTheStage() {
        for (scenario in ChessScenario.values()) {
            val game = ChessGame(scenario)
            while (true) {
                val move = game.nextLineMove(scenario.scriptedLine) ?: break
                assertTrue(game.play(move))
            }
            val seen = HashSet<Point3>()
            for (piece in game.trackedPieces()) {
                val (place, scale) = PieceAnimator.restingPlace(piece)
                assertTrue("two pieces share a place in ${scenario.id}", seen.add(place))
                assertTrue(abs(place.x) <= ChessBoardLayout3D.MAX_EXTENT && abs(place.z) <= ChessBoardLayout3D.MAX_EXTENT)
                if (piece.isCaptured) {
                    assertEquals(PieceAnimator.CAPTURED_SCALE, scale, 1e-6f)
                    assertTrue("tray is beside the board", abs(place.x) > ChessBoardLayout3D.OUTER_HALF)
                } else {
                    assertEquals(1f, scale, 1e-6f)
                    assertEquals(ChessBoardLayout3D.BOARD_TOP_Y, place.y, 1e-6f)
                }
            }
        }
    }
}
