package com.bedirai.spatialchess

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.DirectionalLightComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.Badge
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val HUD_ATTACHMENT_ID = "spatialchess_hud_panel"
private const val HINT_ARC_BEADS = 14
private const val FRAME_MS = 33L

// Heights of the three overlay layers above the playing surface, so they never z-fight.
private const val LAST_MOVE_OVERLAY_Y = ChessBoardLayout3D.BOARD_TOP_Y + ChessBoardLayout3D.OVERLAY_LIFT
private const val HINT_OVERLAY_Y = LAST_MOVE_OVERLAY_Y + 0.0012f
private const val CHECK_HALO_Y = HINT_OVERLAY_Y + 0.0012f

/** Shared meshes: every distinct primitive is created once and closed when the stage closes. */
private class MeshKit {
    val all = ArrayList<MeshResource>()
    private val cache = HashMap<String, MeshResource>()

    fun cylinder(height: Float, radius: Float): MeshResource =
        cache.getOrPut("cylinder:$height:$radius") {
            MeshResource.createCylinder(height = height, radius = radius).also { all.add(it) }
        }

    fun cone(height: Float, radius: Float): MeshResource =
        cache.getOrPut("cone:$height:$radius") {
            MeshResource.createCone(height = height, radius = radius).also { all.add(it) }
        }

    fun sphere(radius: Float): MeshResource =
        cache.getOrPut("sphere:$radius") { MeshResource.createSphere(radius).also { all.add(it) } }

    fun box(x: Float, y: Float, z: Float, cornerRadius: Float): MeshResource =
        cache.getOrPut("box:$x:$y:$z:$cornerRadius") {
            MeshResource.createBox(Vector3(x, y, z), cornerRadius).also { all.add(it) }
        }
}

/** Materials rewritten in place when the board theme changes. */
private class StageMaterials {
    val lightTile: PhysicallyBasedMaterial = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE)
    val darkTile: PhysicallyBasedMaterial = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE)
    val frame: PhysicallyBasedMaterial = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE)
    val core: PhysicallyBasedMaterial = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE)
    val tray: PhysicallyBasedMaterial = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE)
    val accent: PhysicallyBasedMaterial = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE)
    val whitePiece: PhysicallyBasedMaterial = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE)
    val blackPiece: PhysicallyBasedMaterial = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE)

    val lastMoveGlow: UnlitMaterial =
        UnlitMaterial.create(BlendingMode.OPAQUE).apply { setBaseColor(Color4(1.0f, 0.80f, 0.20f, 1.0f)) }
    val hintGlow: UnlitMaterial =
        UnlitMaterial.create(BlendingMode.OPAQUE).apply { setBaseColor(Color4(0.20f, 0.92f, 0.62f, 1.0f)) }
    val checkGlow: UnlitMaterial =
        UnlitMaterial.create(BlendingMode.OPAQUE).apply { setBaseColor(Color4(1.0f, 0.22f, 0.22f, 1.0f)) }
    val arcGlow: UnlitMaterial =
        UnlitMaterial.create(BlendingMode.OPAQUE).apply { setBaseColor(Color4(0.22f, 0.90f, 1.0f, 1.0f)) }

    fun pieceMaterial(color: PieceColor): PhysicallyBasedMaterial =
        if (color == PieceColor.WHITE) whitePiece else blackPiece
}

private fun PhysicallyBasedMaterial.paint(
    argb: Int,
    metallic: Float,
    roughness: Float,
    glow: Float,
    shade: Float = 1f,
    minGlow: Float = 0f
) {
    val r = BoardTheme.red(argb) * shade
    val g = BoardTheme.green(argb) * shade
    val b = BoardTheme.blue(argb) * shade
    setBaseColor(Color4(r, g, b, 1.0f))
    setEmissiveColor(Color4(maxOf(r * glow, minGlow), maxOf(g * glow, minGlow), maxOf(b * glow, minGlow), 1.0f))
    setMetallic(metallic)
    setRoughness(roughness)
}

/** Walnut & Ivory = wood and marble, Obsidian & Gold = dark glass and gold, Cyber Neon = emissive slate. */
private fun applyTheme(m: StageMaterials, theme: BoardTheme) {
    val frameRoughness = (theme.tileRoughness + 0.15f).coerceAtMost(0.62f)
    m.lightTile.paint(theme.lightTile, theme.tileMetallic, theme.tileRoughness, theme.glow)
    m.darkTile.paint(theme.darkTile, theme.tileMetallic, theme.tileRoughness, theme.glow)
    m.frame.paint(theme.frame, theme.tileMetallic * 0.5f, frameRoughness, theme.glow)
    m.core.paint(theme.frame, theme.tileMetallic * 0.5f, frameRoughness, theme.glow, shade = 0.55f)
    m.tray.paint(theme.frame, theme.tileMetallic * 0.5f, frameRoughness, theme.glow, shade = 0.8f)
    m.accent.paint(theme.accent, 0.92f, 0.20f, theme.glow + 0.15f)
    m.whitePiece.paint(theme.whitePiece, theme.pieceMetallic, theme.pieceRoughness, theme.glow, minGlow = 0.035f)
    m.blackPiece.paint(theme.blackPiece, theme.pieceMetallic, theme.pieceRoughness, theme.glow, minGlow = 0.035f)
}

/** One sculpted piece model. It is reused for any game piece of the same type and colour. */
private class PieceNode(val root: Entity, val type: PieceType, val color: PieceColor) {
    var pieceId = -1
}

private class ChessStageScene(
    val root: Entity,
    val hud: Entity?,
    val kit: MeshKit,
    val materials: StageMaterials,
    val pieceLayer: Entity,
    val pool: MutableList<PieceNode>,
    val lastMoveFrom: Entity,
    val lastMoveTo: Entity,
    val hintFrom: Entity,
    val hintTo: Entity,
    val checkHalo: Entity,
    val arcBeads: List<Entity>,
    val arcHead: Entity
) {
    val byId = HashMap<Int, PieceNode>()
    val animator = PieceAnimator()
    var appliedTheme: BoardTheme? = null
    var appliedRevision = -1
    var appliedEpoch = -1
    var appliedHintKey = Int.MIN_VALUE
    var settled = false
}

/** What the 3D board has to show for one revision of the game. */
private class StageSnapshot(
    val revision: Int,
    val epoch: Int,
    val pieces: List<TrackedPiece>,
    val lastFrom: Int,
    val lastTo: Int,
    val checkSquare: Int,
    val gameOver: Boolean
)

private fun stageSnapshot(revision: Int, epoch: Int): StageSnapshot {
    val game = ChessGameStore.game
    val position = game.position
    val last = game.lastMove
    val status = game.status()
    val inCheck = status == GameStatus.CHECK || status == GameStatus.CHECKMATE
    val gameOver =
        status == GameStatus.CHECKMATE || status == GameStatus.STALEMATE || status == GameStatus.DRAW
    return StageSnapshot(
        revision = revision,
        epoch = epoch,
        pieces = game.trackedPieces(),
        lastFrom = last?.from ?: -1,
        lastTo = last?.to ?: -1,
        checkSquare = if (inCheck) position.kingSquare(position.sideToMove) else -1,
        gameOver = gameOver
    )
}

private fun nowMs(): Long = System.nanoTime() / 1_000_000L

private fun vec(p: Point3): Vector3 = Vector3(p.x, p.y, p.z)

// ------------------------------------------------------------------ piece sculpting

/** Adds primitives to one piece (or board part) with explicit local transforms. */
private class Sculptor(val parent: Entity, val prefix: String) {
    fun add(
        label: String,
        mesh: MeshResource,
        material: Material,
        x: Float = 0f,
        y: Float = 0f,
        z: Float = 0f,
        pitch: Float = 0f,
        yaw: Float = 0f,
        roll: Float = 0f,
        scaleY: Float = 1f
    ): Entity {
        val part = ModelEntity(mesh, material).apply {
            setName("${prefix}_$label")
            components.set(TransformComponent(Vector3(x, y, z), EulerAngles(pitch, yaw, roll), Vector3(1f, scaleY, 1f)))
        }
        parent.addChild(part)
        return part
    }

    /** Two stacked discs. Returns the height of the top of the base. */
    fun steppedBase(kit: MeshKit, material: Material, r1: Float, h1: Float, r2: Float, h2: Float): Float {
        add("base_plinth", kit.cylinder(height = h1, radius = r1), material, y = h1 / 2f)
        add("base_step", kit.cylinder(height = h2, radius = r2), material, y = h1 + h2 / 2f)
        return h1 + h2
    }
}

/** Pawn: tapered base + stem + collar + spherical head. Height 0.058 m. */
private fun sculptPawn(s: Sculptor, kit: MeshKit, body: Material) {
    val top = s.steppedBase(kit, body, r1 = 0.0185f, h1 = 0.006f, r2 = 0.0145f, h2 = 0.004f)
    s.add("taper", kit.cone(height = 0.026f, radius = 0.0125f), body, y = top + 0.013f)
    s.add("stem", kit.cylinder(height = 0.030f, radius = 0.0058f), body, y = top + 0.015f)
    s.add("collar", kit.cylinder(height = 0.003f, radius = 0.0105f), body, y = 0.0385f)
    s.add("head", kit.sphere(0.0115f), body, y = 0.0465f)
}

/** Rook: stepped base + tower + crenellated top (ring and six battlement blocks). Height 0.066 m. */
private fun sculptRook(s: Sculptor, kit: MeshKit, body: Material) {
    val top = s.steppedBase(kit, body, r1 = 0.021f, h1 = 0.006f, r2 = 0.0175f, h2 = 0.005f)
    s.add("foot_ring", kit.cylinder(height = 0.004f, radius = 0.0155f), body, y = top + 0.002f)
    s.add("tower", kit.cylinder(height = 0.036f, radius = 0.0135f), body, y = top + 0.018f)
    s.add("parapet_ring", kit.cylinder(height = 0.008f, radius = 0.0175f), body, y = 0.051f)
    val block = kit.box(0.0075f, 0.011f, 0.0075f, 0.0008f)
    for (i in 0 until 6) {
        val angle = i * (2.0 * PI / 6.0)
        s.add(
            "battlement_$i",
            block,
            body,
            x = (0.0135 * cos(angle)).toFloat(),
            y = 0.0605f,
            z = (0.0135 * sin(angle)).toFloat(),
            yaw = (-Math.toDegrees(angle)).toFloat()
        )
    }
}

/**
 * Knight: stepped base + chest + angled neck + horse-head box with snout, mane and cone ears.
 * Built facing local -Z (toward rank 8); black knights are turned around. Height 0.074 m.
 */
private fun sculptKnight(s: Sculptor, kit: MeshKit, body: Material, trim: Material) {
    val top = s.steppedBase(kit, body, r1 = 0.021f, h1 = 0.006f, r2 = 0.0175f, h2 = 0.005f)
    s.add("chest", kit.sphere(0.0115f), body, y = top + 0.009f, z = 0.002f)
    s.add("neck", kit.cylinder(height = 0.036f, radius = 0.0095f), body, y = top + 0.017f, z = -0.003f, pitch = -20f)
    s.add("mane", kit.box(0.004f, 0.030f, 0.007f, 0.001f), body, y = 0.046f, z = 0.0055f, pitch = -20f)
    s.add("head", kit.box(0.0125f, 0.017f, 0.030f, 0.003f), body, y = 0.055f, z = -0.008f, pitch = -25f)
    s.add("snout", kit.box(0.010f, 0.010f, 0.012f, 0.002f), body, y = 0.0465f, z = -0.022f, pitch = -25f)
    val ear = kit.cone(height = 0.010f, radius = 0.0032f)
    s.add("ear_left", ear, body, x = -0.0038f, y = 0.069f, z = 0.001f)
    s.add("ear_right", ear, body, x = 0.0038f, y = 0.069f, z = 0.001f)
    val eye = kit.sphere(0.0017f)
    s.add("eye_left", eye, trim, x = -0.0064f, y = 0.058f, z = -0.012f)
    s.add("eye_right", eye, trim, x = 0.0064f, y = 0.058f, z = -0.012f)
}

/** Bishop: stepped base + slender tapered body + collar + slotted miter + finial. Height 0.082 m. */
private fun sculptBishop(s: Sculptor, kit: MeshKit, body: Material, slot: Material, trim: Material) {
    val top = s.steppedBase(kit, body, r1 = 0.021f, h1 = 0.006f, r2 = 0.017f, h2 = 0.005f)
    s.add("taper", kit.cone(height = 0.046f, radius = 0.0135f), body, y = top + 0.023f)
    s.add("stem", kit.cylinder(height = 0.040f, radius = 0.0062f), body, y = top + 0.020f)
    s.add("collar", kit.cylinder(height = 0.0035f, radius = 0.0115f), body, y = 0.0515f)
    s.add("miter", kit.sphere(0.0115f), body, y = 0.0635f, scaleY = 1.3f)
    // The slot is a thin band in the opposite colour cutting diagonally across the miter.
    s.add("miter_slot", kit.box(0.0245f, 0.003f, 0.0245f, 0.0008f), slot, y = 0.066f, roll = 40f)
    s.add("finial", kit.sphere(0.0042f), trim, y = 0.0782f)
}

/** Queen: wide base + fluted body + crown ring of eight pearls + jewel. Height 0.094 m. */
private fun sculptQueen(s: Sculptor, kit: MeshKit, body: Material, trim: Material) {
    val top = s.steppedBase(kit, body, r1 = 0.0215f, h1 = 0.007f, r2 = 0.018f, h2 = 0.005f)
    s.add("body_lower", kit.cylinder(height = 0.016f, radius = 0.0135f), body, y = top + 0.008f)
    s.add("flute_lower", kit.cylinder(height = 0.0025f, radius = 0.0148f), body, y = top + 0.016f)
    s.add("body_middle", kit.cylinder(height = 0.016f, radius = 0.0115f), body, y = top + 0.024f)
    s.add("flute_upper", kit.cylinder(height = 0.0025f, radius = 0.0128f), body, y = top + 0.032f)
    s.add("body_upper", kit.cylinder(height = 0.016f, radius = 0.0095f), body, y = top + 0.040f)
    s.add("neck", kit.cylinder(height = 0.005f, radius = 0.0125f), body, y = 0.0625f)
    s.add("crown_bowl", kit.cylinder(height = 0.011f, radius = 0.0145f), body, y = 0.0705f)
    val pearl = kit.sphere(0.0034f)
    for (i in 0 until 8) {
        val angle = i * (2.0 * PI / 8.0)
        s.add(
            "crown_pearl_$i",
            pearl,
            trim,
            x = (0.0128 * cos(angle)).toFloat(),
            y = 0.0775f,
            z = (0.0128 * sin(angle)).toFloat()
        )
    }
    s.add("crown_dome", kit.sphere(0.0105f), body, y = 0.0785f)
    s.add("crown_jewel", kit.sphere(0.0046f), trim, y = 0.0895f)
}

/** King: widest base + tallest body + collar + crown + 3D cross finial. Height 0.104 m. */
private fun sculptKing(s: Sculptor, kit: MeshKit, body: Material, trim: Material) {
    val top = s.steppedBase(kit, body, r1 = 0.0225f, h1 = 0.007f, r2 = 0.019f, h2 = 0.005f)
    s.add("body_lower", kit.cylinder(height = 0.020f, radius = 0.0142f), body, y = top + 0.010f)
    s.add("band_lower", kit.cylinder(height = 0.0025f, radius = 0.0155f), body, y = top + 0.020f)
    s.add("body_middle", kit.cylinder(height = 0.020f, radius = 0.0120f), body, y = top + 0.030f)
    s.add("band_upper", kit.cylinder(height = 0.0025f, radius = 0.0132f), body, y = top + 0.040f)
    s.add("body_upper", kit.cylinder(height = 0.016f, radius = 0.0102f), body, y = top + 0.048f)
    s.add("collar", kit.cylinder(height = 0.005f, radius = 0.0148f), body, y = 0.0705f)
    s.add("crown", kit.cylinder(height = 0.010f, radius = 0.0128f), body, y = 0.078f)
    s.add("crown_rim", kit.cylinder(height = 0.003f, radius = 0.0145f), trim, y = 0.0835f)
    s.add("crown_cap", kit.sphere(0.0098f), body, y = 0.0815f)
    s.add("cross_vertical", kit.box(0.0048f, 0.018f, 0.0048f, 0.0008f), trim, y = 0.095f)
    s.add("cross_horizontal", kit.box(0.0135f, 0.0045f, 0.0048f, 0.0008f), trim, y = 0.0975f)
}

private fun createPieceNode(
    kit: MeshKit,
    materials: StageMaterials,
    layer: Entity,
    type: PieceType,
    color: PieceColor,
    index: Int
): PieceNode {
    val name = "piece_${color.label.lowercase()}_${type.label.lowercase()}_$index"
    // Knights face the opponent: white toward rank 8 (local -Z), black the other way.
    val yaw = if (type == PieceType.KNIGHT && color == PieceColor.BLACK) 180f else 0f
    val root = Entity().apply {
        setName(name)
        components.set(TransformComponent(Vector3(0f, 0f, 0f), EulerAngles(0f, yaw, 0f), Vector3(1f)))
    }
    val body = materials.pieceMaterial(color)
    val opposite = materials.pieceMaterial(color.opposite)
    val s = Sculptor(root, name)
    when (type) {
        PieceType.PAWN -> sculptPawn(s, kit, body)
        PieceType.ROOK -> sculptRook(s, kit, body)
        PieceType.KNIGHT -> sculptKnight(s, kit, body, materials.accent)
        PieceType.BISHOP -> sculptBishop(s, kit, body, opposite, materials.accent)
        PieceType.QUEEN -> sculptQueen(s, kit, body, materials.accent)
        PieceType.KING -> sculptKing(s, kit, body, materials.accent)
    }
    layer.addChild(root)
    return PieceNode(root, type, color)
}

// ------------------------------------------------------------------ scene

private fun buildChessStageScene(content: SpatialViewContent, hudEntity: Entity?): ChessStageScene {
    val kit = MeshKit()
    val materials = StageMaterials()
    val layout = ChessBoardLayout3D

    // Floor-origin stage frame: the board floats at table height, pitched toward the viewer.
    val root = Entity().apply {
        setName("chess_board_root")
        components.set(
            TransformComponent(
                Vector3(layout.BOARD_ROOT_X, layout.BOARD_ROOT_Y, layout.BOARD_ROOT_Z),
                EulerAngles(layout.BOARD_PITCH_DEG, 0f, 0f),
                Vector3(1f)
            )
        )
    }

    // 1. Warm key light + cool fill light
    root.addChild(
        Entity().apply {
            setName("board_key_light")
            components.set(TransformComponent(Vector3(0.6f, 0.9f, 0.8f), EulerAngles(-42f, 30f, 0f), Vector3(1f)))
            components.set(DirectionalLightComponent(Color4(1.0f, 0.95f, 0.86f, 1.0f), 3.6f))
        }
    )
    root.addChild(
        Entity().apply {
            setName("board_fill_light")
            components.set(TransformComponent(Vector3(-0.7f, 0.4f, -0.6f), EulerAngles(-18f, -140f, 0f), Vector3(1f)))
            components.set(DirectionalLightComponent(Color4(0.55f, 0.74f, 1.0f, 1.0f), 1.5f))
        }
    )

    // 2. Board body: dark underside slab, core under the tiles, frame with a raised lip
    val board = Sculptor(root, "board")
    val outer = layout.OUTER_HALF * 2f
    val frameHeight = layout.BOARD_THICKNESS + layout.TILE_THICKNESS + 0.002f
    val frameCenterY = -layout.BOARD_THICKNESS / 2f + frameHeight / 2f
    val frameTopY = -layout.BOARD_THICKNESS / 2f + frameHeight
    val railOffset = layout.BOARD_HALF + layout.FRAME_WIDTH / 2f
    board.add(
        "underside",
        kit.box(outer + 0.012f, 0.008f, outer + 0.012f, 0.003f),
        materials.core,
        y = -layout.BOARD_THICKNESS / 2f - 0.004f
    )
    board.add("core", kit.box(layout.BOARD_SIZE, layout.BOARD_THICKNESS, layout.BOARD_SIZE, 0.0005f), materials.core)
    val railLong = kit.box(outer, frameHeight, layout.FRAME_WIDTH, 0.003f)
    val railShort = kit.box(layout.FRAME_WIDTH, frameHeight, layout.BOARD_SIZE, 0.003f)
    board.add("frame_far", railLong, materials.frame, y = frameCenterY, z = -railOffset)
    board.add("frame_near", railLong, materials.frame, y = frameCenterY, z = railOffset)
    board.add("frame_left", railShort, materials.frame, x = -railOffset, y = frameCenterY)
    board.add("frame_right", railShort, materials.frame, x = railOffset, y = frameCenterY)

    val lipWidth = 0.010f
    val lipHeight = 0.005f
    val lipOffset = layout.OUTER_HALF - lipWidth / 2f
    val lipLong = kit.box(outer, lipHeight, lipWidth, 0.002f)
    val lipShort = kit.box(lipWidth, lipHeight, outer - 2f * lipWidth, 0.002f)
    board.add("lip_far", lipLong, materials.frame, y = frameTopY + lipHeight / 2f, z = -lipOffset)
    board.add("lip_near", lipLong, materials.frame, y = frameTopY + lipHeight / 2f, z = lipOffset)
    board.add("lip_left", lipShort, materials.frame, x = -lipOffset, y = frameTopY + lipHeight / 2f)
    board.add("lip_right", lipShort, materials.frame, x = lipOffset, y = frameTopY + lipHeight / 2f)

    // Brass inlay line around the playing field
    val inlayOffset = layout.BOARD_HALF + 0.003f
    val inlayLong = kit.box(layout.BOARD_SIZE + 0.009f, 0.0012f, 0.003f, 0.0003f)
    val inlayShort = kit.box(0.003f, 0.0012f, layout.BOARD_SIZE + 0.009f, 0.0003f)
    board.add("inlay_far", inlayLong, materials.accent, y = frameTopY + 0.0006f, z = -inlayOffset)
    board.add("inlay_near", inlayLong, materials.accent, y = frameTopY + 0.0006f, z = inlayOffset)
    board.add("inlay_left", inlayShort, materials.accent, x = -inlayOffset, y = frameTopY + 0.0006f)
    board.add("inlay_right", inlayShort, materials.accent, x = inlayOffset, y = frameTopY + 0.0006f)

    // 3. Four beveled brass corner accents
    val cornerMesh = kit.box(0.036f, 0.048f, 0.036f, 0.007f)
    var cornerIndex = 0
    for (sx in intArrayOf(-1, 1)) {
        for (sz in intArrayOf(-1, 1)) {
            board.add(
                "corner_brass_${cornerIndex++}",
                cornerMesh,
                materials.accent,
                x = sx * railOffset,
                y = -layout.BOARD_THICKNESS / 2f - 0.002f + 0.024f,
                z = sz * railOffset
            )
        }
    }

    // 4. 64 raised tiles sharing two theme materials
    val tileSide = layout.SQUARE_SIZE - 2f * layout.TILE_INSET
    val tileMesh = kit.box(tileSide, layout.TILE_THICKNESS, tileSide, 0.0012f)
    val tileY = layout.BOARD_THICKNESS / 2f + layout.TILE_THICKNESS / 2f
    for (square in 0 until 64) {
        val center = layout.squareCenter(square)
        val tile = ModelEntity(tileMesh, if (Squares.isDark(square)) materials.darkTile else materials.lightTile).apply {
            setName("tile_${Squares.name(square)}")
            components.set(TransformComponent(Vector3(center.x, tileY, center.z), EulerAngles(0f, 0f, 0f), Vector3(1f)))
        }
        root.addChild(tile)
    }

    // 5. Captured Pieces Trays beside the board (captured White on the left, captured Black on the right)
    val trayMesh = kit.box(layout.TRAY_WIDTH, layout.TRAY_THICKNESS, layout.TRAY_LENGTH, 0.004f)
    for (color in PieceColor.values()) {
        board.add(
            "captured_tray_${color.label.lowercase()}",
            trayMesh,
            materials.tray,
            x = layout.trayCenterX(color),
            y = layout.TRAY_TOP_Y - layout.TRAY_THICKNESS / 2f
        )
    }

    // 6. Glowing overlays: last move (gold), best-move hint (emerald), check halo (red)
    fun overlay(name: String, mesh: MeshResource, material: Material, y: Float): Entity =
        ModelEntity(mesh, material).apply {
            setName(name)
            components.set(TransformComponent(Vector3(0f, y, 0f), EulerAngles(0f, 0f, 0f), Vector3(1f)))
            root.addChild(this)
        }
    // Corner radii stay below half of the thinnest side of every box.
    val lastMoveMesh = kit.box(0.050f, 0.0012f, 0.050f, 0.0004f)
    val hintMesh = kit.box(0.040f, 0.0012f, 0.040f, 0.0004f)
    val lastMoveFrom = overlay("overlay_last_move_from", lastMoveMesh, materials.lastMoveGlow, LAST_MOVE_OVERLAY_Y)
    val lastMoveTo = overlay("overlay_last_move_to", lastMoveMesh, materials.lastMoveGlow, LAST_MOVE_OVERLAY_Y)
    val hintFrom = overlay("overlay_hint_from", hintMesh, materials.hintGlow, HINT_OVERLAY_Y)
    val hintTo = overlay("overlay_hint_to", hintMesh, materials.hintGlow, HINT_OVERLAY_Y)
    val checkHalo =
        overlay(
            "overlay_check_halo",
            kit.cylinder(height = 0.0016f, radius = 0.0275f),
            materials.checkGlow,
            CHECK_HALO_Y
        )

    // 7. Floating cyan AI Hint Arc: beads along the arc + a cone arrow head over the destination
    val beadMesh = kit.sphere(0.0042f)
    val arcBeads = List(HINT_ARC_BEADS) { i -> overlay("hint_arc_bead_$i", beadMesh, materials.arcGlow, 0f) }
    val arcHead =
        ModelEntity(kit.cone(height = 0.024f, radius = 0.0095f), materials.arcGlow).apply {
            setName("hint_arc_head")
            // Turned upside down so the tip points at the destination square.
            components.set(TransformComponent(Vector3(0f, 0f, 0f), EulerAngles(180f, 0f, 0f), Vector3(1f)))
            root.addChild(this)
        }

    // 8. Pool of sculpted pieces: the 32 of a full game plus one spare queen per side for promotion
    val pieceLayer = Entity().apply {
        setName("chess_pieces")
        components.set(TransformComponent(Vector3(0f, 0f, 0f), EulerAngles(0f, 0f, 0f), Vector3(1f)))
    }
    root.addChild(pieceLayer)
    val pool = ArrayList<PieceNode>()
    val counts =
        listOf(
            PieceType.PAWN to 8,
            PieceType.KNIGHT to 2,
            PieceType.BISHOP to 2,
            PieceType.ROOK to 2,
            PieceType.QUEEN to 2,
            PieceType.KING to 1
        )
    for (color in PieceColor.values()) {
        for ((type, count) in counts) {
            for (i in 0 until count) pool.add(createPieceNode(kit, materials, pieceLayer, type, color, i))
        }
    }

    content.addEntity(root)

    // Everything that is shown on demand starts hidden; applyStageState turns on what the game needs.
    listOf(lastMoveFrom, lastMoveTo, hintFrom, hintTo, checkHalo, arcHead).forEach { it.enabled = false }
    arcBeads.forEach { it.enabled = false }
    pool.forEach { parkPieceNode(it) }

    return ChessStageScene(
        root = root,
        hud = hudEntity,
        kit = kit,
        materials = materials,
        pieceLayer = pieceLayer,
        pool = pool,
        lastMoveFrom = lastMoveFrom,
        lastMoveTo = lastMoveTo,
        hintFrom = hintFrom,
        hintTo = hintTo,
        checkHalo = checkHalo,
        arcBeads = arcBeads,
        arcHead = arcHead
    )
}

/**
 * Parks a pooled model that no game piece uses right now. It is disabled and, in case a disabled
 * group still draws its children, also shrunk to a speck inside the opaque board core.
 */
private fun parkPieceNode(node: PieceNode) {
    node.pieceId = -1
    node.root.enabled = false
    node.root.components[TransformComponent::class.java]?.apply {
        setPosition(Vector3(0f, 0f, 0f))
        setScaleVector(Vector3(0.001f))
    }
}

/** Binds one pooled model to every tracked piece; a promoted pawn swaps to a queen model. */
private fun syncPieces(scene: ChessStageScene, pieces: List<TrackedPiece>) {
    val wanted = HashMap<Int, TrackedPiece>(pieces.size * 2)
    for (p in pieces) wanted[p.id] = p
    val iterator = scene.byId.entries.iterator()
    while (iterator.hasNext()) {
        val entry = iterator.next()
        val node = entry.value
        val tracked = wanted[entry.key]
        if (tracked == null || tracked.piece.type != node.type || tracked.piece.color != node.color) {
            parkPieceNode(node)
            iterator.remove()
        }
    }
    for (p in pieces) {
        if (scene.byId.containsKey(p.id)) continue
        val node =
            scene.pool.firstOrNull { it.pieceId < 0 && it.type == p.piece.type && it.color == p.piece.color }
                ?: createPieceNode(scene.kit, scene.materials, scene.pieceLayer, p.piece.type, p.piece.color, scene.pool.size)
                    .also { scene.pool.add(it) }
        node.pieceId = p.id
        node.root.enabled = true
        scene.byId[p.id] = node
    }
}

private fun placeOverlay(entity: Entity, square: Int, y: Float) {
    if (square < 0) {
        entity.enabled = false
        return
    }
    val center = ChessBoardLayout3D.squareCenter(square)
    entity.components[TransformComponent::class.java]?.setPosition(Vector3(center.x, y, center.z))
    entity.enabled = true
}

private fun applyHint(scene: ChessStageScene, hintMove: ChessMove?, showArc: Boolean) {
    placeOverlay(scene.hintFrom, hintMove?.from ?: -1, HINT_OVERLAY_Y)
    placeOverlay(scene.hintTo, hintMove?.to ?: -1, HINT_OVERLAY_Y)
    val arcVisible = hintMove != null && showArc
    if (hintMove == null || !arcVisible) {
        scene.arcBeads.forEach { it.enabled = false }
        scene.arcHead.enabled = false
        return
    }
    val points = ChessBoardLayout3D.hintArcPoints(hintMove.from, hintMove.to, HINT_ARC_BEADS)
    scene.arcBeads.forEachIndexed { i, bead ->
        bead.components[TransformComponent::class.java]?.setPosition(vec(points[i]))
        bead.enabled = true
    }
    // The arrow head hovers just above the destination: over the piece there when it is a capture.
    val destination = ChessBoardLayout3D.squareCenter(hintMove.to)
    val victim = hintMove.captured
    val clearance = if (victim != null && !hintMove.isEnPassant) ChessBoardLayout3D.pieceHeight(victim.type) else 0f
    scene.arcHead.components[TransformComponent::class.java]?.setPosition(
        Vector3(destination.x, destination.y + clearance + 0.020f, destination.z)
    )
    scene.arcHead.enabled = true
}

/** Pushes the current game, theme, hint and animation time into the scene. */
private fun applyStageState(
    scene: ChessStageScene,
    snapshot: StageSnapshot,
    theme: BoardTheme,
    hintMove: ChessMove?,
    showArc: Boolean,
    timeMs: Long
) {
    if (scene.appliedTheme != theme) {
        applyTheme(scene.materials, theme)
        scene.appliedTheme = theme
    }

    if (scene.appliedRevision != snapshot.revision || scene.appliedEpoch != snapshot.epoch) {
        // A new setup (scenario change or reset) re-places every piece; a move animates.
        val newSetup = scene.appliedEpoch != snapshot.epoch
        syncPieces(scene, snapshot.pieces)
        if (newSetup) scene.animator.clear()
        for (piece in snapshot.pieces) {
            val (target, scale) = PieceAnimator.restingPlace(piece)
            scene.animator.retarget(piece.id, target, scale, timeMs, snap = newSetup)
        }
        placeOverlay(scene.lastMoveFrom, snapshot.lastFrom, LAST_MOVE_OVERLAY_Y)
        placeOverlay(scene.lastMoveTo, snapshot.lastTo, LAST_MOVE_OVERLAY_Y)
        placeOverlay(scene.checkHalo, snapshot.checkSquare, CHECK_HALO_Y)
        scene.appliedRevision = snapshot.revision
        scene.appliedEpoch = snapshot.epoch
        scene.settled = false
    }

    val hintKey =
        if (hintMove == null) -1 else hintMove.from * 64 + hintMove.to + (if (showArc) 4096 else 0)
    if (scene.appliedHintKey != hintKey) {
        applyHint(scene, hintMove, showArc)
        scene.appliedHintKey = hintKey
    }

    if (!scene.settled) {
        var moving = false
        for ((id, node) in scene.byId) {
            val pose = scene.animator.pose(id, timeMs) ?: continue
            node.root.components[TransformComponent::class.java]?.apply {
                setPosition(vec(pose.position))
                setScaleVector(Vector3(pose.scale))
            }
            if (pose.moving) moving = true
        }
        if (!moving) scene.settled = true
    }

    if (snapshot.checkSquare >= 0) {
        // The halo pulses while the king is in check; on a mated king it rests at full size.
        val pulse = if (snapshot.gameOver) 1f else 0.94f + 0.12f * sin(timeMs / 170.0).toFloat()
        scene.checkHalo.components[TransformComponent::class.java]?.setScaleVector(Vector3(pulse, 1f, pulse))
    }
}

// ------------------------------------------------------------------ stage composable

/** The Mixed-Reality tabletop board: the same game as the 2D console, in 3D beside a HUD panel. */
@Composable
fun SpatialChessMixedStage() {
    val spatialNavigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()

    val revision = ChessGameStore.revision
    val epoch = ChessGameStore.setupEpoch
    val theme = ChessGameStore.theme
    val hintMove = ChessGameStore.hint?.bestMove
    val showArc = ChessGameStore.showHintArc
    val snapshot = remember(revision, epoch) { stageSnapshot(revision, epoch) }

    var sceneHandles by remember { mutableStateOf<ChessStageScene?>(null) }
    var frameTick by remember { mutableIntStateOf(0) }
    val tick = frameTick
    val sceneReady = sceneHandles != null

    // Frame loop: runs while pieces hop to their squares and while the check halo pulses.
    // A finished game (mate included) has nothing left to animate once the last hop has landed.
    LaunchedEffect(revision, epoch, sceneReady) {
        val until = nowMs() + PieceAnimator.DEFAULT_DURATION_MS + 400L
        val pulsing = snapshot.checkSquare >= 0 && !snapshot.gameOver
        while (true) {
            delay(FRAME_MS)
            frameTick++
            if (!pulsing && nowMs() > until) break
        }
    }

    // One instance for the life of the stage, so frame ticks do not recompose the HUD.
    val exitStage: () -> Unit =
        remember(spatialNavigator, scope) {
            {
                scope.launch {
                    ChessGameStore.isStageOpen = false
                    spatialNavigator.closeStage()
                    spatialNavigator.restoreWindowContainer()
                }
                Unit
            }
        }

    DisposableEffect(Unit) {
        ChessGameStore.isStageOpen = true
        onDispose {
            ChessGameStore.isStageOpen = false
            sceneHandles?.let { h ->
                h.hud?.removeFromParent()
                h.root.removeFromParent()
                h.root.takeIf { it.valid }?.destroy()
                h.kit.all.forEach { m -> m.takeIf { it.valid }?.close() }
            }
            sceneHandles = null
        }
    }

    SpatialView(
        modifier = Modifier,
        initial = { content, attachments ->
            // Eye-level HUD beside the board, angled toward the viewer, so the board stays unobstructed.
            val panelEntity = attachments.entity(HUD_ATTACHMENT_ID)?.apply {
                components[TransformComponent::class.java]?.apply {
                    val layout = ChessBoardLayout3D
                    setPosition(Vector3(layout.HUD_X, layout.HUD_Y, layout.HUD_Z))
                    setEulerAngles(EulerAngles(0f, layout.HUD_YAW_DEG, 0f))
                    setScaleVector(Vector3(layout.HUD_SCALE))
                }
                content.addEntity(this)
            }
            val scene = buildChessStageScene(content, panelEntity)
            applyStageState(scene, snapshot, theme, hintMove, showArc, nowMs())
            sceneHandles = scene
        },
        update = { _, _ ->
            sceneHandles?.let { scene ->
                // The frame counter changes while something moves, which re-runs this block:
                // it is read here as state and captured from the composition as a value.
                if (frameTick >= 0 && tick >= 0) {
                    applyStageState(scene, snapshot, theme, hintMove, showArc, nowMs())
                }
            }
        },
        attachments = {
            AttachmentPanel(id = HUD_ATTACHMENT_ID) {
                SpatialChessStageHud(onExit = exitStage)
            }
        }
    )
}

// ------------------------------------------------------------------ HUD

private val HudBackground = Color(0xF00B172B)

@Composable
private fun SpatialChessStageHud(onExit: () -> Unit) {
    val revision = ChessGameStore.revision
    val game = ChessGameStore.game
    val scenario = ChessGameStore.scenario
    val theme = ChessGameStore.theme
    val autoDemo = ChessGameStore.autoDemo
    val hint = ChessGameStore.hint
    val showArc = ChessGameStore.showHintArc
    val advice = ChessGameStore.coachAdvice
    val coachLoading = ChessGameStore.coachLoading
    val coachNote = ChessGameStore.coachNote
    val status = remember(revision) { game.status() }
    val statusLine = remember(revision) { game.statusLine() }
    val lastSan = remember(revision) { game.lastRecord?.san ?: "none" }
    val hintSan =
        remember(revision, hint) {
            hint?.bestMove?.let { game.position.toSan(it) }
        }

    Column(
        modifier = Modifier
            .width(460.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(HudBackground)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "SPATIALCHESS XR • 3D MIXED STAGE",
                style = PicoTheme.typography.labelMedium,
                color = AccentCyan,
                maxLines = 1
            )
            Badge {
                Text(text = if (status == GameStatus.ONGOING) "LIVE" else status.label.uppercase(), maxLines = 1)
            }
        }
        Text(
            text = scenario.title,
            style = PicoTheme.typography.titleSmall,
            color = TextPrimary,
            maxLines = 1,
            softWrap = false
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(CardColor)
                .semantics { contentDescription = "stage_status" }
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = statusLine,
                style = PicoTheme.typography.titleSmall,
                color = if (status == GameStatus.CHECK || status == GameStatus.CHECKMATE) AccentRed else AccentEmerald,
                maxLines = 1
            )
            Text(
                text = "Eval ${ChessGameStore.evalText()}   |   Last move: $lastSan   |   Ply ${game.moveCount}",
                style = PicoTheme.typography.bodySmall,
                color = TextPrimary,
                maxLines = 1
            )
            Text(
                text = when {
                    ChessGameStore.engineBusy -> "Engine thinking…"
                    hintSan == null -> "Hint arc: no hint yet"
                    showArc -> "Hint arc ON: $hintSan"
                    else -> "Hint arc OFF (hint $hintSan)"
                },
                style = PicoTheme.typography.bodySmall,
                color = Color(0xFF7DD3FC),
                maxLines = 1
            )
        }

        // Scenario pills: Classic, Mate-in-2, Endgame
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChessScenario.values().forEach { item ->
                ConsoleButton(
                    label = item.pill,
                    id = "stage_scenario_${item.id}",
                    modifier = Modifier.weight(1f),
                    selected = item == scenario,
                    onClick = { ChessGameStore.selectScenario(item) }
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ConsoleButton(
                label = "Play Best Move",
                id = "stage_play_best_move_btn",
                modifier = Modifier.weight(1f),
                onClick = { ChessGameStore.playBestMove() }
            )
            ConsoleButton(
                label = "AI Reply",
                id = "stage_ai_reply_btn",
                modifier = Modifier.weight(1f),
                onClick = { ChessGameStore.aiReply() }
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ConsoleButton(
                label = if (autoDemo) "Auto-Demo ON" else "Auto-Demo OFF",
                id = "stage_auto_demo_btn",
                modifier = Modifier.weight(1f),
                selected = autoDemo,
                onClick = { ChessGameStore.toggleAutoDemo() }
            )
            ConsoleButton(
                label = "Toggle Hint Arc",
                id = "stage_hint_arc_btn",
                modifier = Modifier.weight(1f),
                selected = hint != null && showArc,
                onClick = { ChessGameStore.toggleHintArc() }
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ConsoleButton(
                label = "Theme: ${theme.displayName}",
                id = "stage_theme_btn",
                modifier = Modifier.weight(1.6f),
                onClick = { ChessGameStore.cycleTheme() }
            )
            ConsoleButton(
                label = "AI Coach",
                id = "stage_ai_coach_btn",
                modifier = Modifier.weight(1f),
                selected = coachLoading,
                onClick = { ChessGameStore.requestCoach(CoachFocus.EXPLAIN) }
            )
        }

        // The coach answer always belongs to the position on the board: a move clears it.
        if (coachLoading || advice != null || coachNote.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(InsetColor)
                    .semantics { contentDescription = "stage_coach_summary" }
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (coachLoading || advice == null) "AI COACH" else "AI COACH • ${advice.sourceLabel.uppercase()}",
                    style = PicoTheme.typography.labelSmall,
                    color = AccentGold,
                    maxLines = 1
                )
                Text(
                    text = when {
                        coachLoading -> "Asking the AI Grandmaster Coach…"
                        advice != null -> advice.summary
                        else -> coachNote
                    },
                    style = PicoTheme.typography.bodySmall,
                    color = TextPrimary,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Button(
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "stage_exit_btn" },
            onClick = onExit
        ) {
            Text(text = "Exit 3D", maxLines = 1, softWrap = false)
        }
    }
}
