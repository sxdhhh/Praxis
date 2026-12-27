package dev.praxis.data.linux

import android.util.Log
import dev.praxis.core.linux.ChrootCommand
import dev.praxis.core.linux.ContainerCapabilities
import dev.praxis.core.linux.ContainerShape
import dev.praxis.core.linux.LinuxEnvironment
import dev.praxis.core.linux.RealRootState
import dev.praxis.data.shell.AndroidHostShellPort
import dev.praxis.data.shell.HostShellChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * **真 root chroot** 模式的执行与探测（`:app` 侧，唯一碰 `su` 的地方）。
 *
 * ## 为什么单独一个类，而不是塞进 `ProotEnvPort`
 *
 * `ProotEnvPort` 从头到尾是「proot 不需要权限」这套假设在写：`-0` 伪 root、
 * `-b` 虚拟挂载、`CapEff = 0`。真 root 模式的每一步都不一样 —— 要 `su -c`、
 * 要真 `mount --bind`、退出前要 `umount`。塞进同一个类会让「这是哪条路」
 * 在方法里发散，而这两条路**同时存在**（用户可在设置里切换）。
 *
 * 所以它是 [ProotEnvPort] 之外的一个执行器，共用同一个 [LinuxEnvironment]。
 *
 * ## 为什么探测分三步
 *
 * 2026-12-27 真机实测（aarch64 / KernelSU）确认这三步是**各有独立失败原因**的：
 *
 * | 步 | 失败时用户该做什么 |
 * |---|---|
 * | ① `su -c id` 有没有 root | 装 KernelSU / Magisk |
 * | ② rootfs 里有 `/bin/sh` | 先去装环境 |
 * | ③ `chroot <root> /bin/sh -c echo <标记>` | SELinux 域不允许 → 只能留在 proot |
 *
 * 合成一步（只看「chroot 是否成功」）会把三种完全不同的处置混成一句
 * 「不可用」，用户不知道该去装 root 还是装环境。所以分三步、分别判。
 *
 * ## 为什么用 `AndroidHostShellPort` 而不是自己起 `su`
 *
 * 那里面已经处理了「两条流必须分开读，否则 stderr 写满 64KB 缓冲区会让
 * 子进程阻塞在 write 上」以及「超时必须 destroyForcibly 而不是 destroy」
 * 这两个实测过的问题。重写一遍就是对同一套坑再踩一次。
 */
class RealRootChroot(
    private val hostShell: AndroidHostShellPort,
) {
    private val tag = "RealRootChroot"

    /** 探测超时：chroot 本身是秒级的，给 8 秒足够。 */
    private val probeTimeoutSeconds: Long = 8L

    /**
     * 探测当前设备能不能开真 root 模式。
     *
     * ## 为什么每次都要重探（不做成静态缓存）
     *
     * root 权限是**用户可以在系统里随时收回**的（KernelSU 里撤销授权）。
     * 缓存住「上次可以」会让界面显示可用、一执行就 Permission denied —
     * 那比直接显示不可用更糟，因为用户会去怀疑容器而不是权限。
     *
     * 探测本身很便宜（一次 su + 一次 chroot 回声），不做缓存。
     */
    suspend fun detect(env: LinuxEnvironment): RealRootState = withContext(Dispatchers.IO) {
        // ① 有没有真 root。
        val rootProbe = hostShell.execute(
            command = "id",
            timeoutSeconds = probeTimeoutSeconds,
            preferChannel = HostShellChannel.ROOT,
        )
        val hasRoot = rootProbe.exitCode == 0 && rootProbe.stdout.contains("uid=0")
        if (!hasRoot) {
            Log.i(tag, "detect: 无 root（exit=${rootProbe.exitCode}）")
            return@withContext ChrootCommand.parseState(
                hasRoot = false,
                hasShell = false,
                chrootWorked = false,
            )
        }

        // ② rootfs 里有没有可执行的 shell。
        val hasShell = ChrootCommand.hasShell(env)
        if (!hasShell) {
            Log.i(tag, "detect: 有 root 但 rootfs 缺 shell（${env.rootfsDir.absolutePath}）")
            return@withContext ChrootCommand.parseState(
                hasRoot = true,
                hasShell = false,
                chrootWorked = false,
            )
        }

        // ③ chroot 到底能不能跑 —— 用回声标记判，不看退出码。
        //
        // 为什么不看退出码：`su -c` 的退出码在部分 superuser 实现里会把
        // 「su 自己成功启动」当 0（即使内层命令失败）。回声标记是内容证据，
        // 不依赖任何退出码语义 —— 看到那一行才算真进去了。
        val probe = hostShell.execute(
            command = ChrootCommand.probeScript(env, shell = acceptedShell(env)),
            timeoutSeconds = probeTimeoutSeconds,
            preferChannel = HostShellChannel.ROOT,
        )
        val chrootWorked = probe.stdout.contains(ChrootCommand.PROBE_MARKER)
        if (!chrootWorked) {
            Log.w(
                tag,
                "detect: chroot 未能跑起来；exit=${probe.exitCode} " +
                    "stdout=${probe.stdout.take(200)} stderr=${probe.stderr.take(200)}",
            )
        }
        ChrootCommand.parseState(hasRoot = true, hasShell = true, chrootWorked = chrootWorked)
    }

    /**
     * 取一个**探测时真的能跑**的 shell 名。
     *
     * 为什么不直接用 [ChrootCommand.loginShell]：那个在找不到候选时兜底
     * 返回 `/bin/sh`（对「报错要指向找不到 bash」有用），但探测时拿到一个
     * 不存在的路径会得到「chroot: failed to run command: No such file」——
     * 那与「SELinux 拒绝」的报错完全不同，却被判成同一种失败。
     * [ChrootCommand.hasShell] 已确认有 shell，这里只挑第一个存在的。
     */
    private fun acceptedShell(env: LinuxEnvironment): String =
        listOf("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh").firstOrNull { rel ->
            File(env.rootfsDir, rel.removePrefix("/")).isFile
        } ?: "/bin/sh"

    /**
     * 在真 root 的 chroot 里执行一条命令，返回与 proot 一致的输出形状。
     *
     * ## 为什么挂载要每次挂、每次卸
     *
     * proot 的 `-b` 是 proot 自己解释的虚拟挂载，进程退出自动消失。
     * chroot 的挂载是**内核级**的 —— 挂上去就一直在，直到 `umount`。
     * 如果「启动一次容器时挂好、之后都不管」，容器进程崩溃 / 用户强退
     * 就会留下残挂；下一次启动再挂同一位置会得到「already mounted」。
     *
     * 所以这里走「每次挂 → 执行 → trap 卸」这条代价稍高但不会留下脏状态
     * 的路。代价是每次多 3 次 mount + 3 次 umount（毫秒级），换来的是
     * 可以放心地假设「任何时刻退出都不会有残留」。
     */
    suspend fun exec(
        env: LinuxEnvironment,
        command: String,
        timeoutSeconds: Long,
    ): ChrootExecResult = withContext(Dispatchers.IO) {
        val plan = ChrootCommand.execPlan(env, command, shell = acceptedShell(env))
        val script = plan.script()
        val result = hostShell.execute(
            command = script,
            timeoutSeconds = timeoutSeconds,
            preferChannel = HostShellChannel.ROOT,
        )
        ChrootExecResult(
            exitCode = result.exitCode,
            output = (result.stdout + result.stderr).trimEnd(),
            timedOut = result.timedOut,
        )
    }

    /** 真 root 模式下的交互会话启动脚本（登录 shell）。 */
    fun interactiveScript(env: LinuxEnvironment): String =
        ChrootCommand.interactivePlan(env).script()

    /**
     * 把耗时信息带回去的一次执行结果。
     *
     * 字段与 `LinuxExecResult` 一致但没有直接复用它：那个类型属于
     * `core:linux`，而本类是 `:app` 侧实现。让 core 的数据类型出现在
     * 实现类里没坏处，但这里多加一个部分不该回来改 core 的公共契约。
     */
    data class ChrootExecResult(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean = false,
    )

    /** 探测后顺手把进程内形态标记写好，让 `ContainerCapabilities` 与界面一致。 */
    fun applyShape(state: RealRootState) {
        ContainerCapabilities.containerShape = if (state == RealRootState.Available) {
            ContainerShape.RealRoot
        } else {
            ContainerShape.Proot
        }
    }
}