package bnbemu.handler.user

import io.netty.util.AttributeKey
import bnbemu.domain.AppearanceRules
import bnbemu.domain.CharacterRules
import bnbemu.domain.DEFAULT_LUCCI
import bnbemu.domain.EQUIP_SLOTS_PER_GROUP
import bnbemu.domain.StarterKit
import bnbemu.domain.UserItemEntry
import bnbemu.netty.ClientSocket
import bnbemu.netty.Decode1
import bnbemu.netty.PKTHandler
import bnbemu.packet.user.PRESENCE_IN_CHANNEL
import bnbemu.packet.user.UserDynamicInfoValue
import bnbemu.packet.user.UserEquipEntry
import bnbemu.packet.user.UserInfoResult
import bnbemu.server.Channel
import bnbemu.server.Room
import bnbemu.server.bomber
import bnbemu.service.PlayerService
import bnbemu.service.player
import bnbemu.service.protocolProfile
import org.tinylog.kotlin.Logger

private val LAST_USER_INFO_SEND_TIME = AttributeKey.valueOf<Long>("LAST_USER_INFO_SEND_TIME")

/**
 * S→C op 73 名片里的装备槽位列表（直接读取玩家统一库存的已穿戴条目）。
 *
 * slot 只放**子槽位**（如 2082 进阶卡→4），客户端按 itemId 查 op 60 定义表的
 * category 自行还原装备大类，所以复合槽位这里取 `% 24`（见 `docs/agents-notes-equip.md`）。
 */
private fun buildEquipEntries(inventory: List<UserItemEntry>): List<UserEquipEntry> =
    inventory
        .filter { it.isEquipped && it.itemId != 0 }
        .map { entry ->
            val slot = entry.equipSlot!! % EQUIP_SLOTS_PER_GROUP
            UserEquipEntry(itemId = entry.itemId, slot = slot, param1 = 1, param2 = 0)
        }

/**
 * 下发用户详细资料与动态属性 (支持时间防抖 500ms)
 */
fun sendUserInfo(c: ClientSocket, slotIndex: Int = 0) {
    val now = System.currentTimeMillis()
    val last = c.ch.attr(LAST_USER_INFO_SEND_TIME).get() ?: 0L
    if (now - last < 500) {
        return
    }
    c.ch.attr(LAST_USER_INFO_SEND_TIME).set(now)

    val player = c.player
    val charName = player?.charName?.ifEmpty { PlayerService.activeProfile.charName }
        ?: PlayerService.activeProfile.charName
    val lucci = player?.lucci ?: DEFAULT_LUCCI

    // 先同步客户端 Lucci 动态属性 (CUserDynamicInfo 玩家槽 0)
    c send UserDynamicInfoValue(0, lucci)

    // 安全约束: CMyPageDialog 仅分配 2 个槽位 (0=自己, 1=对比目标), 必须在 0..1 范围内,
    // 超过 1 会在 0x67973E ([0x009E06C0 + slotIndex * 0x438]) 发生堆越界导致 0xC0000005 崩溃闪退
    val safeSlotIndex = slotIndex.coerceIn(0, 1)

    val inventory = player?.inventory ?: StarterKit.defaultInventory()
    val equips = buildEquipEntries(inventory)
    if (equips.isNotEmpty()) {
        Logger.debug("[UserInfoReq] op 73 装备槽: ${equips.joinToString { "${it.itemId}@${it.slot}" }}")
    }
    Logger.debug(
        "[UserInfoReq] op 73 进度: level=${player?.level ?: 5}" +
            " exp=${player?.exp ?: 0}(千分比 ${player?.let { AppearanceRules.expPercent(it) } ?: 0})" +
            " 战绩=${player?.win ?: 0}/${player?.draw ?: 0}/${player?.lose ?: 0}"
    )

    c send UserInfoResult(
        isSelf = true,
        slotIndex = safeSlotIndex,
        characterName = charName,
        gender = 0,
        motto = player?.motto ?: "",
        guildName = "",
        guildRank = 0,
        win = player?.win ?: 0,
        draw = player?.draw ?: 0,
        lose = player?.lose ?: 0,
        curExp = player?.exp ?: 0,
        maxExp = 1000,
        expPercent = player?.let { AppearanceRules.expPercent(it) } ?: 0,
        recentWin = player?.win ?: 0,
        recentLose = player?.lose ?: 0,
        recentDraw = player?.draw ?: 0,
        rankedWin = player?.win ?: 0,
        rankedDraw = player?.draw ?: 0,
        rankedLose = player?.lose ?: 0,
        level = player?.level ?: 5,
        favorite = player?.favorite ?: "Bazzi",
        sweetieName = "",
        equips = equips,
        // 单机版：自己固定显示「在当前频道」。
        // 客户端没有「整行不显示」的状态值 —— sub_5E7888 对任何 state 都会写一句文案
        // （0=NotLogged、1=LoggedInLoginServer、10=ConnectedTo、11=商店、其他=ConnectedTo2），
        // 见 UserInfoResult 里 PRESENCE_* 的注释，所以只能走状态 10。
        // 房间号默认 0xFFFF = 停在频道等待室，第二行即 "In the channel waiting room."，
        // 不做「在 xx 房间 / 对局中」的细分。 // 频道名固定取第一个频道
        presenceState = PRESENCE_IN_CHANNEL,
        channelName = Channel.current.name,
    )
}

/**
 * 下发其他玩家的详细资料 (展示他人名片 COtherUserPageDialog)
 *
 * 单机版没有别人在线：presence 相关字段一律走默认值（state=0），
 * 资料页状态行固定显示 "Currently not logged in."，与真实服务器上「对方不在线」的表现一致。
 */
fun sendOtherUserInfo(c: ClientSocket, targetCharName: String) {
    // 优先从房间槽位玩家、当前频道在线用户或档案仓储中查找
    val targetSlot = Room.current?.slots?.find { it.protocolProfile?.charName.equals(targetCharName, ignoreCase = true) }
    val targetPlayer = targetSlot?.protocolProfile
        ?: Channel.current.findOnlineUser(targetCharName)?.profile
        ?: PlayerService.findByCharName(targetCharName)

    val equips = buildEquipEntries(targetPlayer?.inventory ?: StarterKit.defaultInventory())

    val win = targetPlayer?.win ?: 10
    val draw = targetPlayer?.draw ?: 0
    val lose = targetPlayer?.lose ?: 5
    val exp = targetPlayer?.exp ?: 500
    val expPercent = targetPlayer?.let { AppearanceRules.expPercent(it) } ?: exp.coerceIn(0, 999)
    val level = targetPlayer?.level ?: 5
    val motto = targetPlayer?.motto?.ifEmpty { "PopTag Forever!" } ?: "PopTag Forever!"
    val gender = 0
    val favorite = targetPlayer?.favorite ?: "Bazzi"

    c send UserInfoResult(
        isSelf = false,
        slotIndex = 0,
        characterName = targetCharName,
        gender = gender,
        motto = motto,
        guildName = "",
        guildRank = 0,
        win = win,
        draw = draw,
        lose = lose,
        curExp = exp,
        maxExp = 1000,
        expPercent = expPercent,
        recentWin = win,
        recentLose = lose,
        recentDraw = draw,
        rankedWin = win,
        rankedDraw = draw,
        rankedLose = lose,
        level = level,
        favorite = favorite,
        sweetieName = "",
        equips = equips
    )
}

/**
 * C->S op 73: 客户端槽位角色/状态同步请求 (UserInfoReq)
 *
 * 逆向确认 (CA.exe EN v18):
 * - 发包点: CA.exe 0x004F881E
 *   - 触发点包括:
 *     1. 商城退出: CShopStageNew::ExitShop (0x005CDAF2)
 *     2. 个人名片首次打开: CStage::OnMyPageButton (0x00501BAF)
 *     3. 切换舞台/阶段: CMainSystem::SetStage (0x0068EA26)
 *     4. 商城购买/装扮更新等 (0x005DE3B4)
 * - 包体结构: Encode1(count) + repeat(count) { Encode1(bomberId) }
 *   (日志样本: 5B 5A -> count=1, bomberId=0; 5B 5E -> count=1, bomberId=4)
 * - 关键机制与防误触发说明:
 *   客户端在此包仅上报本地各槽位选中的角色 ID (bomberId)，以同步服务端角色状态，
 *   本身并不期望服务端回显 S->C op 73 (UserInfoResult)！
 *   ⚠️ 游戏内 CMyPageDialog 唯一定义的构造与弹出点位于 0x004FBB6F (CStage::OnUserInfoResult -> 0x004FBFD4)。
 *   若服务端在此处下发 S->C op 73 UserInfoResult，客户端无论处于何种状态 (例如商城退出时)，
 *   均会无条件弹出 CMyPageDialog 对话框，导致商城退出时误打开账号资料界面！
 *   因此本 Handler 仅负责消费载荷并更新槽位角色，切勿在此下发 UserInfoResult。
 *   名片弹窗功能由 C->S op 66 (UserRestrictReq) 的 isMe==1 分支精准驱动。
 */
val UserInfoReq = PKTHandler { c ->
    val count = Decode1
    val bomberIds = (0 until count).map { Decode1 }

    // 客户端上报的是各槽位已选角色 ID (bomberIds), 同步更新 Player 与房间槽位角色。
    //
    // ⚠️ 关键: 商城/大厅里换角色**只靠这个包**上报 (商城的选角界面不发 op 273 装备包,
    //    退出商城时那发 273 是 action=1 count=0 的空包), 所以这里必须写 User.bomber:
    //    旧实现只写 `Room.slots.find { it.user?.c == c }` —— 大厅里玩家不在房间槽位上,
    //    于是 user.bomber 永远停在旧值, 下一次 op 20/op 60 仍用旧角色,
    //    表现就是「商城换角色 → 返回大厅变回默认角色」(反过来大厅用的是 op 87, 所以正常)。
    val player = c.player
    val userSlot = Room.current?.slots?.find {
        it.humanClient === c || (player != null && it.humanUserId == player.userId)
    }
    // ⚠️ 上限 31 与「值没变就不写」都依赖客户端 0x006E50F0 的掩码：
    //    原版是 `CUDI_bomber & 7`（3 bit），25 会被读成 1 —— 打开名片上报 1，服务端就把 25 洗成 1，
    //    char 命令在大厅里等于被撤销。已用 tools/patch_char_mask.py 把该字节改成 `&0x1F`
    //    （CBomberAttr 正好 32 条 = 0..31）。打补丁后上报的是真实 id；进阶角色仍是客户端
    //    折回的基础 4/7/…，所以 resolveEffectiveBomber 照旧生效。
    //    未打补丁的客户端只会报 0..7，这里不猜、不兜底。
    if (bomberIds.isNotEmpty() && bomberIds[0] in 0..31) {
        // 与 op 87 SelectBomberReq 同一约定: 持有 2082 进阶卡时蓝蓝 (4) 走进阶形态 10
        val effective = CharacterRules.resolveEffectiveBomber(bomberIds[0], player)
        if (player != null && player.bomber != effective) {
            Logger.info("[UserInfoReq] 角色同步: bomber ${player.bomber} → $effective (上报 ${bomberIds[0]})")
            PlayerService.selectBomber(player.userId, effective)
        }
        userSlot?.bomber = effective.toByte()
    }
}


/*
  - **打开时序与二次卡死根因**：
    1. 首次打开：客户端在 `0x00501B50` (`CStage::OnMyPageButton`) 发送 `op 301 MyPageReq`，调用 `0x006E5135` 检查内部标志位 `[0x00993E70 + 0x358]`。首次非 0，调用 `0x004F881E` 发送 `C->S op 73 UserInfoReq`，并在 `0x006E4CDA` 将 `0x358` 设为 0（锁定），最后发送 `C->S op 66 UserRestrictReq`。
    2. 关闭对话框：`CMyPageDialog` 析构发送 `op 74 WatchUserInfoReq (5A 5A -> 0, 0)` 与 `op 273 ChangeEquipReq (11 字节)`，但并不会将 `0x358` 恢复为 1。
    3. 第二次及后续打开：`0x00501B50` 检查 `0x358 == 0`，直接 `je 0x501bb4` 跳过发送 `op 73`，**仅发送 `op 301` 与 `op 66`**。
    4. 弹窗触发机制：游戏内 `CMyPageDialog` 唯一定义的构造与弹出点位于 `0x004FBB6F` (`CStage::OnUserInfoResult` -> `0x004FBFD4`)，必须收到 **`S->C op 73 UserInfoResult`** 才会弹出窗口。此前服务端仅对 `op 73` 回包且未在 `op 66` 回包，导致第二次打开时客户端因不发 `op 73` 而永久卡死等待。
    5. 服务端修复方案：在 `UserInfoReq (73)` 与 `UserRestrictReq (66)` 中统一调用 `sendUserInfo(c, slotIndex)` 下发 `op 122 UserDynamicInfoValue` 与 `op 73 UserInfoResult`，并加入 500ms 连接级时间防抖，既避免首次连续两包造成重复回包，又保证第二次打开由 `op 66` 顺利唤醒弹窗。
  - **字符串 Degree-3 加密与字段错位修复**：
    - 字符串 Token 编码：`CA.exe 0x0078F910` 在 degree 1..3 帧中强制调用 `0x0075DAF0` 进行 token 变换（4B LE 读 XOR 0x96CA5395 按 BE 写回；尾 2B XOR 0xA569；尾 1B XOR 0x5A）。若直接发送明文 ASCII 字符串（如 `ffdf`、`PopTag Forever!`）会被客户端解密为乱码（如 `ó5¬ð`、`Á#¥ÆÓs...`）。服务端发送字符串必须使用 `EncodeTokenStr`（基于 `encodeName`）。
    - 59 个字段与 UI 控件映射（`PUserInfoResult::Decode` `0x00449F23` 与 `CMyPageDialog::InitData` `0x005E2790`）：
      - `errCode` (E4, 0)、`isSelf` (E4, 1) + if (isSelf) `slotIndex` (E1, 0)
      - `+0x44`: Nickname (角色名, `EncodeTokenStr`)
      - `+0x74`: Gender (性别: 0=男, 1=女, `Encode1`)
      - `+0x180`: Profile (个性签名, Tab 1)
      - `+0x168`: Guild (公会名, `EncodeTokenStr`)
      - `+0x164`: GuildRank (`Encode1`)
      - `+0x78`: Wins (`Encode4`)
      - `+0x7c`: Draws (`Encode4`)
      - `+0x80`: Losses (`Encode4`)（此前早期版本将 level/exp/lucci 错位写入胜负平，导致战绩显示为 5 Wins 0 Draws 1234567 Losses，现已校正）
      - `+0x8c`: curExp (`Encode4`)、`+0x90`: maxExp (`Encode4`)
      - `+0x2c`: Sweetie (伴侣名, `EncodeTokenStr`)、`+0x5c`: Favorite (最喜爱角色, `EncodeTokenStr`)
      - `+0x98`: Level (`Encode4`)
      - Lucci 金币由先行下发的 `UserDynamicInfoValue(0, lucci)`（op 122）写入客户端单例 `CUserDynamicInfo`。
  - 实现见 `handler/UserInfoReq.kt` + `handler/UserRestrictReq.kt` + `packet/UserInfoResult.kt`；关闭包见 `handler/WatchUserInfoReq.kt` (74) + `handler/ChangeEquipReq.kt` (273)；单元测试见 `src/test/kotlin/bnbemu/netty/MyPageTest.kt`。
  - **名片装扮与天梯奖杯条目（S→C op 73 UserInfoResult）**：
    客户端反序列化 `UserInfoResult` 时在 `0x0044A178` 读取 `[esi + 0xec]`（`subListCount`，装备条目数）及循环条目（`Encode4(itemId) + Encode1(slot) + Encode4(param1) + Encode4(param2)`）。`sub_5F488E` 实际属于 `CSeasonLadderWnd`（读取这批条目显示天梯奖杯），`COtherUserPageDialog::InitData` (`0x005E2F9B`) 则通过 `sub_5DE6E0` 渲染他人形象（`cat=15` 基础角色卡同样无效，真正装扮走 `equip[4/5/6/9/10]` 与真实已穿戴物品）。
 */
