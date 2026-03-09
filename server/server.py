"""
Audio Proxy Server — Windows → Android real-time audio streaming.

Captures system audio output via WASAPI loopback,
optionally encodes with Opus, and streams over UDP to connected clients.

Usage:
    python server.py [--port 19981] [--bitrate 128000] [--frame-ms 10] [--opus]
"""

import argparse
import ctypes
import json
import logging
import queue
import socket
import struct
import sys
import threading
import time
from typing import Optional

import numpy as np

try:
    import audioop
    _audioop_available = True
except ImportError:
    _audioop_available = False

# --- WASAPI loopback capture via pyaudiowpatch ------------------------------
try:
    import pyaudiowpatch as pyaudio
except ImportError:
    print("ERROR: 'pyaudiowpatch' is required. Install with: pip install pyaudiowpatch")
    sys.exit(1)

# --- Opus via PyOgg's bundled DLL (optional) --------------------------------
_opus_available = False
try:
    from pyogg import opus
    _opus_lib = opus.libopus
    if _opus_lib is not None:
        _opus_available = True
except Exception:
    pass

# ---------------------------------------------------------------------------
# Opus Encoder (only used when --opus flag is set)
# ---------------------------------------------------------------------------
OPUS_APPLICATION_AUDIO = 2049
OPUS_OK = 0
OPUS_SET_BITRATE_REQUEST = 4002
OPUS_SET_COMPLEXITY_REQUEST = 4010
OPUS_SET_SIGNAL_REQUEST = 4024
OPUS_SIGNAL_MUSIC = 3002


class OpusEncoderCtypes:
    """Opus encoder using PyOgg's ctypes bindings."""

    def __init__(self, sample_rate: int, channels: int, application: int = OPUS_APPLICATION_AUDIO):
        self.sample_rate = sample_rate
        self.channels = channels
        error = ctypes.c_int(0)
        self._state = opus.opus_encoder_create(
            sample_rate, channels, application, ctypes.byref(error)
        )
        if error.value != OPUS_OK:
            raise RuntimeError(f"opus_encoder_create failed: {error.value}")
        self._out_buf = (ctypes.c_ubyte * 4000)()

    def set_bitrate(self, bitrate: int):
        ret = opus.opus_encoder_ctl(self._state, OPUS_SET_BITRATE_REQUEST, bitrate)
        if ret != OPUS_OK:
            raise RuntimeError(f"opus_encoder_ctl SET_BITRATE failed: {ret}")

    def set_complexity(self, complexity: int):
        ret = opus.opus_encoder_ctl(self._state, OPUS_SET_COMPLEXITY_REQUEST, complexity)
        if ret != OPUS_OK:
            logging.warning(f"Failed to set opus complexity: {ret}")

    def set_signal_music(self):
        ret = opus.opus_encoder_ctl(self._state, OPUS_SET_SIGNAL_REQUEST, OPUS_SIGNAL_MUSIC)
        if ret != OPUS_OK:
            logging.warning(f"Failed to set opus signal type: {ret}")

    def encode(self, pcm_int16: np.ndarray, frame_size: int) -> bytes:
        pcm_ptr = pcm_int16.ctypes.data_as(ctypes.POINTER(ctypes.c_int16))
        nbytes = opus.opus_encode(
            self._state, pcm_ptr, frame_size,
            self._out_buf, len(self._out_buf),
        )
        if nbytes < 0:
            raise RuntimeError(f"opus_encode failed: {nbytes}")
        return bytes(self._out_buf[:nbytes])


# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------
SAMPLE_RATE = 48000
CHANNELS = 2
CONTROL_PORT = 19981
DISCOVERY_PORT = 19982

# Packet header: [2B seq] [8B timestamp_us]
HEADER_STRUCT = struct.Struct("!HQ")  # 10 bytes

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    datefmt="%H:%M:%S",
)
log = logging.getLogger("audio-proxy")


class ClientInfo:
    def __init__(self, addr: tuple[str, int], udp_port: int):
        self.addr = addr
        self.udp_addr = (addr[0], udp_port)
        self.connected = True

    def __repr__(self):
        return f"Client({self.udp_addr})"


# ---------------------------------------------------------------------------
# Server
# ---------------------------------------------------------------------------
class AudioProxyServer:
    def __init__(self, port: int, bitrate: int, frame_ms: int, use_opus: bool):
        self.port = port
        self.bitrate = bitrate
        self.frame_ms = frame_ms
        self.frame_size = SAMPLE_RATE * frame_ms // 1000
        self.use_opus = use_opus
        self.running = False
        self.clients: list[ClientInfo] = []
        self.clients_lock = threading.Lock()

        self.tcp_socket: Optional[socket.socket] = None
        self.udp_socket: Optional[socket.socket] = None
        self.encoder: Optional[OpusEncoderCtypes] = None

        self.seq = 0
        self.total_packets = 0
        self.start_time = 0.0
        self.audio_queue: queue.Queue = queue.Queue(maxsize=30)

        # Device info
        self._device_channels = CHANNELS
        self._device_rate = SAMPLE_RATE

        self._pcm_buffer = b""
        self._resample_state = None

    def start(self):
        log.info("=" * 60)
        log.info("  Audio Proxy Server")
        log.info("=" * 60)

        # Show available IPs
        self._show_network_info()

        # --- Find WASAPI loopback device ---
        pa = pyaudio.PyAudio()
        wasapi_info = None
        for i in range(pa.get_host_api_count()):
            info = pa.get_host_api_info_by_index(i)
            if info.get("type") == pyaudio.paWASAPI:
                wasapi_info = info
                break

        if wasapi_info is None:
            log.error("WASAPI host API not found!")
            pa.terminate()
            sys.exit(1)

        default_output_idx = wasapi_info.get("defaultOutputDevice")
        default_output = pa.get_device_info_by_index(default_output_idx)
        log.info(f"Audio device: {default_output['name']}")

        loopback_device = None
        for loopback in pa.get_loopback_device_info_generator():
            if default_output["name"] in loopback["name"]:
                loopback_device = loopback
                break
        if loopback_device is None:
            for loopback in pa.get_loopback_device_info_generator():
                loopback_device = loopback
                break
        if loopback_device is None:
            log.error("No WASAPI loopback device found!")
            pa.terminate()
            sys.exit(1)
        log.info(f"Loopback device: {loopback_device['name']}")

        # Init encoder
        codec_name = "pcm"
        if self.use_opus:
            if not _opus_available:
                log.warning("Opus not available, falling back to PCM")
                self.use_opus = False
            else:
                self.encoder = OpusEncoderCtypes(SAMPLE_RATE, CHANNELS)
                self.encoder.set_bitrate(self.bitrate)
                self.encoder.set_complexity(10)  # Max quality
                self.encoder.set_signal_music()  # Optimize for high fidelity music
                codec_name = "opus"

        log.info(
            f"Codec: {codec_name.upper()} | {SAMPLE_RATE}Hz, {CHANNELS}ch, "
            f"{self.frame_ms}ms frames ({self.frame_size} samples/ch)"
        )
        if self.use_opus:
            log.info(f"Opus bitrate: {self.bitrate // 1000}kbps")

        # Create sockets
        self.udp_socket = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.tcp_socket = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.tcp_socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.tcp_socket.bind(("0.0.0.0", self.port))
        self.tcp_socket.listen(5)
        self.tcp_socket.settimeout(1.0)

        log.info(f"Control port (TCP): {self.port}")
        log.info("Waiting for client connections...")

        self.running = True
        self.start_time = time.time()

        threading.Thread(target=self._control_listener, daemon=True, name="TCPListener").start()
        threading.Thread(target=self._discovery_listener, daemon=True, name="Discovery").start()
        threading.Thread(target=self._encode_and_send_loop, daemon=True, name="Encoder").start()

        # Audio capture callback
        self._device_channels = int(loopback_device["maxInputChannels"])
        self._device_rate = int(loopback_device["defaultSampleRate"])
        log.info(f"Loopback native: {self._device_rate}Hz, {self._device_channels}ch")

        capture_frame_size = self.frame_size
        if self._device_rate != SAMPLE_RATE:
            capture_frame_size = int(self.frame_size * self._device_rate / SAMPLE_RATE)

        stream = pa.open(
            format=pyaudio.paInt16,
            channels=self._device_channels,
            rate=self._device_rate,
            input=True,
            input_device_index=loopback_device["index"],
            frames_per_buffer=capture_frame_size,
            stream_callback=self._audio_callback,
        )

        log.info("Audio capture started (callback mode)")

        try:
            while self.running:
                time.sleep(0.5)
        except KeyboardInterrupt:
            log.info("Shutting down...")
        finally:
            self.running = False
            stream.stop_stream()
            stream.close()
            pa.terminate()
            self._cleanup()

    def _show_network_info(self):
        """Show all available network interfaces and their IPs."""
        log.info("Available network interfaces:")
        try:
            hostname = socket.gethostname()
            addrs = socket.getaddrinfo(hostname, None, socket.AF_INET)
            seen = set()
            for addr in addrs:
                ip = addr[4][0]
                if ip not in seen and not ip.startswith("127."):
                    seen.add(ip)
                    log.info(f"  → {ip}")
            if not seen:
                log.info("  → (no network interfaces found)")
        except Exception:
            pass
        log.info(
            f"Phone should enter one of the above IPs to connect "
            f"(use the IP on the same network as the phone)"
        )

    def _discovery_listener(self):
        """Listen for UDP discovery broadcasts and reply; also beacon periodically."""
        try:
            disc_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            disc_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            disc_sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            disc_sock.bind(("0.0.0.0", DISCOVERY_PORT))
            disc_sock.settimeout(1.0)
            log.info(f"Discovery listener on UDP port {DISCOVERY_PORT}")
        except Exception as e:
            log.warning(f"Discovery listener failed to start: {e}")
            return

        hostname = socket.gethostname()
        reply_data = json.dumps({
            "name": hostname,
            "port": self.port,
            "codec": "opus" if self.use_opus else "pcm",
            "sampleRate": SAMPLE_RATE,
            "channels": CHANNELS,
        }).encode("utf-8")

        # Also broadcast beacon so clients can find us passively
        beacon_interval = 3.0
        last_beacon = 0.0
        broadcast_addrs = [
            "192.168.137.255",  # Windows hotspot
            "192.168.1.255",
            "192.168.0.255",
            "10.0.0.255",
            "255.255.255.255",
        ]

        while self.running:
            try:
                data, addr = disc_sock.recvfrom(256)
                msg = data.decode("utf-8", errors="ignore").strip()
                if msg == "DISCOVER":
                    disc_sock.sendto(reply_data, addr)
                    log.info(f"Discovery reply → {addr}")
            except socket.timeout:
                pass
            except Exception as e:
                if self.running:
                    log.warning(f"Discovery error: {e}")

            # Periodic beacon broadcast
            now = time.time()
            if now - last_beacon >= beacon_interval:
                beacon = b"BEACON " + reply_data
                for bcast in broadcast_addrs:
                    try:
                        disc_sock.sendto(beacon, (bcast, DISCOVERY_PORT))
                    except Exception:
                        pass
                last_beacon = now

        disc_sock.close()

    def _audio_callback(self, in_data, frame_count, time_info, status):
        if in_data and self.running:
            try:
                self.audio_queue.put_nowait(in_data)
            except queue.Full:
                pass
        return (None, pyaudio.paContinue)

    def _encode_and_send_loop(self):
        while self.running:
            try:
                raw_data = self.audio_queue.get(timeout=0.5)
            except queue.Empty:
                continue

            with self.clients_lock:
                if not self.clients:
                    continue
                current_clients = list(self.clients)

            # Convert to int16 numpy array
            pcm_int16 = np.frombuffer(raw_data, dtype=np.int16)

            # Channel conversion
            dc = self._device_channels
            if dc > CHANNELS:
                pcm_int16 = pcm_int16.reshape(-1, dc)[:, :CHANNELS].copy().flatten()
            elif dc < CHANNELS:
                pcm_int16 = pcm_int16.reshape(-1, dc)
                pcm_int16 = np.repeat(pcm_int16, CHANNELS // dc, axis=1).flatten()

            # Rate conversion
            if self._device_rate != SAMPLE_RATE:
                pcm_bytes = pcm_int16.tobytes()
                if _audioop_available:
                    pcm_bytes, self._resample_state = audioop.ratecv(
                        pcm_bytes, 2, CHANNELS, self._device_rate, SAMPLE_RATE, self._resample_state
                    )
                else:
                    spc = len(pcm_int16) // CHANNELS
                    tpc = self.frame_size
                    pcm_int16 = pcm_int16.reshape(-1, CHANNELS)
                    idx = np.linspace(0, spc - 1, tpc)
                    res = np.zeros((tpc, CHANNELS), dtype=np.int16)
                    for ch in range(CHANNELS):
                        res[:, ch] = np.interp(idx, np.arange(spc), pcm_int16[:, ch]).astype(np.int16)
                    pcm_bytes = res.flatten().tobytes()
            else:
                pcm_bytes = pcm_int16.tobytes()

            self._pcm_buffer += pcm_bytes
            target_chunk = self.frame_size * CHANNELS * 2

            while len(self._pcm_buffer) >= target_chunk:
                chunk = self._pcm_buffer[:target_chunk]
                self._pcm_buffer = self._pcm_buffer[target_chunk:]

                pcm_chunk = np.frombuffer(chunk, dtype=np.int16)
                pcm_chunk = np.ascontiguousarray(pcm_chunk, dtype=np.int16)

                # Encode or use raw PCM
                if self.use_opus:
                    try:
                        payload = self.encoder.encode(pcm_chunk, self.frame_size)
                    except Exception as e:
                        log.error(f"Opus encode error: {e}")
                        continue
                else:
                    payload = chunk

                # Build packet
                timestamp_us = int(time.time() * 1_000_000) & 0xFFFFFFFFFFFFFFFF
                header = HEADER_STRUCT.pack(
                    self.seq & 0xFFFF, timestamp_us
                )
                packet = header + payload

                # Send to all clients
                for client in current_clients:
                    try:
                        self.udp_socket.sendto(packet, client.udp_addr)
                    except OSError as e:
                        log.warning(f"Send error to {client}: {e}")
                        client.connected = False

                self.seq += 1
                self.total_packets += 1

                if self.total_packets % 500 == 0:
                    elapsed = time.time() - self.start_time
                    pps = self.total_packets / elapsed if elapsed > 0 else 0
                    log.info(
                        f"Stats: {self.total_packets} pkts, {pps:.0f} pkt/s, "
                        f"{len(current_clients)} client(s), "
                        f"payload={len(payload)}B"
                    )

    def _cleanup(self):
        if self.tcp_socket:
            self.tcp_socket.close()
        if self.udp_socket:
            self.udp_socket.close()
        log.info(f"Sent {self.total_packets} packets in {time.time() - self.start_time:.1f}s")

    # ------------------------------------------------------------------
    # Control channel (TCP)
    # ------------------------------------------------------------------
    def _control_listener(self):
        log.info("TCP listener active on port %d", self.port)
        while self.running:
            try:
                conn, addr = self.tcp_socket.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(
                target=self._handle_client_control,
                args=(conn, addr), daemon=True,
            ).start()

    def _handle_client_control(self, conn: socket.socket, addr: tuple):
        log.info(f"Client connected from {addr}")
        conn.settimeout(5.0)
        try:
            data = conn.recv(1024).decode("utf-8", errors="ignore").strip()
            if not data.startswith("HELLO"):
                log.warning(f"Invalid handshake from {addr}: {data}")
                conn.close()
                return

            parts = data.split()
            client_udp_port = int(parts[1]) if len(parts) >= 2 else addr[1]

            config = {
                "sampleRate": SAMPLE_RATE,
                "channels": CHANNELS,
                "bitrate": self.bitrate,
                "frameMs": self.frame_ms,
                "frameSize": self.frame_size,
                "headerSize": HEADER_STRUCT.size,
                "codec": "opus" if self.use_opus else "pcm",
            }
            conn.sendall((json.dumps(config) + "\n").encode("utf-8"))
            conn.sendall(b"READY\n")

            client = ClientInfo(addr, client_udp_port)
            with self.clients_lock:
                self.clients.append(client)
            log.info(f"Client registered: {client} | codec={config['codec']}")

            conn.settimeout(None)
            while self.running and client.connected:
                try:
                    conn.settimeout(2.0)
                    msg = conn.recv(1024).decode("utf-8", errors="ignore").strip()
                    if not msg or msg == "BYE":
                        break
                except socket.timeout:
                    continue
                except (ConnectionResetError, OSError):
                    break
        except Exception as e:
            log.error(f"Client control error ({addr}): {e}")
        finally:
            with self.clients_lock:
                self.clients = [c for c in self.clients if c.addr != addr]
            conn.close()
            log.info(f"Client disconnected: {addr}")


# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------
def main():
    parser = argparse.ArgumentParser(description="Audio Proxy Server")
    parser.add_argument("--port", type=int, default=CONTROL_PORT,
                        help="TCP control port (default: 19981)")
    parser.add_argument("--bitrate", type=int, default=256000,
                        help="Opus bitrate in bps (default: 256000)")
    parser.add_argument("--frame-ms", type=int, default=10,
                        choices=[5, 10, 20, 40, 60],
                        help="Opus frame duration in ms (default: 10)")
    parser.add_argument("--opus", action="store_true", default=True,
                        help="Use Opus encoding (default: True. Use --no-opus to disable if desired, though currently not implemented as an explicit flag)")
    args = parser.parse_args()

    server = AudioProxyServer(
        port=args.port,
        bitrate=args.bitrate,
        frame_ms=args.frame_ms,
        use_opus=args.opus,
    )
    server.start()


if __name__ == "__main__":
    main()
