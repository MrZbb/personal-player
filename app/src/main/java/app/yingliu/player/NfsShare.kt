package app.yingliu.player

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

private const val PMAP = 100000
private const val MOUNT = 100005
private const val NFS = 100003
private const val FILE = 1
private const val DIRECTORY = 2
private const val MAX_REPLY = 1024 * 1024
private const val BLOCK = 128 * 1024
private val sequence = AtomicInteger()

private fun DataOutputStream.opaque(bytes: ByteArray) {
    writeInt(bytes.size)
    write(bytes)
    repeat((-bytes.size) and 3) { writeByte(0) }
}

private fun ByteBuffer.opaque(limit: Int): ByteArray {
    val count = int
    if (count !in 0..limit || count > remaining()) throw IOException("Invalid XDR length")
    return ByteArray(count).also {
        get(it)
        position(position() + ((-count) and 3))
    }
}

private fun ByteBuffer.flag() =
    when (int) {
        0 -> false
        1 -> true
        else -> throw IOException("Invalid XDR boolean")
    }

private fun ByteBuffer.checkStatus(): ByteBuffer {
    when (val status = int) {
        0 -> return this
        1,
        13 -> throw SourceProblem("没有读取权限，请检查 NFS 匿名访问和客户端端口权限")
        2,
        70 -> throw SourceProblem("NFS 文件或目录不存在，请刷新目录")
        else -> throw SourceProblem("NFS 服务器返回错误（$status）")
    }
}

private data class Attributes(val type: Int, val size: Long, val modified: Long)

private fun ByteBuffer.attributes(): Attributes {
    val type = int
    position(position() + 16) // mode, nlink, uid, gid
    val size = long
    position(position() + 40) // used, rdev, fsid, fileid, atime
    val modified = (int.toLong() and 0xffffffffL) * 1000 + int / 1_000_000
    position(position() + 8) // ctime
    return Attributes(type, size, modified)
}

private fun ByteBuffer.optionalAttributes() = if (flag()) attributes() else null

private class Rpc(private val socket: Socket) : Closeable {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = DataOutputStream(socket.getOutputStream().buffered())

    @Synchronized
    fun call(program: Int, procedure: Int, args: DataOutputStream.() -> Unit): ByteBuffer {
        val id = sequence.incrementAndGet()
        val packet = ByteArrayOutputStream()
        DataOutputStream(packet).run {
            writeInt(id)
            writeInt(0) // CALL
            writeInt(2) // ONC RPC v2
            writeInt(program)
            writeInt(if (program == PMAP) 2 else 3)
            writeInt(procedure)
            if (program == PMAP) {
                writeLong(0) // AUTH_NONE
            } else {
                writeInt(1) // AUTH_SYS, anonymous guest only
                writeInt(28)
                writeInt((System.currentTimeMillis() / 1000).toInt())
                opaque("yingliu".toByteArray())
                writeInt(65534)
                writeInt(65534)
                writeInt(0)
            }
            writeLong(0) // null verifier
            args()
        }
        output.writeInt(packet.size() or Int.MIN_VALUE)
        packet.writeTo(output)
        output.flush()
        val response = readRpcRecord(input)
        if (response.int != id || response.int != 1 || response.int != 0)
            throw IOException("RPC rejected")
        response.int // verifier flavor
        response.opaque(400)
        if (response.int != 0) throw IOException("RPC call failed")
        return response
    }

    override fun close() = socket.close()
}

internal fun readRpcRecord(input: DataInputStream): ByteBuffer {
    var chunks = 0
    var total = 0
    var all: ByteArrayOutputStream? = null
    while (true) {
        val marker = input.readInt()
        val size = marker and Int.MAX_VALUE
        if (++chunks > 256 || size > MAX_REPLY - total) throw IOException("Excessive RPC response")
        val bytes = ByteArray(size)
        input.readFully(bytes)
        if (all == null && marker < 0) return ByteBuffer.wrap(bytes)
        if (all == null) all = ByteArrayOutputStream(size)
        all.write(bytes)
        total += size
        if (marker < 0) return ByteBuffer.wrap(all.toByteArray())
    }
}

private fun InetAddress.openRpc(port: Int): Rpc {
    if (port !in 1..65535) throw SourceProblem("NFS 挂载服务不可用，请在服务器上开启 NFSv3")
    val socket = Socket()
    try {
        socket.soTimeout = 20_000
        socket.connect(InetSocketAddress(this, port), 10_000)
        return Rpc(socket)
    } catch (e: Throwable) {
        socket.close()
        throw e
    }
}

/** Read-only NFSv3 over TCP (RFC 1813). No kernel mount, native binaries or privileged ports. */
internal class NfsShare(private val source: Source, portMapperPort: Int = 111) : Share(source) {
    private val host = lanAddresses(source.host).first()
    private val handles = mutableMapOf<String, ByteArray>()
    private val rpc: Rpc

    init {
        val export = source.networkPath("").trimEnd('/').ifEmpty { "/" }.toByteArray()
        if (export.size > 1024) throw SourceProblem("NFS 导出路径过长")
        val mountPort =
            host.openRpc(portMapperPort).use { mapper ->
                mapper
                    .call(PMAP, 3) {
                        writeInt(MOUNT)
                        writeInt(3)
                        writeInt(6) // TCP
                        writeInt(0)
                    }
                    .int
            }
        host.openRpc(mountPort).use { mount ->
            handles[""] = mount.call(MOUNT, 1) { opaque(export) }.checkStatus().opaque(64)
            // Remove the mountd bookkeeping entry. NFSv3 itself uses stateless file handles.
            runCatching { mount.call(MOUNT, 3) { opaque(export) } }
        }
        rpc = host.openRpc(source.port)
    }

    private fun handle(path: String): ByteArray {
        handles[path]?.let {
            return it
        }
        var current = ""
        var handle = handles.getValue("")
        for (name in path.split('/')) {
            current = join(current, name)
            handle =
                handles[current]
                    ?: rpc.call(NFS, 3) {
                            opaque(handle)
                            opaque(name.toByteArray())
                        }
                        .checkStatus()
                        .opaque(64)
                        .also { handles[current] = it }
        }
        return handle
    }

    private fun attrs(fh: ByteArray) = rpc.call(NFS, 1) { opaque(fh) }.checkStatus().attributes()

    override fun listFiles(path: String): List<Entry> {
        val dir = handle(path)
        var plus = true
        var cookie = 0L
        var verifier = 0L
        val files = mutableListOf<Entry>()
        val visited = mutableSetOf<Long>()
        while (true) {
            val reply =
                rpc.call(NFS, if (plus) 17 else 16) {
                    opaque(dir)
                    writeLong(cookie)
                    writeLong(verifier)
                    writeInt(32 * 1024)
                    if (plus) writeInt(BLOCK)
                }
            if (plus && reply.getInt(reply.position()) == 10004) {
                plus = false // READDIRPLUS is optional.
                continue
            }
            reply.checkStatus().optionalAttributes()
            verifier = reply.long
            while (reply.flag()) {
                reply.long // file id
                val name = reply.opaque(4096).toString(Charsets.UTF_8)
                cookie = reply.long
                val metadata = if (plus) reply.optionalAttributes() else null
                val child = if (plus && reply.flag()) reply.opaque(64) else null
                if (!listedName(name) || '\uFFFD' in name) continue
                val key = join(path, name)
                if (child != null) handles[key] = child
                val info = metadata ?: attrs(handle(key))
                if (info.type == DIRECTORY || info.type == FILE) {
                    files.add(
                        Entry(source.id, key, info.type == DIRECTORY, info.size, info.modified)
                    )
                }
            }
            if (reply.flag()) return files
            if (!visited.add(cookie) || cookie == 0L || files.size > 100_000 || visited.size > 2048)
                throw SourceProblem("NFS 目录无法继续读取，请选择子目录")
        }
    }

    override fun openFile(path: String): ShareFile {
        val fh = handle(path)
        val info = attrs(fh)
        if (info.type != FILE) throw SourceProblem("仅能读取 NFS 普通文件")
        return object : ShareFile(info.size) {
            override fun readAt(buffer: ByteArray, at: Long, offset: Int, size: Int): Int {
                val requested = minOf(size, BLOCK)
                val reply =
                    rpc.call(NFS, 6) {
                            opaque(fh)
                            writeLong(at)
                            writeInt(requested)
                        }
                        .checkStatus()
                reply.optionalAttributes()
                val count = reply.int
                reply.flag() // EOF
                if (count !in 1..requested || count != reply.int || count > reply.remaining())
                    throw IOException("Invalid NFS read")
                reply.get(buffer, offset, count)
                return count
            }
        }
    }

    override fun close() = rpc.close()
}
