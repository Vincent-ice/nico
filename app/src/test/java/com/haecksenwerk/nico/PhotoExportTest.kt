package com.haecksenwerk.nico

import org.junit.Test
import org.junit.Assert.*

class PhotoExportTest {
    @Test fun dimensionsForZ30() {
        assertEquals(11136 to 3712, PhotoExport.dimensions(5568,3712,2f))
        assertEquals(5568 to 3712, PhotoExport.dimensions(5568,3712,1f))
        assertEquals(7405 to 3712, PhotoExport.dimensions(5568,3712,1.33f))
        assertEquals(5568 to 1856, PhotoExport.dimensions(5568,3712,2f,2))
    }
    @Test fun embeddedJpegAcrossReadBoundary() {
        val marker = byteArrayOf(-1,-40,-1)
        val data = ByteArray(65535) + marker + ByteArray(12) + marker
        assertEquals(listOf(65535L,65550L),PhotoExport.candidates(data.inputStream()))
        assertTrue(PhotoExport.candidates(ByteArray(20).inputStream()).isEmpty())
    }
}
