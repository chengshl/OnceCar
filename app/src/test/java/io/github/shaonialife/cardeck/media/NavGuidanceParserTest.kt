package io.github.shaonialife.cardeck.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NavGuidanceParserTest {
    @Test
    fun parsesCombinedDistanceAndTurnWithEta() {
        val parsed =
            NavNotificationParser.parse(
                listOf("高德地图", "前方300米右转进入世纪大道", "剩余 12公里 23分钟"),
            )
        assertNotNull(parsed)
        assertEquals("300米", parsed!!.distance)
        assertEquals("右转进入世纪大道", parsed.instruction)
        assertEquals("剩余 12公里 23分钟", parsed.eta)
    }

    @Test
    fun parsesSeparateDistanceAndActionLines() {
        val parsed =
            NavNotificationParser.parse(
                listOf("1.2公里", "靠左进入延安高架路", "预计18:40到达"),
            )
        assertNotNull(parsed)
        assertEquals("1.2公里", parsed!!.distance)
        assertEquals("靠左进入延安高架路", parsed.instruction)
        assertEquals("预计18:40到达", parsed.eta)
    }

    @Test
    fun ignoresGenericNonNavigationNotifications() {
        assertNull(NavNotificationParser.parse(listOf("高德地图", "正在导航")))
        assertNull(NavNotificationParser.parse(listOf("高德地图", "限时打车券已到账")))
    }
}
