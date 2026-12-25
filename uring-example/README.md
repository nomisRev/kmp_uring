# A server on the uring core, with SuspendApp as its edge

`Main.kt` is the app, and `Resources.kt` what it uses. A signal releases the resources, the last one first.

What to know about SuspendApp 2.4.0:

* On Native its signal handler never returns, so many signals in a row can hang the shutdown.
* What a release fails with after a signal is not printed.
* `SIGHUP`, and `exitProcess` in a handler, end the process without releasing anything.

What to know about the server:

* A connection that is accepted just before the signal can be closed without an answer. A client has to retry it, or a
  load balancer has to stop sending connections before the signal.
* The handlers of a ring that failed are cancelled but not waited for, so their cleanup can be cut off.
