package com.bedirai.spatialchess

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the game store logic: [ChessGameController], the class [ChessGameStore] is an
 * instance of. Everything runs on one virtual clock. The store's own dispatcher starts
 * coroutines eagerly, as Dispatchers.Main.immediate does in the app; searches are queued on a
 * second dispatcher, so a test can change the game while a search is pending; the coach is a
 * fake that answers after [coachDelayMs] without touching the network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChessGameStoreTest {

    private val operaFen = ChessScenario.OPERA_MATE_IN_2.startFen
    private val replyDelay = ChessGameController.AUTO_REPLY_DELAY_MS
    private val analysisDelay = ChessGameController.ANALYSIS_DELAY_MS
    private val demoInterval = ChessGameController.AUTO_DEMO_INTERVAL_MS

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(scheduler))
    private val queries = ArrayList<CoachQuery>()
    private var coachDelayMs = 4000L
    private var coachSource = ChessCoach.SOURCE_WORKERS_AI

    private val store =
        ChessGameController(scope, StandardTestDispatcher(scheduler)) { query ->
            queries.add(query)
            delay(coachDelayMs)
            CoachAdvice(
                source = coachSource,
                summary = "Advice for ${query.fen}",
                bestMoveRationale = "rationale",
                threats = listOf("threat"),
                tacticalMotif = "motif",
                plan = listOf("plan"),
                bestMove = query.bestMoveSan,
                fen = query.fen,
            )
        }

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** Moves the virtual clock forward and runs everything that is due, searches included. */
    private fun advance(millis: Long) {
        scheduler.advanceTimeBy(millis)
        scheduler.runCurrent()
    }

    /** Runs the searches and continuations that are due now. */
    private fun settle() = scheduler.runCurrent()

    private fun tap(from: String, to: String) {
        store.tapSquare(Squares.parse(from))
        store.tapSquare(Squares.parse(to))
    }

    private fun sans(): List<String> = store.game.sanList()

    private fun fen(): String = store.game.position.toFen()

    // ------------------------------------------------------------ tap to move, automatic reply

    @Test
    fun tappingSelectsAPieceShowsItsTargetsAndClearsElsewhere() {
        val e2 = Squares.parse("e2")
        store.tapSquare(e2)
        assertEquals(e2, store.selectedSquare)
        assertEquals(setOf(Squares.parse("e3"), Squares.parse("e4")), store.legalTargets)
        store.tapSquare(e2)
        assertEquals(-1, store.selectedSquare)
        assertTrue(store.legalTargets.isEmpty())
        // The opponent's pieces, empty squares and squares off the board select nothing.
        for (square in listOf(Squares.parse("e7"), Squares.parse("e5"), -1, 64)) {
            store.tapSquare(square)
            assertEquals(-1, store.selectedSquare)
        }
        // A tap on a square that is not a target moves the selection or clears it.
        store.tapSquare(e2)
        store.tapSquare(Squares.parse("g1"))
        assertEquals(Squares.parse("g1"), store.selectedSquare)
        store.tapSquare(Squares.parse("g3"))
        assertEquals(-1, store.selectedSquare)
        assertEquals(0, store.game.moveCount)
        assertEquals(0, store.revision)

        store.setLevel(AiLevel.CLUB)
        assertEquals(AiLevel.CLUB, store.aiLevel)
        store.cycleTheme()
        assertEquals(BoardTheme.OBSIDIAN_GOLD, store.theme)
        store.selectTheme(BoardTheme.CYBER_NEON)
        assertEquals(BoardTheme.CYBER_NEON, store.theme)
    }

    @Test
    fun aTappedMoveIsAnsweredOnTheGuidedLineAndByTheEngineOffIt() {
        tap("e2", "e4")
        assertEquals(listOf("e4"), sans())
        assertEquals("You", store.lastMoveBy)
        assertEquals(1, store.revision)
        assertEquals(-1, store.selectedSquare)
        assertTrue("the reply is pending", store.engineBusy)
        advance(replyDelay - 1)
        assertEquals(1, store.game.moveCount)
        advance(1)
        assertEquals(listOf("e4", "e5"), sans())
        assertEquals("Guided line", store.lastMoveBy)
        assertFalse(store.engineBusy)
        assertNull("a guided reply needs no search", store.lastSearch)

        // Taps are ignored while the reply is pending.
        tap("g1", "f3")
        store.tapSquare(Squares.parse("b1"))
        assertEquals(-1, store.selectedSquare)
        advance(replyDelay)
        assertEquals(listOf("e4", "e5", "Nf3", "Nc6"), sans())

        // 3.a3 leaves the Italian line, so the engine answers at the selected level.
        tap("a2", "a3")
        val position = store.game.position
        advance(replyDelay)
        assertEquals(6, store.game.moveCount)
        assertEquals("Engine (Master)", store.lastMoveBy)
        val search = store.lastSearch!!
        assertEquals("AI Reply", search.label)
        assertEquals(AiLevel.MASTER.depth, search.result.depth)
        assertEquals(ChessAi.findBestMove(position, AiLevel.MASTER).bestMove, search.result.bestMove)
        assertEquals(position.toSan(search.result.bestMove!!), sans().last())
        assertEquals(search.bestSan, sans().last())
        assertFalse(store.engineBusy)
    }

    @Test
    fun withTheAutomaticReplyOffTheOtherSideIsPlayedByHandOrOnRequest() {
        store.autoReply = false
        tap("e2", "e4")
        assertFalse(store.engineBusy)
        advance(10_000)
        assertEquals(listOf("e4"), sans())
        // The Sicilian by hand: Black's move is tapped like White's.
        tap("c7", "c5")
        assertEquals(listOf("e4", "c5"), sans())
        assertEquals("You", store.lastMoveBy)
        // AI Reply plays one engine move for the side to move, never the guided line.
        store.aiReply()
        assertTrue(store.engineBusy)
        settle()
        assertEquals(3, store.game.moveCount)
        assertEquals("Engine (Master)", store.lastMoveBy)
        assertEquals("AI Reply", store.lastSearch!!.label)
        assertFalse(store.engineBusy)
    }

    @Test
    fun theSelectedClassicOpeningDecidesTheGuidedReplies() {
        assertEquals(ClassicOpening.ITALIAN, store.classicOpening)
        tap("e2", "e4")
        advance(replyDelay)
        assertEquals(listOf("e4", "e5"), sans())

        // Choosing the Sicilian sets the pieces up again and answers 1.e4 with 1...c5.
        val epoch = store.setupEpoch
        store.selectClassicOpening(ClassicOpening.SICILIAN)
        assertEquals(ClassicOpening.SICILIAN, store.classicOpening)
        assertEquals(0, store.game.moveCount)
        assertEquals(epoch + 1, store.setupEpoch)
        for ((from, to) in listOf("e2" to "e4", "g1" to "f3", "d2" to "d4", "f3" to "d4", "b1" to "c3")) {
            tap(from, to)
            advance(replyDelay)
            assertEquals("Guided line", store.lastMoveBy)
        }
        assertEquals(SICILIAN_NAJDORF_MOVES, sans())

        // Best Move follows the selected opening as well.
        store.reset()
        store.playBestMove()
        store.playBestMove()
        assertEquals(listOf("e4", "c5"), sans())
        assertFalse("Classic has no puzzle move", store.hasPuzzleMove())

        // In another scenario the choice is remembered without restarting that game.
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        store.playBestMove()
        store.selectClassicOpening(ClassicOpening.ITALIAN)
        assertEquals(listOf("Qb8+"), sans())
        store.selectScenario(ChessScenario.CLASSIC)
        store.playBestMove()
        store.playBestMove()
        assertEquals(listOf("e4", "e5"), sans())
    }

    // ------------------------------------------------------------ undo

    @Test
    fun undoTakesBackAnAutomaticReplyTogetherWithTheMoveItAnswered() {
        tap("e2", "e4")
        advance(replyDelay)
        tap("g1", "f3")
        advance(replyDelay)
        assertEquals(4, store.game.moveCount)
        store.undo()
        assertEquals(listOf("e4", "e5"), sans())
        assertEquals(PieceColor.WHITE, store.game.position.sideToMove)
        assertEquals("Undo", store.lastMoveBy)
        store.undo()
        assertEquals(0, store.game.moveCount)
        assertEquals("", store.lastMoveBy)
        assertEquals(INITIAL_FEN, fen())

        // Nothing left to undo: the game and the revision stay as they are.
        val revision = store.revision
        store.undo()
        assertEquals(revision, store.revision)

        // Undo while the reply is still pending cancels it and takes back the tapped move only.
        tap("e2", "e4")
        assertTrue(store.engineBusy)
        store.undo()
        assertFalse(store.engineBusy)
        assertEquals(0, store.game.moveCount)
        advance(10_000)
        assertEquals(0, store.game.moveCount)

        // Moves asked for with a button are taken back one at a time.
        store.autoReply = false
        tap("e2", "e4")
        store.aiReply()
        settle()
        store.playBestMove()
        settle()
        assertEquals(3, store.game.moveCount)
        store.undo()
        assertEquals(2, store.game.moveCount)
        store.undo()
        assertEquals(listOf("e4"), sans())
        assertEquals(PieceColor.BLACK, store.game.position.sideToMove)
    }

    // ------------------------------------------------------------ best move, hint, shared search

    @Test
    fun bestMoveSolvesTheOperaPuzzleAndStopsAtMate() {
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        assertEquals(ChessScenario.OPERA_MATE_IN_2, store.scenario)
        assertEquals(operaFen, fen())
        assertTrue(store.hasPuzzleMove())
        repeat(3) {
            store.playBestMove()
            assertEquals("Guided line", store.lastMoveBy)
        }
        assertEquals(listOf("Qb8+", "Nxb8", "Rd8#"), sans())
        assertEquals(GameStatus.CHECKMATE, store.game.status())
        assertFalse(store.hasPuzzleMove())
        assertFalse(store.engineBusy)

        // A finished game is not analysed and the bar shows the mate.
        advance(10_000)
        assertNull(store.analysis)
        assertEquals(ChessAi.MATE_SCORE, store.evalWhiteCp())
        assertEquals("#", store.evalText())

        // Nothing moves any more: no best move, no engine reply, no hint, no tap.
        val revision = store.revision
        store.playBestMove()
        store.aiReply()
        store.requestHint()
        tap("e8", "d8")
        settle()
        assertEquals(revision, store.revision)
        assertEquals(3, store.game.moveCount)
        assertNull(store.hint)
    }

    @Test
    fun onePositionIsSearchedOnceForAnalysisHintAndBestMove() {
        // Opera after 16.Kb1: off the script, so Best Move and Hint need the engine.
        store.autoReply = false
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        tap("c1", "b1")
        assertFalse(store.hasPuzzleMove())
        assertNull("analysis is pending", store.analysis)
        val position = store.game.position
        val staticEval = position.evaluate().totalCp
        assertEquals(staticEval, store.evalWhiteCp())

        advance(analysisDelay)
        val analysis = store.analysis!!
        assertEquals("Analysis", analysis.label)
        assertEquals(ChessGameController.BEST_MOVE_LEVEL.depth, analysis.result.depth)
        assertEquals(PieceColor.BLACK, analysis.result.sideToMove)
        assertEquals(analysis.result.whiteScoreCp, store.evalWhiteCp())
        assertEquals(ChessAi.findBestMove(position, AiLevel.TACTICAL).bestMove, analysis.result.bestMove)

        // The hint and the best move reuse that search instead of repeating it.
        store.requestHint()
        settle()
        assertSame(analysis.result, store.hint)
        assertEquals("Hint", store.lastSearch!!.label)
        assertSame(analysis.result, store.lastSearch!!.result)
        assertEquals(analysis.millis, store.lastSearch!!.millis)

        store.playBestMove()
        settle()
        assertEquals("Best Move", store.lastSearch!!.label)
        assertSame(analysis.result, store.lastSearch!!.result)
        assertEquals("Engine (Tactical)", store.lastMoveBy)
        assertEquals(position.toSan(analysis.result.bestMove!!), sans().last())

        // Best Move pressed before the analysis has started: still one search, shared the other way.
        val next = store.game.position
        store.playBestMove()
        settle()
        val played = store.lastSearch!!
        assertEquals(next.toSan(played.result.bestMove!!), sans().last())
        store.undo()
        assertSame("undo returns the same position object", next, store.game.position)
        advance(analysisDelay)
        assertSame(played.result, store.analysis!!.result)
    }

    @Test
    fun theHintShowsTheGuidedMoveAndIsClearedByAMove() {
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        store.requestHint()
        assertTrue(store.engineBusy)
        assertNull(store.hint)
        settle()
        assertFalse(store.engineBusy)
        val hint = store.hint!!
        assertEquals("Qb8+", store.game.position.toSan(hint.bestMove!!))
        assertTrue(hint.isMate)
        assertEquals(2, hint.mateInMoves)
        assertEquals("Hint", store.lastSearch!!.label)
        assertEquals(listOf("Qb8+", "Nxb8", "Rd8#"), store.lastSearch!!.pvSan)

        // The arc toggles while a hint exists.
        assertTrue(store.showHintArc)
        store.toggleHintArc()
        assertFalse(store.showHintArc)
        assertSame(hint, store.hint)
        store.toggleHintArc()
        assertTrue(store.showHintArc)

        // A move clears the hint; the toggle then computes the hint of the new position.
        store.playBestMove()
        assertNull(store.hint)
        store.toggleHintArc()
        settle()
        assertEquals("Nxb8", store.game.position.toSan(store.hint!!.bestMove!!))
        assertTrue(store.showHintArc)
    }

    @Test
    fun resultsForAPositionThatIsGoneAreDropped() {
        // A hint search is queued, then the scenario changes before it runs.
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        store.requestHint()
        store.selectScenario(ChessScenario.LUCENA)
        assertFalse(store.engineBusy)
        advance(1_000)
        assertNull(store.hint)
        assertNull(store.lastSearch)
        // The analysis that did arrive belongs to the Lucena position.
        val analysis = store.analysis!!
        assertTrue(store.game.position.legalMoves().contains(analysis.result.bestMove))
        assertEquals(PieceColor.WHITE, analysis.result.sideToMove)

        // A pending automatic reply is not played on the board of another scenario.
        store.selectScenario(ChessScenario.CLASSIC)
        tap("e2", "e4")
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        advance(10_000)
        assertEquals(0, store.game.moveCount)
        assertEquals(operaFen, fen())

        // Reset while a Best Move search is queued: the move is not played after the reset.
        store.autoReply = false
        tap("c1", "b1")
        store.playBestMove()
        assertTrue(store.engineBusy)
        store.reset()
        assertFalse(store.engineBusy)
        advance(10_000)
        assertEquals(0, store.game.moveCount)
        assertEquals(operaFen, fen())
        assertEquals("", store.lastMoveBy)
        assertNull(store.lastSearch)
    }

    // ------------------------------------------------------------ Auto-Play Grandmaster Demo

    @Test
    fun autoDemoReplaysTheOperaGameFromTheClassicStartEvery2200Milliseconds() {
        assertEquals(2200L, demoInterval)
        store.toggleAutoDemo()
        assertTrue(store.autoDemo)
        assertEquals(listOf("e4"), sans())
        assertEquals("Auto-Demo (guided line)", store.lastMoveBy)
        advance(demoInterval - 1)
        assertEquals(1, store.game.moveCount)
        advance(1)
        assertEquals(listOf("e4", "e5"), sans())

        advance(demoInterval * 30)
        assertEquals(32, store.game.moveCount)
        assertTrue(store.autoDemo)
        advance(demoInterval)
        assertEquals(OPERA_GAME_MOVES, sans())
        assertEquals(GameStatus.CHECKMATE, store.game.status())
        assertEquals("1-0", store.game.result())
        assertFalse("the demo stops at mate", store.autoDemo)
        assertTrue(store.game.capturedPieces(PieceColor.WHITE).isNotEmpty())
        assertTrue(store.game.capturedPieces(PieceColor.BLACK).isNotEmpty())

        // Started on a finished game, the demo sets the pieces up again and plays from move one.
        val epoch = store.setupEpoch
        store.toggleAutoDemo()
        assertEquals(epoch + 1, store.setupEpoch)
        assertTrue(store.autoDemo)
        assertEquals(listOf("e4"), sans())

        // The toggle stops it.
        store.toggleAutoDemo()
        assertFalse(store.autoDemo)
        advance(10 * demoInterval)
        assertEquals(1, store.game.moveCount)
    }

    @Test
    fun autoDemoPicksItsScriptFromTheGameAndStopsOnAManualMove() {
        // 1.e4 e5 2.Nf3 Nc6 has left the Opera Game (2...d6) but is the Italian guided line.
        store.autoReply = false
        for ((from, to) in listOf("e2" to "e4", "e7" to "e5", "g1" to "f3", "b8" to "c6")) tap(from, to)
        store.toggleAutoDemo()
        assertEquals("Bc4", sans().last())
        assertEquals("Auto-Demo (guided line)", store.lastMoveBy)
        advance(demoInterval)
        assertEquals("Bc5", sans().last())

        // Selecting a piece by hand stops the demo.
        store.tapSquare(Squares.parse("c2"))
        assertFalse(store.autoDemo)
        advance(10 * demoInterval)
        assertEquals(6, store.game.moveCount)

        // Off every line the demo plays engine moves at the best-move level.
        store.reset()
        tap("a2", "a3")
        val position = store.game.position
        store.toggleAutoDemo()
        settle()
        assertEquals(2, store.game.moveCount)
        assertEquals("Auto-Demo (engine)", store.lastMoveBy)
        assertEquals("Auto-Demo", store.lastSearch!!.label)
        assertEquals(ChessAi.findBestMove(position, AiLevel.TACTICAL).bestMove, store.lastSearch!!.result.bestMove)
        assertTrue(store.autoDemo)

        // Best Move, AI Reply, Undo and a scenario change stop it as well.
        store.undo()
        assertFalse(store.autoDemo)
        store.toggleAutoDemo()
        store.selectScenario(ChessScenario.LUCENA)
        assertFalse(store.autoDemo)
        advance(10 * demoInterval)
        assertEquals(0, store.game.moveCount)
    }

    @Test
    fun autoDemoInTheLucenaStudyPromotesThePawnAndContinuesWithTheEngine() {
        store.selectScenario(ChessScenario.LUCENA)
        val line = ChessScenario.LUCENA.scriptedLine
        val pawnId = store.game.pieceIdAt(Squares.parse("b7"))
        assertTrue(pawnId >= 0)
        store.toggleAutoDemo()
        advance(demoInterval * (line.size - 1))
        assertEquals(line, sans())
        assertEquals("b8=Q", store.game.lastRecord!!.san)
        val promoted = store.game.trackedPieces().first { it.id == pawnId }
        assertEquals(Piece.of(PieceType.QUEEN, PieceColor.WHITE), promoted.piece)
        assertEquals(Squares.parse("b8"), promoted.square)
        assertTrue(store.autoDemo)

        // Past the end of the study line the demo goes on with engine moves.
        advance(demoInterval)
        assertEquals(line.size + 1, store.game.moveCount)
        assertEquals("Auto-Demo (engine)", store.lastMoveBy)
        store.toggleAutoDemo()
        assertFalse(store.autoDemo)
    }

    // ------------------------------------------------------------ AI Grandmaster Coach

    @Test
    fun theCoachIsAskedAboutThePositionOnTheBoardAndOnlyOncePerPosition() {
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        store.requestCoach(CoachFocus.THREATS)
        assertTrue(store.coachLoading)
        assertNull(store.coachAdvice)
        assertEquals(CoachFocus.THREATS, store.coachFocus)
        settle()
        assertEquals(1, queries.size)
        val query = queries.single()
        assertEquals(operaFen, query.fen)
        assertEquals(ChessScenario.OPERA_MATE_IN_2, query.scenario)
        assertEquals("Qb8+", query.bestMoveSan)
        assertEquals("", query.lastMoveSan)
        assertEquals(GameStatus.ONGOING, query.status)
        assertEquals("M2", EvalFormat.text(query.searchScoreCp!!))
        assertEquals(store.game.position.evaluate(), query.eval)

        // Another button while the answer is on its way changes the focus and sends nothing:
        // the answer arrives when the first request is due, 4 s after it was made.
        advance(1_000)
        store.requestCoach(CoachFocus.BEST_MOVE)
        assertEquals(CoachFocus.BEST_MOVE, store.coachFocus)
        advance(coachDelayMs - 1_001)
        assertTrue(store.coachLoading)
        assertNull(store.coachAdvice)
        advance(1)
        assertFalse(store.coachLoading)
        assertEquals(1, queries.size)
        val advice = store.coachAdvice!!
        assertEquals(operaFen, advice.fen)
        assertEquals("Qb8+", advice.bestMove)
        assertEquals("", store.coachNote)

        // With the answer on screen the three buttons only reorder it.
        for (focus in CoachFocus.values()) {
            store.requestCoach(focus)
            assertEquals(focus, store.coachFocus)
            assertFalse(store.coachLoading)
            assertSame(advice, store.coachAdvice)
        }
        advance(10_000)
        assertEquals(1, queries.size)

        // The coach shares the position's search with the analysis.
        assertEquals(store.analysis!!.result.whiteScoreCp, query.searchScoreCp)

        // Looks do not change the position, so the answer stays.
        store.cycleTheme()
        store.toggleHintArc()
        settle()
        assertSame(advice, store.coachAdvice)

        // A new position is a new question.
        store.playBestMove()
        store.requestCoach(CoachFocus.THREATS)
        advance(coachDelayMs)
        assertEquals(2, queries.size)
        assertEquals("Qb8+", queries.last().lastMoveSan)
        assertEquals(fen(), store.coachAdvice!!.fen)
    }

    @Test
    fun anAnswerWrittenOnTheDeviceIsAskedAgainFromTheBackend() {
        // The backend was not reached: the device answered.
        coachSource = ChessCoach.SOURCE_OFFLINE
        store.requestCoach()
        advance(coachDelayMs)
        val offline = store.coachAdvice!!
        assertEquals("Offline fallback", offline.sourceLabel)

        // A press tries the backend again; the device's answer stays until the new one is there.
        coachSource = ChessCoach.SOURCE_DETERMINISTIC_GM
        store.requestCoach(CoachFocus.THREATS)
        assertTrue(store.coachLoading)
        assertSame(offline, store.coachAdvice)
        advance(coachDelayMs)
        assertEquals(2, queries.size)
        assertEquals("Deterministic GM", store.coachAdvice!!.sourceLabel)

        // An answer from the Worker, written by the model or not, is not asked for again.
        store.requestCoach(CoachFocus.EXPLAIN)
        assertFalse(store.coachLoading)
        advance(10_000)
        assertEquals(2, queries.size)
    }

    @Test
    fun anAnswerInFlightIsDroppedWhenTheScenarioChangesOrTheGameIsReset() {
        // The timeline of the review: asked at 0 s, scenario switched at 1 s, answer due at 4 s.
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        store.requestCoach()
        advance(1_000)
        assertTrue(store.coachLoading)
        store.selectScenario(ChessScenario.CLASSIC)
        assertFalse(store.coachLoading)
        assertNull(store.coachAdvice)
        assertEquals(ChessGameController.COACH_DROPPED_NOTE, store.coachNote)
        advance(10_000)
        assertNull("the Opera answer must not appear under Classic", store.coachAdvice)
        assertFalse(store.coachLoading)
        assertEquals(1, queries.size)

        // The same with Reset.
        store.requestCoach()
        assertEquals("a new request clears the note", "", store.coachNote)
        advance(1_000)
        store.reset()
        advance(10_000)
        assertNull(store.coachAdvice)
        assertEquals(ChessGameController.COACH_DROPPED_NOTE, store.coachNote)

        // And with the demo restarting a finished game.
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        repeat(3) { store.playBestMove() }
        store.requestCoach()
        advance(1_000)
        store.toggleAutoDemo()
        store.toggleAutoDemo()
        advance(10_000)
        assertNull(store.coachAdvice)

        // Asked again and left alone, the coach answers for the position on the board.
        store.requestCoach()
        advance(coachDelayMs)
        assertEquals(fen(), store.coachAdvice!!.fen)
        assertEquals("", store.coachNote)
    }

    @Test
    fun everyMoveClearsTheCoachAnswerSoItNeverDescribesAnOlderPosition() {
        store.selectScenario(ChessScenario.OPERA_MATE_IN_2)
        store.requestCoach()
        advance(coachDelayMs)
        assertNotNull(store.coachAdvice)

        // A move clears an answer that is on screen, without a note.
        store.playBestMove()
        assertNull(store.coachAdvice)
        assertEquals("", store.coachNote)

        // A move cancels a request in flight and says so.
        store.requestCoach()
        advance(1_000)
        store.playBestMove()
        assertFalse(store.coachLoading)
        assertNull(store.coachAdvice)
        assertEquals(ChessGameController.COACH_DROPPED_NOTE, store.coachNote)
        advance(10_000)
        assertNull(store.coachAdvice)

        // The note goes with the next move; Undo clears an answer as well.
        store.playBestMove()
        assertEquals("", store.coachNote)
        store.requestCoach()
        advance(coachDelayMs)
        val mate = queries.last()
        assertEquals(GameStatus.CHECKMATE, mate.status)
        assertEquals("", mate.bestMoveSan)
        assertEquals("Rd8#", mate.lastMoveSan)
        assertEquals(ChessAi.MATE_SCORE, mate.searchScoreCp)
        assertNotNull(store.coachAdvice)
        store.undo()
        assertNull(store.coachAdvice)

        // A tapped move with its automatic reply: the answer is cleared by the first of them.
        store.selectScenario(ChessScenario.CLASSIC)
        store.requestCoach()
        advance(coachDelayMs)
        assertNotNull(store.coachAdvice)
        tap("e2", "e4")
        assertNull(store.coachAdvice)
        advance(replyDelay)
        assertNull(store.coachAdvice)
    }

    @Test
    fun askingTheCoachPausesTheDemoSoTheAnswerMatchesTheBoard() {
        store.toggleAutoDemo()
        advance(demoInterval * 2)
        assertEquals(3, store.game.moveCount)
        store.requestCoach()
        assertFalse(store.autoDemo)
        advance(10_000)
        assertEquals("no demo move while the coach is asked", 3, store.game.moveCount)
        val advice = store.coachAdvice!!
        assertEquals(fen(), advice.fen)
        assertEquals("Nf3", queries.single().lastMoveSan)

        // Starting the demo again plays a move, which clears the answer.
        store.toggleAutoDemo()
        assertEquals(4, store.game.moveCount)
        assertNull(store.coachAdvice)
    }
}
