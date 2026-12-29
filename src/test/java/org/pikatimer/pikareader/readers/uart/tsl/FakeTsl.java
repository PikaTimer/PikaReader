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
package org.pikatimer.pikareader.readers.uart.tsl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pikatimer.pikareader.readers.uart.FakeModule;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;
import org.pikatimer.pikareader.readers.uart.tsl.StormProtocol.Field;

/** A TSL 3417 (or, with one port, a 3117). */
public class FakeTsl extends FakeModule {

    final int ports;
    volatile int region = 0;
    /** Which tag each antenna sees */
    final Map<Integer, String> tags = new ConcurrentHashMap<>();
    final Set<Integer> missingAntennas = ConcurrentHashMap.newKeySet();
    final Set<Integer> rejectedModes = ConcurrentHashMap.newKeySet();
    volatile boolean acceptsSequence = true;
    /** Say which bank it is on before failing to transmit */
    volatile boolean headerBeforeError = true;
    /** Fails its rounds without ending the sequence */
    volatile int brokenAntenna = 0;
    volatile boolean hot = false;
    volatile boolean deaf = false;
    final List<String> log = new CopyOnWriteArrayList<>();

    private final Map<Integer, Map<Integer, Integer>> banks = new HashMap<>();
    private byte[] sequence = {};
    private boolean repeat = false;
    private List<Integer> run = null; // the banks being run
    private boolean forever = false;
    private int position = 0;
    private long roundEnds = 0;

    public FakeTsl(int ports) {
        super(921600);
        this.ports = ports;
    }

    @Override
    protected FrameDecoder newDecoder() {
        return new StormProtocol.Decoder();
    }

    @Override
    protected void reset() {
        banks.clear();
        run = null;
        sequence = new byte[0];
    }

    Map<Integer, Integer> bank(int n) {
        return banks.computeIfAbsent(n, k -> new TreeMap<>());
    }

    boolean isRunning() {
        return run != null;
    }

    /** As left behind by a PikaReader that died. */
    void startReadingAlready() {
        bank(0).put(StormProtocol.IR_ANTENNA, 1);
        run = List.of(0);
        forever = true;
    }

    private static byte[] field(int token, long value, int bytes) {
        byte[] b = new byte[bytes + 2];
        b[0] = (byte) token;
        b[1] = (byte) bytes;
        for (int i = 0; i < bytes; i++) {
            b[2 + i] = (byte) (value >> 8 * (bytes - 1 - i));
        }
        return b;
    }

    private static byte[] join(byte[]... parts) {
        var o = new java.io.ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    private static byte[] array(int token, int bytes, long... values) {
        var o = new java.io.ByteArrayOutputStream();
        o.write(token);
        o.write(values.length * bytes);
        for (long v : values) {
            for (int i = bytes - 1; i >= 0; i--) {
                o.write((int) (v >> 8 * i));
            }
        }
        return o.toByteArray();
    }

    private static byte[] text(int token, String s) {
        return join(new byte[]{(byte) token, (byte) s.length()}, s.getBytes());
    }

    private void reply(byte[]... fields) {
        send(StormProtocol.frame(join(fields)));
    }

    private void end(int code) {
        reply(field(StormProtocol.END, code, 1));
    }

    @Override
    protected void raw(byte[] data) {
        if (data.length == 1 && data[0] == 4 && run != null && !deaf) {
            log.add("abort");
            run = null;
            summary(1);
            end(0);
        }
    }

    private void summary(int reason) {
        reply(array(StormProtocol.SUMMARY, 4, 0, 1, 100, reason, 0));
    }

    @Override
    protected void received(byte[] frame) {
        if (deaf) {
            return;
        }
        char command = (char) frame[3];
        // Drop the command letter to parse the rest like a response
        byte[] body = new byte[frame.length - 1];
        System.arraycopy(frame, 0, body, 0, 3);
        System.arraycopy(frame, 4, body, 3, frame.length - 4);
        Map<Integer, Field> p = new HashMap<>();
        StormProtocol.parse(body).forEach(f -> p.put(f.token(), f));
        switch (command) {
            case 'a' -> {
                reply(text(StormProtocol.SERIAL, ports > 1 ? "3417-1" : "3117-1"), text(StormProtocol.MODULE_TYPE, "RAIN RFID module"),
                        new byte[]{0x4C, 4, 1, 1, 0, 0}, field(StormProtocol.REGION, region, 1),
                        field(StormProtocol.REGION_MAX_POWER, 2950, 2), field(StormProtocol.ANTENNA_COUNT, ports, 1),
                        field(StormProtocol.END, 0, 1));
            }
            case 'p' -> {
                if (p.containsKey(StormProtocol.IR_RF_MODE) && rejectedModes.contains((int) p.get(StormProtocol.IR_RF_MODE).number())) {
                    end(6);
                    return;
                }
                Map<Integer, Integer> b = bank((int) p.get(StormProtocol.IR_BANK).number());
                p.forEach((k, v) -> b.put(k, (int) v.number()));
                end(0);
            }
            case 'd' ->
                bankCommand(p);
            default ->
                end(5);
        }
    }

    private void bankCommand(Map<Integer, Field> p) {
        int n = p.containsKey(StormProtocol.BA_BANK) ? (int) p.get(StormProtocol.BA_BANK).number() : 0;
        if (p.containsKey(StormProtocol.BA_RESET)) {
            bank(n).clear();
        }
        if (p.containsKey(StormProtocol.BA_SEQUENCE)) {
            if (!acceptsSequence) {
                end(6);
                return;
            }
            sequence = p.get(StormProtocol.BA_SEQUENCE).value();
            log.add("sequence " + HexFormat.of().formatHex(sequence));
        }
        if (p.containsKey(StormProtocol.BA_REPEAT)) {
            repeat = p.get(StormProtocol.BA_REPEAT).number() == 1;
        }
        if (p.containsKey(StormProtocol.BA_GO)) {
            log.add("go " + n);
            begin(List.of(n), false);
        } else if (p.containsKey(StormProtocol.BA_GO_SEQUENCE)) {
            List<Integer> list = new ArrayList<>();
            for (byte b : sequence) {
                list.add((int) b);
            }
            log.add("go sequence");
            begin(list, repeat);
        } else {
            end(0);
        }
    }

    private void begin(List<Integer> list, boolean again) {
        run = list;
        forever = again;
        position = 0;
        roundEnds = 0;
    }

    @Override
    protected void tick() {
        if (run == null || System.currentTimeMillis() < roundEnds) {
            return;
        }
        Map<Integer, Integer> b = bank(run.get(position));
        int antenna = b.getOrDefault(StormProtocol.IR_ANTENNA, 1);
        int reports = b.getOrDefault(StormProtocol.IR_REPORTS, 0x3401);
        boolean fails = missingAntennas.contains(antenna);
        if ((reports & StormProtocol.REPORT_BANK_HEADER) != 0 && (!fails || headerBeforeError)) {
            reply(array(StormProtocol.BANK_HEADER, 2, run.get(position), antenna, b.getOrDefault(StormProtocol.IR_RF_MODE, 244),
                    b.getOrDefault(StormProtocol.IR_POWER, 3000)));
        }
        if (fails) {
            run = null;
            end(10);
            return;
        }
        if (hot) {
            run = null;
            summary(101);
            end(0);
            return;
        }
        if (antenna == brokenAntenna) {
            summary(5);
        } else {
            String epc = tags.get(antenna);
            if (epc != null && (reports & StormProtocol.REPORT_EPC) != 0) {
                byte[] e = HexFormat.of().parseHex(epc);
                reply(new byte[]{StormProtocol.TAG, 0, StormProtocol.EPC, (byte) e.length}, e, field(StormProtocol.RSSI, -4752, 2));
            }
            summary(4);
        }
        roundEnds = System.currentTimeMillis() + 5;
        if (++position >= run.size()) {
            position = 0;
            if (!forever) {
                run = null;
                end(0);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        FakeTsl m = new FakeTsl(4);
        m.tags.put(1, "300833B2DDD9014000000001");
        m.tags.put(3, "300833B2DDD9014000000003");
        m.missingAntennas.add(4);
        m.serve(Integer.parseInt(args[0]));
    }
}
