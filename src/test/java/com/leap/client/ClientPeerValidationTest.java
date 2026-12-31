package com.leap.client;

import java.net.DatagramPacket;
import java.net.InetAddress;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ClientPeerValidationTest {

    @Test
    public void acceptsOnlyConfiguredServerAddressAndPort() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        DatagramPacket packet = new DatagramPacket(new byte[1], 1, loopback, 4040);

        assertTrue(Client.isExpectedPeer(packet, loopback, 4040));
        assertFalse(Client.isExpectedPeer(packet, loopback, 4041));
        assertFalse(Client.isExpectedPeer(packet, InetAddress.getByName("192.0.2.1"), 4040));
    }
}
