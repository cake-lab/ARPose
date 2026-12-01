package com.harsh.arpose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GripperMessageTest {
    @Test fun formatsAndClamps() {
        assertEquals("{\"gripper\":0.0000}", GripperMessage.json(0f))
        assertEquals("{\"gripper\":0.4000}", GripperMessage.json(0.4f))
        assertEquals("{\"gripper\":1.0000}", GripperMessage.json(1f))
        assertEquals("{\"gripper\":1.0000}", GripperMessage.json(1.7f))
        assertEquals("{\"gripper\":0.0000}", GripperMessage.json(-0.2f))
    }
    @Test fun rejectsNonFinite() {
        assertNull(GripperMessage.json(Float.NaN))
        assertNull(GripperMessage.json(Float.POSITIVE_INFINITY))
    }
    @Test fun usesDotDecimalSeparatorInAnyLocale() {
        val old = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("{\"gripper\":0.5000}", GripperMessage.json(0.5f))
        } finally { java.util.Locale.setDefault(old) }
    }
}
