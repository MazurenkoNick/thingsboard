// SPDX-FileCopyrightText: Copyright ThingsBoard, Inc.
// SPDX-License-Identifier: BUSL-1.1
package org.thingsboard.server.rules.lifecycle;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An MQTT broker that holds back its CONNACK until {@link #release()}, so a client's connect stays pending as long as
 * a test needs, and then accepts it. Answers QoS 1 publishes with PUBACK and counts them. Only what TbMqttNode sends is
 * understood: CONNECT, PUBLISH, PINGREQ and DISCONNECT.
 */
public class LateMqttBroker implements AutoCloseable {

    private final ServerSocket serverSocket;
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final CountDownLatch released = new CountDownLatch(1);
    private final AtomicInteger connects = new AtomicInteger();
    private final AtomicInteger publishes = new AtomicInteger();

    public LateMqttBroker() throws IOException {
        serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("late-mqtt-broker").start(this::acceptLoop);
    }

    public int port() {
        return serverSocket.getLocalPort();
    }

    public int connects() {
        return connects.get();
    }

    public int publishes() {
        return publishes.get();
    }

    // from now on, pending and new connects are accepted
    public void release() {
        released.countDown();
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                Socket socket = serverSocket.accept();
                sockets.add(socket);
                Thread.ofVirtual().start(() -> serve(socket));
            } catch (IOException e) {
                return; // closed
            }
        }
    }

    private void serve(Socket socket) {
        try (socket; DataInputStream in = new DataInputStream(socket.getInputStream())) {
            OutputStream out = socket.getOutputStream();
            while (true) {
                int header = in.read();
                if (header < 0) {
                    return;
                }
                byte[] body = new byte[readRemainingLength(in)];
                in.readFully(body);
                switch (header >> 4) {
                    case 1 -> { // CONNECT
                        connects.incrementAndGet();
                        released.await();
                        write(out, 0x20, 0x02, 0x00, 0x00); // CONNACK, accepted
                    }
                    case 3 -> { // PUBLISH
                        publishes.incrementAndGet();
                        if (((header >> 1) & 0x03) > 0) { // QoS 1: the packet id follows the topic
                            int topicLength = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                            write(out, 0x40, 0x02, body[2 + topicLength] & 0xFF, body[3 + topicLength] & 0xFF); // PUBACK
                        }
                    }
                    case 12 -> write(out, 0xD0, 0x00); // PINGREQ -> PINGRESP
                    case 14 -> { // DISCONNECT
                        return;
                    }
                    default -> {
                    }
                }
            }
        } catch (IOException | InterruptedException e) {
            // the client or the test closed the connection
        }
    }

    private static int readRemainingLength(DataInputStream in) throws IOException {
        int value = 0;
        int multiplier = 1;
        int encoded;
        do {
            encoded = in.readUnsignedByte();
            value += (encoded & 0x7F) * multiplier;
            multiplier *= 128;
        } while ((encoded & 0x80) != 0);
        return value;
    }

    private static synchronized void write(OutputStream out, int... bytes) throws IOException {
        byte[] packet = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            packet[i] = (byte) bytes[i];
        }
        out.write(packet);
        out.flush();
    }

    @Override
    public void close() throws IOException {
        released.countDown();
        serverSocket.close();
        for (Socket socket : sockets) {
            socket.close();
        }
    }

}
