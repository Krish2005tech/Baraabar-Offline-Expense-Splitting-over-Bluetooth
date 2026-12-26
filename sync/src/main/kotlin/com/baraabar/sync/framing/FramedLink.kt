package com.baraabar.sync.framing

import com.baraabar.sync.transport.Link
import com.baraabar.sync.transport.LinkClosedException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * A raw, ordered and reliable channel of small frames: one GATT
 * characteristic write or notification. The BLE layer implements it;
 * [FramedLink] turns it into a [Link] of whole messages.
 */
interface FrameChannel {
    /** Largest frame that can be sent right now (ATT MTU − 3). It can grow after MTU negotiation. */
    val maxFrameBytes: Int

    /** Suspends until the Bluetooth stack has accepted the frame (write or notification callback). */
    suspend fun sendFrame(frame: ByteArray)

    /** Next frame from the peer; throws [LinkClosedException] once disconnected. */
    suspend fun receiveFrame(): ByteArray

    fun close()
}

/** A frame stream that violates the format: loss, duplication, corruption, or a peer bug. */
class FramingException(message: String) : Exception(message)

/**
 * Splits messages into MTU-sized frames and puts them back together.
 *
 * Frame layout (big-endian):
 * ```
 * every frame:   kind(1) ‖ msgNo(2) ‖ index(2) ‖ data
 * first frame:   kind(1) ‖ msgNo(2) ‖ index(2)=0 ‖ totalLength(4) ‖ crc32(4) ‖ data
 * ```
 * The receiver checks that indexes are consecutive and message numbers
 * increase, that the length stays within limits, and that the CRC-32 of the
 * reassembled message matches. Any violation closes the link. The sync session
 * then fails cleanly and the next one resumes, so a corrupted frame can never
 * become a corrupted event. (CRC-32 catches accidental corruption; Phase 4's
 * AEAD adds protection against deliberate tampering.)
 */
class FramedLink(
    private val channel: FrameChannel,
    override val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES,
    override val description: String = "",
    override val remoteHandleId: String? = null,
) : Link {
    private val sendMutex = Mutex()
    private var nextSendMsgNo = 0
    private var expectedMsgNo = 0

    override suspend fun send(message: ByteArray) {
        require(message.size <= maxMessageBytes) { "Message of ${message.size} bytes exceeds $maxMessageBytes" }
        sendMutex.withLock {
            val msgNo = nextSendMsgNo
            nextSendMsgNo = (nextSendMsgNo + 1) and 0xffff
            for (frame in split(message, msgNo, channel.maxFrameBytes)) channel.sendFrame(frame)
        }
    }

    override suspend fun receive(): ByteArray {
        val first = parse(channel.receiveFrame())
        if (first.index != 0 || first.totalLength == null || first.crc == null) fail("message must start with frame 0")
        if (first.msgNo != expectedMsgNo) fail("expected message ${expectedMsgNo}, got ${first.msgNo}")
        val total = first.totalLength
        if (total < 0 || total > maxMessageBytes) fail("declared length $total out of range")

        val out = ByteBuffer.allocate(total)
        put(out, first.data)
        var index = 1
        while (out.position() < total) {
            val frame = parse(channel.receiveFrame())
            if (frame.msgNo != first.msgNo || frame.index != index) {
                fail("expected frame ${first.msgNo}/$index, got ${frame.msgNo}/${frame.index}")
            }
            put(out, frame.data)
            index++
        }
        val message = out.array()
        if (crc32(message) != first.crc) fail("CRC mismatch on message ${first.msgNo}")
        expectedMsgNo = (expectedMsgNo + 1) and 0xffff
        return message
    }

    override fun close() = channel.close()

    private fun put(out: ByteBuffer, data: ByteArray) {
        if (data.size > out.remaining()) fail("frame data overruns declared length")
        out.put(data)
    }

    private fun fail(reason: String): Nothing {
        channel.close()
        throw LinkClosedException("framing error: $reason", FramingException(reason))
    }

    private class Frame(val msgNo: Int, val index: Int, val totalLength: Int?, val crc: Int?, val data: ByteArray)

    private fun parse(bytes: ByteArray): Frame {
        if (bytes.size < HEADER_BYTES) fail("frame of ${bytes.size} bytes is shorter than its header")
        val buf = ByteBuffer.wrap(bytes)
        val kind = buf.get().toInt()
        val msgNo = buf.short.toInt() and 0xffff
        val index = buf.short.toInt() and 0xffff
        return when (kind) {
            KIND_FIRST -> {
                if (bytes.size < FIRST_HEADER_BYTES) fail("first frame too short")
                val length = buf.int
                val crc = buf.int
                Frame(msgNo, index, length, crc, bytes.copyOfRange(FIRST_HEADER_BYTES, bytes.size))
            }
            KIND_CONTINUATION -> Frame(msgNo, index, null, null, bytes.copyOfRange(HEADER_BYTES, bytes.size))
            else -> fail("unknown frame kind $kind")
        }
    }

    companion object {
        const val DEFAULT_MAX_MESSAGE_BYTES = 64 * 1024
        private const val KIND_FIRST: Int = 1
        private const val KIND_CONTINUATION: Int = 2
        const val HEADER_BYTES = 5
        const val FIRST_HEADER_BYTES = HEADER_BYTES + 8

        /** The smallest usable frame: the default BLE ATT MTU of 23 minus 3 bytes of ATT header. */
        const val MIN_FRAME_BYTES = 20

        /** Splits a message into frames of at most [maxFrameBytes]. Public so tests can check the layout. */
        fun split(message: ByteArray, msgNo: Int, maxFrameBytes: Int): List<ByteArray> {
            require(maxFrameBytes >= MIN_FRAME_BYTES) { "Frame size $maxFrameBytes below minimum $MIN_FRAME_BYTES" }
            val frames = mutableListOf<ByteArray>()
            val firstData = minOf(message.size, maxFrameBytes - FIRST_HEADER_BYTES)
            frames += ByteBuffer.allocate(FIRST_HEADER_BYTES + firstData)
                .put(KIND_FIRST.toByte()).putShort(msgNo.toShort()).putShort(0)
                .putInt(message.size).putInt(crc32(message))
                .put(message, 0, firstData).array()
            var offset = firstData
            var index = 1
            val chunk = maxFrameBytes - HEADER_BYTES
            while (offset < message.size) {
                val n = minOf(chunk, message.size - offset)
                check(index <= 0xffff) { "Message needs more than 65535 frames" }
                frames += ByteBuffer.allocate(HEADER_BYTES + n)
                    .put(KIND_CONTINUATION.toByte()).putShort(msgNo.toShort()).putShort(index.toShort())
                    .put(message, offset, n).array()
                offset += n
                index++
            }
            return frames
        }

        private fun crc32(bytes: ByteArray): Int = CRC32().apply { update(bytes) }.value.toInt()
    }
}
