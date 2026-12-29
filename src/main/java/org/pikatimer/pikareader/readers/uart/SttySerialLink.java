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

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A serial port without any native code: the device is opened as a file and
 * the operating system's stty command sets it to raw 8N1.
 *
 * "min 0 time 1" makes a read return after 100 ms if nothing arrives, which
 * Java reports as the end of the file. The device is opened before stty runs
 * because macOS forgets the settings when the last user closes the port. Use
 * the /dev/cu.* name there: opening /dev/tty.* waits for a modem's carrier.
 *
 * It uses RandomAccessFile and not a FileChannel, whose position lock would
 * hold up a write until the current read returns.
 *
 * Java can't open the port with O_NOCTTY. If java was started as a session
 * leader (such as directly by systemd), the port becomes its controlling
 * terminal, and unplugging a USB serial adapter sends it a SIGHUP, which
 * stops PikaReader. The Pi's own UARTs never hang up.
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
public final class SttySerialLink implements SerialLink {

    private static final Logger logger = LoggerFactory.getLogger(SttySerialLink.class);

    // An idle read takes about 100 ms. Reads that come back empty faster than
    // this mean the port is gone (e.g. a USB adapter was unplugged).
    private static final long HUNG_UP_READ_MS = 20;
    private static final int HUNG_UP_READS = 20;

    private static final long STTY_TIMEOUT_S = 5;

    private final String device;
    private final RandomAccessFile file;
    private int fastEmptyReads = 0;

    private SttySerialLink(String device, RandomAccessFile file) {
        this.device = device;
        this.file = file;
    }

    public static SerialLink open(String device, int baud) throws IOException {
        Path path = Path.of(device);
        // Opening with "rw" would create a missing file, so check first
        if (!Files.exists(path)) {
            throw new IOException(device + " doesn't exist. Is the UART turned on in config.txt, or the USB adapter plugged in?");
        }
        if (Files.isRegularFile(path) || Files.isDirectory(path)) {
            throw new IOException(device + " isn't a serial port");
        }
        if (!Files.isReadable(path) || !Files.isWritable(path)) {
            throw new IOException("No permission to use " + device + ". Add the user PikaReader runs as to the dialout group.");
        }

        SttySerialLink link = new SttySerialLink(device, new RandomAccessFile(device, "rw"));
        try {
            link.setBaud(baud);
        } catch (IOException | RuntimeException ex) {
            link.close();
            throw ex;
        }
        return link;
    }

    @Override
    public void setBaud(int baud) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(Files.isExecutable(Path.of("/bin/stty")) ? "/bin/stty" : "stty");
        command.add(isMac() ? "-f" : "-F");
        command.add(device);
        command.add(Integer.toString(baud));
        // raw also turns off XON/XOFF and BREAK signals. It changes min and
        // time, so they come after it.
        command.addAll(List.of("raw", "-echo", "cs8", "-parenb", "-cstopb", "-crtscts", "clocal", "cread", "-hupcl", "min", "0", "time", "1"));
        logger.debug("Running {}", command);

        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            p.getOutputStream().close();
            // stty only writes a line or two, which fits in the pipe
            if (!p.waitFor(STTY_TIMEOUT_S, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("stty didn't finish setting up " + device);
            }
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (p.exitValue() != 0) {
                throw new IOException("Unable to set " + device + " to " + baud + " baud: " + output);
            }
        } catch (InterruptedException ex) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while setting up " + device, ex);
        }
    }

    private static boolean isMac() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    @Override
    public int read(byte[] buffer) throws IOException {
        long started = System.nanoTime();
        int n = file.read(buffer);
        if (n > 0) {
            fastEmptyReads = 0;
            return n;
        }
        if (System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(HUNG_UP_READ_MS)) {
            if (++fastEmptyReads >= HUNG_UP_READS) {
                throw new IOException(device + " was unplugged or closed");
            }
        } else {
            fastEmptyReads = 0;
        }
        return 0;
    }

    @Override
    public void write(byte[] data) throws IOException {
        file.write(data);
    }

    @Override
    public void close() {
        try {
            file.close();
        } catch (IOException ex) {
            logger.debug("Error closing {}", device, ex);
        }
    }
}
