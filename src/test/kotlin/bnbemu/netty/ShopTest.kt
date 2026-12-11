package bnbemu.netty

import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import bnbemu.packet.ChangeStage
import bnbemu.packet.shop.EnterShopResult
import bnbemu.packet.shop.EnterShopStage
import bnbemu.handler.shop.EnterShopReq
import bnbemu.handler.StageInitReq
import bnbemu.handler.StageStateSyncReq
import bnbemu.handler.user.UserInfoReq
import bnbemu.handler.user.sendUserInfo
import bnbemu.handler.room.ShopToRoomReq
import bnbemu.data.ShopCatalogData
import bnbemu.domain.CharacterRules
import bnbemu.domain.PlayerProfile
import bnbemu.domain.UserItemEntry
import bnbemu.packet.ClientStage
import bnbemu.packet.user.DEFAULT_BAG_LEVEL
import bnbemu.packet.room.PracticeSetSlotAI
import bnbemu.packet.shop.ShopVersion
import bnbemu.server.Room
import bnbemu.server.bomber
import bnbemu.service.PlayerService

class ShopTest {

    @Test
    fun testShopOpcodeBindings() {
        val recv315 = OpcodeManager.recvOps[315]
        val recv317 = OpcodeManager.recvOps[317]
        val recv37 = OpcodeManager.recvOps[37]
        val recv258 = OpcodeManager.recvOps[258]
        val recv278 = OpcodeManager.recvOps[278]

        assertEquals("EnterShopReq", recv315)
        assertEquals("ShopSyncReq", recv317)
        assertEquals("ShopUserSyncReq", recv37)
        assertEquals("ShopPackageMapReq", recv258)
        assertEquals("ShopStringTableReq", recv278)

        assertNotNull(handlerArray[315], "Handler 315 must be registered")
        assertNotNull(handlerArray[317], "Handler 317 must be registered")
        assertNotNull(handlerArray[37], "Handler 37 must be registered")
        assertNotNull(handlerArray[258], "Handler 258 must be registered")
        assertNotNull(handlerArray[278], "Handler 278 must be registered")

        val enterShopResultOp = OpcodeManager.getSendOp(EnterShopResult()::class.java)
        val enterShopStageOp = OpcodeManager.getSendOp(EnterShopStage()::class.java)

        assertEquals(259, enterShopResultOp, "EnterShopResult send opcode must be 259")
        assertEquals(17, enterShopStageOp, "EnterShopStage send opcode must be 17")
    }

    @Test
    fun testEnterShopResultPacket() {
        val pktSuccess = EnterShopResult(true)
        val buf = Unpooled.buffer()
        val sendPkt = SendPacketBase(buf)
        pktSuccess.encode(sendPkt)

        val inBuf = Unpooled.wrappedBuffer(buf.array(), 0, buf.writerIndex())
        val result = inBuf.Decode1
        assertEquals(1, result)

        val pktFail = EnterShopResult(false)
        val bufFail = Unpooled.buffer()
        val sendPktFail = SendPacketBase(bufFail)
        pktFail.encode(sendPktFail)

        val inBufFail = Unpooled.wrappedBuffer(bufFail.array(), 0, bufFail.writerIndex())
        val resultFail = inBufFail.Decode1
        assertEquals(0, resultFail)
    }

    @Test
    fun testChangeEquipAfterPurchase() {
        // 商城购买 Bomb 655 后客户端回的 C→S op 273 (action=2):
        //   E1(2) E1(0) E2(2) [E1(0x94) E4(2082)] [E1(0xFF) E4(930000655)]
        // 注意该变体**没有**尾部 E1(在线玩家数)+E1(1)，旧实现硬读尾部会越界。
        val raw = "58 5A A5 6B CE 96 CA 5B B7 A5 A1 A4 FC 9A"
            .split(" ")
            .map { it.toInt(16).toByte() }
            .toByteArray()

        val handler = handlerArray[273]
        assertNotNull(handler, "Handler 273 must be registered")

        val socket = ClientSocket()
        val user = PlayerService.registerProfile(PlayerProfile(9001, "shop_tester", "tester"))
        socket.playerId = user.userId

        val buf = Unpooled.wrappedBuffer(raw)
        with(handler!!) { buf.handle(socket) }

        assertEquals(0, buf.readableBytes(), "273 应被完整解析，不能因缺尾部字段抛异常")
        assertEquals(listOf(930000655), user.items.map { it.itemId }, "新买的物品应记入服务端背包")
        assertEquals(2082, user.equips[0x94], "装备槽 0x94 应记录为 2082")
    }

    @Test
    fun testBagItemsRideOnOp198() {
        // 背包物品必须并进 S→C op 198 下发，否则客户端 ReadEquippedInventory (0x67601D)
        // 清空重建时会把「商城里刚买的东西」抹掉；槽位必须是 0xFF（BAG_ONLY_SLOT），
        // 客户端 sub_65D55F 才会只塞进背包向量、不占装备槽。
        val bag = listOf(UserItemEntry(itemId = 710418))
        val entries = bnbemu.packet.user.bagInventoryEntries(bag)
        assertEquals(1, entries.size)
        assertEquals(710418, entries[0].itemId)
        assertEquals(bnbemu.packet.user.BAG_ONLY_SLOT, entries[0].slot)
        assertEquals("Item/ShopDeco", entries[0].token, "令牌应取自 op 60 定义表")

        val inventory = bnbemu.CaptureFixtures.DEFAULT_USER_INVENTORY_ITEMS + entries
        val pkt = bnbemu.packet.user.UserInventory(listOf(inventory, inventory))
        val buf = Unpooled.buffer()
        pkt.encode(SendPacketBase(buf))

        val inBuf = Unpooled.wrappedBuffer(buf.array(), 0, buf.writerIndex())
        assertEquals(2, inBuf.Decode1, "两位玩家各一份清单")
        repeat(2) {
            val count = inBuf.Decode4
            assertEquals(inventory.size, count)
            repeat(count) {
                inBuf.Decode4   // itemId
                inBuf.Decode1   // slot
                inBuf.Decode4   // param
                val tokLen = inBuf.Decode2
                inBuf.skipBytes(tokLen)  // 名字令牌
                inBuf.skipBytes(8)       // 到期时间
                inBuf.Decode4            // duration
                inBuf.Decode1            // status
            }
        }
        assertEquals(0, inBuf.readableBytes(), "op 198 包体应被完整消费")
    }

    @Test
    fun testEnterShopStagePacket() {
        val pkt = EnterShopStage()
        val buf = Unpooled.buffer()
        val sendPkt = SendPacketBase(buf)
        pkt.encode(sendPkt)

        val inBuf = Unpooled.wrappedBuffer(buf.array(), 0, buf.writerIndex())

        val mode = inBuf.Decode1
        val subMode = inBuf.Decode1
        val f3 = inBuf.Decode4
        val f4 = inBuf.Decode4
        val f5 = inBuf.Decode4
        val catalogRev = inBuf.Decode4
        val rev2 = inBuf.Decode4
        val rev3 = inBuf.Decode4
        val msg = inBuf.DecodeStr
        val bonusCount = inBuf.Decode4

        assertEquals(0, mode)
        assertEquals(0, subMode)
        assertEquals(0, f3)
        assertEquals(0, f4)
        assertEquals(0, f5)
        assertEquals(ShopCatalogData.CATALOG_HASH, catalogRev)
        assertTrue(bnbemu.data.ShopPackageData.PACKAGE_MAP_HASH != 0, "非空套装表的 packagemapRev 必须非 0")
        assertEquals(bnbemu.data.ShopPackageData.PACKAGE_MAP_HASH, rev2)
        assertEquals(bnbemu.packet.shop.SHOP_STRING_TABLE_HASH, rev3)
        assertEquals("", msg)
        assertEquals(0, bonusCount)
        assertEquals(0, inBuf.readableBytes())
    }

    @Test
    fun testShopCatalogHashMatchesClientCache() {
        // 客户端 sub_78C590 读 fxstock.ini 后，经 sub_78C120 把 body+5（[0x01][rawSize][zlib]）
        // 交给 sub_78BB60 算 Adler-32 存进 COSmartStream+0x14；sub_670CBE 拿它跟 op 261 比。
        // 下发值必须等于压缩块的戳；用未压缩块的戳会让客户端每次进频道都发 op 276。
        val block = ShopCatalogData.CACHE_BLOCK
        val plainBlock = ShopCatalogData.buildBlock(ShopCatalogData.DEFAULT_ITEMS)
        assertEquals(
            bnbemu.codec.Adler32.computeSsdBlock(block),
            ShopCatalogData.CATALOG_HASH,
            "CATALOG_HASH 必须等于客户端读盘后的 COSmartStream+0x14"
        )
        assertEquals(
            bnbemu.codec.Adler32.computeSsdBlock(plainBlock),
            ShopCatalogData.PLAIN_HASH,
            "PLAIN_HASH 必须等于未压缩块的 Adler-32"
        )
        assertNotEquals(
            ShopCatalogData.PLAIN_HASH,
            ShopCatalogData.CATALOG_HASH,
            "压缩块戳不能与未压缩块戳混淆"
        )

        assertEquals(0x18, block[0].toInt() and 0xFF)
        val payloadLen = (block[1].toInt() and 0xFF) or
            ((block[2].toInt() and 0xFF) shl 8) or
            ((block[3].toInt() and 0xFF) shl 16) or
            ((block[4].toInt() and 0xFF) shl 24)
        assertEquals(block.size - 5, payloadLen, "u32 len 必须等于块长-5")
        assertEquals(1, block[5].toInt() and 0xFF, "目录可压缩，客户端写盘 compress=1")

        val rawSize = (block[6].toInt() and 0xFF) or
            ((block[7].toInt() and 0xFF) shl 8) or
            ((block[8].toInt() and 0xFF) shl 16) or
            ((block[9].toInt() and 0xFF) shl 24)
        val expectedRaw = plainBlock.copyOfRange(6, plainBlock.size)
        assertEquals(expectedRaw.size, rawSize, "rawSize 必须等于 [count][items] 长度")

        val inflater = java.util.zip.Inflater()
        try {
            inflater.setInput(block, 10, block.size - 10)
            val raw = ByteArray(rawSize)
            assertEquals(rawSize, inflater.inflate(raw), "zlib 流应解出完整记录表")
            assertArrayEquals(expectedRaw, raw, "缓存块必须与 op 65 的记录表同源")
        } finally {
            inflater.end()
        }

        // op 261 实际下发的也必须是与缓存一致的戳
        val out = Unpooled.buffer()
        ShopVersion().encode(SendPacketBase(out))
        val inBuf = Unpooled.wrappedBuffer(out.array(), 0, out.writerIndex())
        assertEquals(1, inBuf.Decode1, "enableShop=1")
        assertEquals(ShopCatalogData.CATALOG_HASH, inBuf.Decode4)
        assertEquals(0, inBuf.readableBytes())
    }

    @Test
    fun testShopCatalogShipsCompressedBlock() {
        // op 65 下发压缩块（[0x18][u32 len][1][rawSize][zlib]），必须远低于客户端 131070B 收包缓冲上限。
        // 客户端 sub_78BB60 的 *a2==1 分支负责解压，解出的仍是 [count][items]。
        val blob = ShopCatalogData.CACHED_BLOB
        val plainBlock = ShopCatalogData.buildBlock(ShopCatalogData.DEFAULT_ITEMS)
        assertTrue(blob.size < 131_070, "压缩后线上块必须低于客户端 131070B 收包上限，实际 ${blob.size} B")
        assertTrue(blob.size < plainBlock.size / 4, "压缩后线上块应显著小于明文块（${blob.size} vs ${plainBlock.size} B）")
        assertArrayEquals(
            ShopCatalogData.CACHE_BLOCK,
            ssdDecode(blob),
            "线上块经 ssdEncode 逆变换后必须等于缓存块（0x18 头 + compress=1）"
        )
        assertEquals(0x18, ssdDecode(blob)[0].toInt() and 0xFF)
        assertEquals(1, ssdDecode(blob)[5].toInt() and 0xFF, "compress 标志必须是 1")
        assertArrayEquals(blob, ShopCatalogData.encode(ShopCatalogData.DEFAULT_ITEMS), "缓存 blob 必须与实时编码一致")
    }

    /** CA.exe sub_75DAF0 的逆变换，用于验证线上块解码（仅测试用） */
    private fun ssdDecode(enc: ByteArray): ByteArray {
        val out = ByteArray(enc.size)
        var i = 0
        while (i + 4 <= enc.size) {
            val be = ((enc[i].toInt() and 0xFF) shl 24) or
                ((enc[i + 1].toInt() and 0xFF) shl 16) or
                ((enc[i + 2].toInt() and 0xFF) shl 8) or
                (enc[i + 3].toInt() and 0xFF)
            val le = be xor 0x96CA5395.toInt()
            out[i] = le.toByte()
            out[i + 1] = (le ushr 8).toByte()
            out[i + 2] = (le ushr 16).toByte()
            out[i + 3] = (le ushr 24).toByte()
            i += 4
        }
        if (enc.size - i >= 2) {
            val be = ((enc[i].toInt() and 0xFF) shl 8) or (enc[i + 1].toInt() and 0xFF)
            val le = be xor 0xA569
            out[i] = le.toByte()
            out[i + 1] = (le ushr 8).toByte()
            i += 2
        }
        if (i < enc.size) out[i] = ((enc[i].toInt() and 0xFF) xor 0x5A).toByte()
        return out
    }

    @Test
    fun testBuildBlockRoundTripsBaseData() {
        // 1. 全量 shop_catalog.json（含原始 573 条与资源补全商品）buildBlock 后须无损往返
        val fromJson = ShopCatalogData.loadBaseItems()
        assertTrue(fromJson.size >= 573, "shop_catalog.json 条数不应少于原始 573 条，实际 ${fromJson.size}")
        assertEquals(fromJson, ShopCatalogData.decodeBlock(ShopCatalogData.buildBlock(fromJson)), "全量 shop_catalog.json buildBlock 后须无损往返")

        // 2. 客户端 sub_6615FF 要求 op 65 中的每条 item_id 都必须在 op 60 ItemDefCatalog 中存在
        val missingDefs = ShopCatalogData.DEFAULT_ITEMS.map { it.itemId }.distinct().filter {
            bnbemu.data.ItemDefCatalog.find(it) == null
        }
        assertTrue(missingDefs.isEmpty(), "商城目录存在 op 60 缺失的 item_id：${missingDefs.take(10)} (共 ${missingDefs.size} 个)")
    }

    @Test
    fun testShopCatalogJsonValidation() {
        // 错误 schema 必须 fail-fast
        assertThrows(IllegalStateException::class.java) {
            ShopCatalogData.parseItems("""{"schema":"bnbemu/wrong@1","items":[{"prod_id":1,"category":1,"name":"A","item_id":1}]}""")
        }
        // 未知字段必须 fail-fast
        assertThrows(IllegalStateException::class.java) {
            ShopCatalogData.parseItems("""{"schema":"bnbemu/shop_catalog@1","items":[{"prod_id":1,"category":1,"name":"A","item_id":1,"typo":1}]}""")
        }
        // 缺必填字段必须 fail-fast
        assertThrows(IllegalStateException::class.java) {
            ShopCatalogData.parseItems("""{"schema":"bnbemu/shop_catalog@1","items":[{"prod_id":1,"category":1,"name":"A"}]}""")
        }
        // 仅填必填字段时，其余字段使用 ShopItemEntry / ShopItemTail 默认值
        val parsed = ShopCatalogData.parseItems(
            """{"schema":"bnbemu/shop_catalog@1","items":[{"prod_id":42,"category":14,"name":"TestBomb","item_id":2000}]}"""
        )
        assertEquals(1, parsed.size)
        assertEquals(42, parsed[0].prodId)
        assertEquals(1, parsed[0].periodType)
        assertEquals(1, parsed[0].count)
        assertEquals("", parsed[0].desc)
        assertEquals(1, parsed[0].tail.f14)
    }

    @Test
    fun testSsdBlockLenSupportsFullU32Above64KB() {
        // 构造超过 65535 字节的商城目录块，验证 4 字节 u32le blockLen 读写与校验和均不截断
        val baseItems = ShopCatalogData.loadBaseItems()
        val expanded = baseItems + baseItems.mapIndexed { idx, item -> item.copy(prodId = 90_000_000 + idx) }
        val block = ShopCatalogData.buildBlock(expanded)
        assertTrue(block.size > 65_535, "扩充后明文块应大于 64KB，实际 ${block.size} B")

        val headerLen = (block[1].toInt() and 0xFF) or
            ((block[2].toInt() and 0xFF) shl 8) or
            ((block[3].toInt() and 0xFF) shl 16) or
            ((block[4].toInt() and 0xFF) shl 24)
        assertEquals(block.size - 5, headerLen, "blockLen 必须按 4 字节 u32le 写入完整长度")
        assertEquals(expanded, ShopCatalogData.decodeBlock(block), ">64KB 块须无损往返")
        assertEquals(
            bnbemu.codec.Adler32.computeZero(block, 5, block.size - 5),
            bnbemu.codec.Adler32.computeSsdBlock(block),
            "computeSsdBlock 须按 4 字节 u32le 校验 >64KB 块"
        )

        // 篡改第 4 字节（bit 24..31）必须被 4 字节长度校验拦住
        val corrupted = block.copyOf()
        corrupted[4] = 1
        assertThrows(IllegalStateException::class.java) {
            bnbemu.codec.Adler32.computeSsdBlock(corrupted)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShopCatalogData.decodeBlock(corrupted)
        }

        // 同时验证 ItemDefCatalog 压缩/未压缩块均可被 decodeBlock 无损解析
        val compressedDefs = bnbemu.data.ItemDefCatalog.buildBlock(bnbemu.data.ItemDefCatalog.DEFAULT_ITEMS, compress = true)
        val rawDefs = bnbemu.data.ItemDefCatalog.buildBlock(bnbemu.data.ItemDefCatalog.DEFAULT_ITEMS, compress = false)
        assertEquals(bnbemu.data.ItemDefCatalog.DEFAULT_ITEMS, bnbemu.data.ItemDefCatalog.decodeBlock(compressedDefs))
        assertEquals(bnbemu.data.ItemDefCatalog.DEFAULT_ITEMS, bnbemu.data.ItemDefCatalog.decodeBlock(rawDefs))
    }

    @Test
    fun testStageStateSyncOpcodeBinding() {
        // 商城退出真正发包的是 C→S op 97 (Encode1(stageState)), 不是选图用的 op 85
        assertEquals("StageStateSyncReq", OpcodeManager.recvOps[97], "C->S op 97 must be StageStateSyncReq")
        assertNotNull(handlerArray[97], "Handler 97 must be registered")
        assertSame(bnbemu.handler.StageStateSyncReq, handlerArray[97])

        // op 85 仍然是房间内选图, 不能被夺走
        assertEquals("SelectMapReq", OpcodeManager.recvOps[85])
    }

    @Test
    fun testShopExitStageStateTriggersChangeStage() {
        // 真实日志 (退出商城): payload = 5A -> Encode1(0)
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val buf = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
        with(bnbemu.handler.StageStateSyncReq) { buf.handle(cs) }
        assertEquals(0, buf.readableBytes(), "1B body 必须被完整消费")

        val pkt = ch.readOutbound<PKT>()
        assertNotNull(pkt, "stageState=0 必须回应 S->C op 97 ChangeStage(11)")
        assertEquals(97, OpcodeManager.getSendOp(ChangeStage(11)::class.java))

        val out = Unpooled.buffer()
        pkt.encode(SendPacketBase(out))
        // Encode2(11) with cipherDegree 3: 0x000B ^ 0xA569 = 0xA562 (BE)
        assertEquals(0xA5, out.readUnsignedByte().toInt())
        assertEquals(0x62, out.readUnsignedByte().toInt())
        assertEquals(0, out.readableBytes())

        ch.finish()
    }

    @Test
    fun testShopEnterStageStateHasNoResponse() {
        // 进商城时客户端上报 5B -> Encode1(1), 只是通知, 不应有任何回包
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val buf = Unpooled.wrappedBuffer(byteArrayOf(0x5B.toByte()))
        with(bnbemu.handler.StageStateSyncReq) { buf.handle(cs) }
        assertEquals(0, buf.readableBytes())
        assertNull(ch.readOutbound<PKT>(), "stageState=1 不应回包")

        ch.finish()
    }

    @Test
    fun testShopExitStageStateAndChangeStagePacket() {
        // 商城退出时客户端发送: 5A (Encode1(0))
        val buf = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
        val stageState = buf.Decode1
        assertEquals(0, stageState, "Decoded stageState must be 0 for shop exit")
        assertEquals(0, buf.readableBytes())

        // 服务端应答 S->C op 97 ChangeStage(11)
        val pkt = bnbemu.packet.ChangeStage(11)
        val op = OpcodeManager.getSendOp(pkt::class.java)
        assertEquals(97, op, "ChangeStage send opcode must be 97")

        val outBuf = Unpooled.buffer()
        val sendPkt = SendPacketBase(outBuf)
        pkt.encode(sendPkt)

        val inBuf = Unpooled.wrappedBuffer(outBuf.array(), 0, outBuf.writerIndex())
        val stageId = inBuf.Decode2
        assertEquals(11, stageId, "Stage ID must be 11 (Lobby stage)")
        assertEquals(0, inBuf.readableBytes())
    }

    /** 把 S→C op 97 的 PKT 编码再解出 stageId */
    private fun readStageId(pkt: PKT): Int {
        val out = Unpooled.buffer()
        pkt.encode(SendPacketBase(out))
        val inBuf = Unpooled.wrappedBuffer(out.array(), 0, out.writerIndex())
        val stageId = inBuf.Decode2
        assertEquals(0, inBuf.readableBytes(), "ChangeStage 包体只应有 2 字节")
        return stageId
    }

    @Test
    fun testShopExitFromRoomReturnsToRoom() {
        // 回归: 练习房内点商城 → 点返回, 必须回房间 (ChangeStage(12)), 不能被踢回大厅
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            cs.stage = ClientStage.Room.value // 模拟 C→S op 75 进房后 CreateSessionReq 置的舞台

            // C→S op 315: E1(tab=0) -> 5A
            val enter = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
            with(EnterShopReq) { enter.handle(cs) }
            assertEquals(0, enter.readableBytes())
            assertEquals(ClientStage.Shop.value, cs.stage)
            assertEquals(ClientStage.Room.value, cs.shopReturnStage, "进商城前必须记住来源舞台")

            // 商城里再点一次商城按钮, 不能把来源覆盖成 14
            val enterAgain = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
            with(EnterShopReq) { enterAgain.handle(cs) }
            assertEquals(ClientStage.Room.value, cs.shopReturnStage, "重复进商城要保留最初的来源舞台")

            while (ch.readOutbound<PKT>() != null) { /* 清掉 259/17/201 进商城回包 */ }

            // C→S op 97: E1(0) -> 5A, 点「返回」
            val exit = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
            with(StageStateSyncReq) { exit.handle(cs) }
            assertEquals(0, exit.readableBytes())

            val pkt = ch.readOutbound<PKT>()
            assertNotNull(pkt, "退出商城必须回应 S→C op 97")
            assertEquals(97, OpcodeManager.getSendOp(pkt!!::class.java))
            assertEquals(ClientStage.Room.value, readStageId(pkt), "从房间进商城必须回 ChangeStage(12), 不能是 11")
            assertEquals(ClientStage.Room.value, cs.stage)
            assertNull(ch.readOutbound<PKT>(), "回房间路径不应额外下发回大厅的数据")
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testShopExitFromLobbyStillReturnsToLobby() {
        // 大厅进商城返回仍然回大厅, 不能被上面的修复带偏
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            cs.stage = ClientStage.Lobby.value
            val enter = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
            with(EnterShopReq) { enter.handle(cs) }
            assertEquals(ClientStage.Lobby.value, cs.shopReturnStage)
            while (ch.readOutbound<PKT>() != null) { /* 清掉进商城回包 */ }

            val exit = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
            with(StageStateSyncReq) { exit.handle(cs) }

            val pkt = ch.readOutbound<PKT>()
            assertNotNull(pkt)
            assertEquals(ClientStage.Lobby.value, readStageId(pkt!!))
            assertEquals(ClientStage.Lobby.value, cs.stage)
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testShopToRoomReqConfirmsRoomStage() {
        // ChangeStage(12) 之后客户端会发 C→S op 80 (E2 + E4, 纯通知)
        assertEquals("ShopToRoomReq", OpcodeManager.recvOps[80])
        assertNotNull(handlerArray[80], "op 80 必须绑定 handler, 否则会刷 UNKNOWN 日志")

        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        Room.enter(Room(executor = ch.eventLoop()))
        try {
            cs.stage = ClientStage.Shop.value
            cs.shopReturnStage = ClientStage.Room.value
            val buf = Unpooled.wrappedBuffer(
                byteArrayOf(0xA5.toByte(), 0x69, 0x96.toByte(), 0xCA.toByte(), 0x53, 0x95.toByte())
            )
            with(ShopToRoomReq) { buf.handle(cs) }
            assertEquals(0, buf.readableBytes(), "E2 + E4 必须被完整消费")
            assertEquals(ClientStage.Room.value, cs.stage, "客户端已切回房间, 服务端舞台状态要跟上")
            val pkts = generateSequence { ch.readOutbound<PKT>() }.toList()
            val firstPkt = pkts.firstOrNull()
            assertNotNull(firstPkt, "切回房间后必须补推房间链 sendRoomEntryChain")
            assertTrue(pkts.any { OpcodeManager.getSendOp(it::class.java) == 83 }, "房间链必须包含 EnterSessionResult(83)")
        } finally {
            Room.leave()
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testShopToRoomReqIsNotShopSpecific() {
        // 二进制复核结论: op 80 只在「ChangeStage 目标为房间舞台」时发, 与来源是不是商城无关。
        // 即使 shopReturnStage 还停留在 11, 只要客户端已到达房间舞台, 服务端状态也要同步成 12。
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        Room.enter(Room(executor = ch.eventLoop()))
        try {
            cs.stage = ClientStage.Shop.value
            cs.shopReturnStage = ClientStage.Lobby.value
            val buf = Unpooled.wrappedBuffer(
                byteArrayOf(0xA5.toByte(), 0x69, 0x96.toByte(), 0xCA.toByte(), 0x53, 0x95.toByte())
            )
            with(ShopToRoomReq) { buf.handle(cs) }
            assertEquals(ClientStage.Room.value, cs.stage)
            assertNotNull(ch.readOutbound<PKT>(), "op 80 同样补推房间链 sendRoomEntryChain")
        } finally {
            Room.leave()
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testStageInitReqClearsRoomStage() {
        // 回大厅后客户端自动发 op 78; 之后从大厅进商城应回大厅而不是残留的房间
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            cs.stage = ClientStage.Room.value
            with(StageInitReq) { Unpooled.buffer().handle(cs) }
            assertEquals(ClientStage.Lobby.value, cs.stage)

            val enter = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
            with(EnterShopReq) { enter.handle(cs) }
            assertEquals(ClientStage.Lobby.value, cs.shopReturnStage)
            while (ch.readOutbound<PKT>() != null) { /* 清掉回包 */ }

            val exit = Unpooled.wrappedBuffer(byteArrayOf(0x5A.toByte()))
            with(StageStateSyncReq) { exit.handle(cs) }
            val pkt = ch.readOutbound<PKT>()
            assertNotNull(pkt)
            assertEquals(ClientStage.Lobby.value, readStageId(pkt!!))
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testOp103PacketNameIsRegistered() {
        // 改名后 opcode_send.yaml 的 key 必须与函数名一致, 否则 OpcodeManager 扫不到 op 103
        assertEquals(103, OpcodeManager.getSendOp(PracticeSetSlotAI(1)::class.java))
    }

    @Test
    fun testShopReturnRestoresCharacterOnClient() {
        // 行为级回归: 返回房间必须把服务端权威角色回灌到客户端 CUserDynamicInfo，
        // 否则客户端带着商城舞台残留的角色值打开名片，名片就会显示错误角色。
        // 断言的是「名片最终显示的角色」，不是快照 / 忽略上报 / 重设槽位等实现细节。
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        val userId = 9310
        val chosen = 7 // Plunk, 既不是默认皮蛋(0) 也不是抓包基准的宝宝(5)

        fun bodyOf(pkt: PKT): ByteArray {
            val out = Unpooled.buffer()
            pkt.encode(SendPacketBase(out))
            return ByteArray(out.readableBytes()).also { out.readBytes(it) }
        }
        fun e1(v: Int) = byteArrayOf((v xor 0x5A).toByte())

        val user = PlayerService.registerProfile(PlayerProfile(userId, "shop_ret_tester", "tester"))
        cs.playerId = user.userId
        PlayerService.selectBomber(user.userId, chosen)
        val room = Room.enter(Room(executor = ch.eventLoop()))
        room.slots[0].assignHuman(user.userId, cs)
        room.slots[0].bomber = chosen

        try {
            // 模拟客户端 CUserDynamicInfo 里残留的商城角色值 (宝宝 5)，与服务端权威角色不一致
            var clientCudiBomber = 5
            cs.stage = ClientStage.Shop.value
            cs.shopReturnStage = ClientStage.Room.value

            // 返回房间 (C→S op 80)
            with(ShopToRoomReq) {
                Unpooled.wrappedBuffer(
                    byteArrayOf(0xA5.toByte(), 0x69, 0x96.toByte(), 0xCA.toByte(), 0x53, 0x95.toByte())
                ).handle(cs)
            }
            val pkts = generateSequence { ch.readOutbound<PKT>() }.toList()
            val byOp = pkts.groupBy { OpcodeManager.getSendOp(it::class.java) }

            // 客户端只会按收到的 op 20 更新 CUserDynamicInfo；没有 op 20、或回灌值不对，
            // 它就仍带着商城残留的角色值，后续名片必然显示错误角色。
            byOp[20].orEmpty().firstOrNull()?.let { op20 ->
                clientCudiBomber = (bodyOf(op20)[28].toInt() and 0xFF) xor 0x5A
            }

            // 打开名片: 客户端上报 CUDI 里的角色，服务端同步后弹名片 (op 66 → sendUserInfo)
            with(UserInfoReq) { Unpooled.wrappedBuffer(e1(1) + e1(clientCudiBomber)).handle(cs) }
            sendUserInfo(cs, 0)

            // op 20 必须把客户端 CUserDynamicInfo 的当前角色恢复为服务端权威值 chosen
            assertEquals(chosen, clientCudiBomber, "返回房间时 S→C op 20 必须把 CUDI 恢复为 Plunk ($chosen)")
            assertEquals(chosen, user.bomber, "服务端档案角色必须保持为 Plunk ($chosen)")
            assertEquals(chosen, room.slots[0].bomber.toInt(), "房间槽位角色必须保持为 Plunk ($chosen)")

            val profile = generateSequence { ch.readOutbound<PKT>() }
                .firstOrNull { OpcodeManager.getSendOp(it::class.java) == 73 }
            assertNotNull(profile, "必须下发 S→C op 73 UserInfoResult")
            // cat=15 角色卡不再进背包/装备列表，op 73 不再夹带伪造的 slot 15 条目
            val hex = bodyOf(profile!!).joinToString("") { "%02x".format(it) }
            assertFalse(hex.contains("%08x".format(5 xor 0x96CA5395.toInt()) + "55"))
        } finally {
            Room.leave()
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testShopReturnPreservesBagLevel() {
        // 回归: op 20 第 13 项 = 背包等级 (CA.exe 0x6E623C → sub_663F28 → CUDI + 3s + 123)。
        // 从商城返回房间时本路径单独下发 op 20、后面没有 op 413，若该项写 0，
        // 背包容量 = 8×0 = 0，IsBagFull 恒真，再进商城买任何东西都报 "Your item bag is full."。
        // 现在由 UserDynamicInfo 的默认值 DEFAULT_BAG_LEVEL 保证，本用例端到端锁住它；
        // 默认值被改回 0，或本路径被改成显式传 0，都会在这里失败。
        val cs = ClientSocket()
        val ch = EmbeddedChannel(cs)
        try {
            cs.stage = ClientStage.Shop.value
            cs.shopReturnStage = ClientStage.Room.value
            with(ShopToRoomReq) {
                Unpooled.wrappedBuffer(
                    byteArrayOf(0xA5.toByte(), 0x69, 0x96.toByte(), 0xCA.toByte(), 0x53, 0x95.toByte())
                ).handle(cs)
            }
            val op20 = generateSequence { ch.readOutbound<PKT>() }
                .firstOrNull { OpcodeManager.getSendOp(it::class.java) == 20 }
            assertNotNull(op20, "商城返回房间必须下发 op 20 回灌角色")

            val out = Unpooled.buffer()
            op20!!.encode(SendPacketBase(out))
            val body = ByteArray(out.readableBytes()).also { out.readBytes(it) }
            val raw = Unpooled.wrappedBuffer(body)
            raw.skipBytes(29)
            assertEquals(
                DEFAULT_BAG_LEVEL,
                raw.readUnsignedShort() xor 0xA569,
                "op 20 第 13 项必须保住背包等级，否则商城购买恒报背包已满"
            )
        } finally {
            ch.finishAndReleaseAll()
        }
    }

    @Test
    fun testAddedBattleSuppliesAndSetsAreValidAndPurchasable() {
        val packages = bnbemu.data.ShopPackageData.packages
        assertEquals(59, packages.size, "应包含 59 个套装")
        assertEquals(166, bnbemu.data.ShopPackageData.mapEntries.size, "应包含 166 条 op 66 映射")

        for (pkg in packages) {
            val catalogEntry = ShopCatalogData.findByProdId(pkg.prodId)
            assertNotNull(catalogEntry, "套装 ${pkg.prodId} (${pkg.name}) 必须在商城目录中")
            for (memberProdId in pkg.memberProdIds) {
                assertNotNull(
                    ShopCatalogData.findByProdId(memberProdId),
                    "套装 ${pkg.name} 的子商品 $memberProdId 必须在商城目录中"
                )
            }
        }

        // 验证 15 个战斗消耗品 + 1 个背包扩容均可查表且定义完整
        val supplyProdIds = (91_000_001..91_000_016).toList()
        for (pid in supplyProdIds) {
            val entry = ShopCatalogData.findByProdId(pid)
            assertNotNull(entry, "缺少商品 $pid")
            assertNotNull(bnbemu.data.ItemDefCatalog.find(entry!!.itemId), "缺少物品定义 ${entry.itemId}")
        }

        // 购买套装应展开所有子商品；重复购买纯外观套装报 ALREADY_OWNED
        val user = PlayerService.registerProfile(PlayerProfile(9902, "pkg_tester", "tester", lucci = 1_000_000))
        val setEntry = ShopCatalogData.findByProdId(92_004_014)!! // Golden Jade Set (3 items)
        val pkgRes = PlayerService.purchaseCatalogItem(user.userId, setEntry)
        assertEquals(bnbemu.service.PurchaseStatus.SUCCESS, pkgRes.status)
        assertEquals(1_000_000 - setEntry.price, user.lucci)
        val pkgDef = bnbemu.data.ShopPackageData.findByProdId(setEntry.prodId)!!
        assertTrue(pkgDef.memberItemIds.all { mid -> user.items.any { it.itemId == mid } })
        assertEquals(
            bnbemu.service.PurchaseStatus.ALREADY_OWNED,
            PlayerService.purchaseCatalogItem(user.userId, setEntry).status
        )

        // 购买战斗消耗品（针 x10）可堆叠；购买背包扩容（20069）不可重复购买
        val needle = ShopCatalogData.findByProdId(91_000_001)!!
        assertEquals(bnbemu.service.PurchaseStatus.SUCCESS, PlayerService.purchaseCatalogItem(user.userId, needle).status)
        assertEquals(bnbemu.service.PurchaseStatus.SUCCESS, PlayerService.purchaseCatalogItem(user.userId, needle).status)
        assertEquals(20, user.items.first { it.itemId == needle.itemId }.count)

        val bag = ShopCatalogData.findByProdId(91_000_015)!!
        assertEquals(bnbemu.service.PurchaseStatus.SUCCESS, PlayerService.purchaseCatalogItem(user.userId, bag).status)
        assertEquals(bnbemu.service.PurchaseStatus.ALREADY_OWNED, PlayerService.purchaseCatalogItem(user.userId, bag).status)
    }
}
