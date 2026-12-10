package bnbemu.data

import bnbemu.utils.ACP
import bnbemu.codec.Adler32
import bnbemu.codec.buildSsdBlock
import bnbemu.codec.ssdEncode
import bnbemu.codec.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val SHOP_CATALOG_SOURCE_PATH = "data/shop_catalog.json"
private const val SHOP_CATALOG_SCHEMA = "bnbemu/shop_catalog@1"

/** 商城支付币种（对应 CA.exe `CShopItem::GetPayType` `0x0066108D` = `ShopItemTail.payType`） */
enum class ShopCurrency {
    CASH,
    LUCCI,
    GCOUPON,
}

/**
 * 商城物品属性尾部 (36 字节)
 * 对应 CA.exe CShopItem::Read (0x00662171 ~ 0x0066228D) 反序列化的价格与属性字段:
 * - price1, price2: 2 × u32 LE (常规价 / 折扣价)
 * - sortOrder: i32 LE (商城排序权重，升序排列；<= -10000 进 NEW，-9999..-1001 进 HOT，-999..-1 仅分类内置顶，>= 0 普通)
 * - f3 ~ f6, f8, f10 ~ f13: 状态/参数栏位
 * - payType: u8 (支付币种: 0=NX Cash, 1=Lucci, 2=GCoupon)
 * - f14: u8 (0x01 = 激活/可拥有标志)
 */
data class ShopItemTail(
    val price1: Int = 0,
    val price2: Int = 0,
    val f3: Int = 0,
    val f4: Int = 0,
    val f5: Int = 0,
    val f6: Int = 0,
    val sortOrder: Int = 0,
    val f8: Int = 0,
    val payType: Int = 0,
    val f10: Long = 0,
    val f11: Int = 0,
    val f12: Long = 0,
    val f13: Long = 0,
    val f14: Int = 1,
) {
    fun encode(out: ByteArrayOutputStream) {
        out.u32le(price1)
        out.u32le(price2)
        out.u16le(f3)
        out.u8(f4)
        out.u16le(f5)
        out.u16le(f6)
        out.u32le(sortOrder)
        out.u8(f8)
        out.u8(payType)
        out.u32le((f10 and 0xFFFFFFFFL).toInt())
        out.u16le(f11)
        out.u32le((f12 and 0xFFFFFFFFL).toInt())
        out.u32le((f13 and 0xFFFFFFFFL).toInt())
        out.u8(f14)
    }

    companion object {
        val DEFAULT_ACTIVE = ShopItemTail()

        fun decode(buf: ByteBuffer): ShopItemTail {
            val p1 = buf.int
            val p2 = buf.int
            val f3 = buf.short.toInt() and 0xFFFF
            val f4 = buf.get().toInt() and 0xFF
            val f5 = buf.short.toInt() and 0xFFFF
            val f6 = buf.short.toInt() and 0xFFFF
            val sortOrder = buf.int
            val f8 = buf.get().toInt() and 0xFF
            val payType = buf.get().toInt() and 0xFF
            val f10 = buf.int.toLong() and 0xFFFFFFFFL
            val f11 = buf.short.toInt() and 0xFFFF
            val f12 = buf.int.toLong() and 0xFFFFFFFFL
            val f13 = buf.int.toLong() and 0xFFFFFFFFL
            val f14 = buf.get().toInt() and 0xFF
            return ShopItemTail(p1, p2, f3, f4, f5, f6, sortOrder, f8, payType, f10, f11, f12, f13, f14)
        }
    }
}

/**
 * 商城/库存条目 (与 CA.exe CShopItem 一一对应)
 */
data class ShopItemEntry(
    val prodId: Int,
    val category: Int,
    val name: String,
    val periodType: Int = 1,
    val itemId: Int,
    val count: Int = 1,
    val desc: String = "",
    val tail: ShopItemTail = ShopItemTail.DEFAULT_ACTIVE,
) {
    val price: Int get() = tail.price1

    val currency: ShopCurrency
        get() = when (tail.payType) {
            1 -> ShopCurrency.LUCCI
            2 -> ShopCurrency.GCOUPON
            else -> ShopCurrency.CASH
        }

    fun encode(out: ByteArrayOutputStream) {
        out.u32le(prodId)
        out.u8(category)
        val nameBytes = name.toByteArray(ACP)
        out.u32le(nameBytes.size)
        out.write(nameBytes)
        out.u16le(periodType)
        out.u32le(itemId)
        out.u32le(count)
        val descBytes = desc.toByteArray(ACP)
        out.u32le(descBytes.size)
        out.write(descBytes)
        tail.encode(out)
    }

    companion object {
        fun decode(buf: ByteBuffer): ShopItemEntry {
            val prodId = buf.int
            val category = buf.get().toInt() and 0xFF
            val nameLen = buf.int
            val nameBytes = ByteArray(nameLen)
            buf.get(nameBytes)
            val name = String(nameBytes, ACP)
            val periodType = buf.short.toInt() and 0xFFFF
            val itemId = buf.int
            val count = buf.int
            val descLen = buf.int
            val descBytes = ByteArray(descLen)
            buf.get(descBytes)
            val desc = String(descBytes, ACP)
            val tail = ShopItemTail.decode(buf)
            return ShopItemEntry(prodId, category, name, periodType, itemId, count, desc, tail)
        }
    }
}

/**
 * 商城目录主数据管理器（与 [FxdynMapInfo] / [MapCatalog] 平级）。
 * 负责从单一事实源 `data/shop_catalog.json` 加载商品列表、商品查询、缓存块与版本戳生成。
 */
object ShopCatalogData {
    private val KNOWN_ITEM_KEYS = setOf(
        "prod_id", "category", "name", "period_type", "item_id", "count", "desc",
        "price1", "price2", "f3", "f4", "f5", "f6", "sort_order", "f8", "pay_type",
        "f10", "f11", "f12", "f13", "f14",
    )

    /** 读取源 JSON 文本，供加载与回归测试复用。 */
    fun readSourceText(): String = DataResource.text(SHOP_CATALOG_SOURCE_PATH)

    fun loadBaseItems(): List<ShopItemEntry> = parseItems(readSourceText())

    fun parseItems(text: String): List<ShopItemEntry> {
        val root = Json.parseToJsonElement(text) as? JsonObject
            ?: error("shop_catalog.json 根节点必须是 JSON 对象")
        val schema = stringField(root, "schema")
        check(schema == SHOP_CATALOG_SCHEMA) {
            "shop_catalog.json schema 不符: 期望 $SHOP_CATALOG_SCHEMA, 实得 $schema"
        }
        val arr = root["items"] as? JsonArray
            ?: error("shop_catalog.json 缺少 items 数组")
        check(arr.isNotEmpty()) { "shop_catalog.json 的 items 为空" }
        check(arr.size <= 0xFFFF) { "商品数 ${arr.size} 超过 u16 count 上限" }
        val encoder = ACP.newEncoder()
        return arr.mapIndexed { idx, el ->
            val obj = el as? JsonObject
                ?: error("shop_catalog.json items[$idx] 必须是 JSON 对象")
            val unknown = obj.keys - KNOWN_ITEM_KEYS
            check(unknown.isEmpty()) { "shop_catalog.json items[$idx] 含未知字段: $unknown" }

            val name = acpString(obj, "name", idx, encoder)
            val desc = optAcpString(obj, "desc", "", idx, encoder)
            ShopItemEntry(
                prodId = i32(obj, "prod_id", idx),
                category = u8(obj, "category", idx),
                name = name,
                periodType = optU16(obj, "period_type", 1, idx),
                itemId = i32(obj, "item_id", idx),
                count = optI32(obj, "count", 1, idx),
                desc = desc,
                tail = ShopItemTail(
                    price1 = optI32(obj, "price1", 0, idx),
                    price2 = optI32(obj, "price2", 0, idx),
                    f3 = optU16(obj, "f3", 0, idx),
                    f4 = optU8(obj, "f4", 0, idx),
                    f5 = optU16(obj, "f5", 0, idx),
                    f6 = optU16(obj, "f6", 0, idx),
                    sortOrder = optI32(obj, "sort_order", 0, idx),
                    f8 = optU8(obj, "f8", 0, idx),
                    payType = optU8(obj, "pay_type", 0, idx),
                    f10 = optU32(obj, "f10", 0L, idx),
                    f11 = optU16(obj, "f11", 0, idx),
                    f12 = optU32(obj, "f12", 0L, idx),
                    f13 = optU32(obj, "f13", 0L, idx),
                    f14 = optU8(obj, "f14", 1, idx),
                ),
            )
        }
    }

    private fun stringField(obj: JsonObject, key: String): String {
        val prim = obj[key] as? JsonPrimitive
            ?: error("shop_catalog.json 缺少字段 $key")
        check(prim.isString) { "shop_catalog.json 字段 $key 必须是字符串" }
        return prim.content
    }

    private fun acpString(obj: JsonObject, key: String, idx: Int, encoder: java.nio.charset.CharsetEncoder): String {
        val prim = obj[key] as? JsonPrimitive
            ?: error("shop_catalog.json items[$idx] 缺少字段 $key")
        check(prim.isString) { "shop_catalog.json items[$idx].$key 必须是字符串" }
        val s = prim.content
        check(encoder.canEncode(s)) { "shop_catalog.json items[$idx].$key 含非 windows-1252 字符: $s" }
        return s
    }

    private fun optAcpString(
        obj: JsonObject,
        key: String,
        default: String,
        idx: Int,
        encoder: java.nio.charset.CharsetEncoder,
    ): String = if (key in obj) acpString(obj, key, idx, encoder) else default

    private fun i32(obj: JsonObject, key: String, idx: Int): Int {
        val prim = obj[key] as? JsonPrimitive
            ?: error("shop_catalog.json items[$idx] 缺少字段 $key")
        check(!prim.isString) { "shop_catalog.json items[$idx].$key 必须是整数" }
        return prim.intOrNull ?: error("shop_catalog.json items[$idx].$key 不是有效 32 位整数: ${prim.content}")
    }

    private fun optI32(obj: JsonObject, key: String, default: Int, idx: Int): Int =
        if (key in obj) i32(obj, key, idx) else default

    private fun u8(obj: JsonObject, key: String, idx: Int): Int {
        val v = i32(obj, key, idx)
        check(v in 0..0xFF) { "shop_catalog.json items[$idx].$key 越界 (u8): $v" }
        return v
    }

    private fun optU8(obj: JsonObject, key: String, default: Int, idx: Int): Int =
        if (key in obj) u8(obj, key, idx) else default

    private fun optU16(obj: JsonObject, key: String, default: Int, idx: Int): Int {
        if (key !in obj) return default
        val v = i32(obj, key, idx)
        check(v in 0..0xFFFF) { "shop_catalog.json items[$idx].$key 越界 (u16): $v" }
        return v
    }

    private fun optU32(obj: JsonObject, key: String, default: Long, idx: Int): Long {
        if (key !in obj) return default
        val prim = obj[key] as? JsonPrimitive
            ?: error("shop_catalog.json items[$idx] 缺少字段 $key")
        check(!prim.isString) { "shop_catalog.json items[$idx].$key 必须是整数" }
        val v = prim.longOrNull ?: error("shop_catalog.json items[$idx].$key 不是有效整数: ${prim.content}")
        check(v in 0L..0xFFFFFFFFL) { "shop_catalog.json items[$idx].$key 越界 (u32): $v" }
        return v
    }

    fun decodeBlock(bytes: ByteArray): List<ShopItemEntry> {
        val plain = unpackSsdBlock(bytes)
        val buf = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.short.toInt() and 0xFFFF
        val items = ArrayList<ShopItemEntry>(count)
        for (i in 0 until count) {
            items.add(ShopItemEntry.decode(buf))
        }
        return items
    }

    fun buildBlock(items: List<ShopItemEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        out.u16le(items.size)
        for (item in items) {
            item.encode(out)
        }
        // 含 6B SSD 块头后补齐至 4 字节对齐，与 shop_catalog_base.bin 逐字节一致
        val pad = (4 - ((out.size() + 6) % 4)) % 4
        for (i in 0 until pad) {
            out.u8(0)
        }
        return buildSsdBlock(out.toByteArray(), compress = false)
    }

    fun encode(items: List<ShopItemEntry>): ByteArray {
        val plain = buildBlock(items)
        return ssdEncode(buildSsdBlock(plain.copyOfRange(6, plain.size)))
    }

    val DEFAULT_ITEMS: List<ShopItemEntry> by lazy { loadBaseItems() }

    private val byProdId: Map<Int, ShopItemEntry> by lazy {
        DEFAULT_ITEMS.associateBy { it.prodId }
    }

    fun findByProdId(prodId: Int): ShopItemEntry? = byProdId[prodId]

    fun adler32Zero(data: ByteArray, offset: Int, length: Int): Int =
        Adler32.computeZero(data, offset, length)

    val CACHE_BLOCK: ByteArray by lazy {
        val plain = buildBlock(DEFAULT_ITEMS)
        buildSsdBlock(plain.copyOfRange(6, plain.size))
    }

    val CATALOG_HASH: Int by lazy { Adler32.computeSsdBlock(CACHE_BLOCK) }

    val PLAIN_HASH: Int by lazy { Adler32.computeSsdBlock(buildBlock(DEFAULT_ITEMS)) }

    val CACHED_BLOB: ByteArray by lazy { ssdEncode(CACHE_BLOCK) }
}
