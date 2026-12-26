package com.baraabar.sync

import com.baraabar.sync.framing.FrameChannel
import com.baraabar.sync.framing.FramedLink
import com.baraabar.sync.framing.FramingException
import com.baraabar.sync.testing.SimIds
import com.baraabar.sync.testing.SimPhone
import com.baraabar.sync.testing.SimTime
import com.baraabar.sync.testing.runBoth
import com.baraabar.sync.transport.LinkClosedException
import io.kotest.property.Arb
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.random.Random

/**
 * Two connected fake GATT pipes. [tamper] sees every frame from a to b, with
 * its overall index, and returns what actually arrives: nothing, the frame,
 * a modified frame, or several frames.
 */
private class FramePipes(
    maxFrame: Int,
    private val tamper: (index: Int, frame: ByteArray) -> List<ByteArray> = { _, f -> listOf(f) },
) {
    private val toA = Channel<ByteArray>(Channel.UNLIMITED)
    private val toB = Channel<ByteArray>(Channel.UNLIMITED)
    var framesAtoB = 0
    var closedA = false

    val a = object : FrameChannel {
        override val maxFrameBytes = maxFrame
        override suspend fun sendFrame(frame: ByteArray) {
            require(frame.size <= maxFrameBytes) { "frame of ${frame.size} > $maxFrameBytes" }
            tamper(framesAtoB++, frame.copyOf()).forEach { toB.send(it) }
        }
        override suspend fun receiveFrame(): ByteArray = receive(toA)
        override fun close() {
            closedA = true
            toA.close()
            toB.close()
        }
    }

    var closedB = false
    val b = object : FrameChannel {
        override val maxFrameBytes = maxFrame
        override suspend fun sendFrame(frame: ByteArray) {
            require(frame.size <= maxFrameBytes)
            toA.send(frame.copyOf())
        }
        override suspend fun receiveFrame(): ByteArray = receive(toB)
        override fun close() {
            closedB = true
            toA.close()
            toB.close()
        }
    }

    private suspend fun receive(ch: Channel<ByteArray>) = try {
        ch.receive()
    } catch (e: ClosedReceiveChannelException) {
        throw LinkClosedException("closed", e)
    }
}

class FramedLinkTest {
    private fun message(size: Int, seed: Int = size) = Random(seed).nextBytes(size)

    /** The real MTUs: the BLE default (23), common Android values, and the 517 we request. */
    @ParameterizedTest
    @ValueSource(ints = [23, 27, 185, 247, 517])
    fun `messages of every awkward size survive any MTU`(mtu: Int): Unit = runBlocking {
        val frame = mtu - 3
        val pipes = FramePipes(frame)
        val sender = FramedLink(pipes.a)
        val receiver = FramedLink(pipes.b)
        val firstData = frame - FramedLink.FIRST_HEADER_BYTES
        val sizes = listOf(0, 1, firstData - 1, firstData, firstData + 1, firstData + (frame - 5), 6 * 1024, 64 * 1024)
        for (size in sizes) {
            val m = message(size)
            launch { sender.send(m) }
            assertArrayEquals(m, receiver.receive(), "size $size at MTU $mtu")
        }
    }

    @Test
    fun `frame count is as small as the header layout allows`() {
        for (frame in listOf(20, 182, 514)) {
            for (size in listOf(0, 1, 100, 1000, 6144, 65536)) {
                val frames = FramedLink.split(message(size), msgNo = 0, maxFrameBytes = frame)
                val first = frame - FramedLink.FIRST_HEADER_BYTES
                val rest = frame - FramedLink.HEADER_BYTES
                val expected = 1 + maxOf(0, size - first).let { (it + rest - 1) / rest }
                assertEquals(expected, frames.size, "size $size, frame $frame")
                assertTrue(frames.all { it.size <= frame })
            }
        }
    }

    @Test
    fun `random sequences of messages in both directions at once`(): Unit = runBlocking {
        checkAll(40, Arb.int(20..514), Arb.list(Arb.byteArray(Arb.int(0..3000), Arb.byte()), 1..12)) { frame, messages ->
            val pipes = FramePipes(frame)
            val a = FramedLink(pipes.a)
            val b = FramedLink(pipes.b)
            coroutineScope {
                launch { messages.forEach { a.send(it) } }
                launch { messages.reversed().forEach { b.send(it) } }
                val atB = async { List(messages.size) { b.receive() } }
                val atA = async { List(messages.size) { a.receive() } }
                assertEquals(messages.map { it.toList() }, atB.await().map { it.toList() })
                assertEquals(messages.reversed().map { it.toList() }, atA.await().map { it.toList() })
            }
        }
    }

    @Test
    fun `concurrent sends on one link never interleave their frames`(): Unit = runBlocking {
        val pipes = FramePipes(20)
        val sender = FramedLink(pipes.a)
        val receiver = FramedLink(pipes.b)
        val messages = (1..20).map { message(300, it) }
        coroutineScope { messages.forEach { m -> launch { sender.send(m) } } }
        val received = List(messages.size) { receiver.receive().toList() }
        assertEquals(messages.map { it.toList() }.toSet(), received.toSet())
    }

    @Test
    fun `message numbers wrap around after 65536 messages`(): Unit = runBlocking {
        val pipes = FramePipes(514)
        val sender = FramedLink(pipes.a)
        val receiver = FramedLink(pipes.b)
        coroutineScope {
            launch { repeat(65_540) { sender.send(byteArrayOf(it.toByte())) } }
            repeat(65_540) { assertEquals(it.toByte(), receiver.receive().single()) }
        }
    }

    // ---- Integrity: anything wrong closes the link, and nothing corrupt is delivered.

    private fun assertBroken(pipes: FramePipes, messages: List<ByteArray>) = runTest {
        val sender = FramedLink(pipes.a)
        val receiver = FramedLink(pipes.b)
        messages.forEach { sender.send(it) }
        val delivered = mutableListOf<ByteArray>()
        val e = assertThrows<LinkClosedException> {
            repeat(messages.size) { delivered += receiver.receive() }
        }
        assertTrue(e.cause is FramingException, "cause: ${e.cause}")
        assertTrue(pipes.closedB, "the receiver closes the channel")
        delivered.forEachIndexed { i, m -> assertArrayEquals(messages[i], m, "only intact messages are delivered") }
    }

    @Test
    fun `a flipped bit is caught by the CRC`() = assertBroken(
        FramePipes(20) { i, f -> listOf(if (i == 3) f.also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() } else f) },
        messages = listOf(message(200)),
    )

    @Test
    fun `a corrupted length is caught`() = assertBroken(
        // 200 declared as 199: the last frame overruns the declared length.
        FramePipes(20) { i, f -> listOf(if (i == 0) f.also { it[8] = (it[8] - 1).toByte() } else f) },
        messages = listOf(message(200)),
    )

    @Test
    fun `a lost frame is caught`() = assertBroken(
        FramePipes(20) { i, f -> if (i == 2) emptyList() else listOf(f) },
        messages = listOf(message(100), message(100, 7)),
    )

    @Test
    fun `a duplicated frame is caught`() = assertBroken(
        FramePipes(20) { i, f -> if (i == 1) listOf(f, f) else listOf(f) },
        messages = listOf(message(100)),
    )

    @Test
    fun `reordered frames are caught`() {
        var held: ByteArray? = null
        assertBroken(
            FramePipes(20) { i, f ->
                when (i) {
                    1 -> { held = f; emptyList() }
                    2 -> listOf(f, held!!)
                    else -> listOf(f)
                }
            },
            messages = listOf(message(100)),
        )
    }

    @Test
    fun `a lost whole message is caught by its number`() = assertBroken(
        FramePipes(514) { i, f -> if (i == 0) emptyList() else listOf(f) },
        messages = listOf(message(10), message(10, 2)),
    )

    @Test
    fun `a declared length over the limit is refused before buffering`(): Unit = runTest {
        val pipes = FramePipes(514)
        val receiver = FramedLink(pipes.b, maxMessageBytes = 1024)
        FramedLink.split(message(2000), 0, 514).forEach { pipes.a.sendFrame(it) }
        assertThrows<LinkClosedException> { receiver.receive() }
    }

    @Test
    fun `garbage frames are refused`(): Unit = runTest {
        for (garbage in listOf(byteArrayOf(), byteArrayOf(1, 0), byteArrayOf(9, 0, 0, 0, 0, 1, 2), byteArrayOf(1, 0, 0, 0, 0, 0))) {
            val pipes = FramePipes(514)
            pipes.a.sendFrame(garbage)
            assertThrows<LinkClosedException> { FramedLink(pipes.b).receive() }
        }
    }

    @Test
    fun `sender refuses oversized messages and tiny frames`() {
        val link = FramedLink(FramePipes(514).a, maxMessageBytes = 100)
        assertThrows<IllegalArgumentException> { runBlocking { link.send(ByteArray(101)) } }
        assertThrows<IllegalArgumentException> { FramedLink.split(ByteArray(10), 0, 19) }
    }

    // ---- The whole stack: the real sync session over framed links.

    @ParameterizedTest
    @ValueSource(ints = [23, 517])
    fun `a full sync of 100 expenses over framed links`(mtu: Int): Unit = runTest {
        val time = SimTime()
        val a = SimPhone("A", SimIds.device(1), time)
        val b = SimPhone("B", SimIds.device(2), time)
        val g = SimIds.group(1)
        val (m1, m2) = SimIds.member(1) to SimIds.member(2)
        a.createGroup(g, m1)
        a.addMember(g, m2)
        b.joinFrom(a, g)
        repeat(100) { a.addExpense(g, SimIds.expense(it), 1_000L + it, m1, setOf(m1, m2)) }

        val pipes = FramePipes(mtu - 3)
        val (ra, rb) = runBoth(a.session(), FramedLink(pipes.a), b.session(), FramedLink(pipes.b))
        assertTrue(ra.isSuccess && rb.isSuccess, "${ra.outcome} / ${rb.outcome}")
        assertEquals(a.state(g), b.state(g))
        assertEquals(101, rb.eventsReceived)
        // A real measurement of the protocol's size, not of BLE speed: printed for the phase report.
        println("FRAMING mtu=$mtu events=${rb.eventsReceived} bytesAtoB=${ra.bytesSent} framesAtoB=${pipes.framesAtoB} messagesAtoB=${ra.messagesSent}")
    }
}
