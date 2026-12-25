# AllRelay Wi-Fi Protocol

The phone daemon listens and the PC connects. Each stream has its own TCP connection, so it can start, stop or fail without the others. There is no authentication and no encryption: use it on a trusted network.

All integers are big-endian.

## Ports

| Port | Use | Direction |
|---|---|---|
| 5000 | All the streams, see below | both |
| 5000/udp | Discovery | both |
| 5008 | HTTP server of the Android app: health and wireless ADB | PC → phone |

| Stream id | Stream | Direction |
|---|---|---|
| 1 | Screen, H.264 | phone → PC |
| 2 | Camera, H.264 | phone → PC |
| 3 | Microphone, Opus | phone → PC |
| 4 | Speaker, Opus | PC → phone |
| 5 | Control | both |

The phone only offers the streams allowed in the settings of the app. Each stream serves one client at a time; the next one waits for its handshake.

Up to version 0.2.26, each stream had its own port (5000 to 5004) and the discovery used 5009/udp. These versions cannot connect to the next ones.

## Discovery

The PC sends `{"query":"allrelay"}` to UDP port 5000 of the addresses of its subnet. The phone answers to the source port:

```json
{"name": "Galaxy Z Flip3 5G", "port": 5000, "streams": [1, 2, 3, 4, 5]}
```

The PC queries every address once per second. The search lasts at least 3 seconds, because several phones may answer. It then ends as soon as one phone has answered, and after 15 seconds at most. An idle phone needs this time. If the PC does not know its MAC address, for example after a restart, it must first send ARP requests. Most of them get no answer while the phone is idle, and Linux only sends one per second.

`port` is the TCP port of the streams, and `streams` the ids of the ones offered. The Android app sends the same query to its own phone, to know whether the daemon runs with the streams allowed in its settings. The PC sends the same query to the connected phone to know whether it still responds. While no phone is connected, the tray also sends it to the phones found before, and the subnet is only scanned again if none of them answers.

## Connection

1. The PC opens a TCP connection, with a timeout of 5 seconds.
2. The PC sends the stream id, in 1 byte. The phone closes the connection if it does not receive it within 5 seconds.
3. The phone answers with 1 byte:
   - `0xAC` once the stream is ready to start. For the screen, this is after a folded phone is switched to its opened state.
   - `0x00` if the stream is not offered. It then closes the connection.
   - The versions up to 0.2.26 send `0xAB`. The PC then asks to update the app.
4. The PC waits up to 15 seconds for this byte. It makes up to 5 attempts (microphone, speaker) or 8 attempts (screen, camera, control), and waits 0.5 s longer after each failure, except if the stream is not offered or the app is too old.

`POST /api/connect` only opens the speaker. The other streams are opened when they are turned on. The control connection follows the screen: it is opened with it, and opened again every second if it is lost.

### Lost connections

A stream ends when one side closes its socket. To detect a PC which disappeared without closing it, the phone closes a connection after 10 seconds without an answer from the PC:

- `SO_SNDTIMEO` and `TCP_USER_TIMEOUT` limit the time without progress when there is data to send.
- TCP keepalive (every 5 seconds) checks the connection when there is nothing to send, which is the normal state of the speaker and the control.

It takes longer, about 20 seconds, when the phone sleeps, because the timers of the kernel are suspended.

The PC has no timeout for reading the media, since a static screen sends nothing.

## Media packets

After the handshake, the media streams are a sequence of packets with a 16-byte header:

| Offset | Size | Field |
|---|---|---|
| 0 | 4 | Stream id: 1 screen, 2 camera, 3 microphone, 4 speaker |
| 4 | 8 | Flags and presentation time in microseconds |
| 12 | 4 | Payload size, at most 16 MiB |

| Flag | Meaning |
|---|---|
| Bit 63 | Session packet, see below |
| Bit 62 | Codec configuration. The time is 0. |
| Bit 61 | Key frame |

A session packet gives the size of the video. It has no payload and another layout:

| Offset | Size | Field |
|---|---|---|
| 0 | 4 | Stream id |
| 4 | 4 | Flags (`0x80000000`) |
| 8 | 4 | Width |
| 12 | 4 | Height |

### Screen and camera

1. Codec id: a packet without any flag, whose payload is `h264`
2. Session packet, sent again each time the size changes (rotation for example)
3. Codec configuration (SPS and PPS), after each session packet
4. Frames, as H.264 access units in Annex B format

Start of a screen stream of 384×1080:

```text
AC                                                   handshake
00000001 0000000000000000 00000004 68323634          codec id, "h264"
00000001 80000000 00000180 00000438                  session, 384×1080
00000001 4000000000000000 <size>   <SPS, PPS>        configuration
00000001 2<time>          <size>   <access unit>     key frame
```

### Microphone

1. Codec id: a packet without any flag, whose payload is `opus`
2. Codec configuration: `OpusHead`
3. Opus packets

If the capture fails, the phone sends 4 bytes without any header (0, or 1 for an unexpected error) and closes the connection.

### Speaker

The PC sends the packets, with the same header and no codec id:

1. Two configuration packets: `OpusHead`, then `OpusTags`
2. Opus packets: 48 kHz stereo, 20 ms, 96 kbps

The PC sends nothing after 5 seconds of silence, until the next sound. When it receives nothing for 1 second, the phone pauses the playback and leaves the Wi-Fi low-latency mode.

## Control messages

The control connection has no packet header. The messages follow each other in both directions, each one starts with its type (1 byte). They come from the protocol of scrcpy, except type 100.

From the PC:

| Type | Message | Fields |
|---|---|---|
| 0 | Key | action u8, keycode i32, repeat i32, meta state i32 |
| 1 | Text | length i32, UTF-8. Only sent by the dashboards before 0.2.25. |
| 2 | Touch | action u8, pointer id i64, position, pressure u16, action button i32, buttons i32 |
| 3 | Scroll | position, horizontal i16, vertical i16, buttons i32 |
| 9 | Set clipboard | sequence i64, paste u8, length i32, UTF-8 |
| 10 | Set display power | on u8 |
| 17 | Reset video: ask for a key frame | |
| 100 | Edit text | number of UTF-16 code units to delete before the cursor i32, length i32, UTF-8 to insert |

A position is x i32, y i32, screen width u16, screen height u16. The size is the one of the last session packet.

Edit text goes through the keyboard included in the Android app, because key events cannot express all the characters. It is selected at the first edit, and the previous keyboard is selected back at the end of the connection.

From the phone:

| Type | Message | Fields |
|---|---|---|
| 0 | Clipboard | length i32, UTF-8 |
| 1 | Clipboard acknowledgement | sequence i64 |

A clipboard message is at most 256 KiB.

## Between the server and the browser

The remote window uses the WebSocket `/ws` of the local server, not the ports of the phone.

- Binary, server → browser: one byte of flags (bit 0 configuration, bit 1 key frame), then the H.264 access unit
- Binary, browser → server: a control message, forwarded as is
- Text, `{"type": …, "data": …}`: `status`, `stream_update`, `screen_session`, `screen_init`, `clipboard` and `pong` from the server; `ping`, `screen_init` and `client_log` from the browser

A viewer sends `screen_init` when it is ready. It then receives the video size, the last configuration and the last key frame.

## Source files

| | Phone (`daemon/src/main/java/com/allrelay/daemon/`) | PC (`allrelay-server/internal/`) |
|---|---|---|
| Connections | `Server.java` | `transport/connection.go`, `web/controller.go` |
| Media packets | `device/WifiStreamer.java`, `audio/AudioReversePlayback.java` | `protocol/`, `audio/ogg.go` |
| Control | `control/ControlMessageReader.java`, `control/DeviceMessageWriter.java` | `web/hub.go`, `web/static/app.js` |
| Discovery | `Server.java` | `discovery/scanner.go` |

Change both sides together.
