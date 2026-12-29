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
package org.pikatimer.pikareader.readers.uart.chafon;

import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pikatimer.pikareader.readers.uart.FakeModule;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;

/**
 * A CF-E714 in answering mode, or one that was left reading by itself. No
 * vendor software has talked to it: it follows the manual (v2.20).
 */
public class FakeChafon extends FakeModule {

    static final int BAND_US = 2;
    static final int BAND_EU = 4;
    static final int BAND_UKRAINE = 6;

    private static final int ADDRESS = 3;

    final int ports;
    /** Which tag each antenna sees */
    final Map<Integer, String> tags = new ConcurrentHashMap<>();
    final Set<Integer> missingAntennas = ConcurrentHashMap.newKeySet();
    final Set<Integer> rejectedModes = ConcurrentHashMap.newKeySet();
    /** Commands an older firmware doesn't have */
    final Set<Integer> unknownCommands = ConcurrentHashMap.newKeySet();
    volatile int band = BAND_US;
    volatile boolean onlyShortForm = false;
    volatile boolean ignoresAntennaCheck = false;
    volatile int rssi = 75;
    /** The status to answer inventories with, or -1 */
    volatile int fault = -1;
    volatile boolean deaf = false;

    // Saved in the module
    volatile boolean readsByItself = false;

    // What the host has set
    volatile int power = 26;
    volatile int mode = 1;
    volatile boolean antennaCheck = false;
    volatile int session = -1;
    volatile int q = -1;
    final Set<Integer> targets = ConcurrentHashMap.newKeySet();
    final List<String> log = new CopyOnWriteArrayList<>();

    private long next = 0;

    public FakeChafon(int ports, int baud) {
        super(baud);
        this.ports = ports;
    }

    @Override
    protected void reset() {
        power = 26;
        mode = 1;
        antennaCheck = false;
    }

    @Override
    protected FrameDecoder newDecoder() {
        return new FrameDecoder() {
            @Override
            protected int frameLength(byte[] b, int off, int available) {
                int length = b[off] & 0xFF;
                return length < 4 ? NOT_A_FRAME : length + 1;
            }

            @Override
            protected boolean isValid(byte[] f) {
                return ChafonProtocol.crc(f, f.length) == 0;
            }
        };
    }

    private void reply(int command, int status, byte... data) {
        byte[] f = new byte[data.length + 6];
        f[0] = (byte) (f.length - 1);
        f[1] = ADDRESS;
        f[2] = (byte) command;
        f[3] = (byte) status;
        System.arraycopy(data, 0, f, 4, data.length);
        int crc = ChafonProtocol.crc(f, f.length - 2);
        f[f.length - 2] = (byte) crc;
        f[f.length - 1] = (byte) (crc >> 8);
        send(f);
    }

    private static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) {
            b[i] = (byte) v[i];
        }
        return b;
    }

    @Override
    protected void received(byte[] f) {
        int address = f[1] & 0xFF;
        if (deaf || address != 0xFF && address != ADDRESS) {
            return;
        }
        int command = f[2] & 0xFF;
        int[] d = new int[f.length - 5];
        for (int i = 0; i < d.length; i++) {
            d[i] = f[3 + i] & 0xFF;
        }
        if (unknownCommands.contains(command)) {
            reply(0, 0xFE);
            return;
        }
        switch (command) {
            case 0x01 ->
                inventory(d);
            case 0x21 ->
                reply(command, 0, bytes(2, 20, 0x71, 2, (band & 0x0C) << 4 | 49, (band & 3) << 6, power, 3, (1 << ports) - 1, 0, 0,
                        antennaCheck ? 1 : 0));
            case 0x28 -> {
                log.add("baud " + d[0]);
                reply(command, 0);
                changeSpeed(d[0] == 6 ? 115200 : d[0] == 5 ? 57600 : -1);
            }
            case 0x2F -> {
                if ((d[0] & 0x7F) > 33) {
                    reply(command, 0xFF);
                } else {
                    log.add((d[0] & 0x80) == 0 ? "saved power" : "power");
                    power = d[0] & 0x7F;
                    reply(command, 0);
                }
            }
            case 0x51 ->
                reply(command, 0);
            case 0x66 -> {
                antennaCheck = d[0] == 1;
                reply(command, 0);
            }
            case 0x6E ->
                reply(command, 0, (byte) 6);
            case 0x76 -> {
                readsByItself = d[0] != 0;
                log.add("work mode " + d[0]);
                reply(command, 0);
            }
            case 0x77 ->
                reply(command, 0, bytes(readsByItself ? 1 : 0));
            case 0x7F -> {
                if (!rejectedModes.contains(d[0] & 0x3F)) {
                    mode = d[0] & 0x3F;
                }
                log.add((d[0] & 0xC0) == 0xC0 ? "mode" : "saved mode");
                reply(command, 0, bytes(mode));
            }
            case 0x91 -> {
                int khz = d[0] << 24 | d[1] << 16 | d[2] << 8 | d[3];
                if (d[4] >= ports || khz < 840000 || khz > 960000) {
                    reply(command, 0xFF);
                } else {
                    reply(command, 0, bytes(missingAntennas.contains(d[4] + 1) ? 2 : 18));
                }
            }
            case 0x93 -> {
                // no answer
            }
            case 0x94 -> {
                byte[] powers = new byte[ports];
                java.util.Arrays.fill(powers, (byte) power);
                reply(command, 0, powers);
            }
            default ->
                reply(0, 0xFE);
        }
    }

    private void inventory(int[] d) {
        if (fault >= 0) {
            reply(1, fault);
            return;
        }
        if (d.length != 5 && (d.length != 9 || onlyShortForm)) {
            reply(1, onlyShortForm ? 0xFD : 0xFF);
            return;
        }
        q = d[0];
        session = d[1];
        int target = d[d.length - 3];
        targets.add(target);
        int port = (d[d.length - 2] & 0x7F) + 1;
        if (port > ports) {
            reply(1, 0xFF);
            return;
        }
        if (missingAntennas.contains(port) && antennaCheck && !ignoresAntennaCheck) {
            reply(1, 0xF8);
            return;
        }
        String epc = missingAntennas.contains(port) ? null : tags.get(port);
        if (epc == null) {
            reply(1, 0xFB, bytes(1 << port - 1, 0));
            return;
        }
        // Two frames: the tag, then another one with phase and frequency
        byte[] e = HexFormat.of().parseHex(epc);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(bytes(1 << port - 1, 1, e.length));
        o.writeBytes(e);
        o.write(rssi);
        reply(1, 3, o.toByteArray());
        o.reset();
        o.writeBytes(bytes(1 << port - 1, 2, e.length | 0x40));
        o.writeBytes(e);
        o.writeBytes(bytes(rssi, 0, 0, 0, 0, 0x0E, 0x16, 0x40, 2, 0xAA, port, rssi));
        reply(1, 1, o.toByteArray());
    }

    @Override
    protected void tick() {
        if (readsByItself && System.currentTimeMillis() > next) {
            next = System.currentTimeMillis() + 5;
            reply(0xEE, 0, bytes(1, 2, 0xBB, 0xBB, 70));
        }
    }

    /** Argument: the TCP port. */
    public static void main(String[] args) throws Exception {
        FakeChafon m = new FakeChafon(4, 115200);
        m.tags.put(1, "300833B2DDD9014000000001");
        m.tags.put(2, "300833B2DDD9014000000002");
        m.missingAntennas.add(4);
        m.serve(Integer.parseInt(args[0]));
    }
}
