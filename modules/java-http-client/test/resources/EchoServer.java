import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

class EchoServer {
    public static void main(String[] args) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var stopping = new CountDownLatch(1);
        server.createContext("/", exchange -> handle(exchange, stopping));
        server.start();
        System.out.println(server.getAddress().getPort());
        try {
            System.in.read(); // EOF when the test finishes or its process exits.
        } finally {
            stopping.countDown();
            server.stop(0);
        }
    }

    private static void handle(HttpExchange exchange, CountDownLatch stopping) throws IOException {
        var headers = exchange.getRequestHeaders();
        byte[] response;
        try {
            switch (exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()) {
                case "GET /never":
                    stopping.await();
                    return;
                case "POST /expect":
                    var expect = headers.getFirst("Expect");
                    var length = headers.getFirst("Content-Length");
                    response = ((expect == null ? "" : expect) + "|" + (length == null ? "-1" : length))
                            .getBytes(StandardCharsets.UTF_8);
                    break;
                case "POST /echo":
                    InputStream body = exchange.getRequestBody();
                    String encoding = headers.getFirst("Content-Encoding");
                    if ("gzip".equals(encoding)) body = new GZIPInputStream(body);
                    else if ("deflate".equals(encoding)) body = new InflaterInputStream(body);
                    try (InputStream decoded = body) {
                        response = decoded.readAllBytes();
                    }
                    break;
                default:
                    exchange.sendResponseHeaders(404, -1);
                    return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }
}
