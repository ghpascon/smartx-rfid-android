package com.smartx.rfid.tags

import com.smartx.rfid.core.RfidTag
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TagCollectorTest {

    private fun tag(epc: String, rssi: String = "-50") = RfidTag(epc = epc, rssi = rssi)

    @Test
    fun `deduplicates by epc and counts reads`() = runTest {
        val collector = TagCollector(backgroundScope)
        collector.add(tag("E200", "-60"))
        collector.add(tag("E200", "-40"))
        collector.add(tag("E201"))

        val snapshot = collector.snapshot()
        assertEquals(2, snapshot.size)
        val first = snapshot.first { it.epc == "E200" }
        assertEquals(2, first.readCount)
        assertEquals("-40", first.rssi)
        assertEquals(2, collector.count)
    }

    @Test
    fun `later embedded data fills missing tid without discarding it on partial reads`() = runTest {
        val collector = TagCollector(backgroundScope)
        collector.add(RfidTag(epc = "E200", readCount = 1))
        collector.add(RfidTag(epc = "E200", tid = "E2801191", readCount = 1))
        collector.add(RfidTag(epc = "E200", readCount = 1))

        val saved = collector.snapshot().single()
        assertEquals("E2801191", saved.tid)
        assertEquals(3, saved.readCount)
    }

    @Test
    fun `splits appended tid from epc and deduplicates corrected readings`() = runTest {
        val collector = TagCollector(backgroundScope)
        val epc = "3FB400000000000000000001"
        val tid = "E28011B0200067DB890B03E3"

        assertTrue(collector.add(RfidTag(epc = "${epc.lowercase()}$tid", tid = tid)))
        assertTrue(collector.add(RfidTag(epc = epc, tid = tid)))

        val saved = collector.snapshot().single()
        assertEquals(epc, saved.epc)
        assertEquals(tid, saved.tid)
        assertEquals(2, saved.readCount)
    }

    @Test
    fun `ignores data after 24 chars when it starts with E280 even if tid differs or is blank`() = runTest {
        val collector = TagCollector(backgroundScope)
        val epc = "3FB400000000000000000001"
        val appended = "${epc}E28011B0200067DB890B03E3"

        assertTrue(collector.add(RfidTag(epc = appended, tid = "E28011B0200067DB890B03E2")))
        assertTrue(collector.add(RfidTag(epc = appended.lowercase())))
        val saved = collector.snapshot().single()
        assertEquals(epc, saved.epc)
        assertEquals(2, saved.readCount)
    }

    @Test
    fun `keeps long epc when data after 24 chars is not a tid prefix`() = runTest {
        val collector = TagCollector(backgroundScope)
        val epc = "3FB400000000000000000001AABBCCDD"

        assertTrue(collector.add(RfidTag(epc = epc)))
        assertEquals(epc, collector.snapshot().single().epc)
    }

    @Test
    fun `keeps exactly 24 char epc that itself starts with E280`() = runTest {
        val collector = TagCollector(backgroundScope)
        val epc = "E28011B0200067DB890B03E3"

        assertTrue(collector.add(RfidTag(epc = epc)))
        assertEquals(epc, collector.snapshot().single().epc)
    }

    @Test
    fun `drops blank epc and canonicalizes whitespace and case before filtering`() = runTest {
        val collector = TagCollector(backgroundScope)
        collector.filter = TagFilter(prefixes = listOf("3FB4"))

        assertFalse(collector.add(RfidTag(epc = "   ")))
        assertTrue(collector.add(RfidTag(epc = " 3fb4 0000 ", tid = " e280 11 ")))
        assertEquals("3FB40000", collector.snapshot().single().epc)
        assertEquals("E28011", collector.snapshot().single().tid)
    }

    @Test
    fun `filter rejects by prefix and rssi`() = runTest {
        val collector = TagCollector(backgroundScope)
        collector.filter = TagFilter(prefixes = listOf("e2"), minRssi = -70)

        assertTrue(collector.add(tag("E200", "-60")))
        assertFalse(collector.add(tag("3000", "-60")))   // prefixo diferente
        assertFalse(collector.add(tag("E201", "-80")))   // RSSI baixo
        assertTrue(collector.add(tag("E202", "")))        // RSSI não numérico passa
        assertEquals(2, collector.count)
    }

    @Test
    fun `tags state is throttled and published when dirty`() = runTest {
        val collector = TagCollector(backgroundScope, refreshIntervalMs = 200)
        collector.attach(flowOf())          // inicia o ticker
        runCurrent()

        collector.add(tag("E200"))
        assertTrue(collector.tags.value.isEmpty())   // ainda não publicou

        advanceTimeBy(250)
        assertEquals(1, collector.tags.value.size)
    }

    @Test
    fun `clear empties everything`() = runTest {
        val collector = TagCollector(backgroundScope, refreshIntervalMs = 100)
        collector.attach(flowOf())
        collector.add(tag("E200"))
        advanceTimeBy(150)
        assertEquals(1, collector.tags.value.size)

        collector.clear()
        assertEquals(0, collector.count)
        assertTrue(collector.tags.value.isEmpty())
    }

    @Test
    fun `attach consumes source flow`() = runTest {
        val collector = TagCollector(backgroundScope)
        collector.attach(flowOf(tag("A"), tag("B"), tag("A")))
        runCurrent()
        assertEquals(2, collector.count)
    }
}
