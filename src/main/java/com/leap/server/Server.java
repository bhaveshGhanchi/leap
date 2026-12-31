package com.leap.server;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import com.leap.file.FileAssembler;
import com.leap.file.InOrderAssembler;
import com.leap.packet.Packet;
import com.leap.utils.ChecksumUtils;
import com.leap.utils.Config;

/**
 * Single-threaded receiver. All ACKs leave from the bound listening port, which
 * endpoint-dependent NATs and firewalls require.
 */
public class Server implements AutoCloseable {

    private static final long SESSION_EXPIRY_NANOS = 60_000_000_000L;

    /** One file being received, possibly over several parallel streams. */
    private static final class Transfer {
        File file;
        FileChannel channel;
        long fileSize;
        int streams;
        final Set<Integer> finished = new HashSet<>();
        Byte status;
        int packets;
        int dropped;
        int sessions;
        long started = System.nanoTime();
    }

    /** One stream of a transfer, identified by the sender's address and port. */
    private static final class Session {
        SocketAddress peer;
        String transferKey;
        Transfer transfer;
        int index;
        int chunk;
        int totalChunks;
        InOrderAssembler assembler;
        int echo;
        long lastSeen;
        int unacked;
        long ackDue;
    }

    private final DatagramChannel channel;
    private final Selector selector;
    private final String outputDir;
    private final double lossProbability;
    private final int ackEvery;
    private final Set<Session> delayed = new HashSet<>();
    private final Map<SocketAddress, Session> sessions = new HashMap<>();
    private final Map<String, Transfer> transfers = new HashMap<>();
    private final ByteBuffer in = ByteBuffer.allocateDirect(Config.BUFFER_SIZE);
    private final ByteBuffer out = ByteBuffer.allocateDirect(Config.BUFFER_SIZE);
    private int fileCounter;
    private final int receiveBuffer; // bytes the OS actually granted
    private volatile boolean running = true;

    Server(int port, String outputDir, double lossProbability, int ackEvery) throws IOException {
        this.ackEvery = Math.max(1, ackEvery);
        this.outputDir = outputDir;
        this.lossProbability = lossProbability;
        File dir = new File(outputDir);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        channel = DatagramChannel.open();
        channel.setOption(StandardSocketOptions.SO_RCVBUF, Config.SOCKET_BUFFER);
        channel.setOption(StandardSocketOptions.SO_SNDBUF, Config.SOCKET_BUFFER);
        channel.bind(new InetSocketAddress(port));
        receiveBuffer = channel.getOption(StandardSocketOptions.SO_RCVBUF);
        channel.configureBlocking(false);
        selector = Selector.open();
        channel.register(selector, SelectionKey.OP_READ);
    }

    int port() throws IOException {
        return ((InetSocketAddress) channel.getLocalAddress()).getPort();
    }

    void run() throws Exception {
        long lastSweep = System.nanoTime();
        while (running) {
            selector.select(delayed.isEmpty() ? 500 : 1);
            selector.selectedKeys().clear();
            if (!running) break;
            SocketAddress peer;
            in.clear();
            while ((peer = channel.receive(in)) != null) {
                in.flip();
                Packet packet = Packet.decode(in);
                if (packet != null) {
                    try {
                        handle(peer, packet);
                    } catch (Exception e) { // one bad session must not stop the receiver
                        System.err.println("[ERROR] " + peer + ": " + e);
                        Session broken = sessions.remove(peer);
                        if (broken != null) release(broken);
                    }
                }
                in.clear();
                if (!delayed.isEmpty()) flushDelayed();
            }
            flushDelayed();
            long now = System.nanoTime();
            if (now - lastSweep > 1_000_000_000L) {
                lastSweep = now;
                expire(now);
            }
        }
    }

    @Override
    public void close() throws IOException {
        running = false;
        selector.wakeup();
        channel.close();
    }

    private void handle(SocketAddress peer, Packet packet) throws Exception {
        if (packet.getType() == Config.TYPE_SYN) {
            onSyn(peer, packet);
            return;
        }
        Session s = sessions.get(peer);
        if (s == null) return;
        s.lastSeen = System.nanoTime();
        if (packet.getType() == Config.TYPE_DATA) {
            onData(s, packet);
        } else if (packet.getType() == Config.TYPE_FIN) {
            onFin(s, packet);
        }
    }

    private void onSyn(SocketAddress peer, Packet packet) throws Exception {
        if (packet.getPayloadlength() != Config.SYN_LENGTH) return;
        ByteBuffer b = ByteBuffer.wrap(packet.getPayload());
        long id = b.getLong();
        long fileSize = b.getLong();
        long offset = b.getLong();
        long length = b.getLong();
        int chunk = b.getInt();
        int streams = b.getShort();
        int index = b.getShort();
        if (chunk <= 0 || chunk > Config.MAX_CHUNK || fileSize < 0 || offset < 0 || length < 0
                || offset > fileSize - length || streams < 1 || streams > Config.MAX_STREAMS || index < 0 || index >= streams
                || (length + chunk - 1) / chunk > Integer.MAX_VALUE) {
            return;
        }
        String host = ((InetSocketAddress) peer).getAddress().getHostAddress();
        String key = host + "/" + Long.toHexString(id);

        Session existing = sessions.get(peer);
        if (existing == null && sessions.size() >= Config.MAX_SESSIONS) return;
        if (existing == null || !existing.transferKey.equals(key)) {
            if (existing != null) release(sessions.remove(peer));
            Transfer t = transfers.get(key);
            if (t == null) {
                t = new Transfer();
                t.file = new File(outputDir, "received_" + (++fileCounter) + ".dat");
                t.channel = FileChannel.open(t.file.toPath(), StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                t.fileSize = fileSize;
                t.streams = streams;
                transfers.put(key, t);
                System.out.println("[NEW] " + peer + " -> " + t.file + " (" + fileSize
                        + " bytes, " + streams + " stream(s))");
            }
            Session s = new Session();
            s.peer = peer;
            s.transferKey = key;
            s.transfer = t;
            s.index = index;
            s.chunk = chunk;
            s.totalChunks = (int) ((length + chunk - 1) / chunk);
            s.assembler = new InOrderAssembler(new FileAssembler(t.channel, offset));
            s.lastSeen = System.nanoTime();
            sessions.put(peer, s);
            t.sessions++;
        }
        Session accepted = sessions.get(peer);
        send(peer, Config.TYPE_SYNACK, 0, packet.getTimestamp(), ByteBuffer.allocate(4)
                .putInt(advertisedWindow(receiveBuffer, accepted.chunk, accepted.transfer.streams))
                .array());
    }

    /**
     * Flow control: how many packets one stream may have in flight without
     * overrunning the socket buffer. The 1 KiB is the kernel's per-datagram
     * overhead; Linux charges about 2.3 KiB for a 1400-byte payload.
     */
    static int advertisedWindow(int bufferBytes, int chunk, int streams) {
        int packets = bufferBytes / (chunk + 1024) / streams;
        return Math.max(Config.MIN_CWND, Math.min(packets, Config.MAX_WINDOW));
    }

    private void onData(Session s, Packet packet) throws Exception {
        Transfer t = s.transfer;
        t.packets++;
        if (lossProbability > 0 && ThreadLocalRandom.current().nextDouble() < lossProbability) {
            t.dropped++;
            return;
        }
        int seq = packet.getSequenceNumber();
        int expected = s.assembler.expectedSeq();
        if (seq < 0 || seq >= s.totalChunks || seq >= expected + Config.MAX_WINDOW
                || packet.getPayloadlength() > s.chunk) {
            return;
        }
        boolean urgent = true;
        if (t.status == null && !s.assembler.has(seq)) {
            boolean inOrder = seq == expected && !s.assembler.hasGap();
            s.assembler.offer(seq, packet.getPayload());
            urgent = !inOrder || seq == s.totalChunks - 1;
        }
        s.echo = packet.getTimestamp();
        if (urgent || ++s.unacked >= ackEvery) {
            sendAck(s);
        } else if (s.unacked == 1) {
            s.ackDue = System.nanoTime() + Config.ACK_DELAY_MS * 1_000_000L;
            delayed.add(s);
        }
    }

    private void flushDelayed() throws IOException {
        long now = System.nanoTime();
        for (Iterator<Session> it = delayed.iterator(); it.hasNext(); ) {
            Session s = it.next();
            if (now >= s.ackDue) {
                it.remove();
                sendAck(s);
            }
        }
    }

    private void onFin(Session s, Packet packet) throws Exception {
        if (s.assembler.expectedSeq() < s.totalChunks) {
            s.echo = packet.getTimestamp();
            sendAck(s);
            return;
        }
        Transfer t = s.transfer;
        if (t.status == null) {
            if (t.finished.add(s.index)) s.assembler.close();
            if (t.finished.size() == t.streams) finish(t, packet.getPayload());
        }
        byte status = t.status == null ? Config.STATUS_PENDING : t.status;
        send(s.peer, Config.TYPE_FINACK, s.assembler.expectedSeq(), packet.getTimestamp(),
                new byte[] {status});
    }

    private void finish(Transfer t, byte[] expectedHash) throws Exception {
        long received = System.nanoTime();
        t.channel.close();
        byte[] actual = ChecksumUtils.sha256Bytes(t.file.getPath());
        if (t.file.length() == t.fileSize && Arrays.equals(expectedHash, actual)) {
            t.status = Config.STATUS_OK;
            System.out.println("[OK]  " + t.file + " - integrity verified (sha256="
                    + ChecksumUtils.toHex(actual) + ")");
        } else {
            t.status = Config.STATUS_MISMATCH;
            System.out.println("[FAIL] " + t.file + " - checksum mismatch"
                    + " expected=" + ChecksumUtils.toHex(expectedHash)
                    + " actual=" + ChecksumUtils.toHex(actual));
        }
        System.out.println("Receive time " + (received - t.started) / 1_000_000 + " ms, data packets "
                + t.packets + ", simulated drops " + t.dropped);
        System.out.flush();
    }

    private void sendAck(Session s) throws IOException {
        s.unacked = 0;
        s.ackDue = Long.MAX_VALUE;
        send(s.peer, Config.TYPE_ACK, s.assembler.expectedSeq(), s.echo, s.assembler.sackBitmap());
    }

    private void send(SocketAddress peer, byte type, int seq, int timestamp, byte[] payload)
            throws IOException {
        Packet.encode(out, Config.PROTOCOL_VERSION, type, seq, timestamp, ByteBuffer.wrap(payload));
        channel.send(out, peer); // a full send buffer drops the ACK, which is recoverable
    }

    private void expire(long now) throws IOException {
        for (Iterator<Session> it = sessions.values().iterator(); it.hasNext(); ) {
            Session s = it.next();
            if (now - s.lastSeen > SESSION_EXPIRY_NANOS) {
                it.remove();
                release(s);
            }
        }
    }

    /** Forgets the transfer once its last session is gone. */
    private void release(Session s) throws IOException {
        delayed.remove(s);
        if (--s.transfer.sessions == 0) {
            s.transfer.channel.close();
            transfers.remove(s.transferKey);
        }
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  leap receive --port <n> [--output <dir>] [--loss <0.0-1.0>]");
        System.out.println();
        System.out.println("Flags:");
        System.out.println("  --port <n>        UDP port to listen on  (default: " + Config.PORT + ")");
        System.out.println("  --output <dir>    directory for received files (default: .)");
        System.out.println("  --loss <0.0-1.0>  simulated drop probability (default: 0.0)");
        System.out.println("  --ack-every <n>   ACK every nth in-order packet (default: " + Config.ACK_EVERY + ")");
        System.out.println("  --help            show this message");
        System.out.println();
        System.out.println("Example:");
        System.out.println("  leap receive --port 4040 --output received/");
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        if (opts.containsKey("help")) {
            printUsage();
            return;
        }
        int port = Integer.parseInt(opts.getOrDefault("port", String.valueOf(Config.PORT)));
        String output = opts.getOrDefault("output", ".");
        double loss = Double.parseDouble(
                opts.getOrDefault("loss", String.valueOf(Config.LOSS_PROBABILITY)));
        int ackEvery = Integer.parseInt(
                opts.getOrDefault("ack-every", String.valueOf(Config.ACK_EVERY)));
        try (Server server = new Server(port, output, loss, ackEvery)) {
            System.out.println("Server started at: " + port + "  (loss=" + (int) (loss * 100) + "%)");
            System.out.println("Socket buffers: receive="
                    + server.channel.getOption(StandardSocketOptions.SO_RCVBUF) + " send="
                    + server.channel.getOption(StandardSocketOptions.SO_SNDBUF));
            System.out.println("Output directory: " + new File(output).getAbsolutePath());
            System.out.println("Waiting for clients...\n");
            server.run();
        }
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> result = new HashMap<>();
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].startsWith("--")) {
                result.put(args[i].substring(2), args[i + 1]);
                i++;
            }
        }
        for (String arg : args) {
            if (arg.equals("--help") || arg.equals("-h")) result.put("help", "true");
        }
        return result;
    }
}
