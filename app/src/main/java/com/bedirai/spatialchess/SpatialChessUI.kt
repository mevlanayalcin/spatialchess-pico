package com.bedirai.spatialchess

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Badge
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.Subwindow
import com.pico.spatial.ui.design.windows.SubwindowPlacement
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Immersion
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val ConsoleBackground = Color(0xFF080F1C)
internal val PanelColor = Color(0xFF101A2D)
internal val CardColor = Color(0xFF17243B)
internal val InsetColor = Color(0xFF0A1322)
internal val SelectedColor = Color(0xFF1B4B7A)
internal val TextPrimary = Color(0xFFF1F5F9)
internal val TextSecondary = Color(0xFF94A3B8)
internal val AccentCyan = Color(0xFF38BDF8)
internal val AccentEmerald = Color(0xFF34D399)
internal val AccentGold = Color(0xFFFBBF24)
internal val AccentRed = Color(0xFFEF4444)

private val SQUARE_DP = 54.dp
private val BOARD_LABEL_DP = 18.dp
private val RANK_LABEL_DP = 14.dp

/**
 * App entry: the planar default window is the original 2D mobile chess console; the Stage is
 * the same game ported to a Mixed-Reality tabletop board.
 */
fun spatialChessMainApp(scope: SpatialAppScope) =
    with(scope) {
        DefaultWindowContainer {
            PicoTheme {
                SpatialChessConsole(
                    modifier = Modifier.windowConstraints(minWidth = 1280.dp, minHeight = 720.dp)
                )
            }
        }

        Stage(
            id = ChessBoardLayout3D.STAGE_ID,
            immersion = Immersion(default = 20, min = 0, max = 100)
        ) {
            PicoTheme { SpatialChessMixedStage() }
        }
    }

@Composable
fun SpatialChessConsole(modifier: Modifier = Modifier) {
    val spatialNavigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val isStageOpen = ChessGameStore.isStageOpen

    fun toggle3DMixedStage() {
        scope.launch {
            if (ChessGameStore.isStageOpen) {
                spatialNavigator.closeStage()
                spatialNavigator.restoreWindowContainer()
                ChessGameStore.isStageOpen = false
            } else {
                spatialNavigator.openStage(id = ChessBoardLayout3D.STAGE_ID, style = StageStyle.Mixed)
                ChessGameStore.isStageOpen = true
                delay(150L)
                spatialNavigator.minimizeWindowContainer()
            }
        }
    }

    Box(modifier = modifier.fillMaxSize().background(ConsoleBackground)) {
        Row(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            MobileBoardPanel(Modifier.width(520.dp).fillMaxHeight())
            ControlPanel(Modifier.weight(1f).fillMaxHeight())
            SummaryPanel(
                modifier = Modifier.width(320.dp).fillMaxHeight(),
                isStageOpen = isStageOpen,
                onToggleStage = { toggle3DMixedStage() }
            )
        }

        // Detached Spatial Subwindow #1: Move Ledger & Engine Analysis
        if (ChessGameStore.showLedgerSubwindow) {
            Subwindow(placement = SubwindowPlacement.Left) {
                MoveLedgerPanel()
            }
        }

        // Detached Spatial Subwindow #2: AI Grandmaster Coach
        if (ChessGameStore.showCoachSubwindow) {
            Subwindow {
                CoachPanel()
            }
        }
    }
}

// ------------------------------------------------------------- left: phone board

/** The original mobile app: header, evaluation bar and the interactive 8x8 board. */
@Composable
private fun MobileBoardPanel(modifier: Modifier) {
    val revision = ChessGameStore.revision
    val game = ChessGameStore.game
    val position = game.position
    val status = remember(revision) { game.status() }
    val theme = ChessGameStore.theme
    val hintMove = ChessGameStore.hint?.bestMove
    val selected = ChessGameStore.selectedSquare
    val targets = ChessGameStore.legalTargets
    val lastMove = game.lastMove
    val evalCp = ChessGameStore.evalWhiteCp()
    val glyphsOk = remember { chessGlyphsSupported() }
    val checkSquare =
        if (status == GameStatus.CHECK || status == GameStatus.CHECKMATE) {
            position.kingSquare(position.sideToMove)
        } else {
            -1
        }
    val badgeText =
        when (status) {
            GameStatus.ONGOING -> "${position.sideToMove.label} to move"
            else -> status.label
        }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(30.dp))
            .background(PanelColor)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "SpatialChess XR",
                    style = PicoTheme.typography.headlineMedium,
                    color = TextPrimary,
                    maxLines = 1
                )
                Text(
                    text = "2D MOBILE CHESS APP • PORTED TO PICO SPATIAL",
                    style = PicoTheme.typography.labelSmall,
                    color = AccentCyan,
                    maxLines = 1
                )
            }
            Badge {
                Text(text = badgeText, maxLines = 1)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            EvaluationBar(
                whiteCp = evalCp,
                modifier = Modifier.width(38.dp).height(SQUARE_DP * 8 + BOARD_LABEL_DP)
            )
            Column {
                for (rank in 7 downTo 0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.width(RANK_LABEL_DP), contentAlignment = Alignment.Center) {
                            Text(
                                text = (rank + 1).toString(),
                                style = PicoTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                        for (file in 0..7) {
                            val square = Squares.index(file, rank)
                            BoardSquare(
                                square = square,
                                piece = position.pieceAt(square),
                                theme = theme,
                                isSelected = square == selected,
                                isTarget = square in targets,
                                isLastMove = lastMove != null && (square == lastMove.from || square == lastMove.to),
                                isHint = hintMove != null && (square == hintMove.from || square == hintMove.to),
                                isCheck = square == checkSquare,
                                glyphsOk = glyphsOk
                            )
                        }
                    }
                }
                Row(modifier = Modifier.height(BOARD_LABEL_DP), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(RANK_LABEL_DP))
                    for (file in 0..7) {
                        Box(modifier = Modifier.width(SQUARE_DP), contentAlignment = Alignment.Center) {
                            Text(
                                text = ('a' + file).toString(),
                                style = PicoTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                    }
                }
            }
        }

        Text(
            text = game.statusLine(),
            style = PicoTheme.typography.titleSmall,
            color = if (status == GameStatus.CHECK || status == GameStatus.CHECKMATE) AccentRed else TextPrimary,
            maxLines = 1
        )
        Text(
            text = lastMoveLine(game, ChessGameStore.lastMoveBy, ChessGameStore.engineBusy),
            style = PicoTheme.typography.bodySmall,
            color = TextSecondary,
            maxLines = 2
        )
    }
}

private fun lastMoveLine(game: ChessGame, by: String, busy: Boolean): String {
    val record = game.lastRecord
    val base =
        if (record == null) {
            "Tap a piece, then a highlighted square. Or press Play Best Move."
        } else {
            val dots = if (record.color == PieceColor.WHITE) "." else "..."
            "Last move ${record.moveNumber}$dots ${record.san}" + if (by.isEmpty()) "" else "  •  $by"
        }
    return if (busy) "$base  •  Engine thinking…" else base
}

/** Vertical centipawn bar: White's share grows from the bottom, clamped at about 10 pawns. */
@Composable
private fun EvaluationBar(whiteCp: Int, modifier: Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .weight(1f)
                .width(18.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF1E293B))
                .semantics { contentDescription = "eval_bar" }
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(EvalFormat.whiteShare(whiteCp))
                    .background(Color(0xFFF8FAFC))
            )
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(AccentGold)
            )
        }
        Box(modifier = Modifier.height(BOARD_LABEL_DP), contentAlignment = Alignment.Center) {
            Text(
                text = EvalFormat.text(whiteCp),
                fontSize = 10.sp,
                lineHeight = 12.sp,
                color = AccentGold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun BoardSquare(
    square: Int,
    piece: Piece?,
    theme: BoardTheme,
    isSelected: Boolean,
    isTarget: Boolean,
    isLastMove: Boolean,
    isHint: Boolean,
    isCheck: Boolean,
    glyphsOk: Boolean
) {
    val base = Color(if (Squares.isDark(square)) theme.darkTile else theme.lightTile)
    Box(
        modifier = Modifier
            .size(SQUARE_DP)
            .semantics { contentDescription = "sq_${Squares.name(square)}" }
            .background(base)
            .clickable { ChessGameStore.tapSquare(square) },
        contentAlignment = Alignment.Center
    ) {
        if (isLastMove) {
            Box(Modifier.fillMaxSize().background(Color(0xA6F5C542)))
        }
        if (isHint) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0x8034D399))
                    .border(3.dp, AccentEmerald)
            )
        }
        if (isSelected) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0x8038BDF8))
                    .border(3.dp, AccentCyan)
            )
        }
        if (isCheck) {
            Box(
                Modifier
                    .size(SQUARE_DP - 4.dp)
                    .clip(CircleShape)
                    .background(Color(0xD9EF4444))
            )
        }
        if (piece != null) {
            PieceFigure(piece = piece, theme = theme, glyphsOk = glyphsOk, size = SQUARE_DP)
        }
        if (isTarget) {
            if (piece == null) {
                Box(Modifier.size(16.dp).clip(CircleShape).background(Color(0xCC38BDF8)))
            } else {
                Box(Modifier.size(SQUARE_DP - 6.dp).clip(CircleShape).border(4.dp, AccentCyan, CircleShape))
            }
        }
    }
}

/**
 * One piece on the 2D board: a solid Unicode chess glyph in the piece colour with the outline
 * glyph on top for contrast, or a vector disc with the piece letter when the system font has
 * no chess glyphs.
 */
@Composable
private fun PieceFigure(piece: Piece, theme: BoardTheme, glyphsOk: Boolean, size: Dp) {
    val white = piece.color == PieceColor.WHITE
    val fill = Color(if (white) theme.whitePiece else theme.blackPiece)
    val outline = if (white) Color(0xFF111827) else Color(0x66FFFFFF)
    if (glyphsOk) {
        Text(
            text = solidGlyph(piece.type),
            fontSize = 37.sp,
            lineHeight = 44.sp,
            color = fill,
            maxLines = 1,
            softWrap = false
        )
        Text(
            text = outlineGlyph(piece.type),
            fontSize = 37.sp,
            lineHeight = 44.sp,
            color = outline,
            maxLines = 1,
            softWrap = false
        )
    } else {
        Canvas(modifier = Modifier.size(size - 12.dp)) {
            drawCircle(color = if (white) Color(0xFF111827) else Color(0xFFE2E8F0))
            drawCircle(color = fill, radius = this.size.minDimension / 2f - 3f)
        }
        Text(
            text = piece.type.letter.toString(),
            fontSize = 22.sp,
            lineHeight = 26.sp,
            color = if (white) Color(0xFF111827) else Color(0xFFF8FAFC),
            maxLines = 1
        )
    }
}

/** True when the system font can draw the Unicode chess pieces (U+2654 to U+265F). */
internal fun chessGlyphsSupported(): Boolean =
    try {
        val paint = android.graphics.Paint()
        paint.hasGlyph("\u265A") && paint.hasGlyph("\u2654") && paint.hasGlyph("\u265F")
    } catch (_: Throwable) {
        false
    }

// U+FE0E asks for the text form of the pawn, which also exists as an emoji.
internal fun solidGlyph(type: PieceType): String =
    when (type) {
        PieceType.KING -> "\u265A"
        PieceType.QUEEN -> "\u265B"
        PieceType.ROOK -> "\u265C"
        PieceType.BISHOP -> "\u265D"
        PieceType.KNIGHT -> "\u265E"
        PieceType.PAWN -> "\u265F\uFE0E"
    }

internal fun outlineGlyph(type: PieceType): String =
    when (type) {
        PieceType.KING -> "\u2654"
        PieceType.QUEEN -> "\u2655"
        PieceType.ROOK -> "\u2656"
        PieceType.BISHOP -> "\u2657"
        PieceType.KNIGHT -> "\u2658"
        PieceType.PAWN -> "\u2659"
    }

/** Captured pieces as one line of glyphs, or letters when the font has no chess glyphs. */
internal fun capturedText(pieces: List<Piece>, glyphsOk: Boolean): String =
    if (pieces.isEmpty()) {
        "none"
    } else if (glyphsOk) {
        pieces.joinToString(" ") { if (it.color == PieceColor.WHITE) outlineGlyph(it.type) else solidGlyph(it.type) }
    } else {
        pieces.joinToString(" ") { it.type.letter.toString() }
    }

internal fun materialLine(balanceCp: Int): String =
    when {
        balanceCp > 0 -> "Material: White +${balanceCp / 100}.${(balanceCp % 100) / 10}"
        balanceCp < 0 -> "Material: Black +${-balanceCp / 100}.${(-balanceCp % 100) / 10}"
        else -> "Material: level"
    }

internal fun searchLine(info: SearchInfo): String =
    "${info.label} • depth ${info.result.depth} • ${info.result.nodes} nodes • ${info.millis} ms"

internal fun searchScoreLine(info: SearchInfo): String {
    val score = EvalFormat.text(info.result.whiteScoreCp)
    return if (info.bestSan.isEmpty()) "Score $score" else "Score $score • best ${info.bestSan}"
}

// ------------------------------------------------------------- centre: controls

@Composable
private fun ControlPanel(modifier: Modifier) {
    val revision = ChessGameStore.revision
    val game = ChessGameStore.game
    val scenario = ChessGameStore.scenario
    val aiLevel = ChessGameStore.aiLevel
    val theme = ChessGameStore.theme
    val autoDemo = ChessGameStore.autoDemo
    val puzzleMove = remember(revision, scenario) { ChessGameStore.hasPuzzleMove() }
    val rows = remember(revision) { moveRows(game.history) }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(22.dp))
            .background(PanelColor)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        SectionLabel("SCENARIO")
        ChessScenario.values().forEach { item ->
            val isSelected = item == scenario
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .spatialHoverEffect()
                    .semantics { contentDescription = "scenario_${item.id}" }
                    .background(if (isSelected) SelectedColor else CardColor)
                    .clickable { ChessGameStore.selectScenario(item) }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = item.title,
                    style = PicoTheme.typography.labelMedium,
                    color = if (isSelected) Color(0xFF7DD3FC) else TextPrimary,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        SectionLabel("AI OPPONENT")
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AiLevel.values().forEach { level ->
                ConsoleButton(
                    label = level.label,
                    id = "level_${level.name.lowercase()}",
                    modifier = Modifier.weight(1f),
                    selected = level == aiLevel,
                    onClick = { ChessGameStore.setLevel(level) }
                )
            }
        }

        SectionLabel("BOARD THEME")
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BoardTheme.values().forEach { item ->
                ThemeChip(
                    theme = item,
                    selected = item == theme,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ConsoleButton(
                label = if (puzzleMove) "Next Puzzle Move" else "Play Best Move",
                id = "play_best_move_btn",
                modifier = Modifier.weight(1.6f),
                onClick = { ChessGameStore.playBestMove() }
            )
            ConsoleButton(
                label = "Hint",
                id = "hint_btn",
                modifier = Modifier.weight(1f),
                onClick = { ChessGameStore.requestHint() }
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ConsoleButton(
                label = "AI Reply",
                id = "ai_reply_btn",
                modifier = Modifier.weight(1f),
                onClick = { ChessGameStore.aiReply() }
            )
            ConsoleButton(
                label = "Undo",
                id = "undo_btn",
                modifier = Modifier.weight(1f),
                onClick = { ChessGameStore.undo() }
            )
            ConsoleButton(
                label = "Reset",
                id = "reset_btn",
                modifier = Modifier.weight(1f),
                onClick = { ChessGameStore.reset() }
            )
        }
        ConsoleButton(
            label = if (autoDemo) "Stop Demo" else "Auto-Play Grandmaster Demo",
            id = "auto_demo_btn",
            modifier = Modifier.fillMaxWidth(),
            selected = autoDemo,
            onClick = { ChessGameStore.toggleAutoDemo() }
        )
        ConsoleButton(
            label = if (ChessGameStore.showLedgerSubwindow) {
                "Close Move History & Eval Subwindow"
            } else {
                "Open Move History & Eval Subwindow"
            },
            id = "open_ledger_subwindow_btn",
            modifier = Modifier.fillMaxWidth(),
            compact = true,
            selected = ChessGameStore.showLedgerSubwindow,
            onClick = { ChessGameStore.showLedgerSubwindow = !ChessGameStore.showLedgerSubwindow }
        )
        ConsoleButton(
            label = if (ChessGameStore.showCoachSubwindow) {
                "Close AI Grandmaster Coach Subwindow"
            } else {
                "Open AI Grandmaster Coach Subwindow"
            },
            id = "open_coach_subwindow_btn",
            modifier = Modifier.fillMaxWidth(),
            compact = true,
            selected = ChessGameStore.showCoachSubwindow,
            onClick = { ChessGameStore.showCoachSubwindow = !ChessGameStore.showCoachSubwindow }
        )

        SectionLabel("MOVES (SAN)")
        MoveList(rows = rows, modifier = Modifier.fillMaxWidth().weight(1f))
    }
}

@Composable
internal fun SectionLabel(text: String) {
    Text(
        text = text,
        style = PicoTheme.typography.labelSmall,
        color = TextSecondary,
        maxLines = 1
    )
}

/** PICO button with a stable automation id and a single-line label. */
@Composable
internal fun ConsoleButton(
    label: String,
    id: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    val colors =
        if (selected) {
            ButtonDefaults.buttonColors(containerColor = SelectedColor, contentColor = Color(0xFF7DD3FC))
        } else {
            ButtonDefaults.buttonColors()
        }
    Button(
        modifier = modifier.semantics { contentDescription = id },
        size = ButtonDefaults.Small,
        colors = colors,
        onClick = onClick
    ) {
        Text(
            text = label,
            style = if (compact) PicoTheme.typography.labelMedium else PicoTheme.typography.labelLarge,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun ThemeChip(theme: BoardTheme, selected: Boolean, modifier: Modifier) {
    Column(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .spatialHoverEffect()
            .semantics { contentDescription = "theme_${theme.id}" }
            .background(if (selected) SelectedColor else CardColor)
            .clickable { ChessGameStore.selectTheme(theme) },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Text(
                text = theme.displayName,
                style = PicoTheme.typography.labelSmall,
                color = if (selected) Color(0xFF7DD3FC) else TextPrimary,
                maxLines = 1,
                softWrap = false
            )
        }
        Row(modifier = Modifier.fillMaxWidth().height(5.dp)) {
            Box(Modifier.weight(1f).fillMaxHeight().background(Color(theme.lightTile)))
            Box(Modifier.weight(1f).fillMaxHeight().background(Color(theme.darkTile)))
            Box(Modifier.weight(1f).fillMaxHeight().background(Color(theme.accent)))
        }
    }
}

internal data class MoveRow(val number: Int, val white: String, val black: String)

/** Groups the history into numbered pairs; a game that starts with Black shows "..." first. */
internal fun moveRows(history: List<MoveRecord>): List<MoveRow> {
    val rows = ArrayList<MoveRow>()
    for (record in history) {
        val last = rows.lastOrNull()
        if (record.color == PieceColor.WHITE) {
            rows.add(MoveRow(record.moveNumber, record.san, ""))
        } else if (last != null && last.number == record.moveNumber && last.black.isEmpty()) {
            rows[rows.size - 1] = last.copy(black = record.san)
        } else {
            rows.add(MoveRow(record.moveNumber, "...", record.san))
        }
    }
    return rows
}

@Composable
private fun MoveList(rows: List<MoveRow>, modifier: Modifier) {
    val scroll = rememberScrollState()
    LaunchedEffect(rows.size) {
        delay(60L)
        scroll.animateScrollTo(scroll.maxValue)
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(InsetColor)
            .semantics { contentDescription = "san_move_list" }
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        if (rows.isEmpty()) {
            Text(
                text = "No moves yet.",
                style = PicoTheme.typography.bodySmall,
                color = TextSecondary
            )
        }
        rows.forEachIndexed { index, row ->
            val isLast = index == rows.size - 1
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "${row.number}.",
                    modifier = Modifier.width(34.dp),
                    style = PicoTheme.typography.bodyMedium,
                    color = TextSecondary,
                    maxLines = 1
                )
                Text(
                    text = row.white,
                    modifier = Modifier.weight(1f),
                    style = PicoTheme.typography.bodyMedium,
                    color = if (isLast && row.black.isEmpty()) AccentGold else TextPrimary,
                    maxLines = 1
                )
                Text(
                    text = row.black,
                    modifier = Modifier.weight(1f),
                    style = PicoTheme.typography.bodyMedium,
                    color = if (isLast) AccentGold else TextPrimary,
                    maxLines = 1
                )
            }
        }
    }
}

// ------------------------------------------------------------- right: summary + CTA

@Composable
private fun SummaryPanel(modifier: Modifier, isStageOpen: Boolean, onToggleStage: () -> Unit) {
    val revision = ChessGameStore.revision
    val game = ChessGameStore.game
    val scenario = ChessGameStore.scenario
    val analysis = ChessGameStore.analysis
    val lastSearch = ChessGameStore.lastSearch
    val autoReply = ChessGameStore.autoReply
    val classicOpening = ChessGameStore.classicOpening
    val glyphsOk = remember { chessGlyphsSupported() }
    val whiteLost = remember(revision) { game.capturedPieces(PieceColor.WHITE) }
    val blackLost = remember(revision) { game.capturedPieces(PieceColor.BLACK) }
    val material = remember(revision) { game.materialBalanceCp() }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(22.dp))
            .background(PanelColor)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "MOBILE APP PORT • PICO OS 6",
                style = PicoTheme.typography.labelMedium,
                color = AccentCyan,
                maxLines = 1
            )
            Text(
                text = scenario.title,
                style = PicoTheme.typography.titleSmall,
                color = TextPrimary
            )
            Text(
                text = scenario.description,
                style = PicoTheme.typography.bodySmall,
                color = TextSecondary
            )

            SummaryCard {
                SectionLabel("CAPTURED PIECES")
                CapturedLine("White lost", capturedText(whiteLost, glyphsOk))
                CapturedLine("Black lost", capturedText(blackLost, glyphsOk))
                Text(
                    text = materialLine(material),
                    style = PicoTheme.typography.bodySmall,
                    color = AccentGold,
                    maxLines = 1
                )
            }

            SummaryCard {
                SectionLabel("ENGINE (MINIMAX + ALPHA-BETA)")
                if (analysis != null) {
                    Text(searchLine(analysis), style = PicoTheme.typography.bodySmall, color = TextPrimary)
                    Text(searchScoreLine(analysis), style = PicoTheme.typography.bodySmall, color = AccentEmerald)
                } else {
                    Text(
                        text = if (game.isOver) "Game over: ${game.result()}" else "Analysing position…",
                        style = PicoTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
                if (lastSearch != null) {
                    Text(searchLine(lastSearch), style = PicoTheme.typography.bodySmall, color = TextPrimary)
                    Text(searchScoreLine(lastSearch), style = PicoTheme.typography.bodySmall, color = AccentCyan)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .spatialHoverEffect()
                    .semantics { contentDescription = "auto_reply_btn" }
                    .background(if (autoReply) SelectedColor else CardColor)
                    .clickable { ChessGameStore.autoReply = !autoReply }
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "AI answers my moves",
                    style = PicoTheme.typography.labelMedium,
                    color = TextPrimary,
                    maxLines = 1
                )
                Text(
                    text = if (autoReply) "ON" else "OFF",
                    style = PicoTheme.typography.labelMedium,
                    color = if (autoReply) AccentEmerald else TextSecondary,
                    maxLines = 1
                )
            }

            // Classic only: which opening the guided moves and the automatic replies follow.
            if (scenario == ChessScenario.CLASSIC) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .spatialHoverEffect()
                        .semantics { contentDescription = "classic_opening_btn" }
                        .background(CardColor)
                        .clickable { ChessGameStore.selectClassicOpening(classicOpening.next()) }
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Guided opening",
                        style = PicoTheme.typography.labelMedium,
                        color = TextPrimary,
                        maxLines = 1
                    )
                    Text(
                        text = classicOpening.label,
                        style = PicoTheme.typography.labelMedium,
                        color = AccentCyan,
                        maxLines = 1
                    )
                }
            }
        }

        Text(
            text = "One shared game drives this console, both Subwindows and the 3D tabletop board.",
            style = PicoTheme.typography.bodySmall,
            color = TextSecondary
        )
        Button(
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "enter_3d_stage_btn" },
            size = ButtonDefaults.Max,
            colors = ButtonDefaults.buttonColors(
                containerColor = AccentEmerald,
                contentColor = Color(0xFF052E1B)
            ),
            onClick = onToggleStage
        ) {
            Text(
                text = if (isStageOpen) "Exit 3D Mixed-Reality Board" else "Enter 3D Mixed-Reality Board",
                style = PicoTheme.typography.titleSmall,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun SummaryCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CardColor)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        content()
    }
}

@Composable
private fun CapturedLine(label: String, pieces: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = label,
            modifier = Modifier.width(72.dp),
            style = PicoTheme.typography.bodySmall,
            color = TextSecondary,
            maxLines = 1
        )
        Text(
            text = pieces,
            fontSize = 17.sp,
            lineHeight = 22.sp,
            color = TextPrimary
        )
    }
}

// ------------------------------------------------- Subwindow 1: ledger + analysis

@Composable
private fun MoveLedgerPanel() {
    val revision = ChessGameStore.revision
    val game = ChessGameStore.game
    val scenario = ChessGameStore.scenario
    val analysis = ChessGameStore.analysis
    val lastSearch = ChessGameStore.lastSearch
    val glyphsOk = remember { chessGlyphsSupported() }
    val eval = remember(revision) { game.position.evaluate() }
    val pgn = remember(revision) { game.pgn() }
    val fen = remember(revision) { game.position.toFen() }
    val whiteLost = remember(revision) { game.capturedPieces(PieceColor.WHITE) }
    val blackLost = remember(revision) { game.capturedPieces(PieceColor.BLACK) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PanelColor)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Move Ledger & Engine Analysis",
            style = PicoTheme.typography.headlineSmall,
            color = TextPrimary,
            maxLines = 1
        )
        Text(
            text = scenario.title,
            style = PicoTheme.typography.labelMedium,
            color = AccentCyan
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(InsetColor)
                .padding(12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            SectionLabel("PGN")
            Text(text = pgn, style = PicoTheme.typography.bodyMedium, color = TextPrimary)

            SectionLabel("FEN")
            Text(text = fen, style = PicoTheme.typography.bodySmall, color = TextSecondary)

            SectionLabel("EVALUATION IN CENTIPAWNS (WHITE'S VIEW)")
            EvalLine("Material", eval.materialCp)
            EvalLine("Piece-square tables", eval.pieceSquareCp)
            EvalLine("Mobility", eval.mobilityCp)
            EvalLine("King safety", eval.kingSafetyCp)
            EvalLine("Static total", eval.totalCp, highlight = true)
            Text(
                text = "Bar: ${ChessGameStore.evalText()}  •  ${EvalFormat.verdict(ChessGameStore.evalWhiteCp())}",
                style = PicoTheme.typography.bodySmall,
                color = AccentGold
            )

            SectionLabel("CAPTURED PIECES")
            CapturedLine("White lost", capturedText(whiteLost, glyphsOk))
            CapturedLine("Black lost", capturedText(blackLost, glyphsOk))
            Text(
                text = materialLine(eval.materialCp),
                style = PicoTheme.typography.bodySmall,
                color = AccentGold
            )

            SectionLabel("POSITION ANALYSIS")
            if (analysis != null) {
                SearchBlock(analysis, AccentEmerald)
            } else {
                Text(
                    text = if (game.isOver) "Game over: ${game.result()}" else "Analysing position…",
                    style = PicoTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }

            SectionLabel("LAST SEARCH")
            if (lastSearch != null) {
                SearchBlock(lastSearch, AccentCyan)
            } else {
                Text(
                    text = "No Hint, AI Reply or Best Move search yet.",
                    style = PicoTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }

        Button(
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "close_ledger_subwindow_btn" },
            onClick = { ChessGameStore.showLedgerSubwindow = false }
        ) {
            Text(text = "Close Move Ledger", maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun EvalLine(label: String, cp: Int, highlight: Boolean = false) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = label,
            style = PicoTheme.typography.bodySmall,
            color = if (highlight) TextPrimary else TextSecondary,
            maxLines = 1
        )
        Text(
            text = (if (cp > 0) "+$cp" else cp.toString()) + " cp",
            style = PicoTheme.typography.bodySmall,
            color = if (highlight) AccentGold else TextPrimary,
            maxLines = 1
        )
    }
}

@Composable
private fun SearchBlock(info: SearchInfo, accent: Color) {
    Text(
        text = "${info.label}: depth ${info.result.depth}, ${info.result.nodes} nodes, ${info.millis} ms",
        style = PicoTheme.typography.bodySmall,
        color = TextPrimary
    )
    Text(
        text = "Score ${EvalFormat.text(info.result.whiteScoreCp)} (${EvalFormat.verdict(info.result.whiteScoreCp)})",
        style = PicoTheme.typography.bodySmall,
        color = accent
    )
    Text(
        text = "PV: " + if (info.pvSan.isEmpty()) "none" else info.pvSan.joinToString(" "),
        style = PicoTheme.typography.bodySmall,
        color = TextSecondary
    )
}

// ------------------------------------------------- Subwindow 2: AI Grandmaster Coach

@Composable
private fun CoachPanel() {
    val advice = ChessGameStore.coachAdvice
    val loading = ChessGameStore.coachLoading
    val focus = ChessGameStore.coachFocus
    val note = ChessGameStore.coachNote

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PanelColor)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "AI Grandmaster Coach",
            style = PicoTheme.typography.headlineSmall,
            color = TextPrimary,
            maxLines = 1
        )
        Text(
            text = "Live Cloudflare Workers AI, grounded in the current FEN, with an on-device fallback. " +
                "A move clears the answer.",
            style = PicoTheme.typography.bodySmall,
            color = TextSecondary
        )

        ConsoleButton(
            label = "Explain Position",
            id = "coach_explain_btn",
            modifier = Modifier.fillMaxWidth(),
            selected = advice != null && focus == CoachFocus.EXPLAIN,
            onClick = { ChessGameStore.requestCoach(CoachFocus.EXPLAIN) }
        )
        ConsoleButton(
            label = "Why This Move?",
            id = "coach_best_move_btn",
            modifier = Modifier.fillMaxWidth(),
            selected = advice != null && focus == CoachFocus.BEST_MOVE,
            onClick = { ChessGameStore.requestCoach(CoachFocus.BEST_MOVE) }
        )
        ConsoleButton(
            label = "Find Threats",
            id = "coach_threats_btn",
            modifier = Modifier.fillMaxWidth(),
            selected = advice != null && focus == CoachFocus.THREATS,
            onClick = { ChessGameStore.requestCoach(CoachFocus.THREATS) }
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(InsetColor)
                .semantics { contentDescription = "coach_answer" }
                .padding(12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            when {
                loading ->
                    Text(
                        text = "Asking the AI Grandmaster Coach…",
                        style = PicoTheme.typography.bodyMedium,
                        color = AccentGold
                    )
                advice == null && note.isNotEmpty() ->
                    Text(
                        text = note,
                        style = PicoTheme.typography.bodyMedium,
                        color = AccentGold
                    )
                advice == null ->
                    Text(
                        text = "Pick a question above. The coach receives the current FEN, the last move, " +
                            "the engine evaluation, the scenario and the engine's best move.",
                        style = PicoTheme.typography.bodyMedium,
                        color = TextSecondary
                    )
                else -> CoachAnswer(advice, focus)
            }
        }

        Button(
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "close_coach_subwindow_btn" },
            onClick = { ChessGameStore.showCoachSubwindow = false }
        ) {
            Text(text = "Close AI Coach", maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun CoachAnswer(advice: CoachAdvice, focus: CoachFocus) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Badge {
            Text(text = advice.sourceLabel, maxLines = 1)
        }
        if (advice.evalVerdict.isNotEmpty()) {
            Text(
                text = advice.evalVerdict,
                style = PicoTheme.typography.labelSmall,
                color = AccentGold
            )
        }
    }
    val order =
        when (focus) {
            CoachFocus.EXPLAIN -> listOf(CoachFocus.EXPLAIN, CoachFocus.BEST_MOVE, CoachFocus.THREATS)
            CoachFocus.BEST_MOVE -> listOf(CoachFocus.BEST_MOVE, CoachFocus.EXPLAIN, CoachFocus.THREATS)
            CoachFocus.THREATS -> listOf(CoachFocus.THREATS, CoachFocus.BEST_MOVE, CoachFocus.EXPLAIN)
        }
    order.forEach { section ->
        when (section) {
            CoachFocus.EXPLAIN -> {
                SectionLabel("POSITION")
                Text(text = advice.summary, style = PicoTheme.typography.bodyMedium, color = TextPrimary)
            }
            CoachFocus.BEST_MOVE -> {
                SectionLabel(if (advice.bestMove.isEmpty()) "BEST MOVE" else "BEST MOVE: ${advice.bestMove}")
                Text(text = advice.bestMoveRationale, style = PicoTheme.typography.bodyMedium, color = TextPrimary)
            }
            CoachFocus.THREATS -> {
                SectionLabel("THREATS")
                advice.threats.forEach { threat ->
                    Text(text = "• $threat", style = PicoTheme.typography.bodyMedium, color = TextPrimary)
                }
            }
        }
    }
    SectionLabel("TACTICAL MOTIF")
    Text(text = advice.tacticalMotif, style = PicoTheme.typography.bodyMedium, color = AccentEmerald)
    SectionLabel("PLAN")
    advice.plan.forEachIndexed { index, step ->
        Text(text = "${index + 1}. $step", style = PicoTheme.typography.bodyMedium, color = TextPrimary)
    }
    advice.model?.let { model ->
        Text(text = "Model: $model", style = PicoTheme.typography.labelSmall, color = TextSecondary)
    }
    advice.warnings.forEach { warning ->
        Text(text = "Note: $warning", style = PicoTheme.typography.labelSmall, color = TextSecondary)
    }
}
