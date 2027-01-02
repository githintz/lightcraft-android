package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class KeptFileTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `a file kept by many at once is always one of them, whole`() {
        val f = File(temp, "index.enc")
        val pool = Executors.newFixedThreadPool(8)
        try {
            pool.invokeAll(List(8) { n ->
                Callable {
                    repeat(150) {
                        KeptFile.write(f, ByteArray(20_000 + n * 1000) { n.toByte() })
                        val b = f.readBytes()
                        assertEquals(20_000 + b[0] * 1000, b.size)
                        assertEquals(setOf(b[0]), b.toSet())
                    }
                }
            }).forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        assertEquals(listOf("index.enc"), temp.list()!!.toList())
    }

    @Test
    fun `one that fails partway leaves the old file`() {
        val f = File(temp, "index.enc")
        KeptFile.write(f, byteArrayOf(1, 2, 3))
        assertFailsWith<IOException> { KeptFile.write(f) { it.write(9); throw IOException("no room") } }
        assertContentEquals(byteArrayOf(1, 2, 3), f.readBytes())
        assertEquals(listOf("index.enc"), temp.list()!!.toList())
    }
}
