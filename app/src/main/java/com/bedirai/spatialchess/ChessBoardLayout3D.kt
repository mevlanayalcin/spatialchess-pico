package com.bedirai.spatialchess

import kotlin.math.floor
import kotlin.math.sqrt

/** Plain 3D point in metres, independent of the PICO SDK so the layout math is unit-testable. */
data class Point3(val x: Float, val y: Float, val z: Float)

/**
 * Geometry of the mixed-reality tabletop board. Pure Kotlin: the 3D stage converts these points
 * to SDK vectors, and the unit tests check the bounds without a device.
 *
 * Local board frame: origin at the centre of the board slab, +X to the viewer's right, +Y up,
 * +Z toward the viewer. White sits on the viewer's side, so a1 is the near-left square.
 */
object ChessBoardLayout3D {
    const val STAGE_ID = "spatialchess_stage"

    // Stage anchors in the Stage's floor-origin frame (Y = 0 is the floor, +Y up).
    const val BOARD_ROOT_X = -0.34f
    const val BOARD_ROOT_Y = 1.32f
    const val BOARD_ROOT_Z = -1.72f
    /** Tilt toward the viewer so every square and piece is readable from eye level. */
    const val BOARD_PITCH_DEG = 18f

    const val HUD_X = 0.68f
    const val HUD_Y = 1.42f
    const val HUD_Z = -1.78f
    const val HUD_YAW_DEG = -16f
    const val HUD_SCALE = 1.42f

    // Board dimensions.
    const val SQUARE_SIZE = 0.06f
    const val BOARD_SIZE = SQUARE_SIZE * 8f
    const val BOARD_HALF = BOARD_SIZE / 2f
    const val BOARD_THICKNESS = 0.03f
    const val TILE_THICKNESS = 0.008f
    const val TILE_INSET = 0.0015f
    const val FRAME_WIDTH = 0.03f
    /** Half width of the board including the wooden frame. */
    const val OUTER_HALF = BOARD_HALF + FRAME_WIDTH
    /** Local Y of the playing surface: pieces stand on this plane. */
    const val BOARD_TOP_Y = BOARD_THICKNESS / 2f + TILE_THICKNESS

    // Captured-piece trays, one on each side of the board.
    const val TRAY_GAP = 0.045f
    const val TRAY_SLOT_SPACING = 0.05f
    const val TRAY_ROWS = 8
    const val TRAY_THICKNESS = 0.012f
    const val TRAY_TOP_Y = -BOARD_THICKNESS / 2f + TRAY_THICKNESS
    const val TRAY_WIDTH = TRAY_SLOT_SPACING * 2f + 0.012f
    const val TRAY_LENGTH = TRAY_SLOT_SPACING * TRAY_ROWS + 0.012f
    /** Absolute local X of the centre of a tray plate. */
    const val TRAY_CENTER_X = OUTER_HALF + TRAY_GAP + TRAY_SLOT_SPACING / 2f

    /** Everything (board, frame, both trays) stays inside this half extent in X and Z. */
    const val MAX_EXTENT = 0.48f

    // Piece proportions.
    const val PIECE_BASE_RADIUS = 0.021f
    const val PIECE_HOP_LIFT = 0.05f
    const val HINT_ARC_BASE_LIFT = 0.07f
    const val HINT_ARC_LIFT_PER_METRE = 0.35f
    const val OVERLAY_LIFT = 0.0012f

    fun pieceHeight(type: PieceType): Float =
        when (type) {
            PieceType.PAWN -> 0.058f
            PieceType.ROOK -> 0.066f
            PieceType.KNIGHT -> 0.074f
            PieceType.BISHOP -> 0.082f
            PieceType.QUEEN -> 0.094f
            PieceType.KING -> 0.104f
        }

    /** Centre of a square on the playing surface. file and rank are 0-based (a1 = 0, 0). */
    fun squareCenter(file: Int, rank: Int): Point3 =
        Point3((file - 3.5f) * SQUARE_SIZE, BOARD_TOP_Y, (3.5f - rank) * SQUARE_SIZE)

    fun squareCenter(square: Int): Point3 = squareCenter(Squares.file(square), Squares.rank(square))

    /** Inverse of [squareCenter]: the square under a local (x, z) point, or -1 off the board. */
    fun squareAt(x: Float, z: Float): Int {
        val file = floor(x / SQUARE_SIZE + 4f).toInt()
        val rank = floor(4f - z / SQUARE_SIZE).toInt()
        return if (Squares.isValid(file, rank)) Squares.index(file, rank) else -1
    }

    /**
     * Resting place of the index-th captured piece of [capturedColor]. Captured white pieces
     * line up on the left of the board, captured black pieces on the right; each tray fills
     * from the viewer's side and wraps into a second column after [TRAY_ROWS] pieces.
     */
    fun traySlot(capturedColor: PieceColor, index: Int): Point3 {
        val slot = if (index < 0) 0 else index
        val column = slot / TRAY_ROWS
        val row = slot % TRAY_ROWS
        val side = if (capturedColor == PieceColor.WHITE) -1f else 1f
        val x = side * (OUTER_HALF + TRAY_GAP + column * TRAY_SLOT_SPACING)
        val z = ((TRAY_ROWS - 1) / 2f - row) * TRAY_SLOT_SPACING
        return Point3(x, TRAY_TOP_Y, z)
    }

    /** Signed local X of the centre of the tray that holds captured pieces of [capturedColor]. */
    fun trayCenterX(capturedColor: PieceColor): Float =
        if (capturedColor == PieceColor.WHITE) -TRAY_CENTER_X else TRAY_CENTER_X

    /**
     * Points of the AI hint arc: a raised parabola from the centre of the source square to the
     * centre of the destination square. The first and last points are the square centres and
     * the apex is at the middle of the arc.
     */
    fun hintArcPoints(fromSquare: Int, toSquare: Int, count: Int): List<Point3> {
        val n = if (count < 2) 2 else count
        val a = squareCenter(fromSquare)
        val b = squareCenter(toSquare)
        val lift = HINT_ARC_BASE_LIFT + distance(a, b) * HINT_ARC_LIFT_PER_METRE
        return List(n) { i ->
            val t = i / (n - 1).toFloat()
            val base = lerp(a, b, t)
            Point3(base.x, base.y + lift * parabola(t), base.z)
        }
    }

    /** Position of a moving piece at progress t in 0..1: eased slide with a small hop. */
    fun hopPosition(from: Point3, to: Point3, t: Float, lift: Float = PIECE_HOP_LIFT): Point3 {
        val eased = smoothStep(t)
        val base = lerp(from, to, eased)
        return Point3(base.x, base.y + lift * parabola(eased), base.z)
    }

    /** Linear blend that returns exactly a at t = 0 and exactly b at t = 1. */
    fun lerp(a: Float, b: Float, t: Float): Float = a * (1f - t) + b * t

    fun lerp(a: Point3, b: Point3, t: Float): Point3 =
        Point3(lerp(a.x, b.x, t), lerp(a.y, b.y, t), lerp(a.z, b.z, t))

    /** Smooth ease-in-out on 0..1 (clamped). */
    fun smoothStep(t: Float): Float {
        val c = if (t < 0f) 0f else if (t > 1f) 1f else t
        return c * c * (3f - 2f * c)
    }

    fun distance(a: Point3, b: Point3): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** 0 at both ends, 1 at t = 0.5. */
    private fun parabola(t: Float): Float = 4f * t * (1f - t)
}

/** Where a piece entity is at one instant: local position, uniform scale, and whether it moves. */
data class PiecePose(val position: Point3, val scale: Float, val moving: Boolean)

/**
 * Eased piece motion for the 3D stage, keyed by the stable piece id of [ChessGame]. Pure Kotlin:
 * the stage feeds it targets when the game changes and samples a pose per frame.
 */
class PieceAnimator(val durationMs: Long = DEFAULT_DURATION_MS) {
    private class Track(
        var from: Point3,
        var to: Point3,
        var fromScale: Float,
        var toScale: Float,
        var startMs: Long,
    )

    private val tracks = HashMap<Int, Track>()

    /**
     * Sends piece [id] to [target]. With [snap] (or for a piece seen for the first time) it is
     * placed there at once; otherwise it starts a hop from wherever it is at [nowMs].
     */
    fun retarget(id: Int, target: Point3, scale: Float, nowMs: Long, snap: Boolean = false) {
        val track = tracks[id]
        if (track == null || snap) {
            tracks[id] = Track(target, target, scale, scale, nowMs - durationMs)
            return
        }
        if (track.to == target && track.toScale == scale) return
        val current = pose(id, nowMs)
        track.from = current?.position ?: track.to
        track.fromScale = current?.scale ?: track.toScale
        track.to = target
        track.toScale = scale
        track.startMs = nowMs
    }

    /** Pose of piece [id] at [nowMs], or null for an id that was never targeted. */
    fun pose(id: Int, nowMs: Long): PiecePose? {
        val track = tracks[id] ?: return null
        val t = progress(track, nowMs)
        if (t >= 1f) return PiecePose(track.to, track.toScale, false)
        val position = ChessBoardLayout3D.hopPosition(track.from, track.to, t)
        val scale = ChessBoardLayout3D.lerp(track.fromScale, track.toScale, ChessBoardLayout3D.smoothStep(t))
        return PiecePose(position, scale, true)
    }

    fun isAnimating(nowMs: Long): Boolean = tracks.values.any { progress(it, nowMs) < 1f }

    /** Forgets every piece whose id is not in [ids] (after a scenario change). */
    fun retainOnly(ids: Set<Int>) {
        tracks.keys.retainAll(ids)
    }

    fun clear() {
        tracks.clear()
    }

    private fun progress(track: Track, nowMs: Long): Float {
        if (durationMs <= 0L) return 1f
        val elapsed = nowMs - track.startMs
        return if (elapsed >= durationMs) 1f else if (elapsed <= 0L) 0f else elapsed / durationMs.toFloat()
    }

    companion object {
        const val DEFAULT_DURATION_MS = 350L

        /** Captured pieces stand in the tray at this share of their board size. */
        const val CAPTURED_SCALE = 0.8f

        /** Resting place and scale of a tracked piece: its square, or its tray slot once captured. */
        fun restingPlace(piece: TrackedPiece): Pair<Point3, Float> =
            if (piece.isCaptured) {
                ChessBoardLayout3D.traySlot(piece.piece.color, piece.capturedIndex) to CAPTURED_SCALE
            } else {
                ChessBoardLayout3D.squareCenter(piece.square) to 1f
            }
    }
}
