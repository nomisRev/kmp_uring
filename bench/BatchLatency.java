import java.net.Socket;
import java.util.Arrays;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** One extra client measuring complete plaintext batches while wrk drives the server. */
class BatchLatency {
    public static void main(String[] args) throws Exception {
        byte[] request = "GET /plaintext HTTP/1.1\r\nHost: local\r\n\r\n".repeat(16).getBytes(US_ASCII);
        String one = "HTTP/1.1 200 OK\r\nDate: Sun, 06 Nov 1994 08:49:37 GMT\r\nContent-Type: text/plain\r\nContent-Length: 13\r\n\r\nHello, World!";
        byte[] expected = one.repeat(16).getBytes(US_ASCII);
        byte[] response = new byte[expected.length];
        long[] times = new long[500000];
        try (var socket = new Socket("127.0.0.1", 8080)) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(2000);
            var in = socket.getInputStream();
            var out = socket.getOutputStream();
            int n = 0;
            long from = System.nanoTime() + 500_000_000L;
            while (System.nanoTime() < from + 3_000_000_000L) {
                long t = System.nanoTime();
                out.write(request);
                int bytes = in.readNBytes(response, 0, expected.length);
                long elapsed = System.nanoTime() - t;
                if (bytes != expected.length) throw new AssertionError();
                // The 25 bytes of each Date's value up to " GMT" vary.
                for (int i = 0; i < expected.length; i++) {
                    int at = i % one.length();
                    if (response[i] != expected[i] && (at < 23 || at >= 48)) throw new AssertionError();
                }
                if (t >= from) times[n++] = elapsed;
            }
            Arrays.sort(times, 0, n);
            System.out.printf("%d,%d,%d,%d%n", n, times[n / 2] / 1000, times[99 * n / 100] / 1000,
                times[999 * n / 1000] / 1000);
        }
    }
}
