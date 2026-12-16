package io.github.shaonialife.cardeck.shizuku

import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class MultiMotionObtainArgsTest {
    @Test
    fun singleTouchUsesTouchscreenSourceAndZeroFlags() {
        val args =
            buildMultiMotionObtainArgs(
                downTime = 1000L,
                eventTime = 1020L,
                action = MotionEvent.ACTION_DOWN,
                pointerCount = 1,
                actionIndex = 0,
            )
        assertEquals(1000L, args.downTime)
        assertEquals(1020L, args.eventTime)
        assertEquals(MotionEvent.ACTION_DOWN, args.action)
        assertEquals(1, args.pointerCount)
        assertEquals(0, args.metaState)
        assertEquals(0, args.buttonState)
        assertEquals(1f, args.xPrecision, 0f)
        assertEquals(1f, args.yPrecision, 0f)
        assertEquals(0, args.deviceId)
        assertEquals(0, args.edgeFlags)
        assertEquals(InputDevice.SOURCE_TOUCHSCREEN, args.source)
        assertEquals(0, args.flags)
    }

    @Test
    fun secondaryPointerShiftsActionIndexWithoutPollutingFlags() {
        val down =
            buildMultiMotionObtainArgs(
                downTime = 1000L,
                eventTime = 1050L,
                action = MotionEvent.ACTION_POINTER_DOWN,
                pointerCount = 2,
                actionIndex = 1,
            )
        assertEquals(
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            down.action,
        )
        assertEquals(0, down.edgeFlags)
        assertEquals(InputDevice.SOURCE_TOUCHSCREEN, down.source)
        assertEquals(0, down.flags)

        val up =
            buildMultiMotionObtainArgs(
                downTime = 1000L,
                eventTime = 1090L,
                action = MotionEvent.ACTION_POINTER_UP,
                pointerCount = 2,
                actionIndex = 1,
            )
        assertEquals(
            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            up.action,
        )
        assertEquals(0, up.flags)
    }

    @Test
    fun negativeActionIndexClampsToZero() {
        val args =
            buildMultiMotionObtainArgs(
                downTime = 1000L,
                eventTime = 1010L,
                action = MotionEvent.ACTION_POINTER_DOWN,
                pointerCount = 1,
                actionIndex = -1,
            )
        assertEquals(MotionEvent.ACTION_POINTER_DOWN, args.action)
        assertEquals(0, args.flags)
    }
}
