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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpChunkedInput;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.stream.ChunkedFile;
import io.netty.util.ReferenceCountUtil;
import org.jspecify.annotations.Nullable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A request to an {@link HttpRoute} and its response. Answer exactly once.
 */
public final class HttpExchange {
    /** Bytes read from a file per write. */
    private static final int CHUNK_SIZE = 64 * 1024;

    private final ChannelHandlerContext ctx;
    private final FullHttpRequest request;
    private final String path;
    private final Map<String, List<String>> parameters;
    private final InetSocketAddress clientAddress;
    private final boolean keepAlive;
    private final AtomicBoolean answered = new AtomicBoolean();

    HttpExchange(ChannelHandlerContext ctx, FullHttpRequest request, String path, Map<String, List<String>> parameters,
                 InetSocketAddress clientAddress, boolean keepAlive) {
        this.ctx = ctx;
        this.request = request;
        this.path = path;
        this.parameters = parameters;
        this.clientAddress = clientAddress;
        this.keepAlive = keepAlive;
    }

    /** @return The request method */
    public HttpMethod method() {
        return this.request.method();
    }

    /** @return The decoded path, without the query */
    public String path() {
        return this.path;
    }

    /** @return The decoded query parameters */
    public Map<String, List<String>> parameters() {
        return this.parameters;
    }

    /** @return The request headers */
    public HttpHeaders headers() {
        return this.request.headers();
    }

    /** @return The client's address, as given by a trusted proxy if there is one */
    public InetSocketAddress clientAddress() {
        return this.clientAddress;
    }

    /** @return The request body, released when {@link HttpRoute#handle} returns */
    public ByteBuf content() {
        return this.request.content();
    }

    /**
     * Answers with a status and no body.
     *
     * @param status The status to answer with
     * @throws IllegalStateException If already answered
     */
    public void respond(HttpResponseStatus status) {
        this.respond(status, null, Unpooled.EMPTY_BUFFER);
    }

    /**
     * Answers with a status and a body, which this takes ownership of.
     *
     * @param status      The status to answer with
     * @param contentType The body's content type, or null to send none
     * @param body        The body
     * @throws IllegalStateException If already answered, in which case the body is released
     */
    public void respond(HttpResponseStatus status, @Nullable String contentType, ByteBuf body) {
        if (!this.answered.compareAndSet(false, true)) {
            ReferenceCountUtil.release(body);
            throw new IllegalStateException("This exchange has already been answered");
        }
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, body);
        if (contentType != null) {
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        }
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.readableBytes());
        this.onLoop(() -> this.write(response));
    }

    /**
     * Streams a file. HEAD gets the headers only, Range is ignored and a missing file gets a 404.
     * The path is not checked against any directory.
     *
     * @param file        The file to send
     * @param contentType Its content type
     * @throws IllegalStateException If already answered
     */
    public void respondFile(Path file, String contentType) {
        if (!this.answered.compareAndSet(false, true)) {
            throw new IllegalStateException("This exchange has already been answered");
        }
        this.onLoop(() -> this.sendFile(file, contentType));
    }

    /** Answers with the status unless already answered. */
    void respondIfUnanswered(HttpResponseStatus status) {
        if (!this.answered.get()) {
            try {
                this.respond(status);
            } catch (IllegalStateException raced) {
                // Answered concurrently
            }
        }
    }

    private void onLoop(Runnable task) {
        if (this.ctx.executor().inEventLoop()) {
            task.run();
        } else {
            this.ctx.executor().execute(task);
        }
    }

    private void write(FullHttpResponse response) {
        if (!this.ctx.channel().isActive()) {
            response.release();
            return;
        }
        HttpUtil.setKeepAlive(response, this.keepAlive);
        ChannelFuture written = this.ctx.writeAndFlush(response);
        if (!this.keepAlive) {
            written.addListener(ChannelFutureListener.CLOSE);
        }
    }

    private void sendFile(Path file, String contentType) {
        if (!this.ctx.channel().isActive()) {
            return;
        }
        RandomAccessFile raf;
        long length;
        try {
            raf = new RandomAccessFile(file.toFile(), "r");
            length = raf.length();
        } catch (FileNotFoundException e) {
            this.write(empty(HttpResponseStatus.NOT_FOUND));
            return;
        } catch (IOException e) {
            this.write(empty(HttpResponseStatus.INTERNAL_SERVER_ERROR));
            return;
        }

        if (HttpMethod.HEAD.equals(this.request.method())) {
            closeQuietly(raf);
            FullHttpResponse response = empty(HttpResponseStatus.OK);
            fileHeaders(response, contentType, length);
            this.write(response);
            return;
        }

        HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        fileHeaders(response, contentType, length);
        HttpUtil.setKeepAlive(response, this.keepAlive);

        this.ctx.write(response);
        ChannelFuture last;
        try {
            last = this.ctx.writeAndFlush(new HttpChunkedInput(new ChunkedFile(raf, 0, length, CHUNK_SIZE)));
        } catch (IOException e) {
            closeQuietly(raf);
            this.ctx.close();
            return;
        }
        last.addListener(this.keepAlive ? ChannelFutureListener.CLOSE_ON_FAILURE : ChannelFutureListener.CLOSE);
    }

    private static void fileHeaders(HttpResponse response, String contentType, long length) {
        HttpHeaders headers = response.headers();
        headers.set(HttpHeaderNames.CONTENT_TYPE, contentType);
        headers.set(HttpHeaderNames.CONTENT_LENGTH, length);
    }

    private static FullHttpResponse empty(HttpResponseStatus status) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.EMPTY_BUFFER);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
        return response;
    }

    private static void closeQuietly(RandomAccessFile raf) {
        try {
            raf.close();
        } catch (IOException ignored) {
        }
    }
}
