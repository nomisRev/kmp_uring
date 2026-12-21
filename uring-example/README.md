# A server on the uring core, with SuspendApp as its edge

`Main.kt` is the example, `ServerApp.kt` the edge. `scripts/check-example.sh [regex]` puts it through its scenarios on
Native, Java 22 and Java 25, each in a process of its own, with real signals, and with `strace` making `io_uring_enter`
fail. It takes about 40 seconds.

What `serverApp` and `uringServer` add to `SuspendApp`:

* A server that fails ends the app. Without it the process lives on and serves nobody.
* Only the first `SIGINT` or `SIGTERM` counts. On Native the handler of SuspendApp 2.4.0 never returns, so each further
  signal holds one more thread. Once that is the thread of the garbage collector, a shutdown that needs a collection hangs.
* A signal while the app starts does not open the server afterwards.
* What a release fails with after a signal is printed. SuspendApp adds it to a cancellation that nobody prints.

What it does not do:

* `SIGHUP`, and `exitProcess` in a handler, end the process without releasing anything.
* A connection that is accepted just before the signal can be closed without an answer. A client has to retry it, or a
  load balancer has to stop sending connections before the signal.
* The handlers of a ring that failed are cancelled but not waited for, so their cleanup can be cut off.
