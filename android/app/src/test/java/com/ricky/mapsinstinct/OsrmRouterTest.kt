package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OsrmRouterTest {

    @Test fun buildsFootUrlWithLonLatOrder() {
        val url = OsrmRouter().buildUrl(GeoPoint(35.0, 139.0), GeoPoint(35.1, 139.1))
        assertTrue(url.startsWith("https://router.project-osrm.org/route/v1/foot/139.0,35.0;139.1,35.1"))
    }
}
