package com.githin.nikontransfer.cloud

import java.io.File
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Files an app keeps on the device: written whole or not at all. The new one is made beside the old
 * (`.<name>.tmp`, so one left by an app that was stopped is simply written over) and put in its
 * place in one step. One file is written by one thread at a time: two that keep the same file at
 * once would take each other's half-made one away.
 */
object KeptFile {
    private val locks = Array(64) { Any() }

    private fun lock(file: File) = locks[Math.floorMod(file.absolutePath.hashCode(), locks.size)]

    fun write(file: File, data: ByteArray) = write(file) { it.write(data) }

    /** [make] must not write another kept file. */
    fun write(file: File, make: (OutputStream) -> Unit) = synchronized(lock(file)) {
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        try {
            tmp.outputStream().use(make)
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    /** The same for what can be had again: not kept when that fails. */
    internal fun tryWrite(file: File, data: ByteArray) {
        try {
            file.parentFile?.mkdirs()
            write(file, data)
        } catch (_: java.io.IOException) {
        }
    }
}
