package example

import kotlinx.coroutines.launch
import uring.UringConfig

private val USERS = "/users/".encodeToByteArray()
private val TEXT = "text/plain".encodeToByteArray()

/** On `SIGTERM`: the server drains, the background work finishes, the database closes, and the process exits. */
fun main() = serverApp {
    val database = database()
    val background = background()
    val server = uringServer(UringConfig(port = env("PORT")?.toInt() ?: 8080, threads = 2)) { request, response ->
        val id = if (request.pathStartsWith(USERS)) request.pathInt(USERS.size) else null
        val name = id?.let { database.find(it) }
        if (name == null) response.respond(404, null, ByteArray(0))
        else {
            response.respond(200, TEXT, name.encodeToByteArray())
            background.launch { println("audit: read ${database.find(id)}") }
        }
    }
    println("listening on ${server.port}")
}
