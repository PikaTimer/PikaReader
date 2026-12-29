# PikaReader: OpenSource RFID Reader

***

PikaReader is intended to sit on a small single board computer (Raspberry Pi, etc) and connect to a local RFID Readers such as an Impinj R420.
The intent is to eliminate the typical "Single Point of Failure" modes we see when a timing application connects directly to a raw RFID reader.
By pairing a PikaReader instance with each RFID Reader with a dedicated network cable to the RFID Reader, the primary timing laptop can go offline and the timer will not lose any data as a result. 

The system supports a "rewind" function that allows the PikaReader system to collect tag reads that can later be downloaded and imported into a timing application (PikaTimer, RaceDay Scoring, etc). 
This allows for remote and offline readers for on-course splits or remote starting lines. 

## Current Features
* Web based status and control (start/stop reading, trigger).
* Reader profiles (Start Mats, Start Panels, Finish Mats, Finish Panels, Split Side Panels) that set up every reader for the job, switchable from the web UI or the api.
* Support for Impinj Speedway R420 (via the Octane 6.x SDK)
* EXPERIMENTAL support for the R220 and R700/R720 readers (via the Octane 6.x SDK), with optional LLRP over TLS.
* EXPERIMENTAL Support for Zebra / Motorola FX7400, FX7500, FX9500, FX9600 and FXR90 readers (via LLRP).
* EXPERIMENTAL support for UART (serial port) reader modules: TSL 3113, 3115, 3117, 3119, 3417 and 3419, ThingMagic M6e and M7e, and Chafon CF-E710, CF-E714 and CF-E718. No vendor SDK or native library is needed. See [Gory Details](Gory%20Details.md#uart-serial-reader-modules).
* Multiple readers (of any supported type) at the same time.
* Ability to store and "rewind" tag reads for later retrieval by the timing application.
* Live streaming of tag reads via a websocket to a timing application or the [PikaDownloader](https://github.com/PikaTimer/PikaDownloader/) app.
* Per-antenna read stats via status api and real time web display.
* Per-profile read filters to reduce the number of tag reads transmitted to the timing application.
* Debug log available via built in http server.
* Antenna Status Display via web UI.
* Support for both Decimal and Hex encoded tags.
* Support for a "trigger" that can be used to drop a special "0" chip read to use to mark the start of a race. 
* Sending reads and status to a [PikaRelay](#pikarelay) server, which can also send the unit commands (start, rewind, change profile), for readers with no direct network path to the timing application.

## Additional Notes
* Use the [PikaDownloader](https://github.com/PikaTimer/PikaDownloader/) app to download data from the reader to a local text file.
* See the [PikaReader4Pi](https://github.com/PikaTimer/PikaReader4Pi) project for an example of building a small standalone reader.

## Planned 
* Integration with PikaTimer application 
* Web Based configuration tool

## Screen Snapshots

*Main Web Interface:*

<img src="assets/PikaReaderWebUI.png" width="300">

*Antenna Stats:*

<img src="assets/PikaReaderAntennaStats.png" width="300">


## Usage
Requires OpenJRE 21 or newer. 

Launch the jar file: java -jar PikaReader.jar 

Press Ctrl-C (or send SIGTERM / SIGHUP) to stop. The readers and web server are shut down cleanly.

The default web UI port is http on port 8080. 
You can use the web based UI to start or Stop the reader or create a "trigger" to mark an event such as the start of a race. 

HTTP paths for basic system status and information
- `/` -- Basic System information and web UI for control of PikaReader 
- `/antennaStatus` -- Show the current antenna port stats
- `/settings` -- Change the basic settings and the list of readers, and compact or remove the stored reads (see below)

REST api paths:
- `/start` -- Start the reader
- `/stop` -- Stop the reader
- `/rewind` -- rewind all of today's data from PikaReader (current day, local time)
- `/rewind/<from>` -- Rewind all data from <from> on (stored history is read from disk). <from> is epoch milliseconds or a local date/time in ISO format (YYYY-MM-DDTHH:MM:ss)
- `/rewind/<from>/<to>` -- Rewind data between from and to. Both must use the same form:
    - Epoch milliseconds (e.g. `/rewind/1795950000000/1795960000000`): the reads taken in `[from, to)`, exact even when daylight saving or the Timezone setting changed during the range. Use this form for anything that must not miss or double a read.
    - ISO local date/time: the reads whose local time label is strictly between from and to. In the repeated hour when daylight saving ends, both passes match.
    - A bad time, mixed forms, or an epoch `to` that isn't after `from` returns `400` with an `error`.
- `/debug` -- Dump the debug log to the browser
- `/trigger` -- Record a "trigger" time (chip = 0, reader = 0, antenna = 0) to mark an event
- `/status` -- dump the current reader status (including the current `profile` and the list of `profiles`)
- `/profiles` -- list the reader profiles and the current one
- `/profile` -- the current reader profile and the settings each reader is using for it
- `PUT /profile/<profile>` -- change the reader profile, by id or name (e.g. `curl -X PUT http://<pikareader>:8080/profile/start_mats`). Returns `409` while the readers are reading and `404` for an unknown profile.
- `/config` -- the basic settings the Settings page edits, and the choices for each one
- `PUT /config` -- save the basic settings (a JSON body like the `settings` from `/config`). Returns `400` with a list of `errors` for a bad setting and `409` while the readers are reading. The changes take effect when PikaReader restarts.
- `PUT /config/remote` -- save the PikaRelay settings (`{"Enabled": true, "URL": "...", "Key": "...", "Secret": "..."}`; a blank `Secret` keeps the saved one). Allowed while reading, and takes effect right away. Returns `400` with a list of `errors` for a bad setting.
- `/storage` -- the estimated number of stored reads (in total and for each day), how much room is left, and the progress of a compact or remove job
- `PUT /storage/compact` -- combine the reads older than a day into one file per 5 minutes (see [Storage](#storage)). Returns `202` once it has started, and `409` while the readers are reading, while another job is running, or if inodes aren't what limits the storage.
- `DELETE /storage/reads/<date>` -- permanently remove the reads from before a date (YYYY-MM-DD, in the unit's Timezone). `DELETE /storage/reads/all` removes every read, including today's. There is no confirmation here, unlike on the Settings page. Returns `202` once it has started, `400` for a bad date, and `409` while the readers are reading or another job is running.

Websocket (ws://)
- `/status` -- sends a message once a second with the current reader status
- `/events` -- send a message for each read or status update

## PikaRelay
[PikaRelay](https://github.com/PikaTimer/PikaRelay/) is a small web relay. A PikaReader with internet access sends its reads and status there, and PikaDownloader picks them up from anywhere, with no direct network path to the reader.

Turn it on in the Remote (PikaRelay) card on the Settings page, or in the `[Remote]` section of the config file:

```toml
[Remote]
Enabled = true
URL = "https://relay.example.com"   # add /index.php if the relay doesn't rewrite URLs
Key = "..."                          # a "reader" key from the relay's Admin page (secure mode)
Secret = "..."                       # leave Key and Secret blank for an insecure relay
```

The remote settings take effect right away, even while reading. The `UnitID` is the unit's name on the relay. It may only contain letters, digits, `.`, `_` and `-`.

- Every 5 seconds PikaReader sends its status (the same JSON as `/status`), checks for commands, and uploads the new reads.
- While the relay can't be reached, reads are queued in memory and sent once it is back. The queue is not kept when PikaReader stops; send a rewind from PikaDownloader for anything missed.
- Commands from the relay: `start` (start reading), `rewind` (upload all the stored reads in the range, including any sent before; the relay skips the ones it has), `setProfile` (only while stopped), and `forceSetProfile` (stops the readers, changes the profile, and starts them again if they were reading). There is no remote stop.
- The Settings page and the `remote` part of `/status` show whether the relay is connected, how many reads are waiting, and the last error.

## Reader Profiles
A profile optimizes the reader configuration for a particular situation (start, finish, side panels, etc).  Pick one from the Reader Profile list in the web UI (you'll be asked to confirm) or with `PUT /profile/<profile>`. The profile can only be changed while the readers are stopped. The choice is saved in `.PikaReaderState.toml` (next to the config file), so it is kept across restarts.

| Profile | Use | Tag Population |
| --- | --- | --- |
| Start Mats (`start_mats`) | Start line mats. Dense waves of runners, walking to jogging. | 32 |
| Start Panels (`start_side_panels`) | Side panels at the start. A deep, packed crowd; catches bibs the mats missed. | 64 |
| Finish Mats (`finish_mats`, the default) | Finish line mats. 1-10 runners at a time; as many reads per tag as possible for a sharp RSSI peak. | 16 |
| Finish Panels (`finish_side_panels`) | Side panels at the finish. A backup to the mats; catches tags shadowed by bodies. | 32 |
| Split Side Panels (`split_side_panels`) | On-course split with side panels only, which must read the full road width. | 16 |

The profile also picks the read filter: how the raw reads of each tag are boiled down to the reads sent to the timing application. Each filter sends the strongest (highest RSSI) read it saw.

| Profile | Reads sent |
| --- | --- |
| Start Mats | The strongest read in each 1 second window, so a runner standing on the mats is reported once a second. |
| Start Panels | The strongest read in each 3 second window, so a crowd in view doesn't flood the timing application. |
| Finish Mats | The strongest read in each 2 second window. Change it with `"Finish Mats Gating"` (seconds) in the `Reader` section. |
| Finish Panels, Split Side Panels | One read per pass, and never more than one every 15 seconds. The tag is watched while its RSSI rises, and its strongest read is sent once the RSSI (the average of the last 3 reads on the antenna that saw it strongest) has stayed 6 dB below its peak for 1 second, or the tag hasn't been seen for 3 seconds, or 15 seconds after its first read (a runner standing next to the panel). The tag's reads for the next 15 seconds are ignored. If it is still in view after that, it is sent again, and so on every 15 seconds. Once it has been out of view for 3 seconds (and 15 seconds have passed since it was sent), its next read starts a new pass. |

A window opens on a tag's first read and closes when its time is up. While the tag stays in view the windows follow back to back, so a tag standing on the mats is sent exactly once per window (60 reads a minute on Start Mats, 30 on Finish Mats, 20 on Start Panels). Once a whole window passes without a read, the tag's next read opens a new window. `Gating Style` sets what counts as one tag: `READER` (default) is the chip on each reader, `BOX` the chip on all readers together, and `ANTENNA` the chip on each reader antenna.

For the gory details (what each profile sets on the Impinj and Zebra readers, how sessions are assigned, the profile settings in the config file and per-reader overrides, plus the setup and config options for each Impinj and Zebra / Motorola FX reader), see [Gory Details](Gory%20Details.md).

## Storage
Reads are kept until you remove them. PikaReader never removes any on its own. (The old `Retention` setting never did anything, and is dropped from the config file on the next start.)

The Storage card on the Settings page shows about how many reads are stored and how much room is left. While reading, PikaReader writes a small file every 5 seconds, so a Linux filesystem such as ext4 can run out of inodes (each file uses one) with most of its space still free. The card shows whichever will run out first. On Windows, and on filesystems without a fixed number of inodes, only the disk space counts.

- **Compact Old Reads** combines the reads older than a day into one file per 5 minutes. No reads are removed, and rewinds work as before. It is offered when inodes are what limits the storage. The power can be pulled while it runs; PikaReader tidies up on the next start.
- **Remove Reads** permanently removes the reads from before a date, and **Remove All Reads** removes everything, including today's. Both ask you to confirm first.

Both only run while the readers are stopped. If the readers start reading in the meantime, the job stops and can be run again later.

## Logging
Logs are written to `pikareader.log` in the system temp directory. Use `-DPIKAREADER_LOG=/path/to/file.log` to change the output file name and location.
PikaReader logs at INFO, to keep race-day writes to the SD card down. For debug logging, copy `src/main/resources/logback.xml`, set `org.pikatimer` to `debug`, and run with `-Dlogback.configurationFile=/path/to/logback.xml`.
A new log file is started each time PikaReader runs, and the logs from the last 5 runs are kept (`pikareader.log`, `pikareader.log.1` ... `pikareader.log.4`).

## Notice!
The first time the app is run, it will automatically create a basic config file. 
Set it up on the web UI's Settings page (`http://<pikareader>:8080/settings/`), or quit PikaReader and edit the `~/.PikaReader.toml` file (use `-DCONFIG=/path/to/file.toml` to keep it somewhere else). 
The Settings page covers the basics: the Unit ID, timezone, chip format, web port, region, gating style, Finish Mats gating, and the readers (add or remove readers and set each one's type, IP address, power level, and clock: Local or NTP). It can only save while the readers are stopped, and the changes take effect when PikaReader is restarted. A timezone other than AUTO replaces the computer's timezone for PikaReader only (read times and log times); the computer's own setting is not changed. Everything else (TLS, reader ports, antenna config, profile overrides, ...) is edited in the file, and the Settings page leaves it as it is. 
The file is [TOML](https://toml.io), and each setting has a comment explaining it. PikaReader only writes to it to fill in a missing setting, such as the `UnitID` (the computer's hostname without `.local`, e.g. `pr4-01`) on the first run; comments on the lines above a setting are kept when it does. 
The settings that change while PikaReader runs (the reader profile, and whether the readers are reading) are kept in a separate small file, `.PikaReaderState.toml`, in the same folder as the config file. Units are often powered off without a shutdown, so this keeps the config from being rewritten on every start and stop. If the state file is ever damaged, PikaReader logs an error and starts on the default profile, not reading. 
If the file has a mistake in it, PikaReader logs the error and the line number, and exits. 
Once this is done you can restart the app and begin using it. 

## Recommended JVM Settings
These settings are for a Raspberry Pi 4B with one Impinj R420 on a busy line, for example start mats with 5,000 runners crossing in 10 minutes. Use 64-bit Raspberry Pi OS and Java 21 or newer.

```
java -XX:+UseSerialGC \
     -Xms256m -Xmx256m -Xmn64m -XX:+AlwaysPreTouch \
     -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=64m -XX:MaxDirectMemorySize=64m \
     -XX:+ExitOnOutOfMemoryError \
     -Xlog:gc*:file=/var/log/pikareader/gc.log:time,uptime:filecount=3,filesize=5m \
     -jar PikaReader.jar
```

- **Serial GC.** On a Pi with 2 GB of RAM or more, Java picks G1 and a heap of 1/4 of RAM by default. G1 uses more CPU and memory to keep pauses short on large heaps, and PikaReader doesn't need that. Its working set is a few tens of MB, and short GC pauses don't affect timing: every read carries the reader's own timestamp.
- **Heap size by Pi RAM:**
    - 1 GB Pi: `-Xms192m -Xmx192m -Xmn48m`
    - 2 GB or more: 256m as above
    - 384m if several timing clients rewind a large day of reads at the same time. A full-day `/rewind` is the biggest short-term use of memory.
- **`-Xms` equal to `-Xmx`, plus `-XX:+AlwaysPreTouch`:** the whole heap is set up at startup, not in the middle of a race.
- **The metaspace, code cache and direct memory limits** keep the total memory use of the process predictable, at about 350–450 MB at most.
- **`-XX:+ExitOnOutOfMemoryError`:** the JVM exits instead of carrying on with a broken thread. Run PikaReader under a service manager that restarts it, such as the systemd unit below. PikaReader remembers whether the readers were reading (`Reading` in `.PikaReaderState.toml`, set by `/start` and `/stop`). After a crash, power loss or restart it goes back to reading, and keeps retrying any reader that is still booting until it starts.
- **GC log:** the `-Xlog:gc*` option keeps a small rotating GC log. Create `/var/log/pikareader` first, or point the option at another directory. Leave the option out if you don't want the log.
- **Java 25 or newer:** also add `-XX:+UseCompactObjectHeaders` for about 10–20% less heap use.

Example systemd unit (`/etc/systemd/system/pikareader.service`):

```
[Unit]
Description=PikaReader
After=network-online.target
Wants=network-online.target

[Service]
User=pi
Environment=MALLOC_ARENA_MAX=2
ExecStart=/usr/bin/java -XX:+UseSerialGC -Xms256m -Xmx256m -Xmn64m -XX:+AlwaysPreTouch -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=64m -XX:MaxDirectMemorySize=64m -XX:+ExitOnOutOfMemoryError -Xlog:gc*:file=/var/log/pikareader/gc.log:time,uptime:filecount=3,filesize=5m -jar /opt/pikareader/PikaReader.jar
Restart=always
RestartSec=2
MemoryMax=600M

[Install]
WantedBy=multi-user.target
```

`MALLOC_ARENA_MAX=2` limits glibc's per-thread malloc arenas, which lowers the memory use of the process on a 4-core Pi.



