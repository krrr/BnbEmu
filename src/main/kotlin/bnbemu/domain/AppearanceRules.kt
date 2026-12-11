package bnbemu.domain

import bnbemu.data.ItemDefCatalog

/**
 * 外观相关字段的取值规则（供各下发包共用）。
 */
object AppearanceRules {

    /**
     * 已穿戴名牌的样式序号（0 = 未穿戴）。
     *
     * 名牌 = [ItemCategory.ID_DECO]（`Icon/ItemIDdeco_C###`），客户端 `CA.exe 0x00694232`
     * 按 `"IDDeco/IDDeco_C%03d"` 载入贴图，序号即 `ItemDef.skinId`；
     * 基础表样本 `2441 category=18 Icon/ItemIDdeco_C001 skinId=1`。
     *
     * 装备大类 = 9（`sub_67884E`: category 10/18 → 大类 9，槽位 216~239），
     * 因此从 [PlayerProfile.equips] 里按物品定义分类筛即可，不必解析槽位。
     */
    fun namePlateStyle(profile: PlayerProfile): Int = namePlateStyle(profile.equips)

    fun namePlateStyle(equips: Map<Int, Int>): Int =
        equips.entries
            .asSequence()
            .sortedBy { it.key }
            .mapNotNull { (_, itemId) -> if (itemId == 0) null else ItemDefCatalog.find(itemId) }
            .firstOrNull { it.category == ItemCategory.ID_DECO }
            ?.skinId?.coerceAtLeast(0) ?: 0

    /**
     * 已穿戴进场特效的样式序号（255 = 未穿戴，客户端读为 -1）。
     *
     * 进场特效 = [ItemCategory.FANFARE]（`Item/Fanfare###`），大类 9（槽位 216~239），
     * 对应 `SetPlayer` 头部 `enterEffectId`，客户端 `CA.exe sub_4D70D5` 播放 `"Fanfare%03d"`。
     */
    fun fanfareStyle(profile: PlayerProfile): Int = fanfareStyle(profile.equips)

    fun fanfareStyle(equips: Map<Int, Int>): Int =
        equips.entries
            .asSequence()
            .sortedBy { it.key }
            .mapNotNull { (_, itemId) -> if (itemId == 0) null else ItemDefCatalog.find(itemId) }
            .firstOrNull { it.category == ItemCategory.FANFARE }
            ?.skinId
            ?.takeIf { it in 0..254 }
            ?: 255

    /**
     * 等级内的经验千分比 0..999。
     *
     * 等级模型 ([bnbemu.service.PlayerService.settleMatch]) 里 exp 本身就是「本级内的千分比」
     * (满 1000 升级)，客户端经验环按 `60 * v / 999` 画 (`sub_5056EB`)，与结算包
     * (op 100 / GameResult E2 EXP%) 同一量纲。
     */
    fun expPercent(profile: PlayerProfile): Int = profile.exp.coerceIn(0, 999)
}
