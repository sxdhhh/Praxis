package dev.praxis.core.linux

/**
 * proot 容器的**能力边界**（2026-12-27 真机实测归纳）。
 *
 * ## 为什么需要这一层
 *
 * 此前 Praxis 里没有任何「这个容器实际能做什么」的认识：用户装 nmap、
 * tcpdump 之后，工具「装上了、也跑起来了」，却在真正用的时候报
 * `Permission denied` —— 而界面没有任何地方说过「这项能力本来就不行」。
 *
 * 实测得到的边界非常清晰，且**与装了什么包无关**：proot 是纯用户态
 * 容器，`CapEff = 0000000000000000`（零内核能力），名义上的 uid 0
 * 并不能拿到 `CAP_NET_RAW`。
 *
 * | 能力 | 结果 |
 * |---|---|
 * | AF_PACKET 原始套接字 | Permission denied |
 * | SOCK_RAW ICMP | Operation not permitted |
 * | `nmap -sS` | failed to determine route（读不到 /proc/net/route） |
 * | `nmap -sT -Pn` | **可以**（TCP connect 扫描） |
 * | `ls /dev` | Permission denied；`/dev/net/tun` 用不了 |
 * | `ss` | Cannot open netlink socket |
 * | `iw` | 无；看不到无线网卡，更别说监听模式 |
 *
 * 所以三条结论：
 *
 * - **能**：TCP connect 扫描、端口探测、DNS 查询、HTTP(S) 客户端、
 *   SSH 登录/建隧道、跑脚本与 Python、装包编译、一切主动连接的活；
 * - **不能**：抓包、ARP 欺骗、SSL strip、伪造热点、监听模式、
 *   SYN 扫描、建 TUN/VPN、iptables 规则、挂载、读宿主机 /data，
 *   以及 NetHunter 那套无线攻击工具（预留了目录，但起不来）；
 * - **装了也没用**：tcpdump / tshark 能装能启动，一开抓包就报权限错误。
 *
 * ## 为什么不逐个「探测」而是给静态结论
 *
 * 「抓包需不需要 AF_PACKET」这件事在 proot 里是**结构性的**，不是环境
 * 差异：`CapEff` 恒为 0，任何 Android 设备上都是这个结果。反复探测
 * 只会浪费时间，还会因为环境抖动给出不稳定答案。
 *
 * 探测只保留**一处**：确认「确实是 proot 形态」（见 [ContainerShape]），
 * 因为将来若有真实的 root 容器（比如 Shizuku/真 root 下的 chroot），
 * 上面这份清单就不成立了。
 */
enum class CapabilityStatus {
    /** 在这个容器里可用。 */
    Available,

    /** 结构性不可用（缺内核能力），装了包也跑不起来。 */
    Blocked,

    /** 取决于装没装那个包 —— 装了就能用，没装就缺。 */
    NeedsPackage,
}

/**
 * 一项能力。
 *
 * @param id 稳定标识（持久化/埋点用，不能改）。
 * @param title 显示名。
 * @param detail 一句话说清「能做什么」或「为什么不能」。
 * @param status 当前状态。
 * @param hint 给用户的替代做法（`Blocked` 时才有意义）。
 */
data class ContainerCapability(
    val id: String,
    val title: String,
    val detail: String,
    val status: CapabilityStatus,
    val hint: String? = null,
)

/**
 * 能力的**全部清单** —— 唯一出处。
 *
 * ## 为什么不是「检测出来什么就显示什么」
 *
 * 这个容器是**结构性受限**的（proot + 零能力），所以「不能做」是
 * 一个**确定的、值得明说的**事实，不是「检测失败」。把清单写死在这里，
 * 界面就能直接把「哪些能、哪些不能」摆出来，而不是只能显示「检测中 /
 * 未检测到」这种没用的中间态。
 *
 * ## 为什么按「工作类型」分组而不是按工具名
 *
 * 用户想的是「我要扫一下这台机器」，不是「我要装 nmap」。工具名
 * 在 detail 里提一句（nmap/tcpdump）就够，分组名必须是他要做的事。
 *
 * @param containerShape 当前容器形态。只有 proot 形态才套用这份清单 ——
 *   将来的真 root 容器里，Blocked 的项应当变成 Available。
 */
object ContainerCapabilities {
    /**
     * 当前容器形态。
     *
     * ## 为什么保守默认是 [ContainerShape.Proot]
     *
     * 默认说「石头打不了 √2」是**安全**的：用户按这份清单去做事，最坏
     * 情况是「本来能做的我告诉他做不了」，他会试一下发现能做 —— 而不是
     * 相信能做、去试、被 `Permission denied` 拦下。
     *
     * 反过来（默认当成真 root）会把一条结构性的墙说成「大概能行」，
     * 用户花时间装包、报错、排查，最后发现是容器形态问题。
     */
    var containerShape: ContainerShape = ContainerShape.Proot
    /**
     * 给模型看的**能力边界说明**（拼进工具 description / system prompt）。
     *
     * ## 为什么要给模型
     *
     * 模型不知道 proot 拿不到原始套接字。真实会发生的是：用户说「看看
     * 这台机器有没有开 22 端口」，模型 `apt install nmap` 然后跑
     * `nmap -sS` —— 报 `failed to determine route`，它再换 `-Pn` 还是不行，
     * 折腾几轮才想到用 `-sT`。把这段说明放进 prompt，第一次就选对工具。
     *
     * ## 为什么是简短口令而不是那份完整清单
     *
     * 完整清单有 13 项、上千字，全部塞进 prompt 会挤占真正的上下文。
     * 这里只给**会改变模型行为**的三条：能用什么、不能用什么、
     * 不能用时该拿什么替代。
     *
     * ## 为什么真 root 模式下要给另一段
     *
     * 真 root（chroot）时上面那些「做不了」全都不成立。同一段说明原样给
     * 模型，它会拒绝去跑用户明确要的抓包 —— 这是**说错话**，比不说更糟。
     */
    val modelPromptHint: String
        get() = when (containerShape) {
            ContainerShape.Proot -> buildString {
                append("你所在的 Linux 容器是 proot 伪 root（没有任何内核能力，uid 0 只是名义上的）。")
                append("\n可用的做法：TCP connect 扫描（nmap -sT -Pn）、DNS 查询、")
                append("HTTP(S) 客户端、ssh 登录与隧道、python/perl 脚本、apt 装包编译。")
                append("\n做不了（别浪费轮次）：抓包（tcpdump/tshark 需 AF_PACKET）→ 报 Permission denied；")
                append("SYN 扫描（nmap -sS）→ 读不到路由；原始 ICMP；建 TUN/VPN；")
                append("ss/iptables（netlink 打不开）；无线监听/伪造热点；挂载与读宿主机 /data。")
                append("\n要扫端口就用 nmap -sT -Pn；要抓包只能放弃。")
            }
            ContainerShape.RealRoot -> buildString {
                append("你所在的 Linux 容器是**真 root 的 chroot**（容器内 CapEff 满位）。")
                append("\n抓包（tcpdump/tshark）、SYN 扫描（nmap -sS）、原始 ICMP、")
                append("TUN/VPN、netlink（ss/iptables）、挂载 都可用 —— 直接跑，不必绕。")
                append("\n挂载与 /proc 由脚本自动 mount --bind，退出时自动卸载，无需你手动处理。")
            }
        }
}

/** 容器形态。决定上面那份能力清单适不适用。 */
enum class ContainerShape {
    /** proot 伪 root：零内核能力。 */
    Proot,

    /** 真 root（宿主机/Shizuku 下的 chroot）：有内核能力。 */
    RealRoot,
}

/**
 * 能力清单的**分组视图**（给界面直接渲染）。
 *
 * ## 为什么分组也写在这里而不是界面里
 *
 * 界面只负责画，不负责决定「哪几项归哪一组」—— 那会让「加一项能力」
 * 变成改界面。分组是数据的一部分。
 */
data class CapabilityGroup(
    val title: String,
    val items: List<ContainerCapability>,
)

/** 按工作类型分好的能力清单。 */
fun containerCapabilityGroups(
    shape: ContainerShape = ContainerCapabilities.containerShape,
): List<CapabilityGroup> = listOf(
    CapabilityGroup(
        title = "能用",
        items = listOf(
            ContainerCapability(
                id = "tcp_connect",
                title = "TCP 连接类探测",
                detail = "端口扫描（nmap -sT）、服务识别、HTTP 请求 —— 主动连接都行。",
                status = CapabilityStatus.Available,
            ),
            ContainerCapability(
                id = "dns",
                title = "DNS 查询",
                detail = "dig / host / nslookup 正常；容器里配了 223.5.5.5 与 119.29.29.29。",
                status = CapabilityStatus.Available,
            ),
            ContainerCapability(
                id = "ssh",
                title = "SSH 登录与隧道",
                detail = "标准 ssh 客户端，可登录远端并做端口转发。",
                status = CapabilityStatus.Available,
            ),
            ContainerCapability(
                id = "scripting",
                title = "脚本与编译",
                detail = "python3 / perl / gcc / make；apt 装包正常。",
                status = CapabilityStatus.Available,
            ),
        ),
    ),
    CapabilityGroup(
        title = "装了才能用",
        items = listOf(
            ContainerCapability(
                id = "nmap_connect",
                title = "nmap TCP 扫描（-sT）",
                detail = "需要先装 nmap；只支持 connect 扫描，不支持 SYN（-sS）。",
                status = CapabilityStatus.NeedsPackage,
            ),
            ContainerCapability(
                id = "http_client",
                title = "curl / wget / openssl",
                detail = "HTTP(S) 客户端与 TLS 调试。",
                status = CapabilityStatus.NeedsPackage,
            ),
            ContainerCapability(
                id = "wordlist",
                title = "字典（/opt/dic）",
                detail = "wordlist / pinlist / 89.txt；NetHunter minimal 自带。",
                status = CapabilityStatus.NeedsPackage,
            ),
        ),
    ),
    CapabilityGroup(
        title = "做不了（容器形态限制）",
        items = listOf(
            ContainerCapability(
                id = "raw_packet",
                title = "抓包（tcpdump / tshark）",
                detail = "需要 AF_PACKET 原始套接字，proot 里拿不到（Permission denied）。",
                status = CapabilityStatus.Blocked,
                hint = "装了也跑不起来 —— 别在它上面花时间。",
            ),
            ContainerCapability(
                id = "syn_scan",
                title = "SYN 扫描（nmap -sS）",
                detail = "需要 raw socket；且读不到 /proc/net/route（failed to determine route）。",
                status = CapabilityStatus.Blocked,
                hint = "用 nmap -sT -Pn（TCP connect）替代。",
            ),
            ContainerCapability(
                id = "raw_icmp",
                title = "原始 ICMP（SOCK_RAW）",
                detail = "Operation not permitted；ping 靠的是内核允许的 ICMP 数据报。",
                status = CapabilityStatus.Blocked,
            ),
            ContainerCapability(
                id = "tun",
                title = "TUN / VPN",
                detail = "/dev/net/tun 只是个符号链接，打不开；建不了虚拟网卡。",
                status = CapabilityStatus.Blocked,
            ),
            ContainerCapability(
                id = "netlink",
                title = "netlink（ss / iptables）",
                detail = "Cannot open netlink socket；iptables 规则也写不了。",
                status = CapabilityStatus.Blocked,
            ),
            ContainerCapability(
                id = "wireless",
                title = "无线相关（监听 / 伪造热点 / ARP）",
                detail = "无 iw、看不到无线网卡；NetHunter 的无线工具链起不来。",
                status = CapabilityStatus.Blocked,
                hint = "这些需要真 root 的物理设备环境。",
            ),
            ContainerCapability(
                id = "mount",
                title = "挂载 / 读宿主机 /data",
                detail = "挂载点不可用；/sdcard 未挂进容器（是空目录）。",
                status = CapabilityStatus.Blocked,
            ),
        ),
    ),
).let { groups ->
        // 真 root（内核级 chroot）下上面那些 Blocked 全都不成立 ——
        // CapEff 满位，AF_PACKET / SYN / TUN / netlink / mount 全都能做。
        // 与其再写一份清单（两份会各自漂移），不如按形态**改写状态**，
        // 清单文字仍然只有一处出处。
        if (shape == ContainerShape.RealRoot) {
            groups.map { g ->
                g.copy(
                    // 组名也要改：标题写着「做不了（容器形态限制）」而组内
                    // 全是「可用」，比不改更让人困惑。
                    title = if (g.title.startsWith("做不了")) "真 root 下也能做" else g.title,
                    items = g.items.map(::unblockForRealRoot),
                )
            }
        } else {
            groups
        }
    }

/**
 * 真 root 下把一条能力从「做不了」翻成「可用」。
 *
 * ## 为什么只翻 Blocked，不动 NeedsPackage
 *
 * `NeedsPackage` 的语义是「**装了**就能用」—— 真 root 里依然要先装
 * tcpdump、nmap，这条前提没有消失。只有 `Blocked`（结构性不可用）
 * 会因拿到内核能力而解除。
 *
 * ## 为什么 detail 也要换掉
 *
 * proot 里的 detail 写的是「Permission denied」「读不到路由」这类**现象**。
 * 真 root 下这些现象不存在，原样留着就是在说假话 —— 用户看到「做不了」
 * 的说明却能用，会怀疑整块清单都不准。
 */
internal fun unblockForRealRoot(item: ContainerCapability): ContainerCapability =
    if (item.status != CapabilityStatus.Blocked) {
        item
    } else {
        item.copy(
            status = CapabilityStatus.Available,
            detail = "真 root 下可用（容器内 CapEff 满位）：" +
                item.detail.substringBefore("；").removeSuffix("。"),
            hint = null,
        )
    }
