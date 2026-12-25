package bench

import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelOption
import io.netty.channel.IoHandlerFactory
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.ServerChannel
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.epoll.EpollIoHandler
import io.netty.channel.epoll.EpollServerSocketChannel
import io.netty.channel.socket.SocketChannel
import io.netty.channel.uring.IoUringIoHandler
import io.netty.channel.uring.IoUringServerSocketChannel
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpHeaderValues
import io.netty.handler.codec.http.HttpObject
import io.netty.handler.codec.http.HttpRequest
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpServerCodec
import io.netty.handler.codec.http.HttpVersion
import io.netty.util.AsciiString

// The workload of kronos-app/src/commonMain/kotlin/bench/Main.kt, the same response bytes.

private val PLAINTEXT_BODY: ByteBuf = Unpooled.unreleasableBuffer(Unpooled.directBuffer().writeBytes("Hello, World!".toByteArray()))
private val TEXT_PLAIN = AsciiString.cached("text/plain")
private val JSON = AsciiString.cached("application/json")
private const val USERS = "/users/"

private data class User(val id: Int, val name: String)

private fun lookup(id: Int): User? = if (id == 42) User(42, "Ada") else null

private class Handler : SimpleChannelInboundHandler<HttpObject>() {
    override fun channelRead0(ctx: ChannelHandlerContext, msg: HttpObject) {
        if (msg !is HttpRequest) return
        val uri = msg.uri()
        val response = when {
            uri == "/plaintext" -> DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, PLAINTEXT_BODY.duplicate()).also {
                it.headers().set(HttpHeaderNames.CONTENT_TYPE, TEXT_PLAIN).setInt(HttpHeaderNames.CONTENT_LENGTH, 13)
            }
            uri.startsWith(USERS) -> {
                val user = uri.substring(USERS.length).toIntOrNull()?.let(::lookup)
                if (user == null) notFound()
                else {
                    val body = "{\"id\":${user.id},\"name\":\"${user.name}\"}".toByteArray()
                    DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.wrappedBuffer(body)).also {
                        it.headers().set(HttpHeaderNames.CONTENT_TYPE, JSON).setInt(HttpHeaderNames.CONTENT_LENGTH, body.size)
                    }
                }
            }
            else -> notFound()
        }
        ctx.write(response, ctx.voidPromise())
    }

    private fun notFound() = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND, Unpooled.EMPTY_BUFFER).also {
        it.headers().set(HttpHeaderNames.CONTENT_LENGTH, HttpHeaderValues.ZERO)
    }

    // One flush per read, as Kronos does: pipelined requests go out together.
    override fun channelReadComplete(ctx: ChannelHandlerContext) {
        ctx.flush()
    }

    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
        ctx.close()
    }
}

fun main() {
    val transport = System.getenv("TRANSPORT") ?: "epoll"
    val port = System.getenv("PORT")?.toInt() ?: 8080
    val threads = System.getenv("THREADS")?.toInt() ?: 4
    val (factory: IoHandlerFactory, channel: Class<out ServerChannel>) = when (transport) {
        "epoll" -> EpollIoHandler.newFactory() to EpollServerSocketChannel::class.java
        "io_uring" -> IoUringIoHandler.newFactory() to IoUringServerSocketChannel::class.java
        else -> error("TRANSPORT is epoll or io_uring, not $transport")
    }
    val group = MultiThreadIoEventLoopGroup(threads, factory)
    ServerBootstrap()
        .group(group)
        .channel(channel)
        .option(ChannelOption.SO_BACKLOG, 4096)
        .childOption(ChannelOption.TCP_NODELAY, true)
        .childHandler(object : ChannelInitializer<SocketChannel>() {
            override fun initChannel(ch: SocketChannel) {
                ch.pipeline().addLast(HttpServerCodec(), Handler())
            }
        })
        .bind(port).sync()
    println("netty-$transport: $threads event loops on :$port")
}
