package io.github.shaonialife.cardeck.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerOnceCarDetectorTest {
    private val formalPkg = "wiki.once.car"
    private val e5Pkg = "wiki.once.car.e5"
    private val e5ExpPkg = "wiki.once.car.e5.exp"

    @Test
    fun parsesForeignDisplaysWithoutTouchingOwnOrLegacyDisplays() {
        val dump =
            """
            displayId=170, uniqueId='virtual:com.android.shell,2000,CarPlayDock@$e5Pkg,1'
            displayId=174, uniqueId='virtual:com.android.shell,2000,CarPlayDock@$formalPkg,2'
            displayId=175, uniqueId='virtual:com.android.shell,2000,CarPlayApp@$formalPkg,3'
            displayId=176, uniqueId='virtual:com.android.shell,2000,CarPlayMap@$e5ExpPkg,4'
            displayId=177, uniqueId='virtual:com.android.shell,2000,CarPlayDock,5'
            """.trimIndent()

        val foreign = PeerOnceCarDetector.parseForeignDisplays(dump, e5Pkg)
        assertEquals(3, foreign.size)
        assertEquals(listOf(174, 175, 176), foreign.map { it.displayId })
        assertEquals(listOf(formalPkg, formalPkg, e5ExpPkg), foreign.map { it.packageName })
    }

    @Test
    fun parsesOnlyActiveForeignCarPlayServices() {
        val dump =
            """
            ACTIVITY MANAGER SERVICES (dumpsys activity services)
              User 0 active services:
              * ServiceRecord{a1b2c3 u0 wiki.once.car/io.github.shaonialife.cardeck.service.CarPlayService}
                intent={cmp=wiki.once.car/io.github.shaonialife.cardeck.service.CarPlayService}
                packageName=wiki.once.car
                processName=wiki.once.car
                app=ProcessRecord{1234 9876:wiki.once.car/u0a312}
                isForeground=true foregroundId=1
              * ServiceRecord{d4e5f6 u0 wiki.once.car.e5/io.github.shaonialife.cardeck.service.CarPlayService}
                packageName=wiki.once.car.e5
                app=ProcessRecord{5678 1111:wiki.once.car.e5/u0a313}
                isForeground=true foregroundId=1
              * ServiceRecord{7890ab u0 wiki.once.car.e5.exp/io.github.shaonialife.cardeck.service.CarPlayService}
                packageName=wiki.once.car.e5.exp
                app=null
                isForeground=false
            """.trimIndent()

        assertEquals(setOf(formalPkg), PeerOnceCarDetector.parseActivePeerServices(dump, e5Pkg))
    }

    @Test
    fun mergesServiceAndDisplaySignalsIntoPeerConflicts() {
        val servicesDump =
            """
              * ServiceRecord{a1b2c3 u0 wiki.once.car/io.github.shaonialife.cardeck.service.CarPlayService}
                packageName=wiki.once.car
                app=ProcessRecord{1234 9876:wiki.once.car/u0a312}
                isForeground=true
            """.trimIndent()
        val displayDump =
            """
            displayId=180, uniqueId='virtual:com.android.shell,2000,CarPlayDock@wiki.once.car,8'
            displayId=181, uniqueId='virtual:com.android.shell,2000,CarPlayMap@wiki.once.car,9'
            displayId=182, uniqueId='virtual:com.android.shell,2000,CarPlayDock@wiki.once.car.e5.exp,10'
            """.trimIndent()

        val conflicts = PeerOnceCarDetector.detectConflicts(servicesDump, displayDump, e5Pkg)
        assertEquals(2, conflicts.size)
        assertEquals(formalPkg, conflicts[0].packageName)
        assertEquals("正式版 OnceCar", conflicts[0].displayName)
        assertTrue(conflicts[0].activeService)
        assertEquals(2, conflicts[0].displays.size)

        assertEquals(e5ExpPkg, conflicts[1].packageName)
        assertEquals("实验版 OnceCar-Exp", conflicts[1].displayName)
        assertFalse(conflicts[1].activeService)
        assertEquals(1, conflicts[1].displays.size)
    }

    @Test
    fun parseCarInputPidsStrictlyMatchesTargetPackageOnly() {
        val psOutput =
            """
              PID NAME
             4120 wiki.once.car:car_input
             4121 wiki.once.car.e5:car_input
             4122 wiki.once.car
             4123 io.github.shaonialife.cardeck:car_input
            """.trimIndent()

        assertEquals(listOf(4120), PeerOnceCarDetector.parseCarInputPids(psOutput, formalPkg))
        assertEquals(listOf(4121), PeerOnceCarDetector.parseCarInputPids(psOutput, e5Pkg))
    }

    @Test
    fun detectsAndroidNsdDuplicateRenamePattern() {
        assertTrue(PeerOnceCarDetector.isDuplicateServiceName("sender (2)"))
        assertTrue(PeerOnceCarDetector.isDuplicateServiceName("sender (12)"))
        assertFalse(PeerOnceCarDetector.isDuplicateServiceName("sender"))
        assertFalse(PeerOnceCarDetector.isDuplicateServiceName("sender (abc)"))
        assertFalse(PeerOnceCarDetector.isDuplicateServiceName("other (2)"))
    }

    @Test
    fun distinguishesRealDualAppMdnsConflictFromOwnStalePortCache() {
        // 复现单包重注册旧端口缓存（未改名为 sender (2)，且 42137 是自身旧端口）→ 不误报
        assertFalse(
            PeerOnceCarDetector.isLocalMdnsPeerConflict(
                registeredAsDuplicate = false,
                resolvedServiceName = "sender",
                resolvedHost = "198.51.100.76",
                resolvedPort = 42137,
                ownCurrentPort = 39761,
                ownRecentPorts = setOf(42137, 39761),
                resolvedMac = "02:00:00:00:00:11",
                ownRealMac = "02:00:00:00:00:11",
                localIpv4s = setOf("198.51.100.76"),
            ),
        )

        // 复现本实例被改名为 sender (2)，同机另有 sender 监听 41479 → 精确命中冲突
        assertTrue(
            PeerOnceCarDetector.isLocalMdnsPeerConflict(
                registeredAsDuplicate = true,
                resolvedServiceName = "sender",
                resolvedHost = "198.51.100.76",
                resolvedPort = 41479,
                ownCurrentPort = 42043,
                ownRecentPorts = setOf(42137, 39761, 42043),
                resolvedMac = "02:00:00:00:00:11",
                ownRealMac = "02:00:00:00:00:11",
                localIpv4s = setOf("198.51.100.76"),
            ),
        )

        // 自身快切重启残留端口即使短暂触发改名也不误报
        assertFalse(
            PeerOnceCarDetector.isLocalMdnsPeerConflict(
                registeredAsDuplicate = true,
                resolvedServiceName = "sender",
                resolvedHost = "198.51.100.76",
                resolvedPort = 42043,
                ownCurrentPort = 42045,
                ownRecentPorts = setOf(42043, 42045),
                resolvedMac = "02:00:00:00:00:11",
                ownRealMac = "02:00:00:00:00:11",
                localIpv4s = setOf("198.51.100.76"),
            ),
        )

        // 同热点另一台不同手机的 sender（IP 与 MAC 均不同）不报本机双开冲突
        assertFalse(
            PeerOnceCarDetector.isLocalMdnsPeerConflict(
                registeredAsDuplicate = true,
                resolvedServiceName = "sender",
                resolvedHost = "198.51.100.88",
                resolvedPort = 41479,
                ownCurrentPort = 42043,
                ownRecentPorts = setOf(42043),
                resolvedMac = "02:00:00:00:00:22",
                ownRealMac = "02:00:00:00:00:11",
                localIpv4s = setOf("198.51.100.76"),
            ),
        )
    }

    @Test
    fun mapsWikiOnceCarPackagesToDistinctLabels() {
        assertEquals("OnceCar", PeerOnceCarDetector.branchLabel(formalPkg))
        assertEquals("E5", PeerOnceCarDetector.branchLabel(e5Pkg))
        assertEquals("E5-Exp", PeerOnceCarDetector.branchLabel(e5ExpPkg))
        assertEquals("测试版 OnceCar-E5", PeerOnceCarDetector.describePackage(e5Pkg))
        assertEquals("正式版 OnceCar", PeerOnceCarDetector.describePackage(formalPkg))
    }
}
