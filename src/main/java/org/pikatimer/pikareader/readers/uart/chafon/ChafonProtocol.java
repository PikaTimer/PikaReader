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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;

/**
 * Chafon's module protocol ("UHF RFID Reader Series User Manual" v2.20 and
 * "E710 Series User Manual" v2.15), also known as UHFReader288.
 *
 * To the module: length, address, command, data, CRC. From the module:
 * length, address, command, status, data, CRC. The length doesn't count
 * itself, and the CRC is sent low byte first. There is no start byte, so
 * finding the frames relies on the CRC.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
final class ChafonProtocol {

    /** Every module answers to it, whatever its own address is. */
    static final int BROADCAST = 0xFF;

    // Commands
    static final int INVENTORY = 0x01;
    static final int READER_INFO = 0x21;
    static final int SET_BAUD = 0x28;
    static final int SET_POWER = 0x2F;
    static final int STOP_FAST_INVENTORY = 0x51;
    static final int ANTENNA_CHECK = 0x66;
    static final int RETURN_LOSS_LIMIT = 0x6E;
    static final int SET_WORK_MODE = 0x76;
    static final int GET_WORK_MODE = 0x77;
    static final int PROFILE = 0x7F;
    static final int RETURN_LOSS = 0x91;
    static final int STOP_INVENTORY = 0x93;
    static final int GET_POWERS = 0x94;

    /** SET_BAUD's number for 115200 */
    static final int BAUD_115200 = 6;

    /** Set in a power or profile value to not save it in the module. */
    static final int POWER_NOT_SAVED = 0x80;
    static final int PROFILE_SET_NOT_SAVED = 0xC0;
    static final int MAX_PROFILE = 0x3F;

    // Status codes
    static final int S_OK = 0x00;
    static final int S_DONE = 0x01;
    static final int S_TIME_UP = 0x02;
    static final int S_MORE = 0x03;
    static final int S_MEMORY_FULL = 0x04;
    static final int S_STATISTICS = 0x26;
    static final int S_ANTENNA_ERROR = 0xF8;
    static final int S_COMMAND_FAILED = 0xF9;
    static final int S_NO_TAGS = 0xFB;
    static final int S_WRONG_LENGTH = 0xFD;
    static final int S_ILLEGAL = 0xFE;
    static final int S_PARAMETER = 0xFF;

    private ChafonProtocol() {
    }

    static String error(int status) {
        return switch (status) {
            case S_ANTENNA_ERROR ->
                "antenna error";
            case S_COMMAND_FAILED ->
                "command failed";
            case S_WRONG_LENGTH ->
                "wrong command length";
            case S_ILLEGAL ->
                "unknown command or checksum error";
            case S_PARAMETER ->
                "parameter error";
            default ->
                "error";
        } + String.format(" (0x%02X)", status);
    }

    static int crc(byte[] b, int length) {
        int crc = 0xFFFF;
        for (int i = 0; i < length; i++) {
            crc ^= b[i] & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 1) != 0 ? crc >> 1 ^ 0x8408 : crc >> 1;
            }
        }
        return crc;
    }

    /** A command for the module. */
    static byte[] command(int address, int command, int... data) {
        byte[] f = new byte[data.length + 5];
        f[0] = (byte) (f.length - 1);
        f[1] = (byte) address;
        f[2] = (byte) command;
        for (int i = 0; i < data.length; i++) {
            f[3 + i] = (byte) data[i];
        }
        int crc = crc(f, f.length - 2);
        f[f.length - 2] = (byte) crc;
        f[f.length - 1] = (byte) (crc >> 8);
        return f;
    }

    static final class Decoder extends FrameDecoder {

        // address, command, status and CRC
        private static final int MIN_LENGTH = 5;

        @Override
        protected int frameLength(byte[] b, int off, int available) {
            int length = b[off] & 0xFF;
            return length < MIN_LENGTH ? NOT_A_FRAME : length + 1;
        }

        @Override
        protected boolean isValid(byte[] f) {
            return crc(f, f.length) == 0;
        }
    }

    /** A frame from the module. */
    record Reply(int address, int command, int status, byte[] data) {

        static Reply of(byte[] f) {
            return new Reply(f[1] & 0xFF, f[2] & 0xFF, f[3] & 0xFF, Arrays.copyOfRange(f, 4, f.length - 2));
        }

        int u8(int i) {
            return data[i] & 0xFF;
        }
    }

    /**
     * @param rssi the byte as sent; the manual doesn't give its unit
     */
    record Tag(byte[] epc, int rssi) {
    }

    /**
     * The tags in an inventory reply: the antenna, how many tags there are,
     * then for each its length, EPC and RSSI.
     */
    static List<Tag> tags(Reply r) {
        List<Tag> tags = new ArrayList<>();
        byte[] d = r.data();
        if (d.length < 2) {
            return tags;
        }
        int count = r.u8(1);
        int i = 2;
        while (tags.size() < count && i < d.length) {
            int flags = r.u8(i++);
            int length = flags & 0x3F;
            if (i + length + 1 > d.length) {
                break;
            }
            tags.add(new Tag(Arrays.copyOfRange(d, i, i + length), r.u8(i + length)));
            // phase (4 bytes) and frequency (3) may follow
            i += length + 1 + ((flags & 0x40) != 0 ? 7 : 0);
        }
        return tags;
    }

    /**
     * What READER_INFO says.
     *
     * @param band the frequency band number
     * @param minChannel the first and last channel numbers in the band
     */
    record Info(int address, String firmware, int type, int band, int minChannel, int maxChannel, boolean antennaCheck) {

        static Info of(Reply r) {
            int max = r.u8(4);
            int min = r.u8(5);
            return new Info(r.address(), r.u8(0) + "." + r.u8(1), r.u8(2), (max & 0xC0) >> 4 | min >> 6, min & 0x3F, max & 0x3F,
                    r.data().length > 11 && r.u8(11) == 1);
        }

        String bandName() {
            return switch (band) {
                case 1 ->
                    "China 920 MHz";
                case 2 ->
                    "US";
                case 3 ->
                    "Korea";
                case 4 ->
                    "EU";
                case 6 ->
                    "Ukraine";
                case 7 ->
                    "Peru";
                case 8 ->
                    "China 840 MHz";
                case 9 ->
                    "EU3";
                case 10 ->
                    "Taiwan";
                case 12 ->
                    "US3";
                default ->
                    "number " + band;
            };
        }

        /** The band's region family, or null if none fits. */
        String regionFamily() {
            return switch (band) {
                case 2, 12 ->
                    "fcc";
                case 4, 9 ->
                    "etsi_lb";
                case 1, 3, 7, 8, 10 ->
                    "global_other";
                default -> // Ukraine is 868.0 to 868.6 MHz, outside the EU band
                    null;
            };
        }

        /** The middle channel in kHz, or null for an unknown band. */
        Integer middleKhz() {
            int n = (minChannel + maxChannel) / 2;
            return switch (band) {
                case 1 ->
                    920125 + n * 250;
                case 2 ->
                    902750 + n * 500;
                case 3 ->
                    917100 + n * 200;
                case 4 ->
                    865100 + n * 200;
                case 6 ->
                    868000 + n * 100;
                case 7 ->
                    916200 + n * 900;
                case 8 ->
                    840125 + n * 250;
                case 9 ->
                    865700 + n * 600;
                case 10 ->
                    922250 + n * 500;
                case 12 ->
                    902000 + n * 500;
                default ->
                    null;
            };
        }
    }
}
