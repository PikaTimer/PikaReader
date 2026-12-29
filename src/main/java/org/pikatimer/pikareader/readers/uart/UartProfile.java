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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.pikatimer.pikareader.readers.impinj.ImpinjPowerLevels;
import org.pikatimer.pikareader.readers.profiles.ProfileManager;
import org.pikatimer.pikareader.readers.profiles.ReaderProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The inventory settings a UART module uses for a profile.
 *
 * The defaults come from the module's table in reader-profiles.json (such as
 * readers.tsl_storm). The reader's "Profiles" entry in the config overrides
 * them.
 *
 * @param table the module's key in reader-profiles.json
 * @param data the module's data in reader-profiles.json
 * @param region the region family, or null if it is unknown
 * @param rfModes RF mode candidates in order; the first one the module
 * accepts is used
 * @param powerLevel the "Power Level" as configured
 * @param powerDbm the power it stands for, before the module's own limit
 * @param sources where each setting came from: "profile", "override",
 * "assigned" (session) or "reader" (the reader-level config)
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
public record UartProfile(ReaderProfile profile, String table, JSONObject data, String region, List<Integer> rfModes,
        int session, int tagPopulation, String powerLevel, double powerDbm, Map<String, String> sources, List<String> warnings) {

    private static final Logger logger = LoggerFactory.getLogger(UartProfile.class);

    /** The settings a reader's "Profiles" entry may override. */
    public static final Set<String> OVERRIDE_KEYS = Set.of("Reader Mode", "Session", "Tag Population", "Power Level");

    private static final int MAX_Q = 15;

    /**
     * @param table the module's key in reader-profiles.json
     * @param detectedRegion the region family the module reports, or null
     * @param regionDescription what the module reported, for the log
     */
    public static UartProfile resolve(ProfileManager profiles, ReaderProfile profile, JSONObject readerConfig, Integer readerID,
            String table, String detectedRegion, String regionDescription) {
        JSONObject data = profiles.getReaderData(table);
        JSONObject overrides = profiles.overridesFor(readerConfig, profile);
        Map<String, String> sources = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();

        String region = profiles.resolveRegion(detectedRegion, readerID, regionDescription);
        String tableRegion = region;
        if (region == null) {
            // Use modes that are allowed everywhere
            tableRegion = data.getString("unknown_region");
            warnings.add("Reader " + readerID + ": the module's region is unknown or doesn't match \"Region\" in the config, "
                    + "so it uses the reader modes that every region allows.");
        }

        List<Integer> rfModes = new ArrayList<>();
        JSONObject role = role(data, tableRegion, profile.id());
        if (role == null) {
            throw new IllegalStateException("reader-profiles.json has no " + table + " settings for " + profile.id() + " in " + tableRegion);
        }
        role.getJSONArray("rf_mode").forEach(m -> rfModes.add(((Number) m).intValue()));
        sources.put("Reader Mode", "profile");

        if (!overrides.optString("Reader Mode", "").isBlank()) {
            String s = overrides.optString("Reader Mode").strip();
            try {
                Integer mode = Integer.valueOf(s);
                if (mode < 0 || mode > 0xFFFF) {
                    throw new NumberFormatException();
                }
                // The profile's own modes stay as fallbacks
                rfModes.remove(mode);
                rfModes.addFirst(mode);
                sources.put("Reader Mode", "override");
            } catch (NumberFormatException ex) {
                logger.warn("Reader {}: \"Reader Mode\" '{}' must be a mode number. Known modes: {}. Using the profile's.",
                        readerID, s, data.optJSONObject("mode_names", new JSONObject()).toMap());
            }
        }

        int session;
        if (overrides.has("Session")) {
            session = clamp(readerID, "Session", overrides.optInt("Session", 2), 0, 3);
            sources.put("Session", "override");
        } else {
            session = profiles.sessionFor(readerID);
            sources.put("Session", "assigned");
        }

        int tagPopulation = profile.tagPopulation();
        sources.put("Tag Population", "profile");
        if (overrides.has("Tag Population")) {
            tagPopulation = clamp(readerID, "Tag Population", overrides.optInt("Tag Population", tagPopulation), 1, 32768);
            sources.put("Tag Population", "override");
        }

        boolean powerOverride = overrides.has("Power Level");
        String power = (powerOverride ? overrides : readerConfig).optString("Power Level", "").strip();
        sources.put("Power Level", powerOverride ? "override" : "reader");
        double dbm;
        try {
            dbm = Double.parseDouble(power);
            if (!Double.isFinite(dbm)) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException ex) {
            ImpinjPowerLevels level = ImpinjPowerLevels.getLevel(power);
            power = level.getLevel();
            dbm = level.getDBm();
        }

        return new UartProfile(profile, table, data, region, List.copyOf(rfModes), session, tagPopulation, power, dbm,
                sources, List.copyOf(warnings));
    }

    /** The settings for a role in a region, or null if there are none. */
    static JSONObject role(JSONObject data, String region, String role) {
        JSONArray tables = data.getJSONArray("region_tables");
        for (int i = 0; i < tables.length(); i++) {
            JSONObject t = tables.getJSONObject(i);
            if (t.getJSONArray("applies_to").toList().contains(region)) {
                return t.getJSONObject("roles").optJSONObject(role);
            }
        }
        return null;
    }

    private static int clamp(Integer readerID, String key, int value, int min, int max) {
        if (value < min || value > max) {
            int v = Math.max(min, Math.min(max, value));
            logger.warn("Reader {}: \"{}\" must be between {} and {}. Using {}.", readerID, key, min, max, v);
            return v;
        }
        return value;
    }

    /** A whole number from the table's "inventory" settings. */
    public int inventory(String key) {
        return data.getJSONObject("inventory").getInt(key);
    }

    /** The Q to start a round with: 2^Q slots for the expected tags. */
    public int initialQ() {
        int q = 0;
        while (q < MAX_Q && (1 << q) < tagPopulation) {
            q++;
        }
        return q;
    }

    /** "344 (M4, 640 kHz)" */
    public String describeMode(Integer mode) {
        if (mode == null) {
            return "the module's own";
        }
        String name = data.optJSONObject("mode_names", new JSONObject()).optString(mode.toString(), "");
        return name.isEmpty() ? mode.toString() : mode + " (" + name + ")";
    }

    /**
     * @param appliedMode the RF mode in use (null = the module's own)
     * @param appliedDbm the power in use, or null if not set yet
     */
    JSONObject toJSON(Integer appliedMode, Double appliedDbm) {
        JSONObject o = new JSONObject();
        o.put("profile", profile.id());
        o.put("table", table);
        o.put("region", region == null ? JSONObject.NULL : region);
        o.put("readerMode", describeMode(appliedMode));
        o.put("readerModeCandidates", rfModes.stream().map(this::describeMode).toList());
        o.put("session", session);
        o.put("tagPopulation", tagPopulation);
        o.put("powerLevel", powerLevel);
        o.put("powerDbm", appliedDbm == null ? JSONObject.NULL : appliedDbm);
        o.put("sources", new JSONObject(sources));
        o.put("warnings", warnings);
        return o;
    }
}
