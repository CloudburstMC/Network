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

import org.cloudburstmc.netty.channel.nethernet.AddressSource;
import org.cloudburstmc.netty.channel.nethernet.NetherNetConstants;
import org.cloudburstmc.netty.channel.nethernet.SourcedAddress;
import org.cloudburstmc.netty.channel.nethernet.signaling.PongData;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetSignaling.SignalHandler;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.util.concurrent.ScheduledFuture;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import net.jodah.expiringmap.ExpirationPolicy;
import net.jodah.expiringmap.ExpiringMap;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

public class NetherNetDiscovery extends SimpleChannelInboundHandler<DatagramPacket> {
    private static final InternalLogger log = InternalLoggerFactory.getInstance(NetherNetDiscovery.class);
    /**
     * The longest a signal is declared, by clients and BDS alike. A longer one, such as an offer listing many
     * candidates, runs on to the end of the packet.
     */
    static final int MAX_DECLARED_SIGNAL_LENGTH = 1140;
    /** How long a peer's address is kept after its last packet. Clients ask every 2 seconds. */
    private static final long PEER_TTL_SECONDS = 30;
    /** Far more peers than a network holds, so packets anyone can craft cannot grow the table without end. */
    private static final int MAX_PEERS = 1024;
    /** Unused header bytes after the reliable flag. */
    private static final int HEADER_PADDING = 7;
    /** How long we remember a reliable packet, so a repeat isn't handled twice. */
    private static final long RECEIVED_TTL_SECONDS = 15;
    /** Anyone can claim any sender ID, so this stays bounded. */
    private static final int MAX_RECEIVED = 1024;
    /** How long a peer gets reliable signals after its last reliable packet. */
    private static final long RELIABLE_PEER_TTL_SECONDS = 300;
    private static final int MAX_RELIABLE_PEERS = 256;
    /** The first resend waits this long, then the wait doubles up to the cap. */
    private static final long FIRST_RETRANSMIT_MS = 100;
    private static final long MAX_RETRANSMIT_MS = 500;
    /** Copies sent before giving up, the first one included. */
    private static final int MAX_ATTEMPTS = 8;
    private static final int MAX_OUTGOING = 256;

    private final long networkId;
    private final Map<String, SignalHandler> signalHandlers = new ConcurrentHashMap<>();
    private final Map<Long, InetSocketAddress> peerAddresses = ExpiringMap.builder()
            .maxSize(MAX_PEERS)
            .expiration(PEER_TTL_SECONDS, TimeUnit.SECONDS)
            .expirationPolicy(ExpirationPolicy.ACCESSED)
            .build();
    private final Map<ReliableKey, Boolean> received = ExpiringMap.builder()
            .maxSize(MAX_RECEIVED)
            .expiration(RECEIVED_TTL_SECONDS, TimeUnit.SECONDS)
            .build();
    private final Map<Long, Long> reliablePeers = ExpiringMap.builder()
            .maxSize(MAX_RELIABLE_PEERS)
            .expiration(RELIABLE_PEER_TTL_SECONDS, TimeUnit.SECONDS)
            .build();
    private final Map<ReliableKey, Outgoing> outgoing = new HashMap<>();
    private final long nonce = ThreadLocalRandom.current().nextLong();
    private long sequence;
    private Channel channel;
    private EventLoopGroup group;
    private volatile MotdProvider motdProvider = (host, remoteAddress, client) -> null;
    private NetherNetServerSignaling.NewConnectionHandler newConnectionHandler;
    private BiConsumer<Long, ByteBuf> discoveryCallback;

    /**
     * Creates a NetherNetDiscovery instance with the specified Network ID.
     *
     * @param networkId The Network ID to use for discovery.
     */
    public NetherNetDiscovery(long networkId) {
        this.networkId = networkId;
    }

    public void bind() {
        bind(NetherNetConstants.DISCOVERY_PORT);
    }

    public void bind(int port) {
        bind(new InetSocketAddress(port));
    }

    /**
     * Opens the discovery socket on a loop of its own, which {@link #close} shuts down.
     */
    public void bind(InetSocketAddress address) {
        EventLoopGroup group = this.group = new NioEventLoopGroup(1);
        try {
            this.channel = new Bootstrap().group(group)
                    .channel(NioDatagramChannel.class)
                    .option(ChannelOption.SO_BROADCAST, true)
                    .handler(this)
                    .bind(address).sync().channel();
        } catch (InterruptedException e) {
            group.shutdownGracefully();
            Thread.currentThread().interrupt();
            return;
        } catch (Throwable t) {
            // sync() rethrows a failed bind, such as a port in use
            group.shutdownGracefully();
            throw t;
        }
        log.info("NetherNet Discovery listening on {}", address);
    }

    public void sendDiscoveryRequest(InetSocketAddress target, BiConsumer<Long, ByteBuf> onServerFound) {
        this.discoveryCallback = onServerFound;

        ByteBuf buf = Unpooled.buffer();
        writeHeader(buf, NetherNetConstants.ID_DISCOVERY_REQUEST, this.networkId);

        sendPacket(buf, target);
    }

    /** Answers every discovery request with {@code data}. */
    public void setPongData(PongData data) {
        setMotdProvider((host, remoteAddress, client) -> data);
    }

    /**
     * Asks {@code provider} for the pong on every discovery request, so it follows the player count.
     * It runs on the discovery loop with no host or client info, and a null answer leaves the request
     * unanswered.
     */
    public void setMotdProvider(MotdProvider provider) {
        this.motdProvider = Objects.requireNonNull(provider);
    }

    public void registerSignalHandler(String connectionId, SignalHandler handler) {
        this.signalHandlers.put(connectionId, handler);
    }

    public void unregisterSignalHandler(String connectionId) {
        this.signalHandlers.remove(connectionId);
    }

    public void setNewConnectionHandler(NetherNetServerSignaling.NewConnectionHandler handler) {
        this.newConnectionHandler = handler;
    }

    /**
     * Sends a signal immediately and schedules it to be resent periodically
     * until the returned ScheduledFuture is cancelled.
     */
    public ScheduledFuture<?> sendSignalRetrying(InetSocketAddress recipient, long targetNetworkId, String data,
                                                 long delayMs) {
        return channel.eventLoop().scheduleAtFixedRate(() -> {
            log.debug("Resending signal to {}: {}", recipient, data);
            sendSignal(recipient, targetNetworkId, data);
        }, 0, delayMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Sends a signal to {@code recipient}. Reliable peers get signals within the declared
     * length limit reliably. Legacy peers and oversized signals use a plain message.
     */
    public void sendSignal(InetSocketAddress recipient, long targetNetworkId, String data) {
        ByteBuf buf = Unpooled.buffer();
        writeHeader(buf, NetherNetConstants.ID_DISCOVERY_MESSAGE, this.networkId);

        buf.writeLongLE(targetNetworkId); // Recipient ID
        byte[] dataBytes = data.getBytes(StandardCharsets.UTF_8);
        // Capped as clients and BDS declare it, with the whole signal following anyway
        buf.writeIntLE(Math.min(dataBytes.length, MAX_DECLARED_SIGNAL_LENGTH));
        buf.writeBytes(dataBytes);

        // A physical Switch did not acknowledge an oversized wrapped CONNECTRESPONSE.
        if (dataBytes.length > MAX_DECLARED_SIGNAL_LENGTH || !reliablePeers.containsKey(targetNetworkId)) {
            sendPacket(buf, recipient);
            return;
        }
        EventLoop loop = channel.eventLoop();
        if (loop.inEventLoop()) {
            sendReliable(recipient, targetNetworkId, buf);
            return;
        }
        try {
            loop.execute(() -> sendReliable(recipient, targetNetworkId, buf));
        } catch (RejectedExecutionException closed) {
            buf.release();
        }
    }

    /**
     * Wraps the message in a reliable packet and resends it until the peer acks it, backing off
     * from 100ms up to 500ms between copies. Gives up after 8 copies, the negotiation repeats its
     * own signals anyway.
     */
    private void sendReliable(InetSocketAddress recipient, long targetNetworkId, ByteBuf message) {
        long sequence = ++this.sequence;
        ByteBuf buf = Unpooled.buffer();
        writeHeader(buf, NetherNetConstants.ID_DISCOVERY_RELIABLE, this.networkId);
        buf.writeLongLE(targetNetworkId);
        buf.writeLongLE(this.nonce);
        buf.writeLongLE(sequence);
        buf.writeShortLE(NetherNetConstants.declaredDiscoveryLength(message.readableBytes() + 2));
        buf.writeBytes(message);
        message.release();

        byte[] datagram = encrypt(buf);
        send(datagram, recipient);

        if (outgoing.size() >= MAX_OUTGOING) {
            return;
        }
        ReliableKey key = new ReliableKey(targetNetworkId, this.nonce, sequence);
        Outgoing out = new Outgoing(datagram, recipient);
        outgoing.put(key, out);
        scheduleRetransmit(key, out, FIRST_RETRANSMIT_MS);
    }

    /**
     * Schedules the next copy of a reliable packet. Each run sends one and schedules the one after,
     * so the wait can grow between copies.
     */
    private void scheduleRetransmit(ReliableKey key, Outgoing out, long delayMs) {
        out.retransmit = channel.eventLoop().schedule(() -> {
            if (outgoing.get(key) != out) {
                return;
            }
            send(out.datagram, out.recipient);
            if (++out.attempts >= MAX_ATTEMPTS) {
                outgoing.remove(key);
                return;
            }
            scheduleRetransmit(key, out, Math.min(delayMs * 2, MAX_RETRANSMIT_MS));
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    public void sendSignal(long targetNetworkId, String data) {
        InetSocketAddress recipient = peerAddresses.get(targetNetworkId);
        if (recipient != null) {
            sendSignal(recipient, targetNetworkId, data);
        } else {
            throw new IllegalArgumentException("Attempted to send signal to unknown peer: " + targetNetworkId);
        }
    }

    private void sendPacket(ByteBuf packetData, InetSocketAddress target) {
        send(encrypt(packetData), target);
    }

    /**
     * Encrypts the packet so it's ready to go out.
     * Releases {@code packetData}, so don't touch it afterwards.
     */
    private static byte[] encrypt(ByteBuf packetData) {
        try {
            return NetherNetConstants.encryptDiscoveryPacket(packetData);
        } catch (Exception e) {
            throw new RuntimeException("Failed to encrypt discovery packet", e);
        } finally {
            packetData.release();
        }
    }

    private void send(byte[] datagram, InetSocketAddress target) {
        channel.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(datagram), target));
    }

    /**
     * Writes the header every discovery packet starts with.
     * The reliable flag is always set, clients drop reliable packets without it.
     */
    private static void writeHeader(ByteBuf buf, int packetId, long senderId) {
        buf.writeShortLE(packetId);
        buf.writeLongLE(senderId);
        buf.writeBoolean(true);
        buf.writeZero(HEADER_PADDING);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) throws Exception {
        ByteBuf content = packet.content();
        ByteBuf decrypted = null;
        try {
            decrypted = NetherNetConstants.decryptDiscoveryPacket(content);
        } catch (Exception e) {
            log.debug("Failed to decrypt discovery packet from {}", packet.sender(), e);
            return;
        }

        if (decrypted == null) {
            log.debug("Received invalid discovery packet from {}", packet.sender());
            return;
        }

        try {
            int packetId = decrypted.readUnsignedShortLE();
            long senderId = decrypted.readLongLE();
            boolean reliable = decrypted.readBoolean();
            decrypted.skipBytes(HEADER_PADDING);

            if (senderId == this.networkId) {
                log.debug("Ignoring own discovery packet");
                return;
            }

            if (!reliable && (packetId == NetherNetConstants.ID_DISCOVERY_RELIABLE
                    || packetId == NetherNetConstants.ID_DISCOVERY_ACKNOWLEDGEMENT)) {
                log.debug("Ignoring discovery packet {} from {} without the reliable flag", packetId, packet.sender());
                return;
            }

            peerAddresses.put(senderId, packet.sender());

            switch (packetId) {
                case NetherNetConstants.ID_DISCOVERY_REQUEST -> {
                    log.trace("Handled discovery request from {}", packet.sender());
                    handleRequest(packet.sender());
                }
                case NetherNetConstants.ID_DISCOVERY_MESSAGE -> {
                    log.trace("Handled discovery message from {}", packet.sender());
                    log.trace("Message Data: {}", decrypted.toString(StandardCharsets.UTF_8));
                    handleMessage(decrypted, senderId, packet.sender());
                }
                case NetherNetConstants.ID_DISCOVERY_RESPONSE -> {
                    log.trace("Handled discovery response from {}", packet.sender());
                    if (discoveryCallback != null) {
                        log.trace("Response Data: {}", decrypted.toString(StandardCharsets.UTF_8));
                        // We retain it because we are passing it out of the pipeline handler
                        discoveryCallback.accept(senderId, decrypted.retain());
                    }
                }
                case NetherNetConstants.ID_DISCOVERY_RELIABLE -> {
                    log.trace("Handled reliable discovery message from {}", packet.sender());
                    handleReliable(decrypted, senderId, packet.sender());
                }
                case NetherNetConstants.ID_DISCOVERY_ACKNOWLEDGEMENT -> handleAcknowledgement(decrypted, senderId,
                        packet.sender());
                default -> {
                    log.debug("Received unknown discovery packet ID {} from {}", packetId, packet.sender());
                }
            }
        } catch (Exception e) {
            log.debug("Error processing discovery packet from {}", packet.sender(), e);
        } finally {
            decrypted.release();
        }
    }

    private void handleRequest(InetSocketAddress sender) {
        PongData pong = this.motdProvider.getMotd(null, sender, null);
        if (pong == null) {
            return;
        }

        for (int version : ServerData.VERSIONS) {
            ByteBuf buf = Unpooled.buffer();
            writeHeader(buf, NetherNetConstants.ID_DISCOVERY_RESPONSE, this.networkId);
            buf.writeBytes(ServerData.encode(pong, version));
            sendPacket(buf, sender);
        }
    }

    /**
     * Acks every copy of a reliable packet, since a repeat means our ack got lost.
     * The message inside is only handled the first time though.
     */
    private void handleReliable(ByteBuf data, long senderId, InetSocketAddress sender) {
        long recipientId = data.readLongLE();
        long nonce = data.readLongLE();
        long sequence = data.readLongLE();
        if (recipientId != this.networkId) {
            log.trace("Ignoring reliable message intended for {}, but I am {}", recipientId, this.networkId);
            return;
        }

        data.skipBytes(2);
        int messageId = data.readUnsignedShortLE();
        long messageSenderId = data.readLongLE();
        data.skipBytes(1 + HEADER_PADDING);
        if (messageId != NetherNetConstants.ID_DISCOVERY_MESSAGE || messageSenderId != senderId
                || data.readableBytes() < Long.BYTES || data.getLongLE(data.readerIndex()) != recipientId) {
            log.debug("Ignoring reliable message from {}, the packet inside is not a message addressed alike", sender);
            return;
        }

        reliablePeers.put(senderId, System.nanoTime());
        boolean first = received.putIfAbsent(new ReliableKey(senderId, nonce, sequence), Boolean.TRUE) == null;

        ByteBuf ack = Unpooled.buffer();
        writeHeader(ack, NetherNetConstants.ID_DISCOVERY_ACKNOWLEDGEMENT, this.networkId);
        ack.writeLongLE(senderId);
        ack.writeLongLE(nonce);
        ack.writeLongLE(sequence);
        sendPacket(ack, sender);

        if (first) {
            handleMessage(data, senderId, sender);
        }
    }

    private void handleAcknowledgement(ByteBuf data, long senderId, InetSocketAddress sender) {
        long recipientId = data.readLongLE();
        long nonce = data.readLongLE();
        long sequence = data.readLongLE();
        if (recipientId != this.networkId) {
            return;
        }
        Outgoing out = outgoing.remove(new ReliableKey(senderId, nonce, sequence));
        if (out == null) {
            log.debug("Unexpected acknowledgement from {} for {}/{}", sender, nonce, sequence);
            return;
        }
        out.retransmit.cancel(false);
    }

    private void handleMessage(ByteBuf data, long senderId, InetSocketAddress sender) {
        long recipientId = data.readLongLE();

        if (recipientId != this.networkId && recipientId != 0) {
            log.trace("Ignoring message intended for {}, but I am {}", recipientId, this.networkId);
            return;
        }

        int len = data.readIntLE();
        if (data.readableBytes() < len) {
            log.trace("Malformed message: claimed length {} but only has {}", len, data.readableBytes());
            return;
        }

        int length = len < MAX_DECLARED_SIGNAL_LENGTH ? len : data.readableBytes();
        String messageData = data.readCharSequence(length, StandardCharsets.UTF_8).toString();
        if ("Ping".equals(messageData)) {
            return;
        }

        NetherNetConstants.Signal signal = NetherNetConstants.parseSignal(messageData);
        if (signal == null) {
            log.debug("Malformed signal in message: {}", messageData);
            return;
        }
        String connectionId = signal.connectionId();

        SignalHandler handler = signalHandlers.get(connectionId);

        if (handler != null) {
            handler.onSignal(messageData);
        } else if (NetherNetConstants.RTC_NEGOTIATION_CONNECT_REQUEST.equals(signal.type())) {
            if (newConnectionHandler != null) {
                log.trace("Dispatching New Connection: ID={} Sender={}", connectionId,
                        Long.toUnsignedString(senderId));
                newConnectionHandler.onConnect(connectionId, Long.toUnsignedString(senderId), signal.payload(),
                        new SourcedAddress(sender, AddressSource.SIGNALING_LAN, null), null);
            } else {
                log.debug("Received CONNECT_REQUEST but no NewConnectionHandler is set!");
            }
        } else {
            log.debug("Unhandled signal type: {}", signal.type());
        }
    }

    public void close() {
        if (channel != null) {
            try {
                channel.eventLoop().execute(this::cancelRetransmits);
            } catch (RejectedExecutionException closed) {
            }
            channel.close();
        }
        if (group != null) {
            group.shutdownGracefully();
        }
    }

    /**
     * Drops every reliable packet still waiting for an ack. Runs on the discovery loop since that's
     * the only place the table is touched.
     */
    private void cancelRetransmits() {
        outgoing.values().forEach(out -> out.retransmit.cancel(false));
        outgoing.clear();
    }

    EventLoopGroup group() {
        return this.group;
    }

    /** The loop discovery reads on, or null before it is bound. */
    EventLoop eventLoop() {
        Channel channel = this.channel;
        return channel == null ? null : channel.eventLoop();
    }

    /** The handler a connection's signals go to, or null without one. */
    SignalHandler signalHandler(String connectionId) {
        return this.signalHandlers.get(connectionId);
    }

    public boolean isActive() {
        return channel != null && channel.isActive();
    }

    /** Where the socket is bound, or null before it is. */
    InetSocketAddress localAddress() {
        return channel == null ? null : (InetSocketAddress) channel.localAddress();
    }

    /**
     * Identifies a reliable packet. The nonce is random and stays the same while the sender runs,
     * the sequence counts up for each packet.
     */
    private record ReliableKey(long networkId, long nonce, long sequence) {
    }

    private static final class Outgoing {
        final byte[] datagram;
        final InetSocketAddress recipient;
        int attempts = 1;
        ScheduledFuture<?> retransmit;

        Outgoing(byte[] datagram, InetSocketAddress recipient) {
            this.datagram = datagram;
            this.recipient = recipient;
        }
    }
}
