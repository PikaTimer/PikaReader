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
package org.pikatimer.pikareader.readers.uart.thingmagic;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pikatimer.pikareader.readers.uart.FakeModule;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;

/**
 * An M7e Tera or an M6e. ThingMagic's own C API (1.37.4.8) can connect to it
 * over TCP, configure it, and read the tags and antenna statistics.
 */
public class FakeThingMagic extends FakeModule {

    static final int M6E = 0x18;
    static final int M7E = 0x38;

    final int hardware;
    final int ports = 4;
    /** Which tag each antenna sees */
    final Map<Integer, String> tags = new ConcurrentHashMap<>();
    final Set<Integer> missingAntennas = ConcurrentHashMap.newKeySet();
    final Set<Integer> rejectedModes = ConcurrentHashMap.newKeySet();
    final Set<Integer> rejectedRegions = ConcurrentHashMap.newKeySet();
    volatile int savedRegion = 0;
    volatile boolean detectsAntennas = true;
    volatile boolean streamsStats = true;
    volatile boolean onlyOldForm = false;
    /** Send this status once, and stop streaming */
    volatile int fault = 0;
    /** Stop with an error on an antenna that isn't there */
    volatile boolean refusesMissingAntennas = false;
    volatile boolean fastBaudWorks = true;
    volatile boolean hot = false;
    volatile boolean bootloader = false;
    volatile int starts = 0;

    // What the host has set
    volatile int region = 0;
    volatile int power = 0;
    volatile boolean readFilter = true;
    final Map<Integer, Integer> gen2 = new ConcurrentHashMap<>();
    final List<Integer> searchList = new CopyOnWriteArrayList<>();
    final List<String> log = new CopyOnWriteArrayList<>();

    private volatile boolean reading = false;
    private boolean stalled = false;
    private boolean multiSelect = false;
    private int searchFlags = 0;
    private int metadata = 0;
    private int statsFlags = 0;
    private int position = 0;
    private long next = 0;

    public FakeThingMagic(int hardware) {
        super(115200);
        this.hardware = hardware;
    }

    @Override
    protected void reset() {
        baud = 115200;
        region = savedRegion;
        readFilter = true;
        reading = false;
        gen2.clear();
        searchList.clear();
    }

    boolean isReading() {
        return reading;
    }

    void startReadingAlready() {
        region = 1;
        searchList.add(1);
        searchFlags = 0x1B;
        metadata = 0x57;
        reading = true;
    }

    void restart() {
        reset();
        reply(0x04, 0, version());
    }

    @Override
    protected FrameDecoder newDecoder() {
        return new FrameDecoder() {
            @Override
            protected int frameLength(byte[] b, int off, int available) {
                if ((b[off] & 0xFF) != 0xFF) {
                    return NOT_A_FRAME;
                }
                return available < 2 ? NEED_MORE : (b[off + 1] & 0xFF) + 5;
            }

            @Override
            protected boolean isValid(byte[] f) {
                return MercuryProtocol.crc(f, 1, f.length - 2) == ((f[f.length - 2] & 0xFF) << 8 | f[f.length - 1] & 0xFF);
            }
        };
    }

    private void reply(int opcode, int status, byte... data) {
        byte[] f = new byte[data.length + 7];
        f[0] = (byte) 0xFF;
        f[1] = (byte) data.length;
        f[2] = (byte) opcode;
        f[3] = (byte) (status >> 8);
        f[4] = (byte) status;
        System.arraycopy(data, 0, f, 5, data.length);
        int crc = MercuryProtocol.crc(f, 1, f.length - 2);
        f[f.length - 2] = (byte) (crc >> 8);
        f[f.length - 1] = (byte) crc;
        send(f);
    }

    private static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) {
            b[i] = (byte) v[i];
        }
        return b;
    }

    private byte[] version() {
        return bytes(0x12, 0x12, 0x13, 0, hardware, 0, hardware == M7E ? 4 : 0, 1, 0x20, 0x23, 0x06, 0x01, 0x01, 0x21, 0x03, 0x02,
                0, 0, 0, bootloader ? 0 : 0x10);
    }

    @Override
    protected void received(byte[] f) {
        int opcode = f[2] & 0xFF;
        int[] d = new int[f.length - 5];
        for (int i = 0; i < d.length; i++) {
            d[i] = f[3 + i] & 0xFF;
        }
        if (bootloader && opcode != 0x03 && opcode != 0x04 && opcode != 0x06) {
            reply(opcode, 0x0101);
            return;
        }
        if (reading && opcode != 0x2F) {
            return; // busy
        }
        switch (opcode) {
            case 0x03 ->
                reply(opcode, 0, version());
            case 0x04 -> {
                bootloader = false;
                reply(opcode, 0, version());
            }
            case 0x06 -> {
                reply(opcode, 0);
                int newBaud = d[0] << 24 | d[1] << 16 | d[2] << 8 | d[3];
                log.add("baud " + newBaud);
                changeSpeed(newBaud == 921600 && !fastBaudWorks ? -1 : newBaud);
            }
            case 0x2F ->
                multiProtocol(d);
            case 0x61 -> {
                if (d[0] != 5 || !detectsAntennas) {
                    reply(opcode, 0x0105);
                    return;
                }
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                o.write(5);
                for (int p = 1; p <= ports; p++) {
                    o.write(p);
                    o.write(missingAntennas.contains(p) ? 0 : 1);
                }
                reply(opcode, 0, o.toByteArray());
            }
            case 0x62 ->
                reply(opcode, 0, bytes(d[0], power >> 8, power, 3150 >> 8, 3150, 500 >> 8, 500 & 0xFF));
            case 0x67 ->
                reply(opcode, 0, bytes(region));
            case 0x6A -> // reader configuration: not on USB, no other options
                reply(opcode, 0, bytes(d[0], d[1], 0));
            case 0x71 ->
                reply(opcode, 0, bytes(1, 2, 8, 11));
            case 0x91 -> {
                boolean pairs = d[0] == 0x02;
                if (pairs != (hardware == M6E)) {
                    reply(opcode, 0x0105);
                    return;
                }
                searchList.clear();
                for (int i = 1; i < d.length; i += pairs ? 2 : 1) {
                    searchList.add(d[i]);
                }
                reply(opcode, 0);
            }
            case 0x92 -> {
                power = d[0] << 8 | d[1];
                reply(opcode, 0);
            }
            case 0x93 ->
                reply(opcode, 0);
            case 0x97 -> {
                if (rejectedRegions.contains(d[0])) {
                    reply(opcode, 0x010B);
                } else {
                    region = d[0];
                    reply(opcode, 0);
                }
            }
            case 0x9A -> {
                if (d[1] == 0x0C) {
                    readFilter = d[2] == 1;
                }
                reply(opcode, 0);
            }
            case 0x9B ->
                gen2(d);
            default ->
                reply(opcode, 0x0101);
        }
    }

    private void gen2(int[] d) {
        int value = 0;
        for (int i = 2; i < d.length; i++) {
            value = value << 8 | d[i];
        }
        boolean m6eOnly = d[1] == 0x02 || d[1] == 0x10 || d[1] == 0x11;
        if (d[1] == 0x18 && (hardware == M6E || rejectedModes.contains(value)) || m6eOnly && hardware == M7E) {
            reply(0x9B, 0x0105);
            return;
        }
        gen2.put(d[1], value);
        reply(0x9B, 0);
    }

    private void multiProtocol(int[] d) {
        if (d[2] == 2) { // stop
            reading = false;
            reply(0x2F, 0, bytes(2));
            return;
        }
        if (region == 0) {
            reply(0x2F, 0x010B);
            return;
        }
        // 0000 01 22 0000 05 length 22 ...
        int i = 9;
        multiSelect = d[i] == 0x88;
        if (multiSelect) {
            i++;
        }
        searchFlags = d[i + 1] << 8 | d[i + 2];
        i += 5; // option, flags, on time
        if ((searchFlags & 0x0400) != 0) {
            i += 2; // off time
        }
        metadata = d[i] << 8 | d[i + 1];
        i += 2;
        statsFlags = 0;
        if ((searchFlags & 0x0100) != 0) {
            statsFlags = d[i] << 8 | d[i + 1];
        }
        if (statsFlags != 0 && !streamsStats || multiSelect && onlyOldForm) {
            reply(0x2F, 0x0105);
            return;
        }
        log.add("read " + searchList);
        reading = true;
        stalled = false;
        starts++;
        position = 0;
        reply(0x2F, 0, bytes(1));
    }

    @Override
    protected void tick() {
        if (!reading || System.currentTimeMillis() < next) {
            return;
        }
        next = System.currentTimeMillis() + 5;
        if (stalled) {
            return;
        }
        if (fault != 0) {
            reply(0x22, fault);
            fault = 0;
            stalled = true;
            return;
        }
        if (hot) {
            reply(0x22, 0x0504);
            return;
        }
        int port = searchList.get(position);
        position = (position + 1) % searchList.size();
        if (missingAntennas.contains(port)) {
            if (refusesMissingAntennas) {
                reply(0x22, 0x0503);
            }
        } else if (tags.containsKey(port)) {
            reply(0x22, 0, tagReport(port, HexFormat.of().parseHex(tags.get(port))));
        }
        if (position == 0) {
            if (statsFlags != 0) {
                reply(0x22, 0, stats(port));
            }
            reply(0x22, 0x0400);
        }
    }

    private ByteArrayOutputStream header(int... rest) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        if (multiSelect) {
            o.write(0x88);
        }
        o.writeBytes(bytes(rest));
        return o;
    }

    private byte[] tagReport(int port, byte[] epc) {
        ByteArrayOutputStream o = header(0x10, searchFlags >> 8, searchFlags, metadata >> 8, metadata, 1);
        if ((metadata & 0x01) != 0) {
            o.write(1);
        }
        if ((metadata & 0x02) != 0) {
            o.write(-60);
        }
        if ((metadata & 0x04) != 0) {
            o.write(hardware == M6E ? port << 4 | port : port);
        }
        if ((metadata & 0x08) != 0) {
            o.writeBytes(bytes(0x0D, 0x32, 0x4C));
        }
        if ((metadata & 0x10) != 0) {
            o.writeBytes(bytes(0, 0, 0, 100));
        }
        if ((metadata & 0x20) != 0) {
            o.writeBytes(bytes(0, 45));
        }
        if ((metadata & 0x40) != 0) {
            o.write(5);
        }
        if ((metadata & 0x80) != 0) {
            o.writeBytes(bytes(0, 0));
        }
        if ((metadata & 0x100) != 0) {
            o.write(0);
        }
        int bits = (epc.length + 4) * 8;
        o.writeBytes(bytes(bits >> 8, bits, epc.length / 2 << 3, 0));
        o.writeBytes(epc);
        o.writeBytes(bytes(0xAB, 0xCD));
        return o.toByteArray();
    }

    private byte[] stats(int port) {
        ByteArrayOutputStream o = header(0, searchFlags >> 8, searchFlags, 2, statsFlags >> 7 | 0x80, statsFlags & 0x7F);
        // Flags of more than 7 bits take two bytes
        if ((statsFlags & 0x0100) != 0) {
            o.writeBytes(bytes(0x82, 0x00, 1, 41));
        }
        if ((statsFlags & 0x0200) != 0) {
            o.writeBytes(hardware == M6E ? bytes(0x84, 0x00, 2, port, port) : bytes(0x84, 0x00, 1, port));
        }
        if ((statsFlags & 0x0800) != 0) {
            Map<Integer, Integer> connected = new TreeMap<>();
            for (int p = 1; p <= ports; p++) {
                connected.put(p, missingAntennas.contains(p) ? 0 : 1);
            }
            List<Integer> pairs = new ArrayList<>();
            connected.forEach((p, c) -> pairs.addAll(List.of(p, c)));
            o.writeBytes(bytes(0x90, 0x00, pairs.size()));
            pairs.forEach(o::write);
        }
        return o.toByteArray();
    }

    /** Arguments: the TCP port, and m6e or m7e. */
    public static void main(String[] args) throws Exception {
        FakeThingMagic m = new FakeThingMagic(args[1].equals("m6e") ? M6E : M7E);
        m.tags.put(1, "300833B2DDD9014000000001");
        m.tags.put(2, "300833B2DDD9014000000002");
        m.missingAntennas.add(4);
        m.serve(Integer.parseInt(args[0]));
    }
}
