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

import java.io.Closeable;
import java.io.IOException;

/**
 * An open serial port. Only the reader's own thread uses it, so
 * implementations don't need to be thread safe.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
public interface SerialLink extends Closeable {

    /**
     * Read whatever has arrived, waiting a short while (about 100 ms) for the
     * first byte.
     *
     * @return the number of bytes read, 0 if nothing arrived
     * @throws IOException if the port is gone
     */
    int read(byte[] buffer) throws IOException;

    void write(byte[] data) throws IOException;

    /** Change the speed of this end of the link. */
    void setBaud(int baud) throws IOException;

    @Override
    void close();

    /** Opens a port. The tests use one that returns a fake module. */
    @FunctionalInterface
    interface Opener {

        SerialLink open(String device, int baud) throws IOException;
    }
}
