package bnbemu.server

class Bomb(
    val id: Int,
    val ownerSlotId: Int,
    val pos: Int,
    val bombAttr: Int,
    var isSpecial: Boolean,
    var isMoving: Boolean = false,
    var state: Int = -1,
    var gridX: Int = 0,
    var gridY: Int = 0,
    var expireAt: Long = System.currentTimeMillis() + 2800,
    /** 飞行/滑行落地后的续命引信 (ms)；常规踢/抛泡 2000ms，海豹系冲击即爆泡置 0ms（落地即同 tick 引爆）。 */
    var landingFuseMs: Long = 2000L,
    /** 水泡爆炸威力（格数，默认 1，供服务端 Bot 危险区与命中判定使用）。 */
    var power: Int = 1,
    /** 是否为遥控水泡（C→S op 106 `bombFlags & 0x40`），用于危险时间图识别。 */
    var isRemote: Boolean = false,
) {
    fun updateState(now: Long): Boolean {
        if (now < expireAt) return false

        if (isMoving) {
            // 停止移動，延長時間
            isMoving = false
            expireAt = now + landingFuseMs
            state = 1
        } else {
            // 爆炸
            state = 0
        }
        return true
    }

    fun shouldRemove() = state == 0
}