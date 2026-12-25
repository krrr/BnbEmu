package bnbemu.headless

import bnbemu.domain.CharacterType
import bnbemu.utils.headless.LlmDuelCli
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path
import kotlin.math.abs

class LlmDuelCliTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun parseMeOffset(out: String): Pair<Int, Int> {
        val meLine = out.lineSequence().first { it.startsWith("ME ") }
        val match = Regex("""off=\((-?\d+),(-?\d+)\)""").find(meLine) ?: return 0 to 0
        return match.groupValues[1].toInt() to match.groupValues[2].toInt()
    }

    private fun runCli(vararg args: String): String {
        val oldOut = System.out
        val baos = ByteArrayOutputStream()
        System.setOut(PrintStream(baos, true, Charsets.UTF_8))
        try {
            LlmDuelCli.main(arrayOf(*args))
        } finally {
            System.setOut(oldOut)
        }
        return baos.toString(Charsets.UTF_8)
    }

    @Test
    fun `step defaults to stop-on-center and align removes sub-cell offset`(@TempDir tempDir: Path) {
        val sessionPath = tempDir.resolve("duel-center.json").toString()
        runCli("new", "--map", "Patrit14", "--bots", "1", "--bot", "dummy", "--seed", "2026", "--session", sessionPath)

        // 显式 --stop-on-cell true 停在刚跨过边界的半格位置，应显示 off=(...)
        val halfOut = runCli("step", "--dir", "RIGHT", "--stop-on-cell", "true", "--ticks", "20", "--session", sessionPath)
        assertTrue(halfOut.contains("REACHED_NEW_CELL"), "应命中新格边界早停:\n$halfOut")
        assertTrue(halfOut.contains("off=("), "停在半格时应打印条件式短标签 off=(dx,dy):\n$halfOut")

        // align 指令应将角色归心到当前格中心，off= 标签消失
        val alignOut = runCli("align", "--session", sessionPath)
        assertTrue(alignOut.contains("ALIGNED"), "align 应收敛到格心:\n$alignOut")
        assertFalse(alignOut.contains("off=("), "归心后不应再打印 off= 标签:\n$alignOut")

        // 默认 step（不带 --stop-on-cell）直接走到下一格格心（Sue 移速 6 离散步进允许半步内最小误差）
        val centerOut = runCli("step", "--dir", "LEFT", "--ticks", "20", "--session", sessionPath)
        assertTrue(centerOut.contains("REACHED_CELL_CENTER"), "默认 step 应停在新格格心:\n$centerOut")
        val (centerOffX, centerOffY) = parseMeOffset(centerOut)
        assertTrue(abs(centerOffX) <= 3 && centerOffY == 0, "默认 step 停在新格格心后偏移应在半步内，实测 ($centerOffX,$centerOffY):\n$centerOut")
    }

    @Test
    fun `plan supports grid steps, independent item direction, and deterministic session json`(@TempDir tempDir: Path) {
        val sessionPath = tempDir.resolve("duel-plan.json").toString()
        runCli("new", "--map", "Patrit14", "--bots", "1", "--bot", "dummy", "--seed", "2026", "--session", sessionPath)

        // 独立道具方向 I(U)+R@1 与格步归心
        val out = runCli(
            "plan",
            "--moves",
            "I(U)+R@1,L@1",
            "--stop-on-bomb",
            "false",
            "--session",
            sessionPath,
        )
        assertTrue(out.contains("REACHED_GRID_TARGET"), "格步应正常到达目标格心:\n$out")
        val (gridOffX, gridOffY) = parseMeOffset(out)
        assertTrue(abs(gridOffX) <= 3 && gridOffY == 0, "格步完成后应对齐到离散步进最优格心，实测 ($gridOffX,$gridOffY):\n$out")

        val session = json.decodeFromString<LlmDuelCli.DuelSession>(File(sessionPath).readText())
        val firstSeg = session.segments.first()
        assertTrue(firstSeg.useActiveItem, "首段应记录 useActiveItem=true")
        assertEquals("UP", firstSeg.activeItemDir, "独立道具方向应为 UP 而非移动方向 RIGHT")
        assertEquals("RIGHT", firstSeg.dir, "移动方向应保持 RIGHT")

        // show 重放应与 plan 结束状态完全一致
        val showOut = runCli("show", "--session", sessionPath)
        val meLinePlan = out.lineSequence().first { it.startsWith("ME ") }
        val meLineShow = showOut.lineSequence().first { it.startsWith("ME ") }
        assertEquals(meLinePlan, meLineShow, "DuelSession JSON 重放必须与执行结果逐字段一致")
    }

    @Test
    fun `dodge performs minimal half-body escape out of bomb blast line`(@TempDir tempDir: Path) {
        val sessionPath = tempDir.resolve("duel-dodge.json").toString()
        runCli("new", "--map", "Patrit14", "--bots", "1", "--bot", "dummy", "--seed", "2026", "--session", sessionPath)

        // Patrit14 起点 (0,5)：先到 (0,6) 放泡，向左走到 (0,5) 边缘（仍在 (0,6) 威力1的水柱范围内，(0,4) 安全）
        runCli("plan", "--moves", "R@1,B+L:8", "--danger-ms", "0", "--stop-on-bomb", "false", "--session", sessionPath)

        // dodge 应只需极少 tick 做半身脱险进入 (0,4) 免伤带，使 danger=SAFE
        val dodgeOut = runCli("dodge", "--ticks", "6", "--session", sessionPath)
        assertTrue(dodgeOut.contains("DODGE_SAFE"), "dodge 应成功半身脱险:\n$dodgeOut")
        assertTrue(dodgeOut.contains("danger=SAFE"), "完成避险后应处于安全态:\n$dodgeOut")
    }

    @Test
    fun `wait clear stops on exact frame when adjacent flame clears`(@TempDir tempDir: Path) {
        val sessionPath = tempDir.resolve("duel-clear.json").toString()
        runCli("new", "--map", "Patrit14", "--bots", "1", "--bot", "dummy", "--seed", "2026", "--session", sessionPath)

        // 在 (0,6) 放泡并退到安全格 (0,4)，随后 W@CLEAR:R 等待 (0,5) 水柱完全消散后立刻返回
        runCli("plan", "--moves", "R@1,B+L@2", "--danger-ms", "0", "--stop-on-bomb", "false", "--session", sessionPath)
        // 先等水泡引爆并让 (0,5) 出现火焰，再测 W@CLEAR:R
        val igniteOut = runCli("plan", "--moves", "W:90", "--danger-ms", "0", "--stop-on-bomb", "false", "--session", sessionPath)
        assertTrue(igniteOut.contains("FLAMES:"), "水泡引爆期间应输出紧凑的 FLAMES 行:\n$igniteOut")

        var waitOut = runCli(
            "plan",
            "--moves",
            "W@CLEAR:R:50",
            "--danger-ms",
            "0",
            "--stop-on-bomb",
            "false",
            "--session",
            sessionPath,
        )
        // 若期间对手恰好走进余火被困（触发 OPP_TRAP_CHANGED 早停），再续等一次应立即在余火熄灭当帧返回 CELL_CLEARED
        if (waitOut.contains("OPP_TRAP_CHANGED")) {
            assertTrue(waitOut.contains("touchLock="), "对手刚受困时应输出条件式短标签 touchLock=:\n$waitOut")
            waitOut = runCli(
                "plan",
                "--moves",
                "W@CLEAR:R:50",
                "--danger-ms",
                "0",
                "--stop-on-bomb",
                "false",
                "--session",
                sessionPath,
            )
        }
        assertTrue(waitOut.contains("CELL_CLEARED"), "W@CLEAR:R 应在右侧残火熄灭当帧立刻返回:\n$waitOut")
        assertFalse(waitOut.contains("FLAMES:"), "火焰熄灭后不应再打印 FLAMES 行:\n$waitOut")

        // 若对手仍在 840ms 碰触锁内，W@UNLOCK 应在碰触锁解除当帧返回 UNLOCKED
        if (waitOut.contains("touchLock=")) {
            val unlockOut = runCli(
                "plan",
                "--moves",
                "W@UNLOCK:40",
                "--danger-ms",
                "0",
                "--stop-on-bomb",
                "false",
                "--session",
                sessionPath,
            )
            assertTrue(unlockOut.contains("UNLOCKED"), "W@UNLOCK 应在碰触锁解除当帧返回:\n$unlockOut")
            assertFalse(unlockOut.contains("touchLock="), "解锁后不应再打印 touchLock=:\n$unlockOut")
        }
    }

    @Test
    fun `push auto-aligns and pushes adjacent movable box, and returns PUSH_NO_BOX otherwise`(@TempDir tempDir: Path) {
        val sessionPath = tempDir.resolve("duel-push.json").toString()
        runCli("new", "--map", "Patrit14", "--bots", "1", "--bot", "dummy", "--seed", "2026", "--session", sessionPath)

        // (0,5) 右侧是空地，不是可移动箱子
        val noBoxOut = runCli("push", "--dir", "RIGHT", "--session", sessionPath)
        assertTrue(noBoxOut.contains("PUSH_NO_BOX"), "前方无可移动箱子时应零耗时返回 PUSH_NO_BOX:\n$noBoxOut")
        assertTrue(noBoxOut.contains("ran 0 ticks"), "无箱时不应浪费 tick:\n$noBoxOut")

        // 走到 (0,6) 偏一点的位置，下方 (1,6) 是可移动箱子 M 且 (2,6) 是空地，PUSH:D 应自动对正并推箱完成
        runCli("step", "--dir", "RIGHT", "--stop-on-cell", "true", "--ticks", "20", "--session", sessionPath)
        val pushOut = runCli(
            "plan",
            "--moves",
            "PUSH:D",
            "--stop-on-bomb",
            "false",
            "--session",
            sessionPath,
        )
        assertTrue(pushOut.contains("PUSH_DONE"), "PUSH:D 应自动对正并推动 (1,6) 可移动箱子:\n$pushOut")
        assertTrue(pushOut.contains("EVENTS:") && pushOut.contains("ME pushed(1,6)->(2,6)"), "推箱后应输出 EVENTS 摘要:\n$pushOut")
    }

    @Test
    fun `renders on-bomb actor symbols, bot movement arrows, and segment events`(@TempDir tempDir: Path) {
        val sessionPath = tempDir.resolve("duel-hud.json").toString()
        runCli("new", "--map", "Patrit14", "--bots", "1", "--bot", "tactical", "--seed", "2026", "--session", sessionPath)

        // 我方在 (0,5) 放泡并原地停 1 tick：我方脚下有泡应显示 'O'，且战术 Bot 应打印 dir= 方向箭头
        val selfBombOut = runCli(
            "step",
            "--dir",
            "NONE",
            "--bomb",
            "--ticks",
            "1",
            "--stop-on-bomb",
            "false",
            "--session",
            sessionPath,
        )
        val row0Self = selfBombOut.lineSequence().first { it.trimStart().startsWith("0 ") }
        assertTrue(row0Self.contains('O'), "我方脚下有泡时 ASCII 地图应以 'O' 区分显示:\n$selfBombOut")
        val botLine = selfBombOut.lineSequence().first { it.startsWith("BOT (slot=1):") }
        assertTrue(
            Regex("""dir=[<^>v-]""").containsMatchIn(botLine),
            "Bot 状态行应包含 dir= 移动方向箭头或静止标记:\n$botLine",
        )

        // 推进几步直到战术 Bot 正在移动，验证会出现方向箭头（</^/>/v）
        val moveOut = runCli(
            "step",
            "--dir",
            "LEFT",
            "--ticks",
            "3",
            "--stop-on-bomb",
            "false",
            "--session",
            sessionPath,
        )
        val botLineMoving = moveOut.lineSequence().first { it.startsWith("BOT (slot=1):") }
        assertTrue(
            Regex("""dir=[<^>v]""").containsMatchIn(botLineMoving),
            "战术 Bot 移动时应显示方向箭头 </^/>/v:\n$botLineMoving",
        )

        // 另开 1v3 推进至 tick=104，此时 BOT1 在 (0,10) 放泡并站在自己泡泡上，地图应以 '!' 区分显示
        val botOnBombSession = tempDir.resolve("duel-bot-on-bomb.json").toString()
        runCli("new", "--map", "Patrit14", "--bots", "3", "--bot", "tactical", "--seed", "2026", "--session", botOnBombSession)
        val botBombOut = runCli(
            "plan",
            "--moves",
            "L@1,B+R@2,W:80",
            "--stop-on-bomb",
            "false",
            "--session",
            botOnBombSession,
        )
        val row0Bot = botBombOut.lineSequence().first { it.trimStart().startsWith("0 ") }
        assertTrue(row0Bot.contains('!'), "敌方 Bot 脚下有泡时 ASCII 地图应以 '!' 区分显示:\n$botBombOut")
    }

    @Test
    fun `new defaults to Sue and PoshEvie matching LocalPlayDriver and supports overrides`(@TempDir tempDir: Path) {
        val sessionPath = tempDir.resolve("duel-default-bombers.json").toString()
        val newOut = runCli("new", "--map", "Patrit14", "--bots", "2", "--bot", "dummy", "--seed", "2026", "--session", sessionPath)

        val session = json.decodeFromString<LlmDuelCli.DuelSession>(File(sessionPath).readText())
        assertEquals(CharacterType.Sue.value, session.playerBomberId, "默认玩家角色应为 Sue(8)")
        assertEquals(CharacterType.PoshEvie.value, session.botBomberId, "默认 Bot 角色应为 PoshEvie(10)")

        val meLine = newOut.lineSequence().first { it.startsWith("ME ") }
        assertTrue(meLine.contains("spd=6(base=6)") && meLine.contains("bomb=0/2"), "Sue 开局应为 spd=6, bomb=0/2:\n$meLine")
        val botLine = newOut.lineSequence().first { it.startsWith("BOT (slot=1):") }
        assertTrue(botLine.contains("spd=5") && botLine.contains("bomb=0/2"), "PoshEvie 开局应为 spd=5, bomb=0/2:\n$botLine")

        // 支持命令行覆写角色（按名称或 ID）
        val customPath = tempDir.resolve("duel-custom-bombers.json").toString()
        val customOut = runCli(
            "new",
            "--map", "Patrit14",
            "--bots", "1",
            "--bot", "dummy",
            "--player-bomber", "Dao",
            "--bot-bomber", "1",
            "--session", customPath,
        )
        val customSession = json.decodeFromString<LlmDuelCli.DuelSession>(File(customPath).readText())
        assertEquals(CharacterType.Dao.value, customSession.playerBomberId)
        assertEquals(CharacterType.Diz.value, customSession.botBomberId)
        val customMeLine = customOut.lineSequence().first { it.startsWith("ME ") }
        assertTrue(customMeLine.contains("spd=5(base=5)") && customMeLine.contains("bomb=0/1"), "Dao 开局应为 spd=5, bomb=0/1:\n$customMeLine")
    }
}
