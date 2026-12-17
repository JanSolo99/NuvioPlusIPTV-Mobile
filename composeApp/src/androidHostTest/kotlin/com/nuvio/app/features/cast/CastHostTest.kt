package com.nuvio.app.features.cast

import kotlin.test.Test
import kotlin.test.assertNull

class CastHostTest {
    @Test
    fun playerCanRequestCastBeforeAnAndroidHostExists() {
        // No main dispatcher or Android context exists in a plain JVM player test.
        assertNull(platformCastEngine())
    }
}
