package com.bedirai.spatialchess

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * SpatialChess XR chess engine.
 *
 * Pure Kotlin on purpose: no Android, Compose, JSON or PICO SDK imports, so the whole rule set,
 * the evaluation and the search run in plain JVM unit tests (see ChessEngineTest).
 *
 * Board indexing: square = rank * 8 + file, a1 = 0, h1 = 7, a8 = 56, h8 = 63.
 */

const val INITIAL_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

enum class PieceColor(val label: String) {
    WHITE("White"),
    BLACK("Black");

    val opposite: PieceColor
        get() = if (this == WHITE) BLACK else WHITE
}

enum class PieceType(val letter: Char, val valueCp: Int, val label: String) {
    PAWN('P', 100, "Pawn"),
    KNIGHT('N', 320, "Knight"),
    BISHOP('B', 330, "Bishop"),
    ROOK('R', 500, "Rook"),
    QUEEN('Q', 900, "Queen"),
    KING('K', 0, "King"),
}

data class Piece(val type: PieceType, val color: PieceColor) {
    /** FEN letter: upper case for White, lower case for Black. */
    val fenChar: Char
        get() = if (color == PieceColor.WHITE) type.letter else type.letter.lowercaseChar()

    /** Unicode chess glyph used by the 2D board and the move ledger. */
    val glyph: String
        get() = GLYPHS[color.ordinal * 6 + type.ordinal]

    companion object {
        private val GLYPHS =
            arrayOf(
                "\u2659", "\u2658", "\u2657", "\u2656", "\u2655", "\u2654",
                "\u265F", "\u265E", "\u265D", "\u265C", "\u265B", "\u265A",
            )
        private val ALL =
            Array(12) { Piece(PieceType.values()[it % 6], PieceColor.values()[it / 6]) }

        fun of(type: PieceType, color: PieceColor): Piece = ALL[color.ordinal * 6 + type.ordinal]

        fun fromFenChar(c: Char): Piece? {
            val type = PieceType.values().firstOrNull { it.letter == c.uppercaseChar() } ?: return null
            return of(type, if (c.isUpperCase()) PieceColor.WHITE else PieceColor.BLACK)
        }
    }
}

/** Square index helpers (a1 = 0 ... h8 = 63). */
object Squares {
    fun index(file: Int, rank: Int): Int = rank * 8 + file

    fun file(square: Int): Int = square and 7

    fun rank(square: Int): Int = square shr 3

    fun isValid(file: Int, rank: Int): Boolean = file in 0..7 && rank in 0..7

    fun name(square: Int): String = "${'a' + file(square)}${rank(square) + 1}"

    /** Parses "e4" style names. Returns -1 when the text is not a square. */
    fun parse(name: String): Int {
        if (name.length != 2) return -1
        val f = name[0] - 'a'
        val r = name[1] - '1'
        return if (isValid(f, r)) index(f, r) else -1
    }

    /** True for the dark squares (a1 is dark). */
    fun isDark(square: Int): Boolean = (file(square) + rank(square)) % 2 == 0
}

data class CastlingRights(
    val whiteKingSide: Boolean,
    val whiteQueenSide: Boolean,
    val blackKingSide: Boolean,
    val blackQueenSide: Boolean,
) {
    fun toFen(): String {
        val sb = StringBuilder()
        if (whiteKingSide) sb.append('K')
        if (whiteQueenSide) sb.append('Q')
        if (blackKingSide) sb.append('k')
        if (blackQueenSide) sb.append('q')
        return if (sb.isEmpty()) "-" else sb.toString()
    }

    companion object {
        val NONE = CastlingRights(false, false, false, false)

        fun fromFen(text: String): CastlingRights {
            if (text == "-") return NONE
            require(text.all { it in "KQkq" }) { "Bad castling field: $text" }
            return CastlingRights('K' in text, 'Q' in text, 'k' in text, 'q' in text)
        }
    }
}

data class ChessMove(
    val from: Int,
    val to: Int,
    val piece: Piece,
    val captured: Piece? = null,
    val promotion: PieceType? = null,
    val isCastleKingSide: Boolean = false,
    val isCastleQueenSide: Boolean = false,
    val isEnPassant: Boolean = false,
    val isDoublePush: Boolean = false,
) {
    val isCastle: Boolean
        get() = isCastleKingSide || isCastleQueenSide

    val isCapture: Boolean
        get() = captured != null

    /** Long algebraic (UCI) text such as e2e4 or e7e8q. */
    fun uci(): String =
        Squares.name(from) + Squares.name(to) + (promotion?.letter?.lowercaseChar()?.toString() ?: "")
}

enum class GameStatus(val label: String) {
    ONGOING("In play"),
    CHECK("Check"),
    CHECKMATE("Checkmate"),
    STALEMATE("Stalemate"),
    DRAW("Draw"),
}

/** Centipawn evaluation from White's point of view. The four parts always sum to [totalCp]. */
data class EvalBreakdown(
    val materialCp: Int,
    val pieceSquareCp: Int,
    val mobilityCp: Int,
    val kingSafetyCp: Int,
    val totalCp: Int,
)

/**
 * Immutable chess position. Every move returns a new position, which keeps undo, search and the
 * Compose state model trivial to reason about.
 */
class ChessPosition
internal constructor(
    private val squares: Array<Piece?>,
    val sideToMove: PieceColor,
    val castling: CastlingRights,
    /** En passant target square, or -1 when there is none. */
    val enPassantSquare: Int,
    val halfmoveClock: Int,
    val fullmoveNumber: Int,
) {
    @Volatile private var legalCache: List<ChessMove>? = null
    @Volatile private var checkCache: Int = -1

    fun pieceAt(square: Int): Piece? = squares[square]

    fun pieceAt(file: Int, rank: Int): Piece? = squares[rank * 8 + file]

    fun pieceAt(squareName: String): Piece? {
        val sq = Squares.parse(squareName)
        return if (sq < 0) null else squares[sq]
    }

    fun kingSquare(color: PieceColor): Int {
        for (sq in 0 until 64) {
            val p = squares[sq]
            if (p != null && p.type == PieceType.KING && p.color == color) return sq
        }
        return -1
    }

    // ------------------------------------------------------------------ FEN

    /** Piece placement field of the FEN (rank 8 first). */
    fun placementFen(): String {
        val sb = StringBuilder()
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0..7) {
                val p = squares[rank * 8 + file]
                if (p == null) {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(p.fenChar)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        return sb.toString()
    }

    fun toFen(): String {
        val side = if (sideToMove == PieceColor.WHITE) "w" else "b"
        val ep = if (enPassantSquare >= 0) Squares.name(enPassantSquare) else "-"
        return "${placementFen()} $side ${castling.toFen()} $ep $halfmoveClock $fullmoveNumber"
    }

    /** Placement, side, castling and en passant: the identity used for threefold repetition. */
    fun repetitionKey(): String {
        val side = if (sideToMove == PieceColor.WHITE) "w" else "b"
        val ep = if (enPassantSquare >= 0) Squares.name(enPassantSquare) else "-"
        return "${placementFen()} $side ${castling.toFen()} $ep"
    }

    override fun equals(other: Any?): Boolean = other is ChessPosition && other.toFen() == toFen()

    override fun hashCode(): Int = toFen().hashCode()

    override fun toString(): String = toFen()

    // ------------------------------------------------------- attack queries

    fun isSquareAttacked(square: Int, byColor: PieceColor): Boolean = attacked(squares, square, byColor)

    fun isInCheck(color: PieceColor = sideToMove): Boolean {
        if (color == sideToMove) {
            val cached = checkCache
            if (cached >= 0) return cached == 1
        }
        val king = kingSquare(color)
        val result = king >= 0 && attacked(squares, king, color.opposite)
        if (color == sideToMove) checkCache = if (result) 1 else 0
        return result
    }

    // ------------------------------------------------------ move generation

    /** Moves that obey piece movement rules but may leave the own king in check. */
    fun pseudoLegalMoves(): List<ChessMove> {
        val out = ArrayList<ChessMove>(48)
        generatePseudo(out)
        return out
    }

    fun legalMoves(): List<ChessMove> {
        var cached = legalCache
        if (cached == null) {
            cached = computeLegalMoves()
            legalCache = cached
        }
        return cached
    }

    fun legalMovesFrom(square: Int): List<ChessMove> = legalMoves().filter { it.from == square }

    /** Finds the legal move between two squares (promotion is always to a Queen). */
    fun findMove(from: Int, to: Int): ChessMove? = legalMoves().firstOrNull { it.from == from && it.to == to }

    fun findMoveByUci(uci: String): ChessMove? {
        val text = uci.trim().lowercase()
        return legalMoves().firstOrNull { it.uci() == text }
    }

    private fun computeLegalMoves(): List<ChessMove> {
        val pseudo = ArrayList<ChessMove>(48)
        generatePseudo(pseudo)
        val board = squares.copyOf()
        val us = sideToMove
        val them = us.opposite
        val kingSq = kingSquare(us)
        val legal = ArrayList<ChessMove>(pseudo.size)
        for (m in pseudo) {
            if (m.isCastle) {
                // Start, transit and landing squares were checked while generating.
                legal.add(m)
                continue
            }
            val savedTo = board[m.to]
            board[m.to] = board[m.from]
            board[m.from] = null
            var epVictim = -1
            if (m.isEnPassant) {
                epVictim = Squares.index(Squares.file(m.to), Squares.rank(m.from))
                board[epVictim] = null
            }
            val king = if (m.piece.type == PieceType.KING) m.to else kingSq
            val safe = king < 0 || !attacked(board, king, them)
            board[m.from] = board[m.to]
            board[m.to] = savedTo
            if (epVictim >= 0) board[epVictim] = m.captured
            if (safe) legal.add(m)
        }
        return legal
    }

    private fun generatePseudo(out: MutableList<ChessMove>) {
        val us = sideToMove
        for (sq in 0 until 64) {
            val p = squares[sq] ?: continue
            if (p.color != us) continue
            when (p.type) {
                PieceType.PAWN -> pawnMoves(sq, p, out)
                PieceType.KNIGHT -> stepMoves(sq, p, KNIGHT_DF, KNIGHT_DR, out)
                PieceType.BISHOP -> slideMoves(sq, p, 4, 8, out)
                PieceType.ROOK -> slideMoves(sq, p, 0, 4, out)
                PieceType.QUEEN -> slideMoves(sq, p, 0, 8, out)
                PieceType.KING -> {
                    stepMoves(sq, p, DIR_F, DIR_R, out)
                    castlingMoves(sq, p, out)
                }
            }
        }
    }

    private fun pawnMoves(sq: Int, p: Piece, out: MutableList<ChessMove>) {
        val white = p.color == PieceColor.WHITE
        val f = sq and 7
        val r = sq shr 3
        val dir = if (white) 1 else -1
        val startRank = if (white) 1 else 6
        val promoRank = if (white) 7 else 0
        val nr = r + dir
        if (nr !in 0..7) return
        val promo = if (nr == promoRank) PieceType.QUEEN else null
        val forward = nr * 8 + f
        if (squares[forward] == null) {
            out.add(ChessMove(sq, forward, p, promotion = promo))
            if (r == startRank) {
                val twoStep = (r + 2 * dir) * 8 + f
                if (squares[twoStep] == null) out.add(ChessMove(sq, twoStep, p, isDoublePush = true))
            }
        }
        var df = -1
        while (df <= 1) {
            val nf = f + df
            if (nf in 0..7) {
                val target = nr * 8 + nf
                val victim = squares[target]
                if (victim != null) {
                    if (victim.color != p.color) {
                        out.add(ChessMove(sq, target, p, captured = victim, promotion = promo))
                    }
                } else if (target == enPassantSquare) {
                    val passed = squares[r * 8 + nf]
                    if (passed != null && passed.type == PieceType.PAWN && passed.color != p.color) {
                        out.add(ChessMove(sq, target, p, captured = passed, isEnPassant = true))
                    }
                }
            }
            df += 2
        }
    }

    private fun stepMoves(sq: Int, p: Piece, dfs: IntArray, drs: IntArray, out: MutableList<ChessMove>) {
        val f = sq and 7
        val r = sq shr 3
        for (i in dfs.indices) {
            val nf = f + dfs[i]
            val nr = r + drs[i]
            if (nf !in 0..7 || nr !in 0..7) continue
            val target = nr * 8 + nf
            val victim = squares[target]
            if (victim == null) {
                out.add(ChessMove(sq, target, p))
            } else if (victim.color != p.color) {
                out.add(ChessMove(sq, target, p, captured = victim))
            }
        }
    }

    private fun slideMoves(sq: Int, p: Piece, dirStart: Int, dirEnd: Int, out: MutableList<ChessMove>) {
        val f = sq and 7
        val r = sq shr 3
        for (d in dirStart until dirEnd) {
            var nf = f + DIR_F[d]
            var nr = r + DIR_R[d]
            while (nf in 0..7 && nr in 0..7) {
                val target = nr * 8 + nf
                val victim = squares[target]
                if (victim == null) {
                    out.add(ChessMove(sq, target, p))
                } else {
                    if (victim.color != p.color) out.add(ChessMove(sq, target, p, captured = victim))
                    break
                }
                nf += DIR_F[d]
                nr += DIR_R[d]
            }
        }
    }

    private fun castlingMoves(sq: Int, king: Piece, out: MutableList<ChessMove>) {
        val white = king.color == PieceColor.WHITE
        val base = if (white) 0 else 56
        if (sq != base + 4) return
        val kingSide = if (white) castling.whiteKingSide else castling.blackKingSide
        val queenSide = if (white) castling.whiteQueenSide else castling.blackQueenSide
        if (!kingSide && !queenSide) return
        val them = king.color.opposite
        val rook = Piece.of(PieceType.ROOK, king.color)
        if (attacked(squares, sq, them)) return
        if (kingSide &&
            squares[base + 7] == rook &&
            squares[base + 5] == null &&
            squares[base + 6] == null &&
            !attacked(squares, base + 5, them) &&
            !attacked(squares, base + 6, them)
        ) {
            out.add(ChessMove(sq, base + 6, king, isCastleKingSide = true))
        }
        if (queenSide &&
            squares[base] == rook &&
            squares[base + 1] == null &&
            squares[base + 2] == null &&
            squares[base + 3] == null &&
            !attacked(squares, base + 3, them) &&
            !attacked(squares, base + 2, them)
        ) {
            out.add(ChessMove(sq, base + 2, king, isCastleQueenSide = true))
        }
    }

    // ------------------------------------------------------------ make move

    /** Applies a (legal) move and returns the resulting position. */
    fun makeMove(move: ChessMove): ChessPosition {
        val board = squares.copyOf()
        val us = move.piece.color
        board[move.from] = null
        if (move.isEnPassant) {
            board[Squares.index(Squares.file(move.to), Squares.rank(move.from))] = null
        }
        board[move.to] = if (move.promotion != null) Piece.of(move.promotion, us) else move.piece
        if (move.isCastle) {
            val base = move.from - 4
            if (move.isCastleKingSide) {
                board[base + 5] = board[base + 7]
                board[base + 7] = null
            } else {
                board[base + 3] = board[base]
                board[base] = null
            }
        }

        var wk = castling.whiteKingSide
        var wq = castling.whiteQueenSide
        var bk = castling.blackKingSide
        var bq = castling.blackQueenSide
        if (move.piece.type == PieceType.KING) {
            if (us == PieceColor.WHITE) {
                wk = false
                wq = false
            } else {
                bk = false
                bq = false
            }
        }
        // A rook leaving its corner or being captured there ends that castling right.
        if (move.from == 0 || move.to == 0) wq = false
        if (move.from == 7 || move.to == 7) wk = false
        if (move.from == 56 || move.to == 56) bq = false
        if (move.from == 63 || move.to == 63) bk = false
        val rights =
            if (wk == castling.whiteKingSide &&
                wq == castling.whiteQueenSide &&
                bk == castling.blackKingSide &&
                bq == castling.blackQueenSide
            ) {
                castling
            } else {
                CastlingRights(wk, wq, bk, bq)
            }

        val ep = if (move.isDoublePush) (move.from + move.to) / 2 else -1
        val half = if (move.piece.type == PieceType.PAWN || move.captured != null) 0 else halfmoveClock + 1
        val full = if (us == PieceColor.BLACK) fullmoveNumber + 1 else fullmoveNumber
        return ChessPosition(board, us.opposite, rights, ep, half, full)
    }

    // ----------------------------------------------------------- game state

    fun isCheckmate(): Boolean = isInCheck() && legalMoves().isEmpty()

    fun isStalemate(): Boolean = !isInCheck() && legalMoves().isEmpty()

    fun isFiftyMoveDraw(): Boolean = halfmoveClock >= 100

    /** K v K, K+minor v K, and bishops that all live on one square colour cannot mate. */
    fun isInsufficientMaterial(): Boolean {
        var knights = 0
        var darkBishops = 0
        var lightBishops = 0
        for (sq in 0 until 64) {
            val p = squares[sq] ?: continue
            when (p.type) {
                PieceType.PAWN, PieceType.ROOK, PieceType.QUEEN -> return false
                PieceType.KNIGHT -> knights++
                PieceType.BISHOP -> if (Squares.isDark(sq)) darkBishops++ else lightBishops++
                PieceType.KING -> {}
            }
        }
        val bishops = darkBishops + lightBishops
        if (knights + bishops <= 1) return true
        return knights == 0 && (darkBishops == 0 || lightBishops == 0)
    }

    fun isDraw(): Boolean = isStalemate() || isFiftyMoveDraw() || isInsufficientMaterial()

    fun status(): GameStatus {
        val inCheck = isInCheck()
        if (legalMoves().isEmpty()) return if (inCheck) GameStatus.CHECKMATE else GameStatus.STALEMATE
        if (isFiftyMoveDraw() || isInsufficientMaterial()) return GameStatus.DRAW
        return if (inCheck) GameStatus.CHECK else GameStatus.ONGOING
    }

    // ------------------------------------------------------------------ SAN

    /** Standard algebraic notation for a legal move of this position. */
    fun toSan(move: ChessMove): String {
        val sb = StringBuilder()
        when {
            move.isCastleKingSide -> sb.append("O-O")
            move.isCastleQueenSide -> sb.append("O-O-O")
            else -> {
                if (move.piece.type == PieceType.PAWN) {
                    if (move.captured != null) sb.append('a' + Squares.file(move.from))
                } else {
                    sb.append(move.piece.type.letter)
                    val rivals =
                        legalMoves().filter {
                            it.to == move.to && it.piece == move.piece && it.from != move.from
                        }
                    if (rivals.isNotEmpty()) {
                        val sameFile = rivals.any { Squares.file(it.from) == Squares.file(move.from) }
                        val sameRank = rivals.any { Squares.rank(it.from) == Squares.rank(move.from) }
                        when {
                            !sameFile -> sb.append('a' + Squares.file(move.from))
                            !sameRank -> sb.append('1' + Squares.rank(move.from))
                            else -> sb.append(Squares.name(move.from))
                        }
                    }
                }
                if (move.captured != null) sb.append('x')
                sb.append(Squares.name(move.to))
                if (move.promotion != null) sb.append('=').append(move.promotion.letter)
            }
        }
        val next = makeMove(move)
        if (next.isInCheck()) sb.append(if (next.legalMoves().isEmpty()) '#' else '+')
        return sb.toString()
    }

    /** Resolves SAN (or UCI) text against the legal moves. Returns null when nothing matches. */
    fun parseSan(san: String): ChessMove? {
        val wanted = normalizeSan(san)
        if (wanted.isEmpty()) return null
        val moves = legalMoves()
        for (m in moves) {
            if (normalizeSan(toSan(m)) == wanted) return m
        }
        val uci = san.trim().lowercase()
        return moves.firstOrNull { it.uci() == uci }
    }

    // ----------------------------------------------------------- evaluation

    /**
     * Static evaluation in centipawns from White's point of view: material (100/320/330/500/900),
     * piece-square tables with a passed-pawn bonus, mobility of knights, bishops, rooks and
     * queens, and king safety (pawn shield and attacked king-ring squares, middlegame only).
     */
    fun evaluate(): EvalBreakdown {
        val endgame = isEndgame()
        var material = 0
        var pieceSquare = 0
        var mobility = 0
        for (sq in 0 until 64) {
            val p = squares[sq] ?: continue
            val white = p.color == PieceColor.WHITE
            val sign = if (white) 1 else -1
            val f = sq and 7
            val r = sq shr 3
            val tableIndex = if (white) (7 - r) * 8 + f else r * 8 + f
            material += sign * p.type.valueCp
            when (p.type) {
                PieceType.PAWN -> {
                    pieceSquare += sign * PAWN_TABLE[tableIndex]
                    if (isPassedPawn(sq, p.color)) pieceSquare += sign * PASSED_PAWN_BONUS[if (white) r else 7 - r]
                }
                PieceType.KNIGHT -> {
                    pieceSquare += sign * KNIGHT_TABLE[tableIndex]
                    mobility += sign * KNIGHT_MOBILITY_CP * stepMobility(sq, p.color)
                }
                PieceType.BISHOP -> {
                    pieceSquare += sign * BISHOP_TABLE[tableIndex]
                    mobility += sign * BISHOP_MOBILITY_CP * slideMobility(sq, p.color, 4, 8)
                }
                PieceType.ROOK -> {
                    pieceSquare += sign * ROOK_TABLE[tableIndex]
                    mobility += sign * ROOK_MOBILITY_CP * slideMobility(sq, p.color, 0, 4)
                }
                PieceType.QUEEN -> {
                    pieceSquare += sign * QUEEN_TABLE[tableIndex]
                    mobility += sign * QUEEN_MOBILITY_CP * slideMobility(sq, p.color, 0, 8)
                }
                PieceType.KING ->
                    pieceSquare += sign * (if (endgame) KING_ENDGAME_TABLE else KING_MIDDLEGAME_TABLE)[tableIndex]
            }
        }
        val kingSafety = if (endgame) 0 else kingSafety(PieceColor.WHITE) - kingSafety(PieceColor.BLACK)
        return EvalBreakdown(material, pieceSquare, mobility, kingSafety, material + pieceSquare + mobility + kingSafety)
    }

    /**
     * Endgame when each side either has no queen, or has a queen with at most one minor piece and
     * no rook (the rule from the classic simplified evaluation function).
     */
    fun isEndgame(): Boolean {
        val queens = IntArray(2)
        val rooks = IntArray(2)
        val minors = IntArray(2)
        for (sq in 0 until 64) {
            val p = squares[sq] ?: continue
            when (p.type) {
                PieceType.QUEEN -> queens[p.color.ordinal]++
                PieceType.ROOK -> rooks[p.color.ordinal]++
                PieceType.KNIGHT, PieceType.BISHOP -> minors[p.color.ordinal]++
                else -> {}
            }
        }
        for (c in 0..1) {
            if (queens[c] > 0 && (rooks[c] > 0 || minors[c] > 1)) return false
        }
        return true
    }

    private fun isPassedPawn(sq: Int, color: PieceColor): Boolean {
        val f = sq and 7
        val dir = if (color == PieceColor.WHITE) 1 else -1
        var r = (sq shr 3) + dir
        while (r in 1..6) {
            for (ff in max(0, f - 1)..min(7, f + 1)) {
                val p = squares[r * 8 + ff]
                if (p != null && p.type == PieceType.PAWN && p.color != color) return false
            }
            r += dir
        }
        return true
    }

    private fun stepMobility(sq: Int, color: PieceColor): Int {
        val f = sq and 7
        val r = sq shr 3
        var count = 0
        for (i in 0 until 8) {
            val nf = f + KNIGHT_DF[i]
            val nr = r + KNIGHT_DR[i]
            if (nf !in 0..7 || nr !in 0..7) continue
            val p = squares[nr * 8 + nf]
            if (p == null || p.color != color) count++
        }
        return count
    }

    private fun slideMobility(sq: Int, color: PieceColor, dirStart: Int, dirEnd: Int): Int {
        val f = sq and 7
        val r = sq shr 3
        var count = 0
        for (d in dirStart until dirEnd) {
            var nf = f + DIR_F[d]
            var nr = r + DIR_R[d]
            while (nf in 0..7 && nr in 0..7) {
                val p = squares[nr * 8 + nf]
                if (p == null) {
                    count++
                } else {
                    if (p.color != color) count++
                    break
                }
                nf += DIR_F[d]
                nr += DIR_R[d]
            }
        }
        return count
    }

    private fun kingSafety(color: PieceColor): Int {
        val king = kingSquare(color)
        if (king < 0) return 0
        val kf = king and 7
        val kr = king shr 3
        val dir = if (color == PieceColor.WHITE) 1 else -1
        val pawn = Piece.of(PieceType.PAWN, color)
        var score = 0
        for (f in max(0, kf - 1)..min(7, kf + 1)) {
            val r1 = kr + dir
            val r2 = kr + 2 * dir
            score +=
                when {
                    r1 in 0..7 && squares[r1 * 8 + f] == pawn -> SHIELD_NEAR_CP
                    r2 in 0..7 && squares[r2 * 8 + f] == pawn -> SHIELD_FAR_CP
                    else -> -SHIELD_MISSING_CP
                }
        }
        val enemy = color.opposite
        for (d in 0 until 8) {
            val nf = kf + DIR_F[d]
            val nr = kr + DIR_R[d]
            if (nf in 0..7 && nr in 0..7 && attacked(squares, nr * 8 + nf, enemy)) score -= KING_RING_ATTACK_CP
        }
        return score
    }

    companion object {
        fun initial(): ChessPosition = fromFen(INITIAL_FEN)

        /** Parses a FEN string. Throws IllegalArgumentException when the text is malformed. */
        fun fromFen(fen: String): ChessPosition {
            val parts = fen.trim().split(Regex("\\s+"))
            require(parts.size >= 4) { "FEN needs at least 4 fields: $fen" }
            val rows = parts[0].split('/')
            require(rows.size == 8) { "FEN needs 8 ranks: $fen" }
            val board = arrayOfNulls<Piece>(64)
            for ((i, row) in rows.withIndex()) {
                val rank = 7 - i
                var file = 0
                for (c in row) {
                    if (c in '1'..'8') {
                        file += c - '0'
                    } else {
                        val piece = requireNotNull(Piece.fromFenChar(c)) { "Bad FEN piece '$c': $fen" }
                        require(file < 8) { "FEN rank too long: $fen" }
                        board[rank * 8 + file] = piece
                        file++
                    }
                }
                require(file == 8) { "FEN rank must cover 8 files: $fen" }
            }
            val side =
                when (parts[1]) {
                    "w" -> PieceColor.WHITE
                    "b" -> PieceColor.BLACK
                    else -> throw IllegalArgumentException("Bad side to move: $fen")
                }
            val rights = CastlingRights.fromFen(parts[2])
            val ep =
                if (parts[3] == "-") {
                    -1
                } else {
                    Squares.parse(parts[3]).also { require(it >= 0) { "Bad en passant square: $fen" } }
                }
            val half = parts.getOrNull(4)?.toIntOrNull() ?: 0
            val full = parts.getOrNull(5)?.toIntOrNull() ?: 1
            return ChessPosition(board, side, rights, ep, half, full)
        }

        /** Strips check, mate and annotation marks so SAN strings can be compared. */
        fun normalizeSan(san: String): String =
            san.trim()
                .replace("e.p.", "")
                .replace('0', 'O')
                .trimEnd('+', '#', '!', '?', ' ')

        // Directions 0..3 are rook lines, 4..7 are bishop lines.
        private val DIR_F = intArrayOf(1, -1, 0, 0, 1, 1, -1, -1)
        private val DIR_R = intArrayOf(0, 0, 1, -1, 1, -1, 1, -1)
        private val KNIGHT_DF = intArrayOf(1, 2, 2, 1, -1, -2, -2, -1)
        private val KNIGHT_DR = intArrayOf(2, 1, -1, -2, -2, -1, 1, 2)

        private const val KNIGHT_MOBILITY_CP = 4
        private const val BISHOP_MOBILITY_CP = 4
        private const val ROOK_MOBILITY_CP = 2
        private const val QUEEN_MOBILITY_CP = 1
        private const val SHIELD_NEAR_CP = 10
        private const val SHIELD_FAR_CP = 5
        private const val SHIELD_MISSING_CP = 8
        private const val KING_RING_ATTACK_CP = 6

        // Bonus by rank index from the pawn owner's side (index 6 = one step from promotion).
        private val PASSED_PAWN_BONUS = intArrayOf(0, 5, 10, 20, 35, 60, 100, 0)

        private fun attacked(board: Array<Piece?>, square: Int, by: PieceColor): Boolean {
            val f = square and 7
            val r = square shr 3
            // A pawn attacks diagonally forward, so look one rank behind the target.
            val pawnRank = if (by == PieceColor.WHITE) r - 1 else r + 1
            if (pawnRank in 0..7) {
                if (f > 0) {
                    val p = board[pawnRank * 8 + f - 1]
                    if (p != null && p.type == PieceType.PAWN && p.color == by) return true
                }
                if (f < 7) {
                    val p = board[pawnRank * 8 + f + 1]
                    if (p != null && p.type == PieceType.PAWN && p.color == by) return true
                }
            }
            for (i in 0 until 8) {
                val nf = f + KNIGHT_DF[i]
                val nr = r + KNIGHT_DR[i]
                if (nf in 0..7 && nr in 0..7) {
                    val p = board[nr * 8 + nf]
                    if (p != null && p.type == PieceType.KNIGHT && p.color == by) return true
                }
            }
            for (d in 0 until 8) {
                var nf = f + DIR_F[d]
                var nr = r + DIR_R[d]
                var distance = 1
                while (nf in 0..7 && nr in 0..7) {
                    val p = board[nr * 8 + nf]
                    if (p != null) {
                        if (p.color == by) {
                            when (p.type) {
                                PieceType.QUEEN -> return true
                                PieceType.ROOK -> if (d < 4) return true
                                PieceType.BISHOP -> if (d >= 4) return true
                                PieceType.KING -> if (distance == 1) return true
                                else -> {}
                            }
                        }
                        break
                    }
                    nf += DIR_F[d]
                    nr += DIR_R[d]
                    distance++
                }
            }
            return false
        }

        // Piece-square tables, written from White's side with rank 8 on the first row.
        private val PAWN_TABLE =
            intArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0,
                50, 50, 50, 50, 50, 50, 50, 50,
                10, 10, 20, 30, 30, 20, 10, 10,
                5, 5, 10, 25, 25, 10, 5, 5,
                0, 0, 0, 20, 20, 0, 0, 0,
                5, -5, -10, 0, 0, -10, -5, 5,
                5, 10, 10, -20, -20, 10, 10, 5,
                0, 0, 0, 0, 0, 0, 0, 0,
            )
        private val KNIGHT_TABLE =
            intArrayOf(
                -50, -40, -30, -30, -30, -30, -40, -50,
                -40, -20, 0, 0, 0, 0, -20, -40,
                -30, 0, 10, 15, 15, 10, 0, -30,
                -30, 5, 15, 20, 20, 15, 5, -30,
                -30, 0, 15, 20, 20, 15, 0, -30,
                -30, 5, 10, 15, 15, 10, 5, -30,
                -40, -20, 0, 5, 5, 0, -20, -40,
                -50, -40, -30, -30, -30, -30, -40, -50,
            )
        private val BISHOP_TABLE =
            intArrayOf(
                -20, -10, -10, -10, -10, -10, -10, -20,
                -10, 0, 0, 0, 0, 0, 0, -10,
                -10, 0, 5, 10, 10, 5, 0, -10,
                -10, 5, 5, 10, 10, 5, 5, -10,
                -10, 0, 10, 10, 10, 10, 0, -10,
                -10, 10, 10, 10, 10, 10, 10, -10,
                -10, 5, 0, 0, 0, 0, 5, -10,
                -20, -10, -10, -10, -10, -10, -10, -20,
            )
        private val ROOK_TABLE =
            intArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0,
                5, 10, 10, 10, 10, 10, 10, 5,
                -5, 0, 0, 0, 0, 0, 0, -5,
                -5, 0, 0, 0, 0, 0, 0, -5,
                -5, 0, 0, 0, 0, 0, 0, -5,
                -5, 0, 0, 0, 0, 0, 0, -5,
                -5, 0, 0, 0, 0, 0, 0, -5,
                0, 0, 0, 5, 5, 0, 0, 0,
            )
        private val QUEEN_TABLE =
            intArrayOf(
                -20, -10, -10, -5, -5, -10, -10, -20,
                -10, 0, 0, 0, 0, 0, 0, -10,
                -10, 0, 5, 5, 5, 5, 0, -10,
                -5, 0, 5, 5, 5, 5, 0, -5,
                0, 0, 5, 5, 5, 5, 0, -5,
                -10, 5, 5, 5, 5, 5, 0, -10,
                -10, 0, 5, 0, 0, 0, 0, -10,
                -20, -10, -10, -5, -5, -10, -10, -20,
            )
        private val KING_MIDDLEGAME_TABLE =
            intArrayOf(
                -30, -40, -40, -50, -50, -40, -40, -30,
                -30, -40, -40, -50, -50, -40, -40, -30,
                -30, -40, -40, -50, -50, -40, -40, -30,
                -30, -40, -40, -50, -50, -40, -40, -30,
                -20, -30, -30, -40, -40, -30, -30, -20,
                -10, -20, -20, -20, -20, -20, -20, -10,
                20, 20, 0, 0, 0, 0, 20, 20,
                20, 30, 10, 0, 0, 10, 30, 20,
            )
        private val KING_ENDGAME_TABLE =
            intArrayOf(
                -50, -40, -30, -20, -20, -30, -40, -50,
                -30, -20, -10, 0, 0, -10, -20, -30,
                -30, -10, 20, 30, 30, 20, -10, -30,
                -30, -10, 30, 40, 40, 30, -10, -30,
                -30, -10, 30, 40, 40, 30, -10, -30,
                -30, -10, 20, 30, 30, 20, -10, -30,
                -30, -30, 0, 0, 0, 0, -30, -30,
                -50, -30, -30, -30, -30, -30, -30, -50,
            )
    }
}

// ---------------------------------------------------------------------- search

enum class AiLevel(val label: String, val depth: Int) {
    CLUB("Club", 1),
    MASTER("Master", 2),
    TACTICAL("Tactical", 3),
}

/**
 * Result of a search. [scoreCp] is from the point of view of the side to move in the searched
 * position; [whiteScoreCp] is the same score from White's side for the evaluation bar.
 */
data class SearchResult(
    val bestMove: ChessMove?,
    val scoreCp: Int,
    val depth: Int,
    val nodes: Int,
    val principalVariation: List<ChessMove>,
    val sideToMove: PieceColor = PieceColor.WHITE,
) {
    val isMate: Boolean
        get() = abs(scoreCp) >= ChessAi.MATE_THRESHOLD

    /** Full moves until mate for the winning side, or 0 when the score is not a mate score. */
    val mateInMoves: Int
        get() = if (isMate) (ChessAi.MATE_SCORE - abs(scoreCp) + 1) / 2 else 0

    val whiteScoreCp: Int
        get() = if (sideToMove == PieceColor.WHITE) scoreCp else -scoreCp
}

/**
 * Minimax in negamax form with alpha-beta pruning, MVV-LVA capture-first move ordering and a
 * short capture-only quiescence search at the leaves so the engine does not stop in the middle
 * of an exchange. Mate scores shrink with distance, so the fastest mate is preferred.
 */
object ChessAi {
    const val MATE_SCORE = 100_000
    const val MATE_THRESHOLD = MATE_SCORE - 1_000
    const val DEFAULT_QUIESCENCE_PLIES = 4
    private const val INFINITY = 1_000_000

    /**
     * @param usePruning false runs the same tree as plain minimax (used to verify that pruning
     *   never changes the score).
     * @param quiescencePlies maximum capture plies searched below the nominal depth; 0 evaluates
     *   leaves statically.
     */
    fun findBestMove(
        position: ChessPosition,
        depth: Int,
        usePruning: Boolean = true,
        quiescencePlies: Int = DEFAULT_QUIESCENCE_PLIES,
    ): SearchResult {
        val searchDepth = depth.coerceAtLeast(1)
        if (position.legalMoves().isEmpty()) {
            val score = if (position.isInCheck()) -MATE_SCORE else 0
            return SearchResult(null, score, searchDepth, 1, emptyList(), position.sideToMove)
        }
        val searcher = Searcher(usePruning, quiescencePlies.coerceAtLeast(0))
        val line = ArrayList<ChessMove>()
        val score = searcher.negamax(position, searchDepth, -INFINITY, INFINITY, 0, line)
        return SearchResult(line.firstOrNull(), score, searchDepth, searcher.nodes, line.toList(), position.sideToMove)
    }

    fun findBestMove(position: ChessPosition, level: AiLevel): SearchResult = findBestMove(position, level.depth)

    /** SAN text for a line of moves played from [position]. */
    fun lineToSan(position: ChessPosition, line: List<ChessMove>): List<String> {
        val out = ArrayList<String>(line.size)
        var current = position
        for (m in line) {
            out.add(current.toSan(m))
            current = current.makeMove(m)
        }
        return out
    }

    /** Captures first: most valuable victim, least valuable attacker; promotions lead. */
    internal fun orderScore(move: ChessMove): Int {
        var score = 0
        val victim = move.captured
        if (victim != null) score += 10_000 + victim.type.valueCp * 10 - move.piece.type.valueCp
        if (move.promotion != null) score += 9_000
        if (move.isCastle) score += 50
        return score
    }

    private class Searcher(val usePruning: Boolean, val quiescencePlies: Int) {
        var nodes = 0

        fun negamax(
            position: ChessPosition,
            depth: Int,
            alphaIn: Int,
            beta: Int,
            ply: Int,
            line: MutableList<ChessMove>,
        ): Int {
            nodes++
            line.clear()
            val moves = position.legalMoves()
            if (moves.isEmpty()) return if (position.isInCheck()) -(MATE_SCORE - ply) else 0
            if (ply > 0 && (position.isFiftyMoveDraw() || position.isInsufficientMaterial())) return 0
            if (depth <= 0) return quiesce(position, moves, alphaIn, beta, ply, quiescencePlies)

            var alpha = alphaIn
            var best = -INFINITY
            val childLine = ArrayList<ChessMove>()
            for (m in moves.sortedByDescending { orderScore(it) }) {
                val score = -negamax(position.makeMove(m), depth - 1, -beta, -alpha, ply + 1, childLine)
                if (score > best) {
                    best = score
                    line.clear()
                    line.add(m)
                    line.addAll(childLine)
                }
                if (usePruning) {
                    if (best > alpha) alpha = best
                    if (alpha >= beta) break
                }
            }
            return best
        }

        private fun quiesce(
            position: ChessPosition,
            moves: List<ChessMove>,
            alphaIn: Int,
            beta: Int,
            ply: Int,
            pliesLeft: Int,
        ): Int {
            val standPat = sideScore(position)
            if (pliesLeft <= 0) return standPat
            var best = standPat
            var alpha = alphaIn
            if (usePruning) {
                if (best >= beta) return best
                if (best > alpha) alpha = best
            }
            val forcing = moves.filter { it.captured != null || it.promotion != null }
            if (forcing.isEmpty()) return best
            for (m in forcing.sortedByDescending { orderScore(it) }) {
                nodes++
                val child = position.makeMove(m)
                val replies = child.legalMoves()
                val score =
                    if (replies.isEmpty()) {
                        if (child.isInCheck()) MATE_SCORE - (ply + 1) else 0
                    } else {
                        -quiesce(child, replies, -beta, -alpha, ply + 1, pliesLeft - 1)
                    }
                if (score > best) best = score
                if (usePruning) {
                    if (best > alpha) alpha = best
                    if (alpha >= beta) break
                }
            }
            return best
        }

        private fun sideScore(position: ChessPosition): Int {
            val white = position.evaluate().totalCp
            return if (position.sideToMove == PieceColor.WHITE) white else -white
        }
    }
}

// ------------------------------------------------------------------- scenarios

/** The three curated presets offered by the 2D console and the 3D HUD. */
enum class ChessScenario(
    val id: String,
    val title: String,
    val pill: String,
    val description: String,
    val startFen: String,
    val scriptedLine: List<String>,
) {
    CLASSIC(
        id = "classic",
        title = "Classic Opening (Italian / Sicilian Live Game)",
        pill = "Classic",
        description =
            "Full 32-piece game against the alpha-beta engine. The guided opening is the Italian " +
                "Game (Giuoco Pianissimo) or the Sicilian Najdorf; leave it at any move and the " +
                "engine answers.",
        startFen = INITIAL_FEN,
        scriptedLine = listOf("e4", "e5", "Nf3", "Nc6", "Bc4", "Bc5", "c3", "Nf6", "d3", "d6", "O-O", "O-O"),
    ),
    OPERA_MATE_IN_2(
        id = "opera_mate_in_2",
        title = "Opera House Mate-in-2 (Morphy 1858)",
        pill = "Mate-in-2",
        description =
            "Paul Morphy against the Duke of Brunswick and Count Isouard, Paris 1858. White " +
                "sacrifices the queen on b8 to open the d-file and mates with the rook.",
        startFen = "4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4 w k - 0 16",
        scriptedLine = listOf("Qb8+", "Nxb8", "Rd8#"),
    ),
    LUCENA(
        id = "lucena",
        title = "Endgame Lucena Study",
        pill = "Endgame",
        description =
            "Rook and pawn against rook. White checks the king away, lifts the rook to the " +
                "fourth rank and builds a bridge so the b-pawn promotes.",
        startFen = "1K1k4/1P6/8/8/8/8/r7/2R5 w - - 0 1",
        scriptedLine =
            listOf(
                "Rd1+", "Ke7", "Rd4", "Ra1", "Kc7", "Rc1+", "Kb6", "Rb1+", "Kc6", "Rc1+",
                "Kb5", "Rb1+", "Rb4", "Rxb4+", "Kxb4", "Kd7", "b8=Q",
            ),
    );

    companion object {
        fun fromId(id: String): ChessScenario? = values().firstOrNull { it.id == id }
    }
}

/** Morphy v Duke of Brunswick and Count Isouard, Paris 1858: the Auto-Play Grandmaster Demo. */
val OPERA_GAME_MOVES: List<String> =
    listOf(
        "e4", "e5", "Nf3", "d6", "d4", "Bg4", "dxe5", "Bxf3", "Qxf3", "dxe5",
        "Bc4", "Nf6", "Qb3", "Qe7", "Nc3", "c6", "Bg5", "b5", "Nxb5", "cxb5",
        "Bxb5+", "Nbd7", "O-O-O", "Rd8", "Rxd7", "Rxd7", "Rd1", "Qe6", "Bxd7+", "Nxd7",
        "Qb8+", "Nxb8", "Rd8#",
    )

/** Open Sicilian, Najdorf: the second guided opening of the Classic scenario. */
val SICILIAN_NAJDORF_MOVES: List<String> =
    listOf("e4", "c5", "Nf3", "d6", "d4", "cxd4", "Nxd4", "Nf6", "Nc3", "a6")

/** The guided openings of the Classic scenario: the line the guided moves and replies follow. */
enum class ClassicOpening(val id: String, val label: String, val line: List<String>) {
    ITALIAN("italian", "Italian Game", ChessScenario.CLASSIC.scriptedLine),
    SICILIAN("sicilian", "Sicilian Najdorf", SICILIAN_NAJDORF_MOVES);

    fun next(): ClassicOpening = values()[(ordinal + 1) % values().size]
}

// ------------------------------------------------------------------------ game

data class MoveRecord(
    val move: ChessMove,
    val san: String,
    val moveNumber: Int,
    val color: PieceColor,
    val fenAfter: String,
    /** Static evaluation after the move, White's point of view. */
    val evalAfterCp: Int,
)

/**
 * A piece with a stable identity. The id is assigned when a game starts and follows the piece
 * through moves, castling, promotion and capture, so the 3D stage can animate one entity per id.
 * [square] is -1 once the piece is captured; [capturedIndex] is then its slot in its colour's tray.
 */
data class TrackedPiece(val id: Int, val piece: Piece, val square: Int, val capturedIndex: Int) {
    val isCaptured: Boolean
        get() = square < 0
}

/** Mutable game on top of immutable positions: history, captured pieces, undo, PGN, identities. */
class ChessGame(initialScenario: ChessScenario = ChessScenario.CLASSIC) {
    var scenario: ChessScenario = initialScenario
        private set

    var startPosition: ChessPosition = ChessPosition.fromFen(initialScenario.startFen)
        private set

    var position: ChessPosition = startPosition
        private set

    private class UndoState(
        val position: ChessPosition,
        val squareIds: IntArray,
        val pieces: List<Piece>,
        val capturedCount: Int,
    )

    private val records = ArrayList<MoveRecord>()
    private val undoStack = ArrayList<UndoState>()
    private val positionKeys = ArrayList<String>()
    private var squareIds = IntArray(64) { -1 }
    private val piecesById = ArrayList<Piece>()
    private val capturedIds = ArrayList<Int>()

    init {
        startFrom(startPosition)
    }

    val history: List<MoveRecord>
        get() = records.toList()

    val moveCount: Int
        get() = records.size

    val lastMove: ChessMove?
        get() = records.lastOrNull()?.move

    val lastRecord: MoveRecord?
        get() = records.lastOrNull()

    fun sanList(): List<String> = records.map { it.san }

    /** Restarts the given scenario (or the current one). */
    fun reset(newScenario: ChessScenario = scenario) {
        scenario = newScenario
        startFrom(ChessPosition.fromFen(newScenario.startFen))
    }

    /** Starts from an arbitrary FEN while keeping the current scenario label. */
    fun resetToFen(fen: String) {
        startFrom(ChessPosition.fromFen(fen))
    }

    private fun startFrom(start: ChessPosition) {
        startPosition = start
        position = start
        records.clear()
        undoStack.clear()
        positionKeys.clear()
        positionKeys.add(start.repetitionKey())
        piecesById.clear()
        capturedIds.clear()
        squareIds = IntArray(64) { -1 }
        for (sq in 0 until 64) {
            val p = start.pieceAt(sq) ?: continue
            squareIds[sq] = piecesById.size
            piecesById.add(p)
        }
    }

    /** Plays a move if it is legal in the current position. Returns false otherwise. */
    fun play(move: ChessMove): Boolean {
        val before = position
        val legal =
            before.legalMoves().firstOrNull {
                it.from == move.from && it.to == move.to && it.promotion == move.promotion
            } ?: return false
        val san = before.toSan(legal)
        undoStack.add(UndoState(before, squareIds.copyOf(), ArrayList(piecesById), capturedIds.size))

        val moverId = squareIds[legal.from]
        if (legal.captured != null) {
            val victimSquare =
                if (legal.isEnPassant) Squares.index(Squares.file(legal.to), Squares.rank(legal.from)) else legal.to
            val victimId = squareIds[victimSquare]
            if (victimId >= 0) capturedIds.add(victimId)
            squareIds[victimSquare] = -1
        }
        squareIds[legal.from] = -1
        squareIds[legal.to] = moverId
        if (legal.isCastle) {
            val base = legal.from - 4
            if (legal.isCastleKingSide) {
                squareIds[base + 5] = squareIds[base + 7]
                squareIds[base + 7] = -1
            } else {
                squareIds[base + 3] = squareIds[base]
                squareIds[base] = -1
            }
        }
        if (legal.promotion != null && moverId >= 0) {
            piecesById[moverId] = Piece.of(legal.promotion, legal.piece.color)
        }

        position = before.makeMove(legal)
        records.add(
            MoveRecord(
                move = legal,
                san = san,
                moveNumber = before.fullmoveNumber,
                color = before.sideToMove,
                fenAfter = position.toFen(),
                evalAfterCp = position.evaluate().totalCp,
            )
        )
        positionKeys.add(position.repetitionKey())
        return true
    }

    fun play(from: Int, to: Int): Boolean {
        val move = position.findMove(from, to) ?: return false
        return play(move)
    }

    fun playSan(san: String): Boolean {
        val move = position.parseSan(san) ?: return false
        return play(move)
    }

    /** Plays a list of SAN moves and returns how many were accepted before the first failure. */
    fun playLine(sans: List<String>): Int {
        var played = 0
        for (san in sans) {
            if (!playSan(san)) break
            played++
        }
        return played
    }

    /** Takes back the last move. Returns false when there is nothing to undo. */
    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        val state = undoStack.removeAt(undoStack.size - 1)
        position = state.position
        squareIds = state.squareIds
        piecesById.clear()
        piecesById.addAll(state.pieces)
        while (capturedIds.size > state.capturedCount) capturedIds.removeAt(capturedIds.size - 1)
        records.removeAt(records.size - 1)
        positionKeys.removeAt(positionKeys.size - 1)
        return true
    }

    /** Captured pieces of the given colour, in the order they were taken. */
    fun capturedPieces(color: PieceColor): List<Piece> =
        capturedIds.map { piecesById[it] }.filter { it.color == color }

    /** Identity of the piece standing on a square, or -1 for an empty square. */
    fun pieceIdAt(square: Int): Int = squareIds[square]

    /** Every piece of the game, on the board or in a tray, indexed by its stable id. */
    fun trackedPieces(): List<TrackedPiece> {
        val squareOfId = IntArray(piecesById.size) { -1 }
        for (sq in 0 until 64) {
            val id = squareIds[sq]
            if (id >= 0) squareOfId[id] = sq
        }
        val trayIndex = IntArray(piecesById.size) { -1 }
        var whiteTaken = 0
        var blackTaken = 0
        for (id in capturedIds) {
            trayIndex[id] = if (piecesById[id].color == PieceColor.WHITE) whiteTaken++ else blackTaken++
        }
        return piecesById.indices.map { TrackedPiece(it, piecesById[it], squareOfId[it], trayIndex[it]) }
    }

    fun isThreefoldRepetition(): Boolean {
        val current = positionKeys.last()
        return positionKeys.count { it == current } >= 3
    }

    /** Position status plus threefold repetition, which needs the game history. */
    fun status(): GameStatus {
        val status = position.status()
        val live = status == GameStatus.ONGOING || status == GameStatus.CHECK
        return if (live && isThreefoldRepetition()) GameStatus.DRAW else status
    }

    val isOver: Boolean
        get() = status().let { it == GameStatus.CHECKMATE || it == GameStatus.STALEMATE || it == GameStatus.DRAW }

    /** PGN result marker: 1-0, 0-1, 1/2-1/2 or * while the game is running. */
    fun result(): String =
        when (status()) {
            GameStatus.CHECKMATE -> if (position.sideToMove == PieceColor.WHITE) "0-1" else "1-0"
            GameStatus.STALEMATE, GameStatus.DRAW -> "1/2-1/2"
            else -> "*"
        }

    /** One-line state for the UI, for example "Checkmate. White wins". */
    fun statusLine(): String =
        when (status()) {
            GameStatus.CHECKMATE -> "Checkmate. ${position.sideToMove.opposite.label} wins"
            GameStatus.STALEMATE -> "Stalemate. Draw"
            GameStatus.DRAW -> "Draw"
            GameStatus.CHECK -> "${position.sideToMove.label} to move, in check"
            GameStatus.ONGOING -> "${position.sideToMove.label} to move"
        }

    /** Numbered SAN movetext with the result marker, for example "1. f3 e5 2. g4 Qh4# 0-1". */
    fun pgn(): String {
        val sb = StringBuilder()
        for ((i, record) in records.withIndex()) {
            if (record.color == PieceColor.WHITE) {
                sb.append(record.moveNumber).append(". ")
            } else if (i == 0) {
                sb.append(record.moveNumber).append("... ")
            }
            sb.append(record.san).append(' ')
        }
        sb.append(result())
        return sb.toString()
    }

    /** Material balance in centipawns, White's point of view. */
    fun materialBalanceCp(): Int = position.evaluate().materialCp
}

// ------------------------------------------------------- guided lines and hints

/** True while the played moves are a prefix of [line]. An empty history follows every line. */
fun ChessGame.followsLine(line: List<String>): Boolean {
    val played = sanList()
    if (played.size > line.size) return false
    for (i in played.indices) {
        if (ChessPosition.normalizeSan(played[i]) != ChessPosition.normalizeSan(line[i])) return false
    }
    return true
}

/** Next move of [line] while the game still follows it and that move is legal here, else null. */
fun ChessGame.nextLineMove(line: List<String>): ChessMove? {
    if (isOver || moveCount >= line.size || !followsLine(line)) return null
    return position.parseSan(line[moveCount])
}

/** Scores one given move: plays it, searches the reply and returns the score for the mover. */
fun ChessAi.searchMove(position: ChessPosition, move: ChessMove, depth: Int): SearchResult {
    val legal =
        position.legalMoves().firstOrNull {
            it.from == move.from && it.to == move.to && it.promotion == move.promotion
        } ?: return findBestMove(position, depth)
    val searchDepth = depth.coerceAtLeast(1)
    val reply = findBestMove(position.makeMove(legal), (searchDepth - 1).coerceAtLeast(1))
    var score = -reply.scoreCp
    // The reply search counted plies from one move later, so mate scores move one ply closer.
    if (score >= MATE_THRESHOLD) score -= 1 else if (score <= -MATE_THRESHOLD) score += 1
    return SearchResult(
        bestMove = legal,
        scoreCp = score,
        depth = searchDepth,
        nodes = reply.nodes + 1,
        principalVariation = listOf(legal) + reply.principalVariation,
        sideToMove = position.sideToMove,
    )
}

/**
 * The search behind every engine move, hint and analysis of the game store: the [preferred]
 * move with its score when given (a guided move, so the hint agrees with what "Next Puzzle
 * Move" plays), else the plain best move.
 */
fun ChessAi.hintFor(position: ChessPosition, preferred: ChessMove?, depth: Int): SearchResult =
    if (preferred != null) searchMove(position, preferred, depth) else findBestMove(position, depth)

// ------------------------------------------------------------ evaluation text

/** Text and geometry of the evaluation bar. All scores are centipawns from White's side. */
object EvalFormat {
    /** The bar is full at this many centipawns for either side. */
    const val BAR_CLAMP_CP = 1000

    /** "+1.35", "-0.40", "0.00", "M2" (White mates in two), "-M3", "#" (mate on the board). */
    fun text(whiteCp: Int): String {
        val magnitude = abs(whiteCp)
        if (magnitude >= ChessAi.MATE_THRESHOLD) {
            val moves = (ChessAi.MATE_SCORE - magnitude + 1) / 2
            val sign = if (whiteCp < 0) "-" else ""
            return if (moves <= 0) "$sign#" else "${sign}M$moves"
        }
        if (whiteCp == 0) return "0.00"
        val sign = if (whiteCp > 0) "+" else "-"
        val cents = magnitude % 100
        return "$sign${magnitude / 100}.${if (cents < 10) "0" else ""}$cents"
    }

    /** White's share of the evaluation bar in 0..1 (0.5 is equal). */
    fun whiteShare(whiteCp: Int): Float {
        val clamped = max(-BAR_CLAMP_CP, min(BAR_CLAMP_CP, whiteCp))
        return 0.5f + clamped / (2f * BAR_CLAMP_CP)
    }

    /** Plain-language verdict with the same thresholds as the coach backend. */
    fun verdict(whiteCp: Int): String {
        val magnitude = abs(whiteCp)
        val side = if (whiteCp >= 0) "White" else "Black"
        if (magnitude >= ChessAi.MATE_THRESHOLD) {
            val moves = (ChessAi.MATE_SCORE - magnitude + 1) / 2
            return if (moves <= 0) "Checkmate, $side wins" else "Forced mate in $moves for $side"
        }
        return when {
            magnitude < 30 -> "Equal position"
            magnitude < 100 -> "Slight advantage for $side"
            magnitude < 300 -> "Clear advantage for $side"
            else -> "Decisive advantage for $side"
        }
    }
}

// ----------------------------------------------------------------- board themes

/**
 * Board themes shared by the 2D board and the 3D stage. Colours are opaque ARGB ints; metallic
 * and roughness feed the PBR materials; [glow] is the emissive share of the base colour.
 */
enum class BoardTheme(
    val id: String,
    val displayName: String,
    val description: String,
    val lightTile: Int,
    val darkTile: Int,
    val frame: Int,
    val accent: Int,
    val whitePiece: Int,
    val blackPiece: Int,
    val tileMetallic: Float,
    val tileRoughness: Float,
    val pieceMetallic: Float,
    val pieceRoughness: Float,
    val glow: Float,
) {
    WALNUT_IVORY(
        id = "walnut",
        displayName = "Walnut & Ivory",
        description = "Classic tournament set: ivory marble and walnut squares in a mahogany frame.",
        lightTile = 0xFFEFE2C8.toInt(),
        darkTile = 0xFF7A4B2A.toInt(),
        frame = 0xFF4E2616.toInt(),
        accent = 0xFFC9A24B.toInt(),
        whitePiece = 0xFFF7EFDD.toInt(),
        blackPiece = 0xFF2B1D17.toInt(),
        tileMetallic = 0.05f,
        tileRoughness = 0.42f,
        pieceMetallic = 0.12f,
        pieceRoughness = 0.30f,
        glow = 0.22f,
    ),
    OBSIDIAN_GOLD(
        id = "obsidian",
        displayName = "Obsidian & Gold",
        description = "Luxury set: polished obsidian glass against brushed metallic gold.",
        lightTile = 0xFFD4AF37.toInt(),
        darkTile = 0xFF16181F.toInt(),
        frame = 0xFF0C0D12.toInt(),
        accent = 0xFFFFD866.toInt(),
        whitePiece = 0xFFF3D68A.toInt(),
        blackPiece = 0xFF4A5062.toInt(),
        tileMetallic = 0.85f,
        tileRoughness = 0.20f,
        pieceMetallic = 0.90f,
        pieceRoughness = 0.16f,
        glow = 0.24f,
    ),
    CYBER_NEON(
        id = "neon",
        displayName = "Cyber Neon",
        description = "Holographic spatial set: dark slate squares, glowing cyan and magenta pieces.",
        lightTile = 0xFF22D3EE.toInt(),
        darkTile = 0xFF12213A.toInt(),
        frame = 0xFF0A1424.toInt(),
        accent = 0xFF7DF9FF.toInt(),
        whitePiece = 0xFFDDFBFF.toInt(),
        blackPiece = 0xFFD946EF.toInt(),
        tileMetallic = 0.30f,
        tileRoughness = 0.28f,
        pieceMetallic = 0.35f,
        pieceRoughness = 0.22f,
        glow = 0.55f,
    );

    /** Next theme in the cycle used by the theme buttons. */
    fun next(): BoardTheme = values()[(ordinal + 1) % values().size]

    companion object {
        fun fromId(id: String): BoardTheme? = values().firstOrNull { it.id == id }

        /** Colour channels of an ARGB int as floats in 0..1. */
        fun red(argb: Int): Float = ((argb shr 16) and 0xFF) / 255f

        fun green(argb: Int): Float = ((argb shr 8) and 0xFF) / 255f

        fun blue(argb: Int): Float = (argb and 0xFF) / 255f
    }
}
