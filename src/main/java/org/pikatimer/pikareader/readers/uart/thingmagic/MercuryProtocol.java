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
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.IntStream;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;

/**
 * The serial protocol of ThingMagic (now Novanta / Jadak) modules, worked out
 * from the MercuryAPI C source (version 1.37.4.8).
 *
 * To the module: FF, length of the data, opcode, data, CRC. From the module:
 * FF, length of the data, opcode, 16-bit status, data, CRC. Everything is
 * big-endian.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
final class MercuryProtocol {

    static final int HEADER = 0xFF;

    // Opcodes
    static final int VERSION = 0x03;
    static final int BOOT_FIRMWARE = 0x04;
    static final int SET_BAUD = 0x06;
    static final int READ_MULTIPLE = 0x22;
    static final int MULTI_PROTOCOL_OP = 0x2F;
    static final int GET_ANTENNAS = 0x61;
    static final int GET_READ_POWER = 0x62;
    static final int GET_REGION = 0x67;
    static final int GET_REGIONS = 0x71;
    static final int SET_ANTENNAS = 0x91;
    static final int SET_READ_POWER = 0x92;
    static final int SET_PROTOCOL = 0x93;
    static final int SET_REGION = 0x97;
    static final int SET_READER_OPTION = 0x9A;
    static final int SET_PROTOCOL_PARAM = 0x9B;

    static final int GEN2 = 0x05;

    // Gen2 parameters (SET_PROTOCOL_PARAM)
    static final int G2_SESSION = 0x00;
    static final int G2_TARGET = 0x01;
    static final int G2_TAG_ENCODING = 0x02;
    static final int G2_LINK_FREQUENCY = 0x10;
    static final int G2_TARI = 0x11;
    static final int G2_Q = 0x12;
    static final int G2_INITIAL_Q = 0x16;
    static final int G2_RF_MODE = 0x18;

    // Reader options (SET_READER_OPTION)
    static final int OPTION_READ_FILTER = 0x0C;

    // What a read command asks for
    private static final int OPTION_METADATA = 0x10;
    private static final int OPTION_MULTI_SELECT = 0x88;
    private static final int SEARCH_ANTENNA_LIST = 0x0003;
    private static final int SEARCH_STREAMING = 0x0008;
    private static final int SEARCH_LARGE_POPULATION = 0x0010;
    private static final int SEARCH_STATS = 0x0100;
    private static final int SEARCH_OFF_TIME = 0x0400;

    // Tag metadata, in the order it is sent
    static final int META_READ_COUNT = 0x0001;
    static final int META_RSSI = 0x0002;
    static final int META_ANTENNA = 0x0004;
    static final int META_FREQUENCY = 0x0008;
    static final int META_TIMESTAMP = 0x0010;
    static final int META_PHASE = 0x0020;
    static final int META_PROTOCOL = 0x0040;
    static final int META_DATA = 0x0080;
    static final int META_GPIO = 0x0100;

    private static final int METADATA = META_READ_COUNT | META_RSSI | META_ANTENNA | META_TIMESTAMP | META_PROTOCOL;

    // Statistics that can be streamed with the reads
    static final int STATS_TEMPERATURE = 0x0100;
    static final int STATS_ANTENNA = 0x0200;
    static final int STATS_CONNECTED_ANTENNAS = 0x0800;
    // The API always asks for the first two
    private static final int STATS = STATS_TEMPERATURE | STATS_ANTENNA | STATS_CONNECTED_ANTENNAS;

    // Status codes
    static final int S_OK = 0;
    static final int S_POWER_TOO_HIGH = 0x0103;
    static final int S_NO_TAGS = 0x0400;
    static final int S_NO_ANTENNA = 0x0503;
    static final int S_TOO_HOT = 0x0504;
    static final int S_HIGH_RETURN_LOSS = 0x0505;
    static final int S_BAD_ANTENNA_CONFIG = 0x0507;
    static final int S_BUFFER_FULL = 0x0601;

    /** The regions, by the names MercuryAPI uses (TMR_REGION_...). */
    static final Map<String, Integer> REGIONS;

    static {
        Map<String, Integer> r = new LinkedHashMap<>();
        String[] names = {"NA", "EU", "KR", "IN", "JP", "PRC", "EU2", "EU3", "KR2", "PRC2", "AU", "NZ", "NA2", "NA3", "IS", "MY",
            "ID", "PH", "TW", "MO", "RU", "SG", "JP2", "JP3", "VN", "TH", "AR", "HK", "BD", "EU4"};
        for (int i = 0; i < names.length; i++) {
            r.put(names[i], i + 1);
        }
        r.put("IS2", 32);
        r.put("NA4", 33);
        r.put("OPEN", 255);
        REGIONS = Collections.unmodifiableMap(r);
    }

    private MercuryProtocol() {
    }

    static String error(int status) {
        return switch (status) {
            case 0x0100 ->
                "wrong command length";
            case 0x0101 ->
                "unknown command";
            case S_POWER_TOO_HIGH ->
                "power too high";
            case 0x0105 ->
                "invalid parameter";
            case 0x0109 ->
                "not supported by this module";
            case 0x010B ->
                "region not supported by this module";
            case S_NO_ANTENNA ->
                "antenna not connected";
            case S_TOO_HOT ->
                "the module is too hot";
            case S_HIGH_RETURN_LOSS ->
                "high return loss, check the antenna and cable";
            case S_BAD_ANTENNA_CONFIG ->
                "invalid antenna configuration";
            case S_BUFFER_FULL ->
                "the module's tag buffer is full";
            case 0x0509 ->
                "input voltage out of range";
            default ->
                "error";
        } + String.format(" (0x%04X)", status);
    }

    /**
     * Not the usual CRC-16/CCITT, although it has the same polynomial and
     * start value: the data goes in at the low end.
     */
    static int crc(byte[] b, int from, int to) {
        int crc = 0xFFFF;
        for (int i = from; i < to; i++) {
            for (int bit = 7; bit >= 0; bit--) {
                boolean top = (crc & 0x8000) != 0;
                crc = (crc << 1 | b[i] >> bit & 1) & 0xFFFF;
                if (top) {
                    crc ^= 0x1021;
                }
            }
        }
        return crc;
    }

    /** A command for the module. */
    static byte[] command(int opcode, int... data) {
        byte[] f = new byte[data.length + 5];
        f[0] = (byte) HEADER;
        f[1] = (byte) data.length;
        f[2] = (byte) opcode;
        for (int i = 0; i < data.length; i++) {
            f[3 + i] = (byte) data[i];
        }
        int crc = crc(f, 1, f.length - 2);
        f[f.length - 2] = (byte) (crc >> 8);
        f[f.length - 1] = (byte) crc;
        return f;
    }

    /** The ways to ask for reads, from the newest on. */
    enum StartForm {
        /** What MercuryAPI 1.37.4 sends, with the statistics */
        WITH_STATS,
        /** The same without them */
        NO_STATS,
        /** What older versions sent */
        OLD
    }

    /**
     * Start reading Gen2 tags on the antenna list until told to stop.
     *
     * @param onTimeMs the length of a search cycle
     */
    static byte[] startCommand(int onTimeMs, StartForm form) {
        int flags = SEARCH_ANTENNA_LIST | SEARCH_STREAMING | SEARCH_LARGE_POPULATION;
        if (form != StartForm.OLD) {
            flags |= SEARCH_OFF_TIME;
        }
        if (form == StartForm.WITH_STATS) {
            flags |= SEARCH_STATS;
        }
        ByteArrayOutputStream read = new ByteArrayOutputStream();
        if (form != StartForm.OLD) {
            read.write(OPTION_MULTI_SELECT);
        }
        read.write(OPTION_METADATA);
        u16(read, flags);
        u16(read, onTimeMs);
        if (form != StartForm.OLD) {
            u16(read, 0); // no pause between the cycles
        }
        u16(read, METADATA);
        if (form == StartForm.WITH_STATS) {
            u16(read, STATS);
        }

        // Timeout 0, option 1 (continuous), the read command, no extra
        // search flags, the protocol, and the read command's length without
        // its opcode
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.writeBytes(new byte[]{0, 0, 1, READ_MULTIPLE, 0, 0, GEN2, (byte) read.size(), READ_MULTIPLE});
        all.writeBytes(read.toByteArray());
        byte[] data = all.toByteArray();
        return command(MULTI_PROTOCOL_OP, IntStream.range(0, data.length).map(i -> data[i] & 0xFF).toArray());
    }

    private static void u16(ByteArrayOutputStream o, int v) {
        o.write(v >> 8);
        o.write(v);
    }

    static byte[] stopCommand() {
        return command(MULTI_PROTOCOL_OP, 0, 0, 2);
    }

    static final class Decoder extends FrameDecoder {

        @Override
        protected int frameLength(byte[] b, int off, int available) {
            if ((b[off] & 0xFF) != HEADER) {
                return NOT_A_FRAME;
            }
            return available < 2 ? NEED_MORE : (b[off + 1] & 0xFF) + 7;
        }

        @Override
        protected boolean isValid(byte[] f) {
            return crc(f, 1, f.length - 2) == ((f[f.length - 2] & 0xFF) << 8 | f[f.length - 1] & 0xFF);
        }
    }

    /** A frame from the module. */
    record Reply(int opcode, int status, byte[] data) {

        static Reply of(byte[] f) {
            return new Reply(f[2] & 0xFF, (f[3] & 0xFF) << 8 | f[4] & 0xFF, Arrays.copyOfRange(f, 5, f.length - 2));
        }

        int u8(int i) {
            return data[i] & 0xFF;
        }

        int u16(int i) {
            return u8(i) << 8 | u8(i + 1);
        }

        int s16(int i) {
            return (short) u16(i);
        }

        long u32(int i) {
            return (long) u16(i) << 16 | u16(i + 2);
        }
    }

    /**
     * What a module streams while reading (opcode READ_MULTIPLE, status OK).
     */
    sealed interface Streamed permits TagReport, Stats, Other {
    }

    /**
     * @param antenna the antenna byte as sent: the M6e family puts the transmit
     * port in the high four bits and the receive port in the low ones
     * @param rssi in dBm
     */
    record TagReport(byte[] epc, int antenna, int rssi) implements Streamed {
    }

    /**
     * @param connected the ports with an antenna (true) or without
     */
    record Stats(Map<Integer, Boolean> connected, Integer temperature) implements Streamed {
    }

    /** The end of a search cycle, or something we don't use. */
    record Other() implements Streamed {
    }

    /**
     * @throws IndexOutOfBoundsException if the frame is too short for what it
     * says it holds
     */
    static Streamed parseStreamed(Reply r) {
        byte[] d = r.data();
        // The multi-select byte comes back if it was sent
        int i = d.length > 0 && r.u8(0) == OPTION_MULTI_SELECT ? 1 : 0;
        // Then the option, search flags (2), and a type. Tag reports have
        // the metadata flags (2) before the type; statistics don't.
        if (d.length < i + 4) {
            return new Other();
        }
        if ((r.u8(i) & OPTION_METADATA) != 0) {
            return d.length > i + 5 && r.u8(i + 5) == 1 ? parseTag(r, r.u16(i + 3), i + 6) : new Other();
        }
        return r.u8(i + 3) == 2 ? parseStats(r, i + 4) : new Other();
    }

    private static Streamed parseTag(Reply r, int flags, int i) {
        int rssi = -100;
        int antenna = 0;
        int protocol = GEN2;
        if ((flags & META_READ_COUNT) != 0) {
            i++;
        }
        if ((flags & META_RSSI) != 0) {
            rssi = r.data()[i++];
        }
        if ((flags & META_ANTENNA) != 0) {
            antenna = r.u8(i++);
        }
        if ((flags & META_FREQUENCY) != 0) {
            i += 3;
        }
        if ((flags & META_TIMESTAMP) != 0) {
            i += 4;
        }
        if ((flags & META_PHASE) != 0) {
            i += 2;
        }
        if ((flags & META_PROTOCOL) != 0) {
            protocol = r.u8(i++);
        }
        if ((flags & META_DATA) != 0) {
            i += 2 + (r.u16(i) + 7) / 8;
        }
        if ((flags & META_GPIO) != 0) {
            i++;
        }
        if (protocol != GEN2) {
            return new Other();
        }
        // The length is in bits, and covers the PC word, the EPC and its CRC
        int length = (r.u16(i) + 7) / 8;
        i += 2;
        int end = i + length - 2;
        int pc = r.u8(i);
        i += 2;
        if ((pc & 0x02) != 0) { // an extended PC word follows
            boolean second = (r.u8(i) & 0x80) != 0;
            i += second ? 4 : 2;
        }
        if (end > r.data().length || end < i) {
            throw new IndexOutOfBoundsException("tag report too short");
        }
        return new TagReport(Arrays.copyOfRange(r.data(), i, end), antenna, rssi);
    }

    /**
     * All flags, then a list of flag, length and value. The flags have 7 bits
     * to a byte; the top bit says another byte follows.
     */
    private static Stats parseStats(Reply r, int i) {
        while ((r.u8(i++) & 0x80) != 0) {
            // The list has each flag too
        }
        Map<Integer, Boolean> connected = new LinkedHashMap<>();
        Integer temperature = null;
        while (i < r.data().length) {
            int flag = 0;
            int b;
            do {
                b = r.u8(i++);
                flag = flag << 7 | b & 0x7F;
            } while ((b & 0x80) != 0);
            int length = r.u8(i++);
            if (flag == STATS_CONNECTED_ANTENNAS) {
                for (int j = 0; j + 1 < length; j += 2) {
                    connected.put(r.u8(i + j), r.u8(i + j + 1) == 1);
                }
            } else if (flag == STATS_TEMPERATURE && length > 0) {
                temperature = (int) r.data()[i];
            }
            i += length;
        }
        return new Stats(connected, temperature);
    }
}
