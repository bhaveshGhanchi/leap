package com.leap.client;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

import com.leap.file.FileRegion;
import com.leap.utils.ChecksumUtils;
import com.leap.utils.Config;

public class Client {

    private static String formatRate(long bytesPerSecond) {
        if (bytesPerSecond >= 1024L * 1024L) {
            return String.format("%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0));
        }
        if (bytesPerSecond >= 1024L) {
            return String.format("%.1f KB/s", bytesPerSecond / 1024.0);
        }
        return bytesPerSecond + " B/s";
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  leap send <file> --to <host:port> [--window <n>] [--chunk <bytes>]");
        System.out.println();
        System.out.println("Flags:");
        System.out.println("  --to <host:port>  destination address (shorthand for --host and --port)");
        System.out.println("  --host <h>        destination host       (default: localhost)");
        System.out.println("  --port <n>        destination UDP port   (default: " + Config.PORT + ")");
        System.out.println("  --file <path>     file to send           (or pass as positional arg)");
        System.out.println("  --window <n>      max in-flight packets, all streams together (default: " + Config.WINDOW_SIZE + ")");
        System.out.println("  --chunk <bytes>   payload size per pkt   (default: " + Config.CHUNK_SIZE + ")");
        System.out.println("  --pacing <on|off> spread packets over the round trip (default: on)");
        System.out.println("  --cc <name>       reno | cubic | bbr     (default: " + Config.CONGESTION_CONTROL + ")");
        System.out.println("  --streams <n>     parallel streams for one file (default: 1)");
        System.out.println("  --log <csv>       write a congestion window trace");
        System.out.println("  --help            show this message");
        System.out.println();
        System.out.println("Examples:");
        System.out.println("  leap send input.txt --to 192.168.1.10:4040");
    }

    public static void main(String[] args) {
        Map<String, String> opts = parseArgs(args);
        if (opts.containsKey("help")) {
            printUsage();
            return;
        }
        try {
            if (!send(opts)) System.exit(1);
        } catch (Exception e) {
            System.err.println("\n" + e.getMessage());
            System.exit(1);
        }
    }

    /** @return true if the receiver verified the file */
    public static boolean send(Map<String, String> opts) throws Exception {
        String host = opts.getOrDefault("host", "localhost");
        int port = Integer.parseInt(opts.getOrDefault("port", String.valueOf(Config.PORT)));
        String path = opts.getOrDefault("file", Config.INPUT_FILE);
        int window = Integer.parseInt(opts.getOrDefault("window", String.valueOf(Config.WINDOW_SIZE)));
        int chunk = Integer.parseInt(opts.getOrDefault("chunk", String.valueOf(Config.CHUNK_SIZE)));
        if (chunk <= 0 || chunk > Config.MAX_CHUNK) {
            throw new IllegalArgumentException("--chunk must be 1.." + Config.MAX_CHUNK);
        }

        int streams = Integer.parseInt(opts.getOrDefault("streams", "1"));
        if (streams < 1 || streams > Config.MAX_STREAMS) {
            throw new IllegalArgumentException("--streams must be 1.." + Config.MAX_STREAMS);
        }
        boolean pacing = !opts.getOrDefault("pacing", "on").equals("off");

        String cc = opts.getOrDefault("cc", Config.CONGESTION_CONTROL);

        System.out.println("Sending '" + path + "' to " + host + ":" + port
                + "  window=" + window + " chunk=" + chunk
                + " cc=" + cc);

        File file = new File(path);
        byte[] hash = ChecksumUtils.sha256Bytes(path);
        long size = file.length();
        InetSocketAddress server = new InetSocketAddress(host, port);
        AtomicLong delivered = new AtomicLong();

        try (FileChannel in = FileChannel.open(file.toPath(), StandardOpenOption.READ);
             Writer log = opts.containsKey("log") ? new FileWriter(opts.get("log")) : null) {
            if (log != null) log.write("time,cwnd,ssthresh,base,nextSeq,event\n");

            int totalChunks = (int) ((size + chunk - 1) / chunk);
            int count = Math.max(1, Math.min(streams, totalChunks));
            int perStream = (totalChunks + count - 1) / count;
            count = perStream == 0 ? 1 : (totalChunks + perStream - 1) / perStream;
            long transferId = ThreadLocalRandom.current().nextLong();
            // --window bounds the whole transfer, so streams cannot overrun the receiver together
            int streamWindow = Math.max(Config.MIN_CWND, window / count);

            long start = System.nanoTime();
            List<Sender> senders = new ArrayList<>();
            ExecutorService pool = Executors.newFixedThreadPool(count);
            try {
                for (int i = 0; i < count; i++) {
                    Sender.Stream stream = new Sender.Stream();
                    stream.transferId = transferId;
                    stream.fileSize = size;
                    stream.streams = count;
                    stream.index = i;
                    stream.fileHash = hash;
                    long offset = (long) i * perStream * chunk;
                    long length = Math.min((long) perStream * chunk, size - offset);
                    stream.region = new FileRegion(in, offset, length, chunk);
                    senders.add(new Sender(server, stream, streamWindow, cc, pacing, delivered, log));
                }

                Thread progress = progress(file.getName(), size, chunk, delivered, senders, start);
                Sender.Stats total = new Sender.Stats();
                total.verified = true;
                try {
                    for (Future<Sender.Stats> result : pool.invokeAll(senders)) {
                        total.add(result.get());
                    }
                } catch (ExecutionException e) {
                    throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
                } finally {
                    progress.interrupt();
                    progress.join();
                }
                report(total, size, start, hash);
                return total.verified;
            } finally {
                pool.shutdownNow();
                for (Sender sender : senders) sender.close();
            }
        }
    }

    private static Thread progress(String name, long size, int chunk, AtomicLong delivered,
                                   List<Sender> senders, long start) {
        Thread thread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                long bytes = Math.min(delivered.get() * chunk, size);
                long ms = Math.max((System.nanoTime() - start) / 1_000_000, 1);
                System.out.printf("\rSending %s  %3d%%  %s  cwnd=%d", name,
                        size == 0 ? 100 : bytes * 100 / size, formatRate(bytes * 1000 / ms),
                        senders.stream().mapToInt(Sender::cwnd).sum());
                System.out.flush();
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "leap-progress");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void report(Sender.Stats s, long size, long start, byte[] hash)
            throws IOException {
        long ms = Math.max((s.dataDoneNanos - start) / 1_000_000, 1);
        System.out.println("\n===== Transfer Complete =====");
        System.out.println("Transfer time  : " + ms + " ms");
        System.out.println("Packets sent   : " + s.chunks);
        System.out.println("Retransmissions: " + (s.transmissions - s.chunks));
        System.out.println("Fast retransmits: " + s.fastRetransmits);
        System.out.println("Timeouts       : " + s.timeouts);
        System.out.println("Tail probes    : " + s.tailProbes);
        System.out.println("Total packets  : " + s.transmissions);
        System.out.println("Throughput     : " + formatRate(size * 1000 / ms));
        System.out.printf("Efficiency     : %.1f%%%n",
                s.transmissions == 0 ? 100.0 : s.chunks * 100.0 / s.transmissions);
        System.out.println("SHA-256        : " + ChecksumUtils.toHex(hash));
        System.out.println("Integrity      : " + (s.verified ? "verified by receiver" : "MISMATCH"));
        System.out.println("=============================");
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> result = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--debug")) { result.put("debug", "true"); continue; }
            if (a.equals("--help") || a.equals("-h")) { result.put("help", "true"); continue; }
            if (a.startsWith("--") && i + 1 < args.length) {
                String key = a.substring(2);
                String val = args[++i];
                if (key.equals("to")) {
                    int colon = val.lastIndexOf(':');
                    if (colon <= 0 || colon == val.length() - 1) {
                        System.err.println("[WARN] --to expects host:port, got '" + val + "'");
                    } else {
                        result.put("host", val.substring(0, colon));
                        result.put("port", val.substring(colon + 1));
                    }
                } else {
                    result.put(key, val);
                }
                continue;
            }
            // First non-flag token is treated as the file path
            if (!a.startsWith("--") && !result.containsKey("file")) {
                result.put("file", a);
            }
        }
        return result;
    }
}
