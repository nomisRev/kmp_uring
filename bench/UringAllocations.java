import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.net.ConnectException;
import java.net.Socket;

import static java.nio.charset.StandardCharsets.US_ASCII;

/** Heap allocation on a single proactor. Keep client allocations on the main thread. */
class UringAllocations {
    private static final int REQUESTS = 25_000;
    private static final byte[] REQUEST =
        "GET /plaintext HTTP/1.1\r\nHost: local\r\n\r\n".getBytes(US_ASCII);
    // The 25 bytes of the Date's value up to " GMT" vary.
    private static final byte[] EXPECTED =
        "HTTP/1.1 200 OK\r\nDate: Sun, 06 Nov 1994 08:49:37 GMT\r\nContent-Type: text/plain\r\nContent-Length: 13\r\n\r\nHello, World!"
            .getBytes(US_ASCII);
    private static final int DATE = 23;

    public static void main(String[] args) {
        try {
            var mx = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
            if (!mx.isThreadAllocatedMemoryEnabled()) throw new UnsupportedOperationException("Allocation tracking disabled");
            Thread.startVirtualThread(() -> bench.MainKt.main());
            try (var connection = connect()) {
                long id = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.getName().equals("uring-0")).findFirst().orElseThrow().threadId();
                measure(mx, id, connection, 1, REQUESTS);
                measure(mx, id, connection, 16, REQUESTS / 4);
                measure(mx, id, null, 1, 2_500);
            }
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    private static void measure(ThreadMXBean mx, long id, Socket persistent, int depth, int batches) throws Exception {
        boolean reconnect = persistent == null;
        String label = reconnect ? "reconnect" : "depth " + depth;
        byte[] request = new String(REQUEST, US_ASCII).repeat(depth).getBytes(US_ASCII);
        byte[] expected = new String(EXPECTED, US_ASCII).repeat(depth).getBytes(US_ASCII);
        byte[] response = new byte[expected.length];
        for (int round = 0; round < 4; round++) {
            long start = mx.getThreadAllocatedBytes(id);
            for (int i = 0; i < batches; i++) {
                try (var fresh = reconnect ? connect() : null) {
                    var socket = reconnect ? fresh : persistent;
                    socket.getOutputStream().write(request);
                    var in = socket.getInputStream();
                    if (in.readNBytes(response, 0, response.length) != response.length || !matches(response, expected))
                        throw new AssertionError("Unexpected response: " + new String(response, US_ASCII));
                }
            }
            long bytes = mx.getThreadAllocatedBytes(id) - start;
            System.out.printf("%s %s %.2f B/request%n", label, round == 0 ? "warm-up" : "round " + round,
                (double) bytes / (depth * batches));
        }
    }

    private static boolean matches(byte[] response, byte[] expected) {
        for (int i = 0; i < expected.length; i++) {
            int at = i % EXPECTED.length;
            if (response[i] != expected[i] && (at < DATE || at >= DATE + 25)) return false;
        }
        return true;
    }

    private static Socket connect() throws Exception {
        for (int i = 0; i < 200; i++) {
            try {
                var socket = new Socket("127.0.0.1", 8080);
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(5000);
                return socket;
            } catch (ConnectException e) {
                Thread.sleep(25);
            }
        }
        throw new AssertionError("Listener did not start");
    }
}
