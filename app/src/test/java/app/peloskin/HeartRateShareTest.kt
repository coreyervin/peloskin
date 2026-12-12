package app.peloskin

import app.peloskin.domain.MonitorRoute
import app.peloskin.domain.MonitorRouting
import org.junit.Assert.assertEquals
import org.junit.Test

class HeartRateShareTest {
    @Test fun connectedStrapIsUsedDirectly() {
        assertEquals(MonitorRoute.Shared, MonitorRouting.route("AA:BB", setOf("AA:BB"), canScan = true))
        assertEquals(MonitorRoute.Shared, MonitorRouting.route("AA:BB", setOf("AA:BB"), canScan = false))
    }

    @Test fun advertisingStrapIsScannedFor() {
        assertEquals(MonitorRoute.Scan, MonitorRouting.route("AA:BB", setOf("CC:DD"), canScan = true))
        assertEquals(MonitorRoute.Wait, MonitorRouting.route("AA:BB", emptySet(), canScan = false))
    }
}
