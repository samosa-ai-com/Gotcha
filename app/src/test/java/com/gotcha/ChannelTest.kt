package com.gotcha

import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelTest {

    @Test
    fun `the F-Droid build reports its version with a +fd suffix`() {
        assertEquals("2.1.2+fd", Channel.reportedVersion("2.1.2", Channel.FDROID))
    }

    @Test
    fun `the GitHub build reports its version name unchanged`() {
        assertEquals("2.1.2", Channel.reportedVersion("2.1.2", Channel.GITHUB))
    }
}
