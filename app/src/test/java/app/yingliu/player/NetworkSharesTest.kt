package app.yingliu.player

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

/** Loopback fixtures exercise the actual protocol implementations without server credentials. */
class NetworkSharesTest {
    private fun listener() =
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5000 }

    private fun server(block: () -> Unit): FutureTask<Unit> =
        FutureTask(block).also { thread(isDaemon = true) { it.run() } }

    @Test
    fun ftpListsUnicodeAndRestartsAtRequestedByte() {
        listener().use { control ->
            val offsets = mutableListOf<Int>()
            val task = server {
                repeat(3) {
                    control.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = socket.getInputStream().bufferedReader()
                        val output = socket.getOutputStream().bufferedWriter()
                        fun send(s: String) {
                            output.write("$s\r\n")
                            output.flush()
                        }
                        send("220 test server")
                        var restart = 0
                        listener().use { data ->
                            while (true) {
                                val line = input.readLine() ?: break
                                when (line) {
                                    "USER reader" -> send("331 password")
                                    "PASS secret" -> send("230 ready")
                                    "TYPE I" -> send("200 binary")
                                    "SIZE /media/海边.mp4" -> send("213 10")
                                    "PASV" ->
                                        send(
                                            "227 (127,0,0,1,${data.localPort / 256},${data.localPort % 256})"
                                        )
                                    "REST 7" -> {
                                        restart = 7
                                        send("350 restart OK")
                                    }
                                    "RETR /media/海边.mp4",
                                    "MLSD /media" -> {
                                        send("150 opening")
                                        data.accept().use { connection ->
                                            val content =
                                                if (line.startsWith("MLSD")) {
                                                    "type=file;size=10;modify=20230602190030; 海边.mp4\r\n" +
                                                        "type=dir; 剧集\r\n" +
                                                        "type=pdir; ..\r\n"
                                                } else {
                                                    offsets.add(restart)
                                                    "0123456789".drop(restart)
                                                }
                                            connection
                                                .getOutputStream()
                                                .write(content.toByteArray())
                                        }
                                        send("226 complete")
                                        break
                                    }
                                    else -> error("unexpected command ${line.substringBefore(' ')}")
                                }
                            }
                        }
                    }
                }
            }
            val s =
                networkSource(
                    SourceKind.FTP,
                    "ftp://127.0.0.1:${control.localPort}/media",
                    user = "reader",
                )
            Share.connect(s, "secret".toCharArray()).use { ftp ->
                val entries = ftp.list("")
                assertEquals(listOf("海边.mp4", "剧集"), entries.map { it.name })
                assertTrue(entries.last().folder)
                assertEquals(10L, entries.first().size)
                ftp.open("海边.mp4").use { file ->
                    assertEquals(10L, file.length)
                    val out = ByteArray(6)
                    assertEquals(3, file.read(out, 0, 0, 3))
                    assertEquals(3, file.read(out, 7, 3, 3))
                    assertEquals("012789", String(out))
                }
            }
            task.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(0, 7), offsets)
        }
    }

    private fun frame(block: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).block() }.toByteArray()

    private fun DataOutputStream.field(raw: String) {
        val bytes = raw.toByteArray()
        writeInt(bytes.size)
        write(bytes)
        repeat((4 - bytes.size % 4) % 4) { writeByte(0) }
    }

    private fun ByteBuffer.field(): String {
        val length = int
        val result = String(ByteArray(length).also { get(it) })
        position(position() + (4 - length % 4) % 4)
        return result
    }

    private fun Socket.exchange(
        program: Int,
        procedure: Int,
        block: DataOutputStream.(ByteBuffer) -> Unit,
    ) {
        soTimeout = 5000
        val request = readRpcRecord(DataInputStream(getInputStream()))
        val reply = frame {
            writeInt(request.int)
            assertEquals(0, request.int)
            assertEquals(2, request.int)
            assertEquals(program, request.int)
            assertEquals(if (program == 100000) 2 else 3, request.int)
            assertEquals(procedure, request.int)
            assertEquals(if (program == 100000) 0 else 1, request.int)
            request.field()
            assertEquals(0L, request.long)
            writeInt(1)
            writeInt(0)
            writeLong(0)
            writeInt(0)
            if (program != 100000 && program != 100005 || program == 100005 && procedure == 1)
                writeInt(0)
            block(request)
            assertEquals(0, request.remaining())
        }
        DataOutputStream(getOutputStream()).apply {
            writeInt(reply.size or Int.MIN_VALUE)
            write(reply)
            flush()
        }
    }

    private fun DataOutputStream.attributes(type: Int) {
        writeInt(type)
        write(ByteArray(16))
        writeLong(6_000_000_000L)
        write(ByteArray(40))
        writeInt(12345)
        writeInt(123_000_000)
        writeLong(0)
    }

    @Test
    fun nfsMountsListsAndReadsPastFourGiB() {
        listener().use { socket ->
            val task = server {
                socket.accept().use { mapper ->
                    mapper.exchange(100000, 3) {
                        assertEquals(100005, it.int)
                        assertEquals(3, it.int)
                        assertEquals(6, it.int)
                        assertEquals(0, it.int)
                        writeInt(socket.localPort)
                    }
                }
                socket.accept().use { mount ->
                    mount.exchange(100005, 1) {
                        assertEquals("/volume1", it.field())
                        field("root")
                        writeInt(1)
                        writeInt(1)
                    }
                    mount.exchange(100005, 3) { assertEquals("/volume1", it.field()) }
                }
                socket.accept().use { nfs ->
                    nfs.exchange(100003, 17) {
                        assertEquals("root", it.field())
                        assertEquals(0L, it.long)
                        assertEquals(0L, it.long)
                        assertTrue(it.int > 0)
                        assertTrue(it.int > 0)
                        writeInt(0)
                        writeLong(451)
                        for ((n, type) in listOf("海边.mp4" to 1, "链接" to 5, "剧集" to 2)) {
                            writeInt(1)
                            writeLong(100L + type)
                            field(n)
                            writeLong(type.toLong())
                            writeInt(1)
                            attributes(type)
                            writeInt(1)
                            field("handle$type")
                        }
                        writeInt(0)
                        writeInt(1)
                    }
                    nfs.exchange(100003, 1) {
                        assertEquals("handle1", it.field())
                        attributes(1)
                    }
                    nfs.exchange(100003, 6) {
                        assertEquals("handle1", it.field())
                        assertEquals(5_999_999_996L, it.long)
                        assertEquals(4, it.int)
                        writeInt(0)
                        writeInt(4)
                        writeInt(1)
                        field("test")
                    }
                }
            }
            val s = networkSource(SourceKind.NFS, "nfs://127.0.0.1:${socket.localPort}/volume1")
            NfsShare(s, socket.localPort).use { nfs ->
                val files = nfs.list("")
                assertEquals(listOf("海边.mp4", "剧集"), files.map { it.name })
                assertEquals(12_345_123L, files.first().modified)
                assertTrue(files.last().folder)
                nfs.open(files.first().path).use { file ->
                    assertEquals(6_000_000_000L, file.length)
                    val buffer = ByteArray(6)
                    assertEquals(4, file.read(buffer, file.length - 4, 1, 5))
                    assertEquals("test", String(buffer, 1, 4))
                }
            }
            task.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun rpcJoinsFragmentsAndBoundsReads() {
        fun rpc(bytes: ByteArray) = readRpcRecord(DataInputStream(bytes.inputStream()))
        val fragments = frame {
            writeInt(4)
            writeInt(33)
            writeInt(Int.MIN_VALUE or 4)
            writeInt(77)
        }
        val data = rpc(fragments)
        assertEquals(33, data.int)
        assertEquals(77, data.int)
        assertThrows(IOException::class.java) { rpc(frame { writeInt(Int.MAX_VALUE) }) }
        assertThrows(IOException::class.java) { rpc(frame { repeat(300) { writeInt(0) } }) }
    }
}
