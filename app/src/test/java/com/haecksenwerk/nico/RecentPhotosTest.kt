package com.haecksenwerk.nico

import com.haecksenwerk.nico.ptp.PtpObjectInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RecentPhotosTest {
    private fun shot(i: Long, name: String = "$i.JPG", folder: Long = 0L) =
        PtpObjectInfo(i,1L,0x3801,200L,20L,20,10,folder,name,i.toString().padStart(7,'0'))

    @Test fun firstPhotoAndPagesAreBoundedInBothDirections() = runBlocking {
        for (descending in listOf(true,false)) {
            var reads = 0
            val c = RecentPhotos(listOf(1L), { _,_ ->
                LongArray(10000) { if (descending) 10000L-it else it+1L }
            }, { reads++; shot(it) })
            c.nextPage(1) { true }
            assertEquals(10000L,c.photos.first().handle)
            assertTrue(reads <= 2)
            c.nextPage(9) { true }
            assertEquals(10,c.photos.size)
            assertTrue(reads <= 11)
            c.nextPage { true }
            assertEquals((10000L downTo 9981L).toList(),c.photos.map { it.handle })
        }
    }

    @Test fun groupPairsAndSkipMovies() = runBlocking {
        val c = RecentPhotos(listOf(1L), { _,_ -> longArrayOf(1,2,3,4) }, {
            shot(it,listOf("1.JPG","2.JPG","2.NEF","3.MOV")[it.toInt()-1])
        })
        c.nextPage { true }
        assertEquals(listOf("2.JPG","1.JPG"),c.photos.map { it.filename })
        assertFalse(c.more)
    }

    @Test fun selectionCrossesPageBoundaryAndCancelsStaleFrames() {
        val s = PhotoSelection()
        val token = s.generation
        assertFalse(s.move(-1,2,true))
        assertTrue(s.move(1,2,true))
        assertNotEquals(token,s.generation)
        s.detail()
        assertTrue(s.move(1,2,true))
        assertTrue(s.pendingAdvance)
        s.finishPage(3)
        assertEquals(2,s.index)
        assertFalse(s.hd)
        assertFalse(s.move(1,3,false))
        assertTrue(s.move(-1,3,false))
        assertEquals(1,s.index)
    }
}
