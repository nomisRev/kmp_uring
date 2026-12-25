package uring

import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

// Each argument is a misuse of native memory that checked memory must catch: the probe halts with status 66 and says
// what it found, and getting to the end exits with 1. Run with -During.checkMemory=true by scripts/check-uring.sh, one
// misuse at a time.
fun main(args: Array<String>) {
    check(NativeMemory.checked) { "run with -During.checkMemory=true" }
    when (args.single()) {
        "use-after-free" -> {
            val address = NativeMemory.allocate(64)
            NativeMemory.free(address, 64)
            getByte(address)
        }
        "past-the-end" -> {
            val address = NativeMemory.allocate(100)
            putByte(address + 100, 1)
        }
        "wrong-free" -> NativeMemory.free(NativeMemory.allocate(100), 50)
        // A chunk is the handler's until it releases it: then the kernel has its buffer again.
        "chunk-after-release" -> serve { c ->
            check(c.receive())
            val address = c.chunkAddress
            c.release()
            getByte(address)
        }
        // A chunk is as long as what was received, not as its buffer.
        "past-the-chunk" -> serve { c ->
            check(c.receive())
            getByte(c.chunkAddress + c.chunkLength)
        }
        // What a flush sends may not change until the send completes: here from a coroutine that runs meanwhile.
        "write-during-send" -> serve { c ->
            val buffer = c.reserve(1024)
            c.commit(1024)
            CoroutineScope(currentCoroutineContext()).launch { putByte(buffer, 1) }
            c.flush()
        }
        else -> error("no such misuse: ${args.single()}")
    }
    System.err.println("not caught")
    kotlin.system.exitProcess(1)
}

// A server whose handler runs [handler] for a client that sends a few bytes.
private fun serve(handler: suspend (TcpConnection) -> Unit) {
    val server = runBlocking { Server(UringConfig(port = 0, threads = 1, recvBuffers = 4, recvBufferSize = 4096)) { handler(it) }.start() }
    Socket("127.0.0.1", server.port).use { s ->
        s.soTimeout = 5000
        s.getOutputStream().write("hello".encodeToByteArray())
        s.getInputStream().read()
    }
}
