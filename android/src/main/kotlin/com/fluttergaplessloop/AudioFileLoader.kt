package com.fluttergaplessloop

import android.content.res.AssetFileDescriptor
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodes audio files to a normalized [FloatArray] using [MediaExtractor] and [MediaCodec].
 *
 * Supports any container/codec recognized by the Android MediaCodec framework:
 * MP3, AAC, FLAC, OGG/Vorbis, WAV (PCM). Format is detected automatically from
 * the MIME type exposed by [MediaExtractor.getTrackFormat].
 *
 * Decoded PCM is always float, normalized to the range [-1.0, 1.0]:
 * - PCM_16BIT output: `floatSample = shortSample / 32768.0f`
 * - PCM_FLOAT output: passed through unchanged
 *
 * All operations run on [Dispatchers.IO]. Never call from the main thread.
 */
object AudioFileLoader {

    private const val TAG = "AudioFileLoader"

    /**
     * Decoded audio data plus metadata needed to configure [AudioTrack] and the write thread.
     *
     * @param pcm          Interleaved float samples, normalized [-1.0, 1.0].
     *                     Length = [totalFrames] * [channelCount].
     * @param sampleRate   Sample rate in Hz (e.g. 44100, 48000).
     * @param channelCount Number of channels (1 = mono, 2 = stereo).
     * @param totalFrames  Total audio frames: `pcm.size / channelCount`.
     */
    data class DecodedAudio(
        val pcm: FloatArray,
        val sampleRate: Int,
        val channelCount: Int,
        val totalFrames: Int
    )

    /**
     * Decodes the audio file at [path] to [DecodedAudio].
     *
     * Suspends on [Dispatchers.IO] — safe to call from a coroutine scope on any thread.
     * Never call from the main thread directly.
     *
     * @param path       Absolute filesystem path to the audio file.
     * @param onProgress Optional progress callback, values in [0.0, 1.0].
     * @throws LoopAudioException wrapping [LoopEngineError.FileNotFound] if file missing.
     * @throws LoopAudioException wrapping [LoopEngineError.UnsupportedFormat] if no audio track.
     * @throws LoopAudioException wrapping [LoopEngineError.DecodeFailed] on codec errors.
     */
    suspend fun decode(
        path: String,
        onProgress: ((Float) -> Unit)? = null
    ): DecodedAudio = withContext(Dispatchers.IO) {
        if (!File(path).exists()) {
            throw LoopAudioException(LoopEngineError.FileNotFound(path))
        }
        // Parse the WAV fmt chunk so we can supply a bit-depth hint for the audio/raw
        // path on pre-API 31 devices where MediaExtractor does not set KEY_PCM_ENCODING
        // for non-standard bit depths (e.g. 24-bit packed WAV).
        val wavEncodingHint = readWavPcmEncoding(path)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            decodeFromExtractor(extractor, onProgress, wavEncodingHint)
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Decodes an audio asset exposed via [assetFd] (from `context.assets.openFd()`).
     *
     * Used by the `loadAsset` method channel handler to read Flutter bundled assets
     * without extracting them to the filesystem first.
     *
     * @param assetFd    [AssetFileDescriptor] obtained from the Flutter asset registry.
     * @param onProgress Optional progress callback.
     * @throws LoopAudioException on decode failure.
     */
    suspend fun decodeAsset(
        assetFd: AssetFileDescriptor,
        onProgress: ((Float) -> Unit)? = null
    ): DecodedAudio = withContext(Dispatchers.IO) {
        val wavEncodingHint = readAssetPcmEncoding(assetFd)
        val extractor = MediaExtractor()
        try {
            // offset + declaredLength required for assets embedded inside the APK
            extractor.setDataSource(
                assetFd.fileDescriptor,
                assetFd.startOffset,
                assetFd.declaredLength
            )
            decodeFromExtractor(extractor, onProgress, wavEncodingHint)
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Applies a 5 ms linear micro-fade in-place at both ends of [pcm].
     *
     * Eliminates clicks at the loop boundary by ramping amplitude from 0 to full
     * over the first 5 ms and from full to 0 over the last 5 ms. Applied once at
     * load time — never during playback.
     *
     * Formula:
     * ```
     * fadeFrames = (sampleRate * 0.005).toInt()
     * fade-in:  pcm[i*ch+c]               *= i.toFloat() / fadeFrames
     * fade-out: pcm[(totalFrames-1-i)*ch+c] *= i.toFloat() / fadeFrames
     * ```
     */
    fun applyMicroFade(pcm: FloatArray, sampleRate: Int, channelCount: Int) {
        val fadeFrames = (sampleRate * 0.005).toInt().coerceAtLeast(1)
        val totalFrames = pcm.size / channelCount
        for (i in 0 until fadeFrames) {
            val gain = i.toFloat() / fadeFrames.toFloat()
            // Fade in: ramp amplitude from 0 to 1 over the first N frames
            for (ch in 0 until channelCount) {
                pcm[i * channelCount + ch] *= gain
            }
            // Fade out: ramp amplitude from 1 to 0 over the last N frames
            val endFrame = totalFrames - 1 - i
            if (endFrame > i) {   // Guard: skip overlap when file < 2×fadeFrames
                for (ch in 0 until channelCount) {
                    pcm[endFrame * channelCount + ch] *= gain
                }
            }
        }
    }

    // ─── Private helpers ────────────────────────────────────────────────────

    /**
     * Core decode implementation shared by [decode] and [decodeAsset].
     *
     * Uses [MediaCodec] in async callback mode so codec buffer callbacks fire
     * immediately instead of being gated by a polling timeout. A pre-allocated
     * [FloatArray] (sized from the track duration estimate + 10% headroom) is
     * grown with a 1.25× reallocation factor if needed, eliminating the
     * intermediate ArrayList<FloatArray> and the final concat copy.
     *
     * MediaCodec guarantees that [MediaCodec.Callback] methods are serialized,
     * so the mutable state (pcm, totalSamples, outputFormat) needs no external
     * synchronization.
     *
     * @throws LoopAudioException on any codec failure.
     */
    private suspend fun decodeFromExtractor(
        extractor: MediaExtractor,
        onProgress: ((Float) -> Unit)?,
        rawPcmEncodingHint: Int? = null
    ): DecodedAudio {
        val trackIndex = findAudioTrack(extractor)
            ?: throw LoopAudioException(
                LoopEngineError.UnsupportedFormat("No audio track found in file")
            )
        extractor.selectTrack(trackIndex)

        val format       = extractor.getTrackFormat(trackIndex)
        val mime         = format.getString(MediaFormat.KEY_MIME)
            ?: throw LoopAudioException(LoopEngineError.UnsupportedFormat("null MIME type"))
        val sampleRate   = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        // audio/raw = uncompressed PCM WAV. MediaCodec.createDecoderByType("audio/raw")
        // is unreliable on many Android OEM builds — some vendors don't register a decoder
        // for raw PCM because it needs no decoding. Setting KEY_PCM_ENCODING = FLOAT before
        // configure() also causes failures on passthrough codecs. Bypass MediaCodec entirely
        // and read PCM bytes directly from MediaExtractor.
        if (mime == "audio/raw") {
            return decodeRawPcmFromExtractor(extractor, format, sampleRate, channelCount, onProgress, rawPcmEncodingHint)
        }

        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
            format.getLong(MediaFormat.KEY_DURATION) else 0L
        val estFrames  = ((durationUs / 1_000_000.0) * sampleRate).toInt().coerceAtLeast(1)

        Log.i(TAG, "Decoding: mime=$mime rate=$sampleRate ch=$channelCount ~$estFrames frames")

        // Pre-allocate with 10% headroom for encoder padding/priming frames.
        var pcm          = FloatArray((estFrames * channelCount * 1.1).toInt())
        var totalSamples = 0
        var outputFormat = format

        val deferred = CompletableDeferred<DecodedAudio>()
        val codec    = MediaCodec.createDecoderByType(mime)

        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                val inBuf = codec.getInputBuffer(index) ?: return
                val sampleSize = extractor.readSampleData(inBuf, 0)
                if (sampleSize < 0) {
                    codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    codec.queueInputBuffer(index, 0, sampleSize, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }

            override fun onOutputBufferAvailable(
                codec: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo
            ) {
                val outBuf = codec.getOutputBuffer(index)
                if (outBuf != null && info.size > 0) {
                    // Worst-case sample count: info.size / 2 (16-bit shorts)
                    val needed = totalSamples + info.size / 2
                    if (needed > pcm.size) {
                        pcm = pcm.copyOf((needed * 1.25).toInt())
                    }
                    totalSamples += extractFloatChunkInto(outBuf, info, outputFormat, pcm, totalSamples)
                    if (durationUs > 0 && onProgress != null) {
                        onProgress((totalSamples / channelCount).toFloat() / estFrames.toFloat())
                    }
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    val finalPcm    = if (totalSamples == pcm.size) pcm else pcm.copyOf(totalSamples)
                    val totalFrames = totalSamples / channelCount
                    Log.i(TAG, "Decode complete: $totalFrames frames, ${sampleRate}Hz, ${channelCount}ch")
                    deferred.complete(DecodedAudio(finalPcm, sampleRate, channelCount, totalFrames))
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                deferred.completeExceptionally(
                    LoopAudioException(LoopEngineError.DecodeFailed(e.message ?: "codec error"))
                )
            }

            override fun onOutputFormatChanged(codec: MediaCodec, newFormat: MediaFormat) {
                outputFormat = newFormat
                Log.d(TAG, "Output format changed: $newFormat")
            }
        })

        // Request float output so the decoder converts any bit depth (24-bit, 32-bit)
        // to Float32 before handing data to onOutputBufferAvailable. Without this,
        // a 24-bit WAV on API 31+ may produce ENCODING_PCM_24BIT_PACKED output,
        // which the short-buffer path would misread as 16-bit.
        // Supported for audio/raw on API 24+ via MediaFormat.KEY_PCM_ENCODING.
        // Some Android 8 OEM MP3 decoders crash when Float32 is requested and they
        // subsequently report 16-bit output. MP3 defaults to 16-bit PCM, which the
        // conversion below already handles.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && mime != "audio/mpeg") {
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
        }
        codec.configure(format, null, null, 0)
        codec.start()

        try {
            return deferred.await()
        } finally {
            try { codec.stop()    } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
        }
    }

    /**
     * Reads uncompressed PCM WAV bytes directly from [extractor] without creating a MediaCodec.
     *
     * WAV PCM is little-endian by spec. The encoding is resolved in priority order:
     *  1. [MediaFormat.KEY_PCM_ENCODING] from [format] (reliable on API 31+).
     *  2. [encodingHint] — parsed from the WAV fmt chunk before the extractor was set up
     *     (reliable on all API levels for files on disk).
     *  3. Default PCM_16BIT.
     *
     * The hint lets 24-bit WAV files decode correctly on pre-API 31 devices where
     * [MediaExtractor] does not populate KEY_PCM_ENCODING for non-standard bit depths.
     */
    private fun decodeRawPcmFromExtractor(
        extractor: MediaExtractor,
        format: MediaFormat,
        sampleRate: Int,
        channelCount: Int,
        onProgress: ((Float) -> Unit)?,
        encodingHint: Int? = null
    ): DecodedAudio {
        val encoding = when {
            format.containsKey(MediaFormat.KEY_PCM_ENCODING) -> format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            encodingHint != null -> {
                Log.d(TAG, "Using WAV header encoding hint=$encodingHint (KEY_PCM_ENCODING absent)")
                encodingHint
            }
            else -> AudioFormat.ENCODING_PCM_16BIT
        }

        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
            format.getLong(MediaFormat.KEY_DURATION) else 0L
        val estFrames  = ((durationUs / 1_000_000.0) * sampleRate).toInt().coerceAtLeast(1)

        Log.i(TAG, "Decoding audio/raw directly: encoding=$encoding rate=$sampleRate ch=$channelCount ~$estFrames frames")

        // On many Android OEM builds (Samsung, Xiaomi, etc.) MediaExtractor exposes
        // the entire PCM WAV as ONE large sample. With a fixed 64 KB buffer, only the
        // first ~370 ms gets decoded — advance() silently discards the rest — and the
        // loop wraps around that fragment, producing rapid stuttering (crackling).
        //
        // Fix: size the buffer from getSampleSize() so it can hold the entire sample.
        // Fallback 1: use the duration-based byte estimate (reliable for well-formed WAVs).
        // Fallback 2: 64 KB chunks (AOSP devices that return data in sequential chunks).
        val bytesPerPcmSample = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT, 22 -> 4  // float or int32
            21 -> 3  // 24-bit packed
            else -> 2  // 16-bit
        }
        val estimatedBytes = (estFrames.toLong() * channelCount * bytesPerPcmSample)
            .coerceIn(65_536L, 33_554_432L).toInt()
        val firstSampleSize = extractor.getSampleSize()
        val bufCapacity = when {
            firstSampleSize in 1..33_554_432 -> firstSampleSize.toInt()  // exact size from extractor
            else -> estimatedBytes                                         // duration-based estimate
        }
        Log.d(TAG, "audio/raw sample probe: sampleSize=$firstSampleSize estimatedBytes=$estimatedBytes bufCapacity=$bufCapacity")

        var pcm          = FloatArray((estFrames * channelCount * 1.1).toInt().coerceAtLeast(channelCount))
        var totalSamples = 0
        val readBuf      = ByteBuffer.allocateDirect(bufCapacity)

        while (true) {
            readBuf.clear()
            val bytesRead = extractor.readSampleData(readBuf, 0)
            if (bytesRead < 0) break

            readBuf.limit(bytesRead)
            readBuf.position(0)

            val samplesInChunk = when (encoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> bytesRead / 4
                21 -> bytesRead / 3   // ENCODING_PCM_24BIT_PACKED (API 31+)
                22 -> bytesRead / 4   // ENCODING_PCM_32BIT (API 31+)
                else -> bytesRead / 2 // ENCODING_PCM_16BIT
            }

            val needed = totalSamples + samplesInChunk
            if (needed > pcm.size) pcm = pcm.copyOf((needed * 1.25).toInt())

            when (encoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> {
                    val buf   = readBuf.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    val count = buf.remaining().coerceAtMost(samplesInChunk)
                    buf.get(pcm, totalSamples, count)
                    totalSamples += count
                }
                21 -> { // ENCODING_PCM_24BIT_PACKED
                    val bytes = ByteArray(bytesRead)
                    readBuf.get(bytes)
                    for (i in 0 until samplesInChunk) {
                        val b0  = bytes[i * 3].toInt() and 0xFF
                        val b1  = bytes[i * 3 + 1].toInt() and 0xFF
                        val b2  = bytes[i * 3 + 2].toInt() // signed for sign-extension
                        val s24 = (b2 shl 16) or (b1 shl 8) or b0
                        pcm[totalSamples + i] = s24.toFloat() / 8388608.0f // 2^23
                    }
                    totalSamples += samplesInChunk
                }
                22 -> { // ENCODING_PCM_32BIT
                    val buf   = readBuf.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
                    val count = buf.remaining().coerceAtMost(samplesInChunk)
                    for (i in 0 until count) {
                        pcm[totalSamples + i] = buf.get().toFloat() / 2147483648.0f // 2^31
                    }
                    totalSamples += count
                }
                else -> { // ENCODING_PCM_16BIT
                    val buf   = readBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val count = buf.remaining().coerceAtMost(samplesInChunk)
                    for (i in 0 until count) {
                        pcm[totalSamples + i] = buf.get() / 32768.0f
                    }
                    totalSamples += count
                }
            }

            if (durationUs > 0 && onProgress != null) {
                onProgress((totalSamples / channelCount).toFloat() / estFrames.toFloat())
            }
            extractor.advance()
        }

        val finalPcm    = if (totalSamples == pcm.size) pcm else pcm.copyOf(totalSamples)
        val totalFrames = finalPcm.size / channelCount
        Log.i(TAG, "Raw PCM decode complete: $totalFrames frames, ${sampleRate}Hz, ${channelCount}ch")
        return DecodedAudio(finalPcm, sampleRate, channelCount, totalFrames)
    }

    /** Returns the index of the first audio track in [extractor], or null if none found. */
    private fun findAudioTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    /**
     * Parses the WAV RIFF/fmt chunk from [header] (first ≥ 36 bytes of the file).
     *
     * Returns an [AudioFormat.ENCODING_*] constant derived from the fmt chunk fields:
     *   - audioFormat == 3 (IEEE float) → ENCODING_PCM_FLOAT
     *   - audioFormat == 1 (PCM), bitsPerSample == 32 → ENCODING_PCM_32BIT (22)
     *   - audioFormat == 1 (PCM), bitsPerSample == 24 → ENCODING_PCM_24BIT_PACKED (21)
     *   - audioFormat == 1 (PCM), bitsPerSample == 16 → ENCODING_PCM_16BIT
     *
     * Returns null if the header is not a valid RIFF/WAVE header or an unrecognised format.
     */
    private fun parseWavPcmEncoding(header: ByteArray): Int? {
        if (header.size < 36) return null
        // "RIFF" at bytes 0-3
        if (header[0] != 0x52.toByte() || header[1] != 0x49.toByte() ||
            header[2] != 0x46.toByte() || header[3] != 0x46.toByte()) return null
        // "WAVE" at bytes 8-11
        if (header[8]  != 0x57.toByte() || header[9]  != 0x41.toByte() ||
            header[10] != 0x56.toByte() || header[11] != 0x45.toByte()) return null
        // audioFormat at bytes 20-21, little-endian (1=PCM, 3=IEEE float)
        val audioFmt     = (header[20].toInt() and 0xFF) or ((header[21].toInt() and 0xFF) shl 8)
        // bitsPerSample at bytes 34-35, little-endian
        val bitsPerSample = (header[34].toInt() and 0xFF) or ((header[35].toInt() and 0xFF) shl 8)
        return when {
            audioFmt == 3                       -> AudioFormat.ENCODING_PCM_FLOAT  // IEEE 754 float
            audioFmt == 1 && bitsPerSample == 32 -> 22   // ENCODING_PCM_32BIT
            audioFmt == 1 && bitsPerSample == 24 -> 21   // ENCODING_PCM_24BIT_PACKED
            audioFmt == 1 && bitsPerSample == 16 -> AudioFormat.ENCODING_PCM_16BIT
            else -> null
        }
    }

    /**
     * Reads the first 44 bytes of [path] and delegates to [parseWavPcmEncoding].
     * Returns null on any IO error or if the file is not a WAV.
     */
    private fun readWavPcmEncoding(path: String): Int? = try {
        val header = ByteArray(44)
        java.io.RandomAccessFile(path, "r").use { raf -> raf.read(header) }
        parseWavPcmEncoding(header)
    } catch (_: Exception) { null }

    /**
     * Reads the first 44 bytes of [assetFd] (respecting its start offset) and
     * delegates to [parseWavPcmEncoding]. Returns null on any IO error.
     */
    private fun readAssetPcmEncoding(assetFd: AssetFileDescriptor): Int? = try {
        val header = ByteArray(44)
        val dupFd = ParcelFileDescriptor.dup(assetFd.fileDescriptor)
        ParcelFileDescriptor.AutoCloseInputStream(dupFd).use { fis ->
            fis.skip(assetFd.startOffset)
            fis.read(header)
        }
        parseWavPcmEncoding(header)
    } catch (_: Exception) { null }

    /**
     * Extracts samples from [outBuf] and writes normalized floats [-1.0, 1.0] directly
     * into [dest] starting at [offset]. Returns the number of samples written.
     *
     * Handles PCM_FLOAT (primary path — requested via KEY_PCM_ENCODING before configure),
     * PCM_24BIT_PACKED (API 31+ fallback), PCM_32BIT (API 31+ fallback), and PCM_16BIT.
     * Encoding is detected from [format]'s KEY_PCM_ENCODING, defaulting to PCM_16BIT.
     */
    private fun extractFloatChunkInto(
        outBuf: ByteBuffer,
        bufInfo: MediaCodec.BufferInfo,
        format: MediaFormat,
        dest: FloatArray,
        offset: Int
    ): Int {
        outBuf.position(bufInfo.offset)
        outBuf.limit(bufInfo.offset + bufInfo.size)

        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        else
            AudioFormat.ENCODING_PCM_16BIT

        return when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val buf   = outBuf.order(ByteOrder.nativeOrder()).asFloatBuffer()
                val count = buf.remaining()
                buf.get(dest, offset, count)
                count
            }
            21 -> {
                // ENCODING_PCM_24BIT_PACKED (API 31+) — 3 bytes per sample, little-endian.
                // Falls here only if the codec ignores the float-output request above.
                val count = bufInfo.size / 3
                val bytes = ByteArray(bufInfo.size)
                outBuf.get(bytes)
                for (i in 0 until count) {
                    val b0 = bytes[i * 3].toInt() and 0xFF
                    val b1 = bytes[i * 3 + 1].toInt() and 0xFF
                    val b2 = bytes[i * 3 + 2].toInt()          // kept signed for sign-extension
                    val s24 = (b2 shl 16) or (b1 shl 8) or b0
                    dest[offset + i] = s24.toFloat() / 8388608.0f  // 2^23
                }
                count
            }
            22 -> {
                // ENCODING_PCM_32BIT (API 31+) — 4 bytes per sample, little-endian.
                val buf   = outBuf.order(ByteOrder.nativeOrder()).asIntBuffer()
                val count = buf.remaining()
                for (i in 0 until count) {
                    dest[offset + i] = buf.get().toFloat() / 2147483648.0f  // 2^31
                }
                count
            }
            else -> {
                // PCM_16BIT: normalize by dividing by 32768 to get [-1.0, 1.0]
                val buf   = outBuf.order(ByteOrder.nativeOrder()).asShortBuffer()
                val count = buf.remaining()
                for (i in 0 until count) {
                    dest[offset + i] = buf.get() / 32768.0f
                }
                count
            }
        }
    }
}
