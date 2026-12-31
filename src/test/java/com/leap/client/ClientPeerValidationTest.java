package com.leap.client;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ClientPeerValidationTest {

    @Test
    public void acceptsOnlyConfiguredServerAddressAndPort() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (DatagramSocket server = new DatagramSocket(0, loopback);
             DatagramSocket stranger = new DatagramSocket(0, loopback);
             DatagramChannel channel = Sender.openChannel(
                     new InetSocketAddress(loopback, server.getLocalPort()))) {
            InetSocketAddress client = new InetSocketAddress(loopback,
                    ((InetSocketAddress) channel.getLocalAddress()).getPort());
            stranger.send(new DatagramPacket(new byte[] {1}, 1, client));
            server.send(new DatagramPacket(new byte[] {2}, 1, client));
            Thread.sleep(100);

            ByteBuffer buffer = ByteBuffer.allocate(8);
            assertEquals(1, channel.read(buffer));
            assertEquals(2, buffer.get(0));
            buffer.clear();
            assertEquals(0, channel.read(buffer));
        }
    }
}
