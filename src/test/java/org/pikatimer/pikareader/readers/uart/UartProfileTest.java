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
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.pikatimer.pikareader.readers.profiles.ProfileManager;

import static org.junit.jupiter.api.Assertions.*;

/** The serial modules' part of reader-profiles.json. */
class UartProfileTest {

    private static final List<String> FAMILIES = List.of("fcc", "etsi_hb", "etsi_lb", "japan", "global_other");

    @Test
    void everyModuleHasModesForEveryRegionAndProfile() {
        ProfileManager pm = ProfileManager.getInstance();
        for (String table : List.of("tsl_storm", "thingmagic_m7e", "thingmagic_m6e", "chafon_e710")) {
            for (String family : FAMILIES) {
                pm.getProfiles().forEach(profile -> {
                    UartProfile p = UartProfile.resolve(pm, profile, new JSONObject(), 1, table, family, "test");
                    String what = table + " " + family + " " + profile.id();
                    assertFalse(p.rfModes().isEmpty(), what);
                    p.rfModes().forEach(mode -> assertNotEquals(Integer.toString(mode), p.describeMode(mode), what + ": mode has no name"));
                    assertTrue(p.initialQ() >= 0 && p.initialQ() <= 15, what);
                    assertTrue(p.warnings().isEmpty(), what + p.warnings());
                });
            }
        }
    }

    @Test
    void highSpeedModesAreLeftOutWhereTheyAreNotAllowed() {
        ProfileManager pm = ProfileManager.getInstance();
        pm.getProfiles().forEach(profile -> {
            // TSL protocol manual: 344 and 345 only in FCC and the upper ETSI band
            List<Integer> modes = UartProfile.resolve(pm, profile, new JSONObject(), 1, "tsl_storm", "etsi_lb", "test").rfModes();
            assertFalse(modes.contains(344) || modes.contains(345), profile.id() + modes);
        });
    }

    @Test
    void anUnknownRegionGetsTheCarefulModesAndAWarning() {
        ProfileManager pm = ProfileManager.getInstance();
        UartProfile p = UartProfile.resolve(pm, pm.find("finish_mats").orElseThrow(), new JSONObject(), 1, "tsl_storm", null, "test");
        assertEquals(241, p.rfModes().getFirst());
        assertFalse(p.warnings().isEmpty());
    }

    @Test
    void wrongOverridesAreIgnoredOrLimited() {
        ProfileManager pm = ProfileManager.getInstance();
        JSONObject c = new JSONObject().put("Profiles", new JSONObject().put("finish_mats",
                new JSONObject().put("Session", 7).put("Reader Mode", "fast").put("Tag Population", -3)));
        UartProfile p = UartProfile.resolve(pm, pm.find("finish_mats").orElseThrow(), c, 1, "tsl_storm", "fcc", "test");
        assertEquals(344, p.rfModes().getFirst());
        assertEquals(3, p.session());
        assertEquals(1, p.tagPopulation());
    }
}
