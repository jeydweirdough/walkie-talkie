package app.walkie.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EndpointNameTest {
    @Test fun roundTrip() {
        val name = EndpointName("0a1b2c3d", "Stage Left")
        assertEquals(name, EndpointName.decode(name.encode()))
    }

    @Test fun rejectsForeignOrMalformedNames() {
        assertNull(EndpointName.decode("Pixel 7"))
        assertNull(EndpointName.decode("2|0a1b2c3d|Ana"))
        assertNull(EndpointName.decode("1|XYZ|Ana"))
        assertNull(EndpointName.decode("1|0a1b2c3d| "))
    }
}
