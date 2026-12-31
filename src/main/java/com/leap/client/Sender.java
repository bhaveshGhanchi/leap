package com.leap.client;

import java.io.IOException;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import com.leap.file.FileRegion;
import com.leap.packet.Packet;
import com.leap.utils.Config;

/** Sends one stream (a contiguous region of the file) reliably. */
class Sender implements AutoCloseable, Callable<Sender.Stats> {

    /** Per-packet state lives in rings indexed by {@code seq & MASK}. */
    private static final int MASK = Config.MAX_WINDOW - 1;

    private static final byte UNSENT = 0, IN_FLIGHT = 1, ACKED = 2, LOST = 3;

    /** Everything the receiver needs to know about this stream. */
    static final class Stream {
        long transferId;
        long fileSize;
        int streams = 1;
        int index;
        FileRegion region;
        byte[] fileHash;
    }

    static final class Stats {
        int chunks;
        long transmissions;
        long fastRetransmits;
        long timeouts;
        long tailProbes;
        long dataDoneNanos;
        boolean verified;

        void add(Stats o) {
            chunks += o.chunks;
            transmissions += o.transmissions;
            fastRetransmits += o.fastRetransmits;
            timeouts += o.timeouts;
            tailProbes += o.tailProbes;
            dataDoneNanos = dataDoneNanos == 0 ? o.dataDoneNanos
                    : Math.max(dataDoneNanos, o.dataDoneNanos);
            verified &= o.verified;
        }
    }

    private final Stream stream;
    private int window;
    private final String algorithm;
    private final Writer log;
    private final AtomicLong delivered;
    private final DatagramChannel channel;
    private final Selector selector;
    private final ByteBuffer out;
    private final ByteBuffer in = ByteBuffer.allocateDirect(Config.BUFFER_SIZE);
    private final long origin = System.nanoTime();
    private CongestionControl cc;
    private final Stats stats = new Stats();

    private final int total;
    private final byte[] state = new byte[Config.MAX_WINDOW];
    private final long[] sentAt = new long[Config.MAX_WINDOW];
    private final boolean[] resent = new boolean[Config.MAX_WINDOW];
    // delivery rate estimation: delivery count and time when each packet was sent
    private final int[] deliveredAtSend = new int[Config.MAX_WINDOW];
    private final long[] deliveredTimeAtSend = new long[Config.MAX_WINDOW];
    private final CongestionControl.Sample sample = new CongestionControl.Sample();
    private int deliveredCount;
    private long deliveredTime = System.nanoTime();
    private int nextRoundAt;
    private int newestDelivered = -1; // most recently sent packet in the current ACK
    private final TreeSet<Integer> lost = new TreeSet<>();
    private int base;
    private int next;
    private int pipe;          // packets believed to be in the network
    private int recoveryEnd;   // no further window reduction until base passes this
    private long srttUs;
    private long rttvarUs;
    private long rtoNanos = Config.INITIAL_RTO_MS * 1_000_000L;
    private int backoff = 1;
    private long timerStart;
    private long lastProgress;
    private long lastLog;
    // RACK: send time of the newest packet known to be delivered
    private long rackSentAt; // compare by difference: nanoTime may be negative
    private long lossCheckAt = Long.MAX_VALUE;
    private long lastRttUs;
    private long minRttUs = Long.MAX_VALUE;
    private int reorderScale = 1;
    private long lastSendAt;
    private boolean probed;
    private final boolean pacing;
    private double tokens = Config.INITIAL_CWND;
    private long tokensAt = System.nanoTime();

    Sender(InetSocketAddress server, Stream stream, int window, String algorithm, boolean pacing,
           AtomicLong delivered, Writer log)
            throws IOException {
        this.stream = stream;
        this.window = Math.max(1, Math.min(window, Config.MAX_WINDOW));
        this.delivered = delivered;
        this.pacing = pacing;
        this.log = log;
        this.algorithm = algorithm;
        this.cc = CongestionControl.create(algorithm, this.window);
        this.total = stream.region.chunks();
        this.out = ByteBuffer.allocateDirect(
                Config.HEADER_SIZE + Math.max(stream.region.chunkSize(), Config.SYN_LENGTH));
        this.rackSentAt = origin;
        this.channel = openChannel(server);
        this.selector = Selector.open();
        channel.register(selector, SelectionKey.OP_READ);
        stats.chunks = total;
    }

    /** A connected socket only accepts datagrams from the server's address and port. */
    static DatagramChannel openChannel(InetSocketAddress server) throws IOException {
        DatagramChannel channel = DatagramChannel.open();
        channel.setOption(StandardSocketOptions.SO_SNDBUF, Config.SOCKET_BUFFER);
        channel.setOption(StandardSocketOptions.SO_RCVBUF, Config.SOCKET_BUFFER);
        channel.connect(server);
        channel.configureBlocking(false);
        return channel;
    }

    @Override
    public Stats call() throws Exception {
        handshake();
        transfer();
        stats.dataDoneNanos = System.nanoTime();
        finish();
        return stats;
    }

    @Override
    public void close() throws IOException {
        selector.close();
        channel.close();
    }

    // ---- connection setup and teardown ----

    private void handshake() throws Exception {
        ByteBuffer syn = ByteBuffer.allocate(Config.SYN_LENGTH);
        syn.putLong(stream.transferId).putLong(stream.fileSize).putLong(stream.region.offset())
                .putLong(stream.region.length()).putInt(stream.region.chunkSize())
                .putShort((short) stream.streams).putShort((short) stream.index);
        long deadline = System.nanoTime() + Config.IDLE_TIMEOUT_MS * 1_000_000L;
        long wait = Config.INITIAL_RTO_MS;
        while (System.nanoTime() < deadline) {
            syn.position(0);
            send(Config.TYPE_SYN, 0, syn);
            Packet reply = await(Config.TYPE_SYNACK, wait);
            if (reply != null) {
                sampleRtt(nowUs() - reply.getTimestamp());
                if (reply.getPayloadlength() == 4) { // the receiver's flow control limit
                    int advertised = ByteBuffer.wrap(reply.getPayload()).getInt();
                    window = Math.max(1, Math.min(window, advertised));
                    cc = CongestionControl.create(algorithm, window);
                }
                return;
            }
            wait = Math.min(wait * 2, Config.MAX_RTO_MS);
        }
        throw new IOException("no response from receiver");
    }

    private void finish() throws Exception {
        long deadline = System.nanoTime() + Config.IDLE_TIMEOUT_MS * 1_000_000L;
        long wait = Math.max(rtoNanos / 1_000_000L, 100);
        long othersDelivered = delivered.get();
        while (System.nanoTime() < deadline) {
            send(Config.TYPE_FIN, total, ByteBuffer.wrap(stream.fileHash));
            Packet reply = await(Config.TYPE_FINACK, wait);
            if (reply == null || reply.getPayloadlength() < 1) continue;
            byte status = reply.getPayload()[0];
            if (status == Config.STATUS_PENDING) {
                // keep waiting only while the other streams are still delivering
                if (delivered.get() != othersDelivered) {
                    othersDelivered = delivered.get();
                    deadline = System.nanoTime() + Config.IDLE_TIMEOUT_MS * 1_000_000L;
                }
                Thread.sleep(20);
                continue;
            }
            stats.verified = status == Config.STATUS_OK;
            return;
        }
        throw new IOException("receiver never confirmed the file");
    }

    private Packet await(byte type, long millis) throws IOException {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        long left;
        while ((left = deadline - System.nanoTime()) > 0) {
            selector.select(Math.max(1, left / 1_000_000L));
            selector.selectedKeys().clear();
            Packet packet;
            while ((packet = receive()) != null) {
                if (packet.getType() == type) return packet;
            }
        }
        return null;
    }

    // ---- data transfer ----

    private void transfer() throws Exception {
        timerStart = lastProgress = System.nanoTime();
        while (base < total) {
            boolean received = false;
            Packet packet;
            while ((packet = receive()) != null) {
                if (packet.getType() == Config.TYPE_ACK) {
                    onAck(packet);
                    received = true;
                }
            }
            if (base >= total) break;
            if (received || System.nanoTime() >= lossCheckAt) detectLoss();
            checkTimers();
            long paceWait = sendWindow();
            if (!received && paceWait != 0) {
                long deadline = Math.min(timerStart + rtoNanos * backoff, lossCheckAt);
                if (!probed) deadline = Math.min(deadline, probeDeadline());
                long wait = deadline - System.nanoTime();
                if (paceWait > 0) wait = Math.min(wait, paceWait);
                idle(wait);
            }
        }
    }

    /** Sleeps until an ACK may be readable or {@code nanos} elapse. */
    private void idle(long nanos) throws IOException {
        if (nanos < 1_000_000L) {
            LockSupport.parkNanos(Math.max(nanos, 20_000L));
            return;
        }
        selector.select(nanos / 1_000_000L);
        selector.selectedKeys().clear();
    }

    private void onAck(Packet ack) throws IOException {
        int cumulative = Math.min(ack.getSequenceNumber(), next);
        int newly = 0;
        newestDelivered = -1;
        for (int seq = base; seq < cumulative; seq++) {
            newly += deliver(seq);
        }
        byte[] bits = ack.getPayload();
        for (int i = 0; i < bits.length; i++) {
            if (bits[i] == 0) continue;
            for (int bit = 0; bit < 8; bit++) {
                if ((bits[i] & (1 << bit)) != 0) {
                    newly += deliver(ack.getSequenceNumber() + 1 + i * 8 + bit);
                }
            }
        }
        while (base < next && state[base & MASK] == ACKED) base++;
        if (newly == 0) return;

        long now = System.nanoTime();
        delivered.addAndGet(newly);
        int rtt = nowUs() - ack.getTimestamp();
        sampleRtt(rtt);
        // the echoed timestamp is the exact transmission that reached the receiver
        long echoedAt = now - rtt * 1000L;
        if (echoedAt - rackSentAt > 0) rackSentAt = echoedAt;
        probed = false;
        backoff = 1;
        timerStart = lastProgress = now;
        updateCongestion(newly, now);
        if (log != null && now - lastLog > 10_000_000L) logEvent("CWND", now);
    }

    private int deliver(int seq) {
        if (seq < base || seq >= next || state[seq & MASK] == ACKED) return 0;
        if (state[seq & MASK] == IN_FLIGHT) pipe--;
        else lost.remove(seq);
        // acknowledged sooner than a retransmission could be: the original was only reordered
        if (resent[seq & MASK] && minRttUs != Long.MAX_VALUE
                && System.nanoTime() - sentAt[seq & MASK] < minRttUs * 1000L) {
            reorderScale = Math.min(reorderScale + 1, 16);
        }
        state[seq & MASK] = ACKED;
        if (newestDelivered < 0 || sentAt[seq & MASK] - sentAt[newestDelivered & MASK] > 0) {
            newestDelivered = seq;
        }
        return 1;
    }

    private void updateCongestion(int newly, long now) {
        deliveredCount += newly;
        deliveredTime = now;
        sample.acked = newly;
        sample.inFlight = pipe;
        sample.now = now;
        sample.minRttUs = minRttUs;
        sample.inRecovery = base < recoveryEnd;
        sample.deliveryRate = 0;
        sample.roundStart = false;
        if (newestDelivered >= 0) {
            long interval = Math.max(now - deliveredTimeAtSend[newestDelivered & MASK], minRttUs * 1000);
            sample.deliveryRate =
                    (deliveredCount - deliveredAtSend[newestDelivered & MASK]) * 1e9 / interval;
            if (deliveredAtSend[newestDelivered & MASK] >= nextRoundAt) {
                nextRoundAt = deliveredCount;
                sample.roundStart = true;
            }
        }
        cc.onAck(sample);
    }

    /**
     * RACK (RFC 8985): a packet is lost if one sent after it has been delivered
     * and it is older than a round trip plus a reordering allowance. Works for
     * retransmissions too.
     */
    private void detectLoss() throws IOException {
        long now = System.nanoTime();
        long reorderUs = Math.max(1000, Math.min(reorderScale * (minRttUs / 4), srttUs));
        // never below the smoothed RTT: a packet that overtook the queue reports a
        // short round trip, which would make everything sent before it look overdue
        long allowance = (Math.max(lastRttUs, srttUs) + reorderUs) * 1000;
        boolean found = false;
        lossCheckAt = Long.MAX_VALUE;
        for (int seq = base; seq < next; seq++) {
            if (state[seq & MASK] != IN_FLIGHT || sentAt[seq & MASK] - rackSentAt >= 0) continue;
            long due = sentAt[seq & MASK] + allowance;
            if (now >= due) {
                markLost(seq);
                stats.fastRetransmits++;
                found = true;
            } else {
                lossCheckAt = Math.min(lossCheckAt, due);
            }
        }
        if (found && base >= recoveryEnd) {
            cc.onLoss();
            recoveryEnd = next;
            logEvent("FAST_RETX", now);
        }
    }

    private long probeDeadline() {
        long pto = Math.max(Config.MIN_PTO_MS * 1_000_000L, (2 * srttUs + 2000) * 1000);
        return Math.max(lastSendAt, lastProgress) + pto;
    }

    /** Resends the newest packet so the receiver's SACK can expose a lost tail. */
    private void probe() throws IOException {
        for (int seq = next - 1; seq >= base; seq--) {
            if (state[seq & MASK] == IN_FLIGHT) {
                markLost(seq);
                if (transmit(seq)) stats.tailProbes++;
                return;
            }
        }
    }

    private void markLost(int seq) {
        state[seq & MASK] = LOST;
        pipe--;
        lost.add(seq);
    }

    private void checkTimers() throws IOException {
        long now = System.nanoTime();
        if (now - lastProgress > Config.IDLE_TIMEOUT_MS * 1_000_000L) {
            throw new IOException("[ABORT] no data delivered for " + Config.IDLE_TIMEOUT_MS / 1000
                    + "s at chunk " + base + " of " + total);
        }
        if (pipe == 0) return;
        if (now - timerStart < rtoNanos * backoff) {
            if (!probed && now >= probeDeadline()) {
                probed = true;
                probe();
                timerStart = System.nanoTime();
            }
            return;
        }
        stats.timeouts++;
        cc.onTimeout();
        for (int seq = base; seq < next; seq++) {
            if (state[seq & MASK] == IN_FLIGHT) markLost(seq);
        }
        recoveryEnd = next;
        backoff = (int) Math.min(backoff * 2L, Config.MAX_RTO_MS * 1_000_000L / rtoNanos + 1);
        timerStart = now;
        logEvent("TIMEOUT", now);
    }

    /**
     * Sends what the window and pacer allow.
     *
     * @return 0 if more can be sent immediately, a positive delay in nanoseconds
     *     if the pacer is holding packets back, or -1 if only an ACK can help
     */
    private long sendWindow() throws IOException {
        int limit = (int) Math.max(1, cc.cwnd());
        double rate = pacing && srttUs > 0 ? cc.pacingRate(srttUs) : 0;
        if (rate > 0) {
            long now = System.nanoTime();
            // allow at least 1 ms worth of packets so timer granularity cannot starve the pipe
            double burstCap = Math.max(10, rate / 1000);
            tokens = Math.min(burstCap, tokens + rate * (now - tokensAt) / 1e9);
            tokensAt = now;
        }
        for (int burst = 0; burst < 64; burst++) {
            if (pipe >= limit) return -1;
            int seq;
            if (!lost.isEmpty()) {
                seq = lost.first();
            } else if (next < total && next < base + window) {
                seq = next;
            } else {
                return -1;
            }
            if (rate > 0 && tokens < 1) return (long) ((1 - tokens) / rate * 1e9) + 1;
            if (!transmit(seq)) return 1_000_000L; // socket send buffer full
            if (rate > 0) tokens--;
        }
        return 0;
    }

    private boolean transmit(int seq) throws IOException {
        if (!send(Config.TYPE_DATA, seq, stream.region.chunk(seq))) return false;
        long now = System.nanoTime();
        if (seq == next) {
            next++;
            resent[seq & MASK] = false;
        } else {
            lost.remove(seq);
            resent[seq & MASK] = true;
        }
        if (pipe == 0) timerStart = now;
        state[seq & MASK] = IN_FLIGHT;
        sentAt[seq & MASK] = now;
        lastSendAt = now;
        deliveredAtSend[seq & MASK] = deliveredCount;
        deliveredTimeAtSend[seq & MASK] = deliveredTime;
        pipe++;
        stats.transmissions++;
        return true;
    }

    // ---- helpers ----

    private boolean send(byte type, int seq, ByteBuffer payload) throws IOException {
        Packet.encode(out, Config.PROTOCOL_VERSION, type, seq, nowUs(), payload);
        try {
            return channel.write(out) > 0;
        } catch (PortUnreachableException e) {
            return false; // receiver not up (yet); the timers decide when to give up
        }
    }

    private Packet receive() throws IOException {
        while (true) {
            in.clear();
            try {
                if (channel.read(in) <= 0) return null;
            } catch (PortUnreachableException e) {
                return null;
            }
            in.flip();
            Packet packet = Packet.decode(in);
            if (packet != null) return packet;
        }
    }

    /** Microseconds since this sender started; wraps safely under int subtraction. */
    private int nowUs() {
        return (int) ((System.nanoTime() - origin) / 1000);
    }

    private void sampleRtt(int sampleUs) {
        long sample = Math.max(sampleUs, 1);
        lastRttUs = sample;
        minRttUs = Math.min(minRttUs, sample);
        if (srttUs == 0) {
            srttUs = sample;
            rttvarUs = sample / 2;
        } else {
            rttvarUs = (3 * rttvarUs + Math.abs(srttUs - sample)) / 4;
            srttUs = (7 * srttUs + sample) / 8;
        }
        long rto = (srttUs + 4 * rttvarUs) * 1000;
        rtoNanos = Math.max(Config.MIN_RTO_MS * 1_000_000L,
                Math.min(rto, Config.MAX_RTO_MS * 1_000_000L));
    }

    private void logEvent(String event, long now) throws IOException {
        if (log == null) return;
        lastLog = now;
        log.write((now - origin) / 1_000_000 + "," + (int) cc.cwnd() + "," + (int) cc.ssthresh()
                + "," + base + "," + next + "," + event + "\n");
    }

    int cwnd() {
        return (int) cc.cwnd();
    }
}
