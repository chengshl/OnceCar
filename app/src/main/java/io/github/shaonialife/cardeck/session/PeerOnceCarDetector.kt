package io.github.shaonialife.cardeck.session

/**
 * 同机多安装包 OnceCar/CarDeck 并发运行冲突探测器（纯函数，无 Android 框架依赖）。
 *
 * 实车根因（2026-12-17 别克 E5 日志）：同一台手机同时运行正式版 `wiki.once.car` 与测试版
 * `wiki.once.car.e5` 时，两者共享本机蓝牙 MAC、车机热点 IP 与 `_carplay-ctrl._tcp` 服务名 `sender`，
 * 会互相争抢车机 RFCOMM/AirPlay、系统唯一的 MediaProjection（导致无声）及虚拟屏，表现为
 * 频繁断连、mDNS 被系统改名为 `sender (2)` 及车机 0 字节 iAP2 无响应。
 */
internal object PeerOnceCarDetector {
    data class ForeignDisplay(
        val displayId: Int,
        val kind: String,
        val packageName: String,
    )

    data class PeerConflict(
        val packageName: String,
        val displayName: String,
        val activeService: Boolean,
        val displays: List<ForeignDisplay>,
    )

    private val kinds = setOf("CarPlayDock", "CarPlayApp", "CarPlayAppHi", "CarPlayMap", "CarPlayPinned")
    private val packagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
    private val displayEntry = Regex("""displayId=(\d+),\s*uniqueId='([^']*)'""")
    private val scopedKindInUniqueId =
        Regex("""(?:^|,)(CarPlay(?:Dock|AppHi|App|Map|Pinned))@([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)(?:,|$)""")
    private val serviceRecordSplit = Regex("""(?m)^\s*\*\s+ServiceRecord\{""")
    private val serviceHeaderPackage = Regex("""\bu\d+\s+([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)/[^\s}]+""")
    private val serviceFieldPackage = Regex("""\bpackageName=([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)\b""")
    private val psLinePattern = Regex("""^\s*(\d+)\s+(\S+)(?:\s|$)""")

    fun branchLabel(packageName: String): String =
        when (packageName) {
            "wiki.once.car" -> "OnceCar"
            "wiki.once.car.e5" -> "E5"
            "wiki.once.car.e5.exp" -> "E5-Exp"
            "io.github.buick.e5.cardeck" -> "E5"
            "io.github.buick.e5.cardeck.exp" -> "E5-Exp"
            "io.github.buick.main.cardeck" -> "Buick"
            "io.github.buick.main.cardeck.exp" -> "Exp"
            "io.github.buick.test.cardeck" -> "Test"
            "io.github.shaonialife.cardeck" -> "CarDeck"
            else -> "OnceCar"
        }

    fun describePackage(packageName: String): String =
        when (packageName) {
            "wiki.once.car" -> "正式版 OnceCar"
            "wiki.once.car.e5" -> "测试版 OnceCar-E5"
            "wiki.once.car.e5.exp" -> "实验版 OnceCar-Exp"
            "io.github.buick.e5.cardeck" -> "旧版 E5"
            "io.github.buick.e5.cardeck.exp" -> "旧版 E5-Exp"
            "io.github.buick.main.cardeck" -> "旧版 Buick"
            "io.github.buick.main.cardeck.exp" -> "旧版 Exp"
            "io.github.buick.test.cardeck" -> "旧版 Test"
            "io.github.shaonialife.cardeck" -> "CarDeck"
            else -> packageName
        }

    /**
     * 解析 `dumpsys display` 中由本机其他安装包创建的 CarPlay 虚拟屏。
     * 仅识别带 `@<packageName>` 归属后缀的屏，不误判无归属历史屏或本包虚拟屏。
     */
    fun parseForeignDisplays(
        displayDump: String,
        ownPackageName: String,
    ): List<ForeignDisplay> {
        if (!packagePattern.matches(ownPackageName)) return emptyList()
        return displayEntry
            .findAll(displayDump)
            .mapNotNull { match ->
                val displayId = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val uniqueId = match.groupValues[2]
                val scoped = scopedKindInUniqueId.find(uniqueId) ?: return@mapNotNull null
                val kind = scoped.groupValues[1]
                val ownerPkg = scoped.groupValues[2]
                if (kind !in kinds || ownerPkg == ownPackageName) return@mapNotNull null
                ForeignDisplay(displayId = displayId, kind = kind, packageName = ownerPkg)
            }.distinctBy { it.displayId }
            .toList()
    }

    /**
     * 解析 `dumpsys activity services CarPlayService` 输出中仍在运行的其他包保活服务。
     * 过滤掉 `app=null` 的已停止残留记录，避免误报。
     */
    fun parseActivePeerServices(
        servicesDump: String,
        ownPackageName: String,
    ): Set<String> {
        if (!packagePattern.matches(ownPackageName)) return emptySet()
        val blocks = serviceRecordSplit.split(servicesDump).drop(1)
        val active = LinkedHashSet<String>()
        for (block in blocks) {
            if (!block.contains("CarPlayService")) continue
            val pkg =
                serviceFieldPackage.find(block)?.groupValues?.get(1)
                    ?: serviceHeaderPackage.find(block)?.groupValues?.get(1)
                    ?: continue
            if (pkg == ownPackageName) continue
            val hasLiveProcess = block.contains("app=ProcessRecord{")
            val isForeground = block.contains("isForeground=true")
            if (hasLiveProcess || isForeground) {
                active.add(pkg)
            }
        }
        return active
    }

    /** 汇总正在运行的同机其他 OnceCar 实例（活跃保活服务或持有 CarPlay 虚拟屏）。 */
    fun detectConflicts(
        servicesDump: String,
        displayDump: String,
        ownPackageName: String,
    ): List<PeerConflict> {
        val activeServices = parseActivePeerServices(servicesDump, ownPackageName)
        val displaysByPackage = parseForeignDisplays(displayDump, ownPackageName).groupBy { it.packageName }
        val allPackages = (activeServices + displaysByPackage.keys).distinct()
        return allPackages
            .map { pkg ->
                PeerConflict(
                    packageName = pkg,
                    displayName = describePackage(pkg),
                    activeService = pkg in activeServices,
                    displays = displaysByPackage[pkg].orEmpty(),
                )
            }.sortedWith(
                compareByDescending<PeerConflict> { it.activeService }
                    .thenByDescending { it.displays.size }
                    .thenBy { it.packageName },
            )
    }

    /**
     * 精确解析 `ps -A -o PID,NAME` 中属于目标包的 Shizuku UserService（`<pkg>:car_input`）PID。
     * 严格要求全名相等，防止 `wiki.once.car` 误伤 `wiki.once.car.e5:car_input`。
     */
    fun parseCarInputPids(
        psOutput: String,
        targetPackageName: String,
    ): List<Int> {
        if (!packagePattern.matches(targetPackageName)) return emptyList()
        val expectedName = "$targetPackageName:car_input"
        return psOutput
            .lineSequence()
            .mapNotNull { line ->
                val match = psLinePattern.find(line) ?: return@mapNotNull null
                val pid = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val procName = match.groupValues[2]
                if (procName == expectedName) pid else null
            }.distinct()
            .toList()
    }

    /** 判断 Android NSD 是否因同名冲突将注册名改写为 `sender (2)` 这类带序号后缀的名称。 */
    fun isDuplicateServiceName(
        registeredName: String,
        expectedBaseName: String = "sender",
    ): Boolean {
        if (registeredName == expectedBaseName) return false
        val suffix = registeredName.removePrefix("$expectedBaseName (")
        if (suffix.length == registeredName.length || !suffix.endsWith(")")) return false
        val number = suffix.dropLast(1)
        return number.isNotEmpty() && number.all { it.isDigit() }
    }

    /**
     * 运行时 mDNS 同机双开冲突判定：
     * 仅在以下条件同时满足时触发，杜绝单包重注册旧端口缓存导致的误报：
     *  1. 本实例已被 NSD 重命名为 `sender (N)`（或同网同时扫到 `sender` 与 `sender (N)`）；
     *  2. 解析到的 `sender` 端口既不是本实例当前监听端口，也不在本实例近期开过的旧端口集合内；
     *  3. `sender` 的 TXT `id` 等于本机真实蓝牙 MAC，或解析 IP 命中本机物理 Wi-Fi IPv4。
     */
    fun isLocalMdnsPeerConflict(
        registeredAsDuplicate: Boolean,
        resolvedServiceName: String,
        resolvedHost: String?,
        resolvedPort: Int,
        ownCurrentPort: Int,
        ownRecentPorts: Set<Int>,
        resolvedMac: String?,
        ownRealMac: String?,
        localIpv4s: Set<String>,
        expectedBaseName: String = "sender",
    ): Boolean {
        if (!registeredAsDuplicate) return false
        if (resolvedServiceName != expectedBaseName) return false
        if (resolvedPort <= 0 || resolvedPort == ownCurrentPort || resolvedPort in ownRecentPorts) return false
        val sameMac = !ownRealMac.isNullOrBlank() && resolvedMac.equals(ownRealMac, ignoreCase = true)
        val sameHost = !resolvedHost.isNullOrBlank() && resolvedHost in localIpv4s
        return sameMac || sameHost
    }
}
