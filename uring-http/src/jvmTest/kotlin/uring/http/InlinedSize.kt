package uring.http

import uring.TcpConnection

// What serveHttp inlines into its caller with a handler that does nothing else: scripts/check-uring.sh keeps it small,
// so that a caller's own routes have room below the 8,000 bytes HotSpot compiles.
internal suspend fun inlinedServeHttp(connection: TcpConnection) =
    connection.serveHttp { _, response -> response.respond(204, null, EMPTY) }
