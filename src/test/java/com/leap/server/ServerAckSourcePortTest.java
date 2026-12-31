package com.leap.server;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

import org.junit.Test;

import com.leap.packet.Packet;
import com.leap.utils.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

public class ServerAckSourcePortTest {

    @Test
    public void ackOriginatesFromListeningSocketPort() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (DatagramSocket serverSocket = new DatagramSocket(0, loopback);
             DatagramSocket clientSocket = new DatagramSocket(0, loopback)) {
            clientSocket.setSoTimeout(1000);

            Server.sendAck(serverSocket, loopback, clientSocket.getLocalPort(), 7);

            byte[] receiveBuffer = new byte[Config.BUFFER_SIZE];
            DatagramPacket datagram = new DatagramPacket(receiveBuffer, receiveBuffer.length);
            clientSocket.receive(datagram);

            assertEquals(serverSocket.getLocalPort(), datagram.getPort());
            Packet ack = Packet.fromBytes(datagram.getData(), datagram.getLength());
            assertNotNull(ack);
            assertEquals(Config.TYPE_ACK, ack.getType());
            assertEquals(7, ack.getSequenceNumber());
        }
    }
}
