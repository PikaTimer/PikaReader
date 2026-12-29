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

import java.util.Arrays;

/**
 * Finds the frames in a stream of bytes. Frames may arrive in pieces, several
 * at a time, or after garbage (such as the tail of a frame that was being
 * sent when the port was opened).
 *
 * After a bad checksum only one byte is skipped, since the "frame" may have
 * started in the middle of a real one.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
public abstract class FrameDecoder {

    /** frameLength(): more bytes are needed to tell */
    protected static final int NEED_MORE = 0;
    /** frameLength(): no frame starts here */
    protected static final int NOT_A_FRAME = -1;

    private byte[] buffer = new byte[8192];
    private int start = 0;
    private int end = 0;
    private long skipped = 0;

    /**
     * @param off where the frame would start in b
     * @param available how many bytes there are from off, at least 1
     * @return the length of the whole frame with its checksum, NEED_MORE or
     * NOT_A_FRAME
     */
    protected abstract int frameLength(byte[] b, int off, int available);

    /** Check a whole frame's checksum. */
    protected abstract boolean isValid(byte[] frame);

    public final void add(byte[] data, int length) {
        if (end + length > buffer.length) {
            int pending = end - start;
            if (pending + length > buffer.length) {
                buffer = Arrays.copyOfRange(buffer, start, start + Math.max(buffer.length * 2, pending + length));
            } else {
                System.arraycopy(buffer, start, buffer, 0, pending);
            }
            start = 0;
            end = pending;
        }
        System.arraycopy(data, 0, buffer, end, length);
        end += length;
    }

    /**
     * @return the next whole frame, or null until more bytes arrive
     */
    public final byte[] next() {
        while (start < end) {
            int available = end - start;
            int length = frameLength(buffer, start, available);
            if (length == NEED_MORE || length > available) {
                return null;
            }
            if (length > 0) {
                byte[] frame = Arrays.copyOfRange(buffer, start, start + length);
                if (isValid(frame)) {
                    start += length;
                    return frame;
                }
            }
            start++;
            skipped++;
        }
        return null;
    }

    /**
     * The line has gone quiet, so a partial frame won't be finished: it was
     * garbage that looked like the start of one. Look for a whole frame in
     * what is left of it.
     *
     * @return the next whole frame, or null if there is none. The buffer is
     * then empty.
     */
    public final byte[] nextAfterIdle() {
        while (start < end) {
            byte[] frame = next();
            if (frame != null) {
                return frame;
            }
            if (start < end) {
                start++;
                skipped++;
            }
        }
        return null;
    }

    public final void clear() {
        start = 0;
        end = 0;
    }

    /** How many bytes have been thrown away since the start. */
    public final long getSkipped() {
        return skipped;
    }
}
