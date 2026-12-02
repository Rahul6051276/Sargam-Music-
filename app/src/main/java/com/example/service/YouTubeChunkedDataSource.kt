package com.example.service

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import kotlin.math.min

/**
 * Splits unbounded HTTP requests to googlevideo.com into bounded ~1 MB HTTP Range chunks.
 *
 * YouTube's CDN throttles or drops single unbounded progressive GET requests after ~1-2 MB
 * (~45-60 seconds of audio), causing mid-song stalling and endless buffering. Requesting
 * fixed-size Range chunks keeps transfer throughput consistently fast from start to finish.
 */
@UnstableApi
class YouTubeChunkedDataSource(
    private val upstream: HttpDataSource,
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
) : DataSource {

    companion object {
        private const val TAG = "YouTubeChunkedDS"
        const val DEFAULT_CHUNK_SIZE_BYTES = 1024L * 1024L // 1 MB per range chunk
        private val CONTENT_RANGE_TOTAL_REGEX = Regex("bytes\\s+\\d+-\\d+/(\\d+)", RegexOption.IGNORE_CASE)
    }

    private var originalDataSpec: DataSpec? = null
    private var chunkedMode = false
    private var nextChunkPosition = 0L
    private var bytesRemainingInCurrentChunk = 0L
    private var totalContentLength = C.LENGTH_UNSET.toLong()
    private var totalBytesRead = 0L
    private var requestedTotalLength = C.LENGTH_UNSET.toLong()
    private var upstreamOpened = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        originalDataSpec = dataSpec
        totalBytesRead = 0L
        totalContentLength = C.LENGTH_UNSET.toLong()
        requestedTotalLength = dataSpec.length

        val host = dataSpec.uri.host.orEmpty()
        val isGoogleVideo = host.contains("googlevideo.com", ignoreCase = true)
        val shouldChunk = isGoogleVideo &&
            (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > chunkSizeBytes)

        if (!shouldChunk) {
            chunkedMode = false
            upstreamOpened = true
            return upstream.open(dataSpec)
        }

        chunkedMode = true
        nextChunkPosition = dataSpec.position
        openNextChunk()

        return if (requestedTotalLength != C.LENGTH_UNSET.toLong()) {
            requestedTotalLength
        } else if (totalContentLength != C.LENGTH_UNSET.toLong()) {
            (totalContentLength - dataSpec.position).coerceAtLeast(0L)
        } else {
            C.LENGTH_UNSET.toLong()
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!chunkedMode) {
            return upstream.read(buffer, offset, length)
        }

        if (requestedTotalLength != C.LENGTH_UNSET.toLong() && totalBytesRead >= requestedTotalLength) {
            return C.RESULT_END_OF_INPUT
        }

        while (true) {
            if (bytesRemainingInCurrentChunk == 0L) {
                if (totalContentLength != C.LENGTH_UNSET.toLong() && nextChunkPosition >= totalContentLength) {
                    return C.RESULT_END_OF_INPUT
                }
                if (!openNextChunk()) {
                    return C.RESULT_END_OF_INPUT
                }
            }

            val bytesToRead = if (bytesRemainingInCurrentChunk > 0L) {
                min(length.toLong(), bytesRemainingInCurrentChunk).toInt()
            } else {
                length
            }

            val bytesRead = upstream.read(buffer, offset, bytesToRead)
            if (bytesRead == C.RESULT_END_OF_INPUT) {
                // Current chunk finished; close it and advance to the next chunk if more data exists
                closeUpstreamQuietly()
                bytesRemainingInCurrentChunk = 0L
                if (totalContentLength != C.LENGTH_UNSET.toLong() && nextChunkPosition >= totalContentLength) {
                    return C.RESULT_END_OF_INPUT
                }
                if (!openNextChunk()) {
                    return C.RESULT_END_OF_INPUT
                }
                continue
            }

            if (bytesRead > 0) {
                nextChunkPosition += bytesRead
                totalBytesRead += bytesRead
                if (bytesRemainingInCurrentChunk > 0L) {
                    bytesRemainingInCurrentChunk = (bytesRemainingInCurrentChunk - bytesRead).coerceAtLeast(0L)
                }
            }
            return bytesRead
        }
    }

    override fun getUri(): Uri? = upstream.uri ?: originalDataSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    @Throws(IOException::class)
    override fun close() {
        originalDataSpec = null
        chunkedMode = false
        bytesRemainingInCurrentChunk = 0L
        closeUpstreamQuietly()
    }

    @Throws(IOException::class)
    private fun openNextChunk(): Boolean {
        val baseSpec = originalDataSpec ?: return false
        closeUpstreamQuietly()

        if (totalContentLength != C.LENGTH_UNSET.toLong() && nextChunkPosition >= totalContentLength) {
            return false
        }

        var nextChunkLength = chunkSizeBytes
        if (requestedTotalLength != C.LENGTH_UNSET.toLong()) {
            val remainingRequested = requestedTotalLength - totalBytesRead
            if (remainingRequested <= 0L) return false
            nextChunkLength = min(nextChunkLength, remainingRequested)
        }
        if (totalContentLength != C.LENGTH_UNSET.toLong()) {
            val remainingFile = totalContentLength - nextChunkPosition
            if (remainingFile <= 0L) return false
            nextChunkLength = min(nextChunkLength, remainingFile)
        }

        val chunkSpec = baseSpec.buildUpon()
            .setPosition(nextChunkPosition)
            .setLength(nextChunkLength)
            .build()

        return try {
            val openedLength = upstream.open(chunkSpec)
            upstreamOpened = true

            if (totalContentLength == C.LENGTH_UNSET.toLong()) {
                parseTotalLengthFromHeaders(upstream.responseHeaders)?.let { parsedTotal ->
                    totalContentLength = parsedTotal
                }
            }

            bytesRemainingInCurrentChunk = if (openedLength != C.LENGTH_UNSET.toLong()) {
                openedLength
            } else {
                nextChunkLength
            }
            bytesRemainingInCurrentChunk != 0L
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            // HTTP 416 Range Not Satisfiable signals exact EOF when Content-Range wasn't provided
            if (e.responseCode == 416 && totalBytesRead > 0L) {
                Log.d(TAG, "Reached EOF at byte $nextChunkPosition (HTTP 416)")
                closeUpstreamQuietly()
                false
            } else {
                throw e
            }
        }
    }

    private fun parseTotalLengthFromHeaders(headers: Map<String, List<String>>): Long? {
        val contentRange = headers.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?: return null
        val match = CONTENT_RANGE_TOTAL_REGEX.find(contentRange) ?: return null
        return match.groupValues.getOrNull(1)?.toLongOrNull()
    }

    private fun closeUpstreamQuietly() {
        if (upstreamOpened) {
            upstreamOpened = false
            runCatching { upstream.close() }
        }
    }

    class Factory(
        private val upstreamFactory: HttpDataSource.Factory,
        private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return YouTubeChunkedDataSource(
                upstream = upstreamFactory.createDataSource(),
                chunkSizeBytes = chunkSizeBytes
            )
        }
    }
}
