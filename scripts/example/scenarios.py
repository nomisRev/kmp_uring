"""Puts the example app through its scenarios, each in a process and on a port of its own (scripts/check-example.sh)."""
import collections, concurrent.futures, os, random, re, signal, socket, subprocess, sys, threading, time

TARGETS = {
    "native": ["/app/build/bin/linuxArm64/{}Executable/uring-example.kexe"],
    "java22": ["/opt/java22/bin/java"],
    "java25": ["java"],
}
JAR = ["--enable-native-access=ALL-UNNAMED", "-Xmx256m", "-cp", "/app/build/libs/uring-example-all.jar"]
ports = iter(range(20000, 30000))
lock = threading.Lock()

def command(target, main):
    if target == "native":
        name = "release" if main == "main" else "scenariosRelease"
        path = f"/app/build/bin/linuxArm64/{name}Executable/"
        return [path + next(f for f in os.listdir(path) if f.endswith(".kexe"))]
    return TARGETS[target] + JAR + ["example.MainKt" if main == "main" else "example.scenarios.ScenariosKt"]

class App:
    def __init__(self, target, main="test", port=None, wait=True, prefix=(), **env):
        with lock: self.port = port or next(ports)
        self.target, self.lines, self.times, self.sockets = target, [], [], []
        self.p = subprocess.Popen([*prefix, *command(target, main)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                                  env={**os.environ, "PORT": str(self.port), **{k: str(v) for k, v in env.items()}})
        self.reader = threading.Thread(target=self.read, daemon=True); self.reader.start()
        if wait: self.log("listening on")
    def read(self):
        for line in self.p.stdout:
            self.times.append(time.monotonic()); self.lines.append(line.rstrip())
    def log(self, text, count=1, timeout=20):
        """Waits for a line, and returns when it came."""
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            # Native writes a line and its end apart, so two can come as one.
            found = [t for l, t in zip(list(self.lines), list(self.times)) for _ in range(l.count(text))]
            if len(found) >= count: return found[count - 1]
            time.sleep(0.005)
        raise AssertionError(f"no {text!r} in the log")
    def has(self, text): return any(text in l for l in self.lines)
    def count(self, text): return sum(l.count(text) for l in self.lines)
    def order(self, *texts):
        at = [next((i for i, l in enumerate(self.lines) if t in l), None) for t in texts]
        assert None not in at and at == sorted(at), f"order {texts}: {at}"
    def signal(self, s=signal.SIGTERM): self.p.send_signal(s); return time.monotonic()
    def exit(self, code, since=None, low=0.0, high=1.5, timeout=30):
        self.p.wait(timeout); took = time.monotonic() - (since or time.monotonic()); self.reader.join(5)
        code = code if isinstance(code, int) else code["native" if self.target == "native" else "jvm"]
        got = self.p.returncode
        assert got == code, f"exit code {got}, not {code}"
        if since: assert low <= took <= high, f"exit after {took:.2f}s, not {low} to {high}"
        return f"exit {got}" + (f" after {took:.2f}s" if since else "")
    def connect(self, timeout=15):
        s = socket.create_connection(("127.0.0.1", self.port), timeout=5); s.settimeout(timeout); self.sockets.append(s); return s
    def send(self, path, s=None):
        s = s or self.connect(); s.sendall(f"GET {path} HTTP/1.1\r\nHost: x\r\n\r\n".encode()); return s
    def get(self, path, s=None): return read(self.send(path, s))
    def last(self, s):
        """The last response of a connection, which the client then closes."""
        r = read(s); assert "Connection: close" in r[1]; s.close(); return r
    def ring_threads(self):
        d = f"/proc/{self.p.pid}/task"
        # Kotlin/Native does not name its threads: a ring's is the one inside io_uring_enter.
        return sorted(int(t) for t in os.listdir(d) if open(f"{d}/{t}/syscall").read().startswith("426 "))
    def break_ring(self, index=0):
        """The next io_uring_enter of one ring fails with EIO, which only a kernel in trouble answers."""
        tid = self.ring_threads()[index]
        t = subprocess.Popen(["strace", "-q", "-o", "/dev/null", "-e", "trace=io_uring_enter", "-e", "inject=io_uring_enter:error=EIO:when=1", "-p", str(tid)],
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.strace = t
        self.log("io_uring_enter failed: errno 5")
        return time.monotonic()

class Cut(Exception): pass

def read(s):
    """One response as (status, headers, body), None at a clean end before one, Cut when it ends in the middle."""
    data = b""
    while b"\r\n\r\n" not in data:
        try: more = s.recv(1 << 16)
        except ConnectionResetError:
            if data: raise Cut("reset in head")
            raise
        if not more:
            if data: raise Cut("eof in head")
            return None
        data += more
    head, body = data.split(b"\r\n\r\n", 1)
    length = int(re.search(rb"Content-Length: (\d+)", head)[1])
    while len(body) < length:
        try: more = s.recv(1 << 16)
        except ConnectionResetError: raise Cut("reset in body")
        if not more: raise Cut("eof in body")
        body += more
    return int(head.split()[1]), head.decode(), body.decode()

def refused(app):
    try: app.connect().close()
    except (ConnectionRefusedError, ConnectionResetError): return True
    return False

def gone(s):
    try: return s.recv(10) == b""
    except ConnectionResetError: return True

SCENARIOS = []
def scenario(name):
    def add(f): SCENARIOS.append((name, f)); return f
    return add

BOTH = lambda jvm, native: {"jvm": jvm, "native": native}
SHORT = dict(GRACE=1000, TIMEOUT=2000)

# --- Stopping by a signal

@scenario("example: serves, then SIGTERM releases background work, then the database")
def f(t):
    a = App(t, "main"); s = a.connect()
    assert a.get("/users/42", s)[2] == "Ada" and a.get("/users/1", s)[0] == 404
    a.log("audit: read Ada"); at = a.signal(); r = a.exit(143, at)
    a.order("database open", "listening", "audit", "background work ended", "database closed"); return r

@scenario("example: SIGINT")
def f(t):
    a = App(t, "main"); r = a.exit(130, a.signal(signal.SIGINT)); a.order("background work ended", "database closed"); return r

@scenario("block that ends in awaitCancellation(): SIGTERM")
def f(t):
    a = App(t, AWAIT=1); r = a.exit(143, a.signal()); a.order("background work ended", "database closed"); return r

@scenario("idle keep-alive connection is closed at once, new ones are refused")
def f(t):
    a = App(t); idle = a.connect(); a.get("/users/42", idle); busy = a.send("/slow/1500"); a.log("handler entered")
    at = a.signal(); assert gone(idle); closed = time.monotonic() - at
    assert closed < 0.5, f"closed after {closed:.2f}s"
    # Each ring closes its own listener, so one can still take a connection for a moment. It closes it without an answer.
    while not refused(a): assert time.monotonic() - at < 0.2, "still accepts"
    shut = time.monotonic() - at; assert all(refused(a) for _ in range(50))
    assert a.last(busy)[0] == 200
    return a.exit(143, at, 0.5, 2.5) + f", idle closed after {closed * 1000:.0f} ms, all refused after {shut * 1000:.0f} ms"

@scenario("half a request head at SIGTERM does not hold up the stop")
def f(t):
    a = App(t); s = a.connect(); s.sendall(b"GET /users/42 HT"); time.sleep(0.1)
    at = a.signal(); assert gone(s); return a.exit(143, at)

@scenario("request in flight finishes in the grace period, with Connection: close")
def f(t):
    a = App(t); s = a.send("/slow/1500"); a.log("handler entered"); at = a.signal()
    status, _, body = a.last(s); assert (status, body) == (200, "slow Ada")
    r = a.exit(143, at, 1.0, 3.0); a.order("handler left", "background work ended", "database closed"); return r

@scenario("client that keeps the connection open after Connection: close costs 2s more")
def f(t):
    a = App(t); s = a.send("/slow/500"); a.log("handler entered"); at = a.signal(); assert read(s)[2] == "slow Ada"
    r = a.exit(143, at, 2.0, 3.5); return r

@scenario("handler over its grace is cancelled, and its cleanup still has the database")
def f(t):
    a = App(t, GRACE=1000, TIMEOUT=4000); s = a.send("/cleanup/1000"); a.log("handler entered"); at = a.signal()
    cancelled = a.log("handler cancelled") - at; assert 0.9 < cancelled < 1.6, cancelled
    r = a.exit(143, at, 1.9, 3.0); a.order("handler cancelled", "cleaned up with Ada", "database closed")
    assert not a.has("still runs"); assert gone(s); return r

@scenario("default times: cancelled after 5s, given up on after 10s")
def f(t):
    a = App(t); a.send("/cleanup/60000"); a.log("handler entered"); at = a.signal()
    cancelled = a.log("handler cancelled") - at; assert 4.9 < cancelled < 5.8, cancelled
    r = a.exit(143, at, 9.9, 11.5); a.order("still runs after 10s", "database closed"); return r

@scenario("handler that refuses cancellation is left behind at the timeout")
def f(t):
    a = App(t, **SHORT); a.send("/stubborn/60000"); a.log("handler entered"); at = a.signal()
    r = a.exit(143, at, 1.9, 3.2); a.order("still runs", "background work ended", "database closed"); return r

@scenario("handler that blocks its thread is left behind at the timeout")
def f(t):
    a = App(t, **SHORT); a.send("/block/60000"); a.log("handler entered"); at = a.signal()
    r = a.exit(143, at, 1.9, 3.2); a.order("still runs", "background work ended", "database closed"); return r

@scenario("handler that blocks its thread, but ends in time, answers")
def f(t):
    a = App(t); s = a.send("/block/1000"); a.log("handler entered"); at = a.signal(); assert a.last(s)[0] == 500
    return a.exit(143, at, 0.5, 2.5)

@scenario("client that does not read its response is cut off after the grace")
def f(t):
    a = App(t, **SHORT); a.send("/big"); a.log("handler entered"); time.sleep(0.2); at = a.signal()
    r = a.exit(143, at, 0.9, 2.0); assert not a.has("still runs"); return r

@scenario("client that reads a big response slowly gets all of it")
def f(t):
    a = App(t); s = a.send("/big"); a.log("handler entered"); time.sleep(0.3); at = a.signal(); time.sleep(0.5)
    assert len(read(s)[2]) == 32 << 20; s.close(); return a.exit(143, at, 0.5, 4.0)

@scenario("SuspendApp's timeout shorter than the server's: resources are not released")
def f(t):
    a = App(t, GRACE=5000, TIMEOUT=10000, APP_TIMEOUT=1000); a.send("/stubborn/60000"); a.log("handler entered")
    r = a.exit(BOTH(143, 255), a.signal(), 0.9, 2.2); assert not a.has("database closed"); return r

@scenario("background work finishes after the server, with the database")
def f(t):
    a = App(t); a.get("/background/1000"); at = a.signal(); r = a.exit(143, at, 0.8, 2.5)
    a.order("background work done with Ada", "background work ended", "database closed"); return r

@scenario("release that fails: the other resources are released")
def f(t):
    a = App(t, FAIL_RELEASE=1); r = a.exit(143, a.signal()); a.order("background work ended", "database closed")
    assert a.has("cannot release"); return r

def again(first, then, times):
    def f(t):
        a = App(t); held = [a.send("/slow/1500") for _ in range(8)]; a.log("handler entered", 8); at = a.signal(first)
        for _ in range(times): time.sleep(0.03); a.signal(then)
        for s in held: assert a.last(s)[2] == "slow Ada"
        r = a.exit(128 + first, at, 1.0, 3.0); a.order("handler left", "database closed"); return r
    return f
scenario("a second SIGINT during the drain changes nothing")(again(signal.SIGINT, signal.SIGINT, 1))
scenario("SIGTERM during the drain of a SIGINT changes nothing")(again(signal.SIGINT, signal.SIGTERM, 1))
scenario("30 more SIGTERMs during the drain change nothing")(again(signal.SIGTERM, signal.SIGTERM, 30))

@scenario("SIGHUP (terminal closed)")
def f(t):
    a = App(t); r = a.exit(BOTH(129, -1), a.signal(signal.SIGHUP))
    return r + (", resources released" if a.has("database closed") else ", resources NOT released")

# --- A ring that fails

@scenario("ring fails while idle: the app ends")
def f(t):
    a = App(t); at = a.break_ring()
    r = a.exit(255, at); a.order("background work ended", "database closed"); return r

@scenario("ring fails, block sits in awaitCancellation(): the app ends")
def f(t):
    a = App(t, THREADS=1, AWAIT=1); at = a.break_ring(); r = a.exit(255, at)
    assert a.has("io_uring_enter failed"); a.order("background work ended", "database closed"); return r

@scenario("one ring of three fails: handlers on all three are cancelled, and clean up")
def f(t):
    a = App(t, THREADS=3, GRACE=5000)
    held = [a.send("/cleanup/200") for _ in range(24)]; a.log("handler entered", 24)
    at = a.break_ring(1)
    r = a.exit(255, at); n = a.count("handler cancelled")
    assert n == 24, f"{n} of 24 cancelled"; a.order("handler cancelled", "database closed"); assert all(map(gone, held))
    done = a.count("cleaned up with Ada")
    return r + f", {done} of 24 cleaned up"

@scenario("ring fails during the drain: the drain ends")
def f(t):
    a = App(t, THREADS=1); a.send("/stubborn/60000"); a.log("handler entered"); at = a.signal(); time.sleep(0.3)
    a.break_ring()
    r = a.exit(143, at, 0.2, 1.8); assert a.has("io_uring_enter failed"); a.order("background work ended", "database closed"); return r

# --- Starting

@scenario("port taken: exits with the reason, and releases")
def f(t):
    with socket.socket() as s:
        s.bind(("0.0.0.0", 0)); s.listen(); a = App(t, port=s.getsockname()[1], wait=False); r = a.exit(255, timeout=20)
    assert a.has("PortTakenException"); a.order("database open", "background work ended", "database closed"); return r

@scenario("block fails before the server: exits with the reason, and releases")
def f(t):
    a = App(t, wait=False, FAIL_START=1); r = a.exit(255, timeout=20); assert a.has("cannot start"); a.order("database open", "database closed"); return r

@scenario("SIGTERM while a resource is acquired: it is released, and the server never starts")
def f(t):
    a = App(t, wait=False, SLOW_START=1000); a.log("starting slowly"); time.sleep(0.2); at = a.signal()
    r = a.exit(143, at, 0.5, 2.5); assert a.has("slow start released") and not a.has("listening"); return r

@scenario("ten SIGTERMs at random moments of the start")
def f(t):
    codes = collections.Counter()
    for _ in range(10):
        a = App(t, wait=False); time.sleep(random.uniform(0, 0.06 if t == "native" else 0.6)); a.signal(); a.p.wait(10); a.reader.join(5)
        codes[a.p.returncode] += 1
        if a.has("database open") : assert a.has("database closed"), f"exit {a.p.returncode}"
    assert set(codes) <= {143, -15}, codes
    return "exits " + ", ".join(f"{c}x {k}" for k, c in codes.items())

@scenario("restart on the same port at once, after SIGTERM and after SIGKILL")
def f(t):
    a = App(t)
    for s in [signal.SIGTERM, signal.SIGKILL] * 3:
        c = a.connect(); a.get("/users/42", c); a.signal(s); a.p.wait(10); a = App(t, port=a.port); assert a.get("/users/42")[2] == "Ada"
    return a.exit(143, a.signal())

# --- While it runs

@scenario("handler that throws ends its connection only")
def f(t):
    a = App(t); other = a.connect(); a.get("/users/42", other)
    for _ in range(5): assert gone(a.send("/throw"))
    assert a.get("/users/42", other)[2] == "Ada" and a.get("/users/42")[2] == "Ada"; return a.exit(143, a.signal())

@scenario("background work that fails does not end the app")
def f(t):
    a = App(t); a.get("/background-fails"); a.log("background failed: on purpose"); assert a.get("/users/42")[2] == "Ada"
    a.get("/background/1"); a.log("background work done"); return a.exit(143, a.signal())

@scenario("clients that reset in the middle of a request")
def f(t):
    a = App(t)
    for i in range(50):
        s = a.send("/slow/300"); a.log("handler entered", i + 1); s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, b"\1\0\0\0\0\0\0\0"); s.close()
    a.log("handler left", 50); assert a.get("/users/42")[2] == "Ada"; return a.exit(143, a.signal())

@scenario("app stops its own server: drains, releases, exits 0")
def f(t):
    a = App(t); s = a.send("/slow/500"); a.log("handler entered"); at = time.monotonic(); assert a.get("/complete")[2] == "bye"; a.sockets[-1].close()
    assert a.last(s)[2] == "slow Ada"; r = a.exit(0, at, 0.3, 2.0); a.order("background work ended", "database closed"); return r

@scenario("exitProcess in a handler: exits without a deadlock")
def f(t):
    a = App(t); at = time.monotonic(); a.send("/exit/3"); r = a.exit(3, at)
    return r + (", resources released" if a.has("database closed") else ", resources NOT released")

def load(t, rounds, keep):
    total = collections.Counter()
    for _ in range(rounds):
        a = App(t); stop = threading.Event(); seen = collections.Counter(); guard = threading.Lock()
        def client():
            mine = collections.Counter(); s = None
            while not stop.is_set():
                fresh = s is None
                try: s = s or a.connect()
                except OSError: mine["connection refused"] += 1; break
                try: r = read(a.send("/users/42", s))
                except Cut as e: mine[f"CUT {e}"] += 1; break
                except OSError: mine["reset, no response" + (", new connection" if fresh else "")] += 1; s = None; continue
                if r is None: mine["closed, no response" + (", new connection" if fresh else "")] += 1; s = None; continue
                assert r[2] == "Ada"; mine["answered"] += 1
                if "Connection: close" in r[1]: mine["answered with close"] += 1; assert s.recv(10) == b"", "more after close"; s = None
                elif not keep: s.close(); s = None
            with guard: seen.update(mine)
        cs = [threading.Thread(target=client) for _ in range(16)]; [c.start() for c in cs]
        time.sleep(random.uniform(0.3, 0.6)); at = a.signal(); a.exit(143, at, 0, 4.0); stop.set(); [c.join(20) for c in cs]
        assert not any(c.is_alive() for c in cs); a.order("background work ended", "database closed"); total.update(seen)
    assert not any(k.startswith("CUT") for k in total), dict(total)
    return ", ".join(f"{k}: {n}" for k, n in sorted(total.items()))
scenario("SIGTERM under load, keep-alive, 10 times: no response is cut")(lambda t: load(t, 10, True))
scenario("SIGTERM under load, a connection per request, 10 times: no response is cut")(lambda t: load(t, 10, False))

def run(job):
    target, name, f = job; begin = time.monotonic()
    try: return target, name, True, f(target) or ""
    except Exception as e:
        return target, name, False, f"{type(e).__name__}: {e}"

if __name__ == "__main__":
    targets = sys.argv[1].split(","); pattern = sys.argv[2] if len(sys.argv) > 2 else ""
    apps = []; init = App.__init__
    local = threading.local()
    def tracked(self, *args, **kw): local.apps = getattr(local, "apps", []) + [self]; init(self, *args, **kw)
    App.__init__ = tracked
    def job(j):
        local.apps = []; result = run(j)
        logs = [a.lines[-25:] for a in local.apps[-1:]]
        for a in local.apps:
            if a.p.poll() is None: a.p.kill()
        return *result, logs
    jobs = [(t, n, f) for t in targets for n, f in SCENARIOS if re.search(pattern, n)]
    failed = 0
    with concurrent.futures.ThreadPoolExecutor(int(os.environ.get("JOBS", 6))) as pool:
        for target, name, ok, detail, logs in pool.map(job, jobs):
            failed += not ok; print(f"{'ok  ' if ok else 'FAIL'} {target:7} {name}: {detail}", flush=True)
            if not ok: print("\n".join("       | " + l for log in logs for l in log), flush=True)
    print(f"{len(jobs) - failed} of {len(jobs)} passed"); sys.exit(failed > 0)
