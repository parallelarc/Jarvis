"""Low-latency 96kbps streaming Neural TTS with pre-warmed persistent WebSockets
and studio loudness/clarity mastering for open-ear smart glasses speakers.
"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
import os
import socket
import threading
import time
from typing import Callable
import urllib.request

import aiohttp
import edge_tts
from edge_tts.communicate import (
    SEC_MS_GEC_VERSION,
    SSL_CTX,
    WSS_HEADERS,
    WSS_URL,
    connect_id,
    date_to_string,
    get_headers_and_data,
    mkssml,
    ssml_headers_plus_data,
)
from edge_tts.drm import DRM
import miniaudio
import numpy as np


@dataclass(frozen=True)
class VoiceSpec:
    id: str
    label: str
    short_label: str
    gender: str
    edge_voice: str
    rate: str
    pitch: str
    qwen_speaker: str


VOICE_CATALOG: dict[str, VoiceSpec] = {
    "xiaoxiao": VoiceSpec(
        id="xiaoxiao",
        label="晓晓 · 自然清亮女声",
        short_label="晓晓 女声",
        gender="female",
        edge_voice="zh-CN-XiaoxiaoNeural",
        rate="+6%",
        pitch="+0Hz",
        qwen_speaker="serena",
    ),
    "xiaoyi": VoiceSpec(
        id="xiaoyi",
        label="晓伊 · 灵动亲切女声",
        short_label="晓伊 女声",
        gender="female",
        edge_voice="zh-CN-XiaoyiNeural",
        rate="+5%",
        pitch="+0Hz",
        qwen_speaker="vivian",
    ),
    "yunxi": VoiceSpec(
        id="yunxi",
        label="云希 · 沉稳干练男声",
        short_label="云希 男声",
        gender="male",
        edge_voice="zh-CN-YunxiNeural",
        rate="+6%",
        pitch="+0Hz",
        qwen_speaker="uncle_fu",
    ),
    "yunjian": VoiceSpec(
        id="yunjian",
        label="云健 · 浑厚磁性男声",
        short_label="云健 男声",
        gender="male",
        edge_voice="zh-CN-YunjianNeural",
        rate="+5%",
        pitch="+0Hz",
        qwen_speaker="uncle_fu",
    ),
}

DEFAULT_VOICE_ID = "xiaoxiao"

_LEGACY_VOICE_ALIASES: dict[str, str] = {
    "serena": "xiaoxiao",
    "female": "xiaoxiao",
    "vivian": "xiaoyi",
    "male": "yunxi",
    "jarvis": "yunxi",
    "ryan": "yunxi",
    "uncle_fu": "yunjian",
    "dylan": "yunxi",
}


def resolve_voice_spec(voice_id_or_name: str | None) -> VoiceSpec:
    raw = (voice_id_or_name or "").strip().lower()
    if raw in VOICE_CATALOG:
        return VOICE_CATALOG[raw]
    if raw in _LEGACY_VOICE_ALIASES:
        return VOICE_CATALOG[_LEGACY_VOICE_ALIASES[raw]]
    for spec in VOICE_CATALOG.values():
        if raw == spec.edge_voice.lower():
            return spec
    return VOICE_CATALOG[DEFAULT_VOICE_ID]


def list_voice_dicts() -> list[dict[str, str]]:
    return [
        {
            "id": spec.id,
            "label": spec.label,
            "shortLabel": spec.short_label,
            "gender": spec.gender,
            "edgeVoice": spec.edge_voice,
            "qwenSpeaker": spec.qwen_speaker,
        }
        for spec in VOICE_CATALOG.values()
    ]


def detect_tts_proxies() -> list[str | None]:
    """Return ordered proxy candidates: explicit `JARVIS_TTS_PROXY` first, otherwise direct (`None`) before system proxies."""
    explicit = (os.getenv("JARVIS_TTS_PROXY") or "").strip()
    if explicit:
        return [explicit, None]

    candidates: list[str | None] = [None]
    env_p = (
        os.getenv("HTTPS_PROXY")
        or os.getenv("https_proxy")
        or os.getenv("HTTP_PROXY")
        or os.getenv("http_proxy")
        or ""
    ).strip()
    if env_p and env_p not in candidates:
        candidates.append(env_p)
    try:
        sys_proxies = urllib.request.getproxies()
        sys_p = (sys_proxies.get("https") or sys_proxies.get("http") or "").strip()
        if sys_p:
            if not sys_p.startswith(("http://", "https://")):
                sys_p = f"http://{sys_p}"
            if sys_p not in candidates:
                candidates.append(sys_p)
    except Exception:
        pass
    return candidates


def apply_edge_fades(samples: np.ndarray, *, fade_in: bool = False, fade_out: bool = False, sr: int = 24_000) -> np.ndarray:
    """Apply smooth raised-cosine edge fades (6ms in / 8ms out) to prevent transducer clicks."""
    if len(samples) == 0:
        return samples
    out = samples.copy()
    if fade_in:
        n_in = min(len(out), int(0.006 * sr))
        if n_in > 1:
            curve = 0.5 * (1.0 - np.cos(np.linspace(0.0, np.pi, n_in, dtype=np.float32)))
            out[:n_in] *= curve
    if fade_out:
        n_out = min(len(out), int(0.008 * sr))
        if n_out > 1:
            curve = 0.5 * (1.0 + np.cos(np.linspace(0.0, np.pi, n_out, dtype=np.float32)))
            out[-n_out:] *= curve
    return out


def master_float_to_pcm24k(
    samples_f32: np.ndarray,
    *,
    gain: float = 1.0,
    fade_in: bool = False,
    fade_out: bool = False,
) -> bytes:
    """Master 24 kHz mono float32 [-1, 1] audio for open-ear glasses speakers with soft limiting."""
    if len(samples_f32) == 0:
        return b""
    x = np.asarray(samples_f32, dtype=np.float32).reshape(-1)
    # Remove any DC bias that wastes tiny open-ear speaker excursion
    if len(x) >= 240:
        x = x - float(np.mean(x))
    if gain != 1.0:
        x = x * float(gain)
    # Smooth soft-knee saturation ceiling at 0.92 (-0.7 dBFS) so speech is crisp & full without harsh clipping
    knee = 0.72
    over = np.abs(x) > knee
    if np.any(over):
        sign = np.sign(x[over])
        mag = np.abs(x[over])
        x = x.copy()
        x[over] = sign * (knee + (0.92 - knee) * np.tanh((mag - knee) / (0.92 - knee)))
    x = apply_edge_fades(x, fade_in=fade_in, fade_out=fade_out)
    pcm = np.rint(np.clip(x, -0.95, 0.95) * 32767.0).astype("<i2").tobytes()
    pad = -len(pcm) % 48
    return pcm + (b"\x00" * pad if pad else b"")


def compute_utterance_gain(samples_f32: np.ndarray, *, target_rms: float = 0.155, max_gain: float = 4.2) -> float:
    """Estimate clean vocal RMS on active frames so open-ear glasses play at consistent ~-16 LUFS clarity."""
    if len(samples_f32) == 0:
        return 1.0
    abs_x = np.abs(samples_f32)
    active = samples_f32[abs_x > 0.012]
    ref = active if len(active) >= 480 else samples_f32
    rms = float(np.sqrt(np.mean(ref * ref))) if len(ref) else 0.0
    if rms < 1e-4:
        return 1.0
    gain = target_rms / rms
    return float(np.clip(gain, 0.75, max_gain))


class NeuralVoice:
    """High-naturalness streaming neural TTS over persistent IPv4 TLS session + atomic SSML dispatch."""

    CONNECT_TIMEOUT_SEC = 2.4
    FIRST_CHUNK_TIMEOUT_SEC = 3.2
    STREAM_CHUNK_TIMEOUT_SEC = 5.0
    PROXY_COOLDOWN_SEC = 300.0
    MAX_ATTEMPTS = 3

    def __init__(self, *, prewarm_on_init: bool = True) -> None:
        self._loop = asyncio.new_event_loop()
        self._ready = threading.Event()
        self._closed = False
        self._connector: aiohttp.TCPConnector | None = None
        self._session: aiohttp.ClientSession | None = None
        self._warming = False
        self._preferred_proxy: str | None = None
        self._proxy_initialized = False
        self._proxy_cooldown_until: dict[str | None, float] = {}
        self._thread = threading.Thread(target=self._run_loop, name="jarvis-neural-tts", daemon=True)
        self._thread.start()
        self._ready.wait(timeout=3.0)
        if prewarm_on_init:
            self.prewarm()

    def _run_loop(self) -> None:
        asyncio.set_event_loop(self._loop)
        self._ready.set()
        self._loop.run_forever()

    async def _ensure_session(self) -> aiohttp.ClientSession:
        if self._session is not None and not self._session.closed:
            return self._session
        self._connector = aiohttp.TCPConnector(
            family=socket.AF_INET,
            limit=8,
            ttl_dns_cache=600,
            keepalive_timeout=75.0,
            ssl=SSL_CTX,
        )
        timeout = aiohttp.ClientTimeout(
            total=None,
            connect=self.CONNECT_TIMEOUT_SEC,
            sock_connect=self.CONNECT_TIMEOUT_SEC,
        )
        self._session = aiohttp.ClientSession(
            connector=self._connector,
            trust_env=False,
            timeout=timeout,
        )
        return self._session

    def prewarm(self) -> None:
        """Asynchronously warm IPv4 DNS cache and session before Codex finishes thinking."""
        if self._closed:
            return
        try:
            self._loop.call_soon_threadsafe(lambda: asyncio.create_task(self._warm_dns_and_session()))
        except Exception:
            pass

    async def _warm_dns_and_session(self) -> None:
        if self._closed or self._warming:
            return
        self._warming = True
        try:
            await self._ensure_session()
            await self._loop.getaddrinfo("speech.platform.bing.com", 443, family=socket.AF_INET, type=socket.SOCK_STREAM)
        except Exception:
            pass
        finally:
            self._warming = False

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        try:
            fut = asyncio.run_coroutine_threadsafe(self._close_all(), self._loop)
            fut.result(timeout=2.0)
        except Exception:
            pass
        try:
            self._loop.call_soon_threadsafe(self._loop.stop)
        except Exception:
            pass

    async def _close_all(self) -> None:
        if self._session is not None and not self._session.closed:
            with_suppress = self._session.close()
            try:
                await with_suppress
            except Exception:
                pass
        self._session = None
        if self._connector is not None and not self._connector.closed:
            try:
                await self._connector.close()
            except Exception:
                pass
        self._connector = None

    def _proxy_candidates(self) -> list[str | None]:
        detected = detect_tts_proxies()
        now = time.monotonic()
        ordered = list(detected)
        if self._proxy_initialized and self._preferred_proxy in ordered:
            ordered = [self._preferred_proxy, *[p for p in ordered if p != self._preferred_proxy]]
        healthy = [p for p in ordered if self._proxy_cooldown_until.get(p, 0.0) <= now]
        return healthy if healthy else ordered

    def render(
        self,
        text: str,
        emit: Callable[[bytes], None],
        cancelled: threading.Event,
        *,
        voice_id: str = DEFAULT_VOICE_ID,
    ) -> None:
        """Synchronously stream 24 kHz mono PCM16 chunks for `text`, raising on failure."""
        if cancelled.is_set() or not text.strip():
            return
        spec = resolve_voice_spec(voice_id)
        fut = asyncio.run_coroutine_threadsafe(
            self._render_async(text, spec, emit, cancelled),
            self._loop,
        )
        fut.result()

    async def _render_async(
        self,
        text: str,
        spec: VoiceSpec,
        emit: Callable[[bytes], None],
        cancelled: threading.Event,
    ) -> None:
        session = await self._ensure_session()
        last_exc: Exception | None = None
        for attempt in range(self.MAX_ATTEMPTS):
            if cancelled.is_set():
                raise InterruptedError
            emitted_any = False
            for proxy in self._proxy_candidates():
                if cancelled.is_set():
                    raise InterruptedError
                try:
                    emitted_any = await self._stream_once(session, proxy, text, spec, emit, cancelled)
                    self._preferred_proxy = proxy
                    self._proxy_initialized = True
                    self._proxy_cooldown_until.pop(proxy, None)
                    return
                except InterruptedError:
                    raise
                except Exception as exc:
                    last_exc = exc
                    if isinstance(exc, aiohttp.ClientResponseError) and exc.status == 403:
                        try:
                            DRM.handle_client_response_error(exc)
                        except Exception:
                            pass
                    if proxy is not None and not emitted_any:
                        self._proxy_cooldown_until[proxy] = time.monotonic() + self.PROXY_COOLDOWN_SEC
                    if emitted_any:
                        raise RuntimeError(f"NeuralVoice interrupted mid-stream: {last_exc}") from last_exc
            if attempt + 1 < self.MAX_ATTEMPTS:
                await asyncio.sleep(0.10 * (attempt + 1))
        raise RuntimeError(f"NeuralVoice failed: {last_exc}") from last_exc

    async def _stream_once(
        self,
        session: aiohttp.ClientSession,
        proxy: str | None,
        text: str,
        spec: VoiceSpec,
        emit: Callable[[bytes], None],
        cancelled: threading.Event,
    ) -> bool:
        comm = edge_tts.Communicate(text, voice=spec.edge_voice, rate=spec.rate, pitch=spec.pitch)
        escaped_text = b" ".join(comm.texts)
        if not escaped_text.strip():
            return False

        url = (
            f"{WSS_URL}&ConnectionId={connect_id()}"
            f"&Sec-MS-GEC={DRM.generate_sec_ms_gec()}"
            f"&Sec-MS-GEC-Version={SEC_MS_GEC_VERSION}"
        )
        req_id = connect_id()
        config_frame = (
            f"X-Timestamp:{date_to_string()}\r\n"
            "Content-Type:application/json; charset=utf-8\r\n"
            "Path:speech.config\r\n\r\n"
            '{"context":{"synthesis":{"audio":{"metadataoptions":{'
            '"sentenceBoundaryEnabled":"true","wordBoundaryEnabled":"false"},'
            '"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}\r\n'
        )
        ssml_frame = ssml_headers_plus_data(req_id, date_to_string(), mkssml(comm.tts_config, escaped_text))

        mp3_acc = bytearray()
        last_decoded_bytes = 0
        emitted_samples = 0
        emitted_any = False
        first_chunk = True
        gain: float | None = None
        turn_ended = False

        # Bit-exact cumulative miniaudio decoding: decode every ~960B (~160ms @ 48kbps)
        # while holding back 1,152 samples (2 MP3 frames = 48ms MDCT overlap tail) until turn.end.
        decode_step_bytes = 960
        tail_holdback_samples = 1152

        ws = await asyncio.wait_for(
            session.ws_connect(
                url,
                compress=15,
                proxy=proxy,
                headers=DRM.headers_with_muid(WSS_HEADERS),
                ssl=SSL_CTX,
                heartbeat=22.0,
            ),
            timeout=self.CONNECT_TIMEOUT_SEC,
        )
        try:
            # Send speech.config and ssml atomically back-to-back so Edge ReadAloud never hits its ~2.5s idle-config close!
            await ws.send_str(config_frame)
            await ws.send_str(ssml_frame)

            while True:
                if cancelled.is_set():
                    raise InterruptedError
                timeout = self.FIRST_CHUNK_TIMEOUT_SEC if not mp3_acc else self.STREAM_CHUNK_TIMEOUT_SEC
                msg = await asyncio.wait_for(ws.receive(), timeout=timeout)

                if msg.type == aiohttp.WSMsgType.TEXT:
                    raw = msg.data.encode("utf-8")
                    params, _ = get_headers_and_data(raw, raw.find(b"\r\n\r\n"))
                    if params.get(b"Path") == b"turn.end":
                        turn_ended = True
                        break
                elif msg.type == aiohttp.WSMsgType.BINARY:
                    if len(msg.data) < 2:
                        continue
                    hlen = int.from_bytes(msg.data[:2], "big")
                    if hlen > len(msg.data):
                        continue
                    params, data = get_headers_and_data(msg.data, hlen)
                    if params.get(b"Path") == b"audio" and data:
                        mp3_acc.extend(data)
                        if len(mp3_acc) - last_decoded_bytes >= decode_step_bytes:
                            last_decoded_bytes = len(mp3_acc)
                            dec = miniaudio.decode(
                                bytes(mp3_acc),
                                output_format=miniaudio.SampleFormat.SIGNED16,
                                nchannels=1,
                                sample_rate=24_000,
                            )
                            pcm_i16 = np.frombuffer(dec.samples, dtype="<i2")
                            safe_end = max(emitted_samples, len(pcm_i16) - tail_holdback_samples)
                            if safe_end - emitted_samples >= 2400:  # >= 100ms ready
                                f32_all = pcm_i16[:safe_end].astype(np.float32) / 32768.0
                                if gain is None:
                                    gain = compute_utterance_gain(f32_all, target_rms=0.16, max_gain=2.8)
                                seg = f32_all[emitted_samples:safe_end]
                                # Trim leading silence on very first chunk for snappy perceptual onset
                                if first_chunk:
                                    nz = np.flatnonzero(np.abs(seg) > 0.004)
                                    if len(nz) == 0:
                                        emitted_samples = safe_end
                                        continue
                                    trim_idx = max(0, int(nz[0]) - 360)  # keep 15ms natural breath onset
                                    seg = seg[trim_idx:]
                                emitted_samples = safe_end
                                out_bytes = master_float_to_pcm24k(seg, gain=gain, fade_in=first_chunk, fade_out=False)
                                first_chunk = False
                                if out_bytes:
                                    emitted_any = True
                                    for off in range(0, len(out_bytes), 3840):
                                        if cancelled.is_set():
                                            raise InterruptedError
                                        emit(out_bytes[off : off + 3840])
                elif msg.type in (
                    aiohttp.WSMsgType.CLOSE,
                    aiohttp.WSMsgType.CLOSING,
                    aiohttp.WSMsgType.CLOSED,
                    aiohttp.WSMsgType.ERROR,
                ):
                    break
        finally:
            if not ws.closed:
                try:
                    await ws.close()
                except Exception:
                    pass

        if not turn_ended or not mp3_acc:
            raise ConnectionError("WebSocket closed before completing audio stream")

        dec = miniaudio.decode(
            bytes(mp3_acc),
            output_format=miniaudio.SampleFormat.SIGNED16,
            nchannels=1,
            sample_rate=24_000,
        )
        pcm_i16 = np.frombuffer(dec.samples, dtype="<i2")
        if len(pcm_i16) > emitted_samples:
            f32_all = pcm_i16.astype(np.float32) / 32768.0
            if gain is None:
                gain = compute_utterance_gain(f32_all, target_rms=0.16, max_gain=2.8)
            seg = f32_all[emitted_samples:]
            if first_chunk:
                nz = np.flatnonzero(np.abs(seg) > 0.004)
                if len(nz) > 0:
                    seg = seg[max(0, int(nz[0]) - 360) :]
            # Trim excess trailing silence beyond 45ms so consecutive batches stitch seamlessly
            nz_tail = np.flatnonzero(np.abs(seg) > 0.0035)
            if len(nz_tail) > 0:
                keep_end = min(len(seg), int(nz_tail[-1]) + 1080)
                seg = seg[:keep_end]
            out_bytes = master_float_to_pcm24k(seg, gain=gain, fade_in=first_chunk, fade_out=True)
            if out_bytes:
                emitted_any = True
                for off in range(0, len(out_bytes), 3840):
                    if cancelled.is_set():
                        raise InterruptedError
                    emit(out_bytes[off : off + 3840])

        if not emitted_any:
            raise ValueError("NeuralVoice decoded empty audio")
        return True
