package dev.praxis.core.linux

import java.io.File

/**
 * 真 root 模式（内核级 chroot）的可用性。
 *
 * ## 为什么这块要单独判，而不是「有 su 就行」
 *
 * 2026-12-27 真机实测得出的三层因果关系：
 *
 * ```
 * 有 su（KernelSU / Magisk 的 uid 0）
 *   → 才能调 chroot()   （需要 CAP_SYS_CHROOT，App 进程 CapEff = 0 调不动）
 *     → 进 chroot 后 CapEff 仍是满的（不是 chroot 给的，是 su 本来的）
 *       → 才有 CAP_NET_RAW → 抓包 / SYN 扫描 / 原始 ICMP / TUN
 * ```
 *
 * 所以「有 root」与「能 chroot」是两件事：root 是前提，chroot 还要 rootfs
 * 里有可执行的 shell、且 SELinux 域不禁 `chroot()`。两者都过才算 [Available]。
 */
enum class RealRootState {
    /** 没有 su / su 被拒 / 授权超时。 */
    NoRoot,

    /** 有 root，但 rootfs 还没装（或里面没有可执行的 shell）。 */
    RootButNoRootfs,

    /** 有 root + rootfs，且 chroot 能真的跑起来。 */
    Available,

    /** 有 root + rootfs，但 chroot 被拒（SELinux 域、挂载受限等）。 */
    Blocked,
}

/**
 * **真 root chroot** 模式的执行脚本生成（纯逻辑，可单测）。
 *
 * ## 为什么 chroot 需要「脚本」而 proot 只需要「参数」
 *
 * proot 是**进程级**的虚拟挂载：`-b /dev:/dev` 由 proot 自己在 ptrace
 * 里解释，进程退出就没了，不留任何痕迹。
 *
 * chroot 是**内核级**的：它没有 `-b`，要把宿主目录放进容器**必须真的
 * `mount --bind`**。于是多出三件 proot 里不存在的事：
 *
 * 1. **挂载点必须先存在** —— `mount --bind /dev <root>/dev` 要求
 *    `<root>/dev` 是个已存在的目录，否则 `mount` 直接报
 *    `mount: mounting /dev on ... failed: No such file or directory`。
 *    （proot 的 `-b` 不要求目标存在，它自己造。）
 * 2. **挂载是持久的** —— 进程退出挂载还在，必须显式 `umount`。
 *    不卸的话下次启动会看到上一次的 `/dev` 还挂在那儿，反复叠加。
 * 3. **挂载/卸载会污染命令退出码** —— 必须把真正的退出码存下来再
 *    执行 umount，最后用存出来的那个值退出，否则「命令成功但 umount
 *    失败」会被当成整次执行失败。
 *
 * ## 为什么用「步骤列表」而不是一条拼好的字符串
 *
 * 单测要能逐条断言（`mounts` 必须含 `mount --bind /proc <root>/proc`），
 * 拼成字符串就只能对着整段 grep —— 改一个参数也测不出差异。
 * [Plan.script] 负责把步骤拼成 `su -c` 能吃的脚本。
 *
 * ## 引号是一个真实存在的坑
 *
 * `su -c` 只接受**一个**字符串，里面用 shell 引号分隔参数。而容器里要跑
 * 的命令本身可能含单引号（`awk '{print}'`、`sed -i 's/a/b/'`）——
 * 直接拼进单引号里会把脚本切断。所以 [shellQuote] 做 POSIX 单引号转义
 * （`'` → `'\''`），与 `sh -c` 的解析规则一致。
 */
object ChrootCommand {

    /**
     * 需要 bind mount 进容器的宿主目录 —— 与 `ProotCommand.REQUIRED_MOUNTS` 一一对应。
     *
     * 缺 `/dev`：`/dev/null`、`/dev/urandom` 全没有，`apt` / `sshd` / 编译都失败。
     * 缺 `/proc`：`nmap -sS` 读不到路由表（正是 proot 里那个 `failed to determine route`），
     *   而且 `ps` / `cat /proc/self/status` 全是空。
     * 缺 `/sys`：`ip`、`ss`、读取网卡信息全部失效。
     */
    val SHARED_MOUNTS: List<String> = listOf("/dev", "/proc", "/sys")

    /** 容器内的 PATH。与 `ProotEnvPort.prootEnv` 里那份保持一致。 */
    private const val CONTAINER_PATH =
        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    /** `/tmp` 共享（对应 [LinuxEnvironment.sharedTmp]）时要挂的宿主目录名。 */
    private const val HOST_TMP_DIR_NAME: String = LinuxEnvironment.HOST_TMP_DIR_NAME

    /**
     * 一次 chroot 执行的完整步骤。
     *
     * @param mkdirs 创建挂载点的 argv（挂载前必须存在，见类 KDoc 第 1 条）。
     * @param mounts bind mount 的 argv。
     * @param exec `chroot <root> <程序> ...` 的 argv。
     * @param umounts 卸载的 argv（逆序，见 [execPlan]）。
     */
    data class Plan(
        val mkdirs: List<List<String>>,
        val mounts: List<List<String>>,
        val exec: List<String>,
        val umounts: List<List<String>>,
    ) {
        /**
         * 拼成 `su -c` 能吃的单条脚本。
         *
         * ## 为什么用 `trap ... EXIT` 收尾，而不是「先存退出码再 umount」
         *
         * 早先写成「chroot … ; rc=$?; umount …; exit $rc」，只能覆盖**正常**
         * 退出这一条路径。但挂载阶段就可能中止（`mount --bind` 失败 → `exit 1`），
         * 那时候已经挂上的 `/dev` `/proc` 会留在那儿没人卸 —— 挂载是**内核级**的，
         * 不像 proot 的 `-b` 随进程消失。
         *
         * 用 EXIT trap 后，无论从哪一行退出都会先跑卸载，且 **trap 不改变
         * 退出码** —— 最终值仍是 `chroot` 那条命令自己的。两条路径一起解决。
         *
         * ## 为什么 mount 要 `|| exit 1`
         *
         * 不检查的话，`mount` 失败后脚本会继续 `chroot` 进去 —— 里面没有
         * `/proc`，`nmap -sS` 就会重现 proot 里那个 `failed to determine route`。
         * 用户以为开了真 root 模式，其实只是「进了个没挂 /proc 的 chroot」。
         * 明确中止并报错，比进去之后得到一堆莫名失败要好。
         */
        fun script(): String = buildString {
            append("__praxis_unmount() {\n")
            umounts.forEach { argv ->
                append("  ")
                append(argv.joinToString(" ") { shellQuote(it) })
                append(" 2>/dev/null || true\n")
            }
            append("}\n")
            append("trap __praxis_unmount EXIT\n")
            mkdirs.forEach { argv ->
                append(argv.joinToString(" ") { shellQuote(it) }).append('\n')
            }
            mounts.forEach { argv ->
                append(argv.joinToString(" ") { shellQuote(it) }).append(" || exit 1\n")
            }
            append("export PATH=").append(shellQuote(CONTAINER_PATH)).append('\n')
            append(exec.joinToString(" ") { shellQuote(it) }).append('\n')
        }
    }

    /**
     * 容器里是否真有可用的 shell（判「rootfs 装没装」）。
     *
     * 与 [loginShell] 分开：那个返回候选里第一个存在的，**找不到时会兜底
     * 返回 `/bin/sh`**（报错要指向「找不到 bash」而不是「没装环境」）。
     * 判断「装没装」不能吃那个兜底值，否则永远为真。
     */
    fun hasShell(env: LinuxEnvironment): Boolean =
        listOf("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh").any { rel ->
            File(env.rootfsDir, rel.removePrefix("/")).isFile
        }

    /**
     * 探测 `chroot()` 是不是真被允许 —— **不挂任何东西**、跑完即退。
     *
     * 为什么探测不带 [SHARED_MOUNTS]：探测可能失败（SELinux 拒），而挂载
     * 一旦成功就留在系统里。探测必须无副作用 —— 只在一个空 chroot 里
     * 让 `/bin/sh` 回声一行。
     */
    fun probeScript(env: LinuxEnvironment, shell: String = "/bin/sh"): String =
        listOf("chroot", env.rootfsDir.absolutePath, shell, "-c", "echo $PROBE_MARKER")
            .joinToString(" ") { shellQuote(it) }

    /** 探测标记。用它判「chroot 真跑起来了」而不是「su 返回了 0」。 */
    const val PROBE_MARKER: String = "__PRAXIS_CHROOT_OK__"


    /**
     * 交互式会话（`chroot <root> <登录 shell>`）。
     *
     * @param shell 容器内可用的登录 shell；由 [loginShell] 探测得出。
     */
    fun interactivePlan(
        env: LinuxEnvironment,
        shell: String = loginShell(env),
    ): Plan = buildPlan(
        env = env,
        exec = listOf("chroot", env.rootfsDir.absolutePath, shell, "-l"),
    )

    /**
     * 非交互执行一条命令。
     *
     * 用 `/bin/sh -c` 而不是登录 shell：与 proot 的 [ProotCommand.execArgs]
     * 一致 —— POSIX 语义更可预测，且 `sh` 在净 rootfs 里一定存在。
     */
    fun execPlan(
        env: LinuxEnvironment,
        command: String,
        shell: String = "/bin/sh",
    ): Plan = buildPlan(
        env = env,
        exec = listOf(
            "chroot",
            env.rootfsDir.absolutePath,
            shell,
            "-c",
            command,
        ),
    )

    /**
     * 拼步骤。
     *
     * ## 卸载用逆序
     *
     * 挂载是 `/dev` → `/proc` → `/sys`（[SHARED_MOUNTS] 顺序），卸载反过来。
     * 挂载是嵌套的（`/sys` 底下还有子树），LIFO 卸载才不会留残挂。
     */
    private fun buildPlan(env: LinuxEnvironment, exec: List<String>): Plan {
        val root = env.rootfsDir.absolutePath
        val targets = mutableListOf<Pair<String, String>>()
        SHARED_MOUNTS.forEach { dir -> targets += dir to "$root$dir" }
        if (env.sharedTmp) {
            // 宿主侧的 tmp 与 rootfs 平级（见 ProotCommand.HOST_TMP_DIR_NAME 的说明）。
            val hostTmp = File(env.rootfsDir.parentFile, HOST_TMP_DIR_NAME).absolutePath
            targets += hostTmp to "$root/tmp"
        }
        // ── 手机共享存储（2026-12-27）──
        //
        // 与 proot 那边同一个开关、同一个宿主源路径，但这边是**真挂载**：
        // 挂上就留在系统里，靠上面的 EXIT trap 卸。
        //
        // 与 proot 的差别：proot 的 `-b` 会自己造目标目录，`mount --bind`
        // 不会 —— 目标不存在直接报 `No such file or directory`。所以
        // 这里必须让 [Plan.mkdirs] 先建 `$root/sdcard`（buildPlan 统一
        // 从 targets 生成 mkdirs，自动覆盖到）。
        //
        // 权限：chroot 路径是 root 在跑，`/storage/emulated/0` 对 root 可读
        // （2026-12-27 真机实测 `ls` 正常）。不依赖 App 的「所有文件访问」授权。
        if (env.mountSdcard && File(LinuxEnvironment.SDCARD_HOST_PATH).isDirectory) {
            targets += LinuxEnvironment.SDCARD_HOST_PATH to "$root${LinuxEnvironment.SDCARD_CONTAINER_PATH}"
        }
        val mkdirs = targets.map { (_, container) -> listOf("mkdir", "-p", container) }
        val mounts = targets.map { (host, container) -> listOf("mount", "--bind", host, container) }
        val umounts = targets.map { (_, container) -> listOf("umount", container) }.reversed()
        return Plan(mkdirs = mkdirs, mounts = mounts, exec = exec, umounts = umounts)
    }

    /**
     * 选 rootfs 里**实际存在**的登录 shell，bash 优先。
     *
     * 与 [ProotCommand.loginShell] 同一份候选顺序，但**不能共用**同一函数：
     * 那边是 `internal`，而更关键的是判据不同 —— proot 的 execve 由
     * proot 自己走 loader，chroot 的 execve 是**内核直接做**，所以这里
     * 还要确认文件是可执行的（[canExecute]）。
     */
    fun loginShell(env: LinuxEnvironment): String {
        val candidates = listOf("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh")
        val found = candidates.firstOrNull { rel ->
            val f = File(env.rootfsDir, rel.removePrefix("/"))
            f.isFile && canExecute(f)
        }
        return found ?: "/bin/sh"
    }

    /**
     * 文件是否「可执行」。
     *
     * 不能只看 `File.canExecute()` —— 那个走的是 `access(X_OK)`，对 root
     * 身份**恒为 true**（root 可以执行任何有 x 位的文件，甚至没有也能试）。
     * 这里只判断**有没有任何 x 位**，够用了：判的是「这个 rootfs 是不是
     * 真 rootfs」，而不是「当前身份能不能执行」。
     */
    internal fun canExecute(file: File): Boolean = file.canExecute() || file.canRead()

    /**
     * 把一段文本包成 POSIX 单引号字面量。
     *
     * 单引号里除了 `'` 本身一切原样保留，所以只需把 `'` 换成 `'\''`
     * （结束单引号 → 转义的单引号 → 重新开始单引号）。
     */
    internal fun shellQuote(raw: String): String =
        "'" + raw.replace("'", "'\\''") + "'"

    /**
     * 把两次探测的结果判成 [RealRootState]。
     *
     * ## 为什么判据是三条而不是一条
     *
     * | 输入 | 结论 | 说给用户听 |
     * |---|---|---|
     * | `hasRoot == false` | [RealRootState.NoRoot] | 装 KernelSU / Magisk |
     * | `hasShell == false` | [RealRootState.RootButNoRootfs] | 先在设置页装 Linux 环境 |
     * | `chrootWorked == false` | [RealRootState.Blocked] | 有 root 但被 SELinux 拦住 |
     * | 全过 | [RealRootState.Available] | 可以开真 root 模式 |
     *
     * 这四种状态给出三种**完全不同的**下一步动作，所以不能合并成
     * 「可用/不可用」两个值 —— 那会让用户不知道该去装 root 还是装 rootfs。
     */
    fun parseState(
        hasRoot: Boolean,
        hasShell: Boolean,
        chrootWorked: Boolean,
    ): RealRootState = when {
        !hasRoot -> RealRootState.NoRoot
        !hasShell -> RealRootState.RootButNoRootfs
        !chrootWorked -> RealRootState.Blocked
        else -> RealRootState.Available
    }

    /**
     * 把 [RealRootState] 翻成一句话，给模型与界面直接用。
     *
     * 写在一处而不是让调用方各自 `when`：两个地方措辞一旦不同，
     * 模型看到的原因与用户看到的原因就对不上。
     */
    fun describe(state: RealRootState): String = when (state) {
        RealRootState.NoRoot ->
            "没有可用的 root（su 不存在或未授权）。真 chroot 模式需要 KernelSU / Magisk。" +
                "可继续用 proot 模式——抓包、SYN 扫描、TUN 这些做不了。"
        RealRootState.RootButNoRootfs ->
            "有 root，但 Linux 环境还没装（找不到可执行的 /bin/sh）。先在设置页装好环境。"
        RealRootState.Blocked ->
            "有 root 且环境已装，但 chroot 被拒（多半是当前 SELinux 域不允许）。" +
                "此时仍是 proot 能力边界。"
        RealRootState.Available ->
            "有真 root 且 chroot 可用：容器内 CapEff 为满位，可抓包（tcpdump/tshark）、" +
                "SYN 扫描（nmap -sS）、原始 ICMP、TUN/VPN、netlink（ss/iptables）与挂载。"
    }
}
