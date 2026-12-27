package dev.praxis.core.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 容器能力边界的回归护栏。
 *
 * ## 为什么这些断言值得写
 *
 * 这份清单是**把真机实测结论固化成数据**。它有两个真实的失效方式：
 *
 * 1. **分组被改乱** —— `containerCapabilityGroups()` 是给界面直接渲染的
 *    数据，谁在编辑时把某项挪了组，界面就显示错（比如把「抓包」放进
 *    「能用」组），用户会照着去装 tcpdump 然后被拒。
 * 2. **「能用」与「不能用」的边界漂移** —— 抓包、SYN 扫描、TUN、
 *    netlink、无线这五项是结构性不可用，一旦有人把它们标成 Available，
 *    界面就会给出错误承诺。
 */
class ContainerCapabilitiesTest {

    @Test
    fun `blocked group contains the structural limits`() {
        // 这五项是实测确认结构性不可用的。漏掉任何一项，用户就会去
        // 尝试并撞墙。
        val blocked = containerCapabilityGroups()
            .first { it.title.startsWith("做不了") }
            .items
            .map { it.id }
            .toSet()

        assertTrue("抓包必须标为做不了", "raw_packet" in blocked)
        assertTrue("SYN 扫描必须标为做不了", "syn_scan" in blocked)
        assertTrue("原始 ICMP 必须标为做不了", "raw_icmp" in blocked)
        assertTrue("TUN 必须标为做不了", "tun" in blocked)
        assertTrue("netlink 必须标为做不了", "netlink" in blocked)
        assertTrue("无线必须标为做不了", "wireless" in blocked)
        assertTrue("挂载必须标为做不了", "mount" in blocked)
    }

    @Test
    fun `blocked group items are actually Blocked status`() {
        // 分组名是「做不了」，组内状态就必须是 Blocked —— 不能出现
        // 「做不了」组里混进一个 Available 的项（那会自相矛盾）。
        val groups = containerCapabilityGroups()
        val blockedGroup = groups.first { it.title.startsWith("做不了") }
        blockedGroup.items.forEach { item ->
            assertEquals(
                "「做不了」组里的 ${item.id} 状态必须是 Blocked",
                CapabilityStatus.Blocked,
                item.status,
            )
        }
    }

    @Test
    fun `non-blocked groups never contain Blocked items`() {
        // 反过来：其它组不许混进 Blocked（那等于说「这里能做」又说做不了）。
        containerCapabilityGroups()
            .filterNot { it.title.startsWith("做不了") }
            .forEach { group ->
                group.items.forEach { item ->
                    assertFalse(
                        "${group.title} 组里的 ${item.id} 不该是 Blocked",
                        item.status == CapabilityStatus.Blocked,
                    )
                }
            }
    }

    @Test
    fun `available group contains connect scan and dns`() {
        // 「能用」组是用户该优先尝试的方向。TCP connect 扫描（nmap -sT）
        // 与 DNS 是其中最常用的两条，必须在。
        val available = containerCapabilityGroups()
            .first { it.title == "能用" }
            .items
            .map { it.id }
            .toSet()

        assertTrue("TCP connect 扫描必须可用", "tcp_connect" in available)
        assertTrue("DNS 必须可用", "dns" in available)
        assertTrue("SSH 必须可用", "ssh" in available)
        assertTrue("脚本与编译必须可用", "scripting" in available)
    }

    @Test
    fun `blocked items carry a hint when there is an alternative`() {
        // SYN 扫描被拒时有替代做法（用 -sT），抓包也是。没有替代的项
        // （如原始 ICMP）可不给 hint —— 但给了就必须非空。
        val all = containerCapabilityGroups().flatMap { it.items }
        val synScan = all.first { it.id == "syn_scan" }
        val hint = synScan.hint
        assertTrue("SYN 扫描必须给出替代做法", hint != null && hint.isNotBlank())
        assertTrue("替代做法里应提到 -sT", hint?.contains("-sT") == true)
    }

    @Test
    fun `capability ids are unique`() {
        // id 是持久化/埋点用的稳定标识，重复会让「哪一项」无法区分。
        val ids = containerCapabilityGroups().flatMap { it.items }.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `group count is three`() {
        // 三组结构：能用 / 装了才能用 / 做不了。少了「做不了」等于
        // 把能力边界藏起来；多了会让界面过散。
        assertEquals(3, containerCapabilityGroups().size)
    }

    @Test
    fun `default container shape is conservative proot`() {
        // 默认形态必须是 Proot（保守）—— 反过来会把结构性限制说成
        // 「大概能行」，用户花时间装包、报错、排查。
        assertEquals(ContainerShape.Proot, ContainerCapabilities.containerShape)
    }

    @Test
    fun `model prompt hint mentions the three key facts`() {
        // 给模型的提示必须包含三件事：这是 proot、-sT 可以用、-sS 不行。
        // 缺任何一条，模型还是会去跑 -sS。
        val hint = ContainerCapabilities.modelPromptHint
        assertTrue("要说明是 proot", hint.contains("proot"))
        assertTrue("要给出可用做法 -sT", hint.contains("-sT"))
        assertTrue("要说明 -sS 不行", hint.contains("-sS"))
    }
}