package com.leap.server;

import java.io.File;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import org.junit.Test;

import com.leap.client.Client;
import com.leap.utils.Config;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** End to end over loopback UDP, with the receiver discarding data packets. */
public class TransferTest {

    @Test
    public void receiverDoesNotDropPacketsByDefault() {
        assertEquals(0.0, Config.LOSS_PROBABILITY, 0.0);
    }

    @Test
    public void advertisedWindowFitsTheSocketBuffer() {
        assertEquals(175, Server.advertisedWindow(425_984, 1400, 1)); // stock Linux
        assertEquals(43, Server.advertisedWindow(425_984, 1400, 4));
        assertEquals(Config.MIN_CWND, Server.advertisedWindow(8_192, 65_000, 1));
        assertEquals(Config.MAX_WINDOW, Server.advertisedWindow(64 << 20, 1400, 1));
    }

    @Test
    public void renoDeliversUnderLoss() throws Exception {
        transfer(300_000, 0.2, "reno", 1);
    }

    @Test
    public void cubicDeliversUnderLoss() throws Exception {
        transfer(300_000, 0.2, "cubic", 1);
    }

    @Test
    public void bbrDeliversUnderLoss() throws Exception {
        transfer(300_000, 0.2, "bbr", 1);
    }

    @Test
    public void parallelStreamsReassembleOneFile() throws Exception {
        transfer(1_000_003, 0.1, "reno", 4);
    }

    @Test
    public void moreStreamsThanChunks() throws Exception {
        transfer(3000, 0, "reno", 8);
    }

    @Test
    public void emptyFile() throws Exception {
        transfer(0, 0, "reno", 1);
    }

    @Test
    public void transferLongerThanThePacketStateRing() throws Exception {
        transfer(1_000_000, 0.1, "cubic", 1, 100); // 10,000 chunks, ring of 4096
    }

    @Test
    public void largeDatagrams() throws Exception {
        transfer(2_000_000, 0, "reno", 1, 32_000);
        transfer(2_000_000, 0, "reno", 1, Config.MAX_CHUNK);
    }

    private static void transfer(int size, double loss, String cc, int streams) throws Exception {
        transfer(size, loss, cc, streams, Config.CHUNK_SIZE);
    }

    private static void transfer(int size, double loss, String cc, int streams, int chunk)
            throws Exception {
        File dir = Files.createTempDirectory("leap_transfer").toFile();
        File source = new File(dir, "source.bin");
        byte[] data = new byte[size];
        new Random(size).nextBytes(data);
        Files.write(source.toPath(), data);
        File out = new File(dir, "out");

        try (Server server = new Server(0, out.getPath(), loss, Config.ACK_EVERY)) {
            Thread thread = new Thread(() -> {
                try {
                    server.run();
                } catch (Exception ignored) {
                    // closed by the test
                }
            });
            thread.setDaemon(true);
            thread.start();

            Map<String, String> opts = new HashMap<>();
            opts.put("file", source.getPath());
            opts.put("host", "127.0.0.1");
            opts.put("port", String.valueOf(server.port()));
            opts.put("cc", cc);
            opts.put("streams", String.valueOf(streams));
            opts.put("chunk", String.valueOf(chunk));
            assertTrue(Client.send(opts));
            assertArrayEquals(data, Files.readAllBytes(new File(out, "received_1.dat").toPath()));
        }
    }
}
