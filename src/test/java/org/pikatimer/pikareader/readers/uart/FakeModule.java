/*
 * Copyright (C) 2026 John Garner <segfaultcoredump@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.pikatimer.pikareader.readers.uart;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * An RFID module that only exists in memory. Subclasses speak a vendor's
 * protocol from the module's side.
 *
 * With serve() it can also sit behind a socket, so that something else (the
 * real PikaReader through a pseudo-terminal, or a vendor's own software) can
 * talk to it.
 */
public abstract class FakeModule implements SerialLink.Opener {

    private final FrameDecoder decoder = newDecoder();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    /** The speed the module is set to. At any other one it hears nothing. */
    protected volatile int baud;
    private int nextBaud = 0;
    private int speedAfterRead = 0;
    /** False: the module has no power, or its wires are off. */
    protected volatile boolean powered = true;
    /** True: the serial port itself is gone. */
    public volatile boolean portGone = false;
    protected volatile int opens = 0;

    protected FakeModule(int baud) {
        this.baud = baud;
    }

    public final void setSpeed(int newBaud) {
        baud = newBaud;
    }

    /** Change speed once everything sent so far has been read. */
    protected final void changeSpeed(int newBaud) {
        nextBaud = newBaud;
    }

    /** Finds the frames sent to the module. */
    protected abstract FrameDecoder newDecoder();

    /** Handle a frame from the host. */
    protected abstract void received(byte[] frame);

    /** Bytes from the host that aren't a frame, before the frames are looked for. */
    protected void raw(byte[] data) {
    }

    /** Called often; send whatever the module sends by itself. */
    protected abstract void tick();

    /** Forget everything that isn't saved, as when the power is cut. */
    protected abstract void reset();

    protected final synchronized void send(byte[] data) {
        if (powered) {
            out.writeBytes(data);
        }
    }

    public final synchronized void unplug() {
        powered = false;
        out.reset();
        nextBaud = 0;
        reset();
    }

    public final synchronized void plugIn() {
        powered = true;
    }

    private synchronized void hear(byte[] data, int linkBaud) {
        if (!powered || linkBaud != baud) {
            return;
        }
        raw(data);
        decoder.add(data, data.length);
        byte[] frame;
        while ((frame = decoder.next()) != null) {
            received(frame);
        }
    }

    private synchronized byte[] say(int max) {
        if (powered) {
            tick();
        }
        byte[] all = out.toByteArray();
        int n = Math.min(all.length, max);
        out.reset();
        out.write(all, n, all.length - n);
        if (nextBaud != 0 && out.size() == 0) {
            speedAfterRead = nextBaud;
            nextBaud = 0;
        }
        return java.util.Arrays.copyOf(all, n);
    }

    @Override
    public SerialLink open(String device, int linkBaud) throws IOException {
        if (portGone) {
            throw new IOException(device + " doesn't exist.");
        }
        opens++;
        return new Link(linkBaud);
    }

    private final class Link implements SerialLink {

        private int linkBaud;

        Link(int linkBaud) {
            this.linkBaud = linkBaud;
        }

        @Override
        public int read(byte[] buffer) throws IOException {
            if (portGone) {
                throw new IOException("the port is gone");
            }
            byte[] data = say(buffer.length);
            boolean garbled = linkBaud != baud;
            if (speedAfterRead != 0) {
                baud = speedAfterRead;
                speedAfterRead = 0;
            }
            if (data.length == 0) {
                nap();
                return 0;
            }
            if (garbled) {
                java.util.Arrays.fill(data, (byte) 0xA5); // noise
            }
            System.arraycopy(data, 0, buffer, 0, data.length);
            return data.length;
        }

        @Override
        public void write(byte[] data) throws IOException {
            if (portGone) {
                throw new IOException("the port is gone");
            }
            hear(data, linkBaud);
        }

        @Override
        public void setBaud(int newBaud) {
            linkBaud = newBaud;
        }

        @Override
        public void close() {
        }
    }

    private static void nap() {
        try {
            Thread.sleep(2);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** Talk to whoever connects to a local port, one at a time, at any speed. */
    public final void serve(int port) throws IOException {
        try (ServerSocket server = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
            System.out.println("Fake module listening on port " + server.getLocalPort());
            while (true) {
                try (Socket s = server.accept()) {
                    s.setTcpNoDelay(true);
                    InputStream in = s.getInputStream();
                    OutputStream o = s.getOutputStream();
                    byte[] buffer = new byte[4096];
                    while (true) {
                        int waiting = in.available();
                        if (waiting > 0) {
                            int n = in.read(buffer, 0, Math.min(waiting, buffer.length));
                            hear(java.util.Arrays.copyOf(buffer, n), baud);
                        }
                        byte[] data = say(4096);
                        if (data.length > 0) {
                            o.write(data);
                        } else if (waiting == 0) {
                            nap();
                        }
                    }
                } catch (IOException ex) {
                    System.out.println("Host went away: " + ex.getMessage());
                }
            }
        }
    }
}
