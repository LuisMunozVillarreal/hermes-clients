package com.lm3labs.hermesbridge

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Test

class EmbeddedNativeContractTest {
    @Test fun `shipped native backend has JNI entry points but no Android log sink or unused root tools`() {
        ZipFile(File("build/wireguard/tunnel-adapted.aar")).use { aar ->
            val native = aar.entries().asSequence().filter { it.name.endsWith(".so") }.toList()
            assertEquals(setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64"), native.map { it.name.split('/')[1] }.toSet())
            for (entry in native) {
                val symbols = aar.getInputStream(entry).use { String(it.readBytes(), Charsets.ISO_8859_1) }
                assertFalse("Native logs can disclose endpoints and peers: ${entry.name}", symbols.contains("__android_log_write"))
                assertEquals("Do not ship unused root backends", "libwg-go.so", entry.name.substringAfterLast('/'))
                assertTrue(symbols.contains("Java_com_wireguard_android_backend_GoBackend_wgTurnOn"))
            }
            assertEquals(4, native.size)
        }
    }
}
