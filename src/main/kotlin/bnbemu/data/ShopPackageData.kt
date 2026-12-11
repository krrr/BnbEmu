package bnbemu.data

import bnbemu.codec.Adler32
import bnbemu.codec.buildSsdBlock
import bnbemu.codec.u16le
import bnbemu.codec.u32le
import bnbemu.packet.shop.PackageMapEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream

private const val SHOP_PACKAGES_SOURCE_PATH = "data/shop_packages.json"
private const val SHOP_PACKAGES_SCHEMA = "bnbemu/shop_packages@1"

data class ShopPackageDef(
    val prodId: Int,
    val category: Int,
    val name: String,
    val memberProdIds: List<Int>,
    val memberItemIds: List<Int>,
)

/**
 * 商城套装映射主数据管理器（加载 `data/shop_packages.json`，供 op 66 与购买展开复用）。
 */
object ShopPackageData {
    val packages: List<ShopPackageDef> by lazy { parse(DataResource.text(SHOP_PACKAGES_SOURCE_PATH)) }

    private val byProdId: Map<Int, ShopPackageDef> by lazy { packages.associateBy { it.prodId } }

    val mapEntries: List<PackageMapEntry> by lazy {
        packages.flatMap { pkg ->
            pkg.memberProdIds.map { memberProdId -> PackageMapEntry(pkg.prodId, memberProdId) }
        }
    }

    fun buildBlock(entries: List<PackageMapEntry> = mapEntries): ByteArray {
        require(entries.size <= 0xFFFF) { "PackageMap 条数超出 u16 上限: ${entries.size}" }
        val body = ByteArrayOutputStream().apply {
            u16le(entries.size)
            entries.forEach {
                u32le(it.packageItemId)
                u32le(it.memberItemId)
            }
        }.toByteArray()
        return buildSsdBlock(body)
    }

    val CACHE_BLOCK: ByteArray by lazy { buildBlock(mapEntries) }

    val PACKAGE_MAP_HASH: Int by lazy { Adler32.computeSsdBlock(CACHE_BLOCK) }

    fun findByProdId(prodId: Int): ShopPackageDef? = byProdId[prodId]

    private fun parse(text: String): List<ShopPackageDef> {
        val root = Json.parseToJsonElement(text) as? JsonObject
            ?: error("shop_packages.json 根节点必须是 JSON 对象")
        val schema = (root["schema"] as? JsonPrimitive)?.content
        check(schema == SHOP_PACKAGES_SCHEMA) {
            "shop_packages.json schema 不符: 期望 $SHOP_PACKAGES_SCHEMA, 实得 $schema"
        }
        val arr = root["items"] as? JsonArray
            ?: error("shop_packages.json 缺少 items 数组")
        return arr.mapIndexed { idx, el ->
            val obj = el as? JsonObject
                ?: error("shop_packages.json items[$idx] 必须是 JSON 对象")
            ShopPackageDef(
                prodId = (obj["prod_id"] as? JsonPrimitive)?.intOrNull
                    ?: error("shop_packages.json items[$idx] 缺少 prod_id"),
                category = (obj["category"] as? JsonPrimitive)?.intOrNull
                    ?: error("shop_packages.json items[$idx] 缺少 category"),
                name = (obj["name"] as? JsonPrimitive)?.content
                    ?: error("shop_packages.json items[$idx] 缺少 name"),
                memberProdIds = (obj["member_prod_ids"] as? JsonArray)?.map {
                    (it as? JsonPrimitive)?.intOrNull
                        ?: error("shop_packages.json items[$idx].member_prod_ids 含非整数")
                } ?: error("shop_packages.json items[$idx] 缺少 member_prod_ids"),
                memberItemIds = (obj["member_item_ids"] as? JsonArray)?.map {
                    (it as? JsonPrimitive)?.intOrNull
                        ?: error("shop_packages.json items[$idx].member_item_ids 含非整数")
                } ?: error("shop_packages.json items[$idx] 缺少 member_item_ids"),
            )
        }
    }
}
