package dev.praxis.core.model.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 客户端 UA 伪装预设的回归护栏。
 *
 * ## 为什么这些断言值得写
 *
 * 这些 UA 字符串是**逐字**从上游参考实现抄来的，任何一个字符错都会让
 * 上游把请求当「非官方客户端」拒掉（workbuddy 的 11-128 就是这样来的）。
 * 手改一次（比如「顺手」把版本号写整齐）就会静默失效，而失效的表现是
 * 「上游 400」—— 与 UA 看起来毫无关系，极难定位。
 *
 * 所以这里把关键取值**钉死**成字面量断言。
 */
class ClientUaPresetTest {

    @Test
    fun `五个目标客户端的 UA 逐字固定`() {
        // 逐字断言：改一个字符（版本号、空格、括号）都要让测试红。
        assertEquals("deepseek-harness/0.3.1", ClientUaPreset.DeepSeekHarness.ua)
        assertEquals(
            "codex_cli_rs/0.160.1 (Windows 10.0.26100; x86_64)",
            ClientUaPreset.Codex.ua,
        )
        assertEquals(
            "WorkBuddy/5.9.3 WorkBuddy/5.9.3 CLI/2.165.0",
            ClientUaPreset.WorkBuddy.ua,
        )
        assertEquals(
            "Antigravity/4.3.0 (Windows NT 10.0; Win64; x64) " +
                "Chrome/132.0.6834.160 Electron/39.2.3",
            ClientUaPreset.Antigravity.ua,
        )
        assertEquals(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36",
            ClientUaPreset.DoubaoWork.ua,
        )
    }

    @Test
    fun `Off 的 ua 是空串`() {
        // 空串 = 不改 UA，与「没有这个功能」完全一致。
        // 若写成别的值（比如 "default"），关闭伪装时会发出一个假 UA。
        assertEquals("", ClientUaPreset.Off.ua)
    }

    @Test
    fun `除 Off 外每个预设的 ua 都非空`() {
        ClientUaPreset.entries.filter { it != ClientUaPreset.Off }.forEach { preset ->
            assertTrue(
                "${preset.name} 的 ua 不能为空",
                preset.ua.isNotBlank(),
            )
        }
    }

    @Test
    fun `预设 ua 两两不重复`() {
        // 重复的话 findByUa 只能命中最前面的那个，界面回显会错。
        val all = ClientUaPreset.entries.filter { it != ClientUaPreset.Off }.map { it.ua }
        assertEquals("预设 UA 不能重复", all.size, all.toSet().size)
    }

    @Test
    fun `findByUa 命中预设`() {
        assertEquals(
            ClientUaPreset.Codex,
            ClientUaPreset.findByUa("codex_cli_rs/0.160.1 (Windows 10.0.26100; x86_64)"),
        )
    }

    @Test
    fun `findByUa 不把 Off 当命中`() {
        // 空串是「不伪装」，不是「命中 Off 预设」—— 否则界面会显示
        // 「已匹配预设：不伪装」，读起来像启用了什么。
        assertNull(ClientUaPreset.findByUa(""))
    }

    @Test
    fun `findByUa 对改过版本号的自定义值返回 null`() {
        // 用户把 Antigravity 的 4.3.0 改成 4.4.0 —— 匹配不上任何预设。
        assertNull(ClientUaPreset.findByUa("Antigravity/4.4.0 (Windows NT 10.0; Win64; x64)"))
    }

    @Test
    fun `isCustom 只对非空且非预设的值为 true`() {
        assertFalse("空串不是自定义", ClientUaPreset.isCustom(""))
        assertFalse("预设不是自定义", ClientUaPreset.isCustom(ClientUaPreset.Codex.ua))
        assertTrue("改过的版本号是自定义", ClientUaPreset.isCustom("codex_cli_rs/9.9.9"))
    }

    @Test
    fun `每个预设都有 label`() {
        ClientUaPreset.entries.forEach { preset ->
            assertTrue("${preset.name} 缺 label", preset.label.isNotBlank())
        }
    }

    @Test
    fun `ModelAdvancedSettings 的 clientUa 默认是空串`() {
        // 默认必须是空串：老用户升级上来不该被自动伪装成某个客户端。
        assertEquals("", ModelAdvancedSettings().clientUa)
    }
}