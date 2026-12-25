package bench

import kronos.KronosServer
import kronos.RecvItem
import kronos.ServerConfig
import kronos.TcpConnection
import kronos.TcpOptions
import kronos.glyph11.Glyph11
import kronos.glyph11.HttpParseException
import kronos.glyph11.RequestHead

// The workload is in shared/src/bench/Workload.kt. Keep-alive, and pipelined requests answered with one flush per
// read.

expect fun env(name: String): String?

private suspend fun serve(connection: TcpConnection) {
    val item = RecvItem()
    val buffer = ByteArray(8192)
    val head = RequestHead()
    var used = 0
    while (true) {
        val snapshot = connection.read()
        var answered = false
        while (connection.tryGetItem(snapshot, item)) {
            try {
                var off = 0
                while (off < item.length) {
                    val count = minOf(buffer.size - used, item.length - off)
                    item.copyTo(buffer, used, off, count)
                    used += count
                    off += count
                    var start = 0
                    while (start < used) {
                        val consumed = try {
                            Glyph11.parse(buffer, start, used - start, head)
                        } catch (_: HttpParseException) {
                            connection.write(BAD_REQUEST)
                            connection.flush()
                            return
                        }
                        if (consumed == 0) break
                        // Glyph11 gives offsets into the buffer it was handed.
                        respond(buffer, head.pathStart, head.pathLength) { connection.write(it) }
                        answered = true
                        start += consumed
                    }
                    if (start == 0 && used == buffer.size) {
                        connection.write(BAD_REQUEST)
                        connection.flush()
                        return
                    }
                    buffer.copyInto(buffer, 0, start, used)
                    used -= start
                }
            } finally {
                connection.returnBuffer(item)
            }
        }
        if (answered) connection.flush()
        if (snapshot.isClosed) return
    }
}

fun main() {
    val port = env("PORT")?.toInt() ?: 8080
    val threads = env("THREADS")?.toInt() ?: 4
    val config = ServerConfig(
        proactorCount = threads,
        pinProactors = env("PIN") == "1",
        ringEntries = 4096,
        recvBufferSize = 16 * 1024,
        recvSlots = 2048,
        tcp = TcpOptions(port = port, listenBacklog = 4096),
    )
    val server = KronosServer(config, handler = ::serve).start()
    println("kronos: $threads proactors on :$port")
    server.join()
}
