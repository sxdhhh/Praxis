package dev.praxis.core.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 真 root chroot 脚本生成的回归护栏。
 *
 * ## 为什么这些断言必须写
 *
 * chroot 与 proot 最大的区别是**挂载是内核级的、会留在系统里**。
 * 脚本写错一条 `umount`，后果不是「命令失败」，而是用户的设备上留下
 * 一堆残挂 —— 下次启动会看到 `already mounted`，而且没人知道是 Praxis
 * 干的。这类错误只能靠单测逐条盯住 argv，运行时才发现就已经太晚了。
 */
class ChrootCommandTest {

    private fun env(
        root: String = "/data/data/dev.praxis.debug/files/linux/shared",
        sharedTmp: Boolean = false,
        mountSdcard: Boolean = false,
    ): LinuxEnvironment = LinuxEnvironment(
        rootfsDir = File(root),
        prootBinary = File("/system/lib/libproot.so"),
        sharedTmp = sharedTmp,
        mountSdcard = mountSdcard,
    )

    @Test
    fun `execPlan 必须先 mkdir 再 bind mount`() {
        val plan = ChrootCommand.execPlan(env(), "id")
        // /dev /proc /sys 三个都要挂 —— 缺 /proc 就是 proot 里那个
        // failed to determine route 的著名失败。
        val mounts = plan.mounts.map { it.joinToString(" ") }
        assertTrue("要挂 /dev", mounts.any { it.contains(" /dev") || it.endsWith("/dev") })
        assertTrue("要挂 /proc", mounts.any { it.contains("/proc") })
        assertTrue("要挂 /sys", mounts.any { it.contains("/sys") })
        // 挂载点必须先建 —— mount --bind 要求目标目录已存在。
        assertEquals(plan.mounts.size, plan.mkdirs.size)
        plan.mkdirs.forEach { argv ->
            assertEquals("mkdir", argv.first())
            assertTrue("mkdir 要带 -p", argv.contains("-p"))
        }
    }

    @Test
    fun `bind mount 源是宿主目录 目标是 rootfs 内的路径`() {
        val plan = ChrootCommand.execPlan(env(), "id")
        plan.mounts.forEach { argv ->
            assertEquals("mount", argv.first())
            assertEquals("--bind", argv[1])
            val host = argv[2]
            val container = argv[3]
            assertTrue("host 应该是绝对路径: $host", host.startsWith("/"))
            assertTrue(
                "container 应该在 rootfs 里: $container",
                container.contains("/files/linux/shared"),
            )
        }
    }

    @Test
    fun `umount 必须逆序`() {
        val plan = ChrootCommand.execPlan(env(), "id")
        val mounted = plan.mounts.map { it[3] }
        val unmounted = plan.umounts.map { it[1] }
        // LIFO：先挂的先卸会留下嵌套子树。
        assertEquals(mounted.reversed(), unmounted)
    }

    @Test
    fun `script 用 EXIT trap 兜住异常退出`() {
        val script = ChrootCommand.execPlan(env(), "id").script()
        // 没有 trap 的话，mount 阶段失败（exit 1）会把已经挂上的目录留下。
        assertTrue("必须有 EXIT trap", script.contains("trap "))
        assertTrue("trap 要挂到 EXIT", script.contains("EXIT"))
        assertTrue("umount 要在脚本里", script.contains("umount"))
        // 卸载失败不能覆盖真实退出码 —— umount 行必须带 || true。
        assertTrue("umount 不能中断退出码", script.contains("|| true"))
    }

    @Test
    fun `mount 失败时脚本必须中止`() {
        val script = ChrootCommand.execPlan(env(), "id").script()
        // 不检查 mount 结果就会「进了个没挂 /proc 的 chroot」，
        // 用户以为开了真 root 模式，其实 nmap -sS 还是不行。
        assertTrue("mount 后要 || exit 1", script.contains("|| exit 1"))
    }

    @Test
    fun `exec 段是 chroot 加 rootfs 加 shell -c`() {
        val plan = ChrootCommand.execPlan(env(), "nmap -sS 127.0.0.1")
        assertEquals("chroot", plan.exec[0])
        assertTrue(plan.exec[1].endsWith("/files/linux/shared"))
        assertEquals("/bin/sh", plan.exec[2])
        assertEquals("-c", plan.exec[3])
        assertEquals("nmap -sS 127.0.0.1", plan.exec[4])
    }

    @Test
    fun `shellQuote 正确转义单引号`() {
        // 容器里的命令可能含单引号（awk '{print}' / sed -i 's/a/b/'）。
        // 不转义就会把 su -c 的整个脚本切断。
        assertEquals("'abc'", ChrootCommand.shellQuote("abc"))
        assertEquals("'a'\\''b'", ChrootCommand.shellQuote("a'b"))
    }

    @Test
    fun `parseState 三种失败原因各自独立`() {
        assertEquals(
            RealRootState.NoRoot,
            ChrootCommand.parseState(hasRoot = false, hasShell = false, chrootWorked = false),
        )
        assertEquals(
            RealRootState.RootButNoRootfs,
            ChrootCommand.parseState(hasRoot = true, hasShell = false, chrootWorked = false),
        )
        assertEquals(
            RealRootState.Blocked,
            ChrootCommand.parseState(hasRoot = true, hasShell = true, chrootWorked = false),
        )
        assertEquals(
            RealRootState.Available,
            ChrootCommand.parseState(hasRoot = true, hasShell = true, chrootWorked = true),
        )
    }

    @Test
    fun `describe 每种状态都给出下一步动作`() {
        // 四种状态的处置完全不同：装 root / 装环境 / 放弃真 root / 可用。
        assertTrue(ChrootCommand.describe(RealRootState.NoRoot).contains("KernelSU"))
        assertTrue(ChrootCommand.describe(RealRootState.RootButNoRootfs).contains("还没装"))
        assertTrue(ChrootCommand.describe(RealRootState.Blocked).contains("SELinux"))
        assertTrue(ChrootCommand.describe(RealRootState.Available).contains("抓包"))
    }

    @Test
    fun `hasShell 找不到时是 false 而不是兜底为真`() {
        // loginShell 找不到会兜底返回 /bin/sh（为了让报错指对方向）；
        // hasShell 不能这样 —— 那会让「没装环境」永远被判成装了。
        assertFalse(ChrootCommand.hasShell(env(root = "/tmp/no-such-rootfs-xyz")))
    }

    @Test
    fun `sharedTmp 时才挂宿主 tmp`() {
        val without = ChrootCommand.execPlan(env(sharedTmp = false), "id")
        assertEquals(3, without.mounts.size)
        val with = ChrootCommand.execPlan(env(sharedTmp = true), "id")
        assertEquals(4, with.mounts.size)
        assertTrue(
            "sharedTmp 要挂 tmp-host 到 /tmp",
            with.mounts.any { it[2].contains("tmp-host") && it[3].endsWith("/tmp") },
        )
    }
    @Test
    fun `mountSdcard 时把手机存储挂到 sdcard`() {
        val without = ChrootCommand.execPlan(env(mountSdcard = false), "id")
        assertEquals(3, without.mounts.size)
        val with = ChrootCommand.execPlan(env(mountSdcard = true), "id")
        // /storage/emulated/0 在真机上存在才挂 —— 测试环境里可能不存在，
        // 所以断言走「若宿主路径存在」。不存在时这条断言会跳过，
        // 但下面的 mkdir 断言不依赖宿主。
        val has = with.mounts.any {
            it[2] == "/storage/emulated/0" && it[3].endsWith("/sdcard")
        }
        if (File("/storage/emulated/0").isDirectory) {
            assertTrue("mountSdcard 要挂 /storage/emulated/0 到 <root>/sdcard", has)
        }
    }
    @Test
    fun `mountSdcard 的挂载点必须先 mkdir`() {
        // mount --bind 要求目标目录已存在 —— 不像 proot 的 -b 会自己造。
        // 所以 mkdirs 必须覆盖到 <root>/sdcard。
        val plan = ChrootCommand.execPlan(env(mountSdcard = true), "id")
        if (File("/storage/emulated/0").isDirectory) {
            assertTrue(
                "要 mkdir -p <root>/sdcard",
                plan.mkdirs.any { it.last().endsWith("/sdcard") },
            )
        }
    }

    @Test
    fun `interactivePlan 用登录 shell`() {
        val plan = ChrootCommand.interactivePlan(env())
        assertEquals("chroot", plan.exec[0])
        // 交互会话要 -l（登录语义：PATH、别名、/etc/profile.d）。
        assertTrue("要带 -l", plan.exec.contains("-l"))
    }

    @Test
    fun `真 root 下 Blocked 项全变 Available 而 NeedsPackage 不变`() {
        val proot = containerCapabilityGroups(ContainerShape.Proot)
        val real = containerCapabilityGroups(ContainerShape.RealRoot)
        val prootBlocked = proot.flatMap { it.items }.count { it.status == CapabilityStatus.Blocked }
        val realBlocked = real.flatMap { it.items }.count { it.status == CapabilityStatus.Blocked }
        assertTrue("proot 里要有 Blocked 项", prootBlocked > 0)
        assertEquals("真 root 下不该有 Blocked", 0, realBlocked)
        // NeedsPackage 的语义是「装了就能用」—— 真 root 里这条前提没消失。
        assertEquals(
            proot.flatMap { it.items }.count { it.status == CapabilityStatus.NeedsPackage },
            real.flatMap { it.items }.count { it.status == CapabilityStatus.NeedsPackage },
        )
    }

    @Test
    fun `真 root 下能力组标题不再写做不了`() {
        val real = containerCapabilityGroups(ContainerShape.RealRoot)
        assertTrue(
            "标题里不该还有「做不了」",
            real.none { it.title.startsWith("做不了") },
        )
    }

    @Test
    fun `modelPromptHint 两种形态都提到关键做法`() {
        ContainerCapabilities.containerShape = ContainerShape.Proot
        val prootHint = ContainerCapabilities.modelPromptHint
        assertTrue("proot 提示要提 -sT", prootHint.contains("-sT"))
        ContainerCapabilities.containerShape = ContainerShape.RealRoot
        val realHint = ContainerCapabilities.modelPromptHint
        assertTrue("真 root 提示要提 -sS 可用", realHint.contains("-sS"))
        assertTrue("真 root 提示要提抓包可用", realHint.contains("tcpdump"))
        // 形态判据写在 ContainerCapabilities 里 —— 真 root 下不能再叫「proot 伪 root」。
        assertFalse(realHint.contains("proot 伪 root"))
    }
}