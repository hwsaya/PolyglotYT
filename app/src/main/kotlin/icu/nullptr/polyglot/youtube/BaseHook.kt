package icu.nullptr.polyglot.youtube

import org.luckypray.dexkit.DexKitBridge

interface BaseHook {
    val name: String
    val totalHooks: Int

    /** 可选 Hook 装不上只降级，不触发失败 Toast 与自检警告。 */
    val optional: Boolean get() = false

    fun install(dexkit: DexKitBridge): Int
}
