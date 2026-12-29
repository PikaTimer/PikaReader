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

import com.google.auto.service.AutoService;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.pikatimer.pikareader.readers.RFIDReader;
import org.pikatimer.pikareader.readers.uart.FrameDecoder;
import org.pikatimer.pikareader.readers.uart.ModuleException;
import org.pikatimer.pikareader.readers.uart.UartProfile;
import org.pikatimer.pikareader.readers.uart.UartReader;
import org.pikatimer.pikareader.readers.uart.chafon.ChafonProtocol.Info;
import org.pikatimer.pikareader.readers.uart.chafon.ChafonProtocol.Reply;
import org.pikatimer.pikareader.readers.uart.chafon.ChafonProtocol.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pikatimer.pikareader.readers.uart.chafon.ChafonProtocol.*;

/**
 * Chafon's Impinj E710 modules (CF-E710, CF-E714, CF-E718), and probably
 * others with the same protocol.
 *
 * PikaReader runs one short inventory at a time: each antenna in turn, first
 * for the tags in state A and then for those in B, which is what a dual
 * target search does. The module's own fast inventory only does one target,
 * so with session 2 or 3 it would read a tag once and then leave it alone.
 * The reads arrive at the end of each inventory, so they can be up to
 * scan_time_100ms (0.3 s) late.
 *
 * With its antenna check on, the module answers an inventory on a port
 * without an antenna with an error. While idle, the return loss of each port
 * is measured instead.
 *
 * Settings aren't saved in the module where there is a choice. There isn't
 * for its work mode (turned back to answering commands if it was left
 * reading by itself) and its speed (raised to 115200 if it is lower).
 *
 * @author John Garner <segfaultcoredump@gmail.com>
 */
@AutoService(RFIDReader.class)
public class ChafonReader extends UartReader {

    private static final Logger logger = LoggerFactory.getLogger(ChafonReader.class);

    private static final long COMMAND_MS = 1000;
    private static final int FAST_BAUD = 115200;
    // The antenna is a bit mask up to 8 ports, and a number on 16 port models
    private static final int MAX_PORTS = 8;
    private static final int DEFAULT_PORTS = 4;
    private static final int DEFAULT_RETURN_LOSS_LIMIT = 6;
    private static final int MAX_MISSED_REPLIES = 3;
    private static final int MAX_FAILED = 10;
    /** The most power the manual itself mentions */
    private static final int MANUAL_MAX_POWER = 30;

    // What the module said it is
    private Info info = null;
    private int address = BROADCAST;
    private boolean canMeasure = true;
    private int returnLossLimit = DEFAULT_RETURN_LOSS_LIMIT;
    private boolean antennaCheckOn = false;

    // While reading
    private int next = 0; // counts through the ports and targets
    private boolean shortForm = false;
    private boolean triedOtherForm = false;
    private int missedReplies = 0;
    private int failed = 0;
    private int antennaErrors = 0; // in a row
    private final Set<Integer> noSuchPort = new HashSet<>();

    @Override
    public String getType() {
        return "CHAFON";
    }

    @Override
    protected UartReader newInstance() {
        return new ChafonReader();
    }

    @Override
    protected FrameDecoder newDecoder() {
        return new Decoder();
    }

    @Override
    protected List<Integer> defaultBauds() {
        return List.of(FAST_BAUD, 57600, 38400, 19200, 9600);
    }

    @Override
    protected String profileTable() {
        return "chafon_e710";
    }

    /*
     * Commands
     */
    private Reply execute(int command, int... data) throws IOException, ModuleException {
        return execute(COMMAND_MS, command, data);
    }

    private Reply execute(long timeoutMs, int command, int... data) throws IOException, ModuleException {
        write(command(address, command, data));
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            byte[] frame = readFrame(100);
            if (frame == null) {
                continue;
            }
            Reply r = Reply.of(frame);
            // An unknown command is answered as command 0. The manual shows
            // the reply to GET_POWERS as 0x51, perhaps a typing error.
            if (r.command() == command || r.command() == 0 || command == GET_POWERS && r.command() == STOP_FAST_INVENTORY) {
                if (r.status() != S_OK) {
                    throw new ModuleException(error(r.status()), r.status());
                }
                return r;
            }
        }
        throw new IOException(String.format("the module didn't answer command 0x%02X", command));
    }

    /**
     * Send a command that not every module has.
     *
     * @return null if it is refused or not answered
     */
    private Reply optional(int command, int... data) {
        try {
            Reply r = execute(COMMAND_MS / 2, command, data);
            return r.data().length > 0 ? r : null;
        } catch (ModuleException | IOException ex) {
            // If the port is gone, the next command that matters says so
            logger.debug("Reader {}: command 0x{}: {}", getID(), Integer.toHexString(command), ex.getMessage());
            return null;
        }
    }

    /*
     * Connecting
     */
    @Override
    protected boolean identify(int baud) throws IOException {
        address = BROADCAST;
        write(command(address, STOP_FAST_INVENTORY));
        drain(100, 300);
        write(command(address, STOP_INVENTORY)); // never answered
        drain(150, 1500);
        discardInput();
        return readInfo(400);
    }

    private boolean readInfo(long timeoutMs) {
        try {
            Reply r = execute(timeoutMs, READER_INFO);
            if (r.data().length < 9) {
                return false;
            }
            info = Info.of(r);
            address = info.address();
            return true;
        } catch (ModuleException | IOException ex) {
            logger.debug("Reader {}: no reader info: {}", getID(), ex.getMessage());
            return false;
        }
    }

    @Override
    protected void setUp() throws IOException, ModuleException {
        // The type is a number the manual doesn't explain
        logger.info("Reader {}: Chafon module type 0x{}, firmware {}, band {}, channels {} to {}", getID(),
                String.format("%02X", info.type()), info.firmware(), info.bandName(), info.minChannel(), info.maxChannel());

        Reply mode = optional(GET_WORK_MODE);
        if (mode != null && mode.u8(0) != 0) {
            logger.warn("Reader {}: the module was set to read by itself. Setting it to answer commands, which it remembers.", getID());
            execute(SET_WORK_MODE, 0);
            drain(150, 1500);
        }

        if (configuredBaud() == null && currentBaud() < FAST_BAUD) {
            logger.warn("Reader {}: changing the module from {} to {} baud, which it remembers. To keep it as it is, set \"Baud\" for this reader.",
                    getID(), currentBaud(), FAST_BAUD);
            execute(SET_BAUD, BAUD_115200); // answered at the old speed
            switchBaud(FAST_BAUD);
            if (!readInfo(COMMAND_MS)) {
                throw new IOException("the module didn't answer after changing to " + FAST_BAUD + " baud");
            }
        }

        antennaCheckOn = info.antennaCheck();
        if (!antennaCheckOn) {
            try {
                execute(ANTENNA_CHECK, 1);
                antennaCheckOn = true;
                logger.info("Reader {}: turned on the module's antenna check", getID());
            } catch (ModuleException ex) {
                logger.info("Reader {}: no antenna check: {}. A port shows as connected once it reads a tag.", getID(), ex.getMessage());
            }
        }
        Reply limit = optional(RETURN_LOSS_LIMIT, 0);
        returnLossLimit = limit == null ? DEFAULT_RETURN_LOSS_LIMIT : limit.u8(0) & 0x7F;

        canMeasure = info.middleKhz() != null;
        noSuchPort.clear();
        triedOtherForm = false;
        int ports = countPorts();
        setPorts(IntStream.rangeClosed(1, ports).boxed().toList());
        logger.info("Reader {}: {} antenna port(s)", getID(), ports);
    }

    /** The module has one power setting for each antenna port. */
    private int countPorts() throws IOException {
        Reply powers = optional(GET_POWERS);
        if (powers != null) {
            return Math.min(powers.data().length, MAX_PORTS);
        }
        // Otherwise, measuring a port that doesn't exist is an error
        int ports = 0;
        try {
            while (canMeasure && ports < MAX_PORTS) {
                measureReturnLoss(ports + 1);
                ports++;
            }
        } catch (ModuleException ex) {
            logger.debug("Reader {}: no return loss for port {}: {}", getID(), ports + 1, ex.getMessage());
            if (ports == 0) {
                canMeasure = false;
            }
        }
        return ports > 0 ? ports : DEFAULT_PORTS;
    }

    @Override
    protected String detectedRegion() {
        return info.regionFamily();
    }

    @Override
    protected String regionDescription() {
        return "band " + info.bandName();
    }

    /*
     * Settings
     */
    @Override
    protected void configure(UartProfile p) throws IOException, ModuleException {
        if (enabledPorts().isEmpty()) {
            throw new ModuleException("every antenna port is disabled in \"Antenna Config\"", -1);
        }

        // Whole dBm only. Rounded down, so it is never more than asked for.
        int power = Math.max(0, Math.min(p.inventory("max_power_dbm"), (int) Math.floor(p.powerDbm())));
        try {
            execute(SET_POWER, POWER_NOT_SAVED | power);
        } catch (ModuleException ex) {
            if (power <= MANUAL_MAX_POWER) {
                throw ex;
            }
            logger.info("Reader {}: {} dBm not accepted: {}. Using {}.", getID(), power, ex.getMessage(), MANUAL_MAX_POWER);
            power = MANUAL_MAX_POWER;
            execute(SET_POWER, POWER_NOT_SAVED | power);
        }

        Integer applied = null;
        for (Integer mode : p.rfModes()) {
            String problem;
            try {
                if (mode > MAX_PROFILE) {
                    problem = "the highest number is " + MAX_PROFILE;
                } else {
                    Reply r = execute(PROFILE, PROFILE_SET_NOT_SAVED | mode);
                    int now = r.data().length > 0 ? r.u8(0) & MAX_PROFILE : mode;
                    problem = now == mode ? null : "the module stayed in " + now;
                }
            } catch (ModuleException ex) {
                problem = ex.getMessage();
            }
            if (problem == null) {
                applied = mode;
                break;
            }
            logger.warn("Reader {}: mode {} not accepted: {}", getID(), p.describeMode(mode), problem);
        }
        if (applied == null) {
            warnOnce("Reader " + getID() + ": the module accepted none of the profile's reader modes, so it uses its own.");
        }
        applied(applied, (double) power);
    }

    /*
     * Reading
     */
    @Override
    protected void startInventory() throws IOException, ModuleException {
        // Also after a silence, so make sure that it still answers
        execute(READER_INFO);
        next = 0;
        missedReplies = 0;
        failed = 0;
        antennaErrors = 0;
    }

    private List<Integer> ports() {
        return enabledPorts().stream().filter(p -> !noSuchPort.contains(p)).toList();
    }

    /** One inventory: the next port and target. */
    @Override
    protected void pollInventory() throws IOException, ModuleException {
        List<Integer> ports = ports();
        if (ports.isEmpty()) {
            pauseReading("the module has none of the enabled antenna ports", timing.retryMs());
            return;
        }
        int port = ports.get(next / 2 % ports.size());
        int target = next % 2;
        int scanTime = profile().inventory("scan_time_100ms");
        write(command(address, INVENTORY, inventory(profile(), port, target, scanTime)));

        Integer status = null;
        long deadline = System.currentTimeMillis() + scanTime * 100L + COMMAND_MS;
        while (status == null && System.currentTimeMillis() < deadline) {
            byte[] frame = readFrame(100);
            if (frame == null) {
                continue;
            }
            Reply r = Reply.of(frame);
            if (r.command() != INVENTORY && r.command() != 0) {
                continue;
            }
            if (r.status() == S_STATISTICS) {
                continue;
            }
            if (r.status() == S_MORE) {
                deadline = System.currentTimeMillis() + COMMAND_MS;
            } else {
                status = r.status();
            }
            if (r.status() >= S_DONE && r.status() <= S_MEMORY_FULL) {
                for (Tag t : tags(r)) {
                    reportTag(t.epc(), port, rssi(t.rssi()));
                }
            }
        }

        if (status == null) {
            if (++missedReplies >= MAX_MISSED_REPLIES) {
                throw new IOException("the module has stopped answering");
            }
            // A late answer must not be taken for the next one's
            write(command(address, STOP_INVENTORY));
            drain(150, 1500);
            discardInput();
            return;
        }
        missedReplies = 0;
        next++;
        ended(port, ports.size(), status);
    }

    /**
     * The inventory command's data, with an empty mask as existing open source
     * drivers send it, or without the mask as the manual also allows.
     */
    private int[] inventory(UartProfile p, int port, int target, int scanTime) {
        int antenna = 0x80 | port - 1;
        return shortForm ? new int[]{p.initialQ(), p.session(), target, antenna, scanTime}
                : new int[]{p.initialQ(), p.session(), 1, 0, 0, 0, target, antenna, scanTime};
    }

    /**
     * A signed byte is taken as dBm. Others are moved to the usual range, so
     * larger always means stronger.
     */
    private double rssi(int raw) {
        return raw >= 0x80 ? raw - 0x100 : raw + profile().data().getInt("rssi_offset_db");
    }

    private void ended(int port, int portCount, int status) throws IOException, ModuleException {
        switch (status) {
            case S_DONE, S_TIME_UP, S_MEMORY_FULL, S_NO_TAGS, S_OK -> {
                failed = 0;
                antennaErrors = 0;
                triedOtherForm = true; // this one works
                if (antennaCheckOn) {
                    setAntennaConnected(port, true);
                }
            }
            case S_ANTENNA_ERROR -> {
                setAntennaConnected(port, false);
                // It answers at once, so don't spin when no port works
                if (++antennaErrors >= portCount) {
                    pause(100);
                }
            }
            case S_PARAMETER, S_WRONG_LENGTH -> {
                if (!triedOtherForm) {
                    triedOtherForm = true;
                    shortForm = !shortForm;
                    next = 0;
                    logger.info("Reader {}: the inventory command was refused: {}. Trying its other form.", getID(), error(status));
                } else if (portCount > 1 && port > 1) {
                    logger.warn("Reader {}: the module refuses antenna port {}: {}. Leaving it out.", getID(), port, error(status));
                    noSuchPort.add(port);
                    next = 0;
                } else {
                    pauseReading("the module refuses to read: " + error(status), timing.retryMs());
                }
            }
            default -> {
                logger.debug("Reader {} antenna {}: {}", getID(), port, error(status));
                pause(50);
                if (++failed >= MAX_FAILED) {
                    pauseReading(error(status), timing.retryMs());
                }
            }
        }
    }

    /** Nothing to stop: each inventory has ended before the next request is looked at. */
    @Override
    protected void stopInventory() {
    }

    /*
     * Antenna checks
     */
    @Override
    protected void idleCheck(boolean portsDue) throws IOException, ModuleException {
        if (!portsDue || !canMeasure) {
            execute(READER_INFO);
            return;
        }
        for (int port : ports()) {
            try {
                int loss = measureReturnLoss(port);
                logger.debug("Reader {} antenna {}: return loss {} dB", getID(), port, loss);
                setAntennaConnected(port, loss >= returnLossLimit);
            } catch (ModuleException ex) {
                logger.info("Reader {}: unable to measure the return loss of antenna {}: {}", getID(), port, ex.getMessage());
                canMeasure = false;
                return;
            }
        }
    }

    private int measureReturnLoss(int port) throws IOException, ModuleException {
        int khz = info.middleKhz();
        Reply r = execute(RETURN_LOSS, khz >> 24 & 0xFF, khz >> 16 & 0xFF, khz >> 8 & 0xFF, khz & 0xFF, port - 1);
        if (r.data().length < 1) {
            throw new ModuleException("no return loss in the answer", -1);
        }
        return r.u8(0);
    }
}
