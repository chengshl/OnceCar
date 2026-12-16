package io.github.shaonialife.cardeck.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavShortcutPrefsTest {
    @Test
    fun parsesNameAndCoordinatesAndSwapsLonLat() {
        val dest = NavShortcutPrefs.parseDestinationInput("星河湾 121.4737,31.2304", "家")
        assertNotNull(dest)
        assertEquals("星河湾", dest!!.name)
        assertEquals(31.2304, dest.lat!!, 1e-4)
        assertEquals(121.4737, dest.lon!!, 1e-4)
    }

    @Test
    fun parsesShareUrlCoordinates() {
        val dest =
            NavShortcutPrefs.parseDestinationInput(
                "https://uri.amap.com/navigation?lat=31.2304&lon=121.4737&poiname=%E5%85%AC%E5%8F%B8",
                "公司",
            )
        assertNotNull(dest)
        assertEquals("公司", dest!!.name)
        assertEquals(31.2304, dest.lat!!, 1e-4)
        assertEquals(121.4737, dest.lon!!, 1e-4)

        val baidu =
            NavShortcutPrefs.parseDestinationInput(
                "https://api.map.baidu.com/marker?location=31.2304,121.4737&title=%E5%BC%A0%E6%B1%9F%E9%AB%98%E7%A7%91",
                "公司",
            )
        assertNotNull(baidu)
        assertEquals("张江高科", baidu!!.name)
        assertEquals(31.2304, baidu.lat!!, 1e-4)
        assertEquals(121.4737, baidu.lon!!, 1e-4)
    }

    @Test
    fun parsesPlainNameAndBlankInput() {
        val plain = NavShortcutPrefs.parseDestinationInput("陆家嘴环路1000号", "公司")
        assertNotNull(plain)
        assertEquals("陆家嘴环路1000号", plain!!.name)
        assertNull(plain.lat)
        assertNull(NavShortcutPrefs.parseDestinationInput("   ", "家"))
    }

    @Test
    fun ucarDoesNotUseOrdinaryAmapUri() {
        assertTrue(NavShortcutPrefs.usesNativeAmapNavigation("com.autonavi.minimap", true))
        assertTrue(!NavShortcutPrefs.usesNativeAmapNavigation("com.autonavi.minimap", false))
        assertTrue(!NavShortcutPrefs.usesNativeAmapNavigation("com.baidu.BaiduMap", true))
    }

    @Test
    fun buildsAmapAndBaiduNavigationUrisAndShellCommand() {
        val withCoords = NavShortcutPrefs.Destination("星河湾", 31.2304, 121.4737)
        val amapNavi = NavShortcutPrefs.buildNavigationUri("com.autonavi.minimap", withCoords, "家")
        assertTrue(amapNavi.startsWith("amapuri://navi?"))
        assertTrue(amapNavi.contains("lat=31.2304&lon=121.4737"))

        val amapFallback = NavShortcutPrefs.buildNavigationUri("com.autonavi.minimap", null, "家")
        assertTrue(amapFallback.startsWith("amapuri://route/plan/?"))

        val baiduNavi = NavShortcutPrefs.buildNavigationUri("com.baidu.BaiduMap", withCoords, "公司")
        assertTrue(baiduNavi.startsWith("baidumap://map/navi?location=31.2304,121.4737"))

        val cmd = MapLaunchResolver.navigationCommand("com.autonavi.minimap", amapNavi, 129)
        assertTrue(cmd.contains("--display 129"))
        assertTrue(cmd.contains("-p 'com.autonavi.minimap'"))
    }
}
