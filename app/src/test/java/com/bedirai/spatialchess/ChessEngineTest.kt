package com.bedirai.spatialchess

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ChessEngineTest {

    private val operaFen = "4kb1r/p2n1ppp/4q3/4p1B1/4P3/1Q6/PPP2PPP/2KR4 w k - 0 16"
    private val lucenaFen = "1K1k4/1P6/8/8/8/8/r7/2R5 w - - 0 1"
    private val kiwipeteFen = "r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq - 0 1"
    private val castleFen = "r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1"

    private fun pos(fen: String) = ChessPosition.fromFen(fen)

    private fun sq(name: String): Int = Squares.parse(name).also { assertTrue("bad square $name", it >= 0) }

    private fun perft(position: ChessPosition, depth: Int): Long {
        if (depth == 0) return 1
        var nodes = 0L
        for (m in position.legalMoves()) nodes += perft(position.makeMove(m), depth - 1)
        return nodes
    }

    private fun sans(position: ChessPosition): Set<String> = position.legalMoves().map { position.toSan(it) }.toSet()

    /** Independent full-width minimax with static leaves, used to cross-check the engine search. */
    private fun plainMinimax(position: ChessPosition, depth: Int, ply: Int): Int {
        val moves = position.legalMoves()
        if (moves.isEmpty()) return if (position.isInCheck()) -(ChessAi.MATE_SCORE - ply) else 0
        if (ply > 0 && (position.isFiftyMoveDraw() || position.isInsufficientMaterial())) return 0
        if (depth == 0) {
            val white = position.evaluate().totalCp
            return if (position.sideToMove == PieceColor.WHITE) white else -white
        }
        var best = Int.MIN_VALUE
        for (m in moves) {
            val score = -plainMinimax(position.makeMove(m), depth - 1, ply + 1)
            if (score > best) best = score
        }
        return best
    }

    /** Swaps the colours and flips the board top to bottom. */
    private fun mirrorFen(fen: String): String {
        val p = fen.split(" ")
        val swapCase = { c: Char -> if (c.isUpperCase()) c.lowercaseChar() else c.uppercaseChar() }
        val rows =
            p[0].split("/").reversed().joinToString("/") { row ->
                row.map { c -> if (c.isLetter()) swapCase(c) else c }.joinToString("")
            }
        val side = if (p[1] == "w") "b" else "w"
        val castling =
            if (p[2] == "-") "-" else p[2].map(swapCase).sortedBy { "KQkq".indexOf(it) }.joinToString("")
        val ep = if (p[3] == "-") "-" else "${p[3][0]}${'1' + ('8' - p[3][1])}"
        return "$rows $side $castling $ep ${p[4]} ${p[5]}"
    }

    // ------------------------------------------------------- move generation

    @Test
    fun initialPositionHasExactlyTwentyLegalMoves() {
        val start = ChessPosition.initial()
        assertEquals(20, start.legalMoves().size)
        assertEquals(16, start.legalMoves().count { it.piece.type == PieceType.PAWN })
        assertEquals(4, start.legalMoves().count { it.piece.type == PieceType.KNIGHT })
        assertEquals(8, start.legalMoves().count { it.isDoublePush })
        assertEquals(PieceColor.WHITE, start.sideToMove)
        assertEquals(GameStatus.ONGOING, start.status())
    }

    @Test
    fun perftFromInitialPositionMatchesKnownNodeCounts() {
        val start = ChessPosition.initial()
        assertEquals(20L, perft(start, 1))
        assertEquals(400L, perft(start, 2))
        assertEquals(8902L, perft(start, 3))
        assertEquals(197281L, perft(start, 4))
    }

    @Test
    fun perftKiwipeteCoversCastlingEnPassantPinsAndChecks() {
        val kiwipete = pos(kiwipeteFen)
        assertEquals(48L, perft(kiwipete, 1))
        assertEquals(2039L, perft(kiwipete, 2))
        assertEquals(97862L, perft(kiwipete, 3))
    }

    @Test
    fun perftRookEndgameCoversEnPassantDiscoveredChecks() {
        // Chess Programming Wiki "position 3": en passant captures that expose the own king.
        val endgame = pos("8/2p5/3p4/KP5r/1R3p1k/8/4P1P1/8 w - - 0 1")
        assertEquals(14L, perft(endgame, 1))
        assertEquals(191L, perft(endgame, 2))
        assertEquals(2812L, perft(endgame, 3))
        assertEquals(43238L, perft(endgame, 4))
    }

    @Test
    fun squareAttackQueriesSeeEveryPieceType() {
        val start = ChessPosition.initial()
        assertTrue(start.isSquareAttacked(sq("f3"), PieceColor.WHITE)) // knight g1, pawns e2 and g2
        assertTrue(start.isSquareAttacked(sq("a3"), PieceColor.WHITE)) // knight b1, pawn b2
        assertFalse(start.isSquareAttacked(sq("e4"), PieceColor.WHITE))
        assertFalse(start.isSquareAttacked(sq("e4"), PieceColor.BLACK))
        assertTrue(start.isSquareAttacked(sq("d6"), PieceColor.BLACK))
        val open = pos("4k3/8/8/8/3Q4/8/8/R3K2B w - - 0 1")
        assertTrue(open.isSquareAttacked(sq("d8"), PieceColor.WHITE)) // queen file
        assertTrue(open.isSquareAttacked(sq("g7"), PieceColor.WHITE)) // queen diagonal
        assertTrue(open.isSquareAttacked(sq("a7"), PieceColor.WHITE)) // rook file
        assertTrue(open.isSquareAttacked(sq("f3"), PieceColor.WHITE)) // bishop h1
        assertTrue(open.isSquareAttacked(sq("c6"), PieceColor.WHITE)) // bishop long diagonal
        assertTrue(open.isSquareAttacked(sq("f1"), PieceColor.WHITE)) // king e1 only
        assertFalse(open.isSquareAttacked(sq("b5"), PieceColor.WHITE))
        assertFalse(open.isSquareAttacked(sq("h2"), PieceColor.WHITE)) // rook is blocked by its own king
        // Sliders stop at the first piece in the way.
        val blocked = pos("4k3/8/8/8/8/8/P7/R3K3 w - - 0 1")
        assertTrue(blocked.isSquareAttacked(sq("a2"), PieceColor.WHITE))
        assertFalse(blocked.isSquareAttacked(sq("a3"), PieceColor.WHITE))
        assertTrue(blocked.isSquareAttacked(sq("b3"), PieceColor.WHITE)) // pawn attacks forward diagonally
        assertFalse(blocked.isSquareAttacked(sq("b1"), PieceColor.BLACK))
        assertTrue(open.isSquareAttacked(sq("d7"), PieceColor.BLACK)) // king e8
        assertFalse(open.isSquareAttacked(sq("d6"), PieceColor.BLACK))
    }

    // ------------------------------------------------------------------- FEN

    @Test
    fun fenRoundTripsExactly() {
        val fens =
            listOf(
                INITIAL_FEN,
                operaFen,
                lucenaFen,
                kiwipeteFen,
                "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1",
                "8/8/8/8/8/8/8/K6k b - - 37 91",
            )
        for (fen in fens) assertEquals(fen, pos(fen).toFen())
        assertEquals(INITIAL_FEN, ChessPosition.initial().toFen())
        assertEquals(ChessScenario.OPERA_MATE_IN_2.startFen, operaFen)
        assertEquals(ChessScenario.LUCENA.startFen, lucenaFen)

        val opera = pos(operaFen)
        assertEquals(Piece(PieceType.QUEEN, PieceColor.WHITE), opera.pieceAt("b3"))
        assertEquals(Piece(PieceType.KING, PieceColor.BLACK), opera.pieceAt("e8"))
        assertEquals(Piece(PieceType.BISHOP, PieceColor.WHITE), opera.pieceAt(6, 4))
        assertNull(opera.pieceAt("d8"))
        assertEquals(CastlingRights(false, false, true, false), opera.castling)
        assertEquals(16, opera.fullmoveNumber)
        assertEquals(sq("c1"), opera.kingSquare(PieceColor.WHITE))
    }

    @Test
    fun malformedFenIsRejected() {
        val bad =
            listOf(
                "",
                "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP w KQkq - 0 1",
                "rnbqkbnr/pppppppp/9/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
                "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNX w KQkq - 0 1",
                "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR x KQkq - 0 1",
                "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq z9 0 1",
            )
        for (fen in bad) {
            try {
                ChessPosition.fromFen(fen)
                fail("FEN should be rejected: '$fen'")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun pieceGlyphsAndLettersAreDistinct() {
        val all = PieceColor.values().flatMap { c -> PieceType.values().map { t -> Piece.of(t, c) } }
        assertEquals(12, all.map { it.glyph }.toSet().size)
        assertEquals(12, all.map { it.fenChar }.toSet().size)
        assertEquals("\u2654", Piece.of(PieceType.KING, PieceColor.WHITE).glyph)
        assertEquals("\u265F", Piece.of(PieceType.PAWN, PieceColor.BLACK).glyph)
        assertEquals('N', Piece.of(PieceType.KNIGHT, PieceColor.WHITE).fenChar)
        assertEquals('q', Piece.of(PieceType.QUEEN, PieceColor.BLACK).fenChar)
        for (p in all) assertEquals(p, Piece.fromFenChar(p.fenChar))
        assertNull(Piece.fromFenChar('x'))
        assertEquals("e4", Squares.name(sq("e4")))
        assertEquals(0, sq("a1"))
        assertEquals(63, sq("h8"))
        assertEquals(-1, Squares.parse("i9"))
    }

    // ----------------------------------------------------------------- pawns

    @Test
    fun doublePushSetsEnPassantSquareAndEnPassantCaptureRemovesThePawn() {
        val game = ChessGame()
        assertTrue(game.playSan("e4"))
        assertEquals(sq("e3"), game.position.enPassantSquare)
        assertEquals("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1", game.position.toFen())
        assertTrue(game.lastMove!!.isDoublePush)
        assertTrue(game.playSan("a6"))
        assertEquals(-1, game.position.enPassantSquare)
        assertTrue(game.playSan("e5"))
        assertTrue(game.playSan("d5"))
        assertEquals(sq("d6"), game.position.enPassantSquare)

        val capture = game.position.parseSan("exd6")
        assertNotNull(capture)
        assertTrue(capture!!.isEnPassant)
        assertEquals(Piece(PieceType.PAWN, PieceColor.BLACK), capture.captured)
        assertEquals("e5d6", capture.uci())
        val blackPawnId = game.pieceIdAt(sq("d5"))
        assertTrue(game.play(capture))
        assertNull(game.position.pieceAt("d5"))
        assertNull(game.position.pieceAt("e5"))
        assertEquals(Piece(PieceType.PAWN, PieceColor.WHITE), game.position.pieceAt("d6"))
        assertEquals(listOf(Piece(PieceType.PAWN, PieceColor.BLACK)), game.capturedPieces(PieceColor.BLACK))
        assertTrue(game.trackedPieces()[blackPawnId].isCaptured)
        assertEquals(-1, game.pieceIdAt(sq("d5")))

        // The right to capture en passant lasts for one move only.
        val late = ChessGame()
        assertEquals(6, late.playLine(listOf("e4", "a6", "e5", "d5", "h3", "h6")))
        assertNull(late.position.parseSan("exd6"))
    }

    @Test
    fun pawnPromotionProducesAQueenAndSanEndsWithEqualsQ() {
        val quiet = pos("8/P6k/8/8/8/8/8/K7 w - - 0 1")
        val push = quiet.findMove(sq("a7"), sq("a8"))
        assertNotNull(push)
        assertEquals(PieceType.QUEEN, push!!.promotion)
        assertEquals("a8=Q", quiet.toSan(push))
        assertEquals("a7a8q", push.uci())
        val after = quiet.makeMove(push)
        assertEquals(Piece(PieceType.QUEEN, PieceColor.WHITE), after.pieceAt("a8"))
        assertNull(after.pieceAt("a7"))

        val capturing = pos("1n2k3/P7/8/8/8/8/8/K7 w - - 0 1")
        val take = capturing.findMove(sq("a7"), sq("b8"))
        assertNotNull(take)
        val san = capturing.toSan(take!!)
        assertEquals("axb8=Q+", san)
        assertTrue(san.contains("=Q"))
        assertEquals(take, capturing.parseSan("axb8=Q+"))

        val black = pos("7k/8/8/8/8/8/p7/7K b - - 0 1")
        val blackPush = black.findMove(sq("a2"), sq("a1"))
        assertNotNull(blackPush)
        assertEquals("a1=Q+", black.toSan(blackPush!!))
        assertEquals(Piece(PieceType.QUEEN, PieceColor.BLACK), black.makeMove(blackPush).pieceAt("a1"))
    }

    // -------------------------------------------------------------- castling

    @Test
    fun castlingBothSidesIsGeneratedAndMovesTheRook() {
        val white = pos(castleFen)
        val shortCastle = white.parseSan("O-O")
        val longCastle = white.parseSan("O-O-O")
        assertNotNull(shortCastle)
        assertNotNull(longCastle)
        assertTrue(shortCastle!!.isCastleKingSide)
        assertTrue(longCastle!!.isCastleQueenSide)
        assertEquals("e1g1", shortCastle.uci())
        assertEquals("e1c1", longCastle.uci())
        assertEquals(shortCastle, white.parseSan("0-0"))

        val afterShort = white.makeMove(shortCastle)
        assertEquals(Piece(PieceType.KING, PieceColor.WHITE), afterShort.pieceAt("g1"))
        assertEquals(Piece(PieceType.ROOK, PieceColor.WHITE), afterShort.pieceAt("f1"))
        assertNull(afterShort.pieceAt("e1"))
        assertNull(afterShort.pieceAt("h1"))
        assertEquals("r3k2r/8/8/8/8/8/8/R4RK1 b kq - 1 1", afterShort.toFen())

        val afterLong = white.makeMove(longCastle)
        assertEquals(Piece(PieceType.KING, PieceColor.WHITE), afterLong.pieceAt("c1"))
        assertEquals(Piece(PieceType.ROOK, PieceColor.WHITE), afterLong.pieceAt("d1"))
        assertNull(afterLong.pieceAt("a1"))
        assertEquals("r3k2r/8/8/8/8/8/8/2KR3R b kq - 1 1", afterLong.toFen())

        val black = pos("r3k2r/8/8/8/8/8/8/R3K2R b KQkq - 0 1")
        val blackShort = black.parseSan("O-O")
        val blackLong = black.parseSan("O-O-O")
        assertNotNull(blackShort)
        assertNotNull(blackLong)
        assertEquals("r4rk1/8/8/8/8/8/8/R3K2R w KQ - 1 2", black.makeMove(blackShort!!).toFen())
        assertEquals("2kr3r/8/8/8/8/8/8/R3K2R w KQ - 1 2", black.makeMove(blackLong!!).toFen())
    }

    @Test
    fun castlingIsNotGeneratedThroughCheckOrAfterRightsAreLost() {
        // King in check: no castling at all.
        val inCheck = pos("r3k2r/8/8/8/4R3/8/8/4K3 b kq - 0 1")
        assertTrue(inCheck.isInCheck())
        assertTrue(inCheck.legalMoves().none { it.isCastle })

        // f8 attacked: the king may not pass through it, but queen side is fine.
        val through = pos("r3k2r/8/8/8/5R2/8/8/4K3 b kq - 0 1")
        assertTrue(through.legalMoves().none { it.isCastleKingSide })
        assertTrue(through.legalMoves().any { it.isCastleQueenSide })

        // g8 attacked: the king may not land on it.
        val landing = pos("r3k2r/8/8/8/6R1/8/8/4K3 b kq - 0 1")
        assertTrue(landing.legalMoves().none { it.isCastleKingSide })
        assertTrue(landing.legalMoves().any { it.isCastleQueenSide })

        // b8 attacked: only the rook passes over it, so long castling stays legal.
        val rookPath = pos("r3k2r/8/8/8/1R6/8/8/4K3 b kq - 0 1")
        assertTrue(rookPath.legalMoves().any { it.isCastleQueenSide })
        assertTrue(rookPath.legalMoves().any { it.isCastleKingSide })

        // Pieces in between.
        assertTrue(ChessPosition.initial().legalMoves().none { it.isCastle })

        // No rights in the FEN.
        assertTrue(pos("r3k2r/8/8/8/8/8/8/R3K2R w - - 0 1").legalMoves().none { it.isCastle })

        // Rights are lost for good after the king moves, even if it comes back.
        val kingWalk = ChessGame()
        kingWalk.resetToFen(castleFen)
        assertEquals(4, kingWalk.playLine(listOf("Ke2", "Ke7", "Ke1", "Ke8")))
        assertEquals("r3k2r/8/8/8/8/8/8/R3K2R w - - 4 3", kingWalk.position.toFen())
        assertTrue(kingWalk.position.legalMoves().none { it.isCastle })

        // A rook move loses only that side.
        val rookWalk = ChessGame()
        rookWalk.resetToFen(castleFen)
        assertEquals(4, rookWalk.playLine(listOf("Rg1", "Rg8", "Rh1", "Rh8")))
        assertEquals("Qq", rookWalk.position.castling.toFen())
        assertTrue(rookWalk.position.legalMoves().none { it.isCastleKingSide })
        assertTrue(rookWalk.position.legalMoves().any { it.isCastleQueenSide })

        // A rook captured on its corner loses that right too.
        val capture = pos("r3k2r/8/8/8/8/8/6B1/R3K2R w KQkq - 0 1")
        val takeRook = capture.parseSan("Bxa8")
        assertNotNull(takeRook)
        assertEquals("KQk", capture.makeMove(takeRook!!).castling.toFen())
    }

    // ------------------------------------------------------- checks and pins

    @Test
    fun pinnedPieceCannotLeaveThePinLineAndCheckMustBeAnswered() {
        // The e2 bishop is pinned on the e-file by the e7 rook: it has no legal move.
        val pinned = pos("4k3/4r3/8/8/8/8/4B3/4K3 w - - 0 1")
        assertFalse(pinned.isInCheck())
        assertTrue(pinned.pseudoLegalMoves().any { it.from == sq("e2") })
        assertTrue(pinned.legalMovesFrom(sq("e2")).isEmpty())

        // A rook pinned on the file can still slide along it, including capturing the pinner.
        val rookPin = pos("4k3/4r3/8/8/8/8/4R3/4K3 w - - 0 1")
        assertEquals(setOf("e3", "e4", "e5", "e6", "e7"), rookPin.legalMovesFrom(sq("e2")).map { Squares.name(it.to) }.toSet())

        // Rook check on the back rank: step off the rank or block on d1, nothing else.
        val check = pos("4k3/8/8/3R4/8/8/8/r3K3 w - - 0 1")
        assertTrue(check.isInCheck())
        assertEquals(GameStatus.CHECK, check.status())
        assertEquals(setOf("Kd2", "Ke2", "Kf2", "Rd1"), sans(check))
        for (m in check.legalMoves()) assertFalse(check.makeMove(m).isInCheck(PieceColor.WHITE))

        // No legal move ever leaves the mover's king attacked.
        val kiwipete = pos(kiwipeteFen)
        for (m in kiwipete.legalMoves()) assertFalse(kiwipete.makeMove(m).isInCheck(PieceColor.WHITE))
    }

    @Test
    fun foolsMateIsCheckmateWithSanQh4Mate() {
        val game = ChessGame()
        assertEquals(3, game.playLine(listOf("f3", "e5", "g4")))
        val mate = game.position.parseSan("Qh4")
        assertNotNull(mate)
        assertEquals("Qh4#", game.position.toSan(mate!!))
        assertTrue(game.play(mate))
        assertTrue(game.position.isCheckmate())
        assertFalse(game.position.isStalemate())
        assertTrue(game.position.isInCheck())
        assertTrue(game.position.legalMoves().isEmpty())
        assertEquals(GameStatus.CHECKMATE, game.status())
        assertEquals("0-1", game.result())
        assertEquals("1. f3 e5 2. g4 Qh4# 0-1", game.pgn())
        assertEquals("Checkmate. Black wins", game.statusLine())
        assertTrue(game.isOver)
        assertFalse(game.playSan("Kf2"))
    }

    @Test
    fun stalematePositionIsStalemateAndNotCheckmate() {
        val stale = pos("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1")
        assertFalse(stale.isInCheck())
        assertTrue(stale.legalMoves().isEmpty())
        assertTrue(stale.isStalemate())
        assertFalse(stale.isCheckmate())
        assertEquals(GameStatus.STALEMATE, stale.status())
        assertTrue(stale.isDraw())
        val game = ChessGame()
        game.resetToFen("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1")
        assertEquals("1/2-1/2", game.result())
        // With White to move the same placement is an ordinary position.
        assertEquals(GameStatus.ONGOING, pos("7k/5Q2/6K1/8/8/8/8/8 w - - 0 1").status())
    }

    @Test
    fun drawsByMaterialFiftyMovesAndRepetitionAreDetected() {
        assertTrue(pos("8/8/4k3/8/8/3K4/8/8 w - - 0 1").isInsufficientMaterial())
        assertTrue(pos("8/8/4k3/8/8/3KB3/8/8 w - - 0 1").isInsufficientMaterial())
        assertTrue(pos("8/8/4k3/8/8/3KN3/8/8 w - - 0 1").isInsufficientMaterial())
        assertTrue(pos("5b2/8/4k3/8/8/3K4/8/2B5 w - - 0 1").isInsufficientMaterial()) // both dark
        assertFalse(pos("2b5/8/4k3/8/8/3K4/8/2B5 w - - 0 1").isInsufficientMaterial()) // opposite colours
        assertFalse(pos("8/8/4k3/8/8/3KP3/8/8 w - - 0 1").isInsufficientMaterial())
        assertFalse(pos("8/8/4k3/8/8/3KR3/8/8 w - - 0 1").isInsufficientMaterial())
        assertFalse(pos("8/8/4k3/8/8/3KNN2/8/8 w - - 0 1").isInsufficientMaterial())
        assertFalse(ChessPosition.initial().isInsufficientMaterial())
        assertEquals(GameStatus.DRAW, pos("8/8/4k3/8/8/3KB3/8/8 w - - 0 1").status())

        assertEquals(GameStatus.DRAW, pos("4k3/8/8/8/8/8/8/R3K3 w - - 100 80").status())
        val almost = pos("4k3/8/8/8/8/8/8/R3K3 w - - 99 80")
        assertFalse(almost.isFiftyMoveDraw())
        assertEquals(GameStatus.ONGOING, almost.status())
        assertTrue(almost.makeMove(almost.parseSan("Ra2")!!).isFiftyMoveDraw())
        // A pawn move or a capture resets the clock.
        val reset = pos("4k3/8/8/8/8/8/4P3/R3K3 w - - 99 80")
        assertEquals(0, reset.makeMove(reset.parseSan("e3")!!).halfmoveClock)

        val game = ChessGame()
        assertEquals(8, game.playLine(listOf("Nf3", "Nf6", "Ng1", "Ng8", "Nf3", "Nf6", "Ng1", "Ng8")))
        assertTrue(game.isThreefoldRepetition())
        assertEquals(GameStatus.DRAW, game.status())
        assertEquals("1/2-1/2", game.result())
        assertTrue(game.undo())
        assertFalse(game.isThreefoldRepetition())
        assertEquals(GameStatus.ONGOING, game.status())
    }

    // ------------------------------------------------------------------- SAN

    @Test
    fun sanDisambiguatesByFileRankOrBoth() {
        val knights = pos("4k3/8/8/8/8/8/8/1N2KN2 w - - 0 1")
        assertEquals("Nbd2", knights.toSan(knights.findMove(sq("b1"), sq("d2"))!!))
        assertEquals("Nfd2", knights.toSan(knights.findMove(sq("f1"), sq("d2"))!!))
        assertEquals("Na3", knights.toSan(knights.findMove(sq("b1"), sq("a3"))!!))
        assertEquals(sq("f1"), knights.parseSan("Nfd2")!!.from)

        val rooks = pos("4k3/8/8/R7/8/8/8/R3K3 w - - 0 1")
        assertEquals("R1a3", rooks.toSan(rooks.findMove(sq("a1"), sq("a3"))!!))
        assertEquals("R5a3", rooks.toSan(rooks.findMove(sq("a5"), sq("a3"))!!))
        assertEquals(sq("a5"), rooks.parseSan("R5a3")!!.from)

        val queens = pos("8/k7/8/8/4Q2Q/8/K7/7Q w - - 0 1")
        assertEquals("Qh4e1", queens.toSan(queens.findMove(sq("h4"), sq("e1"))!!))
        assertEquals("Qee1", queens.toSan(queens.findMove(sq("e4"), sq("e1"))!!))
        assertEquals("Q1e1", queens.toSan(queens.findMove(sq("h1"), sq("e1"))!!))

        // A pinned knight is not a rival, so no disambiguation is needed.
        val pinnedRival = pos("4k3/8/8/8/8/2N5/8/4K1Nr w - - 0 1")
        assertEquals("Ne2", pinnedRival.toSan(pinnedRival.findMove(sq("c3"), sq("e2"))!!))

        // Pawn captures carry the file of departure.
        val opening = ChessGame()
        assertEquals(3, opening.playLine(listOf("e4", "d5", "exd5")))
        assertEquals("exd5", opening.lastRecord!!.san)
    }

    @Test
    fun parseSanRoundTripsEveryLegalMove() {
        val fens =
            listOf(
                kiwipeteFen,
                operaFen,
                lucenaFen,
                INITIAL_FEN,
                "r1bq1rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2PP1N2/PP3PPP/RNBQ1RK1 w - - 0 7",
            )
        for (fen in fens) {
            val position = pos(fen)
            val seen = HashSet<String>()
            for (m in position.legalMoves()) {
                val san = position.toSan(m)
                assertTrue("duplicate SAN $san in $fen", seen.add(san))
                assertEquals("SAN $san in $fen", m, position.parseSan(san))
                assertEquals("UCI ${m.uci()} in $fen", m, position.findMoveByUci(m.uci()))
            }
        }
        val start = ChessPosition.initial()
        assertNull(start.parseSan("Ke2"))
        assertNull(start.parseSan("e5"))
        assertNull(start.parseSan(""))
        assertNull(start.parseSan("hello"))
        assertEquals(start.parseSan("Nf3"), start.parseSan("g1f3"))
        assertEquals(start.parseSan("e4"), start.parseSan("e4!"))
    }

    // ------------------------------------------------------------ evaluation

    @Test
    fun evaluationIsBalancedSymmetricAndSumsItsParts() {
        val start = ChessPosition.initial().evaluate()
        assertEquals(0, start.totalCp)
        assertEquals(0, start.materialCp)
        assertEquals(0, start.pieceSquareCp)
        assertEquals(0, start.mobilityCp)
        assertEquals(0, start.kingSafetyCp)

        val queenUp = pos("rnb1kbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1").evaluate()
        assertEquals(900, queenUp.materialCp)
        assertTrue("queen up scores ${queenUp.totalCp}", queenUp.totalCp > 800)
        val queenDown = pos("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNB1KBNR w KQkq - 0 1").evaluate()
        assertTrue(queenDown.totalCp < -800)

        assertEquals(100, PieceType.PAWN.valueCp)
        assertEquals(320, PieceType.KNIGHT.valueCp)
        assertEquals(330, PieceType.BISHOP.valueCp)
        assertEquals(500, PieceType.ROOK.valueCp)
        assertEquals(900, PieceType.QUEEN.valueCp)

        val fens =
            listOf(
                operaFen,
                lucenaFen,
                kiwipeteFen,
                "rnbqkbnr/1pp1pppp/p7/3pP3/8/8/PPPP1PPP/RNBQKBNR w KQkq d6 0 3",
                "r1bq1rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2PP1N2/PP3PPP/RNBQ1RK1 w - - 0 7",
                "8/5pk1/6p1/8/3Q4/8/5PPP/6K1 w - - 0 1",
            )
        for (fen in fens) {
            val e = pos(fen).evaluate()
            assertEquals("parts must sum for $fen", e.totalCp, e.materialCp + e.pieceSquareCp + e.mobilityCp + e.kingSafetyCp)
            val mirrored = pos(mirrorFen(fen)).evaluate()
            assertEquals("mirror total for $fen", -e.totalCp, mirrored.totalCp)
            assertEquals(-e.materialCp, mirrored.materialCp)
            assertEquals(-e.pieceSquareCp, mirrored.pieceSquareCp)
            assertEquals(-e.mobilityCp, mirrored.mobilityCp)
            assertEquals(-e.kingSafetyCp, mirrored.kingSafetyCp)
        }

        // Development is rewarded: a centralised knight beats a knight on the rim.
        val centre = pos("4k3/8/8/8/3N4/8/8/4K3 w - - 0 1").evaluate()
        val rim = pos("4k3/8/8/8/8/8/8/N3K3 w - - 0 1").evaluate()
        assertTrue(centre.pieceSquareCp > rim.pieceSquareCp)
        assertTrue(centre.mobilityCp > rim.mobilityCp)

        // King safety only counts while there is attacking material on the board.
        assertTrue(pos(kiwipeteFen).isEndgame().not())
        assertTrue(pos(lucenaFen).isEndgame())
        assertEquals(0, pos(lucenaFen).evaluate().kingSafetyCp)
        // Black keeps a pawn shield, White's king is bare: king safety must favour Black.
        val exposed = pos("3q1rk1/5ppp/8/8/8/8/8/3Q1RK1 w - - 0 1")
        assertFalse(exposed.isEndgame())
        assertTrue(exposed.evaluate().kingSafetyCp < 0)
        assertTrue(pos(mirrorFen("3q1rk1/5ppp/8/8/8/8/8/3Q1RK1 w - - 0 1")).evaluate().kingSafetyCp > 0)
    }

    // ---------------------------------------------------------------- search

    @Test
    fun operaScenarioEngineFindsQueenSacrificeAndMateInTwo() {
        val scenario = ChessScenario.OPERA_MATE_IN_2
        val start = pos(scenario.startFen)
        val result = ChessAi.findBestMove(start, 3)
        assertNotNull(result.bestMove)
        assertEquals("Qb8+", start.toSan(result.bestMove!!))
        assertTrue("score ${result.scoreCp} must be a mate score", result.isMate)
        assertEquals(ChessAi.MATE_SCORE - 3, result.scoreCp)
        assertEquals(2, result.mateInMoves)
        assertEquals(listOf("Qb8+", "Nxb8", "Rd8#"), ChessAi.lineToSan(start, result.principalVariation))
        assertEquals(3, result.depth)
        assertTrue(result.nodes > 0)
        assertEquals(ChessAi.findBestMove(start, AiLevel.TACTICAL).bestMove, result.bestMove)

        val afterSacrifice = start.makeMove(result.bestMove!!)
        assertTrue(afterSacrifice.isInCheck())
        assertEquals(setOf("Nxb8"), sans(afterSacrifice))
        val afterTake = afterSacrifice.makeMove(afterSacrifice.legalMoves().single())
        val mate = afterTake.parseSan("Rd8#")
        assertNotNull(mate)
        assertEquals("Rd8#", afterTake.toSan(mate!!))
        val end = afterTake.makeMove(mate)
        assertTrue(end.isCheckmate())
        assertEquals(GameStatus.CHECKMATE, end.status())

        // From the position after the sacrifice is accepted, depth 1 is enough to mate.
        val mateInOne = ChessAi.findBestMove(afterTake, AiLevel.CLUB)
        assertEquals("Rd8#", afterTake.toSan(mateInOne.bestMove!!))
        assertEquals(1, mateInOne.mateInMoves)

        // The scripted puzzle line is the same three moves.
        val game = ChessGame(scenario)
        assertEquals(listOf("Qb8+", "Nxb8", "Rd8#"), scenario.scriptedLine)
        assertEquals(3, game.playLine(scenario.scriptedLine))
        assertEquals(GameStatus.CHECKMATE, game.status())
        assertEquals("16. Qb8+ Nxb8 17. Rd8# 1-0", game.pgn())
    }

    @Test
    fun fullOperaGameReplaysToCheckmateThroughTheScenarioPosition() {
        assertEquals(33, OPERA_GAME_MOVES.size)
        val game = ChessGame()
        for ((i, san) in OPERA_GAME_MOVES.withIndex()) {
            assertTrue("ply ${i + 1} $san must be legal in ${game.position.toFen()}", game.playSan(san))
            assertEquals("ply ${i + 1}", san, game.lastRecord!!.san)
            if (i == 29) {
                val scenario = pos(ChessScenario.OPERA_MATE_IN_2.startFen)
                assertEquals(scenario.placementFen(), game.position.placementFen())
                assertEquals(scenario.sideToMove, game.position.sideToMove)
                assertEquals(scenario.castling, game.position.castling)
                assertEquals(scenario.toFen(), game.position.toFen())
            }
        }
        assertEquals(33, game.moveCount)
        assertTrue(game.position.isCheckmate())
        assertEquals(GameStatus.CHECKMATE, game.status())
        assertEquals("1-0", game.result())
        assertTrue(game.pgn().startsWith("1. e4 e5 2. Nf3 d6 3. d4 Bg4 4. dxe5 Bxf3 5. Qxf3 dxe5"))
        assertTrue(game.pgn().endsWith("16. Qb8+ Nxb8 17. Rd8# 1-0"))
        // Six pieces left the board on each side; the last white one is the sacrificed queen.
        assertEquals(6, game.capturedPieces(PieceColor.WHITE).size)
        assertEquals(6, game.capturedPieces(PieceColor.BLACK).size)
        assertEquals(Piece(PieceType.QUEEN, PieceColor.WHITE), game.capturedPieces(PieceColor.WHITE).last())
        assertEquals(Piece(PieceType.ROOK, PieceColor.BLACK), game.capturedPieces(PieceColor.BLACK).last())
        assertEquals(32, game.trackedPieces().size)
        assertEquals(12, game.trackedPieces().count { it.isCaptured })
        assertEquals((0..5).toList(), game.trackedPieces().filter { it.isCaptured && it.piece.color == PieceColor.WHITE }.map { it.capturedIndex }.sorted())
    }

    @Test
    fun alphaBetaCapturesHangingQueenAndMatchesPlainMinimax() {
        val hanging = pos("4k3/8/8/3q4/8/8/8/3RK3 w - - 0 1")
        val best = ChessAi.findBestMove(hanging, 2)
        assertEquals("Rxd5", hanging.toSan(best.bestMove!!))
        assertTrue(best.scoreCp > 300)
        assertEquals(best.scoreCp, best.whiteScoreCp)
        assertEquals("Rxd5", hanging.toSan(ChessAi.findBestMove(hanging, AiLevel.CLUB).bestMove!!))

        val blackToTake = pos("3rk3/8/8/8/8/8/3Q4/7K b - - 0 1")
        val blackBest = ChessAi.findBestMove(blackToTake, 2)
        assertEquals("Rxd2", blackToTake.toSan(blackBest.bestMove!!))
        assertTrue(blackBest.scoreCp > 300)
        assertEquals(-blackBest.scoreCp, blackBest.whiteScoreCp)

        val fens =
            listOf(
                "4k3/8/8/3q4/8/8/8/3RK3 w - - 0 1",
                "r1bqkbnr/pppp1ppp/2n5/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R b KQkq - 3 3",
                operaFen,
                kiwipeteFen,
            )
        var strictlyFewer = 0
        for (fen in fens) {
            val position = pos(fen)
            // Static leaves: compare with the independent minimax written in this test.
            val pruned = ChessAi.findBestMove(position, 2, usePruning = true, quiescencePlies = 0)
            val fullWidth = ChessAi.findBestMove(position, 2, usePruning = false, quiescencePlies = 0)
            assertEquals("minimax score for $fen", plainMinimax(position, 2, 0), pruned.scoreCp)
            assertEquals("pruning flag score for $fen", fullWidth.scoreCp, pruned.scoreCp)
            assertTrue("alpha-beta must not visit more nodes for $fen", pruned.nodes <= fullWidth.nodes)
            if (pruned.nodes < fullWidth.nodes) strictlyFewer++
            assertTrue(position.legalMoves().contains(pruned.bestMove))
        }
        assertTrue("pruning should cut nodes somewhere", strictlyFewer >= 2)

        // The same equivalence holds with the capture quiescence search switched on.
        val depths = listOf(2, 2, 1, 1)
        for ((i, fen) in fens.withIndex()) {
            val position = pos(fen)
            val pruned = ChessAi.findBestMove(position, depths[i])
            val fullWidth = ChessAi.findBestMove(position, depths[i], usePruning = false)
            assertEquals("quiescence score for $fen", fullWidth.scoreCp, pruned.scoreCp)
            assertTrue(pruned.nodes <= fullWidth.nodes)
        }

        // Depth 3 on the small position.
        val deep = ChessAi.findBestMove(hanging, 3, usePruning = true, quiescencePlies = 0)
        assertEquals(plainMinimax(hanging, 3, 0), deep.scoreCp)
    }

    @Test
    fun aiLevelsSearchDeeperAndAlwaysReturnLegalMoves() {
        assertEquals(listOf(1, 2, 3), AiLevel.values().map { it.depth })
        assertEquals(listOf("Club", "Master", "Tactical"), AiLevel.values().map { it.label })
        assertEquals(1, AiLevel.CLUB.depth)
        assertEquals(2, AiLevel.MASTER.depth)
        assertEquals(3, AiLevel.TACTICAL.depth)

        for (scenario in ChessScenario.values()) {
            val position = pos(scenario.startFen)
            var previousNodes = 0
            for (level in AiLevel.values()) {
                val result = ChessAi.findBestMove(position, level)
                assertNotNull("${scenario.id} ${level.label}", result.bestMove)
                assertTrue(position.legalMoves().contains(result.bestMove))
                assertEquals(level.depth, result.depth)
                assertEquals(result.bestMove, result.principalVariation.first())
                assertTrue(result.principalVariation.size <= level.depth)
                assertTrue("deeper search visits more nodes", result.nodes > previousNodes)
                previousNodes = result.nodes
            }
        }

        // Back-rank mate in one is found at the lowest level.
        val backRank = pos("6k1/5ppp/8/8/8/8/8/R3K3 w - - 0 1")
        val mate = ChessAi.findBestMove(backRank, AiLevel.CLUB)
        assertEquals("Ra8#", backRank.toSan(mate.bestMove!!))
        assertEquals(ChessAi.MATE_SCORE - 1, mate.scoreCp)
        assertEquals(1, mate.mateInMoves)

        // A finished game has no move to return.
        val over = pos("7k/5Q2/6K1/8/8/8/8/8 b - - 0 1")
        assertNull(ChessAi.findBestMove(over, 2).bestMove)
        assertEquals(0, ChessAi.findBestMove(over, 2).scoreCp)

        // The engine does not walk into a one-move mate when it can avoid it.
        val defend = pos("6k1/5ppp/8/8/8/8/8/R3K3 b - - 0 1")
        val reply = ChessAi.findBestMove(defend, AiLevel.MASTER)
        val afterReply = defend.makeMove(reply.bestMove!!)
        assertFalse(afterReply.legalMoves().any { afterReply.makeMove(it).isCheckmate() })

        // Engine against itself stays legal for a stretch of an opening.
        val selfPlay = ChessGame()
        repeat(12) {
            val move = ChessAi.findBestMove(selfPlay.position, AiLevel.MASTER).bestMove
            assertNotNull(move)
            assertTrue(selfPlay.play(move!!))
        }
        assertEquals(12, selfPlay.moveCount)
    }

    // ------------------------------------------------------------- scenarios

    @Test
    fun exactlyThreeScenariosWithLegalScriptedLines() {
        val scenarios = ChessScenario.values()
        assertEquals(3, scenarios.size)
        assertEquals(listOf("classic", "opera_mate_in_2", "lucena"), scenarios.map { it.id })
        assertEquals(listOf("Classic", "Mate-in-2", "Endgame"), scenarios.map { it.pill })
        assertEquals("Classic Opening (Italian / Sicilian Live Game)", ChessScenario.CLASSIC.title)
        assertEquals("Opera House Mate-in-2 (Morphy 1858)", ChessScenario.OPERA_MATE_IN_2.title)
        assertEquals("Endgame Lucena Study", ChessScenario.LUCENA.title)
        assertEquals(INITIAL_FEN, ChessScenario.CLASSIC.startFen)
        assertEquals(ChessScenario.LUCENA, ChessScenario.fromId("lucena"))
        assertNull(ChessScenario.fromId("nope"))

        for (scenario in scenarios) {
            assertTrue(scenario.description.isNotBlank())
            assertTrue(scenario.scriptedLine.isNotEmpty())
            val game = ChessGame(scenario)
            assertEquals(scenario.startFen, game.position.toFen())
            assertEquals(PieceColor.WHITE, game.position.sideToMove)
            for (san in scenario.scriptedLine) {
                assertTrue(game.followsLine(scenario.scriptedLine))
                val scripted = game.nextLineMove(scenario.scriptedLine)
                assertNotNull("${scenario.id}: $san must be legal in ${game.position.toFen()}", scripted)
                assertTrue(game.play(scripted!!))
                assertEquals("${scenario.id}: exact SAN", san, game.lastRecord!!.san)
            }
            assertNull(game.nextLineMove(scenario.scriptedLine))
            assertEquals(scenario.scriptedLine, game.sanList())
        }

        // Leaving the guided line switches the guide off; undo brings it back.
        val italianLine = ChessScenario.CLASSIC.scriptedLine
        val classic = ChessGame(ChessScenario.CLASSIC)
        assertEquals("e4", classic.position.toSan(classic.nextLineMove(italianLine)!!))
        assertTrue(classic.playSan("d4"))
        assertFalse(classic.followsLine(italianLine))
        assertNull(classic.nextLineMove(italianLine))
        assertTrue(classic.undo())
        assertEquals("e4", classic.position.toSan(classic.nextLineMove(italianLine)!!))

        // Classic offers both openings of its title as guided lines.
        assertEquals(listOf("Italian Game", "Sicilian Najdorf"), ClassicOpening.values().map { it.label })
        assertEquals(listOf("italian", "sicilian"), ClassicOpening.values().map { it.id })
        assertEquals(italianLine, ClassicOpening.ITALIAN.line)
        assertEquals(SICILIAN_NAJDORF_MOVES, ClassicOpening.SICILIAN.line)
        assertEquals(ClassicOpening.SICILIAN, ClassicOpening.ITALIAN.next())
        assertEquals(ClassicOpening.ITALIAN, ClassicOpening.SICILIAN.next())

        assertEquals(12, ChessScenario.CLASSIC.scriptedLine.size)
        val italian = ChessGame()
        assertEquals(12, italian.playLine(ChessScenario.CLASSIC.scriptedLine))
        assertEquals("r1bq1rk1/ppp2ppp/2np1n2/2b1p3/2B1P3/2PP1N2/PP3PPP/RNBQ1RK1 w - - 2 7", italian.position.toFen())
        val sicilian = ChessGame()
        assertEquals(SICILIAN_NAJDORF_MOVES.size, sicilian.playLine(SICILIAN_NAJDORF_MOVES))
        assertEquals("rnbqkb1r/1p2pppp/p2p1n2/8/3NP3/2N5/PPP2PPP/R1BQKB1R w KQkq - 0 6", sicilian.position.toFen())
    }

    @Test
    fun lucenaScenarioIsLegalWinningAndEndsInPromotion() {
        val scenario = ChessScenario.LUCENA
        val start = pos(scenario.startFen)
        assertEquals(PieceColor.WHITE, start.sideToMove)
        assertFalse(start.isInCheck(PieceColor.WHITE))
        assertFalse(start.isInCheck(PieceColor.BLACK))
        assertEquals(GameStatus.ONGOING, start.status())
        assertTrue(start.legalMoves().isNotEmpty())
        assertTrue(start.isEndgame())
        val eval = start.evaluate()
        assertEquals(100, eval.materialCp)
        assertTrue("Lucena must favour White, got ${eval.totalCp}", eval.totalCp > 100)
        assertEquals(listOf("Rd1+", "Ke7", "Rd4"), scenario.scriptedLine.take(3))

        val game = ChessGame(scenario)
        val pawnId = game.pieceIdAt(sq("b7"))
        for (san in scenario.scriptedLine) {
            assertTrue("$san must be legal in ${game.position.toFen()}", game.playSan(san))
        }
        assertEquals("b8=Q", game.lastRecord!!.san)
        assertEquals(Piece(PieceType.QUEEN, PieceColor.WHITE), game.position.pieceAt("b8"))
        // The promoted queen is still the same tracked piece as the b-pawn.
        assertEquals(pawnId, game.pieceIdAt(sq("b8")))
        assertEquals(PieceType.QUEEN, game.trackedPieces()[pawnId].piece.type)
        assertTrue(game.position.evaluate().totalCp > 800)
        assertEquals(1, game.capturedPieces(PieceColor.WHITE).size)
        assertEquals(1, game.capturedPieces(PieceColor.BLACK).size)
        assertTrue(game.pgn().startsWith("1. Rd1+ Ke7 2. Rd4 Ra1 3. Kc7 Rc1+"))
        assertTrue(game.undo())
        assertEquals(PieceType.PAWN, game.trackedPieces()[pawnId].piece.type)
        assertEquals(pawnId, game.pieceIdAt(sq("b7")))

        // The engine likes the first bridge-building check as well.
        val search = ChessAi.findBestMove(start, AiLevel.TACTICAL)
        assertTrue(search.scoreCp > 100)
    }

    // ------------------------------------------------------------------ game

    @Test
    fun undoRestoresPositionCapturesAndStablePieceIdentities() {
        val game = ChessGame()
        val ids = game.trackedPieces()
        assertEquals(32, ids.size)
        assertEquals((0 until 32).toList(), ids.map { it.id })
        assertEquals(32, ids.map { it.square }.toSet().size)
        assertTrue(ids.none { it.isCaptured })

        val kingId = game.pieceIdAt(sq("e1"))
        val rookId = game.pieceIdAt(sq("h1"))
        val bishopId = game.pieceIdAt(sq("f8"))
        val pawnId = game.pieceIdAt(sq("f2"))
        assertEquals(6, game.playLine(listOf("e4", "e5", "Nf3", "Nc6", "Bc4", "Bc5")))
        assertEquals(bishopId, game.pieceIdAt(sq("c5")))
        val beforeCastle = game.position.toFen()

        assertTrue(game.playSan("O-O"))
        assertEquals(kingId, game.pieceIdAt(sq("g1")))
        assertEquals(rookId, game.pieceIdAt(sq("f1")))
        assertEquals(-1, game.pieceIdAt(sq("e1")))
        assertEquals(-1, game.pieceIdAt(sq("h1")))
        val beforeCapture = game.position.toFen()

        assertTrue(game.playSan("Bxf2+"))
        assertEquals("Bxf2+", game.lastRecord!!.san)
        assertEquals(bishopId, game.pieceIdAt(sq("f2")))
        assertEquals(listOf(Piece(PieceType.PAWN, PieceColor.WHITE)), game.capturedPieces(PieceColor.WHITE))
        assertTrue(game.capturedPieces(PieceColor.BLACK).isEmpty())
        val takenPawn = game.trackedPieces()[pawnId]
        assertTrue(takenPawn.isCaptured)
        assertEquals(0, takenPawn.capturedIndex)
        assertEquals(-1, takenPawn.square)
        val beforeRecapture = game.position.toFen()

        assertTrue(game.playSan("Rxf2"))
        assertEquals(rookId, game.pieceIdAt(sq("f2")))
        assertEquals(listOf(Piece(PieceType.BISHOP, PieceColor.BLACK)), game.capturedPieces(PieceColor.BLACK))
        assertEquals(0, game.trackedPieces()[bishopId].capturedIndex)
        assertEquals(9, game.moveCount)
        assertEquals(sq("f2"), game.lastMove!!.to)
        assertEquals(230, game.materialBalanceCp())

        assertTrue(game.undo())
        assertEquals(beforeRecapture, game.position.toFen())
        assertTrue(game.capturedPieces(PieceColor.BLACK).isEmpty())
        assertEquals(1, game.capturedPieces(PieceColor.WHITE).size)
        assertEquals(bishopId, game.pieceIdAt(sq("f2")))
        assertEquals(rookId, game.pieceIdAt(sq("f1")))
        assertFalse(game.trackedPieces()[bishopId].isCaptured)

        assertTrue(game.undo())
        assertEquals(beforeCapture, game.position.toFen())
        assertTrue(game.capturedPieces(PieceColor.WHITE).isEmpty())
        assertEquals(pawnId, game.pieceIdAt(sq("f2")))
        assertEquals(bishopId, game.pieceIdAt(sq("c5")))
        assertEquals("O-O", game.lastRecord!!.san)

        assertTrue(game.undo())
        assertEquals(beforeCastle, game.position.toFen())
        assertEquals(kingId, game.pieceIdAt(sq("e1")))
        assertEquals(rookId, game.pieceIdAt(sq("h1")))
        assertEquals(listOf("e4", "e5", "Nf3", "Nc6", "Bc4", "Bc5"), game.sanList())
        assertEquals("1. e4 e5 2. Nf3 Nc6 3. Bc4 Bc5 *", game.pgn())

        repeat(6) { assertTrue(game.undo()) }
        assertEquals(INITIAL_FEN, game.position.toFen())
        assertFalse(game.undo())
        assertNull(game.lastMove)
        assertEquals("*", game.pgn())
        assertEquals(ids, game.trackedPieces())

        // Illegal input is refused and leaves the game untouched.
        assertFalse(game.playSan("Qh5"))
        assertFalse(game.play(sq("e2"), sq("e5")))
        assertFalse(game.play(ChessMove(sq("e1"), sq("e2"), Piece.of(PieceType.KING, PieceColor.WHITE))))
        assertEquals(0, game.moveCount)

        // Reset switches scenario and clears history.
        game.playSan("e4")
        game.reset(ChessScenario.LUCENA)
        assertEquals(ChessScenario.LUCENA, game.scenario)
        assertEquals(0, game.moveCount)
        assertEquals(5, game.trackedPieces().size)
        assertEquals(ChessScenario.LUCENA.startFen, game.position.toFen())
        // A game that starts with Black to move numbers its first move with an ellipsis.
        game.resetToFen("4k3/8/8/8/8/8/8/R3K3 b Q - 0 12")
        assertTrue(game.playSan("Kd7"))
        assertTrue(game.playSan("O-O-O+"))
        assertEquals("12... Kd7 13. O-O-O+ *", game.pgn())
    }

    // ------------------------------------------------------------- 3D layout

    @Test
    fun boardLayoutSquaresAreSymmetricEvenlySpacedAndInsideBounds() {
        val s = ChessBoardLayout3D.SQUARE_SIZE
        val eps = 1e-5f
        val a1 = ChessBoardLayout3D.squareCenter(0, 0)
        val h8 = ChessBoardLayout3D.squareCenter(7, 7)
        assertEquals(-a1.x, h8.x, eps)
        assertEquals(-a1.z, h8.z, eps)
        assertEquals(a1.y, h8.y, eps)
        // a1 is the near-left square for White: left is -X, near the viewer is +Z.
        assertTrue(a1.x < 0f)
        assertTrue(a1.z > 0f)
        assertTrue(h8.x > 0f)
        assertTrue(h8.z < 0f)
        assertEquals(ChessBoardLayout3D.BOARD_TOP_Y, a1.y, eps)

        for (rank in 0..7) {
            for (file in 0..7) {
                val c = ChessBoardLayout3D.squareCenter(file, rank)
                assertEquals(c, ChessBoardLayout3D.squareCenter(Squares.index(file, rank)))
                assertTrue(abs(c.x) <= ChessBoardLayout3D.BOARD_HALF)
                assertTrue(abs(c.z) <= ChessBoardLayout3D.BOARD_HALF)
                assertTrue(abs(c.x) + s / 2 <= ChessBoardLayout3D.MAX_EXTENT)
                assertTrue(abs(c.z) + s / 2 <= ChessBoardLayout3D.MAX_EXTENT)
                assertEquals(Squares.index(file, rank), ChessBoardLayout3D.squareAt(c.x, c.z))
                if (file < 7) {
                    val right = ChessBoardLayout3D.squareCenter(file + 1, rank)
                    assertEquals(s, right.x - c.x, eps)
                    assertEquals(c.z, right.z, eps)
                }
                if (rank < 7) {
                    val up = ChessBoardLayout3D.squareCenter(file, rank + 1)
                    assertEquals(s, c.z - up.z, eps)
                    assertEquals(c.x, up.x, eps)
                }
            }
        }
        assertEquals(-1, ChessBoardLayout3D.squareAt(ChessBoardLayout3D.OUTER_HALF, 0f))
        assertEquals(-1, ChessBoardLayout3D.squareAt(0f, -ChessBoardLayout3D.OUTER_HALF))
        assertEquals(8 * s, ChessBoardLayout3D.BOARD_SIZE, eps)
        assertTrue(ChessBoardLayout3D.OUTER_HALF <= ChessBoardLayout3D.MAX_EXTENT)
        assertEquals(0.48f, ChessBoardLayout3D.MAX_EXTENT, eps)
        assertTrue(2 * ChessBoardLayout3D.PIECE_BASE_RADIUS < s)
        assertTrue(ChessBoardLayout3D.pieceHeight(PieceType.KING) > ChessBoardLayout3D.pieceHeight(PieceType.QUEEN))
        assertTrue(ChessBoardLayout3D.pieceHeight(PieceType.QUEEN) > ChessBoardLayout3D.pieceHeight(PieceType.PAWN))
    }

    @Test
    fun captureTraysSitBesideTheBoardWithoutOverlap() {
        val radius = ChessBoardLayout3D.PIECE_BASE_RADIUS
        val all = ArrayList<Point3>()
        for (color in PieceColor.values()) {
            val slots = (0 until 15).map { ChessBoardLayout3D.traySlot(color, it) }
            for ((i, slot) in slots.withIndex()) {
                assertTrue("slot $i inside X bounds", abs(slot.x) + radius <= ChessBoardLayout3D.MAX_EXTENT)
                assertTrue("slot $i inside Z bounds", abs(slot.z) + radius <= ChessBoardLayout3D.MAX_EXTENT)
                assertTrue("slot $i clear of the board", abs(slot.x) - radius > ChessBoardLayout3D.OUTER_HALF)
                assertEquals(-1, ChessBoardLayout3D.squareAt(slot.x, slot.z))
                assertEquals(ChessBoardLayout3D.TRAY_TOP_Y, slot.y, 1e-6f)
                assertTrue(slot.y < ChessBoardLayout3D.BOARD_TOP_Y)
                if (color == PieceColor.WHITE) assertTrue(slot.x < 0f) else assertTrue(slot.x > 0f)
            }
            // The tray wraps into a second column after eight pieces.
            assertEquals(slots[0].x, slots[7].x, 1e-6f)
            assertTrue(abs(slots[8].x) > abs(slots[0].x))
            assertEquals(slots[0].z, slots[8].z, 1e-6f)
            assertEquals(ChessBoardLayout3D.TRAY_SLOT_SPACING, slots[0].z - slots[1].z, 1e-6f)
            all.addAll(slots)
            val centre = ChessBoardLayout3D.trayCenterX(color)
            assertTrue(abs(centre) > ChessBoardLayout3D.OUTER_HALF)
            assertTrue(abs(centre) + ChessBoardLayout3D.TRAY_WIDTH / 2 <= ChessBoardLayout3D.MAX_EXTENT)
            assertTrue(ChessBoardLayout3D.TRAY_LENGTH / 2 <= ChessBoardLayout3D.MAX_EXTENT)
        }
        // No two captured pieces share a spot.
        for (i in all.indices) {
            for (j in i + 1 until all.size) {
                assertTrue(ChessBoardLayout3D.distance(all[i], all[j]) >= 2 * radius)
            }
        }
        assertEquals(ChessBoardLayout3D.traySlot(PieceColor.WHITE, 0), ChessBoardLayout3D.traySlot(PieceColor.WHITE, -3))
    }

    @Test
    fun hintArcStartsAndEndsOnSquareCentresAndPeaksInTheMiddle() {
        val from = Squares.parse("b3")
        val to = Squares.parse("b8")
        val arc = ChessBoardLayout3D.hintArcPoints(from, to, 17)
        assertEquals(17, arc.size)
        assertEquals(ChessBoardLayout3D.squareCenter(from), arc.first())
        assertEquals(ChessBoardLayout3D.squareCenter(to), arc.last())
        val mid = arc[8]
        for ((i, p) in arc.withIndex()) {
            if (i != 8) assertTrue("point $i must be below the apex", p.y < mid.y)
        }
        assertTrue(mid.y > ChessBoardLayout3D.BOARD_TOP_Y + ChessBoardLayout3D.HINT_ARC_BASE_LIFT)
        assertTrue(mid.y < ChessBoardLayout3D.BOARD_TOP_Y + 0.3f)
        // Rising then falling.
        for (i in 1..8) assertTrue(arc[i].y > arc[i - 1].y)
        for (i in 9..16) assertTrue(arc[i].y < arc[i - 1].y)
        // A longer move gets a taller arc; degenerate counts still give both end points.
        val short = ChessBoardLayout3D.hintArcPoints(Squares.parse("e2"), Squares.parse("e4"), 9)
        assertTrue(short[4].y < mid.y)
        assertEquals(2, ChessBoardLayout3D.hintArcPoints(from, to, 1).size)

        val a = ChessBoardLayout3D.squareCenter(from)
        val b = ChessBoardLayout3D.squareCenter(to)
        assertEquals(a, ChessBoardLayout3D.hopPosition(a, b, 0f))
        assertEquals(b, ChessBoardLayout3D.hopPosition(a, b, 1f))
        assertTrue(ChessBoardLayout3D.hopPosition(a, b, 0.5f).y > a.y)
        assertEquals(0.5f, ChessBoardLayout3D.lerp(0f, 1f, 0.5f), 1e-6f)
        assertEquals(0f, ChessBoardLayout3D.smoothStep(-1f), 1e-6f)
        assertEquals(0.5f, ChessBoardLayout3D.smoothStep(0.5f), 1e-6f)
        assertEquals(1f, ChessBoardLayout3D.smoothStep(2f), 1e-6f)
    }

    @Test
    fun stageAnchorsMatchTheVerifiedMixedRealityPlacement() {
        assertEquals("spatialchess_stage", ChessBoardLayout3D.STAGE_ID)
        assertEquals(-0.34f, ChessBoardLayout3D.BOARD_ROOT_X, 0f)
        assertEquals(1.32f, ChessBoardLayout3D.BOARD_ROOT_Y, 0f)
        assertEquals(-1.72f, ChessBoardLayout3D.BOARD_ROOT_Z, 0f)
        assertEquals(18f, ChessBoardLayout3D.BOARD_PITCH_DEG, 0f)
        assertEquals(0.68f, ChessBoardLayout3D.HUD_X, 0f)
        assertEquals(1.42f, ChessBoardLayout3D.HUD_Y, 0f)
        assertEquals(-1.78f, ChessBoardLayout3D.HUD_Z, 0f)
        assertEquals(-16f, ChessBoardLayout3D.HUD_YAW_DEG, 0f)
        assertEquals(1.42f, ChessBoardLayout3D.HUD_SCALE, 0f)
        // The board with both trays ends left of the HUD anchor, which is the centre of the HUD
        // panel. This does not prove that the panel clears the tray: its width in metres (460 dp
        // at scale 1.42, yawed 16 degrees) depends on the headset's dp-to-metre scale, which the
        // build host does not know. The gap leaves room for a panel up to 1.12 m wide after
        // scaling; the emulator pass has to confirm that the real panel is narrower.
        val rightEdge = ChessBoardLayout3D.BOARD_ROOT_X + ChessBoardLayout3D.MAX_EXTENT
        assertTrue(rightEdge < ChessBoardLayout3D.HUD_X)
        val yaw = Math.toRadians(ChessBoardLayout3D.HUD_YAW_DEG.toDouble())
        val panelWidthBudget = 2.0 * (ChessBoardLayout3D.HUD_X - rightEdge) / Math.cos(yaw)
        assertEquals(1.12, panelWidthBudget, 0.01)
    }
}
