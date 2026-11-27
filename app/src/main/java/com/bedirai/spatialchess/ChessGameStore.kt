package com.bedirai.spatialchess

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One finished engine search with the context the UI shows next to it. */
data class SearchInfo(
    val label: String,
    val result: SearchResult,
    val pvSan: List<String>,
    val millis: Long,
) {
    val bestSan: String
        get() = pvSan.firstOrNull() ?: ""
}

/** Which part of the coach answer the user asked for; it is shown first in the coach panel. */
enum class CoachFocus(val title: String) {
    EXPLAIN("Position"),
    BEST_MOVE("Why this move"),
    THREATS("Threats"),
}

/** Everything the coach is told about one position. */
data class CoachQuery(
    val fen: String,
    val lastMoveSan: String,
    val eval: EvalBreakdown,
    val scenario: ChessScenario,
    val bestMoveSan: String,
    val status: GameStatus,
    val searchScoreCp: Int?,
)

/**
 * The game logic behind [ChessGameStore]: one chess game for the planar mobile console, both
 * Subwindows and the Mixed-Reality Stage. [ChessGame] is a plain mutable class, so every change
 * bumps [revision]; composables read it to recompose and then read the game directly.
 *
 * Threading: the game is only touched on the thread of [scope]. Searches run on
 * [searchDispatcher] against an immutable [ChessPosition] snapshot, one at a time, and a result
 * is dropped when the position changed while the search was running. The scope, the search
 * dispatcher and the coach are parameters so unit tests can run this class on a test dispatcher
 * without the network.
 */
open class ChessGameController(
    private val scope: CoroutineScope,
    private val searchDispatcher: CoroutineDispatcher,
    private val coach: suspend (CoachQuery) -> CoachAdvice,
) {
    companion object {
        /** Auto-Play Grandmaster Demo: one move every 2.2 seconds. */
        const val AUTO_DEMO_INTERVAL_MS = 2200L

        const val AUTO_REPLY_DELAY_MS = 450L
        const val ANALYSIS_DELAY_MS = 150L

        /** Strength of "Play Best Move", hints, the demo and the background analysis. */
        val BEST_MOVE_LEVEL = AiLevel.TACTICAL

        /** Shown when a move replaced the position a coach request was made for. */
        const val COACH_DROPPED_NOTE =
            "The position changed before the coach answered. Ask again for the new position."
    }

    /** A search result with the time the search took. */
    private class TimedSearch(val result: SearchResult, val millis: Long)

    val game = ChessGame(ChessScenario.CLASSIC)

    /** Bumped after every change of [game]. */
    var revision by mutableIntStateOf(0)
        private set

    /** Bumped when the pieces are set up again (scenario change or reset): the stage re-places them. */
    var setupEpoch by mutableIntStateOf(0)
        private set

    var scenario by mutableStateOf(ChessScenario.CLASSIC)
        private set

    /** Guided opening of the Classic scenario: the Italian Game or the Sicilian Najdorf. */
    var classicOpening by mutableStateOf(ClassicOpening.ITALIAN)
        private set

    /** Strength of the AI opponent (AI Reply and the automatic counter-move). */
    var aiLevel by mutableStateOf(AiLevel.MASTER)
        private set

    var theme by mutableStateOf(BoardTheme.WALNUT_IVORY)
        private set

    var selectedSquare by mutableIntStateOf(-1)
        private set

    var legalTargets by mutableStateOf<Set<Int>>(emptySet())
        private set

    /** Hint for the current position; cleared by every move. */
    var hint by mutableStateOf<SearchResult?>(null)
        private set

    var showHintArc by mutableStateOf(true)
        private set

    /** Background analysis of the current position (feeds the evaluation bar); null while pending. */
    var analysis by mutableStateOf<SearchInfo?>(null)
        private set

    /** Last search the user asked for: Hint, AI Reply, Best Move or Auto-Demo. */
    var lastSearch by mutableStateOf<SearchInfo?>(null)
        private set

    /** Who played the last move: "You", "Guided line", "Engine (Master)" and so on. */
    var lastMoveBy by mutableStateOf("")
        private set

    var autoDemo by mutableStateOf(false)
        private set

    /** When on, a move made by tapping squares is answered by the AI opponent. */
    var autoReply by mutableStateOf(true)

    var isStageOpen by mutableStateOf(false)
    var showLedgerSubwindow by mutableStateOf(false)
    var showCoachSubwindow by mutableStateOf(false)

    /** Coach answer for the position on the board; cleared by every move, reset and scenario change. */
    var coachAdvice by mutableStateOf<CoachAdvice?>(null)
        private set

    var coachLoading by mutableStateOf(false)
        private set

    var coachFocus by mutableStateOf(CoachFocus.EXPLAIN)
        private set

    /** [COACH_DROPPED_NOTE] after a change cancelled a coach request, else empty. */
    var coachNote by mutableStateOf("")
        private set

    /** True while a search for a move or a hint is running. */
    var engineBusy by mutableStateOf(false)
        private set

    private val searchMutex = Mutex()
    private var moveJob: Job? = null
    private var analysisJob: Job? = null
    private var demoJob: Job? = null
    private var coachJob: Job? = null
    private var busyToken = 0
    private var demoToken = 0
    private var coachToken = 0

    /** One entry per played ply: true when the move was the automatic answer to a tapped move. */
    private val autoReplyPlies = ArrayList<Boolean>()

    /** The latest plain search at [BEST_MOVE_LEVEL] and the position it was made for. */
    private var sharedSearchPosition: ChessPosition? = null
    private var sharedSearch: TimedSearch? = null

    init {
        scheduleAnalysis()
    }

    // ------------------------------------------------------------ derived

    /** Evaluation for the bar, White's side: search score when known, else static evaluation. */
    fun evalWhiteCp(): Int {
        analysis?.let { return it.result.whiteScoreCp }
        val position = game.position
        return when (game.status()) {
            GameStatus.CHECKMATE ->
                if (position.sideToMove == PieceColor.WHITE) -ChessAi.MATE_SCORE else ChessAi.MATE_SCORE
            GameStatus.STALEMATE, GameStatus.DRAW -> 0
            else -> position.evaluate().totalCp
        }
    }

    fun evalText(): String = EvalFormat.text(evalWhiteCp())

    /** Line the guided moves follow: the selected opening in Classic, else the scenario line. */
    private fun guidedLine(): List<String> =
        if (scenario == ChessScenario.CLASSIC) classicOpening.line else scenario.scriptedLine

    /** True while "Play Best Move" would play a scripted puzzle move. */
    fun hasPuzzleMove(): Boolean =
        scenario != ChessScenario.CLASSIC && game.nextLineMove(guidedLine()) != null

    // ------------------------------------------------------------ actions

    fun selectScenario(newScenario: ChessScenario) {
        scenario = newScenario
        restart()
    }

    fun reset() {
        restart()
    }

    /** Picks the guided opening of the Classic scenario and starts that game again. */
    fun selectClassicOpening(opening: ClassicOpening) {
        classicOpening = opening
        if (scenario == ChessScenario.CLASSIC) restart()
    }

    fun cycleTheme() {
        theme = theme.next()
    }

    fun selectTheme(newTheme: BoardTheme) {
        theme = newTheme
    }

    fun setLevel(level: AiLevel) {
        aiLevel = level
    }

    /** Tap on a square: select an own piece, then play to a legal target; elsewhere clears. */
    fun tapSquare(square: Int) {
        if (square !in 0..63 || engineBusy) return
        if (game.isOver) {
            clearSelection()
            return
        }
        val position = game.position
        val selected = selectedSquare
        if (selected >= 0 && square in legalTargets) {
            stopDemo()
            if (game.play(selected, square)) {
                moved("You")
                if (autoReply && !game.isOver) autoReplyMove()
            } else {
                clearSelection()
            }
            return
        }
        val piece = position.pieceAt(square)
        if (piece != null && piece.color == position.sideToMove && square != selected) {
            stopDemo()
            selectedSquare = square
            legalTargets = position.legalMovesFrom(square).map { it.to }.toSet()
        } else {
            clearSelection()
        }
    }

    /** Scripted puzzle move while the game follows the scenario line, else the engine best move. */
    fun playBestMove() {
        if (engineBusy || game.isOver) return
        stopDemo()
        launchMoveSearch { stepGuidedMove(guidedLine(), "Best Move", BEST_MOVE_LEVEL) }
    }

    /** One engine move for the side to move at the selected AI level. */
    fun aiReply() {
        if (engineBusy || game.isOver) return
        stopDemo()
        launchMoveSearch { stepGuidedMove(emptyList(), "AI Reply", aiLevel) }
    }

    /** Computes and shows the hint (square overlays and arc) without moving. */
    fun requestHint() {
        if (engineBusy || game.isOver) return
        showHintArc = true
        val position = game.position
        val scripted = game.nextLineMove(guidedLine())
        launchMoveSearch {
            val found = search(position, BEST_MOVE_LEVEL.depth, scripted)
            if (game.position === position) {
                hint = found.result
                lastSearch = info("Hint", found, position)
            }
        }
    }

    /** Shows or hides the hint arc; computes a hint first when there is none. */
    fun toggleHintArc() {
        if (hint == null) requestHint() else showHintArc = !showHintArc
    }

    /**
     * Takes back the last move. When that move was the automatic answer to a tapped move, the
     * tapped move is taken back with it, so the player is to move again and not the engine.
     */
    fun undo() {
        stopDemo()
        cancelMoveSearch()
        if (!game.undo()) return
        val wasAutomaticReply = autoReplyPlies.removeLastOrNull() == true
        if (wasAutomaticReply && game.undo()) autoReplyPlies.removeLastOrNull()
        lastMoveBy = if (game.moveCount == 0) "" else "Undo"
        changed()
    }

    fun toggleAutoDemo() {
        if (autoDemo) stopDemo() else startDemo()
    }

    /**
     * Asks the AI Grandmaster Coach about the position on the board and shows [focus] first.
     * One position is asked once: while its answer is on screen or on its way, another press
     * only changes the focus, because the answer already holds all three parts. The exception
     * is an answer the device wrote because the backend was not reached; a press tries the
     * backend again. The Auto-Demo pauses, because an answer is only shown for the position it
     * was asked about.
     */
    fun requestCoach(focus: CoachFocus = CoachFocus.EXPLAIN) {
        stopDemo()
        coachFocus = focus
        // Every change of the game clears the answer and cancels the request (clearCoach), so
        // an answer or a request that exists here belongs to the position on the board.
        val answeredByBackend = coachAdvice.let { it != null && it.source != ChessCoach.SOURCE_OFFLINE }
        if (coachLoading || answeredByBackend) return
        coachJob?.cancel()
        val token = ++coachToken
        coachLoading = true
        coachNote = ""
        val position = game.position
        val status = game.status()
        val activeScenario = scenario
        val lastSan = game.lastRecord?.san ?: ""
        val scripted = game.nextLineMove(guidedLine())
        val over = game.isOver
        coachJob =
            scope.launch {
                try {
                    val found = if (over) null else search(position, BEST_MOVE_LEVEL.depth).result
                    val bestMove = scripted ?: found?.bestMove
                    val bestSan = bestMove?.let { position.toSan(it) } ?: ""
                    val scoreCp =
                        found?.whiteScoreCp
                            ?: if (status == GameStatus.CHECKMATE) {
                                if (position.sideToMove == PieceColor.WHITE) -ChessAi.MATE_SCORE else ChessAi.MATE_SCORE
                            } else {
                                0
                            }
                    val advice =
                        coach(
                            CoachQuery(
                                fen = position.toFen(),
                                lastMoveSan = lastSan,
                                eval = position.evaluate(),
                                scenario = activeScenario,
                                bestMoveSan = bestSan,
                                status = status,
                                searchScoreCp = scoreCp,
                            )
                        )
                    // Shown only when it is the newest request and its position is still on the board.
                    if (coachToken == token && game.position === position) coachAdvice = advice
                } finally {
                    if (coachToken == token) coachLoading = false
                }
            }
    }

    // ------------------------------------------------------------ internals

    private fun clearSelection() {
        selectedSquare = -1
        legalTargets = emptySet()
    }

    /** Sets the pieces up again for the current scenario. */
    private fun restart() {
        stopDemo()
        cancelMoveSearch()
        game.reset(scenario)
        autoReplyPlies.clear()
        lastMoveBy = ""
        lastSearch = null
        setupEpoch++
        changed()
    }

    /** Bookkeeping after a move was played on [game]. */
    private fun moved(by: String, automaticReply: Boolean = false) {
        autoReplyPlies.add(automaticReply)
        lastMoveBy = by
        changed()
    }

    /** Called after every change of the game. */
    private fun changed() {
        clearSelection()
        hint = null
        analysis = null
        clearCoach()
        revision++
        scheduleAnalysis()
    }

    /** Drops the coach answer and any request in flight: both describe a position that is gone. */
    private fun clearCoach() {
        val pending = coachLoading
        coachToken++
        coachJob?.cancel()
        coachJob = null
        coachAdvice = null
        coachLoading = false
        coachNote = if (pending) COACH_DROPPED_NOTE else ""
    }

    private fun autoReplyMove() {
        launchMoveSearch {
            delay(AUTO_REPLY_DELAY_MS)
            // Stay on the guided line when the user is still following it.
            stepGuidedMove(guidedLine(), "AI Reply", aiLevel, automaticReply = true)
        }
    }

    /**
     * Plays one move: the next move of [script] while the game follows it, otherwise the engine
     * best move at [level]. Returns false when nothing was played.
     */
    private suspend fun stepGuidedMove(
        script: List<String>,
        label: String,
        level: AiLevel,
        automaticReply: Boolean = false,
    ): Boolean {
        if (game.isOver) return false
        val position = game.position
        val scripted = if (script.isEmpty()) null else game.nextLineMove(script)
        val move: ChessMove?
        val by: String
        if (scripted != null) {
            move = scripted
            by = if (label == "Auto-Demo") "Auto-Demo (guided line)" else "Guided line"
        } else {
            val found = search(position, level.depth)
            if (game.position !== position) return false
            lastSearch = info(label, found, position)
            move = found.result.bestMove
            by = if (label == "Auto-Demo") "Auto-Demo (engine)" else "Engine (${level.label})"
        }
        if (move == null || !game.play(move)) return false
        moved(by, automaticReply)
        return true
    }

    private fun startDemo() {
        cancelMoveSearch()
        if (game.isOver) {
            game.reset()
            autoReplyPlies.clear()
            lastMoveBy = ""
            setupEpoch++
            changed()
        }
        val script = demoScript()
        val token = ++demoToken
        autoDemo = true
        demoJob =
            scope.launch {
                try {
                    while (isActive) {
                        if (!stepGuidedMove(script, "Auto-Demo", BEST_MOVE_LEVEL)) break
                        if (game.isOver) break
                        delay(AUTO_DEMO_INTERVAL_MS)
                    }
                } finally {
                    if (demoToken == token) autoDemo = false
                }
            }
    }

    /** Classic from the start (or while still inside it) replays Morphy's Opera Game. */
    private fun demoScript(): List<String> =
        if (scenario == ChessScenario.CLASSIC && game.followsLine(OPERA_GAME_MOVES)) {
            OPERA_GAME_MOVES
        } else {
            guidedLine()
        }

    private fun stopDemo() {
        demoToken++
        demoJob?.cancel()
        demoJob = null
        autoDemo = false
    }

    private fun launchMoveSearch(block: suspend () -> Unit) {
        moveJob?.cancel()
        val token = ++busyToken
        engineBusy = true
        moveJob =
            scope.launch {
                try {
                    block()
                } finally {
                    if (busyToken == token) engineBusy = false
                }
            }
    }

    private fun cancelMoveSearch() {
        busyToken++
        moveJob?.cancel()
        moveJob = null
        engineBusy = false
    }

    private fun scheduleAnalysis() {
        analysisJob?.cancel()
        if (game.isOver) return
        val position = game.position
        analysisJob =
            scope.launch {
                delay(ANALYSIS_DELAY_MS)
                val found = search(position, BEST_MOVE_LEVEL.depth)
                if (game.position === position) analysis = info("Analysis", found, position)
            }
    }

    /**
     * Runs one search at a time on [searchDispatcher]: [preferred] with its score when given,
     * else the best move at [depth]. The plain search at [BEST_MOVE_LEVEL] is kept for the
     * position it was made for, so the analysis, Best Move, Hint, Auto-Demo and the coach share
     * one search of a position instead of each repeating it.
     */
    private suspend fun search(position: ChessPosition, depth: Int, preferred: ChessMove? = null): TimedSearch =
        searchMutex.withLock {
            val shared = preferred == null && depth == BEST_MOVE_LEVEL.depth
            val kept = sharedSearch
            if (shared && kept != null && sharedSearchPosition === position) {
                kept
            } else {
                val started = System.nanoTime()
                val result = withContext(searchDispatcher) { ChessAi.hintFor(position, preferred, depth) }
                val found = TimedSearch(result, (System.nanoTime() - started) / 1_000_000L)
                if (shared) {
                    sharedSearchPosition = position
                    sharedSearch = found
                }
                found
            }
        }

    private fun info(label: String, found: TimedSearch, position: ChessPosition): SearchInfo =
        SearchInfo(
            label = label,
            result = found.result,
            pvSan = ChessAi.lineToSan(position, found.result.principalVariation),
            millis = found.millis,
        )
}

/** The one game store of the app: main-thread state, background searches, the live coach. */
object ChessGameStore :
    ChessGameController(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        searchDispatcher = Dispatchers.Default,
        coach = { query ->
            ChessCoach.fetchAdvice(
                fen = query.fen,
                lastMoveSan = query.lastMoveSan,
                eval = query.eval,
                scenario = query.scenario,
                bestMoveSan = query.bestMoveSan,
                status = query.status,
                searchScoreCp = query.searchScoreCp,
            )
        },
    )
