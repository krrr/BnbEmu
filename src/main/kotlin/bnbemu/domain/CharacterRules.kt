package bnbemu.domain

import kotlin.random.Random

/**
 * 角色映射与进阶规则（单一事实源）。
 *
 * 统一收口原分散在 CreateSessionReq / Room / SelectBomberReq / UserInfoReq
 * 与 packet/user/UserInventory.kt 的角色规则。
 */
object CharacterRules {
    const val MARID_EVO_CARD_ITEM_ID = 2082

    /** 随机抽中隐藏角色的分母（1/30 命中隐藏池） */
    const val RANDOM_BOMBER_RARE_ROLL_DIVISOR = 30

    /** 隐藏角色双形态权重分母（1/3 出 Lodumani，2/3 出 Santa） */
    const val RANDOM_BOMBER_VARIANT_ROLL_DIVISOR = 3

    /** 基础普通角色数（0..7：Dao..Plunk，对应 BomberAttr 类别 0） */
    const val NORMAL_BOMBER_COUNT = 8

    /**
     * 解析选角实际生效的角色 ID：
     * 客户端在选角界面点击进阶角色时会上报基础角色 4（蓝蓝 Marid），
     * 当玩家持有并装备 2082 进阶卡（或未传入档案的规则查询）时映射为进阶形态 10（蓝妹妹 LuxuryMarid）。
     */
    fun resolveEffectiveBomber(requestedBomber: Int, profile: PlayerProfile? = null): Int =
        if (requestedBomber == 4 && (profile == null || profile.hasEquippedItem(MARID_EVO_CARD_ITEM_ID))) {
            10
        } else {
            requestedBomber
        }

    /**
     * 随机选角（问号哨兵 [bnbemu.packet.battle.RANDOM_CHARACTER_ID] = 13）掷骰，
     * - `29/30` 概率在基础 8 角色（`0..7`）中均匀抽取；
     * - `1/30` 概率命中隐藏角色池，再按 `1:2` 权重抽取（`1/3` 出 [CharacterType.Lodumani]，`2/3` 出 [CharacterType.Santa]）。
     */
    fun rollRandomBomber(rng: Random = Random.Default): Int =
        if (rng.nextInt(RANDOM_BOMBER_RARE_ROLL_DIVISOR) != 0) {
            rng.nextInt(NORMAL_BOMBER_COUNT)
        } else if (rng.nextInt(RANDOM_BOMBER_VARIANT_ROLL_DIVISOR) != 0) {
            CharacterType.Santa.value
        } else {
            CharacterType.Lodumani.value
        }

    private val characterTypeById: Map<Int, CharacterType> =
        CharacterType.entries.associateBy { it.value }

    /**
     * 角色 (bomber id) → 模型名（供 op 60 cat=3 表情/动作定义同步用）。
     * 默认取 [CharacterType.name]，仅对复用基础形态模型名的角色做特判。
     */
    fun bomberModelName(bomber: Int): String = when (bomber) {
        CharacterType.PoshEvie.value -> CharacterType.Marid.name
        CharacterType.SuperUni1.value -> CharacterType.SuperUni.name
        else -> characterTypeById[bomber]?.name ?: CharacterType.Dao.name
    }
}
