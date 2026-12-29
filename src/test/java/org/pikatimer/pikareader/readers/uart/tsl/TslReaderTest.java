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

import java.util.HexFormat;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.pikatimer.pikareader.readers.uart.UartProfile;
import org.pikatimer.pikareader.readers.uart.UartReader;
import org.pikatimer.pikareader.readers.uart.UartReaderTestBase;
import org.pikatimer.pikareader.readers.profiles.ProfileManager;
import org.pikatimer.pikareader.readers.uart.tsl.StormProtocol.Command;
import org.pikatimer.pikareader.readers.uart.tsl.StormProtocol.Field;
import org.pikatimer.pikareader.tags.TagRead;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The expected bytes were made with TSL's own C library (SAPI 1.3.1), and its
 * parser reads the responses the same way.
 */
class TslReaderTest extends UartReaderTestBase {

    private static final String EPC_1 = "300833B2DDD9014000000001";
    private static final String EPC_3 = "300833B2DDD9014000000003";

    private static final String BANK_HEADER = "01000d60080001000201580bb89596";
    private static final String TAG = "0100175c00470c1234567800000000000000525502ed704de4";
    private static final String SUMMARY = "0100195a14000000070000000500000064000000040000001a3217";

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    /*
     * Protocol
     */
    @Test
    void encodesCommandsLikeTheVendor() {
        assertEquals("010004616d66", hex(new Command(StormProtocol.MODULE_INFO).build()));
        assertEquals("01000964200102220091b3", hex(new Command(StormProtocol.BANK).number(0x20, 2).flag(0x22).build()));
        assertEquals("0100156425030001032601012801002901002a01005e4d", hex(new Command(StormProtocol.BANK)
                .bytes(0x25, new byte[]{0, 1, 3}).number(0x26, 1).number(0x28, 0).number(0x29, 0).number(0x2A, 0).build()));
        assertEquals("010006642b00a196", hex(new Command(StormProtocol.BANK).flag(0x2B).build()));

        profile("finish_mats"); // 16 tags, so Q 4
        ProfileManager pm = ProfileManager.getInstance();
        UartProfile p = UartProfile.resolve(pm, pm.getCurrent(), new JSONObject(), 1, "tsl_storm", "fcc", "test");
        assertEquals("01003d7020010122010423010f2401002501022601002901022a01002b01002f01012e01103001023102015832020bb834021441350100360100370164c2e0",
                hex(TslReader.inventory(p, 1, 2, 344, 3000, 100)));
    }

    @Test
    void decodesResponses() {
        List<Field> bh = StormProtocol.parse(bytes(BANK_HEADER));
        assertArrayEquals(new long[]{1, 2, 344, 3000}, bh.getFirst().array(2));
        List<Field> tag = StormProtocol.parse(bytes(TAG));
        assertEquals(StormProtocol.TAG, tag.get(0).token());
        assertEquals("123456780000000000000052", hex(tag.get(1).value()));
        assertEquals(-4752, (short) tag.get(2).number());
        assertArrayEquals(new long[]{7, 5, 100, 4, 26}, StormProtocol.parse(bytes(SUMMARY)).getFirst().array(4));
    }

    @Test
    void findsFramesInAnyStream() {
        // Garbage with a false start (01 01), a frame, a damaged frame, a frame
        byte[] damaged = bytes(TAG);
        damaged[10] ^= 1;
        byte[] stream = bytes("ff040101" + BANK_HEADER + hex(damaged) + TAG);
        for (int chunk = 1; chunk <= stream.length; chunk++) {
            var decoder = new StormProtocol.Decoder();
            StringBuilder found = new StringBuilder();
            for (int i = 0; i < stream.length; i += chunk) {
                byte[] part = java.util.Arrays.copyOfRange(stream, i, Math.min(stream.length, i + chunk));
                decoder.add(part, part.length);
                byte[] f;
                while ((f = decoder.next()) != null) {
                    found.append(hex(f)).append(' ');
                }
            }
            byte[] f;
            while ((f = decoder.nextAfterIdle()) != null) {
                found.append(hex(f)).append(' ');
            }
            assertEquals(BANK_HEADER + " " + TAG + " ", found.toString(), "in pieces of " + chunk);
        }
    }

    @Test
    void knowsTheRegions() {
        assertEquals("fcc", TslReader.regionFamily(0));
        assertEquals("etsi_lb", TslReader.regionFamily(7));
        assertEquals("etsi_hb", TslReader.regionFamily(29));
        assertEquals("japan", TslReader.regionFamily(25));
        assertEquals("global_other", TslReader.regionFamily(16));
        assertNull(TslReader.regionFamily(200));
        assertNull(TslReader.regionFamily(null));
    }

    /*
     * With a module
     */
    private FakeTsl module(int ports) {
        FakeTsl m = new FakeTsl(ports);
        m.tags.put(1, EPC_1);
        if (ports > 2) {
            m.tags.put(3, EPC_3);
        }
        return m;
    }

    @Test
    void readsOnEveryAntennaAndStops() {
        FakeTsl m = module(4);
        connect(new TslReader(), m, config("TSL"));
        assertEquals("Connected", reader.getStatus());
        assertEquals(344, m.bank(2).get(StormProtocol.IR_RF_MODE));
        assertEquals(3, m.bank(2).get(StormProtocol.IR_ANTENNA));
        assertEquals(2, m.bank(2).get(StormProtocol.IR_SESSION));
        assertEquals(2950, m.bank(2).get(StormProtocol.IR_POWER), "limited to the region's maximum");

        reader.startReading();
        assertTrue(reader.isReading());
        assertEquals("Reading", reader.getStatus());
        waitForRead(EPC_1, 1);
        waitForRead(EPC_3, 3);
        assertFalse(read(EPC_1, 3) || read(EPC_3, 1), "antennas mixed up");
        assertTrue(m.log.contains("sequence 00010203"), m.log.toString());
        TagRead r = reads.getFirst();
        assertEquals(-47.52, r.getPeakRSSI());
        assertEquals(1, r.getReaderID());
        assertTrue(Math.abs(r.getEpochMilli() - System.currentTimeMillis()) < 5000);

        reader.stopReading();
        assertFalse(reader.isReading());
        assertFalse(m.isRunning());
        int count = reads.size();
        assertDoesNotThrow(() -> Thread.sleep(100));
        assertEquals(count, reads.size());
    }

    @Test
    void takesOverAModuleThatIsStillReading() {
        FakeTsl m = module(4);
        m.startReadingAlready();
        connect(new TslReader(), m, config("TSL"));
        assertTrue(m.log.contains("abort"));
        assertFalse(reader.isReading());
        assertTrue(reads.isEmpty(), "reads from before PikaReader connected");
    }

    @Test
    void onePortModuleNeedsNoSequence() {
        FakeTsl m = module(1);
        connect(new TslReader(), m, config("TSL"));
        assertEquals(java.util.Set.of(1), reader.getAntennaStatus().keySet());
        reader.startReading();
        waitFor("several reads", () -> reads.size() > 5);
        assertTrue(m.log.stream().noneMatch(s -> s.contains("sequence")), m.log.toString());
    }

    @Test
    void stepsThroughTheAntennasIfTheSequenceIsRejected() {
        FakeTsl m = module(4);
        m.acceptsSequence = false;
        connect(new TslReader(), m, config("TSL"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        waitForRead(EPC_3, 3);
        assertFalse(read(EPC_1, 3) || read(EPC_3, 1), "antennas mixed up");
        reader.stopReading();
        assertFalse(reader.isReading());
    }

    @Test
    void fallsBackToAModeTheModuleAccepts() {
        FakeTsl m = module(4);
        m.rejectedModes.addAll(List.of(344, 345));
        connect(new TslReader(), m, config("TSL"));
        assertEquals(241, m.bank(0).get(StormProtocol.IR_RF_MODE));
        assertTrue(reader.getProfileSettings().getString("readerMode").startsWith("241 "));
    }

    @Test
    void lowerBandUsesItsOwnModes() {
        FakeTsl m = module(4);
        m.region = 7;
        connect(new TslReader(), m, config("TSL"));
        assertEquals(241, m.bank(0).get(StormProtocol.IR_RF_MODE));
        assertEquals("etsi_lb", reader.getProfileSettings().getString("region"));
    }

    @Test
    void appliesAProfileChange() {
        FakeTsl m = module(4);
        connect(new TslReader(), m, config("TSL"));
        profile("start_side_panels");
        reader.applyProfile();
        assertEquals(244, m.bank(0).get(StormProtocol.IR_RF_MODE));
        assertEquals("start_side_panels", reader.getProfileSettings().getString("profile"));
    }

    @Test
    void profileOverridesWin() {
        FakeTsl m = module(4);
        JSONObject c = config("TSL");
        c.put("Antenna Config", new JSONObject().put("2", "Disabled"));
        c.put("Profiles", new JSONObject().put("Finish Mats",
                new JSONObject().put("Reader Mode", "285").put("Session", 1).put("Power Level", 20.5).put("Tag Population", 100)));
        connect(new TslReader(), m, c);
        assertEquals(285, m.bank(0).get(StormProtocol.IR_RF_MODE));
        assertEquals(1, m.bank(0).get(StormProtocol.IR_SESSION));
        assertEquals(2050, m.bank(0).get(StormProtocol.IR_POWER));
        assertEquals(7, m.bank(0).get(StormProtocol.IR_INITIAL_Q));
        assertEquals("Disabled", reader.getAntennaStatus().get(2));
        reader.startReading();
        assertTrue(m.log.contains("sequence 000102"), "three banks for antennas 1, 3 and 4: " + m.log);
        waitForRead(EPC_3, 3);
        assertEquals("Disabled", reader.getAntennaStatus().get(2));
    }

    @Test
    void idleChecksShowTheAntennas() {
        FakeTsl m = module(4);
        m.missingAntennas.add(4);
        connect(new TslReader(), m, config("TSL"));
        waitForAntenna(4, UartReader.DISCONNECTED);
        waitForAntenna(1, UartReader.CONNECTED);
        waitForAntenna(2, UartReader.CONNECTED);
        m.missingAntennas.clear();
        m.missingAntennas.add(1);
        waitForAntenna(4, UartReader.CONNECTED);
        waitForAntenna(1, UartReader.DISCONNECTED);
        assertTrue(reads.isEmpty(), "a check isn't a read");
    }

    @Test
    void keepsReadingWhenAnAntennaIsUnplugged() {
        unplugWhileReading(true);
    }

    @Test
    void findsTheUnpluggedAntennaWithoutABankHeader() {
        unplugWhileReading(false);
    }

    private void unplugWhileReading(boolean header) {
        FakeTsl m = module(4);
        m.headerBeforeError = header;
        connect(new TslReader(), m, config("TSL"));
        reader.startReading();
        waitForRead(EPC_3, 3);
        m.missingAntennas.add(1);
        waitForAntenna(1, UartReader.DISCONNECTED);
        reads.clear();
        waitForRead(EPC_3, 3);
        assertTrue(reader.isReading());
        assertEquals(UartReader.CONNECTED, reader.getAntennaStatus().get(3));

        m.missingAntennas.clear();
        waitForAntenna(1, UartReader.CONNECTED);
        waitForRead(EPC_1, 1);
    }

    @Test
    void recoversWhenEveryAntennaComesBack() {
        FakeTsl m = module(4);
        m.missingAntennas.addAll(List.of(1, 2, 3, 4));
        connect(new TslReader(), m, config("TSL"));
        reader.startReading();
        for (int i = 1; i <= 4; i++) {
            waitForAntenna(i, UartReader.DISCONNECTED);
        }
        m.missingAntennas.clear();
        waitForRead(EPC_1, 1);
        waitForRead(EPC_3, 3);
    }

    @Test
    void failedRoundsMarkAPortDisconnected() {
        FakeTsl m = module(4);
        connect(new TslReader(), m, config("TSL"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.brokenAntenna = 1;
        waitForAntenna(1, UartReader.DISCONNECTED);
        reads.clear();
        waitForRead(EPC_3, 3);
        m.brokenAntenna = 0;
        waitForAntenna(1, UartReader.CONNECTED);
    }

    @Test
    void waitsForAHotModule() {
        FakeTsl m = module(4);
        connect(new TslReader(), m, config("TSL"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.hot = true;
        waitFor("a pause", () -> !reader.isReading());
        assertEquals("Connected", reader.getStatus());
        m.hot = false;
        reads.clear();
        waitForRead(EPC_1, 1);
    }

    @Test
    void resumesAfterTheModuleLosesPower() {
        FakeTsl m = module(4);
        connect(new TslReader(), m, config("TSL"));
        reader.startReading();
        waitForRead(EPC_1, 1);
        m.unplug();
        waitFor("disconnect", () -> !reader.isConnected());
        assertFalse(reader.isReading());
        assertEquals("Disconnected", reader.getStatus());
        assertEquals(UartReader.UNKNOWN, reader.getAntennaStatus().get(1));
        reads.clear();
        m.plugIn();
        waitFor("reading again", reader::isReading);
        waitForRead(EPC_1, 1);
    }

    @Test
    void reconnectsAfterThePortVanishes() {
        FakeTsl m = module(4);
        connect(new TslReader(), m, config("TSL"));
        m.portGone = true;
        waitFor("disconnect", () -> !reader.isConnected());
        m.portGone = false;
        waitFor("reconnect", reader::isConnected);
        assertFalse(reader.isReading(), "it wasn't reading before");
    }

    @Test
    void startsOnceItConnects() {
        FakeTsl m = module(4);
        m.unplug();
        begin(new TslReader(), m, config("TSL"));
        reader.startReading();
        assertFalse(reader.isReading());
        m.plugIn();
        waitForRead(EPC_1, 1);
    }

    @Test
    void findsTheModulesSpeed() {
        FakeTsl m = module(4);
        m.setSpeed(230400);
        connect(new TslReader(), m, config("TSL"));
        reader.startReading();
        waitForRead(EPC_1, 1);
    }
}
