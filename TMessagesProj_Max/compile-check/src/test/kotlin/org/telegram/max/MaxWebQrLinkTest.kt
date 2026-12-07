package org.telegram.max

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MaxWebQrLinkTest {
    @Test fun acceptsOnlyHttpsMaxWebAuthLinks() {
        val valid = listOf("https://max.ru/:auth/opaque", "https://www.max.ru/:auth?token=opaque")
        for (link in valid) assertEquals(link, MaxWebQrLink.parse(" $link "))
        for (link in listOf(
            "http://max.ru/:auth/opaque",
            "https://max.ru.evil.example/:auth/opaque",
            "https://web@max.ru/:auth/opaque",
            "https://max.ru:9443/:auth/opaque",
            "https://max.ru/:auth",
            "https://max.ru/join/opaque",
        )) assertNull(link, MaxWebQrLink.parse(link))
    }
}
