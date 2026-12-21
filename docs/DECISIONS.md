# Decisions

Judgment calls made while building TAKwave 0.1.0, with the reasoning. Newest sections last.

## Build and dependencies

1. **`compileSdk 37`, `targetSdk 35`, `minSdk 29`.** The spec fixes min and target. Compile SDK
   stays at the level the project template and current AndroidX releases expect.
2. **AGP built-in Kotlin, `optimization { enable = true }`.** AGP 9.5 ships its own Kotlin
   support and a new R8 DSL; keep rules live in `app/src/main/keepRules/rules.keep`.
3. **usb-serial-for-android is vendored** in `:usbserial` (v3.9.0, unmodified source, MIT) rather
   than pulled from JitPack, for F-Droid reproducibility. `buildConfig` is enabled in that
   module only because upstream code references `BuildConfig.DEBUG`.
4. **kXML 2 is the XML parser, repackaged by `:xmlparser`.** The kXML jar bundles the
   `org.xmlpull.v1` API, which Android also provides; R8 refuses that combination. `:xmlparser`
   builds a jar of kXML without `org/xmlpull/**`. `:core` compiles and tests against the full
   jar. The alternative, Android's built-in `Xml.newPullParser()`, would have meant the parser
   that ships is not the parser the hardening tests run against.
5. **No Material Components or AppCompat.** The UI is Compose Material 3 only; the window theme
   is the platform `Theme.Material.NoActionBar`.
6. **`dependenciesInfo` is disabled** in the APK and bundle: that block is encrypted with a
   Google key and F-Droid rejects it.
7. **FOSS guard also blocks Play Billing, Play Core and install referrer**, beyond the three
   groups the spec names. It inspects every resolvable `*RuntimeClasspath` and runs before
   every `:app` build.
8. **`BuildConfig` is off in `:app`**, so no build-time values can leak into the APK.
9. **Tests use JUnit 4** and live only in `:core`.
10. **The store icon is rendered by a Gradle task** (`generateFastlaneIcon`) from the same
    geometry as the launcher vectors, and the PNG is committed.

## Protocol

11. **Version byte is `0x54 + version`,** so protocol version 0 is ASCII `T`.
12. **Encrypted packets hide the message type.** Byte 1 carries only the ENC flag and the
    cipher suite; the real type byte is the first byte of the plaintext. This matches "encrypt
    only the payload after the version byte, set a header flag".
13. **Identifiers are packed.** `ANDROID-<16 hex>` becomes 8 bytes and UUIDs 16 bytes, which
    is what gets a PLI down to 37 bytes. Anything else is sent verbatim, capped at 48 bytes.
14. **Common CoT types are a one-byte code** from an append-only table; others are literal.
15. **PLI carries the sender's base interval** (1 byte, units of 5 s) so receivers can set the
    stale time to three intervals, as the spec asks.
16. **Markers carry an optional ARGB color** in addition to the spec's fields, because spot-map
    markers are identified by color in ATAK.
17. **Payload is capped at 256 bytes** (the AX.25 default) so hardware TNCs can carry it. Caps:
    uid 48, callsign 20, room 32, chat text 200 (reduced further when needed to fit).
18. **Unknown team or role codes decode as "unknown"**; unknown type codes drop the packet.
19. **Coordinates out of range are rejected** on receive rather than passed to the map.

## CoT handling

20. **What counts as "my own position".** An `a-*` event with a `<takv>` or `<__group>` detail
    is a self-report and becomes PLI. An `a-*` event with `how="h-g…"`, a `<usericon>` or
    `<archive>` is a user-dropped marker. Other atoms (tracks the client is merely relaying)
    are not sent.
21. **Rebuilt PLI defaults:** team Cyan and role Team Member when unknown; `how="m-g"`; contact
    endpoint `*:-1:stcp`.
22. **Rebuilt markers get `<archive/>`** and the spec's five-minute stale time. Without
    `<archive/>` ATAK would delete a marker five minutes after it arrived.
23. **Rebuilt chat uses the sender's last known position** (from their PLI heard on RF), or
    0,0 with unknown error when none has been heard.
24. **Pings (`t-x-c-t`) get a `t-x-c-t-r` reply** and are neither relayed nor transmitted.
25. **Every valid client event is relayed to the other local clients,** including types that
    are not eligible for RF. Malformed events are dropped.
26. **DOCTYPE and ENTITY declarations cause the whole event to be rejected** before parsing,
    in addition to the parser never processing DTDs. Nesting deeper than 16 is rejected.
27. **The stream splitter drops an oversized event up to its closing tag** and keeps the
    connection, so one bad event does not cost the client its session.

## Scheduling and loop prevention

28. **A PLI is only sent if the client reported since the last transmission.** When a TAK
    client disconnects, its position stops being broadcast.
29. **Heading changes count only above 0.5 m/s,** to ignore compass wander while stationary.
30. **Queue limit 32.** When full, the least important oldest entry is evicted; a PLI is
    refused when the queue is full of chat.
31. **Loop guard:** PLI uids and chat message ids heard on RF are blocked for 10 minutes
    (refreshed on every reception). A marker heard on RF is blocked only while unchanged, so a
    user can edit a received marker and share the edit.
32. **Identical payloads within 5 s are treated as duplicates.** Longer would suppress the
    legitimate repeat of a stationary station's PLI.
33. **Frames from our own callsign are ignored** (hearing ourselves through a repeater or in
    acoustic mode).

## Modem and channel access

34. **Demodulator design:** band-pass prefilter, quadrature correlators for mark and space,
    five slicers with different space-tone gains (0.6 to 4.0) each with its own PLL and HDLC
    decoder, CRC de-duplication. No decimation; 48 kHz is cheap enough on a phone.
35. **DCD is PLL lock quality, accelerated by flag detection.** Flags alone trigger falsely on
    open-squelch noise about five times a second, so DCD asserts when at least 27 of the last
    32 tone transitions landed where the PLL expected, or on a flag while the PLL is half
    locked. It clears after 16 bit times with no transitions.
36. **Energy-based busy detection is off by default** (threshold 0). With an open squelch or in
    acoustic mode, noise would block transmission forever.
37. **A frame that cannot get on the channel within 30 s is dropped** and logged.
38. **A transmission longer than the TX timeout is refused before keying.** The watchdog also
    force-unkeys and aborts the audio if a transmission overruns for any reason.
39. **`:core` uses plain threads and blocking calls** for the audio and transmit paths, which
    are simplest to make correct for real-time audio. Coroutines and Flow are used in the app
    layer for settings, UI state and the service.
40. **Time slots are aligned to the Unix epoch** so stations need no over-the-air coordination,
    only correct time. Guard time is 250 ms. Carrier sensing remains active within a slot, and
    there is no random back-off inside a station's own slot.
41. **The automatic slot is CRC-16 of the callsign modulo the slot count.** It can collide, and
    the UI says so.
42. **GNSS time comes from `SystemClock.currentGnssTimeClock()`,** which needs no location
    permission and works while another app (ATAK) is using the GPS. Adding a location
    permission and a third foreground-service type just for time was judged not worth it. The
    correction is applied only to slot timing; CoT timestamps use the phone clock.
43. **Time slots apply to the soft modem only.** A KISS TNC performs its own channel access.

## Encryption

44. **Encryption never silently falls back to clear text.** If the mode is on but the key
    material is missing or unusable, transmitting is disabled and the Status screen says why.
45. **Cipher suites are identified in the header** (3 bits), so a mismatch is reported as such.
46. **"Asymmetric" is offered in two forms** that fit a broadcast channel with 256-byte frames:
    static ECDH between two stations (derives a shared key), and ECIES to a team public key
    (48 to 49 bytes of overhead; holders of only the public key can send but not read).
47. **RSA is refused** because its ciphertext cannot fit in a frame. Supported curves are
    P-256 and X25519. P-256 points are sent compressed (33 bytes).
48. **ECIES uses a zero GCM nonce** because each derived key encrypts exactly one packet.
49. **Key files live in app-private storage** and the passphrase in DataStore; backups are
    disabled (`allowBackup="false"`). Private keys are never fingerprinted or logged.
50. **PBKDF2 uses a fixed public salt** (required by the spec so stations interoperate), with
    100,000 iterations.

## Android

51. **`CHANGE_NETWORK_STATE` is declared** solely because Android 14+ requires one of a short
    list of permissions (or a granted USB device) to start a `connectedDevice` foreground
    service, and VOX users have no USB serial device. It is a normal, auto-granted permission.
52. **`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` is declared** to show the direct exemption prompt
    the spec asks for. Not acceptable on Google Play without justification; fine for F-Droid.
53. **The service is `START_NOT_STICKY`.** A microphone foreground service cannot be restarted
    from the background, so a sticky restart would only crash.
54. **The microphone service type is added only when the soft modem is selected and the
    permission is granted;** otherwise the service runs as `connectedDevice` only.
55. **Settings are read when the gateway starts.** Every Settings screen offers a restart button while the gateway runs.
56. **Audio capture prefers the `UNPROCESSED` source,** falling back to `VOICE_RECOGNITION`, to
    keep AGC and noise suppression away from the modem signal.
57. **Audio devices are remembered by type and product name,** since Android device ids change
    on every reconnect. If the chosen device is absent the default is used, with a warning.
58. **When serial PTT is selected but unavailable, transmitting is disabled** instead of
    playing audio into an unkeyed radio.
59. **The test PLI uses uid `TAKWAVE-<callsign>`** and the last local position, or 0,0.
60. **Dark theme only,** and no icon font dependency. Status is the home screen; Log, Settings
    and About open from top bar icons, and every other screen has a back arrow. Settings is a
    short list of groups (Station & TAK, Radio & audio, Channel, Security), each on its own
    page. Calibration is occasional setup work, so it opens from Radio & audio or from *Adjust
    levels* on the Status screen rather than having a place in the main navigation. The icons
    are vector drawables in the app (`ic_log`, `ic_settings`, `ic_about`, `ic_back`,
    `ic_chevron`). Navigation is a small back stack in `MainActivity`, not a library.
61. **At most 8 TAK clients;** a client that stops reading is disconnected once 256 events
    are queued for it.

## Process

62. **`AGENTS.md` was adapted from the owner's Garage project** when the spec referred to a
    file that was not yet in this repository.
63. **Commits are made per phase with no AI attribution; nothing is pushed or tagged.**

## Bluetooth PTT and setup guide

64. **Bluetooth PTT is a serial (SPP) link carrying key and unkey commands,** because that is
    the only Bluetooth keying an Android app can do with public APIs. Android's RFCOMM socket
    does not expose RTS/DTR, so control lines cannot be toggled as with USB serial. Radios
    that only pair with a Bluetooth earpiece or PTT button (the Ailunce HD2's manual describes
    nothing else) expect the other side to be a headset; Android offers apps no way to take
    the hands-free role, so those radios cannot be keyed directly.
65. **Only already-paired devices are listed,** so the app needs `BLUETOOTH_CONNECT` (and the
    legacy `BLUETOOTH` up to Android 11) but neither a scan nor a location permission. A
    device must be chosen explicitly; there is no "first device found" as with USB, since
    commands must never go to an unrelated paired device.
66. **When the Bluetooth link cannot be opened or drops, transmitting is disabled,** as with
    serial PTT. A dropped link cannot carry the unkey command, so the UI tells the operator
    to set the radio's own time-out timer. Only PTT uses Bluetooth; audio does not.
67. **Command syntax is parsed in `:core`** (`PttCommand`) so it is unit-tested; an invalid
    command disables transmitting rather than sending something else.
68. **The setup guide writes straight to the settings store** with the same controls as the
    Settings screens, and is shown until it is finished or skipped (`onboardingDone`). The info
    icon is drawn in code, keeping the no-icon-font rule (60).

## Store and forward

69. **Two modes, different defaults.** Re-sending one's own chat and markers is on by default:
    it never puts anyone else's traffic on the air and only triggers when a new station is
    heard. Relaying other stations' traffic is off by default and meant for one well-placed
    station; it is the one deliberate exception to "never retransmit RF traffic" (31, AGENTS.md).
70. **"Missed it" is inferred from presence, without acknowledgments.** A station counts as
    having had a chance at a message if it was heard within 3 minutes of a transmission of it.
    Hearing someone proves nothing about them hearing us, so this is best effort; acks would
    cost a frame per recipient per message on a 1200 baud channel.
71. **Position reports are never held or relayed.** A stored position is a wrong position, and
    the next live report replaces it anyway.
72. **One hop, marked in the packet.** The relay byte is appended after the body (an additive
    change, no version bump) and a packet that carries it is never relayed again, so loops are
    impossible regardless of how many relays are on the air. The relay transmits under its own
    callsign, which keeps station identification correct.
73. **Every repeat is limited four ways:** hold time (30 min), repeats per message (3), gap
    between transmissions of one message (2 min, counting copies heard from others) and a
    station-wide budget (6 per 10 min, about 12 s of air time at worst). Repeats are sent only
    when the transmit queue is empty, so fresh traffic always wins. The limits are settings so
    a group can tighten them, within ranges that keep the worst case bounded.
74. **Hearing another copy cancels a pending repeat,** and relays wait 4 to 10 s at random
    (authors 2 to 5 s), so the author usually goes first and two relays rarely both transmit.
75. **A seen-cache keeps repeats out of ATAK.** Chat ids and the newest version of each marker
    are remembered for 3 hours. A marker written earlier than the newest version is dropped, so
    a relay that missed an edit cannot undo it.
76. **Repeats carry the message's age, not a timestamp.** The over-air format has no time
    field, and an absolute one would need every station's clock to agree. An age in seconds
    (2 bytes, up to about 18 hours) lets each receiver compute the original time on its own
    clock, consistent with how it stamps everything else. The error is the time the frame
    spends waiting for the channel, at most 30 s. First transmissions stay byte-for-byte
    unchanged; repeats cost 3 bytes (about 20 ms at 1200 baud).
77. **Rebuilt CoT uses the original time for `time`, `start` and the chat `remarks time`, but
    stale counts from arrival.** A 20-minute-old chat with a 5-minute stale time measured from
    when it was written would arrive already stale.
78. **Relays never change protection.** An encrypting relay passes on only encrypted traffic
    and a clear relay only clear traffic, so turning on relaying can never leak an encrypted
    message in the clear (44).

## Emergency alerts

79. **Alerts are their own message type (4), not a marker.** ATAK treats `b-a-*` events
    specially (alarm, banner), and a cancel must reliably replace the alert, so they get a
    dedicated body. Adding a type does not bump the version: old receivers drop unknown types
    (PROTOCOL.md 8.3). ATAK's `<uid>-9-1-1` convention is not sent twice.
80. **The author repeats an active alert every 30 s** with the latest position until the client
    cancels it, and sends the cancel three times. One transmission can be lost; an emergency
    must not be. An alert the client has not reported for 30 minutes is no longer sent, so a
    crashed or disconnected client does not leave a beacon running forever. At about 0.7 s per
    copy this is roughly 2% of the channel.
81. **Alerts go before all other traffic** in the transmit queue and in store and forward.
82. **Relays pass alerts on** (owner's decision, recorded in AGENTS.md), under the existing
    single-hop rules and limits. The author's own repeats keep relays quiet once everyone near
    the relay has heard the author.
83. **The author's repeats are delivered to ATAK every time**, unlike other repeats, so the alert
    stays fresh; rebuilt alerts are stale after 10 minutes. A cancel is a newer version of its
    alert, so an old relayed copy can never bring a canceled alert back (75).
84. **An unknown alert kind decodes as Custom** instead of being dropped, unlike unknown CoT
    types (18): showing a slightly wrong alert beats losing one.

## FX.25

85. **FX.25 is always received and optional on transmit (off by default).** It costs air time
    (about 1.2x to 1.7x for a position report with the default TXDELAY), and plain receivers
    still read FX.25 frames, so a mixed fleet works and each operator can decide.
86. **Compatible with Dire Wolf**: same correlation tags, Reed-Solomon parameters (Karn's
    library with 0x11D, fcr 1, prim 1), data layout and flag padding, and the same 8-bit tag
    tolerance. Interoperability with a real Dire Wolf has not been tested on the air yet.
87. **The Reed-Solomon code is written in Kotlin in `:core`**, not taken from a library, to keep
    the module dependency-free and unit-tested like the rest of the modem.
88. **A correction in the unsent zero part of a shortened block rejects the block**: it can only
    be a miscorrection.

## Channel health

89. **Statistics are kept for 10 minutes in 10-second buckets**, so old activity falls away
    smoothly. Channel busy is sampled from DCD by the 10 Hz status thread; time spent
    transmitting counts as neither busy nor idle.
90. **Per-station loss comes from a one-byte report counter** in the PLI extension (bit 5). It
    costs 2 bytes per report; old receivers ignore it. A gap over 32 is treated as a restart or
    long absence rather than loss. Only position reports carry it, because chat must keep its
    exact text across repeats (76) and the other types are too irregular to measure by.
91. **"Repaired by FX.25" counts only frames the plain decoders did not get.** An intact frame
    is decoded at its closing flag, before the check bytes arrive, so the count is honest.

## Team profiles

92. **A profile is a `takwave://profile?...` link**, the same text in a QR code, a file or the
    clipboard, with one parser. It carries only settings the team must share; never keys,
    passphrases, radio-specific settings or the relay switch.
93. **Nothing is applied without confirmation.** Links come from outside the app, so the dialog
    lists every change, warns when encryption would be turned on, and applies only on "Apply".
    Any invalid value rejects the whole profile; unknown keys are ignored for forward
    compatibility; a newer version is refused.
94. **QR codes are drawn with ZXing core (Apache-2.0)**, generation only. Scanning is left to
    the phone's camera app or any QR reader, so the app needs no camera permission or code.
95. **Slot assignments are a table of callsigns**; a station takes its own slot only if it is
    listed, so one profile serves the whole team.

## Store-and-forward persistence

96. **Held messages and the seen-cache are saved every 30 s when they change, and on stop**, in
    app-private no-backup storage, written atomically. Messages are stored in their clear
    over-air encoding, so the file format follows the protocol. They are stored decoded even on
    an encrypting station (a send-only ECIES station could not read them back otherwise); the
    file is as private as the key files next to it.
97. **On restore, held messages are dropped if encryption was switched on or off** since they
    were saved (78), as are kinds now switched off, messages past the hold time and messages
    already repeated enough. The repeat budget counts transmissions from before the restart. A
    damaged file changes nothing.

## Hidden callsign

98. **The callsign moves inside the ciphertext; the AX.25 header carries `TAKWV-15`.** The
    placeholder is the same for every station, so the header says nothing about who sent a
    frame, while the destination stays `TAKWV` so receivers and TNCs still find TAKwave traffic.
    A per-frame random source was considered and rejected: it hides nothing more and makes logs
    harder to read. The inner address is authenticated by the AEAD tag; the outer one never was.
99. **Hidden-source packets are protocol version 1; everything else stays version 0.** Putting
    the address in front of the body changes the position of existing fields (PROTOCOL.md 8,
    rule 4). A flag bit was not an option: version-0 receivers mask the type byte, would decrypt
    successfully and could misparse the address as a body. A version they do not implement is
    dropped cleanly. Senders keep using version 0 when not hiding, so mixed fleets keep working.
100. **Encrypting stations always keep 8 bytes of a chat free for the address**, hiding or not,
    so a hiding relay can pass on any encrypted chat with exactly the same text (the rule the
    3-byte extension reserve already follows).
101. **Hidden-source traffic is relayed only by a relay that also hides**, so a relay never
    shows less protection than the author chose. Held messages are dropped on restart when
    hiding was switched (the saved protection byte is 0 clear, 1 encrypted, 2 hidden; 0 and 1
    read the same as the boolean older versions wrote, so no state version bump).
102. **No automatic clear identification.** Sending a periodic clear ID frame would undo the
    point of the feature; station identification is left to the operator, with a warning in the
    settings and in the help text.

## TAK server port

103. **The local TAK server defaults to port 8099, and 8087 is refused.** ATAK ships a built-in
    TCP CoT input on 8087 (TAKwave's default up to 0.3.0). With both on 8087, ATAK could end up
    connected to its own input, which never answers `t-x-c-t` pings, so ATAK dropped and
    re-opened the link every ~30 s even with the gateway stopped; or TAKwave could not bind at
    all, depending on which app started first. A stored 8087 is read as the new default (every
    settings write stores every field, so a deliberate 8087 cannot be told apart from the old
    default, and it is broken either way). Users must re-import the data package once.

## Radio guide

104. **The radio guide gives advice and never changes the radio or the gateway.** TAKwave has
    no CAT control of frequency, so the guide tells the operator what to set. Its choices
    (service, band, width, terrain) are stored in Settings, but the gateway does not read them.
    The only TAKwave setting it touches is FX.25, and only when the operator taps the button.
    Applying FX.25 is safe because receivers always decode it.
105. **The band plan data lives in `:core` (`radio/RadioGuide.kt`) with unit tests**, like the
    other protocol and scheduling logic, so the frequency lists are checked: every suggestion is
    in its band, and none falls on APRS, a calling frequency, MURS, GMRS/FRS, or a non-itinerant
    or 6 kHz Part 90 channel.
106. **US rules only.** Business channels are the nationwide itinerant channels from 47 CFR
    90.35 (footnotes 10 and 17). 151.955 is left out because it is not itinerant, and 151.640
    because it is limited to 6 kHz. Business band is fixed at 12.5 kHz because of the Part 90
    narrowbanding rule. Amateur frequencies follow the ARRL band plan. 70 cm has no nationwide
    packet channel, so the guide names the 445-447 MHz local-option segment and defers to the
    local coordinator. Other countries' band plans are not modeled, and the screen says so.
107. **The data deviation target is 60% of the channel's peak deviation** (3 kHz wide, 1.5 kHz
    narrow). This matches the wide-channel figure the calibration screen already used.

## KISS over Bluetooth

108. **A radio with a built-in KISS TNC is its own modem backend (`KISS_BLUETOOTH`),** not a
    Bluetooth PTT option. Radios such as the BTECH UV-PRO offer the TNC on a Bluetooth serial
    (SPP) port and do the modulation, channel access and keying themselves, so no audio path
    or PTT is involved, and such radios usually accept only one serial connection.
109. **KISS runs over any byte stream.** `KissStreamTransport` in `:core` owns framing,
    reconnecting and status reporting and is given a function that opens a `KissLink`;
    `KissTcpTransport` is that with a TCP socket, and `:app` supplies the Bluetooth link. The
    logic stays unit-tested without Android.
110. **Same Bluetooth rules as PTT (65):** only an explicitly chosen, already-paired device,
    so no scan or location permission. Without a chosen device the backend does not start.
111. **A dropped link is retried every 5 s and frames are refused meanwhile,** rather than
    disabling transmitting until a restart as Bluetooth PTT does (66). The difference is
    deliberate: here the TNC keys the radio, a frame cut off mid-way is never sent, and
    nothing can be left keyed by TAKwave. The Status screen shows "(not connected)".
112. **The standard SPP service UUID is used.** Not verified against a real UV-PRO; if a radio
    offers KISS on a different service, the connect step is the place to change (TODO.md).
    Superseded by 152, which adds fallbacks.

## P25 packet data

113. **A P25 radio is used as a data modem through its packet data service, not its voice
    path.** Feeding AFSK audio into a P25 radio's microphone would be vocoded and destroyed, and
    the radio's P25 modem cannot be driven directly. Motorola ASTRO 25 radios with the APCO
    packet data option (Q947/W947) expose that service as IP to a "mobile computer" on their
    data port, which is what TAKwave becomes. Community reports say this works radio to radio
    on conventional and simplex channels without infrastructure, at a few kbit/s.
114. **Frames travel as UDP datagrams, one AX.25 frame each.** Keeping the whole AX.25 frame
    means the gateway, the callsign identification, store and forward and encryption are the
    same as on AFSK, at a cost of about 16 header bytes. UDP, not TCP: the channel is
    broadcast, lossy and slow, and the gateway already de-duplicates and repeats. The default
    port 50125 stays clear of the ports Motorola radios use for their own services (4001 to
    4012, 8675).
115. **IP, PPP and SLIP are written in `:core`, in user space.** Android gives apps no way to
    attach a PPP or SLIP interface to a USB serial port without root. TAKwave needs only to
    send and receive its own datagrams, so a small IPv4/UDP layer plus SLIP and a minimal PPP
    client (LCP without authentication, IPCP, every control character escaped so no ACCM is
    negotiated) is enough, and it is unit-tested. PPP's FCS-16 is the AX.25 CRC, so `Crc16`
    is reused. A radio that demands PAP or CHAP is not supported.
116. **Both PPP and SLIP are offered, PPP by default.** Motorola documentation for data on
    ASTRO radios describes PPP over the RS-232 data cable; hobbyist reports describe SLIP. The
    framing must match the radio's data port setting.
117. **The serial link is a USB serial port (`usb-serial-for-android`), RTS and DTR held low.**
    A USB-to-RS-232 adapter on the radio's data cable is the reliable path; a radio whose USB
    cable appears as a CDC ACM serial device is listed too. A radio that appears as a USB
    network adapter (RNDIS) is not supported. Holding RTS and DTR low means a PTT interface
    chosen by mistake can never key a radio.
118. **Sending is paced by an air time estimate** (300 ms key-up plus the datagram at
    4 kbit/s) because the radio has a small queue: TAKwave's priority queue, not the radio's
    buffer, decides what goes next, and an emergency alert is not stuck behind a backlog. The
    same estimate feeds the channel statistics.
119. **Several destination addresses multiply air time** (one datagram each), so broadcast is
    the default and the log says so when more than one is set.
120. **FX.25, CSMA and time slots are not used with P25**; the radio does its own error
    correction and channel access. The link is reopened every 5 s after a failure, and frames
    are refused while it is down, as with KISS over Bluetooth (111): the radio keys itself and
    a frame cut off mid-way is discarded by it.
121. **The radio's data port settings are found by asking, not guessed** (`core/ip/P25Probe`).
    At each baud rate, last known first, TAKwave writes a PPP LCP Configure-Request and, for
    SLIP, an ICMP echo request with TTL 1 to the configured and the default radio address, and
    listens 1.5 s. Only a reply that passes PPP's FCS-16 with a PPP protocol number, or an IPv4
    header checksum, counts, so noise at a wrong rate and a cable echoing our own bytes cannot
    be mistaken for a radio. Worst case about 8 s for five rates.
122. **Detection must not put anything on the air.** LCP is link-local; TTL 1 means a radio
    that would route the ping (because the address is not its own) drops it instead. No ping
    goes to a broadcast address, because a radio with Limited Broadcast forwards those over
    the air. Detection never transmits on behalf of the station, so the callsign rule is not
    touched.
123. **Auto-detect is on by default and runs on every connect**, because a radio swapped or
    reprogrammed between sessions should just work, and the last result is tried first so a
    known radio costs well under two seconds. What it finds (framing, baud, the radio address
    from a SLIP ping reply, the addresses PPP negotiates) is written back to the settings; the
    running engine keeps using its own copy.
124. **A Motorola radio on USB (vendor 0x0CAD) is offered, never switched to silently.** The
    USB device filter starts TAKwave when one is plugged in, and a dialog asks before the modem
    backend changes (as with team profiles, 93). A radio that offers no USB serial interface
    gets an explanation instead. A plain USB-to-RS-232 adapter cannot be told apart from a PTT
    adapter, so for the data-cable path the operator picks the backend once and detection does
    the rest.

## APX portables (USB network)

125. **APX portables are reached over their USB network interface (RNDIS), in user space.**
    APX 6000 and 8000 portables have no RS-232 data cable; on USB they present a virtual
    network adapter. Android gives apps no way to bring such an adapter up as a system network
    interface, so TAKwave drives it with `UsbDeviceConnection`: RNDIS control messages on
    endpoint 0 and data on the bulk endpoints (`app/usb/UsbNet.kt`), with the protocol logic
    (RNDIS messages, Ethernet, ARP, DHCP) in `:core` and unit-tested against a simulated radio.
    CDC-ECM is handled too, because it costs little and some devices use it. The existing
    IPv4/UDP layer and the transport are reused unchanged above it.
126. **Addresses come from the radio's DHCP server when it has one, else from the settings.**
    A computer plugged into an APX normally gets its address that way. Three DHCP attempts
    2 s apart, sent with IP TTL 1, then the configured addresses. The radio's address is the
    DHCP router (else the server identifier); its MAC comes from ARP. What was learned is saved
    like PPP's negotiated addresses (123).
127. **All traffic goes to the radio's MAC address, broadcasts to the Ethernet broadcast.**
    The radio is the only other station on the link and routes over the air, so there is no
    routing table; ARP requests for the phone's address are answered so the radio can send.
128. **A USB network radio wins over a serial port** when the P25 device is "Automatic", and an
    RNDIS device (which the serial library also matches as CDC) is listed once, as a network
    radio. Each read is exactly one bulk transfer (RNDIS may batch several frames in one); writes
    that are a whole number of USB packets get one pad byte instead of a zero-length packet.
129. **RNDIS keep-alives are answered** by polling the control channel once a second; the
    interrupt endpoint is not used. HALT is sent on close.

## MOTOTRBO (DMR) data

130. **MOTOTRBO radios are their own modem backend (`DMR_DATA`), reusing the P25 transport.**
    On USB they present the same kind of network adapter as an APX, and their data service is
    plain IP, so `P25DataTransport`, `EthernetIpLink` and `UsbNetDevices` carry them unchanged.
    A separate backend (rather than a "system" switch inside P25) keeps the settings honest:
    MOTOTRBO has no serial PPP/SLIP path and is addressed by talkgroup and radio IDs, not by
    IP addresses typed by hand. The over-air TAKwave format is unchanged.
131. **Destinations are entered as DMR IDs and mapped the MOTOTRBO way** (`core/ip/DmrIp`):
    radio *r* is CAI network.*r* (default 12), talkgroup *t* is CAI group network.*t*
    (default 225). Both networks are settings because CPS lets them be changed. The default
    destination is talkgroup 1: one group data call reaches every radio with that talkgroup in
    its receive group list, so it plays the part of P25's limited broadcast.
132. **Talkgroup (multicast) datagrams go to the radio's MAC, not the Ethernet broadcast**
    (by default; `EthernetIpLink` `MulticastDelivery.RADIO`, see 145). MOTOTRBO documentation has the computer route
    225.x.y.z through the radio like any remote network; whether the radio would also accept
    them as Ethernet multicast or broadcast is unknown, while unicast to its MAC is what any
    router accepts. P25 keeps the old behaviour.
133. **DMR pacing is 500 ms key-up plus the datagram at 1.2 kbit/s.** One DMR timeslot carries
    about 2.4 kbit/s raw at rate 3/4, less once the data header, CSBK preambles and channel
    access are counted. Erring slow keeps the radio's queue empty so TAKwave's priorities hold.
    The estimate still counts the full 28-byte IP/UDP header even though the radio can
    compress it, for the same reason.
134. **Addresses come from the radio's DHCP server by default** (MOTOTRBO radios run one on USB,
    handing out 192.168.10.2 with the radio at 192.168.10.1), saved like APX's (126). With it
    off, the configured addresses are used.
135. **A plugged-in Motorola radio is told apart by its USB product name**: "TRBO", "XPR" or
    "DMR" means MOTOTRBO, "APX", "ASTRO" or "P25" means P25, a serial link always means P25.
    Otherwise the dialog asks. Both families use vendor 0x0CAD; the product ids are not known
    yet, so no id table is guessed.
136. **Amateur DMR radios are not a backend.** AnyTone, Ailunce, TYT and similar radios have
    no way to pass packet data to a computer, so there is nothing to connect to; the help text
    points them to analog FM. Driving an MMDVM hotspot directly was considered and left out:
    every station would need its own hotspot of about 10 mW, and the handhelds still could not
    deliver data to a phone.
137. **No MOTOTRBO text-message (TMS) or location (LRRP) bridge yet.** Translating ATAK chat
    to radio text messages, and radio GPS reports to map positions, would let DMR radios
    without TAKwave take part, but it is a second over-air format. It waits for captures from
    a real radio so it is built against the actual bytes rather than from memory.

## More digital radios

138. **Hytera is a second make inside the DMR backend, not a backend of its own.** Its USB
    cable presents the same kind of network adapter and its data service maps IDs to addresses
    the same way, so only the network numbers differ (`DmrVendor`, radios 10 by default).
    Switching the make resets the networks to that make's values. The Hytera values were
    written without documentation at hand and are flagged as a guess in the UI and TODO.
139. **P25 radios from other makers use the existing P25 backend unchanged.** The backend
    already accepts any USB network radio or USB serial port, and auto-detect asks the radio
    for its addresses. Only Motorola radios (vendor 0x0CAD) open the setup dialog when plugged
    in, because no other maker's USB ids are known; the others are chosen in Settings.
140. **D-STAR and NXDN share one backend (`SERIAL_DATA`): a radio whose data port passes bytes
    over the air.** For TAKwave they are the same thing, a byte pipe through a radio that keys
    itself; only the speed differs. The radio type picks the pacing (`SerialDataProfile`) and
    the help text. The link is a USB serial port (any port of a multi-port bridge, since the
    IC-705's data port is its second) or a Bluetooth serial link, reusing the KISS-over-stream
    link handling (`KissStreamTransport`).
141. **Frames on a byte pipe carry their FCS inside KISS** (PROTOCOL 10.2). Unlike a TNC or an
    IP stack, these channels do not promise to drop damaged bytes, and a wrong position on the
    map is worse than a lost one. The AX.25 FCS is reused rather than inventing a check, and
    KISS gives resynchronisation for free.
142. **Pacing is conservative per radio type**: D-STAR slow data 900 bit/s, DV Fast Data
    2.8 kbit/s, NXDN 1.8 kbit/s, plus 400-500 ms key-up. Icom and Kenwood radios buffer only a
    little serial data before transmitting, and TAKwave's queue must stay in charge.
143. **No detection or dialog for Icom, Kenwood or Hytera radios on USB.** Their USB ids and
    menus were not verifiable while this was written; the operator picks the backend.

## Hedges for untested radios

The digital radio backends were written without the radios, so each assumption most likely to
be wrong got a fallback the operator can switch to, instead of a code change after field tests.

144. **A text framing for byte-pipe radios, always decoded** (PROTOCOL 10.2). If a D-STAR
    slow-data path or an NXDN data port turns out not to be 8-bit clean, or to send data only
    line by line, `TW1:` + Base64 lines get through using printable ASCII only, at a third more
    air time. Receivers read both framings at once, so a team can switch one station at a time.
    After 5 damaged frames the engine says so once and points to this setting.
145. **Where talkgroup datagrams go on the USB cable is a setting** (`MulticastDelivery`): the
    radio's MAC (default; what a router accepts), the IPv4 multicast MAC (what a Windows PC,
    which MOTOTRBO's tools were written for, would send), or the Ethernet broadcast (the old P25
    behaviour, still P25's default). Only the cable changes, never the air format.
146. **DMR destinations can be typed as IP addresses** that replace the computed talkgroup and
    radio addresses, for radios (Hytera especially) whose numbering differs from the defaults.
147. **Pacing can be set by hand** for every digital radio backend, one data rate and key-up
    pair shared by them, defaulting to the radio type's estimate. The log says which is in use.
148. **A raw-data log, off by default.** For P25 and DMR it reports every datagram that is not
    TAKwave's (port, addresses, first 48 bytes as hex); for serial radios raw received bytes
    (at most 20 chunks a minute), damaged frames and foreign text lines. That is what is needed
    to fix a radio that does not work, and to build the MOTOTRBO text and location bridge (137)
    later from real captures. It stays on the phone; the UI warns that it holds received traffic.

## More Bluetooth

149. **Bluetooth LE TNCs use the BLE KISS service, inside the existing `KISS_BLUETOOTH` backend.**
    Mobilinkd's TNC4 (and newer TNC3 firmware, and other BLE TNCs) offer KISS on a GATT service
    (`core/io/BleKiss`): the app writes the KISS byte stream to one characteristic and gets the
    TNC's stream as notifications of another. `app/ptt/BleKissLink` turns that into a `KissLink`
    (notifications feed `core/io/ByteQueueInputStream`; writes are split to the negotiated MTU and
    acknowledged one at a time), so `KissStreamTransport` does framing, reconnecting and status
    exactly as for classic serial. A link setting picks classic, BLE or Automatic (BLE for an
    LE-only or unpaired device, else classic then BLE). Not verified against a real TNC.
150. **BLE TNCs that are not paired are found with Android's companion device chooser**
    (`CompanionDeviceManager`, filtered on the BLE KISS service UUID). The system scans and the
    operator picks, so the rule of 65 holds: TAKwave never scans, and needs neither the scan nor
    the location permission. A device picked there may be connected like a paired one; any other
    unpaired device is still refused.
151. **P25 packet data may use a Bluetooth serial adapter on the radio's RS-232 data cable.**
    PPP/SLIP and the transport are unchanged; only the byte stream differs. Auto-detect finds the
    framing only, at the stored rate, because the adapter's own setting fixes the line rate and an
    RFCOMM socket cannot change it. The link is reopened 500 ms after detection, as some adapters
    refuse an immediate reconnect.
152. **Classic serial connects try more than the standard secure SPP socket.** First SPP with an
    encrypted link, then SPP without encryption (some adapters refuse the first), then, for data
    links only (KISS, digital radio data), up to three vendor-specific serial services from the
    device's cached SDP record (refreshed in the background when missing). PTT never tries vendor
    services, so key and unkey commands only ever go to a standard serial port (65). The log says
    which service worked when it was not the first. This replaces the single UUID of 112.
153. **Supported radios are recognised by their Bluetooth name, as advice** (`core/radio/
    BluetoothRadios`): the picker explains how the radio is best used (UV-PRO, GA-5WB, VR-N76 and
    TH-D74/D75: built-in KISS TNC; Mobilinkd TNC4: BLE; IC-705 and ID-52: D-STAR data) and offers a
    button that sets it up. Nothing changes until tapped, an unknown name gets no hint, and the
    setup guide only explains (its steps follow the radio setup page).
154. **Two more Bluetooth PTT presets**: Kenwood TH-D74 / TH-D75 (`TX`/`RX` with CR) and Icom
    IC-705 CI-V at its default address A4 (`1C 00 01` / `1C 00 00`). Presets are stored by name,
    so existing settings are unaffected.

## Radios that key themselves

From the first field test with an APX 8000: the USB link came up, the radio took every packet
and never keyed (its data profile was in FNE mode with Limited Broadcast off), and the app showed
TX log lines, "Sent: 5 new" and air time as if it had.

155. **A successful send to a radio or TNC that keys itself means "handed over", and the UI says
    so.** KISS, P25, DMR and serial-data transports get no word back on whether the radio
    transmitted, so `RadioStatus.linkUp` (null for the soft modem) replaces the RF state there:
    a LINK UP / NO LINK badge instead of IDLE, no input level meter, "Handed to the radio"
    instead of "Sent", the air time marked as an estimate, and one log line at start explaining
    what TX means. The log kind stays TX; a second kind would split filters and exports for
    little gain.
156. **ICMP errors about TAKwave's own datagrams are reported, not dropped**
    (`P25DataTransport.onUndelivered`, `Ipv4.icmpError`). It is the only feedback a P25 or DMR
    radio can give. An error counts as ours when the datagram it quotes is UDP to the configured
    port. The first report of each kind is a warning with a pointer to the help text; repeats go
    to the log only, and each one counts as a failed packet (it was already counted as sent, and
    its air time estimate stays, because whether it was transmitted is not known). The message
    names the reporter: the radio's cable address, or another address, which may be the radio's
    air-interface address or a host beyond it, so nothing is concluded from that. A radio that
    drops packets silently still looks healthy; that cannot be fixed from the phone.
157. **The broadcast default stays.** The APX has a Limited Broadcast setting for exactly
    this: after the tester changed Packet Data Mode from FNE to Repeated and checked Limited
    Broadcast, the radio transmitted TAKwave's datagrams to 255.255.255.255. Whether a second
    radio delivers them to its phone is still to be confirmed (TODO).

## Gateway lifecycle

158. **A new engine waits for the old one to release its devices; restarts use no fixed delay.**
    Stopping closes the TAK port, the audio, PTT and USB or Bluetooth links on a worker thread,
    and a Bluetooth or USB close can take longer than the 800 ms the restart buttons used to
    wait. The stopped engine is kept in `AppContainer.stoppingEngine` until the next service has
    seen it finish (`RadioEngine.awaitReleased`, at most 5 s, after `startForeground` so Android's
    foreground deadline is never at risk). `TakwaveService.restart` runs on an app-wide scope so
    a restart started from a dialog completes even if the dialog goes away.
159. **Start and stop are serialized inside the engine.** The start thread assigns the transport
    and starts the worker threads while holding a lock that the release also takes, and a start
    that `stop()` overtook releases what it opened itself. The service also ignores a second
    start request while the first is still setting up, so the Start button, a restart and a USB
    attach arriving together can never build two engines fighting over the same port and radio.

## Catch-up for late TAK clients

160. **A TAK client that connects gets the picture heard on the air so far** (`core/gateway/
    CatchUp`), as it would from a TAK server: the newest position of each station until its
    stale time, markers for 3 hours (the seen-cache's time) and alerts until canceled or stale.
    Before this, ATAK starting after TAKwave, or reconnecting after a link drop, showed an empty
    map until every station reported again, and markers heard meanwhile were lost for good.
    Positions are rebuilt with the times they arrived with, so a catch-up never makes one look
    fresher than it is. **Chat is not replayed**: whether ATAK drops a GeoChat message it already
    has is not verified (TODO), and doubled lines in a conversation are worse than a missed one
    that store and forward can still bring back. At most 128 events per connect, queued before
    the client receives live traffic, which leaves room in its 256-event queue (61). Kept in
    memory only; a gateway restart starts empty. Only traffic heard on the air is included;
    events from other local clients are relayed live as before (25).

## Alert notifications

161. **An emergency alert heard on the air raises a heads-up notification** on its own
    high-importance channel ("Emergency alerts heard"), not just a line in the low-importance
    gateway notification. ATAK raises its own alarm, but only while it is connected and in
    front of the operator; a gateway in a pocket with ATAK closed would otherwise show an alert
    nobody sees. Each alert (by uid) alerts once; the author's 30 s repeats only refresh the
    text silently. The notification is removed when the alert is canceled, after the half hour
    the Status screen shows it for, or when the gateway stops. It deliberately is not an alarm
    category and does not bypass Do Not Disturb. Operators who find it redundant with ATAK
    silence the channel in Android's settings. Own alerts get no heads-up (the operator raised them).

## Device transfer

162. **Backup and device-to-device transfer are both off** (`res/xml/data_extraction_rules.xml`
    excludes every domain). For apps targeting Android 12 or later, `allowBackup="false"` (49)
    only stops cloud backup; a phone-to-phone transfer would still have copied the key files and
    the passphrase to the new phone. Keys must be loaded again on a new phone, by design.

## Failed sends

163. **A frame only counts as sent once the transport says it went out.** The gateway hands out
    the next frame (`Gateway.nextFrame`) and the engine reports back (`onSent` /
    `onSendFailed`). Before, taking a frame off the queue counted as sending it: a failed send
    lost the message and marked every station in range as having it, so store and forward never
    sent it again. Now a failed fresh message goes back on the queue with its original age (it
    still expires 2 minutes after the client sent it) ahead of others of its priority,
    unless a newer version of the same marker or position is queued by then; it is dropped
    after 5 failed sends, so a frame that can never go out (longer than the TX timeout) is not
    retried for the whole 2 minutes. A failed repeat or relay records nothing and is due again
    10 s later. A failed position report hands its report counter back, so receivers do not
    count a report that never existed as missed. While a transport reports its link down
    (`FrameTransport.linkUp`: KISS TNC, P25/DMR and serial data radios; always up for the soft
    modem) the engine does not take anything off the queue at all and logs once how many
    messages are waiting; the Status screen's TX queue count shows them. `pollFrame` (take and
    count as sent) stays for callers whose send cannot fail, such as the tests.

## Engine robustness

164. **Refused client events are reported in the packet log, rate-limited.** `ClientOutcome.
    rejected` marks events a client meant for the air that cannot go out: unreadable CoT (bad
    XML, no uid/type, position missing or out of range), an incomplete GeoChat, an alert type
    that is not carried, no callsign, a full queue. They used to reach only `Log.d`, so ATAK
    showed a sent message that never left the phone with no trace on the device. Routine
    filtering (pings, traffic that came from RF, CoT types TAKwave never carries) stays out of
    the log: ATAK sends those constantly. One INFO line per reason per 10 s (`NoteThrottle`,
    64 reasons tracked), with the count held back since the last one, so a misbehaving client
    cannot push everything else out of the 500-line log.
165. **A failed audio input is reported and reopened.** Before, the soft modem's receive thread
    ended on the first read error and nothing said so. Now it closes the input, shows the
    reason as a Status warning and a log line (input level 0, "audio input failed" after the
    radio name) and reopens the input through `reopenSource` after 1, 2, 5, 10 and then every
    30 s, preferring the chosen device. While the input is down the channel counts as clear:
    TAKwave keeps transmitting without carrier sense rather than going silent, which is what the
    dead receiver did before too (its carrier detect froze). A transport without
    `reopenSource` reports the failure and stays down.
166. **Audio aborts are only cleared before keying, and keying re-checks for a stop.**
    `AudioSink.begin()` clears an earlier abort at the start of each transmission, under the
    transmit lock, before the watchdog is armed and PTT keyed; `write` no longer clears it. An
    abort from the watchdog, a USB detach or a lost Bluetooth PTT that lands between keying and
    the first audio therefore still stops the audio. After keying, the transport checks again
    that it has not been closed and, if it has, sends nothing and releases PTT in its `finally`.
    Also: a client reader or writer thread that hits an `Error` (not just an `Exception`) now
    logs it and drops only that client instead of taking the app down, and "Send test PLI" is
    refused while no local position is known instead of sending 0,0.

## Settings that save what you see

167. **Settings are saved in the settings store's own scope, and a number only when the whole
    entry is valid.** Saves used to run in the coroutine scope of the screen or dialog that
    started them, so closing it right away (Apply in the team profile dialog, Back on a page)
    cancelled the save; Apply lost the profile most of the time. `SettingsStore.launchUpdate`
    runs them in a scope that outlives screens, on the main thread so they keep their order.
    Number fields used to store every valid prefix while typing (9 on the way to 99, 7000 on the
    way to 70000), so an entry that ended invalid left a value the operator never chose. They
    now store when the operator leaves the field, presses Done or leaves the page, and only
    when the whole entry is valid (`core/settings/IntField`); the error then says which value is
    kept. Text fields still store on every keystroke (any prefix of a host or passphrase is as
    valid as the whole), and every field follows a stored value changed elsewhere, such as by a
    team profile, unless the operator is typing in it. A blank KISS host is refused at Start,
    restart and in the setup guide (`Settings.startProblem`) because the socket library treats
    it as the phone itself.
168. **ECDH and ECIES have separate key slots.** Both modes used one private and one public key
    file, so switching from ECDH to ECIES silently turned the ECDH peer's public key into the
    "team public key" and the operator's own private key into the "team private key": packets
    were then encrypted to the peer alone, with no warning. Each mode now has its own two files
    (`ecdh-private.pem`, `ecdh-peer-public.pem`, `team-public.pem`, `team-private.pem`). Two
    alternatives were rejected: clearing keys on every mode change (a quick look at the other
    mode, or a team profile that changes the mode, would delete keys the operator still needs)
    and a confirm dialog on switching (it still left one set of files meaning two different
    things). Files imported with 0.4.1 or earlier carry no record of their mode; they are given
    to the pair mode that is selected when Security is next opened or the gateway next starts,
    which is the mode they were imported for unless the operator switched modes before
    updating. A slot that already holds a key is never overwritten. Key contents are never
    logged or shown; only the existing non-secret descriptions and public key ids are.
169. **Hand-set pacing belongs to the radio it was set for.** `radioDataBps` and `radioKeyUpMs`
    were one pair shared by every digital backend, so 9600 bit/s tuned for a P25 radio would
    pace a 1200 bit/s D-STAR radio picked later and overrun it. Every settings change now drops
    the overrides when the radio they belong to (`Settings.radioPacingScope`: the backend, plus
    the radio type for D-STAR/NXDN) changed in the same edit, unless that edit set them too.
    One pair is kept rather than one per radio: an operator rarely switches between digital
    radios, and defaults are the safe thing to fall back to.

## Calibrate and status details

170. **Calibrate sets the TX level, and asks for a restart instead of changing a running
    gateway.** The setup guide and help promised "fine-tune it later under Calibrate levels",
    but the level was only in Settings. Calibrate now has the level slider and TXDELAY next to
    the test tones. The gateway reads its settings when it starts (TODO: live settings changes)
    and renders each tone with that level, so a change made while it runs is saved and a
    "Restart gateway now" button appears under the slider; the next tone after the restart uses
    the new level. Changing a tone that is already playing would need the engine to apply the
    level live, which is a larger change for later. In the same round every nudge got a
    persistent close: the Battery card on Status has "Not now" (`batteryPromptDismissed`), and
    the exemption stays reachable from the setup guide's permissions page. A placeholder
    callsign (N0CALL) is warned about on Status, in Settings and in the guide but not refused:
    acoustic desk tests use it, and the transmit rules already require a valid callsign.

## Receipts

171. **Receipts are one new message type (5) with two kinds, not acknowledgments of every
    frame.** Decision 70 rejected acks because they "would cost a frame per recipient per
    message on a 1200 baud channel". Receipts answer that cost three ways. They exist only where
    the information is worth air time: an alert (the person in distress needs to know someone
    heard) and, opt-in, chat. They are per raising or per burst, not per frame: an alert repeated
    every 30 s for ten minutes (20 copies, about 14 s of air) gets one receipt per hearing station
    (about 0.6 s each), and up to 16 chat messages share one receipt frame. And they are small: 22
    bytes for an alert receipt with position and callsign, 4 + 4n for n chat messages, so a
    40-byte frame (about 0.6 s with TXDELAY) against 0.7 s for the alert itself and 1 to 2 s for a
    chat message. The type is additive (PROTOCOL.md 8): older receivers drop it as an unknown type,
    so mixed fleets keep working and only lose the receipts. Receipts are never relayed, repeated
    or answered (no extension is sent; a receipt with a hop count is dropped; `RepeatStore` never
    holds one), are sent only for traffic heard on the air with the same protection the station
    uses (an encrypting station never answers a clear alert with something its author cannot
    read, nor in clear text), never for the station's own traffic (its local clients' uids are
    remembered), and only with a callsign like everything else. Duplicate detection now keys on
    the sending station too: two stations' chat receipts can be byte-for-byte identical, and the
    old 5-second payload-only check dropped the second one. A multipath or digipeated copy keeps
    its source, so it is still caught.
172. **Alert receipts are on by default, once per raising, after 1 to 6 s at random.** Every
    station that hears an alert answers it, so they must not all key up together the moment the
    alert ends; the random delay plus carrier sense spreads them out. A station answers a uid again
    only after hearing the alert canceled and raised again, or after 10 minutes without hearing it
    (it was out of range and the author learns it is back); the author's 30-second repeats,
    relayed copies and kind changes get nothing. The receipt carries the station's TAK callsign
    and position (from its local client), so the author sees "BRAVO (N0BBB) heard your 911 Alert,
    3.0 km NE" without having heard BRAVO's position reports. The author's alert behavior is
    unchanged: it repeats until canceled, because a receipt from one station says nothing about
    the others. **ATAK is told with a GeoChat line** in All Chat Rooms from "TAKwave" (uid
    `TAKWAVE-RECEIPTS`), placed at the hearing station's position. That is the one thing stock
    ATAK shows from a TAK server connection without a plugin, with a notification, and it is
    what TAKwave already builds for every chat heard on the air. Rejected: a chat delivered or
    read receipt (`b-t-f-d`/`b-t-f-r`; ATAK applies those only to chat lines it has, by message
    id), another `b-a-*` event (it would raise a second alarm), and a map marker per hearing
    station (clutter, no notification). Downside: the line sits in All Chat Rooms, and a reply
    typed there goes on the air like any chat. The notice carries the `__takwave` mark, so a
    client echoing it back never puts it on the air.
173. **Receipts name messages by a 4-byte short id**: the first four bytes of the SHA-256 of the
    alert uid or chat message id. Full ids are 9 to 49 bytes, which would make a 16-message
    receipt bigger than most chat messages; 2 bytes would collide noticeably (an author holding
    64 messages would see a stray match about once in a thousand receipts). With 4 bytes a short
    id from someone else's traffic matches one of an author's 64 tracked messages about once in
    67 million ids. A collision is harmless and needs no handling beyond documenting it: the
    author shows one message as confirmed by one station, or does not repeat it to that one
    station, exactly as if that station had confirmed it. Alert and chat ids are matched only
    against their own kind. SHA-256 is in every JVM and needs no dependency.
174. **Chat receipts are opt-in (off by default), batched and rate-limited, and they feed store
    and forward.** A station with "Confirm chat messages" on answers chat for All Chat Rooms or
    addressed to one of its own clients (not named group rooms: it cannot know their members),
    once per message id, and once more only when the author itself sends the message again (hop
    count 0 with an age, which means the author never heard the first receipt). Receipts wait 8 to
    12 s after the first is due and go out together, at most 16 ids per frame, one frame per 15 s
    and 12 per 10 minutes (at most about 11 s of air time per station per 10 minutes, 1.8% of the
    channel); ids that could not go out within 5 minutes are dropped. The payoff is in store and
    forward: a station that confirmed a message counts as having it (`RepeatStore.onReceipt`), so
    hearing it later triggers no re-send, a re-send pending only because it was heard is called
    off, and relays holding the message skip it too. Today a station that heard a message but was
    silent for 3 minutes around its transmission (a listener with no TAK client reporting, PLI off
    or slow, or simply quiet) is re-sent every held message the next time it transmits: 0.85 s for
    a short chat, up to 2.2 s for a full one, each also using one of the 6 repeats per 10 minutes
    that stations which really missed it need. With receipts it costs one batched receipt (0.5 s
    for one message, 0.9 s for 16) instead. Break-even is one prevented re-send per one or two
    receipts. On a busy net where every station reports its position every minute, receipts
    prevent nothing (everyone is already covered by presence) and are pure cost, one frame per
    station per burst; that is why they are off by default. The numbers are computed from frame
    sizes, not measured on a real channel.
175. **Delivery is shown to ATAK as a GeoChat delivered receipt (`b-t-f-d`), once per message.**
    This follows ATAK-CIV's own `GeoChatService`: a `b-t-f-d` event whose uid is the message id;
    ATAK looks the message up by that id and raises its status to delivered. ATAK keeps one
    status per message, so only the first station's receipt is passed on; who else received it
    is on TAKwave's Status screen ("My chat messages") and in the packet log. Not verified with a
    real ATAK (TODO): ATAK itself sends delivered receipts only for direct messages, so whether
    it shows the delivered state for an All Chat Rooms message is unknown, and its status order
    ranks "pending" above "delivered", so a message ATAK still shows as pending may ignore it.
    ATAK's own `b-t-f-d`/`b-t-f-r` events from a client are still not carried over the air.

## Live settings

176. **Settings that are safe to change while running take effect on their next use; the rest
    on restart.** The gateway used to read every setting once at start. Now the service collects
    the settings flow while the engine runs and hands every change to one function,
    `RadioEngine.applyLiveSettings`, which applies only the values in `core/settings/LiveTuning`
    (mapped in `data/LiveSettings.kt`): PLI interval, minimum interval, distance and turn; store
    and forward (re-send, relay, hold time, most repeats, gap, budget); TXDELAY, TXTAIL, TX
    audio level, TX timeout, slot time, persistence, busy threshold, FX.25, time slots and GNSS
    time. Each part takes the new values through a setter (`Gateway.reconfigure` for the PLI
    scheduler and the store-and-forward limits, `SoftModemTransport.reconfigure` for the
    modem) and uses them from its next decision: the next PLI check, the next repeat, the next
    frame or tone. A transmission already on the air or waiting for the channel keeps the
    values it started with, including its TX timeout, so a change can never cut a key-down
    short or stretch it. Tightened store-and-forward settings drop held messages the new limits
    no longer allow (relay or re-send switched off, past the hold time, repeated enough), which
    is what a restart did, so the relay limits are never weaker live than after a restart.
    Start-only, because changing them means reopening devices or sockets or changing what the
    station is: callsign and SSID (the gateway's source address, slot from callsign, held
    messages), TAK port and LAN access, the radio interface and everything about it (KISS host,
    Bluetooth and USB devices, P25, DMR, D-STAR and NXDN settings, pacing, raw data log), audio
    devices, PTT, and encryption (mode, cipher, passphrase, keys, hidden callsign). Rebuilding
    those live would mean a restart in all but name. The engine keeps its own copy of the
    settings it runs with: the start snapshot with the live values as last applied and what
    auto-detection learned (P25 baud, framing and addresses, DMR addresses), so start-only
    values read by reconnects never change mid-run. Each applied change is logged
    ("Applied without restart: PLI interval 60 s → 20 s").

177. **"Restart gateway now" is offered only when a saved change needs it, and says which.**
    `RadioStatus.settings` carries what the running gateway uses; Settings compares it with the
    stored settings (`Settings.restartChangesFrom`, ignoring live values and the settings the
    gateway never reads) and shows "Restart to apply" naming the groups that differ (for
    example "Callsign and SSID, TAK server port and LAN access"). Without such a change the card
    says that changes take effect right away. A start-only value missing from the named groups
    still asks for a restart, as "Other settings" (`core/settings/RestartCheck`), so a setting
    added later cannot silently stay unapplied. The Security page keeps the restart on offer
    while encryption is on, because imported key files are not settings and are read at start.
    Changing back to the running value makes the prompt go away. The team profile import says
    whether some of its changes need a restart. Picking a detected P25 or DMR radio still
    restarts a running gateway by itself (it changes the radio interface).

178. **Calibrate's TX level and TXDELAY apply to the next tone and packet.** This replaces the
    restart button of decision 170: the level slider saves on release and the next calibration
    tone is rendered with the new level; a tone that is playing keeps its level. TXDELAY applies
    from the next packet (the test PLI, for example); the tones have no preamble. Each tone's log
    line says the level it was sent at ("Calibration tone MARK for 5 s at 80% level"), so the
    operator can tell which setting a measurement belongs to. The test packet text no longer
    says it is sent at 0,0 without a position: since the test PLI is refused until a TAK client
    has reported a position, the text says so.

## After-action export

179. **The export records its own bounded session history instead of reading the gateway.**
    `core/export/SessionRecorder` is fed every received frame's `RfOutcome` and the gateway's
    own position from three one-line hooks in `RadioEngine` (start, receive, status publish),
    and lives in `AppContainer`, so the last session can still be exported after the gateway is
    stopped (it is reset when the gateway starts again and is not kept across a process
    restart). The gateway's heard table keeps only the last position, and changing it would
    touch the over-air path for an export feature. Memory is capped: 128 stations (the least
    recently heard is dropped), 500 positions per station and for the own track (oldest
    first, counted in the export), 200 markers and alerts, about 3 MB at worst. Only
    positions a station reported about itself become track points (direct position reports
    and direct alerts); a relayed copy describes another station, so it becomes a waypoint
    marked "relayed via" the relay. The own track adds a point when the position moves about
    a meter or every 5 minutes while still.
180. **GPX 1.1, plain KML 2.2 and RFC 4180 CSV, written by pure formatters in `:core`.**
    `AfterActionFormat` builds the files as strings with no Android or XML library, so the
    escaping is unit-tested: XML text is escaped and characters XML 1.0 cannot carry are
    replaced (callsigns and marker names come off the air); CSV quotes commas, quotes and line
    breaks and defuses text a spreadsheet would run as a formula. Times are UTC ISO 8601 to the
    second. KML uses a LineString per track with a TimeSpan (per-point times are in the GPX)
    and no `gx:` extensions or icon URLs, so ATAK and Google Earth open it offline. The CSV's
    "copy" column (relayed, relay, resend) is read from the markers the engine already writes
    into log summaries rather than adding fields to every log call. Files go through the
    existing `Sharing` FileProvider path (one cached file per kind) or the system "Save to"
    picker (`CreateDocument`); the Log screen's Export now opens the same dialog, with the
    plain text log as one of its choices. The recorder never sees settings or keys, so no
    export can carry them.

## Scanning team profiles in the app

181. **In-app QR scanning uses CameraX and ZXing, not a Play services scanner.** The owner
    approved adding AndroidX CameraX (Apache-2.0: `camera-camera2`, `camera-lifecycle`,
    `camera-view` 1.7.0) and the CAMERA permission for this. ZXing core, already used to draw
    the profile QR code, now also decodes: `core/qr/QrDecoder` takes one frame's Y plane
    (PlanarYUVLuminanceSource, QRCodeReader, so only QR codes) and is unit-tested with codes
    ZXing generates, including a rotated code, row padding and a Y plane without the last row's
    padding. ML Kit and the GMS code scanner were not options (FOSS rule, `checkFossDependencies`
    still passes). Cost: the release APK grows by about 1.3 MB (CameraX code plus two small
    native helper libraries per ABI). The camera feature is declared `required="false"` so
    phones without a camera still install; the button is hidden there.
182. **Camera access is asked for only when Scan QR code is tapped, and a scan never applies
    anything.** A short in-app explanation comes first; a refusal leaves a note with an "Open
    app settings" button (Android stops showing its own prompt after two refusals) and points
    to Paste and Load from file. The camera is bound only while the full-screen scanner is open
    and released when it closes; frames are copied, decoded and dropped on a background thread.
    A `takwave://` result goes into `AppContainer.pendingProfile`, the same path as Paste, so
    `TeamProfile.parse` and the review dialog validate it and nothing changes without Apply;
    any other content shows "not a TAKwave team profile" with a short printable preview and
    scanning goes on. The preview is a TextureView (`COMPATIBLE`): inside a Compose dialog a
    SurfaceView's hole is painted over by the dialog's background.

## Team profiles by NFC

183. **Phone to phone by Host Card Emulation, as an NFC Forum Type 4 Tag.** Android Beam (NFC
    peer to peer) was removed in Android 10, so the sharing phone emulates a read-only Type 4
    Tag (NDEF application AID D2760000850101, CC file E103, NDEF file E104) holding one NDEF
    URI record: the profile's takwave:// link. Any NFC phone reads that like a sticker, with no
    TAKwave-specific protocol. The APDU state machine and a reader that runs the same exchange
    (`core/nfc/NfcType4.kt`) are pure and unit-tested end to end with APDU byte arrays,
    including order checks, bounds on offsets and lengths, refused writes and an NLEN that
    claims more than the CC allows. The owner approved the NFC permission and the optional
    `android.hardware.nfc` / `android.hardware.nfc.hce` features (`required="false"`).
184. **The phone answers NFC readers only while Share by NFC is open and visible, and only with
    that profile.** `ProfileHceService` is `android:enabled="false"` in the manifest; opening
    the share window builds the tag for the profile shown and enables the component, and
    closing it, leaving the app (the activity pausing) or switching to "Write to a tag"
    clears the tag and disables it again. The app also disables it at every process start, so
    a share open when the process died answers no reader after the next start; until then a
    reader that wakes the service gets "file not found", since no tag is set. The AID group is
    in the "other" category, so it never takes over payment routing. A profile never contains
    keys (TeamProfile has no field for them); the share window repeats the QR dialog's note
    that the encryption mode is included without keys.
185. **Receiving by NFC uses the same review as Paste, through two doors.** An
    `NDEF_DISCOVERED` filter for `takwave://profile` lets Android's own tag dispatch open TAKwave
    with the link (reader on its home screen); the link goes through the same handler as a
    `VIEW` link. While Settings > Station & TAK is open, NFC reader mode is on, so the tap is
    not lost to another app; it reads the tag as Ndef, or as IsoDep with the Type 4 reader
    when Android offers only that. Reader mode is off while Share my setup is open, because it
    stops the phone from acting as a tag. "Write to a tag" writes the same single URI record
    (checking the tag's size and that it is writable) for teams that prefer a sticker. All three
    paths set `AppContainer.pendingProfile`; nothing is applied without Apply.

## What's new after an update

186. **The in-app "What's new" text is the fastlane store changelog, built into the APK.** A
    Gradle task per variant (`GenerateWhatsNew` in `app/build.gradle.kts`) copies
    `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` byte for byte to the assets
    as `whatsnew/<versionCode>.txt` and writes `whatsnew/index.txt` ("<versionCode>
    <versionName>" per line, in code order; no timestamps or paths, so builds stay
    reproducible). The store and the app can never disagree, and nothing is written twice.
    Names come from a small committed map, `app/whatsnew-versions.txt`, because a heading like
    "Version 0.4.1" needs the name and the changelog files only carry the code; parsing
    CHANGELOG.md or tags was more machinery than one line per release. The build fails when a
    changelog has no name, or when the current code's name differs from `versionName`, so a
    missed release step shows up at once. Release candidates have no changelog and so no
    popup.
187. **When it shows.** `Settings.lastSeenVersionCode` (UI only, ignored by the restart check)
    holds the last code seen; the choice is `core/whatsnew/WhatsNew.onLaunch`, unit-tested.
    Nothing stored and the setup guide not finished is a fresh install: recorded silently.
    Nothing stored but the guide finished is an update from a build before this feature: only
    the current version's notes (all of them since 0.1.0 would be a wall of text). Otherwise
    every code after the stored one up to the current one that has notes, newest first, each
    under "Version <name>". Never over the setup guide (a pending popup waits for it to finish)
    or another dialog; the code is stored only when the dialog is closed, so a crash or kill
    before reading shows it again; a downgrade or an update without notes is recorded silently.
    About > What's new shows the latest two notes up to the installed code at any time. The
    title names the installed version only when its own notes are shown: on a release
    candidate About shows the two releases before it under a plain "What's new in TAKwave".
