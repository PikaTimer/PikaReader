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

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.pikatimer.pikareader.readers.profiles.ProfileManager;
import org.pikatimer.pikareader.tags.TagRead;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs a driver against a fake module, with short waits.
 */
public abstract class UartReaderTestBase {

    protected static final UartReader.Timing FAST = new UartReader.Timing(50, 40, 1500, 100, 200, 150);

    protected final List<TagRead> reads = new CopyOnWriteArrayList<>();
    protected UartReader reader;

    @BeforeEach
    void chooseProfile() {
        ProfileManager.getInstance().assignSessions(List.of(1, 2)); // reader 1 gets session 2
        profile("finish_mats");
    }

    @AfterEach
    void stopReader() throws InterruptedException {
        if (reader != null) {
            reader.shutDown();
        }
    }

    protected static void profile(String id) {
        ProfileManager.getInstance().setCurrent(ProfileManager.getInstance().find(id).orElseThrow());
    }

    protected static JSONObject config(String type) {
        return new JSONObject().put("Index", 1).put("Type", type).put("Device", "/dev/ttyFake").put("Power Level", "High");
    }

    /** Set up a reader and wait for it to connect. */
    protected void connect(UartReader r, FakeModule module, JSONObject config) {
        begin(r, module, config);
        waitFor("connect", r::isConnected);
    }

    protected void begin(UartReader r, FakeModule module, JSONObject config) {
        reader = r;
        r.init(config, module, reads::add, FAST);
        r.startThread();
    }

    protected static void waitFor(String what, BooleanSupplier done) {
        long deadline = System.currentTimeMillis() + 15000;
        while (!done.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail("Timed out waiting for: " + what);
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException ex) {
                fail("interrupted");
            }
        }
    }

    protected boolean read(String epc, int antenna) {
        return reads.stream().anyMatch(r -> r.getEPC().equals(epc) && r.getReaderAntenna() == antenna);
    }

    protected void waitForRead(String epc, int antenna) {
        waitFor("a read of " + epc + " on antenna " + antenna, () -> read(epc, antenna));
    }

    protected void waitForAntenna(int port, String status) {
        waitFor("antenna " + port + " to be " + status + ", not " + reader.getAntennaStatus(),
                () -> status.equals(reader.getAntennaStatus().get(port)));
    }
}
