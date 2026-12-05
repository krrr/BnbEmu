package bnbemu.data

import bnbemu.packet.battle.AirplaneItemWeight
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.yamlList
import com.charleskorn.kaml.yamlMap
import org.tinylog.kotlin.Logger

/**
 * 局内「飞机空投道具」权重表
 *
 * 真端 `CGameSession::SendAirplaneItemProb`(`FxServer.exe.c:36914`) 在发 S→C op 175 时
 * **现场 fopen("iteminfo.txt")** 读这份文件：两个列表，各以「条目数」开头，条目是
 * `道具名 权重` 空格分隔；道具名经 `CItemAttr::GetItemidx`(`CA.exe sub_65E897`) 解析成
 * `ItemAttr` 记录下标。列表一 = 飞机空投池，列表二 = 任务图/卡丁车图池
 * (`m_MissionInfo[0] == 1` 时改用列表二)。文件缺失时整包都不发。
 *
 * 本项目把同一份数据搬进 `data/airdrop_items.json`（JSON 是 YAML 1.2 子集，项目已有的 kaml 直接解析，
 * 不新增依赖；风格与 `data/fxdynmapinfo.json` 一致），取舍：
 * - 两个列表都解析，但**只有 `airplane` 上线**：EN 客户端的列表二不在封包里，而是客户端
 *   `CItemAttr+0x72764` 那份本地列表(`sub_65E286` 里 `rand()%100 < 任务图百分比` 时才走它)，
 *   服务端无法填充，见 [bnbemu.packet.battle.DynamicItemTable] 的说明；
 * - 解析不到的名字(真端会写 `-1`，客户端 `sub_6789E1` 判定非法后跳过)在这里丢弃并告警，
 *   同时池子权重合计会掉出 100，启动日志能立刻看出问题；
 * - 缺字段 / schema 不符 / 权重越界一律 fail-fast（数据文件是唯一事实源，不静默降级）。
 *
 * ⚠️ 权重是重复次数：客户端 `S2C_Op175_SetDynamicItemTable`
 * (`CA.exe 0x0054D0A6`) 把每条按权重展开成 100 槽的池子 `CItemMan+0x26484`
 * (`sub_65E879` 拷 400B)，飞机每投一件就从池子里 `rand()%100` 抽一件。所以每个列表的
 * 权重各自加满 100 才能覆盖整个池子，缺的槽位是 `-1`(抽到就中止本次空投)。
 */
object AirplaneItemTable {

    private const val SOURCE_PATH = "data/airdrop_items.json"
    private const val SCHEMA = "bnbemu/airdrop_items@1"

    /** 两个列表在 JSON（以及真端文件）里的顺序：0 = 飞机空投，1 = 任务图（列表二）。 */
    private val LIST_KEYS = listOf("airplane", "mission")

    /** 权重按 `E1` 上线，且客户端池子只有 100 槽。 */
    private const val MAX_WEIGHT = 255
    private const val POOL_SLOTS = 100

    private val parsed: List<List<AirplaneItemWeight>> by lazy { load() }

    /** 列表一：飞机空投池（S→C op 175 实际下发的就是它）。 */
    val airplaneDrops: List<AirplaneItemWeight> get() = parsed.getOrElse(0) { emptyList() }

    /** 列表二：任务图池（客户端本地列表，本项目不下发，仅留档对照）。 */
    val missionDrops: List<AirplaneItemWeight> get() = parsed.getOrElse(1) { emptyList() }

    /**
     * 解析整份 JSON，返回 `[airplane, mission]` 两个列表（顺序即 [LIST_KEYS]）。
     *
     * fail-fast：schema 不符 / 缺数组 / 条目缺字段 / 权重越界都直接抛异常；
     * 只有「道具名解析不到」是告警 + 丢弃（对齐真端下发 `-1`、客户端跳过的语义）。
     */
    internal fun parse(text: String): List<List<AirplaneItemWeight>> {
        val root = Yaml.default.parseToYamlNode(text).yamlMap
        val schema = (root.entries.entries.firstOrNull { it.key.content == "schema" }?.value as? YamlScalar)?.content
        check(schema == SCHEMA) { "airdrop_items.json schema 不符: 期望 $SCHEMA, 实得 $schema" }
        return LIST_KEYS.map { key -> parseList(root, key) }
    }

    private fun parseList(root: YamlMap, key: String): List<AirplaneItemWeight> {
        val node = root.entries.entries.firstOrNull { it.key.content == key }?.value
            ?: error("airdrop_items.json 缺少 $key 数组")
        return node.yamlList.items.mapNotNull { item ->
            val entry = item.yamlMap
            val name = scalar(entry, key, "name")
            val weight = int(entry, key, "weight")
            check(weight in 0..MAX_WEIGHT) { "airdrop_items.json $key 条目 $name 权重越界: $weight" }
            val itemType = BattleAttrCatalog.findItemType(name)
            if (itemType < 0) {
                Logger.warn("[Airplane] airdrop_items.json $key 道具名无法解析: $name (真端会下发 -1, 客户端跳过)")
                return@mapNotNull null
            }
            AirplaneItemWeight(itemType = itemType, weight = weight)
        }
    }

    private fun scalar(map: YamlMap, listKey: String, key: String): String {
        val node = map.entries.entries.firstOrNull { it.key.content == key }?.value
            ?: error("airdrop_items.json $listKey 条目缺少字段 $key")
        return (node as? YamlScalar)?.content
            ?: error("airdrop_items.json $listKey 字段 $key 不是标量")
    }

    private fun int(map: YamlMap, listKey: String, key: String): Int {
        val raw = scalar(map, listKey, key)
        return raw.toIntOrNull() ?: error("airdrop_items.json $listKey 字段 $key 不是整数: $raw")
    }

    private fun load(): List<List<AirplaneItemWeight>> {
        val lists = parse(DataResource.text(SOURCE_PATH))
        lists.forEachIndexed { idx, list ->
            val slots = list.sumOf { it.weight }
            val text = "[Airplane] iteminfo ${LIST_KEYS[idx]}: ${list.size} 条 (权重合计 $slots/$POOL_SLOTS) " +
                list.joinToString { "${it.itemType}x${it.weight}" }
            if (slots == POOL_SLOTS) {
                Logger.info(text)
            } else {
                Logger.warn("$text —— 权重不足 100 槽, 抽到空槽会中止本次空投")
            }
        }
        return lists
    }
}
