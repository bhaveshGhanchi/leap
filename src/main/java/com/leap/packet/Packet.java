package com.leap.packet;

import java.nio.ByteBuffer;
import java.util.zip.CRC32;

import com.leap.utils.Config;

/**
 * Wire format (big-endian):
 * version(1) type(1) seq(4) payloadLen(4) timestamp(4) crc32(4) payload.
 * The CRC covers the first 14 header bytes and the payload.
 */
public class Packet {

    private static final int CRC_OFFSET = 14;

    private final byte version;
    private final byte type;
    private final int sequenceNumber;
    private final int timestamp;
    private final byte[] payload;

    public Packet(byte version, byte type, int sequenceNumber, byte[] payload) {
        this(version, type, sequenceNumber, 0, payload);
    }

    public Packet(byte version, byte type, int sequenceNumber, int timestamp, byte[] payload) {
        this.version = version;
        this.type = type;
        this.sequenceNumber = sequenceNumber;
        this.timestamp = timestamp;
        this.payload = payload;
    }

    /** Encodes into {@code dst} (cleared first) and flips it, ready to send. */
    public static void encode(ByteBuffer dst, byte version, byte type, int seq, int timestamp,
                              ByteBuffer payload) {
        int length = payload.remaining();
        dst.clear();
        dst.put(version).put(type).putInt(seq).putInt(length).putInt(timestamp).putInt(0);
        dst.put(payload);
        dst.flip();
        dst.putInt(CRC_OFFSET, checksum(dst, length));
    }

    private static int checksum(ByteBuffer packet, int payloadLength) {
        CRC32 crc = new CRC32();
        ByteBuffer view = packet.duplicate();
        view.limit(CRC_OFFSET).position(0);
        crc.update(view);
        view.limit(Config.HEADER_SIZE + payloadLength).position(Config.HEADER_SIZE);
        crc.update(view);
        return (int) crc.getValue();
    }

    /** Decodes a datagram occupying {@code [0, limit)}; null if malformed or corrupt. */
    public static Packet decode(ByteBuffer src) {
        int length = src.limit();
        if (length < Config.HEADER_SIZE) return null;
        byte version = src.get(0);
        if (version != Config.PROTOCOL_VERSION) return null;
        int payloadLength = src.getInt(6);
        if (payloadLength < 0 || payloadLength > length - Config.HEADER_SIZE) return null;
        if (checksum(src, payloadLength) != src.getInt(CRC_OFFSET)) return null;
        byte[] payload = new byte[payloadLength];
        ByteBuffer view = src.duplicate();
        view.position(Config.HEADER_SIZE);
        view.get(payload);
        return new Packet(version, src.get(1), src.getInt(2), src.getInt(10), payload);
    }

    public byte[] toBytes() {
        ByteBuffer buffer = ByteBuffer.allocate(Config.HEADER_SIZE + payload.length);
        encode(buffer, version, type, sequenceNumber, timestamp, ByteBuffer.wrap(payload));
        return buffer.array();
    }

    public static Packet fromBytes(byte[] data, int length) {
        return decode(ByteBuffer.wrap(data, 0, length).slice());
    }

    public int getPayloadlength() {
        return payload.length;
    }

    public byte getVersion() {
        return version;
    }

    public byte getType() {
        return type;
    }

    public int getSequenceNumber() {
        return sequenceNumber;
    }

    public int getTimestamp() {
        return timestamp;
    }

    public byte[] getPayload() {
        return payload;
    }
}
