package dev.praxis.core.model.settings

/**
 * 客户端 UA 伪装预设。
 *
 * ## 为什么需要这个功能
 *
 * 部分上游会按 User-Agent 识别「这是不是官方客户端」，非官方的一律拒：
 *
 * - workbuddy 上游 400 `11-128 Illegal API invocation from an unapproved channel`
 *   ——「不是官方客户端发出的」；
 * - autoclaw 的上游闸门直接按身份句判（见其 prompt 清洗），UA 是同一道闸门的
 *   另一半：它对「从哪个客户端来」有硬性要求。
 *
 * 于是把出站 `User-Agent` 改成这些客户端的真实取值，请求才过得去。
 *
 * ## UA 值从哪来（不是编的）
 *
 * 全部取自本机真实抓包 / 上游参考实现源码，**逐字**：
 *
 * | 客户端 | UA 取值 | 来源 |
 * |---|---|---|
 * | DeepSeek Harness | `deepseek-harness/0.3.1` | Agent2API `client/catalog.rs` |
 * | Codex | `codex_cli_rs/0.160.1 (Windows 10.0.26100; x86_64)` | 同上 |
 * | WorkBuddy | `WorkBuddy/5.9.3 WorkBuddy/5.9.3 CLI/2.165.0` | `workbuddy_shared/endpoints.rs` |
 * | Antigravity | `Antigravity/4.3.0 (Windows NT 10.0; Win64; x64) Chrome/132.0.6834.160 Electron/39.2.3` | `antigravity/endpoints.rs` |
 * | 豆包工作台 | `Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36` | `doubaowork/api.rs` |
 *
 * ## 为什么只给「预设」而不让用户随便填
 *
 * 这些值有**硬性版本下限**（antigravity 低于 4.3.0 会被上游按老客户端处理；
 * workbuddy 缺 `CLI/` 段只下发旧版模型清单）。用户自己填时不知道这些约束，
 * 填个 `Antigravity/1.0` 反而比不改更糟。预设给的是「经过验证能过的取值」。
 *
 * 想改版本号仍可以：选一个预设后它是草稿里的可编辑文本。
 *
 * @param ua 出站 `User-Agent` 的值。空串 = 不改（用系统默认）。
 */
enum class ClientUaPreset(
    val label: String,
    val ua: String,
) {
    /** 不改 UA —— 与没有这个功能之前完全一致。 */
    Off("不伪装", ""),

    DeepSeekHarness(
        label = "DeepSeek Harness",
        ua = "deepseek-harness/0.3.1",
    ),

    Codex(
        label = "Codex",
        ua = "codex_cli_rs/0.160.1 (Windows 10.0.26100; x86_64)",
    ),

    WorkBuddy(
        label = "WorkBuddy",
        ua = "WorkBuddy/5.9.3 WorkBuddy/5.9.3 CLI/2.165.0",
    ),

    Antigravity(
        label = "Antigravity",
        ua = "Antigravity/4.3.0 (Windows NT 10.0; Win64; x64) " +
            "Chrome/132.0.6834.160 Electron/39.2.3",
    ),

    DoubaoWork(
        label = "豆包工作台",
        ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36",
    ),
    ;

    companion object {
        /**
         * 按 UA 文本反查预设（用于界面回显「当前是哪一个」）。
         *
         * ## 为什么按**文本**反查而不是存枚举名
         *
         * 存枚举名的话，用户改过版本号（`Antigravity/4.4.0`）之后枚举名就对不上，
         * 界面会显示「自定义」—— 那是对的。但若只存枚举名，改版本号这个能力
         * 就没了。存文本 + 反查，两边都成立：没改时回显到预设，改了显示自定义。
         *
         * 反查不到（含空串）时返回 [Off] 还是 null 有讲究：
         * 空串确实是 [Off]；非空但匹配不上任何预设 = 自定义。调用方用
         * [matches] 自己判，本函数只负责「找到就返回」。
         */
        fun findByUa(ua: String): ClientUaPreset? =
            entries.firstOrNull { it != Off && it.ua == ua }

        /** 是不是「用户改过的自定义 UA」（非空且不是任何预设）。 */
        fun isCustom(ua: String): Boolean = ua.isNotBlank() && findByUa(ua) == null
    }
}