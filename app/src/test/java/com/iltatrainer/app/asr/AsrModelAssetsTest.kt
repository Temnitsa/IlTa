package com.iltatrainer.app.asr

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the bundled Moonshine model files (plain JVM test, no device needed).
 *
 * The model revision must match what the pinned `ai.moonshine:moonshine-voice:0.1.6` native
 * library was built against. The `quantized_26_11_07` encoder added `cache` / `cache_valid`
 * graph inputs that 0.1.6 does not feed, so every transcription failed at runtime with
 * ONNX Runtime's "Missing Input: cache". That regression shipped in 3.8.0 and is fixed by
 * keeping `quantized_26_11_02`; the SHA-256 pin below is the cheap way to catch a future
 * asset swap before it reaches a device.
 *
 * Regenerate the bundled files from
 * `https://download.moonshine.ai/model/tiny-streaming-en/quantized_26_11_02/` and update both
 * [AsrEngine.MODEL_FILES] and [EXPECTED_ENCODER_SHA256] together.
 */
class AsrModelAssetsTest {

    private val modelDir = File("src/main/assets/moonshine/tiny-streaming-en")

    @Test
    fun bundledFilesMatchExpectedSizes() {
        assertTrue("model asset directory is missing: ${modelDir.absolutePath}", modelDir.isDirectory)
        for ((name, expectedSize) in AsrEngine.MODEL_FILES) {
            val file = File(modelDir, name)
            assertTrue("missing bundled model file: $name", file.isFile)
            assertEquals("unexpected size of $name", expectedSize, file.length())
        }
    }

    @Test
    fun encoderIsTheSdkCompatibleRevision() {
        val encoder = File(modelDir, "encoder.ort")
        assertTrue("missing bundled encoder: ${encoder.absolutePath}", encoder.isFile)
        assertEquals(
            "encoder.ort does not match the model revision compatible with moonshine-voice 0.1.6",
            EXPECTED_ENCODER_SHA256,
            sha256(encoder),
        )

        // The 26_11_07 encoder (incompatible with the pinned SDK) carries these graph tensors.
        // Their absence is what the passing on-device tests rely on.
        val bytes = encoder.readBytes()
        assertFalse(
            "encoder.ort expects a cache input the pinned Moonshine SDK cannot provide",
            bytes.containsAscii("cache_valid"),
        )
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun ByteArray.containsAscii(text: String): Boolean {
        val needle = text.toByteArray(Charsets.US_ASCII)
        if (needle.isEmpty() || needle.size > size) return false
        outer@ for (start in 0..size - needle.size) {
            for (index in needle.indices) {
                if (this[start + index] != needle[index]) continue@outer
            }
            return true
        }
        return false
    }

    private companion object {
        const val EXPECTED_ENCODER_SHA256 =
            "617e403b2aae48f2474e0b148bf835deb9510bc8692efeabfe27203959a3256e"
    }
}
