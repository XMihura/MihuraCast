package dev.luma.cast

import dev.luma.cast.network.WifiBand
import dev.luma.cast.network.wifiBand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiBandTest {
    @Test fun identifiesTheCurrentRadioAndOmitsUnknownFrequencies() {
        assertEquals(WifiBand.GHZ_2_4, wifiBand(2462))
        assertEquals(WifiBand.GHZ_5, wifiBand(5320))
        assertEquals(WifiBand.GHZ_6, wifiBand(5955))
        assertNull(wifiBand(-1))
        assertNull(wifiBand(0))
        assertNull(wifiBand(3500))
    }
}
