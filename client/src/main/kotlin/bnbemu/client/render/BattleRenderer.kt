package bnbemu.client.render

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.client.assets.NexonPixelFontRenderer
import bnbemu.client.assets.SpriteFrame
import bnbemu.client.assets.SpriteRepository
import bnbemu.client.bridge.FlameCellAnim
import bnbemu.client.bridge.PresentationBridge
import bnbemu.client.bridge.VisualEffect
import bnbemu.client.driver.BattleDriver
import bnbemu.client.driver.LocalPlayDriver
import bnbemu.data.ActiveItemKind
import bnbemu.data.TileKind
import bnbemu.domain.MAX_SESSION_SLOTS
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimBoard
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimMatchOutcome
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.utils.Disposable
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

data class RenderDebugOptions(
    var showGrid: Boolean = false,
    var showDangerMap: Boolean = false,
    var showHitboxes: Boolean = false,
    var useRealSprites: Boolean = true,
)

/**
 * 2.5D Y-Sort 战斗渲染器（Y-Down 坐标系，与 CA.exe `(40*col, 40*row+39)` 零换算误差）。
 *
 * - 支持原版 `.bin` 精灵（[SpriteRepository.usesRealSprites] = true）与占位几何双模式实时切换（F4）；
 * - Y-Sort 实体层按脚底 Y 统一排序，准确还原人物、箱子、多格建筑（如 `MastTileA`）与水泡的前后遮挡。
 */
class BattleRenderer : Disposable {

    val worldWidth: Float = 800f
    val worldHeight: Float = 600f

    val boardX: Float = 20f
    val boardY: Float = 40f
    val cellPx: Float = SimConfig.CELL_PX.toFloat()

    val timelineRect: Rectangle = Rectangle(20f, 576f, 600f, 14f)

    private val shape = ShapeRenderer()
    private val batch = SpriteBatch()
    private val whitePixel: Texture = Pixmap(1, 1, Pixmap.Format.RGBA8888).let { pm ->
        pm.setColor(Color.WHITE)
        pm.fill()
        Texture(pm).also { pm.dispose() }
    }
    private var boardFrameTex: Texture? = null
    private var boardFrameW: Int = -1
    private var boardFrameH: Int = -1

    // yDown=true 翻转 BitmapFont，使其在 Y-Down OrthographicCamera 下正向绘制
    private val font = BitmapFont(true).apply {
        data.setScale(0.95f)
    }
    private val smallFont = BitmapFont(true).apply {
        data.setScale(0.78f)
    }
    private val glyphLayout = GlyphLayout()
    // 对齐原版 CA.exe CGOIdTag (CFontMan fontFamily=1, style=2)：加载 CxUniGulim.fft 12x12 点阵像素字体 + 1px 描边
    private val pixelNameFont: NexonPixelFontRenderer? = NexonPixelFontRenderer.loadDefault()

    /**
     * 对齐原版 `CA.exe CPlayMap` 逐行分桶渲染顺序：
     * 先按 40px 网格行 [sortRow] 从上到下分桶；同行内按固定层级 [layer]
     *（0=方块 -> 1=道具 -> 2=水泡 -> 3=角色）绘制；同行同层内再按像素 [sortY] 与 [tieBreaker] 细排。
     */
    private data class SortItem(
        val sortRow: Int,
        val layer: Int,
        val sortY: Float,
        val tieBreaker: Int,
        val draw: () -> Unit,
    )

    private val sortComparator =
        compareBy<SortItem> { it.sortRow }
            .thenBy { it.layer }
            .thenBy { it.sortY }
            .thenBy { it.tieBreaker }

    private val sortQueue = ArrayList<SortItem>(256)
    private var flameCellScratch = arrayOfNulls<FlameCellAnim>(0)

    private fun sortRowOf(worldY: Float): Int = floor((worldY - boardY) / cellPx).toInt()

    fun render(
        camera: OrthographicCamera,
        driver: BattleDriver,
        bridge: PresentationBridge,
        sprites: SpriteRepository,
        alpha: Float,
        paused: Boolean,
        playbackSpeed: Float,
        debug: RenderDebugOptions,
        animTimeSec: Float,
        muted: Boolean = false,
    ) {
        val sim = driver.sim
        val tpl = driver.mapTemplate
        val board = sim.board
        val useSprites = sprites.usesRealSprites && debug.useRealSprites

        // 对齐原版 Game/CAStage.bin 窗口底色 RGB(10, 96, 183)
        Gdx.gl.glClearColor(10f / 255f, 96f / 255f, 183f / 255f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        Gdx.gl.glEnable(GL20.GL_BLEND)
        Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)

        shape.projectionMatrix = camera.combined
        batch.projectionMatrix = camera.combined

        // ====================================================================
        // Layer 0: 原版风格圆角斜切地图边框 + 顶部状态信息（位于角色与地图之下，确保最上行角色头部超出边框时不被裁切或遮挡）
        // ====================================================================
        val boardW = (sim.width * cellPx).toInt()
        val boardH = (sim.height * cellPx).toInt()
        val frameTex = ensureBoardFrameTexture(boardW, boardH)
        batch.begin()
        batch.setColor(Color.WHITE)
        batch.draw(
            frameTex,
            boardX - FRAME_PAD,
            boardY - FRAME_PAD,
            (boardW + FRAME_PAD * 2).toFloat(),
            (boardH + FRAME_PAD * 2).toFloat(),
        )
        // 顶部状态文字直接绘制在蓝色背景层上（先于实体绘制，不会盖住最上行角色的头顶）
        val stateTag = if (paused) "PAUSED" else if (driver is LocalPlayDriver) "LIVE" else "PLAY ${formatSpeed(playbackSpeed)}"
        val gfxTag = if (useSprites) "BIN" else "GEO"
        val muteTag = if (muted) " [MUTE]" else ""
        val headerText = if (driver is LocalPlayDriver) {
            val remainSec = ((driver.matchTimeoutMs - sim.elapsedMs).coerceAtLeast(0L) / 1000L).toInt()
            val mm = remainSec / 60
            val ss = remainSec % 60
            "${driver.modeLabel} | TIME ${String.format("%02d:%02d", mm, ss)} | $stateTag [$gfxTag]$muteTag"
        } else {
            val sec = sim.elapsedMs / 1000.0
            "${driver.modeLabel} | tick ${driver.currentTick}/${driver.totalTicks ?: "-"} (${String.format("%.1fs", sec)}) | $stateTag [$gfxTag]$muteTag"
        }
        font.setColor(0f, 0.14f, 0.34f, 0.85f)
        font.draw(batch, headerText, 15f, 10f)
        font.setColor(Color.WHITE)
        font.draw(batch, headerText, 14f, 9f)
        batch.end()

        // ====================================================================
        // Layer 0b: 地板层 + 固定地刺
        // ====================================================================
        if (!useSprites) {
            shape.begin(ShapeRenderer.ShapeType.Filled)
            for (r in 0 until sim.height) {
                for (c in 0 until sim.width) {
                    val initTile = tpl.initialTileAt(r, c)
                    val x = boardX + c * cellPx
                    val y = boardY + r * cellPx
                    shape.color = sprites.groundColor(initTile.groundTileId, r, c)
                    shape.rect(x, y, cellPx, cellPx)
                    if (board.isPinTileAt(r, c)) {
                        shape.setColor(0.75f, 0.22f, 0.22f, 0.9f)
                        shape.triangle(x + 12f, y + 28f, x + 20f, y + 10f, x + 28f, y + 28f)
                    }
                }
            }
            shape.end()
        }

        if (useSprites) {
            batch.begin()
            batch.setColor(Color.WHITE)
            for (r in 0 until sim.height) {
                for (c in 0 until sim.width) {
                    val initTile = tpl.initialTileAt(r, c)
                    val frame = sprites.groundFrame(initTile.groundTileId, animTimeSec)
                    if (frame != null) {
                        val anchorX = boardX + c * cellPx
                        val anchorY = boardY + r * cellPx + (cellPx - 1f)
                        drawSpriteFrame(frame, anchorX, anchorY)
                    } else {
                        batch.color = sprites.groundColor(initTile.groundTileId, r, c)
                        batch.draw(whitePixel, boardX + c * cellPx, boardY + r * cellPx, cellPx, cellPx)
                        batch.setColor(Color.WHITE)
                    }
                }
            }
            batch.end()
        }

        // ====================================================================
        // Layer 1: 方块左/底半透明阴影 + 可选 Debug 危险热力图 / 网格
        // ====================================================================
        val blockShadow = if (useSprites) sprites.blockShadowFrame() else null
        val actorShadow = if (useSprites) sprites.actorShadowFrame() else null

        if (useSprites && blockShadow != null) {
            batch.begin()
            batch.setColor(Color.WHITE)
            // 对齐原版 CA.exe (sub_477A51 / sub_47AD40 -> sub_67BAAD)：
            // 按每个方块 .bin 帧头自带的 shadowIndex 查 Shadow/Shadow.bin 对应帧（-1 表示无阴影），
            // 多格静态建筑仅在左下锚点格绘制一次，避免给圆弧柱体/无阴影建筑误套方形 Frame 2 阴影。
            for (r in 0 until sim.height) {
                for (c in 0 until sim.width) {
                    val kind = board.tileKindAt(r, c)
                    if (kind == TileKind.EMPTY || kind == TileKind.BREAKING_BOX) continue
                    val initTile = tpl.initialTileAt(r, c)
                    if (kind == TileKind.WALL && !initTile.isBlockAnchor) continue
                    val blockId = board.blockTileIdAt(r, c)
                    val blockFrame = sprites.blockFrame(blockId, animTimeSec)
                    val shadow = when {
                        blockFrame != null -> sprites.shadowFrame(blockFrame.shadowIndex)
                        kind == TileKind.BARBED_WIRE -> null
                        else -> blockShadow
                    } ?: continue
                    val slideOffset = if (kind == TileKind.MOVABLE_BOX) bridge.findSlidingBoxOffset(r, c) else null
                    val ox = slideOffset?.first ?: 0f
                    val oy = slideOffset?.second ?: 0f
                    val anchorX = boardX + c * cellPx + ox
                    val anchorY = boardY + r * cellPx + (cellPx - 1f) + oy
                    drawSpriteFrame(shadow, anchorX, anchorY)
                }
            }
            for (fx in bridge.effects) {
                if (fx !is VisualEffect.BoxBreak) continue
                val breakFrame = sprites.boxBreakFrame(fx.blockTileId, fx.elapsedMs) ?: continue
                val shadow = sprites.shadowFrame(breakFrame.shadowIndex) ?: continue
                val anchorX = boardX + fx.col * cellPx
                val anchorY = boardY + fx.row * cellPx + (cellPx - 1f)
                drawSpriteFrame(shadow, anchorX, anchorY)
            }
            batch.end()
        }

        if (debug.showDangerMap || !useSprites || actorShadow == null) {
            Gdx.gl.glEnable(GL20.GL_BLEND)
            Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
            shape.begin(ShapeRenderer.ShapeType.Filled)
            if (!useSprites || blockShadow == null) {
                for (r in 0 until sim.height) {
                    for (c in 0 until sim.width) {
                        val kind = board.tileKindAt(r, c)
                        if (kind == TileKind.EMPTY || kind == TileKind.BARBED_WIRE || kind == TileKind.BREAKING_BOX) continue
                        val slideOffset = if (kind == TileKind.MOVABLE_BOX) bridge.findSlidingBoxOffset(r, c) else null
                        val x = boardX + c * cellPx + (slideOffset?.first ?: 0f)
                        val y = boardY + r * cellPx + (slideOffset?.second ?: 0f)
                        shape.setColor(0f, 0f, 0f, 0.18f)
                        shape.rect(x - 5f, y + 3f, 5f, cellPx + 2f)
                        shape.rect(x, y + cellPx, cellPx, 5f)
                    }
                }
            }
            if (debug.showDangerMap) {
                val danger = sim.ensureDangerMapComputed()
                for (r in 0 until sim.height) {
                    for (c in 0 until sim.width) {
                        val d = danger[r * sim.width + c]
                        if (d != SimBoard.DANGER_SAFE) {
                            val fuseMs = sim.config.bombFuseMs.toInt().coerceAtLeast(1)
                            val urgency = 1f - (d.coerceIn(0, fuseMs) / fuseMs.toFloat())
                            shape.setColor(1f, 0.25f + (1f - urgency) * 0.65f, 0.1f, 0.22f + urgency * 0.40f)
                            shape.rect(boardX + c * cellPx + 1f, boardY + r * cellPx + 1f, cellPx - 2f, cellPx - 2f)
                        }
                    }
                }
            }
            if (!useSprites || actorShadow == null) {
                val itemShadowExpanded = itemBobOffsetPx(animTimeSec) > 0f
                for (i in 0 until board.activeItemCount) {
                    val cell = board.activeItemCellAt(i)
                    val r = board.rowOf(cell)
                    val c = board.colOf(cell)
                    if (bridge.findItemPopProgress(r, c) != null) continue
                    val cx = boardX + c * cellPx + cellPx * 0.5f
                    val cy = boardY + r * cellPx + cellPx - 15f
                    val w = if (itemShadowExpanded) 18f else 14f
                    val h = if (itemShadowExpanded) 9f else 7f
                    shape.setColor(0f, 0f, 0f, 0.32f)
                    shape.ellipse(cx - w * 0.5f, cy - h * 0.5f, w, h)
                }
                for (i in 0 until sim.activeBombCount) {
                    val b = sim.activeBombAt(i)
                    if (!b.active) continue
                    val slidePos = bridge.findSlidingBombAnchor(b.id)
                    val bx = slidePos?.first ?: (b.gridCol * cellPx)
                    val by = slidePos?.second ?: (b.gridRow * cellPx + (cellPx - 1f))
                    val cx = boardX + bx + cellPx * 0.5f
                    val cy = boardY + by - (cellPx - 1f) + cellPx * 0.80f
                    shape.setColor(0f, 0f, 0f, 0.30f)
                    shape.ellipse(cx - 14f, cy - 6f, 28f, 12f)
                }
                for (slotId in 0 until MAX_SESSION_SLOTS) {
                    val s = sim.slots[slotId]
                    if (!s.hasSeat || !s.isAlive) continue
                    val cx = boardX + bridge.interpPosX(slotId, alpha) + 20f
                    val cy = boardY + bridge.interpPosY(slotId, alpha) - 4f
                    shape.setColor(0f, 0f, 0f, 0.36f)
                    shape.ellipse(cx - 14f, cy - 6f, 28f, 12f)
                }
            }
            shape.end()
        }

        if (debug.showGrid) {
            Gdx.gl.glEnable(GL20.GL_BLEND)
            Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
            shape.begin(ShapeRenderer.ShapeType.Line)
            shape.setColor(1f, 1f, 1f, 0.20f)
            for (c in 0..sim.width) {
                val x = boardX + c * cellPx
                shape.line(x, boardY, x, boardY + sim.height * cellPx)
            }
            for (r in 0..sim.height) {
                val y = boardY + r * cellPx
                shape.line(boardX, y, boardX + sim.width * cellPx, y)
            }
            shape.end()
        }

        // ====================================================================
        // Layer 2: 水柱层（始终位于角色与实体之下）+ Y-Sort 实体层（墙/箱/草丛/铁丝网 + 地面道具 + 水泡 + 角色）
        // ====================================================================
        sortQueue.clear()

        if (useSprites) {
            enqueueSpriteEntities(driver, bridge, sprites, alpha, animTimeSec)
            sortQueue.sortWith(sortComparator)
            batch.begin()
            // Layer 2a: 原版定向水柱火焰精灵（对齐 CGOFlame sub_46CF29，绘制在实体与角色之下）
            val totalCells = sim.width * sim.height
            if (flameCellScratch.size != totalCells) {
                flameCellScratch = arrayOfNulls(totalCells)
            } else {
                flameCellScratch.fill(null)
            }
            for (anim in bridge.activeFlames) {
                val frameIdx = anim.currentFrame
                if (frameIdx < 0 || frameIdx >= anim.frameCount) continue
                if (anim.row !in 0 until sim.height || anim.col !in 0 until sim.width) continue
                flameCellScratch[anim.row * sim.width + anim.col] = anim
            }
            batch.setColor(Color.WHITE)
            for (r in 0 until sim.height) {
                for (c in 0 until sim.width) {
                    val anim = flameCellScratch[r * sim.width + c]
                    val anchorX = boardX + c * cellPx
                    val anchorY = boardY + r * cellPx + (cellPx - 1f)
                    if (anim != null) {
                        val flame = sprites.flameActionFrame(anim.actionId, anim.currentFrame)
                        if (flame != null) {
                            batch.setColor(Color.WHITE)
                            drawSpriteFrame(flame, anchorX, anchorY)
                            continue
                        }
                    }
                    // 兜底：仅在进度条直接 Seek 到爆炸中途时显示非旋转中心水花，避免正常播完尾帧闪回中心贴图
                    if (!bridge.allowSeekFlameFallback(sim.nowMs)) continue
                    val rem = board.flameRemainingMsAt(r, c, sim.nowMs)
                    if (rem <= 0) continue
                    val ratio = (rem.toFloat() / board.flameWindowMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
                    val flame = sprites.flameFrame(ratio)
                    if (flame != null) {
                        batch.setColor(Color.WHITE)
                        drawSpriteFrame(flame, anchorX, anchorY)
                    } else {
                        batch.setColor(0.22f, 0.78f, 1.0f, 0.75f * ratio)
                        batch.draw(whitePixel, boardX + c * cellPx + 2f, boardY + r * cellPx + 2f, cellPx - 4f, cellPx - 4f)
                    }
                }
            }
            // Layer 2a.5: 道具/水泡/角色脚底半透明阴影（Shadow/Shadow.bin Frame 7/8、4/5/6、0，位于水柱之上、实体之下）
            val itemShadow = sprites.itemShadowFrame(expanded = itemBobOffsetPx(animTimeSec) > 0f)
            if (itemShadow != null) {
                for (i in 0 until board.activeItemCount) {
                    val cell = board.activeItemCellAt(i)
                    val r = board.rowOf(cell)
                    val c = board.colOf(cell)
                    // 对齐 CA.exe CGOItem::RenderShadow (sub_47192D)：道具爆出缩放期间不绘制阴影
                    if (bridge.findItemPopProgress(r, c) != null) continue
                    val anchorX = boardX + c * cellPx
                    val anchorY = boardY + r * cellPx + (cellPx - 1f)
                    batch.setColor(Color.WHITE)
                    drawSpriteFrame(itemShadow, anchorX, anchorY)
                }
            }
            for (i in 0 until sim.activeBombCount) {
                val b = sim.activeBombAt(i)
                if (!b.active) continue
                val slidePos = bridge.findSlidingBombAnchor(b.id)
                val localX = slidePos?.first ?: (b.gridCol * cellPx)
                val localY = slidePos?.second ?: (b.gridRow * cellPx + (cellPx - 1f))
                if (isBombHiddenInPassable(sim, localX, localY)) continue
                val bombFrameIdx = bombFrameIndexFor(b.id, animTimeSec)
                val bombShadow = sprites.bombShadowFrame(bombFrameIdx) ?: actorShadow ?: continue
                val anchorX = boardX + localX
                val anchorY = boardY + localY
                batch.setColor(Color.WHITE)
                drawSpriteFrame(bombShadow, anchorX, anchorY)
            }
            batch.setColor(Color.WHITE)
            for (slotId in 0 until MAX_SESSION_SLOTS) {
                val s = sim.slots[slotId]
                if (!s.hasSeat || !s.isAlive) continue
                val localX = bridge.interpPosX(slotId, alpha)
                val localY = bridge.interpPosY(slotId, alpha)
                if (isActorHiddenInPassable(sim.board, localX, localY, s.isSpringJumping(sim.nowMs))) continue
                val rideCount = shipRideCount(s.isRiding, s.rideAnimLockUntilMs, sim.nowMs, alpha)
                val shadowShipSpec = when {
                    s.isTrapped -> null
                    s.isRiding -> s.stats.activeShipSpec
                    rideCount < 0f -> bridge.dismountingShipSpec(slotId)
                    else -> null
                }
                val shadow = if (shadowShipSpec != null) {
                    val shipFrame = sprites.shipFrame(
                        shipName = shadowShipSpec.name,
                        dir = s.lastMoveDir,
                        isMoving = s.isRiding && isActorMoving(s.action),
                        animTimeSec = bridge.actionElapsedMs(slotId) / 1000f,
                    )
                    if (shipFrame != null) {
                        sprites.shadowFrame(shipFrame.shadowIndex)
                    } else {
                        actorShadow
                    }
                } else {
                    actorShadow
                } ?: continue
                val px = boardX + localX
                val py = boardY + localY
                drawSpriteFrame(shadow, px, py)
            }
            if (actorShadow != null) {
                for (fx in bridge.effects) {
                    if (fx !is VisualEffect.ActorDie) continue
                    if (isActorHiddenInPassable(sim.board, fx.posX, fx.posY)) continue
                    // 死亡动画闪烁空帧（帧 13）期间同步隐藏脚底阴影
                    if (sprites.actorDieFrames(fx.slotId, fx.bomberId, fx.elapsedMs) == null) continue
                    drawSpriteFrame(actorShadow, boardX + fx.posX, boardY + fx.posY)
                }
            }
            // Layer 2b: Y-Sort 实体层（角色/建筑/箱子/道具/水泡均在水柱之上）
            batch.setColor(Color.WHITE)
            for (item in sortQueue) {
                item.draw()
            }
            batch.setColor(Color.WHITE)
            batch.end()
        } else {
            enqueuePlaceholderEntities(driver, bridge, sprites, alpha, animTimeSec)
            sortQueue.sortWith(sortComparator)
            shape.begin(ShapeRenderer.ShapeType.Filled)
            // Layer 2a: 占位火焰（绘制在角色与实体之下）
            for (r in 0 until sim.height) {
                for (c in 0 until sim.width) {
                    val rem = board.flameRemainingMsAt(r, c, sim.nowMs)
                    if (rem <= 0) continue
                    val ratio = (rem.toFloat() / board.flameWindowMs.coerceAtLeast(1L)).coerceIn(0.15f, 1f)
                    val x = boardX + c * cellPx
                    val y = boardY + r * cellPx
                    shape.setColor(0.22f, 0.78f, 1.0f, 0.78f * ratio)
                    shape.rect(x + 2f, y + 2f, cellPx - 4f, cellPx - 4f)
                    shape.setColor(0.82f, 0.96f, 1.0f, 0.90f * ratio)
                    val inset = 8f + (1f - ratio) * 6f
                    shape.rect(x + inset, y + inset, cellPx - inset * 2f, cellPx - inset * 2f)
                }
            }
            // Layer 2b: Y-Sort 实体层
            for (item in sortQueue) {
                item.draw()
            }
            shape.end()
        }

        // ====================================================================
        // Layer 3b: 瞬态特效 + 可选 Debug Hitbox
        // ====================================================================
        Gdx.gl.glEnable(GL20.GL_BLEND)
        Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
        shape.begin(ShapeRenderer.ShapeType.Filled)
        for (fx in bridge.effects) {
            if (fx is VisualEffect.BoxBreak) {
                // 原版精灵模式下若该方块具备专用的炸毁动画资源，已在 Layer 2b 按 Y-Sort 绘制（含闪烁空帧），此处仅做占位/缺失资源兜底
                if (useSprites && sprites.hasBoxBreakAnim(fx.blockTileId)) continue
                val t = (fx.elapsedMs / fx.durationMs).coerceIn(0f, 1f)
                val cx = boardX + fx.col * cellPx + cellPx * 0.5f
                val cy = boardY + fx.row * cellPx + cellPx * 0.5f
                val spread = 6f + t * 14f
                val size = (8f * (1f - t)).coerceAtLeast(2f)
                shape.setColor(0.84f, 0.58f, 0.30f, 1f - t)
                shape.rect(cx - spread, cy - spread, size, size)
                shape.rect(cx + spread - size, cy - spread, size, size)
                shape.rect(cx - spread, cy + spread - size, size, size)
                shape.rect(cx + spread - size, cy + spread - size, size, size)
            }
        }
        shape.end()

        shape.begin(ShapeRenderer.ShapeType.Line)
        for (fx in bridge.effects) {
            when (fx) {
                is VisualEffect.RingPulse -> {
                    if (useSprites && fx.placeholderOnly) continue
                    val t = (fx.elapsedMs / fx.durationMs).coerceIn(0f, 1f)
                    shape.setColor(fx.r, fx.g, fx.b, 1f - t)
                    shape.circle(boardX + fx.worldX, boardY + fx.worldY, 6f + fx.maxRadius * t)
                }
                is VisualEffect.DartShot -> {
                    if (useSprites && sprites.thrownDartFrame(fx.dirIndex) != null) continue
                    val t = (fx.elapsedMs / fx.durationMs).coerceIn(0f, 1f)
                    val dx = when (fx.dirIndex) { 0 -> -1f; 2 -> 1f; else -> 0f }
                    val dy = when (fx.dirIndex) { 1 -> -1f; 3 -> 1f; else -> 0f }
                    val sx = boardX + fx.startX + 20f
                    val sy = boardY + fx.startY
                    val ex = sx + dx * fx.rangePx * t
                    val ey = sy + dy * fx.rangePx * t
                    shape.setColor(1f, 0.95f, 0.3f, 1f - t * 0.5f)
                    shape.line(sx, sy, ex, ey)
                }
                else -> Unit
            }
        }

        if (debug.showHitboxes) {
            for (slotId in 0 until MAX_SESSION_SLOTS) {
                val s = sim.slots[slotId]
                if (!s.hasSeat || !s.isAlive) continue
                val hx = boardX + s.posX + SimConfig.FLAME_HITBOX_OFFSET_X
                val hy = boardY + s.posY + SimConfig.FLAME_HITBOX_OFFSET_Y
                shape.setColor(0.2f, 1f, 0.3f, 0.9f)
                shape.rect(hx, hy, SimConfig.FLAME_HITBOX_WIDTH.toFloat(), SimConfig.FLAME_HITBOX_HEIGHT.toFloat())
            }
        }
        shape.end()

        // 棋盘文字叠加（网格坐标、箱子多击耐久、占位模式道具标签、角色编号）
        batch.begin()
        if (debug.showGrid) {
            smallFont.setColor(1f, 1f, 1f, 0.55f)
            for (c in 0 until sim.width) {
                smallFont.draw(batch, "$c", boardX + c * cellPx + 14f, boardY + 2f)
            }
            for (r in 0 until sim.height) {
                smallFont.draw(batch, "$r", boardX + 2f, boardY + r * cellPx + 14f)
            }
        }
        if (!useSprites) {
            for (r in 0 until sim.height) {
                for (c in 0 until sim.width) {
                    val hp = board.tileHpAt(r, c)
                    if (hp > 1 && board.tileKindAt(r, c).destructible) {
                        smallFont.setColor(1f, 0.95f, 0.6f, 1f)
                        smallFont.draw(batch, "$hp", boardX + c * cellPx + 16f, boardY + r * cellPx + 12f)
                    }
                }
            }
            for (i in 0 until board.activeItemCount) {
                val cell = board.activeItemCellAt(i)
                val r = board.rowOf(cell)
                val c = board.colOf(cell)
                val label = sprites.itemShortLabel(board.activeItemTypeAt(i))
                smallFont.setColor(Color.WHITE)
                smallFont.draw(batch, label, boardX + c * cellPx + 14f, boardY + r * cellPx + 14f)
            }
        }
        for (slotId in 0 until MAX_SESSION_SLOTS) {
            val s = sim.slots[slotId]
            if (!s.hasSeat || !s.isAlive) continue
            val localX = bridge.interpPosX(slotId, alpha)
            val localY = bridge.interpPosY(slotId, alpha)
            val jumping = s.isSpringJumping(sim.nowMs)
            if (isActorHiddenInPassable(sim.board, localX, localY, jumping)) continue
            val px = boardX + localX
            val py = boardY + localY
            val rideLift = if (s.isRiding) NAME_TAG_RIDE_LIFT else 0f
            val jumpLift = if (jumping) 16f else 0f
            val trapBobY = if (s.isTrapped) trappedSwayBob(bridge.trappedElapsedMs(slotId)).second else 0f
            val centerX = px + cellPx * 0.5f
            val baseOffsetY = if (useSprites) NAME_TAG_OFFSET_Y else 48f
            val drawY = py - baseOffsetY - rideLift - jumpLift + trapBobY
            val name = driver.slotDisplayName(slotId)
            val textColor = if (slotId == 0) SELF_NAME_COLOR else OTHER_NAME_COLOR
            drawCharacterNameTag(name, centerX, drawY, textColor)
        }
        batch.end()

        // ====================================================================
        // Layer 4: HUD
        // ====================================================================
        renderHud(driver, bridge, sprites)
    }

    private fun enqueueSpriteEntities(
        driver: BattleDriver,
        bridge: PresentationBridge,
        sprites: SpriteRepository,
        alpha: Float,
        animTimeSec: Float,
    ) {
        val sim = driver.sim
        val tpl = driver.mapTemplate
        val board = sim.board

        // 方块层（多格建筑只在左下锚点格绘制一次，避免重复叠画）
        for (r in 0 until sim.height) {
            for (c in 0 until sim.width) {
                val kind = board.tileKindAt(r, c)
                if (kind == TileKind.EMPTY || kind == TileKind.BREAKING_BOX) continue
                val initTile = tpl.initialTileAt(r, c)
                if (kind == TileKind.WALL && !initTile.isBlockAnchor) continue
                val blockId = board.blockTileIdAt(r, c)
                val slideOffset = if (kind == TileKind.MOVABLE_BOX) bridge.findSlidingBoxOffset(r, c) else null
                val ox = slideOffset?.first ?: 0f
                val oy = slideOffset?.second ?: 0f
                val anchorX = boardX + c * cellPx + ox
                val anchorY = boardY + r * cellPx + (cellPx - 1f) + oy
                val hp = board.tileHpAt(r, c)
                val shake = if (kind == TileKind.PASSABLE_HIDE) bridge.findTileShake(r, c) else null
                val damageShake = if (kind.destructible) bridge.findBoxDamageShake(r, c) else null
                val frame = when {
                    shake != null ->
                        sprites.tileShakeFrame(blockId, shake.horizontalMove, shake.elapsedMs)
                            ?: sprites.blockFrame(blockId, animTimeSec)
                    damageShake != null ->
                        sprites.boxDamageShakeFrame(blockId, damageShake.hpBeforeHit, damageShake.elapsedMs)
                            ?: sprites.blockFrame(blockId, animTimeSec, hp)
                    kind.destructible ->
                        sprites.blockFrame(blockId, animTimeSec, hp)
                    else ->
                        sprites.blockFrame(blockId, animTimeSec)
                }
                sortQueue += SortItem(sortRow = sortRowOf(anchorY), layer = 0, sortY = anchorY, tieBreaker = c) {
                    if (frame != null) {
                        batch.setColor(Color.WHITE)
                        drawSpriteFrame(frame, anchorX, anchorY)
                    } else {
                        batch.color = if (kind == TileKind.WALL) sprites.wallColor(blockId) else sprites.boxColor(blockId, hp)
                        batch.draw(whitePixel, anchorX + 2f, anchorY - cellPx + 3f, cellPx - 4f, cellPx - 4f)
                        batch.setColor(Color.WHITE)
                    }
                }
            }
        }

        // 方块炸毁动画（按原版 ObjectTable.bin Broken 动作播放，置于同格块层以保持正确 Y-Sort 遮挡关系）
        for (fx in bridge.effects) {
            if (fx !is VisualEffect.BoxBreak) continue
            val frame = sprites.boxBreakFrame(fx.blockTileId, fx.elapsedMs) ?: continue
            val anchorX = boardX + fx.col * cellPx
            val anchorY = boardY + fx.row * cellPx + (cellPx - 1f)
            sortQueue += SortItem(sortRow = fx.row, layer = 0, sortY = anchorY, tieBreaker = fx.col) {
                batch.setColor(Color.WHITE)
                drawSpriteFrame(frame, anchorX, anchorY)
            }
        }

        // 地面道具（爆出前 5 tick 从极小缩放到正常大小，之后按原版 60 tick ±3px 周期浮动，外缘带 1px 白/淡红 3:1 瞬切描边）
        val itemOutlinePhase = ((animTimeSec % ITEM_OUTLINE_PERIOD_SEC) + ITEM_OUTLINE_PERIOD_SEC) % ITEM_OUTLINE_PERIOD_SEC
        val itemOutlineIsPink = itemOutlinePhase >= ITEM_OUTLINE_PERIOD_SEC * ITEM_OUTLINE_WHITE_RATIO
        val itemOutlineG = if (itemOutlineIsPink) ITEM_OUTLINE_PINK_G else 1f
        val itemOutlineB = if (itemOutlineIsPink) ITEM_OUTLINE_PINK_B else 1f
        val itemBob = itemBobOffsetPx(animTimeSec)
        for (i in 0 until board.activeItemCount) {
            val cell = board.activeItemCellAt(i)
            val r = board.rowOf(cell)
            val c = board.colOf(cell)
            if (bridge.isItemPopWaiting(r, c)) continue
            val itemType = board.activeItemTypeAt(i)
            val anchorX = boardX + c * cellPx
            val anchorY = boardY + r * cellPx + (cellPx - 1f)
            val popT = bridge.findItemPopProgress(r, c)
            val bob = if (popT != null) 0f else itemBob
            val frame = sprites.itemFrame(itemType, animTimeSec)
            val outlineFrame = if (frame != null) sprites.itemOutlineFrame(itemType, animTimeSec) else null
            sortQueue += SortItem(sortRow = r, layer = 1, sortY = anchorY, tieBreaker = c) {
                if (frame != null) {
                    if (popT != null) {
                        val scale = 0.08f + 0.92f * popT
                        val drawX = anchorX - frame.pivotX
                        val drawY = anchorY - frame.pivotY
                        val centerX = drawX + frame.width * 0.5f
                        val targetCenterY = drawY + frame.height * 0.5f
                        val startCenterY = anchorY - cellPx * 0.5f
                        val centerY = startCenterY + (targetCenterY - startCenterY) * popT
                        val w = frame.width * scale
                        val h = frame.height * scale
                        if (outlineFrame != null) {
                            val ow = outlineFrame.width * scale
                            val oh = outlineFrame.height * scale
                            batch.setColor(1f, itemOutlineG, itemOutlineB, 1f)
                            batch.draw(outlineFrame.region, centerX - ow * 0.5f, centerY - oh * 0.5f, ow, oh)
                        }
                        batch.setColor(Color.WHITE)
                        batch.draw(frame.region, centerX - w * 0.5f, centerY - h * 0.5f, w, h)
                    } else {
                        if (outlineFrame != null) {
                            batch.setColor(1f, itemOutlineG, itemOutlineB, 1f)
                            drawSpriteFrame(outlineFrame, anchorX, anchorY + bob)
                        }
                        batch.setColor(Color.WHITE)
                        drawSpriteFrame(frame, anchorX, anchorY + bob)
                    }
                } else {
                    val scale = if (popT != null) (0.08f + 0.92f * popT) else 1f
                    val s = 20f * scale
                    batch.color = sprites.itemColor(itemType)
                    batch.draw(whitePixel, anchorX + 20f - s * 0.5f, anchorY - 18f - s * 0.5f + bob, s, s)
                    batch.setColor(Color.WHITE)
                }
            }
        }

        // 活跃水泡
        for (i in 0 until sim.activeBombCount) {
            val b = sim.activeBombAt(i)
            if (!b.active) continue
            val slidePos = bridge.findSlidingBombAnchor(b.id)
            val localX = slidePos?.first ?: (b.gridCol * cellPx)
            val localY = slidePos?.second ?: (b.gridRow * cellPx + (cellPx - 1f))
            if (isBombHiddenInPassable(sim, localX, localY)) continue
            val anchorX = boardX + localX
            val anchorY = boardY + localY
            val bombFrameIdx = bombFrameIndexFor(b.id, animTimeSec)
            val frame = sprites.bombFrameAt(bombFrameIdx) ?: sprites.bombFrame(animTimeSec + b.id * 0.18f)
            sortQueue += SortItem(sortRow = sortRowOf(anchorY), layer = 2, sortY = anchorY, tieBreaker = b.id) {
                if (frame != null) {
                    batch.setColor(Color.WHITE)
                    drawSpriteFrame(frame, anchorX, anchorY)
                } else {
                    batch.setColor(0.2f, 0.65f, 1f, 0.95f)
                    batch.draw(whitePixel, anchorX + 6f, anchorY - 34f, 28f, 28f)
                    batch.setColor(Color.WHITE)
                }
            }
        }

        // 角色（LayerStatic + 换色 LayerAdjust + 受困挣扎/水泡包裹）
        for (slotId in 0 until MAX_SESSION_SLOTS) {
            val s = sim.slots[slotId]
            if (!s.hasSeat || !s.isAlive) continue
            val localX = bridge.interpPosX(slotId, alpha)
            val localY = bridge.interpPosY(slotId, alpha)
            val jumping = s.isSpringJumping(sim.nowMs)
            if (isActorHiddenInPassable(sim.board, localX, localY, jumping)) continue
            val px = boardX + localX
            val py = boardY + localY
            val jumpLift = if (jumping) 16f else 0f
            val invuln = s.isRescueInvulnActive(sim.nowMs) || sim.nowMs < s.dismountInvulnUntilMs
            val blinkAlpha = if (invuln && ((animTimeSec * 16f).toInt() and 1) == 0) 0.45f else 1f

            if (s.isTrapped) {
                val trappedMs = bridge.trappedElapsedMs(slotId)
                val trappedLayers = sprites.actorTrappedFrames(slotId, s.bomberId, trappedMs)
                val bubble = sprites.bubbleLockFrame(trappedMs)
                val bubbleAlpha = bubbleLockAlpha(trappedMs)
                val (swayX, bobY) = trappedSwayBob(trappedMs)

                sortQueue += SortItem(sortRow = sortRowOf(py), layer = 3, sortY = py, tieBreaker = slotId) {
                    batch.setColor(1f, 1f, 1f, blinkAlpha)
                    if (trappedLayers != null) {
                        // 对齐 CA.exe CGOBomber_DrawTrappedBubble：气泡内角色缩至 85% 并随气泡轻晃
                        trappedLayers.first?.let {
                            drawScaledSpriteFrame(it, px, py - jumpLift, TRAPPED_CHAR_SCALE, swayX, bobY - 5f)
                        }
                        trappedLayers.second?.let {
                            drawScaledSpriteFrame(it, px, py - jumpLift, TRAPPED_CHAR_SCALE, swayX, bobY - 5f)
                        }
                    } else {
                        val c = sprites.slotColor(slotId)
                        batch.setColor(c.r, c.g, c.b, blinkAlpha)
                        batch.draw(whitePixel, px + 8f + swayX, py - 36f - jumpLift + bobY, 24f, 34f)
                    }
                    if (bubble != null) {
                        batch.setColor(1f, 1f, 1f, bubbleAlpha)
                        drawSpriteFrame(bubble, px, py - jumpLift + bobY)
                    }
                    batch.setColor(Color.WHITE)
                }
            } else {
                val rideCount = shipRideCount(s.isRiding, s.rideAnimLockUntilMs, sim.nowMs, alpha)
                val isDismounting = !s.isRiding && rideCount < 0f
                val isReleasing = !s.isRiding && !isDismounting &&
                    (s.isReleaseAnimLocked(sim.nowMs) || s.action == BotMoveDirection.RELEASE_ACTION)
                val isMoving = s.isRiding && isActorMoving(s.action) || (!s.isRiding && !isDismounting && !isReleasing && isActorMoving(s.action))
                val isRidingPose = s.isRiding || isDismounting
                val rideJumpY = rideJumpOffsetY(rideCount)
                val actionAnimTimeSec = bridge.actionElapsedMs(slotId) / 1000f
                val layers = if (isReleasing) {
                    val releaseRemMs = (s.releaseAnimLockUntilMs - sim.nowMs).coerceAtLeast(0L)
                    val releaseElapsedMs = ((sim.config.releaseAnimLockMs - releaseRemMs).coerceAtLeast(0L) +
                        alpha.coerceIn(0f, 1f) * SimConfig.CLIENT_TICK_MS).coerceAtMost(sim.config.releaseAnimLockMs.toFloat())
                    sprites.actorReleaseFrames(
                        slotId = slotId,
                        bomberId = s.bomberId,
                        elapsedMs = releaseElapsedMs,
                    )
                } else {
                    sprites.actorFrames(
                        slotId = slotId,
                        bomberId = s.bomberId,
                        dir = s.lastMoveDir,
                        isMoving = isMoving,
                        isRiding = isRidingPose,
                        animTimeSec = actionAnimTimeSec,
                    )
                }
                val activeShipSpec = when {
                    s.isRiding -> s.stats.activeShipSpec
                    isDismounting -> bridge.dismountingShipSpec(slotId)
                    else -> null
                }
                val shipFrame = if (activeShipSpec != null && isShipVisibleForRideCount(rideCount)) {
                    sprites.shipFrame(
                        shipName = activeShipSpec.name,
                        dir = s.lastMoveDir,
                        isMoving = s.isRiding && isMoving,
                        animTimeSec = actionAnimTimeSec,
                    )
                } else {
                    null
                }
                // 对齐 CA.exe CGOShip::Load (sub_47605E) + CGOBomber::Render (sub_45CDDC/sub_45CDB5)：
                // tier == 2（飞碟/破飞碟/母鸡等）绘制在角色之前（前景遮挡角色），其余坐骑绘制在角色之后（背底）。
                val shipInFront = activeShipSpec != null && activeShipSpec.tier == 2
                // 下马期间原版仅闪烁坐骑（sub_45DFAE），角色本身不闪烁
                val actorAlpha = if (isDismounting && activeShipSpec != null) {
                    if (s.isRescueInvulnActive(sim.nowMs)) blinkAlpha else 1f
                } else {
                    blinkAlpha
                }

                sortQueue += SortItem(sortRow = sortRowOf(py), layer = 3, sortY = py, tieBreaker = slotId) {
                    batch.setColor(1f, 1f, 1f, actorAlpha)
                    if (shipFrame != null && !shipInFront) {
                        drawSpriteFrame(shipFrame, px, py - jumpLift)
                    }
                    if (layers != null) {
                        for (frame in layers) {
                            drawSpriteFrame(frame, px, py - jumpLift + rideJumpY)
                        }
                    } else {
                        val c = sprites.slotColor(slotId)
                        batch.setColor(c.r, c.g, c.b, actorAlpha)
                        batch.draw(whitePixel, px + 8f, py - 36f - jumpLift + rideJumpY, 24f, 34f)
                    }
                    if (shipFrame != null && shipInFront) {
                        batch.setColor(1f, 1f, 1f, actorAlpha)
                        drawSpriteFrame(shipFrame, px, py - jumpLift)
                    }
                    batch.setColor(Color.WHITE)
                }
            }
        }

        // 被杀角色死亡动画（01 Die：挣扎 -> 倒地 -> 躺地闪烁直至消失）与水泡破裂动画（ExpKill / ExpLive）
        for (fx in bridge.effects) {
            when (fx) {
                is VisualEffect.ActorDie -> {
                    if (isActorHiddenInPassable(sim.board, fx.posX, fx.posY)) continue
                    val layers = sprites.actorDieFrames(fx.slotId, fx.bomberId, fx.elapsedMs) ?: continue
                    val px = boardX + fx.posX
                    val py = boardY + fx.posY
                    sortQueue += SortItem(sortRow = sortRowOf(py), layer = 3, sortY = py, tieBreaker = fx.slotId) {
                        batch.setColor(Color.WHITE)
                        layers.first?.let { drawSpriteFrame(it, px, py) }
                        layers.second?.let { drawSpriteFrame(it, px, py) }
                    }
                }
                is VisualEffect.BubblePop -> {
                    val popFrame = sprites.bubblePopFrame(fx.killed, fx.elapsedMs) ?: continue
                    val px = boardX + fx.posX
                    val py = boardY + fx.posY
                    sortQueue += SortItem(sortRow = sortRowOf(py), layer = 3, sortY = py + 0.5f, tieBreaker = 100) {
                        batch.setColor(1f, 1f, 1f, BUBBLE_POP_ALPHA)
                        drawSpriteFrame(popFrame, px, py)
                        batch.setColor(Color.WHITE)
                    }
                }
                is VisualEffect.DartShot -> {
                    val dartFrame = sprites.thrownDartFrame(fx.dirIndex) ?: continue
                    val dx = when (fx.dirIndex) { 0 -> -1f; 2 -> 1f; else -> 0f }
                    val dy = when (fx.dirIndex) { 1 -> -1f; 3 -> 1f; else -> 0f }
                    val traveled = (fx.elapsedMs * PresentationBridge.DART_SPEED_PX_PER_MS)
                        .coerceIn(0f, fx.rangePx.toFloat())
                    val px = boardX + fx.startX + dx * traveled
                    val py = boardY + fx.startY + dy * traveled
                    sortQueue += SortItem(sortRow = sortRowOf(py), layer = 4, sortY = py, tieBreaker = 200) {
                        batch.setColor(Color.WHITE)
                        drawSpriteFrame(dartFrame, px, py)
                    }
                }
                else -> Unit
            }
        }
    }

    private fun isBombHiddenInPassable(sim: BattleSimulation, localAnchorX: Float, localAnchorY: Float): Boolean {
        val col = floor((localAnchorX + cellPx * 0.5f) / cellPx).toInt()
        val row = floor((localAnchorY - (cellPx * 0.5f - 1f)) / cellPx).toInt()
        return sim.board.isHideTileAt(row, col)
    }

    private fun isActorMoving(action: Int): Boolean =
        (BotMoveDirection.isWalkAction(action) && action >= BotMoveDirection.WALK_MOVE_BASE) ||
            (BotMoveDirection.isRideAction(action) && action < BotMoveDirection.RIDE_IDLE_BASE)

    /**
     * 对齐原版 `CGOBomber_DrawTrappedBubble`：
     * - 前 12 tick（360ms）水泡包裹期间不晃动；
     * - 完整包住后横向 `[-1, +1]px`（30 tick 周期）、纵向 `[-3, +3]px`（60 tick 周期）三角波漂浮。
     */
    private fun trappedSwayBob(elapsedMs: Float): Pair<Float, Float> {
        if (elapsedMs < NexonBinSpriteRepository.BUBBLE_LOCK_WRAP_MS) return 0f to 0f
        val tick = (elapsedMs / SimConfig.CLIENT_TICK_MS).toInt().coerceAtLeast(0)
        val phaseY = (tick % 60) / 5
        val bobY = (if (phaseY > 5) 9 - phaseY else phaseY - 3).toFloat()
        val phaseX = (tick % 30) / 5
        val swayX = (if (phaseX > 2) 4 - phaseX else phaseX - 1).toFloat()
        return swayX to bobY
    }

    /**
     * 对齐原版 `CGOBomber_Render` (`0x465194`) + `CGOBubble_Render` (`0x45CF30`)：
     * - 单次 `CGOBubble_Render` 在前 150 tick（4.5s）使用 `128/256 (0.5)`，150..200 tick 线性升至 `256/256 (1.0)`；
     * - 受困时原版在 `CGOBomber_DrawTrappedBubble` 与 `m_goBubble.visible` 分支各绘制一次水泡，
     *   两次叠画等效透明度为 `1 - (1 - a)^2`（前 4.5s 为 **0.75**，随后渐浓至 **1.0**）。
     */
    private fun bubbleLockAlpha(elapsedMs: Float): Float {
        val tick = (elapsedMs / SimConfig.CLIENT_TICK_MS).toInt().coerceAtLeast(0)
        val singlePass = if (tick <= 150) {
            128f / 256f
        } else {
            val raw = 128 + 110 * (tick - 150) / 50
            raw.coerceAtMost(256) / 256f
        }
        val inv = 1f - singlePass
        return 1f - inv * inv
    }

    private fun drawScaledSpriteFrame(
        frame: SpriteFrame,
        anchorX: Float,
        anchorY: Float,
        scale: Float,
        offsetX: Float,
        offsetY: Float,
    ) {
        // 以角色脚底水平中心 (anchorX + 20, anchorY) 为统一缩放原点，确保 Static/Adjust 双层严格对齐无错位
        val drawX = (anchorX + 20f + offsetX) + (-frame.pivotX - 20f) * scale
        val drawY = (anchorY + offsetY) - frame.pivotY * scale
        batch.draw(
            frame.region,
            drawX,
            drawY,
            frame.width * scale,
            frame.height * scale,
        )
    }

    private fun bombFrameIndexFor(bombId: Int, animTimeSec: Float): Int =
        ((animTimeSec * BOMB_ANIM_FPS).toInt() + bombId) and 3

    private fun drawSpriteFrame(frame: SpriteFrame, anchorX: Float, anchorY: Float) {
        batch.draw(
            frame.region,
            anchorX - frame.pivotX,
            anchorY - frame.pivotY,
            frame.width.toFloat(),
            frame.height.toFloat(),
        )
    }

    private fun enqueuePlaceholderEntities(
        driver: BattleDriver,
        bridge: PresentationBridge,
        sprites: SpriteRepository,
        alpha: Float,
        animTimeSec: Float,
    ) {
        val sim = driver.sim
        val board = sim.board

        for (r in 0 until sim.height) {
            for (c in 0 until sim.width) {
                val kind = board.tileKindAt(r, c)
                if (kind == TileKind.EMPTY || kind == TileKind.BREAKING_BOX) continue
                val blockId = board.blockTileIdAt(r, c)
                val hp = board.tileHpAt(r, c)
                val slideOffset = if (kind == TileKind.MOVABLE_BOX) bridge.findSlidingBoxOffset(r, c) else null
                val shake = if (kind == TileKind.PASSABLE_HIDE) bridge.findTileShake(r, c) else null
                val shakeAmp = if (shake != null && shake.durationMs > 0f) {
                    val p = (shake.elapsedMs / shake.durationMs).coerceIn(0f, 1f)
                    sin(p * Math.PI.toFloat() * 3f) * 3.5f
                } else {
                    0f
                }
                val ox = (slideOffset?.first ?: 0f) + if (shake != null && !shake.horizontalMove) shakeAmp else 0f
                val oy = (slideOffset?.second ?: 0f) + if (shake != null && shake.horizontalMove) shakeAmp else 0f
                val baseX = boardX + c * cellPx + ox
                val baseY = boardY + r * cellPx + oy
                val anchorY = baseY + (cellPx - 1f)
                sortQueue += SortItem(sortRow = sortRowOf(anchorY), layer = 0, sortY = anchorY, tieBreaker = c) {
                    drawPlaceholderTileBlock(sprites, kind, blockId, hp, baseX, baseY)
                }
            }
        }

        val itemBob = itemBobOffsetPx(animTimeSec)
        for (i in 0 until board.activeItemCount) {
            val cell = board.activeItemCellAt(i)
            val r = board.rowOf(cell)
            val c = board.colOf(cell)
            if (bridge.isItemPopWaiting(r, c)) continue
            val itemType = board.activeItemTypeAt(i)
            val cx = boardX + c * cellPx + cellPx * 0.5f
            val cy = boardY + r * cellPx + cellPx * 0.52f
            val popT = bridge.findItemPopProgress(r, c)
            val scale = if (popT != null) (0.08f + 0.92f * popT) else 1f
            val bob = if (popT != null) 0f else itemBob
            sortQueue += SortItem(sortRow = r, layer = 1, sortY = boardY + (r + 1) * cellPx - 1f, tieBreaker = c) {
                drawPlaceholderItem(sprites, cx, cy + bob, itemType, scale)
            }
        }

        for (i in 0 until sim.activeBombCount) {
            val b = sim.activeBombAt(i)
            if (!b.active) continue
            val slidePos = bridge.findSlidingBombAnchor(b.id)
            val bx = slidePos?.first ?: (b.gridCol * cellPx)
            val by = slidePos?.second ?: (b.gridRow * cellPx + (cellPx - 1f))
            if (isBombHiddenInPassable(sim, bx, by)) continue
            val cx = boardX + bx + cellPx * 0.5f
            val cy = boardY + by - (cellPx - 1f) + cellPx * 0.50f
            val anchorY = boardY + by
            val remainMs = (b.expireAtMs - sim.nowMs).coerceAtLeast(0L)
            val fuseMs = sim.config.bombFuseMs.coerceAtLeast(1L)
            val urgency = 1f - (remainMs.coerceAtMost(fuseMs) / fuseMs.toFloat())
            val pulse = 1f + sin(animTimeSec * (7f + urgency * 14f) + b.id) * (0.06f + urgency * 0.08f)
            sortQueue += SortItem(sortRow = sortRowOf(anchorY), layer = 2, sortY = anchorY, tieBreaker = b.id) {
                drawPlaceholderBomb(sprites, cx, cy, pulse, b.ownerSlotId, urgency)
            }
        }

        for (slotId in 0 until MAX_SESSION_SLOTS) {
            val s = sim.slots[slotId]
            if (!s.hasSeat || !s.isAlive) continue
            val localX = bridge.interpPosX(slotId, alpha)
            val localY = bridge.interpPosY(slotId, alpha)
            val jumping = s.isSpringJumping(sim.nowMs)
            if (isActorHiddenInPassable(sim.board, localX, localY, jumping)) continue
            val px = boardX + localX
            val py = boardY + localY
            val jumpLift = if (jumping) 16f else 0f
            sortQueue += SortItem(sortRow = sortRowOf(py), layer = 3, sortY = py, tieBreaker = slotId) {
                drawPlaceholderActor(
                    sprites = sprites,
                    slotId = slotId,
                    footX = px + 20f,
                    footY = py - jumpLift,
                    dir = s.lastMoveDir,
                    isTrapped = s.isTrapped,
                    isRiding = s.isRiding,
                    hasShield = s.isShieldActive(sim.nowMs),
                    invuln = s.isRescueInvulnActive(sim.nowMs) || sim.nowMs < s.dismountInvulnUntilMs,
                    animTimeSec = animTimeSec,
                )
            }
        }

        for (fx in bridge.effects) {
            if (fx !is VisualEffect.ActorDie) continue
            val fid = NexonBinSpriteRepository.ACTOR_DIE_ACTION.frameIdAtElapsedMs(fx.elapsedMs, loop = false)
            if (fid < 0 || fid == 13) continue
            val px = boardX + fx.posX
            val py = boardY + fx.posY
            val color = sprites.slotColor(fx.slotId)
            sortQueue += SortItem(sortRow = sortRowOf(py), layer = 3, sortY = py, tieBreaker = fx.slotId) {
                shape.setColor(color.r, color.g, color.b, 0.9f)
                shape.rect(px + 6f, py - 12f, 28f, 10f)
                shape.setColor(0.98f, 0.86f, 0.74f, 0.9f)
                shape.circle(px + 10f, py - 7f, 7f)
            }
        }
    }

    private fun drawPlaceholderTileBlock(
        sprites: SpriteRepository,
        kind: TileKind,
        blockId: Int,
        hp: Int,
        x: Float,
        y: Float,
    ) {
        when (kind) {
            TileKind.WALL -> {
                val base = sprites.wallColor(blockId)
                shape.setColor(base.r * 0.72f, base.g * 0.72f, base.b * 0.72f, 1f)
                shape.rect(x + 1f, y + 1f, cellPx - 2f, cellPx - 2f)
                shape.setColor(base.r * 1.15f, base.g * 1.15f, base.b * 1.15f, 1f)
                shape.rect(x + 2f, y - 5f, cellPx - 4f, cellPx - 8f)
            }
            TileKind.BOX -> {
                val base = sprites.boxColor(blockId, hp)
                shape.setColor(base.r * 0.68f, base.g * 0.68f, base.b * 0.68f, 1f)
                shape.rect(x + 2f, y + 2f, cellPx - 4f, cellPx - 4f)
                shape.setColor(base)
                shape.rect(x + 3f, y - 2f, cellPx - 6f, cellPx - 10f)
                shape.setColor(base.r * 1.18f, base.g * 1.18f, base.b * 1.18f, 1f)
                shape.rect(x + 6f, y + 2f, cellPx - 12f, 4f)
            }
            TileKind.MOVABLE_BOX -> {
                shape.setColor(0.54f, 0.36f, 0.16f, 1f)
                shape.rect(x + 2f, y + 2f, cellPx - 4f, cellPx - 4f)
                shape.setColor(0.86f, 0.62f, 0.28f, 1f)
                shape.rect(x + 4f, y - 2f, cellPx - 8f, cellPx - 10f)
                shape.setColor(0.98f, 0.88f, 0.56f, 1f)
                shape.rect(x + 12f, y + 8f, 16f, 12f)
            }
            TileKind.PASSABLE_HIDE -> {
                shape.setColor(0.18f, 0.58f, 0.28f, 0.76f)
                shape.circle(x + 20f, y + 16f, 16f)
                shape.setColor(0.28f, 0.72f, 0.36f, 0.72f)
                shape.circle(x + 14f, y + 12f, 10f)
                shape.circle(x + 26f, y + 12f, 10f)
            }
            TileKind.BARBED_WIRE -> {
                shape.setColor(0.45f, 0.48f, 0.52f, 0.85f)
                shape.rect(x + 4f, y + 16f, cellPx - 8f, 8f)
                shape.setColor(0.75f, 0.78f, 0.82f, 0.95f)
                shape.rect(x + 8f, y + 12f, 4f, 16f)
                shape.rect(x + 28f, y + 12f, 4f, 16f)
            }
            TileKind.EMPTY, TileKind.BREAKING_BOX -> Unit
        }
    }

    private fun drawPlaceholderItem(sprites: SpriteRepository, cx: Float, cy: Float, itemType: Int, scale: Float = 1f) {
        val c = sprites.itemColor(itemType)
        shape.setColor(0.08f, 0.08f, 0.10f, 0.75f)
        shape.circle(cx, cy, 13f * scale)
        shape.setColor(c)
        shape.circle(cx, cy, 11f * scale)
        shape.setColor(1f, 1f, 1f, 0.35f)
        shape.circle(cx - 3f * scale, cy - 3f * scale, 3.5f * scale)
    }

    private fun drawPlaceholderBomb(
        sprites: SpriteRepository,
        cx: Float,
        cy: Float,
        pulse: Float,
        ownerSlotId: Int,
        urgency: Float,
    ) {
        val radius = 14f * pulse
        val ownerColor = sprites.slotColor(ownerSlotId)
        shape.setColor(0.08f, 0.24f, 0.55f, 0.95f)
        shape.circle(cx, cy, radius + 1.5f)
        shape.setColor(
            0.16f + urgency * 0.55f,
            0.60f - urgency * 0.20f,
            0.98f - urgency * 0.15f,
            0.96f,
        )
        shape.circle(cx, cy, radius)
        shape.setColor(1f, 1f, 1f, 0.75f)
        shape.circle(cx - radius * 0.32f, cy - radius * 0.32f, radius * 0.28f)
        shape.setColor(ownerColor)
        shape.circle(cx + radius * 0.32f, cy + radius * 0.32f, 3.2f)
    }

    private fun drawPlaceholderActor(
        sprites: SpriteRepository,
        slotId: Int,
        footX: Float,
        footY: Float,
        dir: BotMoveDirection,
        isTrapped: Boolean,
        isRiding: Boolean,
        hasShield: Boolean,
        invuln: Boolean,
        animTimeSec: Float,
    ) {
        val blinkAlpha = if (invuln && ((animTimeSec * 16f).toInt() and 1) == 0) 0.45f else 1f
        val color = sprites.slotColor(slotId)

        if (isRiding) {
            shape.setColor(0.22f, 0.82f, 0.82f, 0.95f * blinkAlpha)
            shape.rect(footX - 15f, footY - 12f, 30f, 10f)
        }

        val bodyY = footY - (if (isRiding) 16f else 12f)
        shape.setColor(color.r, color.g, color.b, blinkAlpha)
        shape.rect(footX - 11f, bodyY - 10f, 22f, 18f)
        shape.setColor(0.98f, 0.86f, 0.74f, blinkAlpha)
        shape.circle(footX, bodyY - 14f, 10f)
        shape.setColor(color.r * 0.85f, color.g * 0.85f, color.b * 0.85f, blinkAlpha)
        shape.arc(footX, bodyY - 15f, 10.5f, 180f, 180f)

        val lookX = footX + dir.dx * 7f
        val lookY = bodyY - 13f + dir.dy * 5f
        shape.setColor(0.10f, 0.12f, 0.16f, blinkAlpha)
        shape.circle(lookX, lookY, 2.5f)

        if (isTrapped) {
            val wobble = sin(animTimeSec * 9f + slotId) * 1.8f
            shape.setColor(0.28f, 0.76f, 1.0f, 0.48f)
            shape.circle(footX, footY - 18f, 21f + wobble)
            shape.setColor(0.85f, 0.96f, 1.0f, 0.65f)
            shape.circle(footX - 7f, footY - 25f, 5f)
        }

        if (hasShield) {
            val glow = 0.55f + 0.25f * cos(animTimeSec * 10f)
            shape.setColor(1.0f, 0.92f, 0.25f, glow)
            shape.circle(footX, footY - 16f, 22f)
        }
    }

    private fun renderHud(
        driver: BattleDriver,
        bridge: PresentationBridge,
        sprites: SpriteRepository,
    ) {
        val sim = driver.sim
        val total = driver.totalTicks?.coerceAtLeast(1) ?: 1
        val progress = (driver.currentTick.toFloat() / total).coerceIn(0f, 1f)

        Gdx.gl.glEnable(GL20.GL_BLEND)
        Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
        shape.begin(ShapeRenderer.ShapeType.Filled)
        // 右侧面板（与 CAStage.bin 蓝底风格统一，不绘制顶部横条以免遮挡最上行角色）
        shape.setColor(0.24f, 0.58f, 0.92f, 1f)
        shape.rect(635f, 31f, 157f, 539f)
        shape.setColor(0.03f, 0.28f, 0.59f, 1f)
        shape.rect(636f, 32f, 155f, 537f)

        var cardY = 38f
        for (slotId in 0 until MAX_SESSION_SLOTS) {
            val s = sim.slots[slotId]
            if (!s.hasSeat) continue
            shape.setColor(
                if (s.isAlive) 0.05f else 0.03f,
                if (s.isAlive) 0.36f else 0.22f,
                if (s.isAlive) 0.71f else 0.45f,
                1f,
            )
            shape.rect(641f, cardY, 145f, 74f)
            val c = sprites.slotColor(slotId)
            shape.setColor(c.r, c.g, c.b, if (s.isAlive) 1f else 0.35f)
            shape.rect(641f, cardY, 5f, 74f)
            cardY += 80f
        }

        // 底部栏：回放模式显示可拖拽进度条，本地模式显示操作提示栏
        shape.setColor(0.03f, 0.24f, 0.52f, 1f)
        shape.rect(timelineRect.x - 1f, timelineRect.y - 1f, timelineRect.width + 2f, timelineRect.height + 2f)
        shape.setColor(0.02f, 0.19f, 0.42f, 1f)
        shape.rect(timelineRect.x, timelineRect.y, timelineRect.width, timelineRect.height)
        if (driver.isSeekable) {
            shape.setColor(0.24f, 0.72f, 1.0f, 1f)
            shape.rect(timelineRect.x, timelineRect.y, timelineRect.width * progress, timelineRect.height)
            shape.setColor(Color.WHITE)
            shape.rect(timelineRect.x + timelineRect.width * progress - 2f, timelineRect.y - 2f, 4f, timelineRect.height + 4f)
        }

        val outcome = sim.outcome ?: sim.pendingOutcome
        if (outcome != null) {
            shape.setColor(0.05f, 0.07f, 0.10f, 0.80f)
            shape.rect(boardX + 120f, boardY + 210f, 360f, 92f)
        }
        shape.end()

        batch.begin()
        cardY = 43f
        for (slotId in 0 until MAX_SESSION_SLOTS) {
            val s = sim.slots[slotId]
            if (!s.hasSeat) continue
            val name = if (slotId == 0) "ME (P0)" else "BOT (B$slotId)"
            val status = when {
                !s.isAlive -> "DEAD"
                s.isTrapped -> "TRAPPED"
                s.isRiding -> "RIDING"
                else -> "ALIVE"
            }
            font.setColor(if (s.isAlive) Color.WHITE else Color(0.68f, 0.76f, 0.86f, 1f))
            font.draw(batch, "$name  [$status]", 651f, cardY)

            smallFont.setColor(0.86f, 0.93f, 1f, 1f)
            val bombText = "Bomb ${sim.activeBombCountForSlot(slotId)}/${s.stats.effectiveBombCapacity}  Pow ${s.stats.bombPower}"
            val spdText = "Spd ${s.stats.effectiveSpeedLevel}  Cell (${s.gridRow},${s.gridCol})"
            val itemText = if (s.stats.activeItemKind != ActiveItemKind.NONE) {
                "Item: ${s.stats.activeItemKind.name}(${s.stats.activeItemCount})"
            } else {
                "Item: -"
            }
            smallFont.draw(batch, bombText, 651f, cardY + 20f)
            smallFont.draw(batch, spdText, 651f, cardY + 36f)
            smallFont.draw(batch, itemText, 651f, cardY + 52f)
            cardY += 80f
        }

        val logStartY = (cardY + 8f).coerceAtMost(430f)
        smallFont.setColor(0.65f, 0.88f, 1f, 1f)
        smallFont.draw(batch, driver.currentSegmentSummary, 641f, logStartY)
        smallFont.setColor(0.84f, 0.90f, 0.98f, 1f)
        bridge.eventLog.forEachIndexed { idx, line ->
            val y = logStartY + 18f + idx * 16f
            if (y < 556f) {
                smallFont.draw(batch, line, 641f, y)
            }
        }

        if (!driver.isSeekable) {
            smallFont.setColor(0.86f, 0.94f, 1f, 1f)
            smallFont.draw(
                batch,
                "Move: Arrows/WASD   Bomb: Space/Z   Item: Ctrl/Shift/X   Pause: P   Restart: R",
                timelineRect.x + 8f,
                timelineRect.y + 2f,
            )
        }

        smallFont.setColor(0.86f, 0.93f, 1f, 1f)
        val hotkeyHint = if (driver.isSeekable) {
            "Space:Play ,/.:Step [/]:Spd R:Reset M:Mute F4:Gfx"
        } else {
            "P:Pause R:Restart M:Mute F1-3:Dbg F4:Gfx"
        }
        smallFont.draw(batch, hotkeyHint, 636f, 576f)

        if (outcome != null) {
            val title = when (outcome) {
                is SimMatchOutcome.TeamWin -> if (outcome.teamId == 0) "ME WIN (TEAM 0)" else "BOT WIN (TEAM 1)"
                SimMatchOutcome.Draw -> "DRAW"
            }
            font.setColor(1f, 0.92f, 0.35f, 1f)
            font.draw(batch, title, boardX + 215f, boardY + 236f)
            smallFont.setColor(Color.WHITE)
            val endHint = if (driver.isSeekable) {
                "Press R to replay or drag timeline below"
            } else {
                "Press R to play again"
            }
            smallFont.draw(batch, endHint, boardX + 185f, boardY + 266f)
        }
        batch.end()
    }

    /**
     * 按原版 `Game/CAStage.bin` 边框截面程序化生成圆角斜切地图边框纹理：
     * - 内侧底色 RGB(100, 100, 100)
     * - 0..1.2px：内凹暗线 RGB(67, 67, 67)
     * - 1.2..3.2px：灰白凸脊 RGB(103, 103, 103)
     * - 3.2..5.2px：深灰外斜边 RGB(75, 75, 75)
     * - 5.2..8.8px：纯黑粗圆角外框 RGB(0, 0, 0)
     * - 8.8..9.9px：浅蓝高光外沿 RGB(7, 133, 218)
     */
    private fun ensureBoardFrameTexture(boardW: Int, boardH: Int): Texture {
        val existing = boardFrameTex
        if (existing != null && boardFrameW == boardW && boardFrameH == boardH) {
            return existing
        }
        existing?.dispose()
        val texW = boardW + FRAME_PAD * 2
        val texH = boardH + FRAME_PAD * 2
        val pm = Pixmap(texW, texH, Pixmap.Format.RGBA8888)
        val cx = (texW - 1) * 0.5f
        val cy = (texH - 1) * 0.5f
        val innerR = 2.0f
        val hx = boardW * 0.5f - innerR
        val hy = boardH * 0.5f - innerR

        val colInnerFill = rgba8888(100, 100, 100, 255)
        val colGroove = rgba8888(67, 67, 67, 255)
        val colRidge = rgba8888(103, 103, 103, 255)
        val colDarkBevel = rgba8888(75, 75, 75, 255)
        val colBlack = rgba8888(0, 0, 0, 255)

        for (y in 0 until texH) {
            val dy = kotlin.math.abs(y - cy)
            val qy = max(dy - hy, 0f)
            for (x in 0 until texW) {
                val dx = kotlin.math.abs(x - cx)
                val qx = max(dx - hx, 0f)
                val sd = hypot(qx.toDouble(), qy.toDouble()).toFloat() - innerR
                val pixel = when {
                    sd <= 0f -> colInnerFill
                    sd <= 1.2f -> colGroove
                    sd <= 3.2f -> colRidge
                    sd <= 5.2f -> colDarkBevel
                    sd <= 8.8f -> colBlack
                    sd <= 10.0f -> {
                        val alpha = ((10.0f - sd) / 1.2f).coerceIn(0f, 1f)
                        rgba8888(7, 133, 218, (alpha * 255f).toInt())
                    }
                    else -> 0
                }
                if (pixel != 0) {
                    pm.drawPixel(x, y, pixel)
                }
            }
        }
        val tex = Texture(pm).apply {
            setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
        }
        pm.dispose()
        boardFrameTex = tex
        boardFrameW = boardW
        boardFrameH = boardH
        return tex
    }

    private fun rgba8888(r: Int, g: Int, b: Int, a: Int): Int =
        ((r and 0xFF) shl 24) or ((g and 0xFF) shl 16) or ((b and 0xFF) shl 8) or (a and 0xFF)

    private fun drawCharacterNameTag(name: String, centerX: Float, y: Float, textColor: Color) {
        val pixFont = pixelNameFont
        if (pixFont != null) {
            val textW = pixFont.measureWidth(name)
            val drawX = floor(centerX - textW * 0.5f)
            pixFont.drawOutlined(batch, name, drawX, floor(y), textColor, Color.BLACK)
        } else {
            glyphLayout.setText(smallFont, name)
            val drawX = floor(centerX - glyphLayout.width * 0.5f)
            val drawY = floor(y)
            smallFont.setColor(Color.BLACK)
            smallFont.draw(batch, name, drawX - 1f, drawY)
            smallFont.draw(batch, name, drawX + 1f, drawY)
            smallFont.draw(batch, name, drawX, drawY - 1f)
            smallFont.draw(batch, name, drawX, drawY + 1f)
            smallFont.setColor(textColor)
            smallFont.draw(batch, name, drawX, drawY)
        }
    }

    private fun formatSpeed(speed: Float): String =
        if (speed >= 1f && speed == speed.toInt().toFloat()) "${speed.toInt()}x" else "${speed}x"

    override fun dispose() {
        shape.dispose()
        batch.dispose()
        whitePixel.dispose()
        boardFrameTex?.dispose()
        boardFrameTex = null
        font.dispose()
        smallFont.dispose()
        pixelNameFont?.dispose()
    }

    companion object {
        // 对齐 ObjectTable.bin Bomb/Bomb 每帧 6 tick（180ms）
        private const val BOMB_ANIM_FPS = 1000f / 180f
        // 对齐 Game/CAStage.bin 地图外边框厚度（10px：内凹1px + 灰脊2px + 暗斜边2px + 黑框4px + 浅蓝高光1px）
        private const val FRAME_PAD = 10
        // 对齐 CA.exe CGOBomber_DrawTrappedBubble (85%) 与 CGOBubble_Render (196/256)
        private const val TRAPPED_CHAR_SCALE = 0.85f
        private const val BUBBLE_POP_ALPHA = 196f / 256f
        // 对齐 CA.exe CGOIdTag (sub_45D7F4 / sub_692E90 / sub_692D0B)：
        // 锚点 Y 向上偏移 75 - (-3) = 72px，骑乘再抬高 25px；本地玩家黄色 (dword_A37960)，其他角色/Bot 白色 (dword_A37958)
        private const val NAME_TAG_OFFSET_Y = 72f
        private const val NAME_TAG_RIDE_LIFT = 25f
        private val SELF_NAME_COLOR = Color(1f, 1f, 0f, 1f)
        private val OTHER_NAME_COLOR = Color(1f, 1f, 1f, 1f)
        // 对齐 CA.exe sub_460990 (m_nShipRideCount = 15 tick) 与 sub_460A4A (m_nShipRideCount = -50 tick)
        private const val MOUNT_ANIM_TICKS = 15f
        private const val DISMOUNT_ANIM_TICKS = 50f
        // 场上道具 1px 描边参数 无渐变瞬间切换
        private const val ITEM_OUTLINE_PERIOD_SEC = 0.25f
        private const val ITEM_OUTLINE_WHITE_RATIO = 0.65f
        private const val ITEM_OUTLINE_PINK_G = 0.56f
        private const val ITEM_OUTLINE_PINK_B = 0.60f

        /**
         * 对齐原版 `CGOItem`（`CA.exe sub_4716D3 / sub_47192D`）：
         * 60 tick（1.8s）周期、每 5 tick 步进 1px，在 `[-3, +3]` 间做三角波上下浮动，场上所有道具同步浮动。
         */
        internal fun itemBobOffsetPx(animTimeSec: Float): Float {
            val tick = (animTimeSec * (1000f / SimConfig.CLIENT_TICK_MS)).toInt()
            val phase = ((tick % 60 + 60) % 60) / 5 // 0..11
            return (if (phase > 5) 9 - phase else phase - 3).toFloat()
        }

        /**
         * 还原原版 `CGOBomber::m_nShipRideCount`（`a1 + 1916`）：
         * - 上马硬直期间为正数 `(0, 15]`（`sub_460990` 置 `15` tick = 450ms，每 tick 递减至 `0`）；
         * - 受击下马期间为负数 `[-50, 0)`（`sub_460A4A` 置 `-50` tick = 1500ms，每 tick 递增至 `0`）；
         * - 其余状态返回 `0f`。
         */
        internal fun shipRideCount(
            isRiding: Boolean,
            rideAnimLockUntilMs: Long,
            nowMs: Long,
            alpha: Float,
        ): Float {
            if (nowMs >= rideAnimLockUntilMs) return 0f
            val tickMs = SimConfig.CLIENT_TICK_MS.toFloat()
            val remTicks = ((rideAnimLockUntilMs - nowMs).toFloat() - alpha * tickMs).coerceAtLeast(0f) / tickMs
            return if (isRiding) {
                remTicks.coerceAtMost(MOUNT_ANIM_TICKS)
            } else {
                -remTicks.coerceAtMost(DISMOUNT_ANIM_TICKS)
            }
        }

        /**
         * 对齐原版 `CA.exe sub_45DCA6` 上下马抛物线垂直位移（px，负值向上）：
         * - 上马 `count > 0`：`16 * (1.5 * count - 13)^2 / 169 - 16`（最高跳起 16px 后落回坐骑）；
         * - 下马 `-30 < count < 0`：`36 * (count + 17)^2 / 169 - 36`（先高跳 36px，尾段下坠衔接步行高度）。
         */
        internal fun rideJumpOffsetY(shipRideCount: Float): Float = when {
            shipRideCount > 0f -> {
                val t = 1.5f * shipRideCount - 13f
                16f * t * t / 169f - 16f
            }
            shipRideCount < 0f && shipRideCount > -30f -> {
                val t = shipRideCount + 17f
                36f * t * t / 169f - 36f
            }
            else -> 0f
        }

        /**
         * 对齐原版 `CA.exe sub_45DFAE`：
         * - `count >= 0`（正常骑乘/上马过程）：坐骑常亮显示；
         * - `count <= -10`（受击下马前 40 tick）：每 4 tick 闪烁一次（`(-count) % 8 >= 4`）；
         * - `-10 < count < 0`（下马尾段 10 tick）：坐骑已消失。
         */
        internal fun isShipVisibleForRideCount(shipRideCount: Float): Boolean = when {
            shipRideCount >= 0f -> true
            shipRideCount <= -10f -> ((-shipRideCount).toInt() % 8) >= 4
            else -> false
        }

        /**
         * 对齐原版 `CA.exe sub_4650FE`（由 `sub_4651A4` / `CGOBomber_Render` / `sub_45F66E` 阴影判定共用）：
         * - 弹簧跳起（`sub_45B7C3`）期间不隐藏；
         * - 同时检查角色中心格 `CGOBomber_GetGridPos` (`(posX + 20) / 40`, `(posY - 15) / 40`)
         *   与脚底锚点格 `sub_45FA63` (`(posX + 20) / 40`, `posY / 40`)，
         *   两格任一存在有效且 `passHidesOccupants == true`（`*(TileInfo + 19) == 0`）的 `PASSABLE_HIDE` 方块即隐藏。
         * - 由此自然复刻原版上下进入帐篷/草丛的不对称隐藏距离：
         *   - 从上方格中心 `40*r - 1` 向下进入第 `r` 行帐篷，仅下移 1px 至 `40*r` 即隐藏；
         *   - 从下方格中心 `40*(r+1) + 39` 向上进入第 `r` 行帐篷，需上移 25px 至 `40*(r+1) + 14` 才隐藏。
         */
        internal fun isActorHiddenInPassable(
            board: SimBoard,
            localPosX: Float,
            localPosY: Float,
            isSpringJumping: Boolean = false,
        ): Boolean {
            if (isSpringJumping) return false
            val px = floor(localPosX).toInt()
            val py = floor(localPosY).toInt()
            val col = Math.floorDiv(px + 20, SimConfig.CELL_PX)
            val centerRow = Math.floorDiv(py - 15, SimConfig.CELL_PX)
            val footRow = Math.floorDiv(py, SimConfig.CELL_PX)
            return board.isHideTileAt(centerRow, col) || board.isHideTileAt(footRow, col)
        }
    }
}
