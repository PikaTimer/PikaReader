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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;

/**
 * TSL's STORM protocol in its binary form ("STORM Protocol for TSL 3N1X
 * Modules", v1.8.0).
 *
 * A frame is 0x01, a 16-bit length (from the 0x01 up to the checksum), a
 * command letter (commands only), parameters as token / length / value, and
 * a Fletcher-16 checksum. Everything is big-endian.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
final class StormProtocol {

    static final int SOH = 0x01;
    /** Sent on its own, it stops whatever the module is doing. */
    static final byte[] ABORT = {0x04};

    private static final int HEADER = 3;
    private static final int MAX_LENGTH = 510;

    // Commands
    static final char MODULE_INFO = 'a';
    static final char BANK = 'd';
    static final char INVENTORY = 'p';

    // Parameters of BANK
    static final int BA_BANK = 0x20;
    static final int BA_RESET = 0x22;
    static final int BA_GO = 0x23;
    static final int BA_SEQUENCE = 0x25;
    static final int BA_REPEAT = 0x26;
    static final int BA_STOP_ROUNDS = 0x28;
    static final int BA_STOP_TAGS = 0x29;
    static final int BA_STOP_MS = 0x2A;
    static final int BA_GO_SEQUENCE = 0x2B;

    // Parameters of INVENTORY
    static final int IR_BANK = 0x20;
    static final int IR_INITIAL_Q = 0x22;
    static final int IR_MAX_Q = 0x23;
    static final int IR_MIN_Q = 0x24;
    static final int IR_MIN_Q_CYCLES = 0x25;
    static final int IR_FIXED_Q = 0x26;
    static final int IR_SESSION = 0x29;
    static final int IR_SELECT = 0x2A;
    static final int IR_TARGET = 0x2B;
    static final int IR_MAX_QUERIES = 0x2E;
    static final int IR_DUAL_TARGET = 0x2F;
    static final int IR_ANTENNA = 0x30;
    static final int IR_RF_MODE = 0x31;
    static final int IR_POWER = 0x32;
    static final int IR_REPORTS = 0x34;
    static final int IR_STOP_TAGS = 0x35;
    static final int IR_STOP_ROUNDS = 0x36;
    static final int IR_STOP_MS = 0x37;

    // IR_REPORTS bits
    static final int REPORT_EPC = 0x0001;
    static final int REPORT_RSSI = 0x0040;
    static final int REPORT_BANK_HEADER = 0x0400;
    static final int REPORT_SUMMARY = 0x1000;

    // Response tokens
    static final int ANTENNA_COUNT = 0x40;
    static final int END = 0x46;
    static final int EPC = 0x47;
    static final int MESSAGE = 0x4B;
    static final int FIRMWARE = 0x4C;
    static final int SERIAL = 0x4E;
    static final int MODULE_TYPE = 0x4F;
    static final int RSSI = 0x55;
    static final int REGION = 0x56;
    static final int SUMMARY = 0x5A;
    static final int TAG = 0x5C;
    static final int BANK_HEADER = 0x60;
    static final int SEQUENCE_SUMMARY = 0x61;
    static final int REGION_MAX_POWER = 0x63;

    // Error codes (END)
    static final int OK = 0;
    static final int E_PARAMETER = 6;
    static final int E_NOT_PERMITTED = 8;
    static final int E_NO_REGION = 9;
    static final int E_RF_START = 10;

    // Why an inventory stopped (SUMMARY)
    static final int STOP_RF_ERROR = 5;
    static final int STOP_DEVICE_ERROR = 7;
    static final int STOP_TOO_HOT = 101;
    static final int STOP_RF_PACKET = 102;
    static final int STOP_RF_NO_RESPONSE = 104;

    private StormProtocol() {
    }

    static String error(int code) {
        return switch (code) {
            case 0 ->
                "OK";
            case 1 ->
                "timeout";
            case 3 ->
                "wrong command length";
            case 4 ->
                "checksum error";
            case 5 ->
                "unknown command";
            case E_PARAMETER ->
                "parameter error";
            case 7 ->
                "missing parameter";
            case E_NOT_PERMITTED ->
                "not permitted";
            case E_NO_REGION ->
                "no regulatory region set";
            case E_RF_START ->
                "unable to transmit, usually because of a missing or badly matched antenna";
            case 11 ->
                "the module's RF chip needs a firmware update";
            default ->
                "error " + code;
        } + " (EC " + code + ")";
    }

    /** Fletcher-16, high byte first. */
    static int checksum(byte[] b, int length) {
        int c0 = 0;
        int c1 = 0;
        for (int i = 0; i < length; i++) {
            c0 = (c0 + (b[i] & 0xFF)) % 255;
            c1 = (c1 + c0) % 255;
        }
        return (c1 << 8) | c0;
    }

    /** Builds a command. */
    static final class Command {

        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Command(char command) {
            out.write(command);
        }

        /** A number in the fewest bytes that hold it. */
        Command number(int token, long value) {
            int length = value > 0xFFFFFF ? 4 : value > 0xFFFF ? 3 : value > 0xFF ? 2 : 1;
            out.write(token);
            out.write(length);
            for (int i = length - 1; i >= 0; i--) {
                out.write((int) (value >> (8 * i)) & 0xFF);
            }
            return this;
        }

        Command bytes(int token, byte[] value) {
            out.write(token);
            out.write(value.length);
            out.writeBytes(value);
            return this;
        }

        /** A parameter without a value. */
        Command flag(int token) {
            out.write(token);
            out.write(0);
            return this;
        }

        byte[] build() {
            return frame(out.toByteArray());
        }
    }

    /** Add the header and checksum. */
    static byte[] frame(byte[] body) {
        int length = HEADER + body.length;
        byte[] f = new byte[length + 2];
        f[0] = SOH;
        f[1] = (byte) (length >> 8);
        f[2] = (byte) length;
        System.arraycopy(body, 0, f, HEADER, body.length);
        int check = checksum(f, length);
        f[length] = (byte) (check >> 8);
        f[length + 1] = (byte) check;
        return f;
    }

    static final class Decoder extends FrameDecoder {

        @Override
        protected int frameLength(byte[] b, int off, int available) {
            if (b[off] != SOH) {
                return NOT_A_FRAME;
            }
            if (available < HEADER) {
                return NEED_MORE;
            }
            int length = (b[off + 1] & 0xFF) << 8 | b[off + 2] & 0xFF;
            return length <= HEADER || length > MAX_LENGTH ? NOT_A_FRAME : length + 2;
        }

        @Override
        protected boolean isValid(byte[] frame) {
            int length = frame.length - 2;
            return checksum(frame, length) == ((frame[length] & 0xFF) << 8 | frame[length + 1] & 0xFF);
        }
    }

    /** One token / length / value from a response. */
    record Field(int token, byte[] value) {

        long number() {
            long n = 0;
            for (byte b : value) {
                n = n << 8 | b & 0xFF;
            }
            return n;
        }

        /** The value as big-endian numbers of so many bytes each. */
        long[] array(int bytes) {
            long[] a = new long[value.length / bytes];
            for (int i = 0; i < a.length; i++) {
                for (int j = 0; j < bytes; j++) {
                    a[i] = a[i] << 8 | value[i * bytes + j] & 0xFF;
                }
            }
            return a;
        }

        String text() {
            return new String(value, StandardCharsets.UTF_8).strip();
        }
    }

    /** The fields of a response frame. */
    static List<Field> parse(byte[] frame) {
        List<Field> fields = new ArrayList<>();
        int end = frame.length - 2;
        int i = HEADER;
        while (i + 2 <= end) {
            int length = frame[i + 1] & 0xFF;
            if (i + 2 + length > end) {
                break;
            }
            byte[] value = new byte[length];
            System.arraycopy(frame, i + 2, value, 0, length);
            fields.add(new Field(frame[i] & 0xFF, value));
            i += 2 + length;
        }
        return fields;
    }
}
