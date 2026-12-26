package com.barkfluff.client.viewer

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoPageLoadTest {
    @Test
    fun `missing preview waits for selection and repeated renders do not reload`() {
        var loads = 0
        val page = PhotoPageLoad { loads++ }
        page.requestOriginal()
        assertEquals(0, loads)
        page.select()
        page.select()
        page.leave()
        page.select()
        assertEquals(1, loads)
    }

    @Test
    fun `late preview failure waits until the user comes back`() {
        var loads = 0
        val page = PhotoPageLoad { loads++ }
        page.select()
        page.leave()
        page.requestOriginal()
        assertEquals(0, loads)
        page.select()
        assertEquals(1, loads)
    }

    @Test
    fun `preview failure and explicit retry on selected page start immediately`() {
        var loads = 0
        val page = PhotoPageLoad { loads++ }
        page.select()
        assertEquals(0, loads)
        page.requestOriginal()
        assertEquals(1, loads)
        page.requestOriginal()
        assertEquals(2, loads)
    }
}
