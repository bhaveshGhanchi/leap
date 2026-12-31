package com.leap.server;

import java.io.File;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;

import org.junit.Test;

import com.leap.packet.Packet;
import com.leap.utils.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

public class ServerAckSourcePortTest {

    @Test
    public void repliesOriginateFromListeningSocketPort() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        File dir = Files.createTempDirectory("leap_test").toFile();
        try (Server server = new Server(0, dir.getPath(), 0, 1);
             DatagramSocket client = new DatagramSocket(0, loopback)) {
            Thread thread = new Thread(() -> {
                try {
                    server.run();
                } catch (Exception ignored) {
                    // closed by the test
                }
            });
            thread.setDaemon(true);
            thread.start();
            client.setSoTimeout(2000);

            byte[] syn = ByteBuffer.allocate(Config.SYN_LENGTH).putLong(1).putLong(1).putLong(0)
                    .putLong(1).putInt(1024).putShort((short) 1).putShort((short) 0).array();
            exchange(client, server.port(), Config.TYPE_SYN, syn, Config.TYPE_SYNACK);
            exchange(client, server.port(), Config.TYPE_DATA, new byte[] {5}, Config.TYPE_ACK);
        }
    }

    private static void exchange(DatagramSocket client, int port, byte type, byte[] payload,
                                 byte expected) throws Exception {
        byte[] wire = new Packet(Config.PROTOCOL_VERSION, type, 0, payload).toBytes();
        client.send(new DatagramPacket(wire, wire.length, InetAddress.getLoopbackAddress(), port));
        DatagramPacket reply = new DatagramPacket(new byte[2048], 2048);
        client.receive(reply);
        assertEquals(port, reply.getPort());
        Packet packet = Packet.fromBytes(reply.getData(), reply.getLength());
        assertNotNull(packet);
        assertEquals(expected, packet.getType());
    }
}
