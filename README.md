# Audio Proxy

Real-time audio streaming from Windows to Android over WiFi.

## Architecture

- **Server** (Python on Windows): Captures system audio via WASAPI loopback, encodes with Opus, streams over UDP
- **Client** (Android Kotlin): Receives UDP Opus packets, decodes via MediaCodec, plays through AudioTrack (low-latency mode)

## How to Use

### Server (Windows)

```bash
cd server
pip install -r requirements.txt
python server.py
```

The server will:
1. Capture your default audio device's output (loopback)
2. Encode to Opus at 48kHz stereo, 128kbps, 10ms frames
3. Wait for an Android client to connect on TCP port 19981
4. Stream audio via UDP

Options:
```
--port 19981      TCP control port
--bitrate 128000  Opus bitrate (bps)
--frame-ms 10     Frame duration: 5, 10, 20, 40, 60 ms
```

### Client (Android)

1. Open the `client/AudioProxy` directory in **Android Studio**
2. Build & install the APK on your Android device
3. Ensure your phone and PC are on the **same WiFi network**
4. Enter the Windows PC's local IP address in the app
5. Press **Connect**
6. Play audio on Windows — hear it through your phone's headphones 🎧

## Protocol

```
Client                     Server
  |--- TCP HELLO <udp_port> -->|
  |<-- Config JSON ------------|
  |<-- READY ------------------|
  |                             |
  |<== UDP Opus packets =======>|  (continuous)
  |    [2B seq][8B ts][2B len]  |
  |    [Opus payload]           |
  |                             |
  |--- TCP BYE --------------->|
```

## Expected Latency

~30-60ms on a local WiFi network:
- Opus encode: ~5ms (10ms frame)
- Network: 2-5ms
- Jitter buffer: 10-30ms
- AudioTrack playback: ~10ms

## Requirements

### Server
- Windows 10/11
- Python 3.9+
- `soundcard`, `opuslib`, `numpy`
- Opus runtime DLL (usually bundled with `opuslib`)

### Client
- Android 8.0+ (API 26)
- Android Studio (for building)
