package io.github.shaonialife.cardeck.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class HidNavigationTest {
    @Test
    fun parsesWheelAndButtonDescriptorAndProducesStepAndEdgeKeys() {
        HidNavigation.reset()
        // Generic Desktop(0x01) Wheel(0x38) 8-bit signed (-127..127) + Button(0x09) 1..2 (select/back)
        val descriptor =
            byteArrayOf(
                0x05, 0x01, // Usage Page (Generic Desktop)
                0x09, 0x38, // Usage (Wheel)
                0x15, 0x81.toByte(), // Logical Min (-127)
                0x25, 0x7F, // Logical Max (127)
                0x75, 0x08, // Report Size (8)
                0x95.toByte(), 0x01, // Report Count (1)
                0x81.toByte(), 0x06, // Input (Data, Var, Rel)
                0x05, 0x09, // Usage Page (Button)
                0x19, 0x01, // Usage Min (1)
                0x29, 0x02, // Usage Max (2)
                0x15, 0x00, // Logical Min (0)
                0x25, 0x01, // Logical Max (1)
                0x75, 0x01, // Report Size (1)
                0x95.toByte(), 0x02, // Report Count (2)
                0x81.toByte(), 0x02, // Input (Data, Var, Abs)
            )
        val navMap = HidNavigation.parseDescriptor(descriptor)
        assertNotNull(navMap)

        // 顺时针拧 2 格 + 按下确认键
        val step1 = HidNavigation.parseReport("knob-1", navMap!!, byteArrayOf(0x02, 0x01))
        assertEquals(
            listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN),
            step1,
        )

        // 保持确认键按住、旋钮不动 → 边沿不重复触发
        val hold = HidNavigation.parseReport("knob-1", navMap, byteArrayOf(0x00, 0x01))
        assertEquals(emptyList<Int>(), hold)

        // 逆时针拧 10 格（钳制上限 5 步）+ 按下返回键
        val step2 = HidNavigation.parseReport("knob-1", navMap, byteArrayOf((-10).toByte(), 0x02))
        assertEquals(
            listOf(
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_UP,
            ),
            step2,
        )
    }

    @Test
    fun ignoresConsumerMediaDescriptor() {
        val consumerDescriptor =
            byteArrayOf(
                0x05, 0x0C, // Usage Page (Consumer)
                0x09, 0x01, // Usage (Consumer Control)
                0xA1.toByte(), 0x01, // Collection (Application)
                0x09, 0xB5.toByte(), // Usage (Next Track)
                0x75, 0x08,
                0x95.toByte(), 0x01,
                0x81.toByte(), 0x00,
                0xC0.toByte(),
            )
        assertNull(HidNavigation.parseDescriptor(consumerDescriptor))
    }
}
