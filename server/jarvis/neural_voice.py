"""Low-latency 96kbps streaming Neural TTS with pre-warmed persistent WebSockets
and studio loudness/clarity mastering for open-ear smart glasses speakers.
"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
import os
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
    """Return ordered proxy candidates (system/env HTTP proxy first if configured, then direct)."""
    candidates: list[str | None] = []
    explicit = (
        os.getenv("JARVIS_TTS_PROXY")
        or os.getenv("HTTPS_PROXY")
        or os.getenv("https_proxy")
        or os.getenv("HTTP_PROXY")
        or os.getenv("http_proxy")
        or ""
    ).strip()
    if explicit:
        candidates.append(explicit)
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
    candidates.append(None)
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


class _WarmEdgeSocket:
    """A pre-connected 96kbps ReadAloud WebSocket ready for immediate SSML dispatch."""

    def __init__(
        self,
        session: aiohttp.ClientSession,
        ws: aiohttp.ClientWebSocketResponse,
        proxy: str | None,
    ) -> None:
        self.session = session
        self.ws = ws
        self.proxy = proxy
        self.last_used = time.monotonic()

    @property
    def usable(self) -> bool:
        return not self.ws.closed and (time.monotonic() - self.last_used) < 14.0

    async def close(self) -> None:
        try:
            if not self.ws.closed:
                await self.ws.close()
        except Exception:
            pass
        try:
            if not self.session.closed:
                await self.session.close()
        except Exception:
            pass


class NeuralVoice:
    """High-naturalness 96kbps streaming neural TTS with a hot pre-warmed WebSocket pool."""

    POOL_TARGET = 2
    FIRST_CHUNK_TIMEOUT_SEC = 3.8
    STREAM_CHUNK_TIMEOUT_SEC = 5.0

    def __init__(self, *, prewarm_on_init: bool = True) -> None:
        self._loop = asyncio.new_event_loop()
        self._ready = threading.Event()
        self._closed = False
        self._pool: list[_WarmEdgeSocket] = []
        self._pool_lock: asyncio.Lock | None = None
        self._warming = False
        self._preferred_proxy: str | None = None
        self._proxy_initialized = False
        self._thread = threading.Thread(target=self._run_loop, name="visor-neural-tts", daemon=True)
        self._thread.start()
        self._ready.wait(timeout=3.0)
        if prewarm_on_init:
            self.prewarm()

    def _run_loop(self) -> None:
        asyncio.set_event_loop(self._loop)
        self._pool_lock = asyncio.Lock()
        self._ready.set()
        self._loop.run_forever()

    def prewarm(self) -> None:
        """Asynchronously ensure 2 warm 96kbps WebSocket sessions are ready before Codex finishes thinking."""
        if self._closed:
            return
        try:
            self._loop.call_soon_threadsafe(lambda: asyncio.create_task(self._replenish_pool()))
        except Exception:
            pass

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
        assert self._pool_lock is not None
        async with self._pool_lock:
            sockets, self._pool = self._pool, []
        for s in sockets:
            await s.close()

    def _proxy_candidates(self) -> list[str | None]:
        detected = detect_tts_proxies()
        if self._proxy_initialized and self._preferred_proxy in detected:
            rest = [p for p in detected if p != self._preferred_proxy]
            return [self._preferred_proxy, *rest]
        return detected

    async def _open_warm_socket(self, timeout_sec: float = 4.5) -> _WarmEdgeSocket:
        last_err: Exception | None = None
        for proxy in self._proxy_candidates():
            session: aiohttp.ClientSession | None = None
            try:
                timeout = aiohttp.ClientTimeout(total=None, connect=timeout_sec, sock_connect=timeout_sec)
                session = aiohttp.ClientSession(trust_env=False, timeout=timeout)
                url = (
                    f"{WSS_URL}&ConnectionId={connect_id()}"
                    f"&Sec-MS-GEC={DRM.generate_sec_ms_gec()}"
                    f"&Sec-MS-GEC-Version={SEC_MS_GEC_VERSION}"
                )
                ws = await asyncio.wait_for(
                    session.ws_connect(
                        url,
                        compress=15,
                        proxy=proxy,
                        headers=DRM.headers_with_muid(WSS_HEADERS),
                        ssl=SSL_CTX,
                        heartbeat=22.0,
                    ),
                    timeout=timeout_sec,
                )
                await ws.send_str(
                    f"X-Timestamp:{date_to_string()}\r\n"
                    "Content-Type:application/json; charset=utf-8\r\n"
                    "Path:speech.config\r\n\r\n"
                    '{"context":{"synthesis":{"audio":{"metadataoptions":{'
                    '"sentenceBoundaryEnabled":"true","wordBoundaryEnabled":"false"},'
                    '"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}\r\n'
                )
                self._preferred_proxy = proxy
                self._proxy_initialized = True
                return _WarmEdgeSocket(session=session, ws=ws, proxy=proxy)
            except Exception as exc:
                last_err = exc
                if session is not None:
                    try:
                        await session.close()
                    except Exception:
                        pass
                if isinstance(exc, aiohttp.ClientResponseError) and exc.status == 403:
                    try:
                        DRM.handle_client_response_error(exc)
                    except Exception:
                        pass
        raise ConnectionError(f"Neural TTS connect failed: {last_err}")

    async def _acquire_socket(self, *, force_fresh: bool = False) -> tuple[_WarmEdgeSocket, bool]:
        """Return `(socket, was_pooled)`."""
        assert self._pool_lock is not None
        stale: list[_WarmEdgeSocket] = []
        chosen: _WarmEdgeSocket | None = None
        async with self._pool_lock:
            if force_fresh:
                stale.extend(self._pool)
                self._pool = []
            else:
                while self._pool:
                    cand = self._pool.pop(0)
                    if cand.usable:
                        chosen = cand
                        break
                    stale.append(cand)
        for s in stale:
            asyncio.create_task(s.close())
        if chosen is not None:
            return chosen, True
        fresh = await self._open_warm_socket(timeout_sec=self.FIRST_CHUNK_TIMEOUT_SEC)
        return fresh, False

    async def _release_socket(self, sock: _WarmEdgeSocket) -> None:
        assert self._pool_lock is not None
        sock.last_used = time.monotonic()
        if not sock.usable or self._closed:
            await sock.close()
            return
        extra: _WarmEdgeSocket | None = None
        async with self._pool_lock:
            if len(self._pool) < self.POOL_TARGET:
                self._pool.append(sock)
            else:
                extra = sock
        if extra is not None:
            await extra.close()

    async def _replenish_pool(self) -> None:
        if self._closed or self._warming or self._pool_lock is None:
            return
        self._warming = True
        try:
            stale: list[_WarmEdgeSocket] = []
            async with self._pool_lock:
                kept: list[_WarmEdgeSocket] = []
                for s in self._pool:
                    if s.usable:
                        kept.append(s)
                    else:
                        stale.append(s)
                self._pool = kept
                needed = self.POOL_TARGET - len(self._pool)
            for s in stale:
                await s.close()
            for _ in range(max(0, needed)):
                if self._closed:
                    break
                try:
                    sock = await self._open_warm_socket(timeout_sec=6.0)
                    await self._release_socket(sock)
                except Exception:
                    break
        finally:
            self._warming = False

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
        last_exc: Exception | None = None
        for attempt in range(2):
            if cancelled.is_set():
                raise InterruptedError
            sock, was_pooled = await self._acquire_socket(force_fresh=(attempt > 0))
            emitted_any = False
            try:
                emitted_any = await self._stream_on_socket(sock, text, spec, emit, cancelled)
                await self._release_socket(sock)
                asyncio.create_task(self._replenish_pool())
                return
            except InterruptedError:
                await sock.close()
                asyncio.create_task(self._replenish_pool())
                raise
            except Exception as exc:
                last_exc = exc
                await sock.close()
                if emitted_any or (attempt == 1 and not was_pooled):
                    break
        asyncio.create_task(self._replenish_pool())
        raise RuntimeError(f"NeuralVoice failed: {last_exc}") from last_exc

    async def _stream_on_socket(
        self,
        sock: _WarmEdgeSocket,
        text: str,
        spec: VoiceSpec,
        emit: Callable[[bytes], None],
        cancelled: threading.Event,
    ) -> bool:
        comm = edge_tts.Communicate(text, voice=spec.edge_voice, rate=spec.rate, pitch=spec.pitch)
        escaped_text = b" ".join(comm.texts)
        if not escaped_text.strip():
            return False
        req_id = connect_id()
        await sock.ws.send_str(ssml_headers_plus_data(req_id, date_to_string(), mkssml(comm.tts_config, escaped_text)))

        mp3_acc = bytearray()
        last_decoded_bytes = 0
        emitted_samples = 0
        emitted_any = False
        first_chunk = True
        gain: float | None = None
        turn_ended = False

        # Bit-exact cumulative miniaudio decoding: decode every ~1.7 KB (~288ms @ 48kbps)
        # while holding back 1,152 samples (2 MP3 frames = 48ms MDCT overlap tail) until turn.end.
        decode_step_bytes = 1728
        tail_holdback_samples = 1152

        while True:
            if cancelled.is_set():
                raise InterruptedError
            timeout = self.FIRST_CHUNK_TIMEOUT_SEC if not mp3_acc else self.STREAM_CHUNK_TIMEOUT_SEC
            msg = await asyncio.wait_for(sock.ws.receive(), timeout=timeout)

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
            elif msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.CLOSING, aiohttp.WSMsgType.CLOSED, aiohttp.WSMsgType.ERROR):
                break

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
            # Trim excess trailing silence beyond 80ms so consecutive sentences flow tightly
            nz_tail = np.flatnonzero(np.abs(seg) > 0.0035)
            if len(nz_tail) > 0:
                keep_end = min(len(seg), int(nz_tail[-1]) + 1920)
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
