package dev.praxis.feature.settings.env

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.praxis.core.linux.FrpConfig
import dev.praxis.core.linux.FrpScript
import dev.praxis.core.linux.FtpSettings
import dev.praxis.core.linux.LinuxDiskUsage
import dev.praxis.core.linux.LinuxDistro
import dev.praxis.core.linux.LinuxEnvironment
import dev.praxis.core.linux.ProotCommand
import dev.praxis.core.linux.SshConfig
import dev.praxis.core.linux.SshdScript
import dev.praxis.core.linux.UbuntuMirror
import dev.praxis.core.linux.UbuntuRelease
import dev.praxis.core.model.linux.buildPackageInstallScript
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Linux 环境页的状态。
 *
 * ## `release` / `mirror` 为什么不设为可空
 *
 * 一开始想让「还没装」用 `null` 表达，但那会让 Spinner 的「当前选中项」也变成
 * 可选处理，等于在两个地方处理同一个「未决定」。现在改成：**始终有值**
 * （默认 Noble / Tsinghua），「装没装」只由 [installed] 表示。
 *
 * 这样 UI 只有一个判断依据（`installed`），不会出现「release 有值但没装」
 * 这种自相矛盾的中间态。
 */
data class LinuxEnvUiState(
    /** proot 是否可用（nativeLibraryDir 里有 libproot.so）。 */
    val prootAvailable: Boolean = false,
    /** rootfs 是否已解压。 */
    val installed: Boolean = false,
    /** 容器是否在运行（有一个活着的 proot 会话）。 */
    val running: Boolean = false,
    /** 有长任务在进行（下载 / 解压 / apt）。 */
    val busy: Boolean = false,
    /**
     * 选中的发行版。
     *
     * 与 [release] 不同：Kali 没有 LTS 版本概念（只有 rolling），
     * 所以它是**独立维度**而不是 release 的一个取值。
     */
    val distro: LinuxDistro = LinuxDistro.Ubuntu,

    /**
     * 除当前选中之外、**实际也已安装**的发行版。
     *
     * 界面用它说明「还装了别的」，而不是让用户以为设备上只有这一个环境。
     */
    val installedOthers: List<LinuxDistro> = emptyList(),
    val release: UbuntuRelease = UbuntuRelease.Noble,
    val mirror: UbuntuMirror = UbuntuMirror.Tsinghua,
    /** 最近一行输出（给用户一个进度感，不放整块终端）。 */
    val lastLine: String? = null,

    /**
     * 完整日志（环形缓冲，最多 [LOG_CAPACITY] 条）。
     *
     * ## 为什么不再只有 lastLine
     *
     * 装环境失败时，**原因往往在上一行**就已经滚掉了。只显示最后一行
     * 等于「告诉用户某一步失败了，但不告诉他为什么」。
     */
    val logLines: List<String> = emptyList(),

    /** 日志版本号（每次新增自增），供 UI 判断「要不要滚动到底」。 */
    val logVersion: Int = 0,
    /** 一句话状态摘要。 */
    val summary: String = "尚未安装 Linux 环境。",
    val sshEnabled: Boolean = false,
    val sshConfig: SshConfig = SshConfig(),
    val frpEnabled: Boolean = false,
    val frpConfig: FrpConfig = FrpConfig(),
    /**
     * FTP 是否在运行。
     *
     * 与 [sshEnabled] / [frpEnabled] 平级：三者都是「容器内某服务是否在跑」，
     * 生命周期都由本 ViewModel 管（容器停 → 三者一起停）。
     */
    val ftpEnabled: Boolean = false,
    val ftpConfig: FtpSettings = FtpSettings(),
    /**
     * 共享 rootfs **最初**是从哪个发行版解出来的（`"ubuntu"` / `"kali"`）。
     *
     * ## 为什么界面必须知道这个
     *
     * 2026-10-22 起两个发行版**共用同一份 rootfs**（见
     * `LinuxEnvironment.SHARED_ROOTFS_DIR_NAME`）。于是「用户选了 Kali」
     * 与「底层真的是 Kali」不再是同一件事：
     *
     * | [distro]（选中） | [rootfsOrigin]（实际底层） | 真实含义 |
     * |---|---|---|
     * | Kali | `kali` | 真 Kali 环境，切源即可 |
     * | Kali | `ubuntu` | **Ubuntu base + Kali 源**，不是真 Kali |
     * | Ubuntu | `kali` | Kali 环境 + Ubuntu 源 |
     *
     * 不显示这一行的话，用户选 Kali、看到「已安装」、进去发现
     * `/etc/os-release` 写着 Ubuntu —— 会认定是 bug。
     * 如实说明「底层是 Ubuntu base，切 Kali 只换源不重装」才是诚实的做法。
     *
     * null 表示未安装或标记缺失（老版本装的没有这个标记）。
     */
    val rootfsOrigin: String? = null,
    /**
     * 共享 rootfs 的 `/etc/apt` 当前指向哪个发行版的仓库（`"ubuntu"` / `"kali"`）。
     *
     * ## 为什么它必须与 [rootfsOrigin] 分开存
     *
     * 两者描述不同的事实，且会**各自独立变化**：
     *
     * ```
     * 从 Ubuntu 镜像装  → origin=ubuntu, sources=ubuntu
     * 切到 Kali 源      → origin=ubuntu, sources=kali    ← 底层仍是 Ubuntu base
     * 重新装 Kali 镜像  → origin=kali,   sources=kali
     * 再从 Kali 切回 Ubuntu 源 → origin=kali, sources=ubuntu
     * ```
     *
     * 只有 origin 的话，「Kali origin + 已切回 Ubuntu 源」会算成
     * 「与选中一致」，于是「应用 Ubuntu 的软件源」按钮不出现 ——
     * 用户卡在 Kali 源上却以为自己已经切回来了。
     *
     * null 表示还没换过源（刚装完）或老版本升级上来（没有这个标记）。
     */
    val activeSources: String? = null,

    // ── 存储管理（2026-10-23 新增，对齐 Operit 的 storage_management_title）──

    /**
     * 磁盘占用快照。`null` = 还没统计过（首帧 / 统计中）。
     *
     * ## 为什么用可空而不是零值
     *
     * 「还没统计」与「统计出来是 0 字节」是**两件完全不同的事**：
     * 前者该显示「统计中…」，后者该显示「0 B」。
     * 用 0 兼表两态会让用户看到「0 B」然后以为环境是空的。
     *
     * 统计要遍历几十万个文件（rootfs 解压后有 3 万+ 个 inode），
     * 在低端机上可能要一两秒 —— 必须有这个「未就绪」态。
     */
    val usage: LinuxDiskUsage.EnvironmentUsage? = null,

    /** 是否正在统计占用（按钮要显示转圈并禁用）。 */
    val calculatingUsage: Boolean = false,

    /**
     * 共享 tmp 是否开启（对齐 Operit 的 `shared_tmp_title`）。
     *
     * ## 为什么它是 proot 启动参数的一部分，改它必须重启容器
     *
     * 见 `LinuxEnvironment.sharedTmp` 的 KDoc。UI 上表现为：
     * 容器在跑时改这个开关 → 立刻标一个「需重启生效」的提示，
     * 而不是让用户以为改完就生效了却看不到变化。
     */
    val sharedTmp: Boolean = false,
    /**
     * 是否把手机共享存储（`/storage/emulated/0`）挂进容器到 `/sdcard`。
     *
     * 与 [sharedTmp] 同一条数据流：唯一真源是 DataStore，ViewModel 只是镜像。
     */
    val mountSdcard: Boolean = false,
    /**
     * 真 root 模式（内核级 chroot）的探测结果。
     *
     * ## 为什么初值是 `NoRoot` 而不是 `null`
     *
     * 界面要显示「能不能开真 root 模式」。用 `null` 表示「还没探过」会多出
     * 第三种渲染状态（探测中 / 不可用 / 可用），而实际上「还没探」与
     * 「不可用」给用户的信息是一样的：**现在别指望它**。探测是按钮触发的，
     * 探完再翻。
     */
    val realRoot: dev.praxis.core.linux.RealRootState = dev.praxis.core.linux.RealRootState.NoRoot,
    /** 是否正在探测（按钮要禁用并显示转圈）。 */
    val detectingRealRoot: Boolean = false,
    /**
     * 用户是否启用了真 root 模式。
     *
     * ## 为什么它必须独立于 [realRoot]
     *
     * `realRoot` 是**事实**（设备能不能），这个是**意愿**（用户开没开）。
     * 合在一起的话，用户关掉开关后下一次探测成功会把它自动打开 ——
     * 那等于绕过了用户的决定。
     */
    val useRealRoot: Boolean = false,
) {
    /** 是否该禁止「安装」按钮。 */
    val canInstall: Boolean get() = prootAvailable && !busy
    /**
     * 真 root 模式当前是否**真正生效**。
     *
     * 三个条件都要满足：用户开了、设备探明可用。只看 [useRealRoot] 会让
     * 界面对「开了但不可用」显示成生效 —— 用户以为能抓包，一跑就被拒。
     */
    val realRootActive: Boolean
        get() = useRealRoot && realRoot == dev.praxis.core.linux.RealRootState.Available

    /**
     * 选中的发行版是否**已经是**共享 rootfs 的当前软件源。
     *
     * ## origin 与 sources 是两件事，必须分清
     *
     * | | 含义 | 会不会变 |
     * |---|---|---|
     * | [rootfsOrigin] | 底层文件系统最初从哪个镜像解出来 | **不变**（只有重装才改） |
     * | [activeSources] | `/etc/apt` 当前指向哪个发行版的仓库 | 换源就变 |
     *
     * 本属性判的是后者。用前者代替会在「Kali origin + 已切到 Kali 源」
     * 时算出正确结果，但在「Kali origin + 用户切回 Ubuntu 源」时
     * 仍然说「一致」—— 于是按钮不出现，用户无法切回去。
     *
     * 取不到 [activeSources]（刚装完还没换过源、或老版本升级上来）时
     * 退回比较 [rootfsOrigin]：装完时的源就是安装镜像对应的那套，等价。
     */
    val sourcesMatchSelection: Boolean
        get() {
            val active = activeSources
            if (active != null) return active.equals(distro.name, ignoreCase = true)
            val origin = rootfsOrigin ?: return false
            return origin.equals(distro.name, ignoreCase = true)
        }
}

/**
 * Linux 环境的执行端口。
 *
 * ## 与 `CommandRunner`（feature:terminal）同一套思路
 *
 * 端口在里、实现在外。`feature:settings` 是纯 UI + 状态机，不能碰 `ProcessBuilder`
 * 与 `Context`；真正怎么拉起 proot、怎么解压 tar、怎么下载由 `:app` 实现。
 *
 * 这样做的直接好处：本 ViewModel 可以**纯 JVM 单测**（给一个假端口即可），
 * 而 proot 那套只有真机才能验的东西集中在 `:app` 的一个类里。
 */
interface LinuxEnvPort {

    /** proot 二进制是否就绪。 */
    fun isProotAvailable(): Boolean

    /**
     * 当前的默认环境（rootfs 路径 + proot 路径 + 默认发行版与镜像）。
     *
     * 为什么由端口提供而不是让页面拼：`filesDir` 与 `nativeLibraryDir` 只有
     * `Context` 知道，而 `feature:settings` 拿不到也不该拿 `Context`。
     */
    /**
     * 构造指定发行版的容器环境描述。
     *
     * @param distro 目标发行版。实现方负责按它选择 rootfs 目录与默认镜像源。
     */
    fun defaultEnvironment(distro: LinuxDistro): LinuxEnvironment

    /** rootfs 是否已解压到 [env]。 */
    /**
     * 校正已有 rootfs 的权限位（幂等）。
     *
     * ## 为什么需要它，而不是让用户重装
     *
     * 旧版解压参数缺 `-p`，toybox tar 按 umask 重算权限，rootfs 里
     * 目录成了 0700、文件成了 0600。后果不是「有点不对」，而是
     * **终端里任何命令都失败**：
     *
     * ```
     * proot error: execve("/usr/bin/sh"): No such file or directory
     * ```
     *
     * 而真因是链接器读不到 `/etc/ld.so.cache`（0600）→ 找不到 libc。
     * 报错完全指不到权限，用户只会以为「环境坏了」。
     *
     * 重装能解决，但那要重新下载几百 MB。这个方法直接在原 rootfs 上
     * 走一遍 `chmod`，几秒完成，且不碰用户数据。
     *
     * @return 是否成功（rootfs 不存在也算成功 —— 没什么要修的）。
     */
    suspend fun repairPermissions(env: LinuxEnvironment): Boolean
    fun isInstalled(env: LinuxEnvironment): Boolean

    /**
     * 扫描**实际已安装**的发行版。
     *
     * ## 为什么需要它（2026-11-06 修「环境页永远显示 Ubuntu」）
     *
     * 旧实现把 `distro` 的初值硬编码成 `LinuxDistro.Ubuntu`，`refresh()`
     * 又只用「当前选中项」去问 `isInstalled` —— 于是设备里实际装的是 Kali
     * 时，界面仍然显示「尚未安装 Ubuntu」，用户以为环境没了。
     *
     * 检测必须以**文件系统事实**为依据，而不是以「界面选中了什么」为依据。
     *
     * 默认空列表：假端口（单测）不扫描目录，回落到选中项即可。
     */
    fun detectInstalledDistros(): List<LinuxDistro> = emptyList()

    /**
     * 下载并解压 rootfs。
     *
     * @param onLine 每收到一行（或一个进度片段）回调，用于 UI 显示最近状态。
     * @return 是否成功。
     */
    suspend fun install(
        env: LinuxEnvironment,
        onLine: (String) -> Unit,
    ): Boolean

    /** 在容器内执行一条命令（非交互），返回退出码。 */
    suspend fun exec(
        env: LinuxEnvironment,
        command: String,
        /** 超时秒数。默认 30 分钟（设置页里 apt 可能跑很久）。 */
        timeoutSeconds: Long = 30L * 60L,
        onLine: (String) -> Unit,
    ): Int

    /**
     * 取回**已经存在**的长驻交互会话（没有则返回 null）。
     *
     * ## 为什么必须有这个方法（2026-10-30 修「启动后退出再进变未启动」）
     *
     * `running` 原本只看 ViewModel 的私有字段 `shellSession`。而 ViewModel 的
     * 生命周期跟着页面走：用户点「启动」→ 容器进程真的起来了 → 退出环境页
     * → ViewModel 被销毁（字段随对象消失）→ 再进来 `refresh()` 时
     * `shellSession` 是 null → 界面显示「已安装，未运行」。
     *
     * 但 proot 进程一直在跑。界面与事实相反，用户只能再点一次「启动」，
     * 于是同一个 rootfs 上跑起第二个 proot（`--kill-on-exit` 互不感知，
     * 两个容器并存，文件锁开始冲突）。
     *
     * 端口层（`:app` 的 `ProotEnvPort`）本来就持有全部会话列表，所以
     * 「容器是否在跑」这个事实应该由它回答，而不是由某个会被回收的
     * ViewModel 记住。
     *
     * @return 仍然存活的交互会话句柄；没有则 null。
     */
    fun liveSession(env: LinuxEnvironment): LinuxEnvPort.SessionHandle? = null

    /**
     * 探测能不能开**真 root 模式**（内核级 chroot）。
     *
     * ## 为什么放在端口而不是让 ViewModel 自己判
     *
     * 判据是 `su -c id` + `chroot <root> /bin/sh -c echo …` —— 两者都要
     * `ProcessBuilder`。`feature:settings` 是纯逻辑层，不碰 `Context`
     * 也不该起进程（与 [exec] 同一条分层纪律）。
     *
     * 默认实现返回 [dev.praxis.core.linux.RealRootState.NoRoot]：假端口
     * （单测）与未接入真 root 的构建都走这里，语义是「没有真 root」。
     */
    suspend fun detectRealRoot(env: LinuxEnvironment): dev.praxis.core.linux.RealRootState =
        dev.praxis.core.linux.RealRootState.NoRoot

    /**
     * 在真 root 的 chroot 里执行一条命令。
     *
     * 仅当 [detectRealRoot] 返回 `Available` 时有意义；否则实现方应直接
     * 返回失败结果而不是偷偷回落到 proot —— 回落会让「我以为开了真 root
     * 模式」变成静默的假象，抓包照样失败却查不出为什么。
     *
     * 默认实现返回失败（假端口 / 未接入）。
     */
    suspend fun execAsRealRoot(
        env: LinuxEnvironment,
        command: String,
        timeoutSeconds: Long = 30L * 60L,
        onLine: (String) -> Unit,
    ): Int = -1

    /** 启动一个长驻会话（交互 shell / sshd / frpc）。返回句柄，用于停止。 */
    suspend fun startSession(
        env: LinuxEnvironment,
        args: List<String>,
        onLine: (String) -> Unit,
    ): SessionHandle

    // ── FTP（2026-11-06 改：进程内服务，不再用容器内 vsftpd）────────

    /**
     * 启动 FTP 服务。
     *
     * ## 为什么不再走 [startSession]
     *
     * 旧实现是「在容器里起 vsftpd 进程」。真机实测那条路走不通：
     * dpkg 的 maintainer script 在 Android 上被 SELinux 拒绝执行
     *（`update-rc.d: Permission denied`，而文件权限是 `rwxr-xr-x`），
     * 于是 vsftpd 永远停在 unconfigured、二进制根本没落地。
     *
     * 现在 FTP 是 App 进程内的纯 JVM 服务，根目录直接指向容器 rootfs。
     *
     * @return 失败原因；成功返回 null。
     */
    suspend fun startFtp(settings: dev.praxis.core.linux.FtpSettings): String? =
        "当前构建未接入 FTP 服务。"

    /** 停止 FTP 服务。幂等。 */
    suspend fun stopFtp() {}

    // ── 配置持久化（2026-11-06）────────────────────────────────────

    /**
     * 读回上次保存的环境页配置。
     *
     * ## 为什么必须持久化
     *
     * 旧实现全放在 ViewModel 的 `_state` 里，而 `viewModel(key = "linux-env")`
     * 只在同一导航层级存活 —— **退出设置页再进来，全部回到默认值**：
     * 用户改了 FTP 端口、选了 Kali，下次进页面又变回 Ubuntu + 2121。
     *
     * 默认空设置：假端口（单测）不读写存储，行为与改动前一致。
     */
    suspend fun loadEnvSettings(): dev.praxis.core.linux.LinuxEnvSettings =
        dev.praxis.core.linux.LinuxEnvSettings()

    /** 保存环境页配置（每次修改都调）。 */
    suspend fun saveEnvSettings(settings: dev.praxis.core.linux.LinuxEnvSettings) {}

    // ── 存储管理（2026-10-23 新增）────────────────────────────────

    /**
     * 统计环境占用。**可能耗时一两秒**（rootfs 有 3 万+ inode）。
     *
     * ## 为什么归到端口而不是在 ViewModel 里算
     *
     * 它需要 `filesDir` / `nativeLibraryDir` 这些只有 `Context` 知道的路径，
     * 而 `feature:settings` 按项目纪律不碰 `Context`。
     * 与 [defaultEnvironment] 同一个理由。
     *
     * ## 为什么是 suspend 而不是普通函数
     *
     * 遍历 3 万+ 文件要走磁盘 IO。普通函数会让调用方（主线程）直接卡住 ——
     * 而这一页正是「用户点了刷新，期望看到转圈」的场景。
     * 声明成 suspend 强制实现方切到 IO 调度器。
     *
     * 默认实现返回 null：测试与「未装配」的场景不必实现它。
     */
    suspend fun usage(env: LinuxEnvironment): LinuxDiskUsage.EnvironmentUsage? = null

    /**
     * 清空共享 tmp 的宿主目录内容（保留目录本身）。
     *
     * @return 删除失败的文件数；0 表示全部清掉。`null` 表示未实现。
     */
    suspend fun clearSharedTmp(env: LinuxEnvironment): Int? = null

    /**
     * 彻底删除 rootfs（「重置环境」）。
     *
     * ## 为什么必须由端口做而不是 UI 直接 `deleteRecursively`
     *
     * 三件事 UI 做不到/做不全：
     *  1. 删之前要**先停掉容器**，否则 proot 进程占着文件，删一半失败；
     *  2. 删之后要**清掉来源标记**（`opt/.praxis-rootfs-origin`），
     *     否则下次装完界面会说「底层是 Ubuntu」而实际是刚装的新环境；
     *  3. 要保留共享 tmp（它是「垃圾文件」，不是环境的一部分）——
     *     用户点「重置环境」不该连带丢掉正在用的临时文件。
     *
     * @return 是否成功删除。
     */
    suspend fun resetEnvironment(env: LinuxEnvironment): Boolean

    /** 会话句柄：能查活、能停。 */
    interface SessionHandle {
        val isAlive: Boolean
        fun stop()
    }
}

/**
 * Linux 环境的状态机。
 *
 * ## 一条贯穿全类的原则：**先做准备，再改状态**
 *
 * 所有耗时动作（装、启动、换源）都是「设为 busy → 干活 → 回写结果」。
 * 中途任何一步失败都必须把 busy 复位，否则按钮永久禁用、用户只能杀 App。
 * 这里用 `try/finally` 保证这一点，而不是靠每个分支各写一次。
 */
class LinuxEnvViewModel(
    private val port: LinuxEnvPort,
    /**
     * 按发行版构造环境描述。
     *
     * 之所以是「函数」而不是「常量」：rootfs 目录、默认源都随发行版不同，
     * 而 UI 允许用户随时切换发行版。传常量就得在切换时重建 ViewModel、
     * 丢掉已下载的进度与日志。
     */
    private val envFactory: (LinuxDistro) -> LinuxEnvironment,
) : ViewModel() {

    private val _state = MutableStateFlow(LinuxEnvUiState())
    val state: StateFlow<LinuxEnvUiState> = _state.asStateFlow()

    /** 当前交互会话（容器 shell）。 */
    /**
     * 用户是否**手动**选过发行版。
     *
     * ## 为什么必须有这个标志（2026-11-06）
     *
     * `refresh()` 现在会根据文件系统事实校正选中项。若没有这条闸，用户点了
     * 「Kali」之后每轮 refresh 都会把他弹回探测结果 —— 选择根本存不住。
     *
     * 只在 [selectDistro] 里置位。进程重启后回到 false，那时按事实探测
     * 才是正确的（用户没有在本进程里表达过偏好）。
     */
    private var userPickedDistro = false

    /**
     * 日志环形缓冲上限。
     *
     * 2000 行足够覆盖一次完整 apt 安装的末尾上下文；再大则每帧重组都要
     * 遍历长列表，表现为「装到一半越来越卡」。
     */
    private val LOG_CAPACITY = 2000

    /**
     * 单行日志最大长度。
     *
     * apt 偶尔会打出几 KB 的单行（依赖树的整段说明）。不截断会让
     * `_state` 里塞进一条占满屏幕的字符串，日志框被它撑爆。
     */
    private val MAX_LOG_LINE_LENGTH = 2000

    private var shellSession: LinuxEnvPort.SessionHandle? = null

    /** 当前 sshd 会话。 */
    private var sshdSession: LinuxEnvPort.SessionHandle? = null

    /** 当前 frpc 会话。 */
    private var frpSession: LinuxEnvPort.SessionHandle? = null

    /** 当前 vsftpd 会话。 */


    init {
        // ## 先读回持久化配置，再刷新（2026-11-06）
        //
        // 顺序不能反：`refresh()` 会按文件系统事实校正选中项，也会写 summary。
        // 若先 refresh 再读配置，用户上次选的发行版会被探测结果覆盖一次，
        // 界面出现一帧 Ubuntu 再跳回 Kali —— 而那一帧恰好是他看到的。
        viewModelScope.launch {
            val saved = runCatching { port.loadEnvSettings() }.getOrNull()
            if (saved != null) {
                applySavedSettings(saved)
            }
            refresh()
        }
    }

    /**
     * 把读回的配置铺进状态。
     *
     * ## 为什么 `distro` 也要恢复
     *
     * 用户上次选了 Kali，这次进来若回到 Ubuntu，`refresh()` 会看到
     * 「Ubuntu 未安装」—— 而实际装着的是 Kali。恢复发行版后，
     * 探测与事实才对得上。
     *
     * ## 为什么恢复后要置 `userPickedDistro`
     *
     * 持久化的选择**等价于**用户手动选过。不置位的话，随后的 `refresh()`
     * 会按探测结果把它覆盖掉 —— 用户会发现「明明存了却没生效」。
     */
    private fun applySavedSettings(saved: dev.praxis.core.linux.LinuxEnvSettings) {
        val restoredDistro = LinuxDistro.entries
            .firstOrNull { it.name == saved.distroName }
        if (restoredDistro != null) userPickedDistro = true
        _state.update {
            it.copy(
                distro = restoredDistro ?: it.distro,
                ftpConfig = saved.toFtpSettings(password = it.ftpConfig.password),
            )
        }
    }

    /**
     * 落盘当前配置。
     *
     * ## 为什么每次修改都调而不是退出时调一次
     *
     * 「退出时保存」依赖一个可靠的退出信号，而在 Android 上切后台、
     * 划掉、被系统回收都不会给应用那个机会。每改一次就写，
     * 最多多几次 DataStore 写（很小的键值），换来「输入即保存」的确定性。
     */
    private fun persistSettings() {
        val current = _state.value
        viewModelScope.launch {
            runCatching {
                port.saveEnvSettings(
                    dev.praxis.core.linux.LinuxEnvSettings.fromFtpSettings(current.ftpConfig)
                        .copy(distroName = current.distro.name),
                )
            }
        }
    }

    /**
     * 构造环境，并**统一注入 `sharedTmp`**。
     *
     * ## 为什么要有这个包装（而不是每个调用点自己 copy）
     *
     * `envFactory` 由 `:app` 注入，它不知道共享 tmp 这个开关（那是用户设置，
     * 存在这个 ViewModel 的状态里）。本类有 20+ 处 `env(...)` 调用，
     * 每处都写 `.copy(sharedTmp = _state.value.sharedTmp)` 的话：
     *
     *  - 漏一处 → 那条路径上共享 tmp 不生效，表现为「终端里能看到 /tmp、
     *    AI 工具里看不到」这类**只在特定入口复现**的怪 bug；
     *  - 加一个开关 → 要再改 20 处。
     *
     * 收在一个函数里，加开关只改这一处。
     *
     * ## 注意 `copy` 的时机
     *
     * 必须在**每次构造时**读当前状态（不能 `remember` 成一次性值）：
     * 用户可能先装好、再打开共享 tmp、再启动容器 —— 那条路径要求
     * 启动时用的是**最新**的开关值。
     */
    private fun envFor(distro: LinuxDistro): LinuxEnvironment =
        envFactory(distro).copy(
            sharedTmp = _state.value.sharedTmp,
            // 同一个理由：这个开关也进启动参数（proot 的 -b / chroot 的
            // mount --bind），必须每次构造时读最新值。
            mountSdcard = _state.value.mountSdcard,
        )

    /** 重新探测环境（幂等，页面进入时调一次）。 */
    /**
     * 重新探测「能不能跑 / 装没装 / 在不在跑」，并据此生成摘要。
     *
     * @param keepSummary 为 true 时**不覆写** `summary`：
     *   用于「某个动作刚写完结论、只需要同步其余状态字段」的场景
     *   （见 `install` 的 finally）。默认 false = 纯状态探测，摘要按探测结果重算。
     */
    /**
     * 切换发行版（只改选中项，不动文件系统）。
     *
     * ## 2026-10-22 改：两个发行版现在**共用同一个 rootfs**
     *
     * 旧注释说的是「两个发行版的 rootfs 在不同目录，所以
     * 『Ubuntu 已装 / Kali 未装』是完全正常的组合」。
     * 那种组合现在**不可能出现** —— `ProotEnvPort.rootfsDirOf` 对两个
     * 发行版返回同一个 `filesDir/linux/shared`。
     *
     * 所以切发行版不再是「换一套文件系统」，而是：
     *
     * ```
     * 换选中项  →  （用户点「应用」时）换 /etc/apt 源 → apt install 差集工具
     * ```
     *
     * 只切选中项时仍要 [refresh]：`installed` 是共享的，但
     * 界面上的「当前发行版」文案与「底层来自哪个 tarball」提示要跟着变。
     *
     * ## 为什么这里不顺手换源
     *
     * 换源要真跑命令（几秒，可能失败）。把它塞进「点一下选择器」里，
     * 会变成「点一下卡两秒，还不知道成没成」。换源由
     * [applyDistroSources] 单独承接，界面给一个明确的「应用」动作。
     *
     * @return 是否真的切换了（相同发行版直接返回 false，避免无谓重组）。
     */
    fun selectDistro(distro: LinuxDistro): Boolean {
        if (_state.value.distro == distro) return false
        if (_state.value.busy) return false
        // 标记「用户手动选过」：否则紧随其后的 refresh 会按文件系统事实
        // 把选中项弹回去，用户的选择等于没生效。
        userPickedDistro = true
        _state.update { it.copy(distro = distro, summary = "") }
        refresh()
        return true
    }

    /**
     * 切换发行版**并**把共用文件系统的 apt 源换过去。
     *
     * ## 为什么单独一个动作，而不是让 [selectDistro] 顺手做
     *
     * [selectDistro] 是「界面上选中哪个」——它必须瞬时、不能失败。
     * 而换源要在容器里真跑命令（`apt` 写文件），可能几秒。
     * 把两者合成一个的话，用户点一下选 Kali，界面会卡住，
     * 而且失败时「选中了但没换源」比「没选中」更难解释。
     *
     * ## 共用文件系统下这一步是必需的吗
     *
     * 是。两个发行版共用同一份 rootfs，而 `/etc/apt/sources.list*`
     * 只有一份。不换源的话：用户选 Kali、`apt install nmap`，
     * 实际下的是 Ubuntu 仓库的包 —— 包名碰巧一样能装上，
     * 但很多 Kali 工具（`metasploit-framework` 等）在 Ubuntu 源里根本没有，
     * 报错是 `Unable to locate package`，用户会以为「Kali 装不上工具」。
     *
     * @param onLine 进度回调
     * @return 是否成功换源（未安装环境时返回 false 且不报错）
     */
    suspend fun applyDistroSources(
        onLine: (String) -> Unit,
        timeoutSeconds: Long = 5L * 60L,
    ): Boolean {
        val current = _state.value
        if (current.busy) return false
        val env = envFor(current.distro)
        if (!port.isInstalled(env)) {
            onLine("环境尚未安装，无需换源。")
            return false
        }
        _state.update { it.copy(busy = true, summary = "正在切换到 ${current.distro.label} 的软件源…") }
        // 包一层：每条进度既写进 lastLine（界面看得到），
        // 也转给调用方的 onLine（将来接完整日志面板用）。
        // 不包的话调用方传进来的 onLine 只能拿到「函数自己的输出」，
        // 而 `publish` 那条路走不到 —— 界面上什么都不会动。
        val emit: (String) -> Unit = { line ->
            publish(line)
            onLine(line)
        }
        return try {
            val command = ProotCommand.sourceSwitchCommand(env)
            emit("$ ${command.take(160)}")
            var code = -1
            port.exec(env, command, timeoutSeconds) { line ->
                emit(line)
            }.also { code = it }
            if (code == 0) {
                // 换源成功后必须 refresh：`activeSources` 标记刚被改写，
                // 不重读的话「应用 XX 源」按钮会一直挂在那里不消失。
                refresh(keepSummary = true)
                _state.update {
                    it.copy(busy = false, summary = "已切换到 ${current.distro.label} 的软件源。")
                }
                onLine("换源完成。")
                true
            } else {
                _state.update {
                    it.copy(busy = false, summary = "换源失败（退出码 $code）。")
                }
                onLine("换源失败（退出码 $code）。")
                false
            }
        } catch (e: Exception) {
            _state.update { it.copy(busy = false, summary = "换源出错：${e.message}") }
            onLine("换源出错：${e.message ?: e::class.simpleName}")
            false
        }
    }

    fun refresh(keepSummary: Boolean = false) {
        // ## 先按文件系统事实校正「选中项」（2026-11-06）
        //
        // 旧实现直接用 `_state.value.distro` 去问装没装。而它的初值是
        // 硬编码的 `Ubuntu`，于是设备里实际装的是 Kali 时，界面永远显示
        // 「尚未安装 Ubuntu」—— 用户以为环境丢了。
        //
        // 现在先探测实际装了哪些，在**用户没有手动选过**的前提下采纳探测结果。
        // `userPickedDistro` 是必需的：没有它，用户点了「Kali」后每轮
        // refresh 都会把他弹回探测到的第一个发行版 —— 选择根本存不住。
        val detected = runCatching { port.detectInstalledDistros() }.getOrNull().orEmpty()
        if (!userPickedDistro && detected.isNotEmpty() && detected.first() != _state.value.distro) {
            _state.update { it.copy(distro = detected.first()) }
        }

        val env = envFor(_state.value.distro)
        val prootOk = port.isProotAvailable()
        val installed = port.isInstalled(env)
        // 已装的其他发行版：界面据此说明「还装了别的」，
        // 而不是让用户以为只有当前这一个。
        val installedOthers = detected.filter { it != _state.value.distro }
        // 共享 rootfs 的两个独立事实，每次 refresh 都重读：
        //  - origin：底层从哪个镜像解出来（只有重装才变）；
        //  - activeSources：/etc/apt 当前指向谁（换源就变）。
        val origin = if (installed) env.rootfsOrigin() else null
        val activeSources = if (installed) env.activeSources() else null
        // ## 接管端口层已有的会话（2026-10-30 修「重进变未启动」）
        //
        // 页面每次重建 ViewModel 时 `shellSession` 都是 null，但 proot 进程
        // 可能还在跑。所以先问端口层「有没有活着的交互会话」，有就把它
        // 接过来 —— 这一步同时让 `stop()` 能真的停掉那个进程
        // （否则它会变成一个谁也管不到的孤儿）。
        //
        // 只在 `shellSession` 为空或已死时才查：正常路径下（用户刚点启动、
        // 或已经接管过）手上就有句柄，不必再走一遍加锁查询。
        if (shellSession?.isAlive != true) {
            shellSession = runCatching { port.liveSession(env) }.getOrNull()
        }
        val running = shellSession?.isAlive == true
        val derived = when {
            !prootOk -> "缺少 proot，无法运行 Linux 环境。"
            !installed -> "尚未安装 ${_state.value.distro.label} 环境。"
            running -> "容器运行中。"
            else -> "已安装，未运行。"
        }
        _state.update {
            it.copy(
                prootAvailable = prootOk,
                installed = installed,
                running = running,
                rootfsOrigin = origin,
                activeSources = activeSources,
                installedOthers = installedOthers,
                summary = if (keepSummary && it.summary.isNotBlank()) it.summary else derived,
            )
        }
    }

    /**
     * 安装用户勾选的软件包组。
     *
     * ## 与 [install] 的区别
     *
     * | | [install] | 本方法 |
     * |---|---|---|
     * | 做什么 | 解压内置 rootfs 覆盖整个环境 | 在已有环境里 `apt-get install` |
     * | 耗时 | 分钟级（解压几百 MB） | 分钟级（下载 + dpkg） |
     * | 破坏性 | **会丢掉已装的包与 /root** | 只增不减 |
     * | 前置 | proot 可用 | 已安装 且 容器未运行 |
     *
     * ## 为什么容器在跑时直接拒绝
     *
     * `apt` / `dpkg` 用 `/var/lib/dpkg/lock` 保证独占。容器里如果已经有
     * 人在跑 apt（或 sshd 正在被 apt 升级），第二条会报
     * `Could not get lock`。这个错误对用户毫无意义，而且会让人以为是权限问题。
     *
     * 更实际的原因：`exec` 走的是**另起一个 proot 进程**，它与用户
     * 交互 shell 里的 apt 是两个互不知情的进程，锁竞争的结果不可预期。
     * 所以要求先停容器 —— 这与 UI 上「运行中禁用勾选」是同一件事的两层保险。
     *
     * ## 为什么成功后要 `refreshUsage`
     *
     * 装完 Python + Java 可能多占 400 MB。不刷新的话设置页的
     * 「环境占用」还是装之前那个数字，用户会以为安装没生效。
     */
    fun installPackages(groupIds: Set<String>) {
        if (_state.value.busy) return
        if (!_state.value.installed) {
            _state.update { it.copy(summary = "环境尚未安装，无法安装软件包。") }
            return
        }
        if (_state.value.running) {
            _state.update { it.copy(summary = "容器运行中，请先停止容器再安装软件包。") }
            return
        }
        val script = buildPackageInstallScript(groupIds)
        if (script.isEmpty()) {
            // 空脚本会「成功」跑完但什么都不装 —— 必须明确拒绝，
            // 否则用户看到进度走完、状态显示成功，却什么都没变。
            _state.update { it.copy(summary = "没有选中任何软件包组。") }
            return
        }

        val env = envFor(_state.value.distro)
        _state.update { it.copy(busy = true, summary = "正在安装软件包…") }
        viewModelScope.launch {
            try {
                val code = port.exec(env, script) { line -> publish(line) }
                if (code == 0) {
                    _state.update { it.copy(summary = "软件包安装完成。") }
                    // 装完体积变了，立刻重算（见 KDoc）。
                    refreshUsage()
                } else {
                    _state.update {
                        it.copy(
                            summary = "软件包安装失败（退出码 $code）。" +
                                "常见原因：网络不通、换源后索引未更新。",
                        )
                    }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    // ── 存储管理（2026-10-23 新增，对齐 Operit 的 storage_management_title）──

    /**
     * 重新统计磁盘占用。
     *
     * ## 为什么不在 `refresh()` 里顺手算
     *
     * `refresh()` 在每次页面重组/返回时都可能触发，而统计要遍历 3 万+ 文件。
     * 挂进去会让「进这一页」变慢一两秒，而绝大多数时候用户根本不看体积。
     *
     * 所以体积由**用户显式点「刷新」**或**安装完成时**触发（见 `install` 末尾）。
     * 这与 Operit 的 `refresh_size` 按钮是同一个交互。
     *
     * ## 为什么并发保护用 `calculatingUsage` 而不是 `busy`
     *
     * `busy` 是「有长任务在跑」（安装/启动），会让安装按钮禁用。
     * 统计只是个只读操作，不该把整页锁住 —— 用户完全可以边统计边看别的。
     */
    fun refreshUsage() {
        if (_state.value.calculatingUsage) return
        if (!_state.value.installed) {
            // 未安装时没有可统计的东西。给一个明确的空值而不是「0 B」。
            _state.update { it.copy(usage = null, calculatingUsage = false) }
            return
        }
        _state.update { it.copy(calculatingUsage = true) }
        viewModelScope.launch {
            val env = envFor(_state.value.distro)
            // `runCatching` 包住：统计失败（权限、IO）不该让页面崩，
            // 显示「统计失败」比整页异常好。
            val result = runCatching { port.usage(env) }.getOrNull()
            _state.update { it.copy(usage = result, calculatingUsage = false) }
        }
    }

    /**
     * 清空共享 tmp。
     *
     * ## 为什么要先停容器
     *
     * 容器在跑时 `/tmp` 里有活着的进程持有的文件（socket、锁、临时 fd）。
     * 直接删会出现「部分文件删不掉」+「容器内程序行为异常」两种结果。
     * 先停再清是唯一可靠顺序 —— 所以这里不做「静默跳过」，
     * 而是明确要求停止（UI 上按钮在运行中置灰）。
     */
    fun clearSharedTmp() {
        if (_state.value.busy) return
        viewModelScope.launch {
            val env = envFor(_state.value.distro)
            _state.update { it.copy(busy = true, summary = "正在清空临时文件…") }
            try {
                val failed = runCatching { port.clearSharedTmp(env) }.getOrNull()
                val summary = when {
                    failed == null -> "当前端口不支持清空临时文件。"
                    failed == 0 -> "临时文件已清空。"
                    // 删除失败几乎总是「容器还在跑、文件被占用」。
                    // 直接告诉用户该怎么做，而不是只说「失败」。
                    else -> "$failed 个文件删不掉，请先停止容器再试。"
                }
                _state.update { it.copy(busy = false, summary = summary) }
                // `publish` 而不是直接改 summary：它同时更新 `lastLine`，
                // 让页面顶部那一行「最近输出」也跟上 —— 用户点完按钮
                // 若只看 summary 变，会觉得「没发生什么」。
                publish(summary)
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    /**
     * 重置环境（删除 rootfs）。
     *
     * ## 为什么单独一个动作而不是复用安装
     *
     * 安装是「有则跳过、无则下载」，**不会删**已有的 rootfs（见 `install` 里
     * 的 `if (!port.isInstalled(env))` 判断）。用户想「重装一个干净的」
     * 必须能真正删掉旧的 —— 否则装坏了的容器永远修不好。
     */
    fun resetEnvironment() {
        if (_state.value.busy) return
        viewModelScope.launch {
            val env = envFor(_state.value.distro)
            _state.update { it.copy(busy = true, summary = "正在删除环境…") }
            try {
                // 先停容器：端口实现里也会停，但这里显式再停一次是双保险 ——
                // 若端口实现漏了，UI 侧至少把已知会话断掉。
                stop()
                val ok = runCatching { port.resetEnvironment(env) }.getOrDefault(false)
                _state.update {
                    it.copy(
                        busy = false,
                        summary = if (ok) "环境已删除，可以重新安装。" else "删除失败：容器可能仍在运行。",
                        // 删掉之后体积与安装状态都不再成立，必须清掉，
                        // 否则用户会看到「未安装」但体积还显示 500 MB。
                        usage = null,
                    )
                }
                refresh()
                publish(_state.value.summary)
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    /**
     * 探测设备能不能开**真 root 模式**（内核级 chroot）。
     *
     * ## 为什么探测完不自动打开开关
     *
     * 见 [LinuxEnvUiState.useRealRoot]：探测是「事实」，开关是「意愿」。
     * 探测成功就把开关打开，等于替用户做了决定 —— 而真 root 模式下
     * 容器有内核级能力（能改网络、能挂载），这该由用户明确同意。
     *
     * ## 为什么结果同时写日志
     *
     * 探测失败时最常见的原因是「SELinux 域不允许 chroot」，而那句话
     * 只有日志里有（`RealRootChroot.detect` 的 Log.w）。界面上只显示
     * 「不可用」，用户会以为是 root 没装好。
     */
    suspend fun detectRealRoot() {
        if (_state.value.detectingRealRoot) return
        _state.update { it.copy(detectingRealRoot = true) }
        val env = envFor(_state.value.distro)
        val state = runCatching { port.detectRealRoot(env) }
            .getOrElse { dev.praxis.core.linux.RealRootState.NoRoot }
        // 形态标记跟着探测结果走：它决定 `ContainerCapabilities.modelPromptHint`
        // 给模型的是 proot 版还是 real-root 版说明。
        applyRealRootShape(state)
        publish(dev.praxis.core.linux.ChrootCommand.describe(state))
        _state.update {
            it.copy(
                detectingRealRoot = false,
                realRoot = state,
                // 探测结果不再是 Available 时把开关也关掉：留着「开着」会让
                // 界面说「已启用真 root 模式」而实际退回 proot。
                useRealRoot = it.useRealRoot && state == dev.praxis.core.linux.RealRootState.Available,
            )
        }
    }

    /**
     * 开关真 root 模式。
     *
     * ## 为什么只有 `Available` 才允许打开
     *
     * 允许在 `NoRoot` / `Blocked` 下打开，得到的是「界面说开了、实际没用」——
     * 那种假象比直接不让点更糟：用户会以为抓包失败是别的原因。
     */
    fun setUseRealRoot(enabled: Boolean) {
        val state = _state.value
        if (enabled && state.realRoot != dev.praxis.core.linux.RealRootState.Available) {
            publish(
                "现在不能开真 root 模式：" +
                    dev.praxis.core.linux.ChrootCommand.describe(state.realRoot),
            )
            return
        }
        _state.update { it.copy(useRealRoot = enabled) }
        publish(
            if (enabled) {
                "已启用真 root 模式（chroot）：抓包 / SYN 扫描 / TUN 可用。"
            } else {
                "已退回 proot 模式：抓包 / SYN 扫描 / TUN 不可用。"
            },
        )
    }

    /** 探测后把**进程内形态标记**交给端口层写（那里与 `RealRootChroot` 共用一处）。 */
    private fun applyRealRootShape(state: dev.praxis.core.linux.RealRootState) {
        dev.praxis.core.linux.ContainerCapabilities.containerShape =
            if (state == dev.praxis.core.linux.RealRootState.Available) {
                dev.praxis.core.linux.ContainerShape.RealRoot
            } else {
                dev.praxis.core.linux.ContainerShape.Proot
            }
    }

    /**
     * 从持久层同步共享 tmp 开关。
     *
     * ## 为什么是「同步」而不是「设置」
     *
     * `sharedTmp` 的**唯一真源是 DataStore**（`SettingsRepository.linuxSharedTmp`），
     * 不是这个 ViewModel。理由是它决定 proot 启动参数，必须跨重启稳定 ——
     * 而 ViewModel 会随进程销毁。
     *
     * 单向数据流：UI 开关 → `repository.setLinuxSharedTmp` → Flow 发出 → 本方法。
     * 若这里反过来去写 DataStore，就会形成「改 → 发 → 改」的环，
     * 表现为开关抖动或无限重组。
     *
     * ## 为什么相等要早退
     *
     * Flow 会在每次 `dataStore.data` 发射时重放当前值（参数变化、其它设置项
     * 被写都会触发整份 Preferences 发射）。不早退的话每次都会走一遍
     * `_state.update`，把 summary 反复改成同一句「需重启生效」，
     * 覆盖掉用户刚做别的动作得到的结论。
     *
     * ## 为什么改完要提示「需重启」
     *
     * 这个值进的是 proot 启动参数（`-b host:/tmp`）。容器已经在跑时改它，
     * 当前容器**不会**有任何变化。不提示的话用户会去容器里 `ls /tmp`
     * 看不到宿主的文件，认定开关坏了。
     */
    fun syncSharedTmp(enabled: Boolean) {
        if (_state.value.sharedTmp == enabled) return
        _state.update {
            it.copy(
                sharedTmp = enabled,
                summary = if (it.running) {
                    "已设为" + (if (enabled) "开启" else "关闭") + "共享临时目录，需重启容器生效。"
                } else {
                    it.summary
                },
            )
        }
    }

    /**
     * 从持久层同步「挂载手机存储」开关。
     *
     * 与 [syncSharedTmp] 同一套单向数据流：UI 开关 → `repository.setLinuxMountSdcard`
     * → Flow 发出 → 本方法。不在这里写 DataStore（会形成环）。
     */
    fun syncMountSdcard(enabled: Boolean) {
        if (_state.value.mountSdcard == enabled) return
        _state.update {
            it.copy(
                mountSdcard = enabled,
                summary = if (it.running) {
                    "已设为" + (if (enabled) "开启" else "关闭") + "挂载手机存储，需重启容器生效。"
                } else {
                    it.summary
                },
            )
        }
    }

    // ── 安装 ────────────────────────────────────────────────────────

    /**
     * 安装（下载 + 解压 + 换源 + 写 DNS）。
     *
     * ## 顺序为什么是这几个
     *
     * 1. **换源要在 apt update 之前**：否则第一次 update 就在跑官方源，慢到超时；
     * 2. **DNS 要在换源之前**：没有 resolv.conf，apt 连域名都解析不了 ——
     *    而报错是 `Temporary failure resolving`，完全看不出是 DNS 配置问题；
     * 3. 解压完立刻校验 `/bin/sh` 存在，再谈后面的事。
     */
    fun install(release: UbuntuRelease, mirror: UbuntuMirror) {
        if (_state.value.busy) return
        val env = envFor(_state.value.distro).copy(release = release, mirror = mirror)
        _state.update {
            it.copy(busy = true, release = release, mirror = mirror, summary = "正在下载镜像…")
        }
        viewModelScope.launch {
            // ## `installedOk` 为什么要提到 try 外面
            //
            // `finally` 里要判断「这次装成功了没有」，好决定装完后要不要
            // 立刻统计一次体积。但 `try` 块内的 `val ok` 在 `finally` 里
            // **不可见**（作用域），而 `return@launch` 会直接跳到 finally，
            // 连赋值都拿不到。所以状态必须先声明在 try 外。
            var installedOk = false
            try {
                // ① 下载 + 解压
                val ok = port.install(env) { line -> publish(line) }
                if (!ok) {
                    _state.update { it.copy(summary = "安装失败：下载或解压出错。") }
                    return@launch
                }
                installedOk = true
                // ② 写 DNS（必须在换源之前，见上方 KDoc）
                port.exec(env, ProotCommand.dnsScript()) { line -> publish(line) }
                // ③ 换源 + apt update
                _state.update { it.copy(summary = "正在换源…") }
                port.exec(env, ProotCommand.switchMirrorScript(env)) { line -> publish(line) }
                _state.update {
                    it.copy(summary = "安装完成。${mirror.label} 已生效。")
                }
            } finally {
                // 无论成败都要复位 busy，否则按钮永久禁用。
                //
                // ## 为什么不在这里直接 `refresh()`（2026-10-21 修正）
                //
                // `refresh()` 会**无条件重写 summary**（「尚未安装」「已安装，未运行」…）。
                // 放在 finally 里就会把上面刚写好的结论（「安装失败：…」/「安装完成。…」）
                // 覆盖成一句废话 —— 用户看到的永远是「尚未安装 Linux 环境。」，
                // 完全不知道刚才那次点击是成功还是失败。
                //
                // 正确做法：`refresh(keepSummary = true)` —— 只刷新可用性/安装状态字段，
                // 摘要保留调用方的结论。
                _state.update { it.copy(busy = false) }
                refresh(keepSummary = true)

                // ## 装完立刻统计一次体积（2026-10-23 新增）
                //
                // 不接这一步的话，用户装完环境进设置页，看到的还是
                // 「点『刷新』统计」—— 而他刚花两分钟下载解压完，
                // 正想看看到底占了多少。此时点一次刷新是纯粹的多余动作。
                //
                // 放在 `refresh()` **之后**：`refresh` 负责更新 `installed`，
                // 而 `refreshUsage()` 开头就会在 `installed == false` 时早退。
                // 顺序反了这次统计会被直接吞掉。
                //
                // 只在成功时统计：失败时 rootfs 可能半残，统计出来的
                // 数字没有意义，还会让用户以为「装了一半占 200 MB」。
                if (installedOk) refreshUsage()
            }
        }
    }

    /** 换镜像源（已安装时可在不重装的情况下切）。 */
    fun switchMirror(mirror: UbuntuMirror) {
        if (_state.value.busy) return
        val env = envFor(_state.value.distro).copy(mirror = mirror)
        _state.update { it.copy(busy = true, mirror = mirror, summary = "正在换源…") }
        viewModelScope.launch {
            try {
                val code = port.exec(env, ProotCommand.switchMirrorScript(env)) { l -> publish(l) }
                _state.update {
                    it.copy(
                        summary = if (code == 0) {
                            "已切到 ${mirror.label}。"
                        } else {
                            "换源失败（退出码 $code），可换一个镜像再试。"
                        },
                    )
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    // ── 运行 ────────────────────────────────────────────────────────

    /** 启动交互容器会话。 */
    fun start() {
        if (_state.value.busy || shellSession?.isAlive == true) return
        val env = envFor(_state.value.distro)
        // ## 启动前先看端口层有没有已经在跑的容器（2026-10-30）
        //
        // 「重进页面后点启动」这个场景里，容器其实还活着，只是本 VM 不知道。
        // 不查的话会在同一个 rootfs 上再起一个 proot —— 两个容器同时写
        // 同一份文件系统，apt 的锁、/tmp 里的文件都会互相踩。
        //
        // 查到就直接接管，把状态标成运行中，什么都不启动。
        runCatching { port.liveSession(env) }.getOrNull()?.let { existing ->
            shellSession = existing
            _state.update { it.copy(running = true, summary = "容器运行中。") }
            return
        }
        _state.update { it.copy(busy = true, summary = "正在启动容器…") }
        viewModelScope.launch {
            try {
                // 交互会话要传 loginArgs；真正的 IO 在 :app。
                shellSession = port.startSession(
                    env,
                    ProotCommand.loginArgs(env),
                ) { line -> publish(line) }
                _state.update { it.copy(running = true, summary = "容器运行中。") }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    /** 停止容器会话（同时把 sshd / frpc 一起停 —— 容器没了它们也没意义）。 */
    fun stop() {
        stopSsh()
        stopFrp()
        // FTP 必须一起停：vsftpd 跑在 proot 容器里，容器没了它也没有意义。
        // 而且它的端口会一直占着 —— 用户下次启动容器再开 FTP 会遇到
        // "bind: Address already in use"。
        stopFtp()
        shellSession?.stop()
        shellSession = null
        _state.update { it.copy(running = false, summary = "容器已停止。") }
    }

    // ── SSH ─────────────────────────────────────────────────────────

    /** 改 SSH 配置（只改本地状态，点「应用」才落盘，见 [applySsh]）。 */
    fun updateSshConfig(cfg: SshConfig) {
        _state.update { it.copy(sshConfig = cfg) }
    }

    /**
     * 开关 SSH。
     *
     * 打开 = 装 openssh-server（首次）+ 起 sshd；关闭 = 停 sshd。
     *
     * ⚠️ 端口不合法时**不允许打开**：让它打开再启动失败，用户只会看到
     * 「已启用」但连不上，排查成本高得多。
     */
    fun toggleSsh(enabled: Boolean) {
        if (!enabled) {
            stopSsh()
            return
        }
        val cfg = _state.value.sshConfig
        if (!cfg.isPortUsable) {
            // 不打开开关，只把原因写进 lastLine（UI 里端口下方本来也有红字）。
            publish(cfg.portProblem ?: "端口不可用。")
            return
        }
        if (_state.value.busy) return
        val env = envFor(_state.value.distro)
        _state.update { it.copy(busy = true, summary = "正在准备 SSH…") }
        viewModelScope.launch {
            try {
                // ① 安装 + 写配置（幂等）
                port.exec(env, SshdScript.installScript(cfg)) { l -> publish(l) }
                // ② 起 sshd
                sshdSession = port.startSession(env, SshdScript.runArgs(cfg)) { l -> publish(l) }
                _state.update {
                    it.copy(
                        sshEnabled = true,
                        summary = "SSH 已启动，端口 ${cfg.port}。",
                    )
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    /** 设置 SSH 密码（不改开关状态）。 */
    fun setSshPassword(password: String) {
        if (password.isEmpty()) return
        val env = envFor(_state.value.distro)
        val user = _state.value.sshConfig.user
        viewModelScope.launch {
            port.exec(env, SshdScript.setPasswordScript(user, password)) { l -> publish(l) }
        }
    }

    /** 应用 SSH 配置（端口/用户名改了之后重新起一次 sshd）。 */
    fun applySsh() {
        if (!_state.value.sshEnabled) return
        stopSsh()
        toggleSsh(true)
    }

    private fun stopSsh() {
        sshdSession?.stop()
        sshdSession = null
        _state.update { it.copy(sshEnabled = false) }
    }

    // ── FRP ─────────────────────────────────────────────────────────

    fun updateFrpConfig(cfg: FrpConfig) {
        _state.update { it.copy(frpConfig = cfg) }
    }

    /**
     * 开关 FRP。
     *
     * 打开前会检查 [FrpConfig.isReady]：缺服务器地址就起不了，
     * 与其让它「已启用」但立刻退出，不如不开并说明缺什么。
     */
    fun toggleFrp(enabled: Boolean) {
        if (!enabled) {
            stopFrp()
            return
        }
        val cfg = _state.value.frpConfig
        if (!cfg.isReady) {
            publish("还缺服务器地址，填完才能启动 FRP。")
            return
        }
        if (_state.value.busy) return
        val env = envFor(_state.value.distro)
        _state.update { it.copy(busy = true, summary = "正在准备 FRP…") }
        viewModelScope.launch {
            try {
                // ① 装 frpc + 写 toml（幂等）
                port.exec(env, FrpScript.installScript(cfg)) { l -> publish(l) }
                // ② 起 frpc
                frpSession = port.startSession(env, FrpScript.runArgs()) { l -> publish(l) }
                _state.update {
                    it.copy(
                        frpEnabled = true,
                        summary = "FRP 已启动：公网端口 ${cfg.remotePort} → 本地 ${cfg.localPort}。",
                    )
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun stopFrp() {
        frpSession?.stop()
        frpSession = null
        _state.update { it.copy(frpEnabled = false) }
    }

    // ── FTP ─────────────────────────────────────────────────────────

    fun updateFtpConfig(cfg: FtpSettings) {
        _state.update { it.copy(ftpConfig = cfg) }
        // 输入即保存：见 `persistSettings` 的说明。
        persistSettings()
    }

    /**
     * 开关 FTP。
     *
     * ## 与 [toggleSsh] 的差别：多一道被动端口段校验
     *
     * sshd 只需要一个端口；vsftpd 的数据通道要一整段。段写错时
     * vsftpd **能启动**，但客户端连上后 `LIST` 会卡住 ——
     * 症状是「登录成功但看不到任何文件」，非常难自己排查出来。
     * 所以在打开前就拦住，而不是等用户看到空目录。
     */
    /**
     * 开关 FTP。
     *
     * ## 2026-11-06 整体切换实现
     *
     * 旧实现是「在容器里 apt 装 vsftpd 再起进程」。真机实测那条路走不通：
     *
     * ```
     * /bin/sh: 1: /usr/sbin/dpkg-preconfigure: Permission denied
     * /var/lib/dpkg/info/procps.postinst: 64: update-rc.d: Permission denied
     * dpkg: dependency problems prevent configuration of vsftpd
     * ```
     *
     * `update-rc.d` 权限是 `-rwxr-xr-x` 却执行被拒 → 是 **SELinux 禁止从
     * app 数据目录执行脚本**，不是权限位问题。vsftpd 依赖 procps，两者
     * 一起停在 unconfigured，二进制根本没落地。
     *
     * 现在走 App 进程内的 Apache FtpServer（Operit 同款），根目录直接
     * 指向容器 rootfs，完全不碰容器内二进制。
     */
    fun toggleFtp(enabled: Boolean) {
        if (!enabled) {
            stopFtp()
            return
        }
        val cfg = _state.value.ftpConfig
        // 校验统一走 `problem`：它按「端口 → 根目录 → 被动段 → 用户名 → 密码」
        // 的顺序给出**第一条**原因，避免这里散落五个 if 且顺序不一。
        cfg.problem?.let { reason ->
            publish(reason)
            _state.update { it.copy(summary = reason) }
            return
        }
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, summary = "正在启动 FTP…") }
        viewModelScope.launch {
            try {
                val error = port.startFtp(cfg)
                if (error == null) {
                    publish("FTP 已启动：端口 ${cfg.port}，根目录 ${cfg.homeDirectory}")
                    _state.update {
                        it.copy(
                            ftpEnabled = true,
                            summary = "FTP 已启动：端口 ${cfg.port}，" +
                                "被动段 ${cfg.passivePortLow}-${cfg.passivePortHigh}，" +
                                "根目录 ${cfg.homeDirectory}。",
                        )
                    }
                } else {
                    publish(error)
                    _state.update { it.copy(ftpEnabled = false, summary = error) }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    /**
     * 设置 FTP 密码。
     *
     * ## 与旧实现的差别
     *
     * 旧的要 `chpasswd` 进容器改系统用户密码。现在用户表在内存里，
     * 直接改设置即可 —— 但**不会自动重启**：正在运行的服务的用户表
     * 是启动时快照的。UI 侧负责提示「需要重启生效」。
     */
    fun setFtpPassword(password: String) {
        if (password.isEmpty()) return
        _state.update {
            it.copy(
                ftpConfig = it.ftpConfig.copy(password = password),
                summary = if (it.ftpEnabled) {
                    "密码已更新，重启 FTP 后生效。"
                } else {
                    "密码已更新。"
                },
            )
        }
    }

    /**
     * 应用 FTP 配置（端口/用户名/被动段改了之后重启一次）。
     *
     * 与 [applySsh] 同一做法：停止再启动。vsftpd 不支持 reload，
     * 而且改端口必须重新 bind，重启是唯一正确的路径。
     */
    fun applyFtp() {
        if (!_state.value.ftpEnabled) return
        stopFtp()
        toggleFtp(true)
    }

    /**
     * 停止 FTP。
     *
     * 现在没有「会话句柄」可停 —— 服务在 App 进程内，由端口层持有。
     * 状态置位放在 `stopFtp()` 返回之后：停止本身可能耗时（要关监听 socket），
     * 先置位会让 UI 短暂显示「已停止」而服务其实还在监听。
     */
    private fun stopFtp() {
        viewModelScope.launch {
            port.stopFtp()
            _state.update { it.copy(ftpEnabled = false, summary = "FTP 已停止。") }
        }
    }

    // ── 辅助 ────────────────────────────────────────────────────────

    /** 清空日志（用户手动「清空」）。 */
    fun clearLog() {
        _state.update { it.copy(logLines = emptyList(), lastLine = null, logVersion = 0) }
    }

    /**
     * 写一行日志。
     *
     * ## 从「只留最后一行」改成环形缓冲（2026-11-06）
     *
     * 旧实现只保留 `lastLine` 一行。装环境时 apt 会打几千行，用户看到的
     * 永远只有「此刻在做什么」—— 一旦某一步失败，**失败原因在上一行
     * 就已经滚掉了**，而那一行才是他需要的。
     *
     * ## 为什么保留上限（[LOG_CAPACITY]）
     *
     * apt 一次装几十个包能打上万行。无上限会让 `_state` 越来越大、
     * 每帧重组都要遍历整个列表 —— 表现为「装到一半越来越卡」。
     */
    private fun publish(line: String) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return
        _state.update { st ->
            val next = if (st.logLines.size >= LOG_CAPACITY) {
                // 丢掉最早的那些，保留最近 LOG_CAPACITY 条。
                st.logLines.subList(st.logLines.size - LOG_CAPACITY + 1, st.logLines.size)
            } else {
                st.logLines
            }
            st.copy(
                lastLine = trimmed.take(200),
                logLines = next + trimmed.take(MAX_LOG_LINE_LENGTH),
                // 自增版本号：UI 用它作跟随引擎的 contentVersion，
                // 只有真的新增日志才触发滚动，普通重组不算。
                logVersion = st.logVersion + 1,
            )
        }
    }

    override fun onCleared() {
        // 页面销毁时把会话停掉，避免留下孤儿 sshd 占端口。
        stop()
        super.onCleared()
    }
}