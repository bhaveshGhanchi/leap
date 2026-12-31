package com.leap.utils;

public class Config {

    /* ================= NETWORK SETTINGS ================= */

    public static final int PORT = 4040;

    // Default simulated drop probability on the receiver. Must stay 0: a non-zero
    // value makes a plain `leap receive` throw away real traffic.
    public static final double LOSS_PROBABILITY = 0.0;

    // Retransmission timer
    public static final int INITIAL_RTO_MS = 200;
    public static final int MIN_RTO_MS = 20;
    public static final int MAX_RTO_MS = 1000;

    // Sliding window size (packets)
    public static final int WINDOW_SIZE = 1024;

    // Congestion control: reno, cubic or bbr
    public static final String CONGESTION_CONTROL = "reno";
    public static final int INITIAL_CWND = 10; // RFC 6928
    public static final int MIN_CWND = 4;      // floor after loss or timeout

    /* ================= PACKET TYPES ================= */

    public static final byte TYPE_DATA = 1;
    public static final byte TYPE_ACK = 2;
    public static final byte TYPE_FIN = 3;
    public static final byte TYPE_SYN = 4;
    public static final byte TYPE_SYNACK = 5;
    public static final byte TYPE_FINACK = 6;

    public static final byte STATUS_OK = 0;
    public static final byte STATUS_MISMATCH = 1;
    public static final byte STATUS_PENDING = 2;

    /* ================= PROTOCOL STRUCTURE ================= */

    // version(1) + type(1) + seqNum(4) + payloadLen(4) + timestamp(4) + crc32(4)
    public static final int HEADER_SIZE = 18;

    // transferId(8) fileSize(8) offset(8) length(8) chunk(4) streams(2) index(2)
    public static final int SYN_LENGTH = 40;

    // Largest in-flight window either side will track, in packets.
    public static final int MAX_WINDOW = 4096;
    public static final int MAX_CHUNK = 65000;

    /* ================= PACKET SETTINGS ================= */

    // Maximum size of payload in each packet
    public static final int CHUNK_SIZE = 1400; // fits a 1500-byte MTU with IP/UDP/LEAP headers

    // Requested kernel socket buffers; the OS may grant less
    public static final int SOCKET_BUFFER = 4 * 1024 * 1024;

    // Max UDP packet buffer size
    public static final int BUFFER_SIZE = 65535;

    // Protocol version
    public static final byte PROTOCOL_VERSION = 2;

    // SHA-256 digest size in bytes (end-to-end file integrity hash in FIN payload)
    public static final int HASH_LENGTH = 32;

    /* ================= RETRANSMISSION SETTINGS ================= */

    // Give up after this long with no newly delivered data. Time-based so that
    // a short RTO cannot exhaust a retry count in a fraction of a second.
    public static final int IDLE_TIMEOUT_MS = 30_000;

    // Tail loss probe fires after max(MIN_PTO_MS, 2 * SRTT + ACK delay) of silence
    public static final int MIN_PTO_MS = 10;

    // Delayed ACKs: acknowledge every Nth in-order packet, or after the delay.
    // Out-of-order, duplicate and gap-filling packets are acknowledged at once.
    public static final int ACK_EVERY = 2;
    public static final int ACK_DELAY_MS = 2;

    public static final int MAX_STREAMS = 64;
    public static final int MAX_SESSIONS = 256; // concurrent streams a receiver accepts

    /* ================= FILE TRANSFER SETTINGS ================= */

    // File path for sending
    public static final String INPUT_FILE = "input.txt";

    // File path where server writes received data
    public static final String OUTPUT_FILE = "output.txt";

    /* ================= LOGGING ================= */

    // Enable / disable debug logs
    public static final boolean DEBUG = false;

}
