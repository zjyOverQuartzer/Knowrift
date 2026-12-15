
package app.knowrift.adapter.agent.springai;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;

/** Sends one fixed OpenAI-compatible probe to an explicitly authorized local receiver. */
public final class LocalConnectionProbe {
    public static final String PROMPT = "Reply with OK. This is a synthetic Knowrift connection check.";

    private LocalConnectionProbe() {}

    public static boolean supported(URI endpoint) {
        return "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
            && endpoint.getPort() > 0;
    }

    public static boolean send(Socket socket, URI endpoint, String model, String credential, long deadline)
            throws IOException {
        if (!supported(endpoint)) throw new IOException("Local receiver required");
        var path = endpoint.getRawPath().replaceFirst("/+$", "") + "/chat/completions";
        var payload = JsonMapper.builder().build().createObjectNode()
                .put("model", model).put("max_tokens", 4).put("stream", false);
        payload.putArray("messages").addObject().put("role", "user").put("content", PROMPT);
        var body = JsonMapper.builder().build().writeValueAsBytes(payload);
        var headers = "POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + endpoint.getPort()
                + "\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                + (credential == null ? "" : "\r\nAuthorization: Bearer " + credential) + "\r\n\r\n";
        // One literal address, one socket and one write sequence. No proxy, redirect or retry.
        try (socket) {
            var loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
            socket.connect(new InetSocketAddress(loopback, endpoint.getPort()), remaining(deadline));
            remaining(deadline);
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(body);
            var line = new StringBuilder();
            var input = new BufferedInputStream(socket.getInputStream());
            while (line.length() < 512) {
                socket.setSoTimeout(remaining(deadline));
                int next = input.read();
                if (next < 0) break;
                if (next == '\n') return line.toString().matches("HTTP/1\\.[01] 2[0-9]{2}( [\\x20-\\x7E]*)?\\r");
                line.append((char) next);
            }
            return false;
        }
    }

    private static int remaining(long deadline) throws IOException {
        var millis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (millis <= 0) throw new java.net.SocketTimeoutException();
        return (int) millis;
    }
}
