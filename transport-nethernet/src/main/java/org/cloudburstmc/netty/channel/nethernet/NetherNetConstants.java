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

package org.cloudburstmc.netty.channel.nethernet;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;

/**
 * The wire constants and helpers the transport and its signalings share. Nothing here is meant
 * for a host, which never builds or reads a signal itself.
 */
public class NetherNetConstants {
    private static final InternalLogger log = InternalLoggerFactory.getInstance(NetherNetConstants.class);

    public static final int DISCOVERY_PORT = 7551;
    public static final long APPLICATION_ID = 0xDEADBEEFL;

    // Packet IDs
    public static final int ID_DISCOVERY_REQUEST = 0x00;
    public static final int ID_DISCOVERY_RESPONSE = 0x01;
    public static final int ID_DISCOVERY_MESSAGE = 0x02;
    public static final int ID_DISCOVERY_RELIABLE = 0x03;
    public static final int ID_DISCOVERY_ACKNOWLEDGEMENT = 0x04;

    // WebRTC Negotiation Message Types
    public static final String RTC_NEGOTIATION_CONNECT_REQUEST = "CONNECTREQUEST";
    public static final String RTC_NEGOTIATION_CONNECT_RESPONSE = "CONNECTRESPONSE";
    public static final String RTC_NEGOTIATION_CANDIDATE_ADD = "CANDIDATEADD";
    public static final String RTC_NEGOTIATION_CONNECT_ERROR = "CONNECTERROR";

    /**
     * Stands in for a target this side has not learned yet, so LAN discovery picks one.
     * It is the unset value of the discovery packet's own 64-bit id field, not a NetworkID,
     * which is an opaque string that must never be read as a number.
     */
    public static final String DISCOVER_TARGET = "0";

    // Signaling User Agent String
    public static final String SIGNALING_USER_AGENT = "libHttpClient/1.0.0.0";

    // Xbox Signaling Message Types
    public static final int XBOX_SIGNAL_NOT_FOUND = 0;
    public static final int XBOX_SIGNAL_SIGNAL = 1;
    public static final int XBOX_SIGNAL_CREDENTIALS = 2;
    public static final int XBOX_SIGNAL_ACCEPTED = 3;
    public static final int XBOX_SIGNAL_ACK = 4;

    // Xbox JSON-RPC Signaling Method Names
    public static final String XBOX_RPC_METHOD_TURN_AUTH = "Signaling_TurnAuth_v1_0";
    public static final String XBOX_RPC_METHOD_SEND_MESSAGE = "Signaling_SendClientMessage_v1_0";
    public static final String XBOX_RPC_METHOD_RECEIVE_MESSAGE = "Signaling_ReceiveMessage_v1_0";
    public static final String XBOX_RPC_METHOD_PING = "System_Ping_v1_0";
    public static final String XBOX_RPC_METHOD_PONG = "System_Pong_v1_0";
    public static final String XBOX_RPC_INNER_METHOD_WEBRTC = "Signaling_WebRtc_v1_0";
    public static final String XBOX_RPC_INNER_METHOD_DELIVERY = "Signaling_DeliveryNotification_V1_0";

    // SCTP Constants
    public static final int MAX_SCTP_MESSAGE_SIZE = 10000;
    public static final int MAX_ADVERTISED_MESSAGE_SIZE = 256 * 1024; // 256 KB
    /**
     * DSCP for data channel packets: best effort. libdatachannel's default, AF11, lands in the 802.11 background
     * queue on access points that map DSCP by its top three bits (RFC 8325 sections 2.3 and 4.2.8), which starve it
     * whenever other traffic shares the link.
     */
    public static final int DATA_CHANNEL_DSCP = 0;
    /** A segment's countdown header is one byte, so one message spans at most this many segments. */
    public static final int MAX_SEGMENTS = 256;

    public static final String RELIABLE_CHANNEL_LABEL = "ReliableDataChannel";
    public static final String UNRELIABLE_CHANNEL_LABEL = "UnreliableDataChannel";

    private static final byte[] KEY_BYTES;
    /** The longest a discovery packet is declared, by clients and BDS alike: a signal's longest, behind its header. */
    private static final int MAX_DECLARED_DISCOVERY_LENGTH = 1172;

    static {
        try {
            ByteBuf buf = Unpooled.buffer(8);
            buf.writeLongLE(APPLICATION_ID);
            byte[] input = new byte[8];
            buf.readBytes(input);
            buf.release();

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            KEY_BYTES = digest.digest(input);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Encrypts a discovery packet using AES encryption and HMAC-SHA256 for integrity.
     *
     * @param packet The ByteBuf containing the discovery packet to encrypt.
     * @return The encrypted byte array ready for transmission.
     * @throws Exception if encryption fails.
     */
    public static byte[] encryptDiscoveryPacket(ByteBuf packet) throws Exception {
        int len = packet.readableBytes() + 2;
        ByteBuf payload = Unpooled.buffer(len);
        // Capped as clients and BDS declare it, with the whole packet following anyway
        payload.writeShortLE(declaredDiscoveryLength(len));
        payload.writeBytes(packet);

        byte[] payloadBytes = new byte[payload.readableBytes()];
        payload.readBytes(payloadBytes);
        payload.release();

        SecretKeySpec secretKey = new SecretKeySpec(KEY_BYTES, "AES");
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, secretKey);
        byte[] encrypted = cipher.doFinal(payloadBytes);

        Mac sha256_HMAC = Mac.getInstance("HmacSHA256");
        SecretKeySpec secret_key = new SecretKeySpec(KEY_BYTES, "HmacSHA256");
        sha256_HMAC.init(secret_key);
        byte[] signature = sha256_HMAC.doFinal(payloadBytes);

        ByteBuf result = Unpooled.buffer(signature.length + encrypted.length);
        result.writeBytes(signature);
        result.writeBytes(encrypted);

        byte[] out = new byte[result.readableBytes()];
        result.readBytes(out);
        result.release();
        return out;
    }

    /**
     * Gives the length a discovery packet should declare for {@code length} bytes.
     * It's capped, but that's fine since readers take the whole packet anyway.
     */
    public static int declaredDiscoveryLength(int length) {
        return Math.min(length, MAX_DECLARED_DISCOVERY_LENGTH);
    }

    /**
     * Decrypts a discovery packet and verifies its integrity.
     *
     * @param input The ByteBuf containing the received discovery packet.
     * @return A ByteBuf with the decrypted payload, or null if verification fails.
     * @throws Exception if decryption fails.
     */
    public static ByteBuf decryptDiscoveryPacket(ByteBuf input) throws Exception {
        if (input.readableBytes() < 32) {
            log.debug("Discovery packet too short to contain valid signature");
            return null;
        }
        ;

        byte[] signature = new byte[32];
        input.readBytes(signature);

        byte[] encrypted = new byte[input.readableBytes()];
        input.readBytes(encrypted);

        SecretKeySpec secretKey = new SecretKeySpec(KEY_BYTES, "AES");
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, secretKey);
        byte[] payloadBytes = cipher.doFinal(encrypted);

        Mac sha256_HMAC = Mac.getInstance("HmacSHA256");
        SecretKeySpec secret_key = new SecretKeySpec(KEY_BYTES, "HmacSHA256");
        sha256_HMAC.init(secret_key);
        byte[] calculatedSignature = sha256_HMAC.doFinal(payloadBytes);

        if (!MessageDigest.isEqual(signature, calculatedSignature)) {
            log.debug("Invalid discovery packet signature");
            return null;
        }

        ByteBuf payload = Unpooled.wrappedBuffer(payloadBytes);
        payload.readUnsignedShortLE(); // Length prefix

        return payload;
    }

    /**
     * Counts the segments a message is split into.
     *
     * @param length     The message length in bytes
     * @param maxPayload The most payload one segment carries, excluding the header byte
     * @return How many segments the message needs, {@code 0} for an empty one
     * @throws IllegalArgumentException if no payload fits a segment, or the message needs more
     *                                  segments than the countdown header can number
     */
    public static int segmentCount(int length, int maxPayload) {
        if (maxPayload < 1) {
            throw new IllegalArgumentException("A segment has no room for payload");
        }
        int segments = length == 0 ? 0 : (length - 1) / maxPayload + 1;
        if (segments > MAX_SEGMENTS) {
            throw new IllegalArgumentException("A message of " + length + " bytes needs " + segments
                    + " segments, more than the " + MAX_SEGMENTS + " its countdown can number");
        }
        return segments;
    }

    /**
     * Builds a signaling message for a CONNECTREQUEST.
     *
     * @param connectionId The connection id, the opaque token the initiator chose.
     * @param sdp          The SDP payload.
     * @return The formatted signaling message.
     */
    public static String buildSignalConnectRequest(String connectionId, String sdp) {
        return RTC_NEGOTIATION_CONNECT_REQUEST + " " + connectionId + " " + sdp;
    }

    /**
     * Builds a signaling message for a CONNECTRESPONSE.
     *
     * @param connectionId The connection id, the opaque token the initiator chose.
     * @param sdp          The SDP payload.
     * @return The formatted signaling message.
     */
    public static String buildSignalConnectResponse(String connectionId, String sdp) {
        return RTC_NEGOTIATION_CONNECT_RESPONSE + " " + connectionId + " " + sdp;
    }

    /**
     * Builds a signaling message for a CANDIDATEADD.
     *
     * @param connectionId The connection id, the opaque token the initiator chose.
     * @param candidateSdp The candidate SDP string.
     * @return The formatted signaling message.
     */
    public static String buildSignalCandidateAdd(String connectionId, String candidateSdp) {
        return RTC_NEGOTIATION_CANDIDATE_ADD + " " + connectionId + " " + candidateSdp;
    }

    /**
     * A signal as the bus carries it: {@code <type> <connection id> <payload>}.
     *
     * @param type         One of the {@code RTC_NEGOTIATION_*} types
     * @param connectionId The connection the signal belongs to, as the initiator wrote it. The
     *                     docs describe a uint64 encoded as text, but nothing here depends on
     *                     that: the id is compared and echoed, never interpreted
     * @param payload      The description or candidate, empty when the signal carries none
     */
    public record Signal(String type, String connectionId, String payload) {
    }

    /**
     * @param raw The signal as received
     * @return The parsed signal, or null when it has no type, no connection id, or a connection id
     * that is not printable ASCII
     */
    public static Signal parseSignal(String raw) {
        String[] parts = raw.split(" ", 3);
        if (parts.length < 2 || !isPrintableAscii(parts[1])) {
            return null;
        }
        return new Signal(parts[0], parts[1], parts.length > 2 ? parts[2] : "");
    }

    // The id is echoed into logs and back onto the bus, so a control character in it is refused
    // rather than passed along.
    private static boolean isPrintableAscii(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= ' ' || c > '~') {
                return false;
            }
        }
        return true;
    }
}
