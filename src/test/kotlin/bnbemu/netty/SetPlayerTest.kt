package bnbemu.netty

import bnbemu.CaptureFixtures
import bnbemu.data.ItemDefCatalog
import bnbemu.data.ItemDefEntry
import bnbemu.domain.EQUIP_SLOTS_PER_GROUP
import bnbemu.domain.PlayerProfile
import bnbemu.handler.user.ChangeEquipReq
import bnbemu.packet.room.SetPlayer
import bnbemu.packet.room.slotAccessoriesOf
import bnbemu.service.PlayerService
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class SetPlayerTest {

    private fun captureSetPlayer(
        slotId: Int = 0,
        level: Int = 1,
        isStart: Boolean = false,
        equips: Map<Int, Int> = emptyMap(),
    ) = SetPlayer(
        slotId = slotId,
        level = level,
        userId = CaptureFixtures.CAPTURE_USER_ID,
        session = CaptureFixtures.CAPTURE_SESSION_TOKEN,
        isStart = isStart,
        equips = equips,
    )

    private fun body(pkt: PKT): ByteArray {
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))
        val arr = ByteArray(buf.readableBytes())
        buf.readBytes(arr)
        return arr
    }

    private fun decodeLevelAt(bytes: ByteArray, offset: Int = 30): Int {
        // level 是 Encode2: (BE16 ^ 0xa569)
        val high = bytes[offset].toInt() and 0xFF
        val low = bytes[offset + 1].toInt() and 0xFF
        val raw = (high shl 8) or low
        return raw xor 0xa569
    }

    @Test
    fun testOpcodeBinding() {
        assertEquals(100, OpcodeManager.getSendOp(SetPlayer()::class.java), "SetPlayer 必须绑定到 op 100")
    }

    @Test
    fun testRoomLevel1MatchesCaptureBlobExact() {
        // 当 level=1 时, 必须与原始抓包 78B body 逐字节一致
        val captureFile = File("cap/practice_s2c_op100_80B_0.bin")
        assertTrue(captureFile.exists(), "cap/practice_s2c_op100_80B_0.bin 必须存在")
        val exp = captureFile.readBytes().drop(2).toByteArray() // 去掉 2B opcode 前缀

        val pkt = captureSetPlayer(slotId = 0, level = 1, isStart = false)
        val got = body(pkt)

        assertEquals(78, got.size)
        assertEquals(exp.size, got.size)
        assertEquals(exp.joinToString(" ") { "%02X".format(it) }, got.joinToString(" ") { "%02X".format(it) })
    }

    @Test
    fun testStartLevel1MatchesCaptureBlobExact() {
        // 当 isStart=true, level=1 时, 必须与原始开始抓包 77B body 逐字节一致
        // ⚠️ 这里刻意**不传 slot**，走的是「无槽位」退化路径 (meta=0x04)。
        //    生产路径 StartGameReq 会把 slot 传进来，房主槽的 meta 是 0x06
        //    (保留 bit1 = 地图脚本控制权，见 MapScriptBombTest)。
        val captureFile = File("cap/practice_s2c_op100_79B_1.bin")
        assertTrue(captureFile.exists(), "cap/practice_s2c_op100_79B_1.bin 必须存在")
        val exp = captureFile.readBytes().drop(2).toByteArray() // 去掉 2B opcode 前缀

        val pkt = captureSetPlayer(slotId = 0, level = 1, isStart = true)
        val got = body(pkt)

        assertEquals(77, got.size)
        assertEquals(exp.size, got.size)
        assertEquals(exp.joinToString(" ") { "%02X".format(it) }, got.joinToString(" ") { "%02X".format(it) })
    }

    @Test
    fun testDynamicLevel5Encoding() {
        val pkt = captureSetPlayer(slotId = 0, level = 5, isStart = false)
        val got = body(pkt)
        assertEquals(78, got.size)

        // 偏移 30~31 是 Encode2(level)
        // 5 ^ 0xa569 = 0xa56c -> [0xa5, 0x6c]
        assertEquals(0xa5.toByte(), got[30])
        assertEquals(0x6c.toByte(), got[31])

        // 验证解码等级
        assertEquals(5, decodeLevelAt(got, 30), "解析出的等级必须是 5")
    }

    @Test
    fun testRoomVariantLevelComesFromPlayerProfile() {
        // 房间设置版 (isStart=false, 78B): 不显式给 level 时必须从 PlayerProfile 取值
        val user = PlayerProfile(userId = 7215, username = "kcworms1", charName = "ffdf", level = 5)

        val pkt = SetPlayer(slotId = 0, player = user)
        val got = body(pkt)
        assertEquals(78, got.size)
        assertEquals(0xa5.toByte(), got[30])
        assertEquals(0x6c.toByte(), got[31])
        assertEquals(5, decodeLevelAt(got, 30))
    }

    // ========================================================================
    // CSlotAccessoryPacket 装扮清单 (2026-11-09): 客户端收到 op 100 会先清空装扮,
    // 再仅凭这三段清单重建, 全 0 = 命令客户端把背景/特效/纸娃娃全部脱掉。
    // ========================================================================

    private data class ParsedAccessories(
        val u16: Int,
        val decorations: List<Pair<Int, Int>>,
        val effects: List<Triple<Int, Int, Int>>,
        val f29: Int,
        val f30: Int,
        val f32: Int,
        val avatars: List<Triple<Int, Int, Int>>,
    )

    /** 按 sub_44A856 的读取顺序解出尾部清单 (兼容任意长度 session) */
    private fun decodeAccessories(bytes: ByteArray, isStart: Boolean = false): ParsedAccessories {
        val buf = Unpooled.wrappedBuffer(bytes)
        buf.skipBytes(if (isStart) 12 else 13)
        val sessionLen = buf.Decode2
        buf.skipBytes(sessionLen + 42 + 6)
        val u16 = buf.Decode2
        val decorations = (0 until buf.Decode1).map { buf.Decode1 to buf.Decode2 }
        val effects = (0 until buf.Decode1).map { Triple(buf.Decode4, buf.Decode4, buf.Decode4) }
        val f29 = buf.Decode1
        val f30 = buf.Decode1
        val f32 = buf.Decode4
        val avatars = (0 until buf.Decode1).map { Triple(buf.Decode4, buf.Decode4, buf.Decode4) }
        assertEquals(0, buf.readableBytes(), "CSlotAccessoryPacket 必须被完整消费")
        return ParsedAccessories(u16, decorations, effects, f29, f30, f32, avatars)
    }

    @Test
    fun testEmptyAccessoriesParseAsCaptureBaseline() {
        val acc = decodeAccessories(body(captureSetPlayer(slotId = 0, level = 1, isStart = false)))
        assertEquals(0, acc.u16)
        assertTrue(acc.decorations.isEmpty())
        assertTrue(acc.effects.isEmpty())
        assertEquals(255, acc.f29)
        assertEquals(0, acc.f30)
        assertEquals(0, acc.f32)
        assertTrue(acc.avatars.isEmpty())
    }

    @Test
    fun testBackground710418IsSentInCount1() {
        // C→S op 273 实测: slot=0xDC(220) = 大类9(装扮/背景) 子槽4, item=710418
        val got = body(
            captureSetPlayer(
                slotId = 0, level = 1, isStart = false,
                equips = mapOf(9 * EQUIP_SLOTS_PER_GROUP + 4 to 710418),
            )
        )
        assertEquals(81, got.size, "78B 基准 + 1 条 count1 (E1+E2=3B)")

        // 固定前缀仍与真实抓包逐字节一致, 只在尾部追加装扮清单
        val exp = File("cap/practice_s2c_op100_80B_0.bin").readBytes().drop(2).toByteArray()
        assertEquals(
            exp.take(67).joinToString(" ") { "%02X".format(it) },
            got.take(67).joinToString(" ") { "%02X".format(it) },
        )

        // ItemDef 710418 = category 10 / skinId 418 (背景序号) / targetCharId 1
        val acc = decodeAccessories(got)
        assertEquals(listOf(1 to 418), acc.decorations)
        assertTrue(acc.effects.isEmpty())
        assertEquals(255, acc.f29)
        assertEquals(0, acc.f32)
        assertTrue(acc.avatars.isEmpty())
    }

    @Test
    fun testStartVariantAlsoCarriesDecoration() {
        val got = body(
            captureSetPlayer(slotId = 0, level = 1, isStart = true, equips = mapOf(220 to 710418))
        )
        assertEquals(80, got.size, "77B 基准 + 3B")
        assertEquals(listOf(1 to 418), decodeAccessories(got, isStart = true).decorations)
    }

    @Test
    fun testUnequipAndUnknownItemProduceNoDecoration() {
        val got = body(
            captureSetPlayer(slotId = 0, level = 1, equips = mapOf(220 to 0, 221 to 999999999))
        )
        assertEquals(78, got.size)
        assertTrue(decodeAccessories(got).decorations.isEmpty())
    }

    @Test
    fun testCount2OrderBeforeTailFlags() {
        // 2040 "CharDeco A0016": category 12 / skinId -1 / targetCharId 0 / param 16
        val got = body(captureSetPlayer(slotId = 0, level = 1, equips = mapOf(240 to 2040)))
        assertEquals(90, got.size, "78B 基准 + 1 条 count2 (3×E4=12B)")
        val acc = decodeAccessories(got)
        assertEquals(listOf(Triple(-1, 0, 16)), acc.effects)
        assertTrue(acc.decorations.isEmpty())
        assertEquals(255, acc.f29, "count2 条目必须写在 f29/f30/f32 之前, 否则这里会错位")
        assertEquals(0, acc.f30)
        assertEquals(0, acc.f32)
        assertTrue(acc.avatars.isEmpty())
    }

    @Test
    fun testSlotAccessoriesOfMapsAllThreeCategories() {
        // category 19 纸娃娃装扮不在基础定义表里, 用注入的定义验证 count3 映射
        val avatarDef = ItemDefEntry(
            itemId = 990019, category = 19, name = "Item/Avatar",
            skinId = 7, targetCharId = 3, param = 5,
        )
        val acc = slotAccessoriesOf(
            equips = mapOf(220 to 710418, 240 to 2040, 5 * EQUIP_SLOTS_PER_GROUP + 3 to 990019),
            findItem = { id -> if (id == 990019) avatarDef else ItemDefCatalog.find(id) },
        )
        assertEquals(listOf(1 to 418), acc.decorations)
        assertEquals(listOf(Triple(-1, 0, 16)), acc.effects)
        assertEquals(listOf(Triple(7, 3, 5)), acc.avatars)

        // param <= 0 时客户端 CGOAvatar::sub_458CD3 会整条丢弃, 不应下发
        val rejected = slotAccessoriesOf(
            equips = mapOf(240 to 990019),
            findItem = { avatarDef.copy(param = 0) },
        )
        assertTrue(rejected.avatars.isEmpty())
    }

    // ========================================================================
    // 水泡皮肤 (category 14) → 尾部 E4 f32 (2026-11-10 定案)
    // 客户端 sub_44A856 把 f32 存进 CSlotAccessoryPacket+32,
    // sub_687B3D 写入 CFxContext+472, 局内 bomber[288] = sub_687DFD(...),
    // 贴图按 "BombDeco/Bomb%03d" 加载; 恒 0 就回落默认水泡 "Bomb/Bomb"。
    // ========================================================================

    /** 复合槽位: 大类 10 (特效/气泡) 子槽 0 = 240, 见 equipGroupOfCategory(14) */
    private fun bombSlot(sub: Int = 0) = 10 * EQUIP_SLOTS_PER_GROUP + sub

    @Test
    fun testRealItemDefForBomb655() {
        // 防止 op 60 定义表漂移: 930000655 必须是 category 14 / param 655
        val def = ItemDefCatalog.find(930000655)
        assertEquals(14, def?.category)
        assertEquals(655, def?.param)
        assertEquals("BombDeco/Bomb655", def?.name)
    }

    @Test
    fun testEquippedBombSkinGoesIntoF32() {
        val got = body(
            captureSetPlayer(slotId = 0, level = 1, equips = mapOf(bombSlot() to 930000655))
        )
        // f32 是定长字段, 装备水泡不改变包长 (旧实现恒 0 时也是 78B)
        assertEquals(78, got.size, "水泡皮肤走 f32, 不应往 count1/2/3 追加条目")

        val acc = decodeAccessories(got)
        assertEquals(655, acc.f32, "f32 必须等于 ItemDef.param (水泡序号)")
        assertEquals(255, acc.f29)
        assertEquals(0, acc.f30)
        assertTrue(acc.decorations.isEmpty())
        assertTrue(acc.effects.isEmpty(), "category 14 不能塞进 count2, 否则局内会挂无效特效")
        assertTrue(acc.avatars.isEmpty())
    }

    @Test
    fun testBombSkinSurvivesGameStartVariant() {
        // 进战斗前的最后一次 op 100 (isStart=true) 会覆写 CFxContext+472,
        // 这一发必须同样带上水泡, 否则进房时设的值会被清回默认。
        val got = body(
            captureSetPlayer(slotId = 0, level = 1, isStart = true, equips = mapOf(bombSlot() to 930000655))
        )
        assertEquals(77, got.size)
        assertEquals(655, decodeAccessories(got, isStart = true).f32)
    }

    @Test
    fun testBombSkinCoexistsWithOtherAccessories() {
        // 背景 (count1) + 角色特效 (count2) + 水泡 (f32) 三种通道互不干扰
        val got = body(
            captureSetPlayer(
                slotId = 0, level = 1,
                equips = mapOf(
                    220 to 710418,   // category 10 背景
                    240 to 2040,     // category 12 特效
                    bombSlot(1) to 930000655, // category 14 水泡
                ),
            )
        )
        val acc = decodeAccessories(got)
        assertEquals(listOf(1 to 418), acc.decorations)
        assertEquals(listOf(Triple(-1, 0, 16)), acc.effects)
        assertEquals(655, acc.f32, "count2 有条目时 f32 仍必须在 f30 之后被正确读到")
        assertEquals(0, acc.f30)
        assertTrue(acc.avatars.isEmpty())
    }

    @Test
    fun testNoEquippedBombSkinKeepsF32Zero() {
        // 未装备 / 卸下 / 未知物品 / 只在背包 (0xFF) 都必须是默认水泡
        val cases = listOf(
            emptyMap(),
            mapOf(bombSlot() to 0),
            mapOf(bombSlot() to 999999999),
            mapOf(0xFF to 930000655),
        )
        cases.forEach { equips ->
            val acc = decodeAccessories(body(captureSetPlayer(slotId = 0, level = 1, equips = equips)))
            assertEquals(0, acc.f32, "equips=$equips 不应下发水泡皮肤")
        }
    }

    @Test
    fun testSlotAccessoriesOfCategory14UsesParamOnly() {
        val bombDef = { param: Int ->
            ItemDefEntry(itemId = 930000001, category = 14, name = "BombDeco/Bomb001", param = param)
        }
        // param <= 0 客户端 sub_687B3D 会按默认处理, 不应下发
        assertEquals(0, slotAccessoriesOf(mapOf(bombSlot() to 930000001)) { bombDef(0) }.bombSkin)
        assertEquals(0, slotAccessoriesOf(mapOf(bombSlot() to 930000001)) { bombDef(-1) }.bombSkin)

        // 多件时按复合槽位排序取第一件, 结果确定; 且不进 count2
        val defs = mapOf(
            930000041 to ItemDefEntry(itemId = 930000041, category = 14, name = "BombDeco/Bomb041", param = 41),
            930000065 to ItemDefEntry(itemId = 930000065, category = 14, name = "BombDeco/Bomb065", param = 65),
        )
        val acc = slotAccessoriesOf(
            equips = mapOf(bombSlot(2) to 930000065, bombSlot(1) to 930000041),
        ) { defs[it] }
        assertEquals(41, acc.bombSkin, "按复合槽位排序取第一件水泡, 结果必须确定")
        assertTrue(acc.effects.isEmpty())
    }

    // ========================================================================
    // 端到端: C→S op 273 (背包穿上水泡) → user.equips → 开局 op 100 的 f32
    // ========================================================================
    private fun e1(v: Int) = byteArrayOf((v xor 0x5A).toByte())
    private fun e2(v: Int) = byteArrayOf(
        (((v shr 8) and 0xFF) xor 0xA5).toByte(),
        ((v and 0xFF) xor 0x69).toByte(),
    )
    private fun e4(v: Int) = byteArrayOf(
        ((v ushr 24) xor 0x96).toByte(),
        (((v ushr 16) and 0xFF) xor 0xCA).toByte(),
        (((v ushr 8) and 0xFF) xor 0x53).toByte(),
        ((v and 0xFF) xor 0x95).toByte(),
    )

    @Test
    fun testEquipBombViaOp273ReachesStartPacket() {
        val cs = ClientSocket()
        val user = PlayerService.registerProfile(PlayerProfile(9102, "setplayer_bomber", "bomber"))
        cs.playerId = user.userId

        // action=5 (背包穿脱) / player=0 / count=1 / (复合槽位 240, item 930000655)
        val payload = e1(5) + e1(0) + e2(1) + e1(bombSlot()) + e4(930000655) + e1(1) + e1(1)
        val buf = Unpooled.wrappedBuffer(payload)
        with(ChangeEquipReq) { buf.handle(cs) }
        assertEquals(0, buf.readableBytes(), "op 273 必须被完整消费")
        assertEquals(930000655, user.equips[bombSlot()], "水泡必须记进真实装备槽而不是背包")

        // 开局那一发 op 100 是客户端最后一次重建 CFxContext 的机会
        val got = body(SetPlayer(slotId = 0, player = user, isStart = true))
        assertEquals(655, decodeAccessories(got, isStart = true).f32)

        // 卸下后 f32 归零, 回落默认水泡 (真实客户端脱下上报 slot=0xFF + itemId 进入背包)
        val off = Unpooled.wrappedBuffer(e1(5) + e1(0) + e2(1) + e1(0xFF) + e4(930000655) + e1(1) + e1(1))
        with(ChangeEquipReq) { off.handle(cs) }
        assertEquals(0, decodeAccessories(body(SetPlayer(slotId = 0, player = user, isStart = true)), true).f32)
    }

    // ========================================================================
    // 幻影特效 (category 12, name == "Item/MotionBlur") → 尾部 E1 f29
    // 客户端 sub_44A856 读 f29 → sub_4F6E89/sub_68747F 写 CFxContext+0x1BC →
    // sub_535E60/sub_687DDE 读回 → CGOBomber_SetMotionBlurType ([fx+0x27A8])。
    // 255 = 未装备; 0 = Basic 半透明残影; 2..6 = Rainbow/Stripe/Shiny/Heart/Clover。
    // ========================================================================

    @Test
    fun testRealItemDefForMotionBlur() {
        val expectedParams = mapOf(
            900800001 to 0, // Basic Swish
            900800002 to 2, // Rainbow Swish
            900800003 to 3, // Stripe Swish
            900800004 to 4, // Glitter Swish
            900800005 to 5, // Love Swish
            900800006 to 6, // Clover Swish
        )
        expectedParams.forEach { (itemId, param) ->
            val def = ItemDefCatalog.find(itemId)
            assertEquals(12, def?.category, "itemId=$itemId category 必须为 12")
            assertEquals("Item/MotionBlur", def?.name, "itemId=$itemId name 必须为 Item/MotionBlur")
            assertEquals(param, def?.param, "itemId=$itemId param 必须为 $param")
        }
        // 普通 CharDeco (如 2073 CharDeco B0002) 也有 param=2, 但 name 不是 Item/MotionBlur
        val charDeco = ItemDefCatalog.find(2073)
        assertEquals(12, charDeco?.category)
        assertEquals("Item/CharDeco", charDeco?.name)
        assertEquals(2, charDeco?.param)
    }

    @Test
    fun testEquippedMotionBlurGoesIntoF29AndSurvivesGameStart() {
        listOf(
            900800001 to 0,
            900800002 to 2,
            900800003 to 3,
            900800004 to 4,
            900800005 to 5,
            900800006 to 6,
        ).forEach { (itemId, expectedParam) ->
            val roomBody = body(
                captureSetPlayer(slotId = 0, level = 1, isStart = false, equips = mapOf(bombSlot(8) to itemId))
            )
            assertEquals(
                expectedParam,
                decodeAccessories(roomBody, isStart = false).f29,
                "房间包 f29 必须等于 item=$itemId 的 param=$expectedParam",
            )
            val startBody = body(
                captureSetPlayer(slotId = 0, level = 1, isStart = true, equips = mapOf(bombSlot(8) to itemId))
            )
            assertEquals(
                expectedParam,
                decodeAccessories(startBody, isStart = true).f29,
                "开局包 f29 必须等于 item=$itemId 的 param=$expectedParam",
            )
        }
    }

    @Test
    fun testRegularCharDecoWithParam2To6DoesNotAffectF29() {
        // 2073 "CharDeco B0002": category=12, name="Item/CharDeco", param=2
        val got = body(captureSetPlayer(slotId = 0, level = 1, equips = mapOf(241 to 2073)))
        val acc = decodeAccessories(got)
        assertEquals(255, acc.f29, "普通 CharDeco 不能误写入 f29")
        assertEquals(listOf(Triple(-1, 1, 2)), acc.effects)
    }

    @Test
    fun testMotionBlurInvalidParamIgnored() {
        val fakeDef = { param: Int ->
            ItemDefEntry(
                itemId = 900800099, category = 12, name = "Item/MotionBlur",
                skinId = -1, targetCharId = 8, param = param,
            )
        }
        assertEquals(255, slotAccessoriesOf(mapOf(bombSlot(8) to 900800099)) { fakeDef(1) }.motionBlurType)
        assertEquals(255, slotAccessoriesOf(mapOf(bombSlot(8) to 900800099)) { fakeDef(7) }.motionBlurType)
        assertEquals(255, slotAccessoriesOf(mapOf(bombSlot(8) to 900800099)) { fakeDef(-1) }.motionBlurType)
    }

    @Test
    fun testEquipMotionBlurViaOp273ReachesStartPacket() {
        val cs = ClientSocket()
        val user = PlayerService.registerProfile(PlayerProfile(9103, "setplayer_blur", "blur"))
        cs.playerId = user.userId

        // 穿上 Rainbow Swish (900800002, param=2)
        val payload = e1(5) + e1(0) + e2(1) + e1(bombSlot(8)) + e4(900800002) + e1(1) + e1(1)
        val buf = Unpooled.wrappedBuffer(payload)
        with(ChangeEquipReq) { buf.handle(cs) }
        assertEquals(0, buf.readableBytes())
        assertEquals(2, decodeAccessories(body(SetPlayer(slotId = 0, player = user, isStart = true)), true).f29)

        // 卸下后 f29 恢复 255
        val off = Unpooled.wrappedBuffer(e1(5) + e1(0) + e2(1) + e1(0xFF) + e4(900800002) + e1(1) + e1(1))
        with(ChangeEquipReq) { off.handle(cs) }
        assertEquals(255, decodeAccessories(body(SetPlayer(slotId = 0, player = user, isStart = true)), true).f29)
    }

    // ========================================================================
    // 名牌样式 (category 18 ID_DECO.skinId) → CUser::Decode user_v8 (+0xB4)
    // ========================================================================

    private fun decodeNamePlate(bytes: ByteArray, isStart: Boolean = false): Int {
        val buf = Unpooled.wrappedBuffer(bytes)
        buf.skipBytes(if (isStart) 12 else 13)
        val sessionLen = buf.Decode2
        // session + v1(1)+v2(1)+v3(4)+v4(1)+v5(4)+level(2)+v7(4) = sessionLen + 17
        buf.skipBytes(sessionLen + 17)
        return buf.Decode4
    }

    @Test
    fun testEquippedNamePlateGoesIntoUserV8() {
        val plate = ItemDefCatalog.find(2441)!!
        assertEquals(18, plate.category)
        assertTrue(plate.skinId > 0)

        val roomBody = body(captureSetPlayer(slotId = 0, level = 1, isStart = false, equips = mapOf(220 to plate.itemId)))
        assertEquals(plate.skinId, decodeNamePlate(roomBody, isStart = false))

        val startBody = body(captureSetPlayer(slotId = 0, level = 1, isStart = true, equips = mapOf(220 to plate.itemId)))
        assertEquals(plate.skinId, decodeNamePlate(startBody, isStart = true))

        val emptyBody = body(captureSetPlayer(slotId = 0, level = 1, isStart = false))
        assertEquals(0, decodeNamePlate(emptyBody, isStart = false))
    }

    @Test
    fun testEquipNamePlateViaOp273ReachesSetPlayer() {
        val cs = ClientSocket()
        val user = PlayerService.registerProfile(PlayerProfile(9104, "setplayer_plate", "plate"))
        cs.playerId = user.userId
        val plate = ItemDefCatalog.find(2441)!!

        val equip = Unpooled.wrappedBuffer(e1(5) + e1(0) + e2(1) + e1(220) + e4(plate.itemId) + e1(1) + e1(1))
        with(ChangeEquipReq) { equip.handle(cs) }
        assertEquals(0, equip.readableBytes())
        assertEquals(plate.skinId, decodeNamePlate(body(SetPlayer(slotId = 0, player = user, isStart = false)), false))
        assertEquals(plate.skinId, decodeNamePlate(body(SetPlayer(slotId = 0, player = user, isStart = true)), true))

        val unequip = Unpooled.wrappedBuffer(e1(5) + e1(0) + e2(1) + e1(0xFF) + e4(plate.itemId) + e1(1) + e1(1))
        with(ChangeEquipReq) { unequip.handle(cs) }
        assertEquals(0, decodeNamePlate(body(SetPlayer(slotId = 0, player = user, isStart = true)), true))
    }

    // ========================================================================
    // 进阶幻影 (category 20 Item/AdvMotionBlur) → 尾部 E1 f30
    // ========================================================================

    @Test
    fun testEquippedAdvMotionBlurGoesIntoF30() {
        val advDef = ItemDefCatalog.find(920000001)!!
        assertEquals(20, advDef.category)
        assertEquals("Item/AdvMotionBlur", advDef.name)
        assertEquals(8, advDef.targetCharId)
        assertEquals(1, advDef.param)

        // 单独装备 category 20 进阶幻影 → f30=1 (f29 不改动，仍为 255)
        val advSlot = 24 * 7 + 5
        val roomAcc = decodeAccessories(
            body(captureSetPlayer(slotId = 0, level = 1, isStart = false, equips = mapOf(advSlot to 920000001))),
            isStart = false,
        )
        assertEquals(1, roomAcc.f30)
        assertEquals(255, roomAcc.f29)

        val startAcc = decodeAccessories(
            body(captureSetPlayer(slotId = 0, level = 1, isStart = true, equips = mapOf(advSlot to 920000001))),
            isStart = true,
        )
        assertEquals(1, startAcc.f30)
        assertEquals(255, startAcc.f29)
    }

    @Test
    fun testEquipAdvMotionBlurViaOp273ReachesStartPacket() {
        val cs = ClientSocket()
        val user = PlayerService.registerProfile(PlayerProfile(9105, "setplayer_advblur", "advblur"))
        cs.playerId = user.userId

        val advSlot = 24 * 7 + 5
        val equip = Unpooled.wrappedBuffer(e1(5) + e1(0) + e2(1) + e1(advSlot) + e4(920000001) + e1(1) + e1(1))
        with(ChangeEquipReq) { equip.handle(cs) }
        assertEquals(0, equip.readableBytes())
        assertEquals(1, decodeAccessories(body(SetPlayer(slotId = 0, player = user, isStart = true)), true).f30)

        val unequip = Unpooled.wrappedBuffer(e1(5) + e1(0) + e2(1) + e1(0xFF) + e4(920000001) + e1(1) + e1(1))
        with(ChangeEquipReq) { unequip.handle(cs) }
        assertEquals(0, decodeAccessories(body(SetPlayer(slotId = 0, player = user, isStart = true)), true).f30)
    }

    // ========================================================================
    // 进场特效 (category 4 Item/Fanfare### skinId) → 头部 E1 enterEffectId
    // ========================================================================

    private fun decodeEnterEffectId(bytes: ByteArray): Int {
        // CSetPlayerPacket (isStart=false): slot(1)+userId(4)+flag16(1)+flag20(1)+flag36(1)+dummy(1) = 9B,
        // 第 10 字节 (offset 9) 即 Encode1(enterEffectId)
        return (bytes[9].toInt() and 0xFF) xor 0x5A
    }

    @Test
    fun testEquippedFanfareGoesIntoEnterEffectId() {
        val fanfare0 = ItemDefCatalog.find(2227)!! // Fanfare 000, skinId=0
        assertEquals(4, fanfare0.category)
        assertEquals(0, fanfare0.skinId)

        val fanfare6 = ItemDefCatalog.find(2233)!! // Fanfare 006, skinId=6
        assertEquals(4, fanfare6.category)
        assertEquals(6, fanfare6.skinId)

        // 未装备时回落 255
        assertEquals(255, decodeEnterEffectId(body(captureSetPlayer(slotId = 0, level = 1, isStart = false))))
        // 装备 Fanfare 000 → enterEffectId = 0 (注意不能与未装备混淆)
        assertEquals(0, decodeEnterEffectId(body(captureSetPlayer(slotId = 0, level = 1, isStart = false, equips = mapOf(216 to 2227)))))
        // 装备 Fanfare 006 → enterEffectId = 6
        assertEquals(6, decodeEnterEffectId(body(captureSetPlayer(slotId = 0, level = 1, isStart = false, equips = mapOf(216 to 2233)))))
        // 开局态 (isStart=true) 不含 enterEffectId, 长度仍为 77B
        assertEquals(77, body(captureSetPlayer(slotId = 0, level = 1, isStart = true, equips = mapOf(216 to 2233))).size)
    }

    @Test
    fun testEquipFanfareViaOp273ReachesSetPlayer() {
        val cs = ClientSocket()
        val user = PlayerService.registerProfile(PlayerProfile(9106, "setplayer_fanfare", "fanfare"))
        cs.playerId = user.userId

        val equip = Unpooled.wrappedBuffer(e1(5) + e1(0) + e2(1) + e1(216) + e4(2228) + e1(1) + e1(1))
        with(ChangeEquipReq) { equip.handle(cs) }
        assertEquals(0, equip.readableBytes())
        assertEquals(1, decodeEnterEffectId(body(SetPlayer(slotId = 0, player = user, isStart = false))))

        val unequip = Unpooled.wrappedBuffer(e1(5) + e1(0) + e2(1) + e1(0xFF) + e4(2228) + e1(1) + e1(1))
        with(ChangeEquipReq) { unequip.handle(cs) }
        assertEquals(255, decodeEnterEffectId(body(SetPlayer(slotId = 0, player = user, isStart = false))))
    }
}
