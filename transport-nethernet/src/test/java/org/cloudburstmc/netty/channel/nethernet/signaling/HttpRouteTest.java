/*
 * Copyright 2026 CloudburstMC
 *
 * CloudburstMC licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.cloudburstmc.netty.channel.nethernet.signaling;

import io.netty.buffer.Unpooled;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import org.cloudburstmc.netty.util.nethernet.OperatorIdentity;
import org.cloudburstmc.netty.util.nethernet.TokenTrust;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Routes a host adds to the signaling port, and the files they stream.
 */
class HttpRouteTest {
    private static final HttpRoute HELLO = exchange ->
            exchange.respond(HttpResponseStatus.OK, "text/plain", Unpooled.copiedBuffer("hello", StandardCharsets.UTF_8));

    private final EventLoopGroup group = new NioEventLoopGroup(1);
    private NetherNetHTTPServerSignaling signaling;
    private int port;

    @TempDir
    Path dir;

    @AfterEach
    void tearDown() {
        if (this.signaling != null) {
            this.signaling.close();
        }
        this.group.shutdownGracefully();
    }

    private NetherNetHTTPServerSignaling.Builder builder() throws Exception {
        return new NetherNetHTTPServerSignaling.Builder()
                .setIdentity(OperatorIdentity.generate("example.test"))
                .setTokenTrust(TokenTrust.ANY);
    }

    private void start(NetherNetHTTPServerSignaling.Builder builder) throws Exception {
        this.signaling = builder.build();
        try (ServerSocket probe = new ServerSocket(0)) {
            this.port = probe.getLocalPort();
        }
        this.signaling.bind(new InetSocketAddress("127.0.0.1", this.port), null, this.group.next());
    }

    private HttpResponse<byte[]> send(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + this.port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) {
            request.headers(headers);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private Path file(int size) throws IOException {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return Files.write(this.dir.resolve("pack-" + size + ".zip"), bytes);
    }

    private static HttpRoute serving(Path file) {
        return exchange -> exchange.respondFile(file, "application/zip");
    }

    @Test
    void servesWhatTheRouteAnswers() throws Exception {
        this.start(this.builder().addRoute("/hello", HELLO));

        HttpResponse<byte[]> response = this.send("GET", "/hello");

        assertEquals(200, response.statusCode());
        assertEquals("text/plain", response.headers().firstValue("content-type").orElse(""));
        assertEquals("hello", new String(response.body(), StandardCharsets.UTF_8));
    }

    @Test
    void leavesSignalingItsOwnPaths() throws Exception {
        this.start(this.builder().addRoute("/", HELLO));

        assertEquals("application/json",
                this.send("GET", "/v1/join").headers().firstValue("content-type").orElse(""));
        assertEquals(405, this.send("GET", "/v1/join/someone").statusCode());
        assertEquals(200, this.send("GET", "/anything").statusCode());
    }

    @Test
    void refusesPathsNoRouteCovers() throws Exception {
        this.start(this.builder().addRoute("/packs", HELLO));

        assertEquals(200, this.send("GET", "/packs").statusCode());
        assertEquals(200, this.send("GET", "/packs/a.zip").statusCode());
        assertEquals(404, this.send("GET", "/packsx").statusCode());
        assertEquals(404, this.send("GET", "/other").statusCode());
    }

    @Test
    void picksTheLongestPrefix() throws Exception {
        HttpRoute other = exchange ->
                exchange.respond(HttpResponseStatus.OK, "text/plain", Unpooled.copiedBuffer("other", StandardCharsets.UTF_8));
        this.start(this.builder().addRoute("/packs/", HELLO).addRoute("/packs/special/", other));

        assertEquals("hello", new String(this.send("GET", "/packs/a").body(), StandardCharsets.UTF_8));
        assertEquals("other", new String(this.send("GET", "/packs/special/a").body(), StandardCharsets.UTF_8));
    }

    @Test
    void givesTheRouteTheRequest() throws Exception {
        CompletableFuture<HttpExchange> seen = new CompletableFuture<>();
        this.start(this.builder().addRoute("/echo", exchange -> {
            seen.complete(exchange);
            exchange.respond(HttpResponseStatus.NO_CONTENT);
        }));

        this.send("GET", "/echo/x?a=1&a=2", "X-Test", "yes");
        HttpExchange exchange = seen.get();

        assertEquals("GET", exchange.method().name());
        assertEquals("/echo/x", exchange.path());
        assertEquals(java.util.List.of("1", "2"), exchange.parameters().get("a"));
        assertEquals("yes", exchange.headers().get("X-Test"));
        assertEquals("127.0.0.1", exchange.clientAddress().getAddress().getHostAddress());
        assertThrows(IllegalStateException.class, () -> exchange.respond(HttpResponseStatus.OK));
    }

    @Test
    void answersLaterFromAnotherThread() throws Exception {
        this.start(this.builder().addRoute("/later", exchange ->
                CompletableFuture.runAsync(() -> exchange.respond(HttpResponseStatus.ACCEPTED))));

        assertEquals(202, this.send("GET", "/later").statusCode());
    }

    @Test
    void answersARouteThatThrowsWith500() throws Exception {
        this.start(this.builder().addRoute("/broken", exchange -> {
            throw new IllegalStateException("broken");
        }));

        assertEquals(500, this.send("GET", "/broken").statusCode());
    }

    @Test
    void streamsAFile() throws Exception {
        Path file = this.file(3 * 1024 * 1024 + 17);
        this.start(this.builder().addRoute("/packs/", serving(file)));

        HttpResponse<byte[]> response = this.send("GET", "/packs/a.zip");

        assertEquals(200, response.statusCode());
        assertEquals("application/zip", response.headers().firstValue("content-type").orElse(""));
        assertEquals(Files.size(file), response.headers().firstValueAsLong("content-length").orElse(-1));
        assertArrayEquals(Files.readAllBytes(file), response.body());
    }

    @Test
    void answersHeadWithTheHeadersAlone() throws Exception {
        Path file = this.file(4096);
        this.start(this.builder().addRoute("/packs/", serving(file)));

        HttpResponse<byte[]> response = this.send("HEAD", "/packs/a.zip");

        assertEquals(200, response.statusCode());
        assertEquals(4096, response.headers().firstValueAsLong("content-length").orElse(-1));
        assertEquals(0, response.body().length);
    }

    @Test
    void ignoresRangeHeaders() throws Exception {
        Path file = this.file(1000);
        this.start(this.builder().addRoute("/packs/", serving(file)));

        HttpResponse<byte[]> response = this.send("GET", "/packs/a.zip", "Range", "bytes=100-199");

        assertEquals(200, response.statusCode());
        assertEquals(1000, response.body().length);
    }

    @Test
    void answersAMissingFileWith404() throws Exception {
        this.start(this.builder().addRoute("/packs/", serving(this.dir.resolve("missing.zip"))));

        assertEquals(404, this.send("GET", "/packs/missing.zip").statusCode());
    }

    @Test
    void keepsTheConnectionForTheNextRequest() throws Exception {
        Path file = this.file(512 * 1024);
        this.start(this.builder().addRoute("/packs/", serving(file)).addRoute("/hello", HELLO));

        try (Socket socket = new Socket("127.0.0.1", this.port)) {
            socket.setSoTimeout(10_000);
            Raw first = Raw.exchange(socket, "GET /packs/a.zip HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            assertEquals(200, first.status);
            assertArrayEquals(Files.readAllBytes(file), first.body);

            Raw second = Raw.exchange(socket, "GET /hello HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
            assertEquals(200, second.status);
            assertEquals("hello", new String(second.body, StandardCharsets.UTF_8));
        }
    }

    @Test
    void streamsAFileOverTls() throws Exception {
        Path file = this.file(2 * 1024 * 1024 + 3);
        SelfSignedCertificate certificate = new SelfSignedCertificate("example.test");
        this.start(this.builder()
                .setSslContext(SslContextBuilder.forServer(certificate.certificate(), certificate.privateKey()).build())
                .addRoute("/packs/", serving(file)));

        SSLContext trusting = SSLContext.getInstance("TLS");
        trusting.init(null, new TrustManager[]{new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String type) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String type) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);

        try (SSLSocket socket = (SSLSocket) trusting.getSocketFactory().createSocket("127.0.0.1", this.port)) {
            socket.setSoTimeout(10_000);
            socket.startHandshake();
            Raw response = Raw.exchange(socket, "GET /packs/a.zip HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
            assertEquals(200, response.status);
            assertArrayEquals(Files.readAllBytes(file), response.body);
        }
    }

    @Test
    void refusesBadPrefixes() throws Exception {
        NetherNetHTTPServerSignaling.Builder builder = this.builder();

        assertThrows(IllegalArgumentException.class, () -> builder.addRoute("packs", HELLO));
        assertThrows(IllegalArgumentException.class, () -> builder.addRoute("/v1/join", HELLO));
        assertThrows(IllegalArgumentException.class, () -> builder.addRoute("/v1/join/x", HELLO));
        builder.addRoute("/packs/", HELLO);
        assertThrows(IllegalArgumentException.class, () -> builder.addRoute("/packs/", HELLO));
    }

    /** A response read from a raw socket. */
    private record Raw(int status, byte[] body) {
        static Raw exchange(Socket socket, String request) throws IOException {
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();

            String statusLine = line(in);
            Map<String, String> headers = new LinkedHashMap<>();
            for (String header = line(in); !header.isEmpty(); header = line(in)) {
                int colon = header.indexOf(':');
                headers.put(header.substring(0, colon).trim().toLowerCase(Locale.ROOT), header.substring(colon + 1).trim());
            }
            byte[] body = in.readNBytes(Integer.parseInt(headers.getOrDefault("content-length", "0")));
            return new Raw(Integer.parseInt(statusLine.split(" ")[1]), body);
        }

        private static String line(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int b = in.read(); b != '\n'; b = in.read()) {
                if (b < 0) {
                    throw new IOException("Connection closed mid-response");
                }
                if (b != '\r') {
                    out.write(b);
                }
            }
            return out.toString(StandardCharsets.US_ASCII);
        }
    }
}
