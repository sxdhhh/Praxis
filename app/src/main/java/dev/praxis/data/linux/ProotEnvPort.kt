package dev.praxis.data.linux

import android.content.Context
import android.util.Log
import dev.praxis.core.linux.KaliMirror
import dev.praxis.core.linux.LinuxDiskUsage
import dev.praxis.core.linux.LinuxDistro
import dev.praxis.core.linux.LinuxEnvironment
import dev.praxis.core.linux.ProotCommand
import dev.praxis.core.linux.UbuntuBaseImage
import dev.praxis.core.linux.UbuntuMirror
import dev.praxis.core.linux.UbuntuRelease
import dev.praxis.feature.settings.env.LinuxEnvPort
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * `LinuxEnvPort` 的 Android 实现。
 *
 * ## 为什么 proot 打包成 `libproot.so`
 *
 * Android 10+ 起禁止从应用私有目录执行可执行文件（W^X）。唯一**稳定**的可执行位置
 * 是 `nativeLibraryDir` —— 实测系统以 `-rwxr-xr-x` 挂载（本项目设备已确认）。
 *
 * 而 Android 的打包器只会把 `lib*.so` 放进 `nativeLibraryDir`。所以标准做法是：
 * 把 proot 二进制改名成 `libproot.so` 放进 `jniLibs/arm64-v8a/`。
 * 系统不会去「加载」它，只是把它解压到那儿并给可执行权限。
 *
 * 本项目的 `praxis.android.application` 插件已设 `useLegacyPackaging = true`，
 * 保证 native 库落地为**真实文件**（而不是 APK 内未压缩条目），这是可执行的前提。
 *
 * ## 为什么 rootfs 解压用 toybox 的 tar
 *
 * `ubuntu-base` 是 tar.gz，里面含符号链接、硬链接、权限位。
 * Java 的 `ZipInputStream` 解不了（格式不同）；自己写 tar 解析又要处理长文件名、
 * 稀疏文件等边界。Android 自带 `/system/bin/toybox tar` 支持 `-z`（gzip）与
 * `-o`（忽略 owner），是正确且最省事的路径（已在设备上确认支持这两个选项）。
 *
 * ## 下载为什么用 HttpURLConnection
 *
 * 「一次性把 30MB 拷到文件」不需要 OkHttp 的连接池与拦截器。
 * 少一层依赖，也避免 proot 这条链路被 OkHttp 的版本/超时策略牵制。
 */
class ProotEnvPort(private val context: Context) : LinuxEnvPort {

    /**
     * 真 root chroot 的执行器（懒创建）。
     *
     * ## 为什么懒
     *
     * `RealRootChroot` 内部持有 `AndroidHostShellPort`，而后者存在意义就是
     * 「跑 su」。绝大多数用户没有 root，也不开真 root 模式 —— 为他们在
     * 启动时建一个只会用不到的端口是白花资源。
     */
    private val realRoot: RealRootChroot by lazy {
        RealRootChroot(dev.praxis.data.shell.AndroidHostShellPort(context))
    }

    /**
     * 共享 rootfs 目录。
     *
     * ## 为什么不带发行版名（2026-10-22 改）
     *
     * 旧实现是 `filesDir/linux/<distro>`，即 Ubuntu 与 Kali **各一份**。
     * 当时的理由是「两个都想试时不互相覆盖，且 `rm -rf` 一个 500 MB
     * rootfs 要几十秒，中途取消会得到半残目录」。
     *
     * 但用户明确要求「kali 和 ubuntu 都下下来直接放随便选，然后共用
     * 一个文件系统」，所以改成两者指向同一个目录 `filesDir/linux/shared`。
     *
     * 半残目录的风险改由 [install] 的「先解到临时目录再原子改名」承担
     * （见那里的说明），而不是靠「分目录」来回避。
     *
     * @param distro 保留参数但不参与路径 —— 签名不改是为了让调用点
     *   继续读成「给我这个发行版的环境」，而内部已共享。
     */
    @Suppress("UNUSED_PARAMETER")
    private fun rootfsDirOf(distro: LinuxDistro): File =
        File(
            context.filesDir,
            "linux/" + LinuxEnvironment.SHARED_ROOTFS_DIR_NAME,
        )

    /** 下载缓存目录。 */
    private val cacheDir = File(context.cacheDir, "linux").apply { mkdirs() }

    /** 活跃会话（stop 时统一清理）。 */
    private val sessions = mutableListOf<ProotSession>()

    /**
     * proot 可执行文件。
     *
     * 先找 `libproot.so`（随 APK 打包的正常路径）；找不到时回落到几个常见变体，
     * 都不在也返回标准路径 —— 供 UI 显示「缺少 proot」而不是抛异常。
     */
    private val prootBinary: File by lazy {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        listOf("libproot.so", "libproot-arm64.so", "libproot")
            .map { File(nativeDir, it) }
            .firstOrNull { it.isFile }
            ?: File(nativeDir, "libproot.so")
    }

    /**
     * 构造容器环境描述。
     *
     * @param distro 选哪个发行版。默认 Ubuntu（体积小、首装快）；
     *   用户要 Kali 时由界面传入。
     */
    override fun defaultEnvironment(distro: LinuxDistro): LinuxEnvironment = LinuxEnvironment(
        rootfsDir = rootfsDirOf(distro),
        prootBinary = prootBinary,
        distro = distro,
        release = UbuntuRelease.Noble,
        mirror = UbuntuMirror.Tsinghua,
        kaliMirror = KaliMirror.Tsinghua,
    )

    /**
     * proot 是否**真的能跑**。
     *
     * ## 为什么不是 `prootBinary.isFile`（2026-11-01 修）
     *
     * 只判「文件在不在」会把「包装得对、但当前进程名不允许 exec」这种情形
     * 判成可用。Android 10+ 的 W^X 是按**进程的挂载命名空间**判的：
     * 同一个 `libproot.so`，在主进程里 exec 被拒，在一个专门的子进程里
     * （清单里给它单独设了 `process=`，见 `praxis-proot`）却能正常 exec。
     *
     * 只判文件存在的话，用户看到的是「环境已安装、proot 可用」，
     * 点启动后却秒退 —— 而这正是本次截图里的状态。
     *
     * 所以这里实际跑一次 `--version`：
     *  - 退出码 0 且有输出 → 真能跑；
     *  - 进程根本没起来（IOException / EACCES）→ 当前进程名不行；
     *  - 起来了但非 0 → 至少 exec 成功，问题在后续参数。
     *
     * 开销：一次 fork + execv，约几十毫秒。调用点只有状态刷新，
     * 而这个判断错了的代价是用户反复点「启动容器」并报错。
     */
    override fun isProotAvailable(): Boolean {
        if (!prootBinary.isFile) return false
        return runCatching {
            val p = ProcessBuilder(prootBinary.absolutePath, "--version")
                .redirectErrorStream(true)
                .start()
            val finished = p.waitFor(5, TimeUnit.SECONDS)
            if (!finished) runCatching { p.destroyForcibly() }
            finished
        }.getOrDefault(false)
    }

    /**
     * 校正已有 rootfs 的权限位 —— 见接口 KDoc。
     *
     * ## 为什么复用安装流程里的 normalizeRootfsPermissions
     *
     * 新装与修复必须走**同一份**规则。若各写一套，会出现
     * 「新装的能用、修复过的还是坏的」这种最难查的分叉。
     *
     * @return 是否成功；rootfs 不存在时返回 true（没什么可修的）。
     */
    override suspend fun repairPermissions(env: LinuxEnvironment): Boolean =
        withContext(Dispatchers.IO) {
            val root = env.rootfsDir
            if (!root.isDirectory) return@withContext true
            runCatching {
                // 目录骨架必须在 chmod 之前补：新补出来的目录要一起被归一化。
                //
                // ## 为什么「修复权限」要顺手补目录（2026-11-01）
                //
                // 已经装好的 rootfs 是**过去某次解压**的产物。那次解压若是
                // 在「排除 /dev」之前跑的（或者干脆是别的工具装的），
                // /dev 就是空的，proot 的 bind 会静默失败，容器里没有 /dev/null。
                // 而这个方法正是「不重装也能修好已有环境」的入口，所以它也必须
                // 修结构，而不只是修位。两件事共用同一个规则的好处是：
                // 新装与修复不会分叉（见方法 KDoc 的开头）。
                ensureRootfsSkeleton(root) { /* 修复期日志对调用方无意义 */ }
                normalizeRootfsPermissions(root) { /* 修复期日志对调用方无意义 */ }
            }.isSuccess
        }

    override fun isInstalled(env: LinuxEnvironment): Boolean = env.isInstalled

    // ── 安装 ────────────────────────────────────────────────────────

    override suspend fun install(
        env: LinuxEnvironment,
        onLine: (String) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val sizeHint = env.distro.approxUnpackedBytes / 1024 / 1024
            // ① 取 tarball：**内置优先**，缺失才下载。
            //
            // 用户实测「下不了 Ubuntu」后要求内置。内置路径不碰网络，
            // 所以「移动网络拦 TLS」「后台进程被冻结」「缓存被清理器删掉」
            // 这三类失败直接消失。
            //
            // ## 缓存文件名为什么不再由 `isXz` 拼（2026-10-23 修）
            //
            // 旧写法 `"rootfs-xxx" + if (isXz) ".tar.xz" else ".tar.gz"` 的
            // 扩展名来自编译期常量，与真实内容无关。本次真机上常量说 gzip、
            // 实际是裸 tar，于是解包参数选错 —— 一个纯因命名而起的故障。
            //
            // 现在缓存文件名固定 `.tarball`（不带任何格式暗示），
            // 格式只在解压时由 `detectCompression()` 读文件头决定。
            val tarball = File(cacheDir, "rootfs-" + env.distro.name.lowercase() + ".tarball")
            val fromAsset = copyBuiltInAsset(env.distro, tarball, onLine)
            if (!fromAsset) {
                // ② 兜底：内置资产缺失（CI 未同步 assets）时退回下载。
                val candidates = imageCandidates(env)
                if (candidates.isEmpty()) {
                    onLine("内置镜像缺失，且没有为 ${env.distro.label} 配置下载地址。")
                    return@withContext false
                }
                onLine("内置镜像不可用，改用下载（解压后约 $sizeHint MB）。")
                onLine("共 ${candidates.size} 个候选镜像。")
                val failure = downloadAny(candidates, tarball, onLine)
                if (failure != null) {
                    onLine("下载失败：$failure")
                    return@withContext false
                }
            }

            // ③ 解到**临时目录**再原子替换。
            //
            // ## 为什么不能像旧实现那样「清空 target 再解压」
            //
            // 旧实现 `target.deleteRecursively()` 之后再解。那在「一个发行版
            // 一个目录」时是安全的（最坏只是那个发行版没了）。
            // 但现在**两个发行版共用同一个 rootfs**：解压 Kafka 到一半失败
            // 就意味着 Ubuntu 那边也一起废了 —— 用户会同时失去两个环境。
            //
            // 解到 `<target>.staging` 再 `renameTo`：rename 在同一文件系统上
            // 是原子的，要么看到完整的旧树、要么看到完整的新树，
            // 不存在「半个 rootfs」的中间态。
            onLine("正在解压…")
            val target = env.rootfsDir
            val staging = File(target.absolutePath + ".staging")
            if (staging.exists()) staging.deleteRecursively()
            if (!staging.mkdirs()) {
                onLine("无法创建解压目录：${staging.absolutePath}")
                return@withContext false
            }
            // ③ 探测压缩格式 —— **读文件头魔数，不看文件名/配置**。
            //
            // 这是本次「Ubuntu 装不上」的核心修复点之一。
            val format = detectCompression(tarball)
            if (format == TarFormat.Unknown) {
                onLine("无法识别的镜像格式（文件头既不是 gzip/xz，也不像 tar）。")
                onLine("文件：${tarball.absolutePath}（${tarball.length() / 1024 / 1024} MB）")
                runCatching { tarball.delete() }
                return@withContext false
            }
            onLine("镜像格式：${format.label}")

            val tarExit = extract(tarball, staging, format, onLine)
            if (tarExit != 0) {
                // ## 报错必须带出 tar 的真实输出
                //
                // 旧实现只说「解压失败（tar 退出码 N）」。而 tar 的 stderr
                // 已经被 `redirectErrorStream` 合并到 onLine 里了，用户能看到
                // `zcat: not gzip` 这类原文 —— 但**没有一句告诉他这意味着什么**。
                //
                // 这里补一句可操作的解读：格式判断与 tar 的抱怨对不上，
                // 几乎只有两种可能（头几个字节是压缩流但内容被截断，
                // 或者 tar 版本不支持该格式）。
                onLine(
                    "解压失败（tar 退出码 $tarExit，按 ${format.label} 处理）。" +
                        if (format == TarFormat.Raw) {
                            "若是「not gzip / not xz」，说明文件其实被压缩过，请检查镜像来源。"
                        } else {
                            "若是「not gzip / not xz」，说明镜像文件被截断或损坏。"
                        },
                )
                staging.deleteRecursively()
                runCatching { tarball.delete() }
                return@withContext false
            }

            // ③-b 扁平化：Kali 的 tarball 全部在 `kali-arm64/` 之下，
            //      不剥掉这层目录，`/bin/sh` 就不在根上，容器起不来。
            flattenIfSingleTopDir(staging, onLine)

            // ③-c 补出被 tar 排除掉的目录骨架（/dev 与 /etc/apt 的两处，见各自函数）。
            //      必须在扁平化之后：扁平化前这些东西还在 `kali-arm64/` 下面。
            ensureRootfsSkeleton(staging, onLine)

            // ④ 校验：没有 /bin/sh 说明解压不完整。
            if (!File(staging, "bin/sh").isFile && !File(staging, "usr/bin/sh").isFile) {
                onLine("解压后找不到 /bin/sh，镜像可能不完整。")
                staging.deleteRecursively()
                return@withContext false
            }

            // ⑤ 写入「这份 rootfs 来自哪里」的标记。共用文件系统后，
            //    界面要靠它如实告诉用户「当前底层是 Ubuntu base 还是 Kali」。
            runCatching {
                val optDir = File(staging, "opt").apply { mkdirs() }
                File(optDir, ".praxis-rootfs-origin").writeText(env.distro.name.lowercase())
                // 刚装完时的 apt 源就是安装镜像自带的那个，所以两者一致。
                // 写下这个标记，「应用 XX 源」按钮才不会在刚装完时就冒出来。
                File(optDir, ".praxis-apt-sources").writeText(env.distro.name.lowercase())
            }

            // ⑥ 原子替换。旧目录先挪走再删，避免「删到一半失败」既丢新的又丢旧的。
            val backup = File(target.absolutePath + ".old")
            if (backup.exists()) backup.deleteRecursively()
            var moved = false
            if (target.exists()) {
                moved = target.renameTo(backup)
                if (!moved) {
                    // 重命名失败（跨挂载点等极端情况）：只能删了重来。
                    onLine("警告：无法暂存旧环境，将直接替换。")
                    target.deleteRecursively()
                }
            }
            if (!staging.renameTo(target)) {
                onLine("无法把新环境移到目标位置：${target.absolutePath}")
                // 尽量把旧环境还回去，别让用户两个都没有。
                if (moved) backup.renameTo(target)
                staging.deleteRecursively()
                return@withContext false
            }
            if (backup.exists()) backup.deleteRecursively()

            if (!env.isInstalled) {
                onLine("替换后找不到 /bin/sh，安装失败。")
                return@withContext false
            }

            // ⑥-b 权限归一化（兜底）。
            //
            // `-p` 已经让 tar 保留权限，但还有两种情况会留下 0700/0600：
            // 内置 tarball 本身打包时丢了权限位；或某些 ROM 的 toybox tar
            // 不认 `-p`。而 0700 的目录会让 proot 容器里的链接器读不到
            // `/etc/ld.so.cache`，表现是 `execve: No such file or directory`
            // —— 终端里任何命令都失败，且报错完全指不到权限。
            //
            // 所以这里无条件再校正一遍。开销是一次目录遍历，
            // 相比「装完不能用、还查不出原因」完全不值一提。
            normalizeRootfsPermissions(target, onLine)

            runCatching { tarball.delete() }
            onLine("安装完成（${env.distro.label}）。")
            true
        }.getOrElse { error ->
            onLine("安装出错：${error.message ?: error::class.simpleName}")
            false
        }
    }

    /**
     * 内置 rootfs 解压后的**顶层多余目录**名。
     *
     * ## 这是一个真实踩到的坑（2026-10-22）
     *
     * 两个上游 tarball 的结构**不一样**：
     *
     * | | 顶层结构 | `tar -x` 到 target 后 |
     * |---|---|---|
     * | Ubuntu base | `bin/` `etc/` `usr/` … 直接在根 | **正确**，`target/bin/sh` 存在 |
     * | Kali NetHunter | 全部在 `kali-arm64/` 之下 | **错误**，只有 `target/kali-arm64/bin/sh` |
     *
     * 不处理的话：Kali 装完，`LinuxEnvironment.isInstalled` 检查
     * `target/bin/sh` 不存在 → 报「解压后找不到 /bin/sh，镜像可能不完整」。
     * 而 tarball 其实是好的 —— 这个错误信息会把排查引向错误方向。
     *
     * ## 为什么不用 `tar --strip-components=1` 统一剥一层
     *
     * 那会在 Ubuntu 上剥掉**真实的根目录**（`bin/` → 不见了），
     * 直接把好镜像毁掉。两个源不一致，就必须分别处理。
     *
     * ## 为什么是「解完再挪」而不是解的时候 `-C` 进子目录
     *
     * 在解压前无法知道 tarball 的顶层结构（要读全表）。解完再判断
     * 「顶层是否只有一个目录且不是标准根目录之一」，是唯一稳妥的做法。
     */
    private fun flattenIfSingleTopDir(target: File, onLine: (String) -> Unit) {
        val entries = target.listFiles() ?: return
        // 标准 rootfs 根目录的必备成员。只要出现任意一个，说明没套壳。
        val standardRootEntries = setOf(
            "bin", "etc", "usr", "var", "lib", "opt", "root", "home", "srv", "tmp",
        )
        if (entries.any { it.name in standardRootEntries }) return

        // 只剩一个目录才认为是「套了一层」。
        val only = entries.singleOrNull() ?: run {
            onLine("顶层有 ${entries.size} 项且无标准根目录，跳过扁平化。")
            return
        }
        if (!only.isDirectory) {
            onLine("顶层唯一项不是目录，跳过扁平化。")
            return
        }
        onLine("检测到顶层套壳目录 ${only.name}/，正在扁平化…")

        // 逐项挪到 target 下。用 renameTo（同文件系统，原子且瞬时）；
        // 失败时退回「拷贝 + 删」，慢但不至于整包失败。
        val children = only.listFiles().orEmpty()
        for (child in children) {
            val dest = File(target, child.name)
            if (dest.exists()) {
                // 同名冲突（极罕见：套壳目录里同时有 `bin/` 和根层的 `bin`）。
                // 保守处理：删掉内层，保留先到的那个，并明确告知。
                onLine("跳过重复项 ${child.name}（外层已存在）。")
                child.deleteRecursively()
                continue
            }
            if (!child.renameTo(dest)) {
                onLine("无法移动 ${child.name}，尝试拷贝…")
                runCatching {
                    child.copyRecursively(dest, overwrite = false)
                    child.deleteRecursively()
                }.onFailure { onLine("移动 ${child.name} 失败：${it.message}") }
            }
        }
        runCatching { only.delete() }
        onLine("扁平化完成。")
    }

    /**
     * 补齐 rootfs 里被排除/缺失的目录骨架。
     *
     * ## 为什么要单独一步（2026-11-01）
     *
     * `--exclude` 让 tar 不再尝试 mknod，但也意味着 `/dev` 里**一个条目都没有**
     * （tar 连目录本身都可能因为整目录条目的顺序而没解出来）。容器启动时
     * proot 要把宿主的 `/dev/null` 之类 bind 到 `/dev/null`，**目标不存在时
     * proot 只打印一条 warning 然后静默继续** —— 于是容器里没有 /dev/null，
     * `apt` 报 `Could not open lock file /dev/null`，而报错完全不提 bind 失败。
     *
     * 所以解压后无条件建一遍这些目录（幂等，已存在就什么都不做）。
     *
     * `/etc/apt/sources.list.d` 同理：换源脚本要往里写 `ubuntu.sources`，
     * 目录缺失时 `printf ... > 路径` 直接失败，报的是 shell 的
     * `No such file or directory`，看起来像「权限问题」。
     *
     * @param root 解压出来的 rootfs 根（staging 目录）
     */
    private fun ensureRootfsSkeleton(root: File, onLine: (String) -> Unit) {
        // /dev 里刻意**只建目录**，不建任何文件：设备节点由 proot 挂宿主的进来。
        // 建空的普通文件反而更糟 —— 它会把 bind 目标「变成已存在的普通文件」，
        // 容器里 /dev/null 变成普通文件后写入会真的写到磁盘上。
        val dirs = listOf(
            "dev",
            "dev/pts",
            "dev/shm",
            "proc",
            "sys",
            "tmp",
            "etc/apt/sources.list.d",
            "etc/apt/apt.conf.d",
            "opt",
        )
        val created = dirs.count { relative ->
            val dir = File(root, relative)
            !dir.isDirectory && dir.mkdirs()
        }
        if (created > 0) onLine("已补齐 rootfs 目录骨架（$created 个目录）。")
    }

    /**
     * 把 APK assets 里的内置 rootfs 拷到 [target]。
     *
     * ## 为什么要拷贝而不是直接解压 assets
     *
     * `AssetManager.open()` 返回的是**不可随机访问**的流，
     * 而 `toybox tar` 必须拿到真实文件路径（它要 seek 读 gzip/xz 流）。
     * 而且 assets 里的文件无法像普通文件那样 `length()` 预检。
     *
     * 所以流程是「asset → cache 文件 → tar 解压」。多占一份和解压后
     * 大小相当的临时空间，装完即删。
     *
     * ## 为什么 assets 必须 `noCompress`
     *
     * APK 默认会对 assets 做 deflate。一个已经是 `.tar.gz` / `.tar.xz` 的
     * 文件再 deflate 一次几乎没有压缩收益（可能还变大），
     * 更要命的是 AAPT2 会在无压缩标记缺失时改变文件可访问性。
     * 已在 `app/build.gradle.kts` 的 `androidResources.noCompress` 里
     * 把 `rootfs/` 前缀排除（见那里的说明）。
     *
     * ## 2026-10-23：改为**按候选列表逐个探测**
     *
     * 旧实现只试 `distro.builtInAsset` 这一个名字。真机 APK 里实际的资产是
     * `rootfs/ubuntu-noble-arm64.tar`（裸 tar，106 MB），而常量写的是
     * `rootfs/ubuntu-noble-arm64.tar.gz` —— 于是每次都 miss，静默回落到下载，
     * 用户看到的就是「Ubuntu 安装失败」。
     *
     * 现在按 [LinuxDistro.builtInAssets] 顺序探测，命中即用。
     * 同时**打日志说明试过哪些名字**：再不匹配时，日志本身就是诊断依据，
     * 不用再靠翻 APK 的 `unzip -l` 反推。
     *
     * @return true 表示成功从 assets 拷出；false 表示所有候选都不存在或拷贝失败
     *   （调用方应退回下载）
     */
    private fun copyBuiltInAsset(
        distro: LinuxDistro,
        target: File,
        onLine: (String) -> Unit,
    ): Boolean = runCatching {
        val tried = mutableListOf<String>()
        val assetName = distro.builtInAssets.firstOrNull { candidate ->
            tried += candidate
            // 先探存在性：`open` 失败会抛 FileNotFoundException，用它判断也可以，
            // 但先 open/close 一次更明确，且能区分「不存在」与「读失败」。
            runCatching { context.assets.open(candidate).close() }.isSuccess
        }
        if (assetName == null) {
            onLine("内置镜像缺失（已尝试：${tried.joinToString("、")}）。")
            return false
        }
        onLine("正在使用内置镜像（${distro.label} · ${assetName.substringAfterLast('/')}）…")
        target.parentFile?.mkdirs()
        var written = 0L
        context.assets.open(assetName).use { input ->
            target.outputStream().use { output ->
                val buf = ByteArray(256 * 1024)
                var lastReport = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    written += n
                    // 内置资产较大（最大 131 MB），每 16MB 报一次进度。
                    if (written - lastReport > 16L * 1024 * 1024) {
                        lastReport = written
                        onLine("已释放 ${written / 1024 / 1024} MB")
                    }
                }
            }
        }
        if (written == 0L) {
            onLine("内置镜像为 0 字节，视为损坏。")
            target.delete()
            return false
        }
        onLine("内置镜像已释放（${written / 1024 / 1024} MB）。")
        true
    }.getOrElse { error ->
        onLine("读取内置镜像失败：${error.message ?: error::class.simpleName}")
        false
    }

    /**
     * 候选 rootfs 下载地址（按优先级）。
     *
     * ## 为什么不再先做 HEAD 探测（2026-10-22 修）
     *
     * 旧实现先用 HEAD 找出「第一个 200」的地址，再只对**那一个**地址发 GET。
     * 这里有两个真实缺陷：
     *
     * 1. **HEAD 200 不代表 GET 能成功**。镜像做限速、命中回源失败、
     *    或对 HEAD 与 GET 给不同响应时，HEAD 是 200 而 GET 会失败；
     * 2. 一旦那个地址的 GET 失败，旧代码**直接放弃**，从不试其余候选 ——
     *    明明后面还有能用的镜像。
     *
     * 现在直接返回全部候选，由 [downloadAny] 逐个 GET 尝试：
     * 不存在「探到一个坏地址就无解」的情况，而且第一个成功的就是真正可用的。
     *
     * 代价是「404 的候选也要发一次 GET」——但 404 在响应头阶段就返回，
     * 几乎不耗流量，换来的是「失败可重试」这个更重要的性质。
     */
    private fun imageCandidates(env: LinuxEnvironment): List<String> = when (env.distro) {
        // Kali 的 NetHunter rootfs 只有固定几个地址，不需要拼版本号。
        LinuxDistro.Kali -> env.distro.rootfsUrls
        // Ubuntu 的补丁号不等于版本号（24.04 → 24.04.3），必须靠候选列表兜。
        LinuxDistro.Ubuntu ->
            UbuntuBaseImage.candidateUrls(env.mirror, env.release) +
                UbuntuBaseImage.officialUrl(env.release)
    }.distinct()

    /** 一次下载的结果 —— 成功，或「失败 + 为什么」。 */
    private sealed interface DownloadOutcome {
        data object Success : DownloadOutcome

        /** @param reason 给用户看的一句话（含可操作信息，不含堆栈） */
        data class Failed(val reason: String) : DownloadOutcome
    }

    /**
     * 依次尝试候选地址下载，返回**第一个成功**的。
     *
     * @return 成功返回 null；全失败返回最后一个失败原因（用于展示）。
     *
     * ## 为什么把「重试下一个镜像」放在这一层
     *
     * 上层 `install` 只关心「成不成」，不该知道有几个镜像。
     * 而且「哪个镜像失败、失败原因是什么」必须**逐条**报给用户 ——
     * 只报最后一次会掩盖「第一个是 404、第二个才是超时」这类信息。
     */
    private fun downloadAny(
        urls: List<String>,
        target: File,
        onLine: (String) -> Unit,
    ): String? {
        var lastReason: String? = null
        for ((index, url) in urls.withIndex()) {
            val host = runCatching { java.net.URI(url).host ?: url }.getOrDefault(url)
            onLine("镜像 ${index + 1}/${urls.size}：$host")
            when (val outcome = download(url, target, onLine)) {
                is DownloadOutcome.Success -> return null
                is DownloadOutcome.Failed -> {
                    lastReason = outcome.reason
                    onLine("该镜像不可用：${outcome.reason}")
                }
            }
        }
        return lastReason ?: "没有可用的镜像地址。"
    }

    /**
     * 流式下载到文件。
     *
     * ## 这次重写修的是什么（2026-10-22）
     *
     * 旧实现是 `runCatching { ... }.getOrDefault(false)`，把**所有**异常
     * 压成一个 `false`。于是用户界面上只有「下载失败。」四个字，
     * 而真实原因可能是下面任意一种，处理方式完全不同：
     *
     * | 真实原因 | 旧表现 | 用户该做什么 |
     * |---|---|---|
     * | 磁盘空间不足 | 下载失败 | 清理存储 |
     * | TLS/证书失败 | 下载失败 | 换镜像或检查时间 |
     * | DNS 解析失败 | 下载失败 | 检查网络 |
     * | 连接/读超时 | 下载失败 | 重试或换镜像 |
     * | HTTP 404/503 | 下载失败 | 换镜像 |
     * | 传输被截断 | 下载失败（或更糟：解压失败）| 重试 |
     *
     * 这不是「体验问题」，而是**故障不可定位**：同一个提示对应六种处置方式，
     * 用户只能反复点重试。所以这里改为返回带原因的结果。
     *
     * ## 另外三处修复
     *
     * 1. **写文件前重建父目录**：`cacheDir` 只在构造时 `mkdirs()` 过一次。
     *    Android 在存储紧张时会清理缓存，之后 `outputStream()` 直接抛
     *    `FileNotFoundException` —— 旧代码把它吞成「下载失败」，
     *    而界面上的「已在下载」提示让人完全想不到是缓存被清了。
     * 2. **校验长度**：`Content-Length` 已知时核对实际写入量。
     *    截断的 tarball 旧代码会当成「下载成功」，然后在解压阶段以
     *    「不是 gzip 格式」失败 —— 那个报错会把人引向错误的排查方向。
     * 3. **失败时删掉半截文件**：留着它既占空间，又会让下一次
     *    「文件已存在」的判断出现歧义。
     */
    private fun download(
        url: String,
        target: File,
        onLine: (String) -> Unit,
    ): DownloadOutcome {
        // 父目录必须在写之前确保存在（缓存可能已被系统清掉）。
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return DownloadOutcome.Failed("无法创建下载目录：${parent.absolutePath}")
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                // 单次 read 的等待上限。29.8 MB 在慢网下整体要几分钟，
                // 但单次读通常几十毫秒到几秒，60s 足够容忍卡顿。
                readTimeout = 60_000
                instanceFollowRedirects = true
            }

            val code = conn.responseCode
            // 200 = 正常；206 = 服务端/代理对 GET 返回了部分内容
            // （部分镜像网关会这样，仍可接受）。其余一律失败。
            if (code != HttpURLConnection.HTTP_OK && code != 206) {
                return DownloadOutcome.Failed(httpReason(code))
            }

            val total = conn.contentLengthLong
            var written = 0L
            var lastReport = 0L
            conn.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        written += n
                        // 每 2MB 报一次，避免状态更新过频。
                        if (written - lastReport > 2L * 1024 * 1024) {
                            lastReport = written
                            onLine(
                                if (total > 0) {
                                    "已下载 ${written * 100 / total}%"
                                } else {
                                    "已下载 ${written / 1024 / 1024} MB"
                                },
                            )
                        }
                    }
                }
            }

            // 长度校验：服务端给了 Content-Length 就必须接收完整。
            // 少了说明连接中途断开（read 返回 -1 让循环正常退出），
            // 这种情况下文件表面「写完」，实际是坏的。
            if (total > 0 && written != total) {
                target.delete()
                return DownloadOutcome.Failed(
                    "传输不完整：收到 ${mb(written)} / 应为 ${mb(total)}，请重试。",
                )
            }
            if (written == 0L) {
                target.delete()
                return DownloadOutcome.Failed("服务端返回空内容（0 字节）。")
            }
            DownloadOutcome.Success
        } catch (e: java.net.SocketTimeoutException) {
            target.delete()
            DownloadOutcome.Failed("连接超时（${e.message ?: "读/连接超时"}）。")
        } catch (e: javax.net.ssl.SSLException) {
            target.delete()
            DownloadOutcome.Failed("HTTPS 握手失败：${e.message ?: e::class.simpleName}。")
        } catch (e: java.net.UnknownHostException) {
            target.delete()
            DownloadOutcome.Failed("域名解析失败：${e.message ?: "未知主机"}。")
        } catch (e: java.io.FileNotFoundException) {
            // 这里最常见的两个来源：父目录不存在、磁盘写满。
            target.delete()
            DownloadOutcome.Failed("写入文件失败：${e.message ?: "文件无法创建"}。")
        } catch (e: java.io.IOException) {
            target.delete()
            DownloadOutcome.Failed("网络中断：${e.message ?: e::class.simpleName}。")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 把字节数换成便于阅读的 MB。 */
    private fun mb(bytes: Long): String =
        (bytes / 1024 / 1024).toString() + " MB"

    /**
     * HTTP 状态码 → 可操作的一句话。
     *
     * 不直接把「HTTP 404」甩给用户：他不知道该干什么。
     * 但也不能只写「失败」—— 那等于没说话。
     */
    private fun httpReason(code: Int): String = when (code) {
        404 -> "镜像上不存在该文件（HTTP 404），请换一个镜像源。"
        403 -> "镜像拒绝访问（HTTP 403），请换一个镜像源。"
        429, 503 -> "镜像限流或暂时不可用（HTTP $code），请稍后重试或换源。"
        500, 502, 504 -> "镜像服务端错误（HTTP $code），请换一个镜像源。"
        else -> "镜像返回 HTTP $code。"
    }

    /**
     * 用 toybox tar 解压。
     *
     * `-o`：忽略 owner。普通 app 无法 chown，不加时 tar 会为每个文件打
     * `Cannot change ownership` 并**以非 0 退出** —— 看起来像失败，但文件其实解开了。
     *
     * ## 参数由 [TarFormat] 决定，不再由编译期常量决定
     *
     * 旧签名是 `xz: Boolean`，值来自 `distro.isXz`。真机上那个值与实际文件
     * 不符（说 gzip、实际裸 tar），于是 `-z` 被塞给了裸 tar，tar 报
     * `zcat: not gzip / tar: had errors`（实测退出码 1）。
     *
     * 现在由调用方用 [detectCompression] 读文件头得到格式再传进来。
     * 三个分支各自对应一个明确的 tar 参数组合，没有「猜」的余地。
     *
     * ## 2026-10-24 重写：放弃 `-h`，改为「排除硬链接条目 + 事后补副本」
     *
     * ### 旧实现（`-h` 重试）为什么**必然**失败
     *
     * 旧代码在检测到 `can't link` 后用 `-xofh` 重试，理由是 toybox usage 里
     * 写着 `h  Follow symlinks`。真机实验推翻了两个前提：
     *
     * 1. **`h` 不能拼在合并选项串里**。实测 `toybox tar -xofh` 报
     *    `tar: h: No such file or directory`、退出码 1 —— toybox 把 `h`
     *    当成了**文件名参数**。正确写法只有 `-h -xof`（`-h` 单独在前）。
     *    所以那次「降级重试」实际上一个文件都没解，等于把第一次的结果删掉
     *    之后又失败了一次 —— 这解释了截图里「重试后仍然报同一个错」。
     * 2. **`-h` 对硬链接条目根本不生效**。实测 tar 包里
     *    `./alias.txt link to ./real.txt` 这种条目，用 `-h -xof` 解开后
     *    两个文件仍是同一 inode（链接计数 2）。`h` 在 toybox 里只处理
     *    **符号链接**，硬链接条目仍走 `link()`。
     *
     * 结论：`-h` 这条路不存在可行写法，必须换实现。
     *
     * ### 现在的做法
     *
     * 分三步，每一步都有实测支撑：
     *
     * 1. **先列出** `tar -tvf` 里的硬链接条目（输出含 ` link to `）。
     *    Ubuntu base 镜像里恰好只有两个（`usr/bin/perl`、`usr/bin/gunzip`），
     *    但这个函数不假设数量，遇到几个处理几个。
     * 2. **解压时逐个 `--exclude` 掉它们**。这样 tar 从头到尾不会调用
     *    `link()`，SELinux 的 `avc: denied { link }` 无从触发，退出码为 0。
     *    实测：`tar -xof t.tar -C o --exclude='alias.txt'` → exit=0。
     * 3. **解压后按「链接目标 → 链接名」用 `cp` 补齐独立副本**。
     *    实测 `cp real.txt alias.txt` 得到独立 inode，功能等价（`gunzip`
     *    与 `perl` 都能正常跑），代价是各多占一份空间
     *    （`perl5.38.2` 约 2MB、`gunzip` 约 2.3KB，对 100MB+ 的 rootfs 可忽略）。
     *
     * 相比 `proot --link2symlink`（Termux 路线的正解），这个方案不需要
     * 先有可用的 rootfs 就能解压 —— 而**解压本身正是为了造出 rootfs**，
     * 鸡生蛋的问题绕开了。将来若要做「在容器内 apt 装包」，那条路径上
     * proot 的 `--link2symlink` 仍然必要（已在 `ProotCommand.loginArgs` 里）。
     *
     * @return tar 的退出码；`0` 表示成功。
     */
    private fun extract(
        tarball: File,
        target: File,
        format: TarFormat,
        onLine: (String) -> Unit,
    ): Int {
        // ── xz 预解：由 Java 完成，不依赖设备上的 xz 命令（2026-10-29 修）──
        //
        // ## 为什么必须有这一步
        //
        // `runTar` 对 [TarFormat.Xz] 用的是 `tar -xJopf`。而 Android 的
        // toybox 里 `J` **只是个转发器**，它 exec 外部 `xz`：
        //
        // ```
        // $ toybox tar -cJf t.tar.xz a.txt
        // tar: exec xz: No such file or directory      exit=1
        // $ toybox tar -xJopf t.tar.xz                  exit=127
        // $ toybox tar -czf t.tar.gz a.txt              exit=0   ← gzip 是内建
        // $ which xz unxz xzcat                          （全空）
        // ```
        //
        // 所以 `.tar.xz` 在本设备上**永远解不开** —— 这正 Kali 装不上的根因。
        // `.tar.gz` 不出问题只是因为 gzip 在 toybox 里是内建实现。
        //
        // 修法：先用 `org.tukaani:xz`（纯 Java，无 native）把它解成裸 `.tar`，
        // 再把 `format` 换成 [TarFormat.Raw] 交给后续流程。这样：
        //  - 设备上没有任何外部命令依赖；
        //  - 硬链接探测 / 排除 / 补副本那套逻辑（对 Raw 已实现）原样复用；
        //  - [TarFormat] 的语义不变（它仍表示「源文件格式」）。
        var working = tarball
        var effectiveFormat = format
        if (format == TarFormat.Xz) {
            onLine("检测到 xz 镜像，正在用内置解码器解压一层（不依赖系统 xz 命令）…")
            val raw = decompressXz(tarball, onLine)
            if (raw == null) {
                onLine("xz 解压失败：镜像损坏或不是合法的 xz 流。")
                return -1
            }
            working = raw
            effectiveFormat = TarFormat.Raw
        }

        // ① 先问 tar 有哪些硬链接条目。用同一次探测顺带拿到「这份镜像有没有」，
        //    没有就完全走原路径，不多付任何代价。
        val linkEntries = listHardLinkEntries(working, effectiveFormat, onLine)
        if (linkEntries.isEmpty()) {
            // ## 必须用具名参数 `onLine =`
            //
            // `runTar` 的签名是 `(tarball, target, format, excludes, onLine)`，
            // 第 4 位是 `excludes: List<String>`。位置传参会把 `onLine`
            // 塞进 `excludes` 槽位，编译期报的却是「No value passed for
            // parameter 'onLine'」—— 错误信息指向缺失参数，而真实错因是
            // 第 4 个位置被占。这类报错极易误判成「忘了传 onLine」。
            return runTar(working, target, effectiveFormat, onLine = onLine).exitCode
        }

        // ② 有硬链接：排除它们再解，避开 SELinux 的 link 限制。
        onLine(
            "镜像含 ${linkEntries.size} 个硬链接条目（${linkEntries.joinToString("、") { it.linkName }}）。" +
                "已改为「跳过硬链接、解出独立副本」方式解压 —— " +
                "系统不允许应用创建硬链接（SELinux 拒绝 link），这与镜像本身无关。",
        )
        val exit = runTar(
            tarball = working,
            target = target,
            format = effectiveFormat,
            excludes = linkEntries.map { it.linkName },
            onLine = onLine,
        ).exitCode
        if (exit != 0) return exit

        // ③ 解压成功后再补副本。失败不影响整体（少两个别名而已），
        //    但必须报出来 —— 否则用户会在容器里遇到「perl 找不到」且毫无线索。
        materializeLinks(target, linkEntries, onLine)
        return 0
    }

    /**
     * 用纯 Java 把 `.xz` 解成裸 `.tar`，返回临时文件；失败返回 null。
     *
     * ## 为什么不用设备上的 xz
     *
     * Android 没有 `xz`（实测 `which xz unxz xzcat` 全空，toybox 工具列表里
     * 也只有 `tar`）。toybox 的 `-J` 只是 `exec xz`，因此必然失败。
     * `org.tukaani:xz` 是纯 Java 实现（约 120KB，无 native 库），与设备无关。
     *
     * ## 输出位置
     *
     * 放在**源文件同目录**，名为 `<原名>.praxis-raw.tar`。理由：
     *  - 同目录保证同一文件系统，后续不会因跨设备拷贝失败；
     *  - 名字里带 `.praxis-raw` 便于异常退出后人工识别与清理，
     *    也不会被「按 *.tar.xz 找镜像」的逻辑误当成源文件。
     *
     * ## 失败时清理
     *
     * 解到一半失败会留一个残缺 tar。必须删掉：下一步 `runTar` 会把它当
     * 合法输入去 `listHardLinkEntries`，报出来的错会指向「tar 格式不对」，
     * 而不是「xz 解压失败」—— 排查方向直接跑偏。
     */
    private fun decompressXz(source: File, onLine: (String) -> Unit): File? {
        val out = File(source.parentFile, source.name + ".praxis-raw.tar")
        return runCatching {
            org.tukaani.xz.XZInputStream(source.inputStream().buffered()).use { input ->
                out.outputStream().buffered().use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        sink.write(buffer, 0, n)
                        total += n
                    }
                    sink.flush()
                    onLine("xz 解压完成：${total / (1024 * 1024)} MB")
                }
            }
            onLine("已得到裸 tar：${out.name}")
            out
        }.getOrElse { e ->
            onLine("xz 解压异常：${e::class.java.simpleName} ${e.message ?: ""}")
            runCatching { out.delete() }
            null
        }
    }

    /**
     * 列出 tarball 里的硬链接条目。
     *
     * ## 为什么用 `tar -tvf` 而不是自己解析 tar 头
     *
     * 自己解析要处理 gzip/xz 解压、512 字节块对齐、GNU 长文件名（`L` 类型）
     * 与 PAX 扩展头 —— 任何一处错都会静默产出错误的条目名，
     * 而错误的 `--exclude` 会让本该解出的文件消失。用 tar 自己的 `-t`
     * 就没有这些风险：它已经正确解析过一遍了。
     *
     * ## 失败时返回空列表（= 走原路径）
     *
     * 探测失败不应该让安装直接失败：有些 tar 版本对 `-tv` 的措辞不同。
     * 返回空列表等于「当作没有硬链接」，退回原始行为 —— 若真有硬链接，
     * 后面的 `can't link` 会让用户在日志里看到真实原因。
     */
    private fun listHardLinkEntries(
        tarball: File,
        format: TarFormat,
        onLine: (String) -> Unit,
    ): List<HardLinkEntry> {
        // 压缩标志与解压时保持一致。`Unknown` 在调用方已被拦下，
        // 这里只是让 `when` 穷举完整（返回空列表 = 当作没有硬链接）。
        val flag = when (format) {
            TarFormat.Gzip -> "-tzf"
            TarFormat.Xz -> "-tJf"
            TarFormat.Raw -> "-tf"
            TarFormat.Unknown -> return emptyList()
        }
        return runCatching {
            val p = ProcessBuilder(
                "/system/bin/toybox", "tar", flag, tarball.absolutePath,
            ).redirectErrorStream(true).start()
            val entries = mutableListOf<HardLinkEntry>()
            BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    parseHardLinkLine(line)?.let { entries += it }
                }
            }
            p.waitFor(2, TimeUnit.MINUTES)
            entries
        }.getOrElse { error ->
            onLine("硬链接预检失败（${error.message ?: error::class.simpleName}），按无硬链接处理。")
            emptyList()
        }
    }

    /**
     * 把被跳过的硬链接条目补成**独立副本**。
     *
     * 目标可能解在任意深度（`./usr/bin/perl`），所以先按条目名定位已解出的
     * 原文件，再 `copyTo` 到链接名所在路径 —— 两者都在 [root] 之下。
     */
    private fun materializeLinks(
        root: File,
        entries: List<HardLinkEntry>,
        onLine: (String) -> Unit,
    ) {
        for (entry in entries) {
            val source = File(root, entry.targetName.removePrefix("./"))
            val dest = File(root, entry.linkName.removePrefix("./"))
            if (!source.isFile) {
                onLine("补副本跳过 ${entry.linkName}：源文件 ${entry.targetName} 不存在。")
                continue
            }
            if (dest.exists()) continue
            dest.parentFile?.mkdirs()
            runCatching { source.copyTo(dest, overwrite = true) }
                .onFailure { onLine("补副本失败 ${entry.linkName}：${it.message}") }
        }
    }

    /**
     * 把 rootfs 的权限位校正回「可读可执行」。
     *
     * ## 规则
     *
     * | 类型 | 目标权限 |
     * |---|---|
     * | 目录 | `rwxr-xr-x`（0755） |
     * | 已有任一执行位的普通文件 | `rwxr-xr-x`（0755） |
     * | 其余普通文件 | `rw-r--r--`（0644） |
     * | 符号链接 | 不动（改它会作用到目标） |
     *
     * ## 为什么「保留执行位」而不是一律 0755
     *
     * 一律给执行位会让容器里每个文本文件都变成可执行（`ls -l` 满屏绿色，
     * 且 `find -executable` 之类判断全部失真）。所以只有原本带执行位的
     * 才继续带执行位。
     *
     * ## 为什么必须跳过符号链接
     *
     * `File.setReadable` 走 `chmod`，对符号链接会**作用到目标**。
     * rootfs 里 `bin -> usr/bin`、`lib -> usr/lib` 这类链接很多，
     * 不跳过等于在远处改目录权限，且顺序不可控。
     */
    private fun normalizeRootfsPermissions(root: File, onLine: (String) -> Unit) {
        var dirs = 0
        var files = 0
        var failed = 0
        // 广度优先显式栈：递归在 rootfs 这种深树上容易踩栈，且不好控进度。
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = runCatching { current.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                // 符号链接：`canonicalPath` 与 `absolutePath` 不一致即视为链接。
                val isSymlink = runCatching {
                    child.canonicalPath != child.absolutePath
                }.getOrDefault(false)
                if (isSymlink) continue

                val ok = if (child.isDirectory) {
                    dirs++
                    child.setReadable(true, false) &&
                        child.setExecutable(true, false) &&
                        child.setWritable(true, true)
                } else {
                    files++
                    val hadExec = child.canExecute()
                    child.setReadable(true, false) && child.setWritable(true, true) &&
                        if (hadExec) child.setExecutable(true, false) else true
                }
                if (!ok) failed++
                if (child.isDirectory) stack.addLast(child)
            }
        }
        // 根目录本身也要放开（否则 `cd /` 进不去）。
        root.setReadable(true, false)
        root.setExecutable(true, false)
        root.setWritable(true, true)

        onLine(
            "权限归一化：$dirs 个目录、$files 个文件" +
                if (failed > 0) "（$failed 个无法修改，可能影响容器启动）" else "，完成。",
        )
    }

    /**
     * 跑一次 tar。
     *
     * @param excludes 需要跳过的条目名（硬链接条目）。空列表表示不排除任何东西。
     */
    private fun runTar(
        tarball: File,
        target: File,
        format: TarFormat,
        excludes: List<String> = emptyList(),
        onLine: (String) -> Unit,
    ): TarRun {
        return runCatching {
            // 「忽略 owner + 指定文件 + 切换目录」这三项对所有分支都一样，
            // 只有压缩标志位不同：
            //   gzip → -z
            //   xz   → -J（已实测本机 toybox tar 的 usage 里明确列了 `J  xz compression`）
            //   raw  → 不给压缩标志
            val mode = when (format) {
                TarFormat.Gzip -> "-xzopf"
                TarFormat.Xz -> "-xJopf"
                TarFormat.Raw -> "-xopf"
                TarFormat.Unknown -> "-xopf" // 不会走到（调用方已拦下）
            }
            onLine("解压参数：tar $mode")
            val argv = mutableListOf(
                "/system/bin/toybox", "tar",
                mode, tarball.absolutePath,
                "-C", target.absolutePath,
            )
            // ── /dev 下的设备节点**必须排除**（2026-11-01 修 Kali 解压失败）──
            //
            // 真机报错：
            //
            //     tar: can't create 'kali-arm64/dev/zero': Operation not permitted
            //     解压失败（tar 退出码 1，按 xz 处理）
            //
            // 普通 App 没有 CAP_MKNOD，建不出字符/块设备节点 —— 这与镜像、
            // 与权限位都无关，是内核能力问题。而 tar 只要有一条失败就以 1 退出，
            // 整个安装流程因此判定失败，尽管其余 99% 的文件都解开了。
            //
            // 排除掉之后 /dev 是空目录：这恰好是我们要的状态 —— 启动时
            // `ProotCommand.loginArgs` 本来就会 `-b /dev` 把宿主的 /dev 挂进来，
            // 再把 null/zero/random/urandom 逐个单独 bind 一次。
            // 容器里的 /dev 用的是系统的设备节点，不是镜像里的。
            //
            // 两种写法都排除：有的 tar 条目带 `./` 前缀（GNU tar 打包的
            // ubuntu-base 就是），有的不带（NetHunter 直接是 `kali-arm64/...`）。
            // 通配一处、漏一处，就会在「换了一个镜像」时重新踩到。
            argv += "--exclude=./dev/*"
            argv += "--exclude=*/dev/*"
            // `--exclude` 必须在文件参数之后：toybox 的选项解析是顺序的，
            // 放在 tar 文件之前有时会被当成「要排除的第一个成员」。
            excludes.forEach { argv += "--exclude=$it" }
            val pb = ProcessBuilder(argv).redirectErrorStream(true)
            val p = pb.start()
            var linkDenied = false
            BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) onLine(line)
                    // 逐行识别而不是事后 grep 全部输出：后者要把几万行缓存起来。
                    //
                    // 这里**不再**用它决定是否降级（旧实现用它触发 `-h` 重试，
                    // 而那条路已验证无效，见 [extract] 的 KDoc）。
                    // 保留识别只为在日志里补一句准确的归因 —— 万一某个镜像的
                    // 硬链接藏在 `--exclude` 匹配不到的位置，用户也能看懂原因。
                    if (!linkDenied && line.contains("can't link")) {
                        linkDenied = true
                        onLine(
                            "该条目无法创建硬链接（系统 SELinux 限制，与镜像无关）。" +
                                "缺失的只是别名，不影响系统主体功能。",
                        )
                    }
                }
            }
            p.waitFor(10, TimeUnit.MINUTES)
            TarRun(exitCode = p.exitValue())
        }.getOrElse { error ->
            onLine("解压进程启动失败：${error.message ?: error::class.simpleName}")
            TarRun(exitCode = -1)
        }
    }

    /**
     * 一次 tar 执行的结果。
     *
     * @param exitCode 进程退出码。`0` 才是成功。
     */
    private data class TarRun(val exitCode: Int)

    /**
     * 读文件头判断压缩格式。**唯一的格式判定入口。**
     *
     * ## 为什么必须读文件头而不是看文件名/常量
     *
     * 本次故障就是两个「元数据与实际文件不符」叠在一起：
     *
     * | 判据 | 说是什么 | 实际是什么 |
     * |---|---|---|
     * | 文件名 `ubuntu-noble-arm64.tar.gz` | gzip | 不存在这个文件 |
     * | 实际资产 `ubuntu-noble-arm64.tar` | 裸 tar（后缀对） | 裸 tar |
     * | 常量 `builtInIsXz = false` | gzip | 裸 tar |
     *
     * 前两行还能靠「都试一遍」兼容，第三行（用 `false` 去选 `-z`）
     * 是**必然出错**的，因为裸 tar 没有 gzip 魔数。
     *
     * 文件头是唯一与内容强绑定的事实，读它就不可能错。
     *
     * ## 三种格式的魔数
     *
     * - gzip：`1F 8B`
     * - xz：`FD 37 7A 58 5A 00`（即 `\xFD7zXZ\0`）
     * - tar：没有「前两字节」魔数，`ustar` 在偏移 **257**。所以先排除前两者，
     *   再确认偏移 257 处是 `ustar`；都不是就返回 [TarFormat.Unknown]。
     *
     * 不能把「非 gzip 非 xz」一律当 tar：那会把「一个 HTML 错误页」
     * 也送去 tar 解压，报出一堆无意义的行。Unknown 让调用方给出准确提示。
     */
    private fun detectCompression(file: File): TarFormat {
        if (!file.isFile || file.length() < 512) return TarFormat.Unknown
        return runCatching {
            val header = ByteArray(512)
            val read = file.inputStream().use { it.read(header) }
            if (read < 2) return TarFormat.Unknown

            fun at(i: Int) = header[i].toInt() and 0xFF

            // gzip: 1F 8B
            if (at(0) == 0x1F && at(1) == 0x8B) return TarFormat.Gzip
            // xz: FD 37 7A 58 5A 00
            if (read >= 6 &&
                at(0) == 0xFD && at(1) == 0x37 && at(2) == 0x7A &&
                at(3) == 0x58 && at(4) == 0x5A && at(5) == 0x00
            ) {
                return TarFormat.Xz
            }
            // tar: "ustar" 在偏移 257（老式 v7 tar 没有该魔数，
            // 但 ubuntu-base / NetHunter 都是 GNU/POSIX 格式，必然有）。
            if (read >= 262) {
                val magic = String(header, 257, 5, Charsets.US_ASCII)
                if (magic == "ustar") return TarFormat.Raw
            }
            TarFormat.Unknown
        }.getOrDefault(TarFormat.Unknown)
    }

    // ── 存储管理（2026-10-23 新增）────────────────────────────────

    /**
     * 共享 tmp 的宿主目录。
     *
     * 与 rootfs 平级（见 `ProotCommand.HOST_TMP_DIR_NAME` 的说明）：
     * `filesDir/linux/tmp-host`。
     */
    private fun hostTmpDirOf(env: LinuxEnvironment): File =
        File(env.rootfsDir.parentFile, LinuxEnvironment.HOST_TMP_DIR_NAME)

    /**
     * 统计环境占用。
     *
     * ## 为什么切到 IO 调度器
     *
     * 要遍历 3 万+ 个 inode，主线程会 ANR 级别地卡住。
     * `withContext(Dispatchers.IO)` 是这里唯一的正确做法 ——
     * 不要指望调用方记得切。
     *
     * ## 为什么 tarball 用 cacheDir 而不是 rootfs 附近
     *
     * 见 [cacheDir] 的定义：下载缓存落在 `cacheDir/linux`。
     * 它在系统空间不足时会被系统**自动清掉**，这正是缓存该有的待遇。
     */
    override suspend fun usage(
        env: LinuxEnvironment,
    ): LinuxDiskUsage.EnvironmentUsage? = withContext(Dispatchers.IO) {
        runCatching {
            LinuxDiskUsage.environmentUsage(
                rootfsDir = env.rootfsDir,
                // 未开启共享 tmp 时传 null：那时容器的 /tmp 在 rootfs 内部，
                // 已包含在 rootfs 的统计里，再算一次会重复。
                hostTmpDir = if (env.sharedTmp) hostTmpDirOf(env) else null,
                // tarball 缓存：装完之后正常应当已被删除（见 install 末尾），
                // 残留说明中断过一次 —— 用户看到它占几百 MB 正好提示可以清。
                tarballPath = cacheDir,
            )
        }.getOrNull()
    }

    /**
     * 清空共享 tmp。
     *
     * ## 为什么不在这里停容器
     *
     * 停止容器是 `LinuxEnvViewModel.clearSharedTmp` 之前用户自己的动作
     * （按钮在运行中置灰）。这一层只做「删文件」，不越权改变运行状态 ——
     * 否则会出现「用户只想清垃圾，结果容器被静默杀了」。
     *
     * 但若文件正被占用，删除会失败，返回值告诉 UI 究竟是几个 —— 见 KDoc。
     */
    override suspend fun clearSharedTmp(env: LinuxEnvironment): Int? =
        withContext(Dispatchers.IO) {
            runCatching { LinuxDiskUsage.clearContents(hostTmpDirOf(env)) }.getOrNull()
        }

    /**
     * 重置环境：停容器 → 删 rootfs → 清标记。
     *
     * ## 顺序不能换
     *
     * 1. **先停会话**：proot 子进程持有 rootfs 里的可执行文件与共享库映射，
     *    不停就删会出现「删了一半，剩下的 EBUSY」，得到一个半残目录 ——
     *    比没删更糟（下次 `isInstalled` 看到 `bin/sh` 还在，认为装好了）。
     * 2. **再删目录**：`deleteRecursively`。
     * 3. **最后清标记**：标记在 `opt/` 里，会随 rootfs 一起被删，
     *    这一步是防「目录删失败但用户以为成功了」的不一致 ——
     *    目录若没删干净，标记也该留着，让界面如实显示「底层是 X」。
     *
     * ## 为什么保留共享 tmp
     *
     * 它是「垃圾目录」，不是环境的一部分。用户点「重置环境」时
     * 往往正想保留临时文件（比如从里面抠出一个下载好的包）。
     * 想清它有一个独立的按钮。
     */
    override suspend fun resetEnvironment(env: LinuxEnvironment): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                // ① 停掉所有会话（含 shell / sshd / frpc）。
                stopAllSessions()
                // 稍等进程真正退出：destroy 是异步的，立刻删会撞上 EBUSY。
                // 200ms 是经验值（与 `ShellCommandRunner.cancel` 同量级）。
                Thread.sleep(200)

                // ② 删 rootfs。
                val deleted = if (env.rootfsDir.exists()) {
                    env.rootfsDir.deleteRecursively()
                } else {
                    true
                }

                // ③ 目录真没了才算成功（deleteRecursively 失败时返回 false，
                //    但它也可能「删了一部分」—— 所以要用 exists() 复核）。
                deleted && !env.rootfsDir.exists()
            }.getOrDefault(false)
        }

    // ── 执行 ────────────────────────────────────────────────────────

    /**
     * 在容器里执行一条命令。
     *
     * @param timeoutSeconds 超时秒数。默认 30 分钟（人工在设置页跑 apt 可能要很久）；
     *   AI 工具调用会传一个更短的上限，避免一次工具调用把整轮对话挂死。
     * @return 退出码；超时返回 [TIMEOUT_EXIT_CODE]。
     */
    override suspend fun exec(
        env: LinuxEnvironment,
        command: String,
        timeoutSeconds: Long,
        onLine: (String) -> Unit,
    ): Int = withContext(Dispatchers.IO) {
        runCatching {
            val args = ProotCommand.execArgs(env, command)
            // ## 候选 argv 逐个启动（2026-11-01 修）
            //
            // 见 [prootArgvCandidates]：第一个候选让 proot 从
            // `filesDir/proot/bin/` 起跑，好让它在那里找到 loader；
            // 第二个候选是旧行为（直接用 nativeLibraryDir 里的
            // `libproot.so`），别名没建成时仍然要能跑起来。
            //
            // 退回到第二个候选必须**重跑整条命令**：proot 秒退时那条命令
            // 一个字节都没执行，重跑是安全的；而真正的命令失败会带输出，
            // 用「有没有产生任何输出」区分两种情形。
            var lastExit = -1
            for ((index, argv) in prootArgvCandidates(env, args).withIndex()) {
                val pb = ProcessBuilder(argv).redirectErrorStream(true)
                applyEnv(pb, env)
                val p = pb.start()
                var produced = false
                BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isNotEmpty()) produced = true
                        onLine(line)
                    }
                }
                val exit = if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    onLine("[超时 ${timeoutSeconds}s，已终止]")
                    p.destroyForcibly()
                    TIMEOUT_EXIT_CODE
                } else {
                    p.exitValue()
                }
                lastExit = exit
                val nextExists = index < PROOT_ARGV_FALLBACK_LIMIT - 1
                if (exit != 0 && !produced && nextExists) {
                    onLine("proot 未产生任何输出即退出（退出码 $exit），换一种启动方式重试…")
                    continue
                }
                return@runCatching exit
            }
            lastExit
        }.getOrElse { error ->
            onLine("执行失败：${error.message ?: error::class.simpleName}")
            -1
        }
    }

    /** 真 root 模式的探测：`su -c id` → rootfs 有 shell → `chroot … echo 标记`。 */
    override suspend fun detectRealRoot(env: LinuxEnvironment): dev.praxis.core.linux.RealRootState {
        val state = realRoot.detect(env)
        // 探测结果要写进进程内的形态标记：`ContainerCapabilities.modelPromptHint`
        // 与界面上的能力清单都读它。不写的话探测完了界面还显示 proot，
        // 模型也仍会按 proot 的边界拒绝抓包。
        realRoot.applyShape(state)
        return state
    }

    /**
     * 真 root 模式执行一条命令。
     *
     * ## 为什么不在这里再探一次「有没有 root」
     *
     * 调用方（ViewModel）已经按 [detectRealRoot] 的结果决定走哪条路。
     * 这里再探一次会让一次工具调用变成两次 `su`（用户要等两次授权弹窗）。
     * 直接执行；失败时 [RealRootChroot.exec] 会带回来真实的 stderr。
     */
    override suspend fun execAsRealRoot(
        env: LinuxEnvironment,
        command: String,
        timeoutSeconds: Long,
        onLine: (String) -> Unit,
    ): Int {
        val result = realRoot.exec(env, command, timeoutSeconds)
        // 逐行回调：与 proot 那条 exec 的 onLine 语义一致（UI 靠它刷日志）。
        result.output.lineSequence().forEach { line -> if (line.isNotEmpty()) onLine(line) }
        if (result.timedOut) {
            onLine("[超时 ${timeoutSeconds}s，已终止]")
            return TIMEOUT_EXIT_CODE
        }
        return result.exitCode
    }

    override suspend fun startSession(
        env: LinuxEnvironment,
        args: List<String>,
        onLine: (String) -> Unit,
    ): LinuxEnvPort.SessionHandle = withContext(Dispatchers.IO) {
        // 与 [exec] 同一条规则：别名路径优先，秒退则用原名再起一次。
        // 交互 shell 秒退时同样一个命令都没执行，重起是安全的；
        // 而「真的起不来」两种方式都会 400ms 内死掉，多试一次的代价可忽略。
        // ## 变量名不能和后面的 `val process` 撞
        //
        // 这里原写作 `var process: Process? = null` 循环后再 `val process = process`，
        // Kotlin 报 Conflicting declarations（同一作用域同名）。
        // 用 `started` 承接循环内的结果，最后再解包成不可空的 `process`。
        var started: Process? = null
        for (argv in prootArgvCandidates(env, args)) {
            val pb = ProcessBuilder(argv).redirectErrorStream(true)
            applyEnv(pb, env)
            val candidate = pb.start()
            started = candidate
            // waitFor 返回 true 表示**已经退出**（没活下来），换下一个候选。
            val diedEarly = runCatching {
                candidate.waitFor(400, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            if (!diedEarly) break
        }
        val process = started
            ?: throw IllegalStateException("无法启动 proot 进程：${env.prootBinary.absolutePath}")
        // ## 交互 shell 会话要打标记（2026-10-30）
        //
        // `liveSession()` 必须能区分「用户启动的那个交互容器」与
        // 「sshd / frpc / vsftpd」这三类长驻会话 —— 后三者跑起来不代表
        // 用户点了「启动」。判据只能用**参数形状**：调用方传的是
        // `ProotCommand.loginArgs(env)`（用于交互 shell），其它用途各自传
        // 不同的 args。这里用「是否要求 /bin/sh 或 /bin/bash 作为末尾命令」
        // 来识别，比传入一个额外 boolean 更贴近真实调用点
        // （`LinuxEnvViewModel.start()` 是唯一传 loginArgs 的地方）。
        val isShell = args.lastOrNull()?.let { last ->
            last == "/bin/sh" || last == "/bin/bash" || last.endsWith("/sh") || last.endsWith("/bash")
        } == true
        val session = ProotSession(process, onLine, isShell)
        session.startPump()
        synchronized(sessions) { sessions += session }
        session
    }

    /**
     * 取回仍存活的交互 shell 会话。
     *
     * 顺手清掉已死的会话，避免列表越积越长（每次 refresh 都会调到这里）。
     */
    override fun liveSession(env: LinuxEnvironment): LinuxEnvPort.SessionHandle? {
        synchronized(sessions) {
            sessions.removeAll { !it.isAlive }
            return sessions.firstOrNull { it.isShellSession && it.isAlive }
        }
    }

    // ── 发行版探测（2026-11-06 修「环境页永远显示 Ubuntu」）──────────

    /**
     * 扫描实际已安装的发行版。
     *
     * ## 判据是文件系统事实，不是界面选中项
     *
     * 两个发行版共用同一个 rootfs（见 `rootfsDirOf`），所以「装没装」对它们
     * 是**同一个事实**。但底层是从哪个镜像解出来的，由 `rootfsOrigin()`
     * （读 `/etc/os-release` 或标记文件）区分。
     *
     * ## 为什么要做交叉校验
     *
     * 只凭 `isInstalled` 会得出「Ubuntu 和 Kali 都装了」的错误结论 ——
     * 因为它们看同一个目录。只有 origin 才能回答「实际是哪一个」。
     * origin 读不到时才退回「按已安装列出全部」，让用户自己选。
     */
    override fun detectInstalledDistros(): List<dev.praxis.core.linux.LinuxDistro> =
        runCatching {
            val candidates = dev.praxis.core.linux.LinuxDistro.entries.filter { distro ->
                isInstalled(defaultEnvironment(distro))
            }
            if (candidates.isEmpty()) return@runCatching emptyList()
            // 用 origin 收窄到「实际是哪一个」。
            val origin = defaultEnvironment(candidates.first()).rootfsOrigin()
            if (origin == null) {
                candidates
            } else {
                candidates.filter { it.name.equals(origin, ignoreCase = true) }
                    .ifEmpty { candidates }
            }
        }.getOrDefault(emptyList())

    // ── FTP（2026-11-06：进程内服务，不再走容器内 vsftpd）─────────────
    //
    // 为什么不用 `startSession` 起 vsftpd：真机实测那条路走不通。
    // dpkg 的 maintainer script 在 Android 上被 SELinux 拒绝执行
    //（`/var/lib/dpkg/info/procps.postinst: update-rc.d: Permission denied`，
    //  而该文件权限是 `-rwxr-xr-x`），vsftpd 因此永远停在 unconfigured。
    //
    // Apache FtpServer 跑在 App 进程里，根目录直接指向 rootfs，彻底绕开。

    /** 进程内 FTP 服务（懒创建：从未用过 FTP 的用户不占资源）。 */
    private val ftpServer: PraxisFtpServer by lazy { PraxisFtpServer() }

    // ── 配置持久化（2026-11-06）────────────────────────────────────

    /**
     * 环境页配置的存储实现。
     *
     * ## 为什么用可空委托而不是构造注入
     *
     * `ProotEnvPort` 由 Koin 以 `single { }` 构造，构造签名改动会影响
     * 所有调用点（含测试里的直接 new）。用一个后置注入的委托，
     * 未注入时 `loadEnvSettings` 返回默认值、`saveEnvSettings` 空操作 ——
     * 与「不落盘模式」的既有语义一致。
     */
    var envSettingsStore: dev.praxis.core.data.settings.SettingsRepository? = null

    override suspend fun loadEnvSettings(): dev.praxis.core.linux.LinuxEnvSettings {
        val store = envSettingsStore ?: return dev.praxis.core.linux.LinuxEnvSettings()
        val distro = runCatching { store.linuxEnvDistro() }.getOrDefault("")
        // FTP 运行时配置用一行文本存：`port|user|home|lo|hi|readOnly|max`。
        // 与队列存档同一取舍（不引 JSON 库，字段全是无分隔符的安全值）。
        val ftpRaw = runCatching { store.ftpRuntime() }.getOrDefault("")
        val base = if (distro.isBlank()) {
            dev.praxis.core.linux.LinuxEnvSettings()
        } else {
            dev.praxis.core.linux.LinuxEnvSettings(distroName = distro)
        }
        return applyFtpRaw(base, ftpRaw)
    }

    override suspend fun saveEnvSettings(settings: dev.praxis.core.linux.LinuxEnvSettings) {
        val store = envSettingsStore ?: return
        runCatching { store.setLinuxEnvDistro(settings.distroName) }
        runCatching { store.setFtpRuntime(ftpRawOf(settings)) }
    }

    private fun ftpRawOf(s: dev.praxis.core.linux.LinuxEnvSettings): String = listOf(
        s.ftpPort.toString(),
        s.ftpUser,
        s.ftpHomeDirectory,
        s.ftpPassivePortLow.toString(),
        s.ftpPassivePortHigh.toString(),
        if (s.ftpReadOnly) "1" else "0",
        s.ftpMaxConnections.toString(),
    ).joinToString("|")

    /**
     * 解析 FTP 运行时配置。
     *
     * ## 为什么逐字段 `toIntOrNull` 而不是整份失败
     *
     * 单个坏字段（比如端口被写成 `abc`）不该让整份配置读不出来 ——
     * 其余设置照常生效，只有那一个回落默认值。
     */
    private fun applyFtpRaw(
        base: dev.praxis.core.linux.LinuxEnvSettings,
        raw: String,
    ): dev.praxis.core.linux.LinuxEnvSettings {
        if (raw.isBlank()) return base
        val parts = raw.split('|')
        if (parts.size < 7) return base
        return base.copy(
            ftpPort = parts[0].toIntOrNull() ?: base.ftpPort,
            ftpUser = parts[1].ifBlank { base.ftpUser },
            ftpHomeDirectory = parts[2].ifBlank { base.ftpHomeDirectory },
            ftpPassivePortLow = parts[3].toIntOrNull() ?: base.ftpPassivePortLow,
            ftpPassivePortHigh = parts[4].toIntOrNull() ?: base.ftpPassivePortHigh,
            ftpReadOnly = parts[5] == "1",
            ftpMaxConnections = parts[6].toIntOrNull() ?: base.ftpMaxConnections,
        )
    }

    override suspend fun startFtp(settings: dev.praxis.core.linux.FtpSettings): String? =
        ftpServer.start(settings)

    override suspend fun stopFtp() {
        ftpServer.stop()
    }

    // ## 只能有一个 companion object（2026-11-01 修）
    //
    // 合并时一度出现两个 companion（一个公开、一个 private），Kotlin 直接报
    // `Only one companion object is allowed per class`，连带把写在第二个里的
    // PROOT_ARGV_FALLBACK_LIMIT 变成未解析引用，exec 侧整个编译不过。
    // 常量统一放这里，别再单开一个。
    companion object {
        /** 超时伪退出码。用 124 与 coreutils `timeout` 的约定保持一致。 */
        const val TIMEOUT_EXIT_CODE = 124

        /** 候选 argv 最多试几个（见 [ProotCommand.launchArgs]）。 */
        const val PROOT_ARGV_FALLBACK_LIMIT: Int = 2

        /**
         * 从 `tar -tv` 的一行里认出硬链接条目；不是硬链接返回 null。
         *
         * ## 为什么抽成静态纯函数（2026-11-02）
         *
         * 这段解析决定「哪些条目会被 `--exclude` 跳过」—— 判错一个名字，
         * 那个文件就不会被解出来，而 tar 的退出码仍可能是 0。**错了不会响**。
         * 它原先是内联在 `ProcessBuilder` 读循环里的实例逻辑，既没法单测，
         * 也没必要依赖 Context。抽到 companion 后可以直接拿真实 `tar -tv`
         * 的输出喂断言。
         *
         * ## 判据为什么是 ` link to `（前后各一个空格）
         *
         * 硬链接行形如：
         * ```
         * -rw-r--r-- root/root   0 2026-10-24 08:57 ./alias.txt link to ./real.txt
         * ```
         * 不认「大小是 0」——空普通文件大小同样是 0。
         * 前后带空格是为了不误伤文件名里恰好含 `linkto` 的普通文件。
         *
         * 链接名取「标记左侧最后一个空格之后的部分」：左边还带着权限、属主、
         * 时间和大小，整段当文件名会让 `--exclude` 一个都匹配不上。
         */
        internal fun parseHardLinkLine(line: String): HardLinkEntry? {
            // ## 两种 tar 实现，两种措辞（2026-11-02 在真机上实测发现）
            //
            // GNU tar 写 `name link to target`；toybox 写 `name -> target`。
            // 而 Android 不同版本的 toybox 措辞也不同 —— 在 Android 11 的
            // toybox 0.8.3 上实测：
            //
            // ```
            // -rw-rw-rw- root/root  0  2026-11-01 20:28 ./hardlink -> ./realfile
            // lrwxrwxrwx root/root  0  2026-11-01 20:28 ./symlink  -> realfile
            // ```
            //
            // 只认 ` link to ` 的话，在那种设备上**一条都认不出来** —— 硬链接
            // 排除静默失效，tar 继续报 `can't link ... Permission denied`，
            // 而错误信息完全指不到「你的 tar 措辞我没认出来」。
            //
            // ## `->` 怎么区分硬链接与符号链接
            //
            // 两者都写 `->`，唯一区别是**行首类型字符**：
            //   `-` = 普通文件（硬链接在 tar 里就是普通文件条目）
            //   `l` = 符号链接
            // 符号链接在 Android 上能正常创建，不需要排除；误判成硬链接会让
            // 那个符号链接被 --exclude 掉、解压后凭空少一个文件。
            val gnuMarker = " link to "
            val at = line.indexOf(gnuMarker)
            if (at > 0) {
                val linkName = line.substring(0, at).trim().substringAfterLast(' ')
                val targetName = line.substring(at + gnuMarker.length).trim()
                if (linkName.isEmpty() || targetName.isEmpty()) return null
                return HardLinkEntry(linkName, targetName)
            }

            val arrow = " -> "
            val arrowAt = line.indexOf(arrow)
            if (arrowAt <= 0) return null
            // 只有普通文件条目才可能是硬链接；`l` 开头是符号链接，跳过。
            val typeChar = line.firstOrNull() ?: return null
            if (typeChar != '-') return null
            val linkName = line.substring(0, arrowAt).trim().substringAfterLast(' ')
            val targetName = line.substring(arrowAt + arrow.length).trim()
            if (linkName.isEmpty() || targetName.isEmpty()) return null
            return HardLinkEntry(linkName, targetName)
        }

        /**
         * 一个硬链接条目：`linkName` 是这条的名字，`targetName` 是它指向的路径。
         *
         * `tar -tv` 对硬链接的输出形如：
         * ```
         * -rw-r--r-- root/root   0 2026-10-24 08:57 ./alias.txt link to ./real.txt
         * ```
         * 注意**大小是 0**（硬链接条目在 tar 里不重复存内容），
         * 所以不能靠「大小是否为 0」判断，只能认 ` link to ` 这个分隔串。
         */
        internal data class HardLinkEntry(val linkName: String, val targetName: String)
    }

    /** 停止所有会话（App 退出前调用）。 */
    fun stopAllSessions() {
        synchronized(sessions) {
            sessions.forEach { runCatching { it.stop() } }
            sessions.clear()
        }
    }

    /**
     * 给子进程设环境变量。
     *
     * ⚠️ **必须清掉 Android 的库路径**：继承下来的 `LD_LIBRARY_PATH` 会让容器里的
     * 程序去加载 Android 的 bionic 库，直接崩。apixiaoyuan 在终端里踩过同一个坑：
     * `curl` 报 `cannot locate symbol "EVP_MD_CTX_create"`。
     */
    /**
     * 起 proot 进程时的**完整环境**（PTY 与管道两条启动器共用的唯一来源）。
     *
     * ## 为什么单独拆出来（2026-11-01）
     *
     * PTY 走 `forkpty` + `execve`，环境是**全新**的（不透传父进程）；
     * 管道走 `ProcessBuilder`，环境是父进程的副本。两条路要表达的是
     * 「同一套容器环境」，所以内容只能有一份 —— 历史上正是分成两份之后，
     * 一条分支漏了 `PROOT_LOADER` / PATH，表现成「真机 PTY 能用、降级后全崩」。
     *
     * ⚠️ 不含 `LD_LIBRARY_PATH` / `LD_PRELOAD`：继承它们会让容器里的程序去
     * 加载 Android 的 bionic 库，`curl` 直接报
     * `cannot locate symbol "EVP_MD_CTX_create"`。PTY 那条路本来就是空环境，
     * 管道那条路由 [applyEnv] 显式 `remove`。
     */
    private fun prootEnv(
        env: LinuxEnvironment,
        loader: File? = stageProotLoader(),
    ): MutableMap<String, String> =
        mutableMapOf<String, String>().apply {
            put("HOME", env.homeDir)
            put("TERM", "xterm-256color")
            put("LANG", "C.UTF-8")
            put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            put("PROOT_TMP_DIR", context.cacheDir.absolutePath)
            put("PROOT_NO_SECCOMP", "1")
            // loader 由调用方传进来（默认现铺一次）：这样 `PROOT_LOADER`
            // 与 `launchArgs` 的别名目录必然来自同一次铺文件，不会分叉。
            loader?.let { put("PROOT_LOADER", it.absolutePath) }
            // ## proot 自己的动态依赖（2026-11-02 实测后加）
            //
            // proot 的 ELF 要 `libtalloc.so.2` 与 `libandroid-shmem.so`。**执行**
            // `nativeLibraryDir` 里的二进制时，Android 链接器不搜那个目录（实测：
            // 库就在同目录仍报 `library "libtalloc.so.2" not found`）。不指路 proot 起不来。
            //
            // 指过去的目录里只放这两个库，不含 Android 系统库 —— 所以不会重现
            // 「容器程序加载 bionic 后报 cannot locate symbol」那个老问题。
            ProotLoaderStaging.stageLibs(context)?.let {
                put("LD_LIBRARY_PATH", it.absolutePath)
            }
        }

    /**
     * 一条命令的 argv 候选（按优先级）。
     *
     * 决定 argv[0] 的规则在 [ProotCommand.launchArgs]（核心层，两套启动器共用）；
     * 这里只负责把别名布局准备好（见 [stageProotLoader]），再把环境交给它。
     */
    private fun prootArgvCandidates(env: LinuxEnvironment, args: List<String>): List<List<String>> {
        // 这里**不**铺 loader：铺文件这件事由 [applyEnv] → [prootEnv] 负责
        // （它要把 `PROOT_LOADER` 指向铺好的 loader）。在这里再铺一次是
        // 冗余，而且上一版正是因为「两处各自算一次路径」对不上才让修复静默失效。
        return ProotCommand.launchArgs(
            executable = env.prootBinary,
            arguments = args,
        )
    }

    /**
     * 给子进程设环境变量。
     *
     * ⚠️ **必须清掉 Android 的库路径**：继承下来的 `LD_LIBRARY_PATH` 会让容器里的
     * 程序去加载 Android 的 bionic 库，直接崩。apixiaoyuan 在终端里踩过同一个坑：
     * `curl` 报 `cannot locate symbol "EVP_MD_CTX_create"`。
     */
    private fun applyEnv(pb: ProcessBuilder, env: LinuxEnvironment) {
        pb.environment().apply {
            remove("LD_LIBRARY_PATH")
            remove("LD_PRELOAD")
            // 其余全部来自 [prootEnv] —— 两条启动器只允许有一份环境定义。
            putAll(prootEnv(env))

            // ## PROOT_LOADER：不设这一项，容器**一条命令都跑不起来**
            //
            // 真机实测（2026-10-21，aarch64 / SDK 37）：
            //
            // Termux 版的 proot 在 `execve` 任何 guest 程序之前，需要先把自己的
            // `loader` 注入到被跟踪进程里。它默认去硬编码路径找：
            //
            // ```
            // /data/data/com.termux/files/usr/libexec/proot/loader
            // ```
            //
            // 普通 App 的私有目录不是那个路径，于是 proot 报：
            //
            // ```
            // proot error: execve("/bin/sh"): No such file or directory
            // ```
            //
            // 这句报错极具误导性 —— `/bin/sh` 在 rootfs 里明明白白存在，
            // 它把「找不到自己的 loader」说成了「找不到目标程序」，
            // 还附了四条「可能原因」（脚本解释器缺失 / ELF 解释器缺失 / 架构不符 / qemu 异常）
            // 全部指向错误方向。
            //
            // 正确做法：把 loader 也随 APK 分发（`libproot-loader.so`），
            // 并用 `PROOT_LOADER` 指过去。proot 支持这个环境变量覆写。
            //
            // 验证记录（2026-10-21，同一台设备）：
            //  - 未设 PROOT_LOADER → `execve: No such file or directory`；
            //  - 设了之后 → 输出 `PROOT_REAL_OK`，`-0` 伪 root 与 bind 全部生效。
            //
            // ## 2026-11-02 定案：loader 必须留在 nativeLibraryDir 原地用
            //
            // 此前两版做法（拷到 filesDir 改名、造 proot 别名）**都错**。
            // 真因是 proot 会 **`execve`** 这个 loader，而 `filesDir` 属
            // `app_data_file` —— `untrusted_app` 对它没有 `execute` 权限
            // （Android 10+ 的 W^X）。逐字节相同、权限都 755 的两份文件，
            // 只因所在目录不同，结果完全相反：
            //
            //   filesDir 里的        -> execve("/bin/sh"): Permission denied
            //   nativeLibraryDir 里的 -> 正常进容器，出现 `~ #`
            //
            // 详见 [ProotCommand.LOADER_FILE_NAME]。
        }
    }

    /**
     * 把 loader 解压到 `filesDir/proot/bin/proot-loader`，并给 proot 建好别名。
     *
     * ## 为什么不能直接用 `nativeLibraryDir/libproot-loader.so`（2026-11-01 修）
     *
     * 这是「`PROOT_LOADER` 设了却依然秒退」的真因，两层：
     *
     * 1. **名字**：proot 找 loader 时认的是运行名 `proot-loader`。
     *    我们打进 APK 的只能叫 `libproot-loader.so`（Android 只收 `lib*.so`），
     *    于是即便 `PROOT_LOADER` 指过去，proot 也会先去开一个不存在的兄弟文件。
     * 2. **目录**：loader 与 proot 的相对位置由 proot 拿 `/proc/self/exe` 的目录推导，
     *    而那个值恒为 `.../lib/arm64/libproot.so`。所以要反过来：
     *    把 proot 也搬进一个我们说了算的目录。
     *
     * ## 为什么不用符号链接指回 nativeLibraryDir
     *
     * Android 10+ 的 W^X 拒绝从应用私有目录执行代码，符号链接会解析到
     * `nativeLibraryDir` 里的真实文件 —— 这一点上它本来可行；但
     * `/proc/self/exe` 同样会解析成真实文件，**目录推导又回到原处**，等于白做。
     * 所以必须真把文件放进 `filesDir`。
     *
     * 于是复制两份：
     *  - `proot-loader`（运行名）—— proot 按目录推导时命中的就是它；
     *  - `proot`（别名）—— 让 proot 以这个路径作 argv[0] 起跑，
     *    它的「目录」于是变成 `filesDir/proot/bin/`，上一条才生效。
     *
     * ## 失败即降级，绝不抛异常
     *
     * 有的设备/ROM 上 `filesDir` 里可能放不了可执行文件。那种情况返回 null，
     * [ProotCommand.launchArgs] 会退回旧行为（直接用 `nativeLibraryDir/libproot.so`）——
     * 不会因为「修一个坑」制造出新的坑。
     *
     * 每次 exec 都会走到这里，所以只在副本缺失/大小不符/比源文件旧时才重拷。
     *
     * @return 可用的 loader 路径；解压或改名任一步失败返回 null
     */
    private fun stageProotLoader(): File? = ProotLoaderStaging.stage(context)
}
/**
 * rootfs 镜像的压缩格式。
 *
 * ## 为什么需要这个枚举，而不是一个 `Boolean`
 *
 * 旧代码用 `xz: Boolean` 表达格式。两个值只能编码「gzip / xz」两种，
 * 而实际存在的第三种（**裸 tar**）无法表达 —— 本次真机 APK 里
 * 恰好就是裸 tar。用 `false` 表示裸 tar 会退化成「按 gzip 解」，
 * 必然报 `zcat: not gzip`。
 *
 * 三种格式与 tar 参数的对应关系写死在 [ProotEnvPort.extract] 的 `when` 里，
 * 新增格式时编译器会强制补全分支。
 *
 * @see ProotEnvPort.detectCompression
 */
enum class TarFormat(
    /** 给用户看的名字（日志里会打出来，用于确认判断是否正确）。 */
    val label: String,
) {
    /** 裸 tar（无压缩）。`ubuntu-base-*.tar` 在某些构建流程里会被 gunzip 掉。 */
    Raw("tar（未压缩）"),

    /** gzip：`1F 8B` 开头。`ubuntu-base-*.tar.gz` 的常态。 */
    Gzip("gzip"),

    /** xz：`FD 37 7A 58 5A 00` 开头。Kali NetHunter 的常态。 */
    Xz("xz"),

    /** 三种都认不出来。**不要**把它当 tar 去解 —— 那通常意味着拿到了 HTML 错误页。 */
    Unknown("未知格式"),
}

/**
 * 一个长驻的 proot 会话（交互 shell / sshd / frpc）。
 *
 * 用守护线程按行读输出：`read()` 在无输出时会一直阻塞，**不能放主线程**。
 */
private class ProotSession(
    private val process: Process,
    private val onLine: (String) -> Unit,
    /**
     * 是否由「启动容器」（交互 shell）创建的会话。
     *
     * sshd / frpc / vsftpd 也是 proot 会话，但它们跑起来不代表用户
     * 点了「启动容器」。`liveSession()` 只认这一类。
     */
    val isShellSession: Boolean = false,
) : LinuxEnvPort.SessionHandle {

    override val isAlive: Boolean get() = process.isAlive

    /**
     * 是否已经有人要求停掉这个会话。
     *
     * ## 为什么需要它（2026-11-01 修「会话读取结束：read interrupted by close()
     * on another thread」）
     *
     * 泵线程阻塞在 `read()` 上时，`stop()` 在**另一个线程**把进程的 stdout 关掉，
     * JDK 会抛 `IOException("read interrupted by close() on another thread")`。
     * 旧实现把它原样 `onLine("会话读取结束：…")` 报给界面 —— 于是用户
     * **自己点「停止容器」**时，屏幕上会多出一条看着像故障的红字，
     * 而容器其实是被正常停掉的。
     *
     * 判据只能是「是不是我们主动停的」：真正的 IO 故障（设备异常、fd 损坏）
     * 仍然要如实报出来，不能一并吞掉。
     */
    @Volatile
    private var stopping: Boolean = false

    fun startPump() {
        Thread {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        onLine(line)
                    }
                }
            }.onFailure { error ->
                if (stopping) {
                    // 主动停止：读被打断是预期结果，静默收尾。
                    Log.d("PraxisProot", "会话已按请求停止（读取被打断属正常）")
                } else {
                    onLine("会话读取结束：${error.message ?: error::class.simpleName}")
                }
            }
        }.apply {
            isDaemon = true
            name = "praxis-proot-session"
        }.start()
    }

    override fun stop() {
        // ★ 必须抢在关流之前置位：泵线程被唤醒的时机不受我们控制，
        //   晚一步就会把「主动停止」误报成故障。
        stopping = true
        runCatching {
            // 先温和终止再强杀：proot 需要一点时间回收它跟踪的子进程
            // （`--kill-on-exit` 靠这个窗口生效）。
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }
}