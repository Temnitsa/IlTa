package com.iltatrainer.app.asr

import java.io.File
import java.io.IOException

/**
 * Minimal, dependency-free RIFF/WAVE reader used by [AsrEngine].
 *
 * The cards UI records a short answer with `AudioRecord` and saves it as a WAV file;
 * Moonshine wants mono float samples in `[-1, 1]`, so this converts the file into that
 * form. Recordings are normally 16 kHz mono PCM16, but PCM 8/24/32-bit and 32-bit
 * IEEE float at any common sample rate are accepted too. Multi-channel files are
 * mixed down to mono. The native engine resamples to 16 kHz itself.
 *
 * This class is internal on purpose: the public surface stays [AsrEngine] only.
 */
internal object WavDecoder {

    /** A user-presentable problem with the submitted recording. */
    class WavException(message: String) : IOException(message)

    /** Decoded audio: mono samples in `[-1, 1]` and the original sample rate. */
    data class Audio(val samples: FloatArray, val sampleRate: Int) {
        val durationSeconds: Float
            get() = if (sampleRate <= 0) 0f else samples.size.toFloat() / sampleRate.toFloat()
    }

    private data class Format(
        val encoding: Int,
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val frameBytes: Int,
    )

    private const val ENCODING_PCM = 1
    private const val ENCODING_FLOAT = 3
    private const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE

    private const val MAX_DURATION_SECONDS = 60
    private const val MAX_FILE_BYTES = 64L * 1024L * 1024L

    fun decode(file: File): Audio {
        val fileLength = file.length()
        if (fileLength <= 0L) throw WavException("файл записи пуст")
        if (fileLength > MAX_FILE_BYTES) throw WavException("файл записи слишком большой")
        if (!file.isFile) throw WavException("файл записи не найден")

        val bytes = file.readBytes()
        if (bytes.size < 44) throw WavException("файл слишком короткий для WAV")
        if (tag(bytes, 0) != "RIFF" || tag(bytes, 8) != "WAVE") {
            throw WavException("это не WAV-файл")
        }

        var format: Format? = null
        var dataOffset = -1
        var dataSize = 0L
        var offset = 12L

        while (offset + 8 <= bytes.size && (format == null || dataOffset < 0)) {
            val id = tag(bytes, offset.toInt())
            val chunkSize = u32(bytes, offset.toInt() + 4)
            val body = offset + 8
            if (body > bytes.size) break
            val available = bytes.size - body

            when (id) {
                "fmt " -> {
                    if (chunkSize < 16 || chunkSize > available || chunkSize > Int.MAX_VALUE) {
                        throw WavException("повреждён заголовок WAV")
                    }
                    format = parseFormat(bytes, body.toInt(), chunkSize.toInt())
                }

                "data" -> {
                    dataOffset = body.toInt()
                    // Some writers leave the data size as 0xFFFFFFFF for streamed files.
                    dataSize = minOf(chunkSize, available)
                }
            }

            val padding = chunkSize and 1L
            val next = body + chunkSize + padding
            if (next <= body || next > bytes.size) break
            offset = next
        }

        val fmt = format ?: throw WavException("в WAV нет описания формата")
        if (dataOffset < 0 || dataSize <= 0) throw WavException("в записи нет звука")

        val bytesPerSample = (fmt.bitsPerSample + 7) / 8
        val rawFrames = dataSize / fmt.frameBytes
        if (rawFrames <= 0) throw WavException("в записи нет звука")
        val maxFrames = fmt.sampleRate.toLong() * MAX_DURATION_SECONDS
        if (rawFrames > maxFrames) {
            throw WavException("запись длиннее $MAX_DURATION_SECONDS секунд")
        }

        val frameCount = rawFrames.toInt()
        val samples = FloatArray(frameCount)
        for (frame in 0 until frameCount) {
            val base = dataOffset + frame.toLong() * fmt.frameBytes
            if (fmt.channels == 1) {
                samples[frame] = sampleAt(bytes, base, fmt)
            } else {
                var sum = 0f
                for (channel in 0 until fmt.channels) {
                    sum += sampleAt(bytes, base + channel.toLong() * bytesPerSample, fmt)
                }
                samples[frame] = (sum / fmt.channels.toFloat()).coerceIn(-1f, 1f)
            }
        }

        return Audio(samples = samples, sampleRate = fmt.sampleRate)
    }

    private fun parseFormat(bytes: ByteArray, offset: Int, chunkSize: Int): Format {
        if (chunkSize < 16) throw WavException("повреждён заголовок WAV")

        var encoding = u16(bytes, offset)
        val channels = u16(bytes, offset + 2)
        val sampleRate = u32(bytes, offset + 4).toInt()
        val declaredBlockAlign = u16(bytes, offset + 12)
        val bitsPerSample = u16(bytes, offset + 14)

        // WAVE_FORMAT_EXTENSIBLE stores the real format in the SubFormat GUID.
        if (encoding == WAVE_FORMAT_EXTENSIBLE && chunkSize >= 40) {
            encoding = u16(bytes, offset + 24)
        }

        if (channels !in 1..8) throw WavException("неподдерживаемое число каналов")
        if (sampleRate < 8000 || sampleRate > 192000) {
            throw WavException("неподдерживаемая частота дискретизации")
        }

        val supported = when {
            encoding == ENCODING_FLOAT && bitsPerSample == 32 -> true
            encoding == ENCODING_PCM && bitsPerSample in setOf(8, 16, 24, 32) -> true
            else -> false
        }
        if (!supported) throw WavException("неподдерживаемый формат WAV")

        val bytesPerSample = (bitsPerSample + 7) / 8
        val minimumFrameBytes = channels * bytesPerSample
        val frameBytes = if (declaredBlockAlign >= minimumFrameBytes) {
            declaredBlockAlign
        } else {
            minimumFrameBytes
        }
        if (frameBytes <= 0) throw WavException("повреждён заголовок WAV")

        return Format(
            encoding = encoding,
            channels = channels,
            sampleRate = sampleRate,
            bitsPerSample = bitsPerSample,
            frameBytes = frameBytes,
        )
    }

    private fun sampleAt(bytes: ByteArray, offset: Long, fmt: Format): Float {
        if (offset < 0 || offset + (fmt.bitsPerSample + 7) / 8 > bytes.size) {
            throw WavException("файл записи повреждён")
        }
        val index = offset.toInt()

        if (fmt.encoding == ENCODING_FLOAT) {
            val value = Float.fromBits(le32(bytes, index))
            return if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
        }

        return when (fmt.bitsPerSample) {
            8 -> ((bytes[index].toInt() and 0xFF) - 128) / 128f
            16 -> le16(bytes, index) / 32768f
            24 -> le24(bytes, index) / 8388608f
            32 -> le32(bytes, index) / 2147483648f
            else -> throw WavException("неподдерживаемый формат WAV")
        }
    }

    private fun tag(bytes: ByteArray, offset: Int): String {
        if (offset < 0 || offset + 4 > bytes.size) throw WavException("файл записи повреждён")
        return String(bytes, offset, 4, Charsets.US_ASCII)
    }

    private fun u16(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > bytes.size) throw WavException("файл записи повреждён")
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun u32(bytes: ByteArray, offset: Int): Long {
        return u16(bytes, offset).toLong() or (u16(bytes, offset + 2).toLong() shl 16)
    }

    private fun le16(bytes: ByteArray, offset: Int): Int = u16(bytes, offset).toShort().toInt()

    private fun le24(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 3 > bytes.size) throw WavException("файл записи повреждён")
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        var value = b0 or (b1 shl 8) or (b2 shl 16)
        if (value and 0x800000 != 0) value = value or -0x1000000
        return value
    }

    private fun le32(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 4 > bytes.size) throw WavException("файл записи повреждён")
        val b0 = bytes[offset].toLong() and 0xFF
        val b1 = bytes[offset + 1].toLong() and 0xFF
        val b2 = bytes[offset + 2].toLong() and 0xFF
        val b3 = bytes[offset + 3].toLong() and 0xFF
        return (b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)).toInt()
    }
}
