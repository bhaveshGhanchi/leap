package com.leap.benchmark;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Userspace network emulator between a client and a server.
 *
 * UDP mode: forwards datagrams both ways and, in BOTH directions, applies
 *   --loss p        drop with probability p
 *   --delay ms      fixed one-way delay
 *   --jitter ms     extra uniform delay in [-jitter, +jitter]
 *   --reorder p     with probability p a datagram overtakes the queue (skips the
 *                   delay); with no delay configured it is instead held 2 ms
 * Each client address gets its own upstream socket, so parallel streams work.
 *
 * TCP mode: straight pass-through. Loss cannot be applied to a TCP byte stream
 * from user space (the kernel has already ACKed it); use tc netem for that.
 */
public class Proxy {

    private static final class Pending implements Comparable<Pending> {
        final long dueNanos;
        final long order;
        final byte[] data;
        final DatagramChannel out;
        final SocketAddress to;

        Pending(long dueNanos, long order, byte[] data, DatagramChannel out, SocketAddress to) {
            this.dueNanos = dueNanos;
            this.order = order;
            this.data = data;
            this.out = out;
            this.to = to;
        }

        @Override
        public int compareTo(Pending o) {
            int c = Long.compare(dueNanos, o.dueNanos);
            return c != 0 ? c : Long.compare(order, o.order);
        }
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        String protocol = opts.getOrDefault("protocol", "udp");
        int listen = Integer.parseInt(opts.getOrDefault("listen", "0"));
        String targetHost = opts.getOrDefault("target-host", "localhost");
        int targetPort = Integer.parseInt(opts.getOrDefault("target-port", "0"));

        if (listen == 0 || targetPort == 0) {
            System.err.println("Proxy: --listen and --target-port are required");
            System.exit(2);
        }

        if (protocol.equals("udp")) {
            runUdp(listen, new InetSocketAddress(targetHost, targetPort),
                    Double.parseDouble(opts.getOrDefault("loss", "0")),
                    Double.parseDouble(opts.getOrDefault("delay", "0")),
                    Double.parseDouble(opts.getOrDefault("jitter", "0")),
                    Double.parseDouble(opts.getOrDefault("reorder", "0")),
                    Long.parseLong(opts.getOrDefault("seed", "1")));
        } else if (protocol.equals("tcp")) {
            runTcp(listen, targetHost, targetPort);
        } else {
            System.err.println("Unknown --protocol: " + protocol);
            System.exit(2);
        }
    }

    private static DatagramChannel open() throws Exception {
        DatagramChannel ch = DatagramChannel.open();
        ch.setOption(StandardSocketOptions.SO_RCVBUF, 4 * 1024 * 1024);
        ch.setOption(StandardSocketOptions.SO_SNDBUF, 4 * 1024 * 1024);
        ch.configureBlocking(false);
        return ch;
    }

    private static void runUdp(int listenPort, InetSocketAddress target, double loss,
                               double delayMs, double jitterMs, double reorder, long seed)
            throws Exception {
        Random rng = new Random(seed);
        Selector selector = Selector.open();
        DatagramChannel front = open();
        front.bind(new InetSocketAddress(listenPort));
        front.register(selector, SelectionKey.OP_READ);

        Map<SocketAddress, DatagramChannel> upstream = new HashMap<>();
        PriorityQueue<Pending> queue = new PriorityQueue<>();
        ByteBuffer buf = ByteBuffer.allocateDirect(65535);
        long order = 0;

        while (true) {
            long now = System.nanoTime();
            while (!queue.isEmpty() && queue.peek().dueNanos <= now) {
                Pending p = queue.poll();
                p.out.send(ByteBuffer.wrap(p.data), p.to);
            }
            long waitNanos = queue.isEmpty() ? 100_000_000L : queue.peek().dueNanos - now;
            if (waitNanos >= 1_000_000L) {
                selector.select(waitNanos / 1_000_000L);
            } else {
                selector.selectNow();
            }
            selector.selectedKeys().clear();

            for (SelectionKey key : selector.keys().toArray(new SelectionKey[0])) {
                DatagramChannel in = (DatagramChannel) key.channel();
                SocketAddress client = (SocketAddress) key.attachment(); // null for front
                for (int n = 0; n < 256; n++) {
                    buf.clear();
                    SocketAddress from = in.receive(buf);
                    if (from == null) break;
                    buf.flip();

                    DatagramChannel out;
                    SocketAddress to;
                    if (client == null) {
                        out = upstream.get(from);
                        if (out == null) {
                            out = open();
                            out.register(selector, SelectionKey.OP_READ, from);
                            upstream.put(from, out);
                        }
                        to = target;
                    } else {
                        out = front;
                        to = client;
                    }

                    if (rng.nextDouble() < loss) continue;
                    double ms = delayMs + (jitterMs > 0 ? (rng.nextDouble() * 2 - 1) * jitterMs : 0);
                    if (reorder > 0 && rng.nextDouble() < reorder) {
                        ms = delayMs > 0 ? 0 : 2;
                    }
                    if (ms <= 0 && delayMs == 0 && jitterMs == 0) {
                        out.send(buf, to);
                    } else {
                        byte[] copy = new byte[buf.remaining()];
                        buf.get(copy);
                        queue.add(new Pending(System.nanoTime() + (long) (Math.max(ms, 0) * 1e6),
                                order++, copy, out, to));
                    }
                }
            }
        }
    }

    private static void runTcp(int listenPort, String targetHost, int targetPort) throws Exception {
        try (ServerSocket srv = new ServerSocket(listenPort)) {
            srv.setReuseAddress(true);
            try (Socket client = srv.accept();
                 Socket up = new Socket(targetHost, targetPort)) {
                client.setTcpNoDelay(true);
                up.setTcpNoDelay(true);
                Thread a = pump(client.getInputStream(), up.getOutputStream());
                Thread b = pump(up.getInputStream(), client.getOutputStream());
                a.join();
                b.join();
            }
        }
    }

    private static Thread pump(InputStream in, OutputStream out) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[64 * 1024];
            try {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (Exception ignored) {
                // connection closed
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--quiet")) { m.put("quiet", "true"); continue; }
            if (a.startsWith("--") && i + 1 < args.length) {
                m.put(a.substring(2), args[++i]);
            }
        }
        return m;
    }
}
