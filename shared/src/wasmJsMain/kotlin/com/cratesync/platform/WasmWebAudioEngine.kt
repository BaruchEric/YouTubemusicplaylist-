@file:OptIn(
    kotlin.js.ExperimentalWasmJsInterop::class,
    kotlin.io.encoding.ExperimentalEncodingApi::class,
)

package com.cratesync.platform

import com.cratesync.core.AudioTransitions
import com.cratesync.model.CrossfadeCurve
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise

@Serializable
private data class DecodedPcmPayload(
    val sampleRate: Int,
    val channels: List<String>,
)

@Serializable
private data class DeckPositionPayload(
    val isPlaying: Boolean = false,
    val positionSec: Double = 0.0,
    val durationSec: Double = 0.0,
)

@JsFun(
    """() => {
        const engine = {
            ctx: null,
            masterGain: null,
            masterVolume: 0.85,
            tickerId: null,
            onTick: null,
            primary: {
                buffer: null,
                source: null,
                gain: null,
                replayGain: 1.0,
                startedAt: 0,
                offsetSec: 0,
                durationSec: 0,
                isPlaying: false,
                gen: 0,
            },
            secondary: {
                buffer: null,
                source: null,
                gain: null,
                replayGain: 1.0,
                startedAt: 0,
                offsetSec: 0,
                durationSec: 0,
                isPlaying: false,
                gen: 0,
            },
            ensureContext() {
                if (this.ctx && this.ctx.state !== 'closed') return this.ctx;
                const Ctor = globalThis.AudioContext || globalThis.webkitAudioContext;
                if (!Ctor) return null;
                this.ctx = new Ctor();
                this.masterGain = this.ctx.createGain();
                this.masterGain.gain.value = this.masterVolume;
                this.masterGain.connect(this.ctx.destination);
                return this.ctx;
            },
            stopDeck(deck) {
                deck.gen += 1;
                if (deck.source) {
                    try { deck.source.onended = null; } catch (_) {}
                    try { deck.source.stop(); } catch (_) {}
                    try { deck.source.disconnect(); } catch (_) {}
                    deck.source = null;
                }
                if (deck.gain) {
                    try { deck.gain.disconnect(); } catch (_) {}
                    deck.gain = null;
                }
                deck.isPlaying = false;
            },
            currentPosition(deck) {
                if (!deck.buffer) return deck.offsetSec || 0;
                if (!deck.isPlaying || !this.ctx) return Math.min(Math.max(deck.offsetSec || 0, 0), deck.durationSec || 0);
                const elapsed = Math.max(0, this.ctx.currentTime - deck.startedAt);
                return Math.min(deck.offsetSec + elapsed, deck.durationSec || 0);
            },
            startDeck(deck, offsetSec, initialGain) {
                const ctx = this.ensureContext();
                if (!ctx || !deck.buffer) return;
                this.stopDeck(deck);
                const safeOffset = Math.min(Math.max(offsetSec, 0), Math.max(0, deck.durationSec - 0.01));
                const source = ctx.createBufferSource();
                source.buffer = deck.buffer;
                const gainNode = ctx.createGain();
                const clampedGain = Math.min(Math.max(initialGain, 0), 4.0);
                gainNode.gain.setValueAtTime(clampedGain, ctx.currentTime);
                source.connect(gainNode);
                gainNode.connect(this.masterGain);
                const gen = deck.gen;
                source.onended = () => {
                    if (deck.gen !== gen) return;
                    deck.isPlaying = false;
                    deck.offsetSec = deck.durationSec;
                    deck.source = null;
                    if (deck === this.primary) {
                        this.stopTicker();
                        if (this.onTick) this.onTick(this.snapshotJson());
                    }
                };
                deck.source = source;
                deck.gain = gainNode;
                deck.offsetSec = safeOffset;
                deck.startedAt = ctx.currentTime;
                deck.isPlaying = true;
                source.start(0, safeOffset);
            },
            ensureTicker() {
                if (this.tickerId !== null || typeof globalThis.setInterval !== 'function') return;
                this.tickerId = globalThis.setInterval(() => {
                    if (this.onTick) this.onTick(this.snapshotJson());
                }, 200);
            },
            stopTicker() {
                if (this.tickerId !== null && typeof globalThis.clearInterval === 'function') {
                    globalThis.clearInterval(this.tickerId);
                    this.tickerId = null;
                }
            },
            snapshotJson() {
                return JSON.stringify({
                    isPlaying: !!this.primary.isPlaying,
                    positionSec: this.currentPosition(this.primary),
                    durationSec: this.primary.durationSec || 0,
                });
            },
            base64ToArrayBuffer(b64) {
                const bin = atob(b64);
                const bytes = new Uint8Array(bin.length);
                for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                return bytes.buffer;
            },
        };
        return engine;
    }"""
)
private external fun createWebAudioHandle(): JsAny

@JsFun("(engine, cb) => { engine.onTick = cb; }")
private external fun webAudioSetTickCallback(engine: JsAny, cb: (String) -> Unit)

@JsFun(
    """async (engine, base64Bytes, linearGain) => {
        const ctx = engine.ensureContext();
        if (!ctx) return JSON.stringify({ isPlaying: false, positionSec: 0, durationSec: 0 });
        try {
            if (ctx.state === 'suspended') {
                await Promise.race([
                    ctx.resume(),
                    new Promise((resolve) => setTimeout(resolve, 150)),
                ]);
            }
        } catch (_) {}
        const arrayBuf = engine.base64ToArrayBuffer(base64Bytes);
        const decoded = await ctx.decodeAudioData(arrayBuf.slice(0));
        engine.stopDeck(engine.primary);
        engine.primary.buffer = decoded;
        engine.primary.durationSec = decoded.duration || 0;
        engine.primary.replayGain = linearGain;
        engine.primary.offsetSec = 0;
        engine.startDeck(engine.primary, 0, linearGain);
        engine.ensureTicker();
        return engine.snapshotJson();
    }"""
)
private external fun webAudioLoadAndPlay(engine: JsAny, base64Bytes: String, linearGain: Double): Promise<JsString>

@JsFun(
    """async (engine, base64Bytes, linearGain) => {
        const ctx = engine.ensureContext();
        if (!ctx) return;
        const arrayBuf = engine.base64ToArrayBuffer(base64Bytes);
        const decoded = await ctx.decodeAudioData(arrayBuf.slice(0));
        engine.stopDeck(engine.secondary);
        engine.secondary.buffer = decoded;
        engine.secondary.durationSec = decoded.duration || 0;
        engine.secondary.replayGain = linearGain;
        engine.secondary.offsetSec = 0;
    }"""
)
private external fun webAudioPreloadNext(engine: JsAny, base64Bytes: String, linearGain: Double): Promise<JsAny?>

@JsFun(
    """(engine) => {
        if (!engine.secondary.buffer) return false;
        engine.startDeck(engine.secondary, 0, 0.0);
        return true;
    }"""
)
private external fun webAudioStartSecondaryForCrossfade(engine: JsAny): Boolean

@JsFun(
    """(engine, outgoingFactor, incomingFactor) => {
        const ctx = engine.ctx;
        if (!ctx) return;
        if (engine.primary.gain) {
            const g = Math.min(Math.max(outgoingFactor * engine.primary.replayGain, 0), 4.0);
            engine.primary.gain.gain.setValueAtTime(g, ctx.currentTime);
        }
        if (engine.secondary.gain) {
            const g = Math.min(Math.max(incomingFactor * engine.secondary.replayGain, 0), 4.0);
            engine.secondary.gain.gain.setValueAtTime(g, ctx.currentTime);
        }
    }"""
)
private external fun webAudioSetCrossfadeGains(engine: JsAny, outgoingFactor: Double, incomingFactor: Double)

@JsFun(
    """(engine) => {
        engine.stopDeck(engine.primary);
        const promoted = engine.secondary;
        engine.secondary = engine.primary;
        engine.primary = promoted;
        engine.secondary.buffer = null;
        engine.secondary.durationSec = 0;
        engine.secondary.offsetSec = 0;
        if (engine.primary.gain && engine.ctx) {
            const g = Math.min(Math.max(engine.primary.replayGain, 0), 4.0);
            engine.primary.gain.gain.setValueAtTime(g, engine.ctx.currentTime);
        }
        if (engine.primary.isPlaying) engine.ensureTicker();
        return engine.snapshotJson();
    }"""
)
private external fun webAudioFinishCrossfade(engine: JsAny): String

@JsFun(
    """(engine) => {
        const ctx = engine.ensureContext();
        if (ctx && ctx.state === 'suspended') {
            try { ctx.resume(); } catch (_) {}
        }
        if (engine.primary.buffer && !engine.primary.isPlaying) {
            const resumeAt = engine.primary.offsetSec >= engine.primary.durationSec ? 0 : engine.primary.offsetSec;
            engine.startDeck(engine.primary, resumeAt, engine.primary.replayGain);
            engine.ensureTicker();
        }
        return engine.snapshotJson();
    }"""
)
private external fun webAudioPlay(engine: JsAny): String

@JsFun(
    """(engine) => {
        if (engine.primary.isPlaying) {
            engine.primary.offsetSec = engine.currentPosition(engine.primary);
            engine.stopDeck(engine.primary);
            engine.stopTicker();
        }
        return engine.snapshotJson();
    }"""
)
private external fun webAudioPause(engine: JsAny): String

@JsFun(
    """(engine, seconds) => {
        const dur = engine.primary.durationSec || 0;
        const clamped = dur > 0 ? Math.min(Math.max(seconds, 0), dur) : Math.max(seconds, 0);
        if (engine.primary.buffer && engine.primary.isPlaying) {
            engine.startDeck(engine.primary, clamped, engine.primary.replayGain);
            engine.ensureTicker();
        } else {
            engine.primary.offsetSec = clamped;
        }
        return engine.snapshotJson();
    }"""
)
private external fun webAudioSeek(engine: JsAny, seconds: Double): String

@JsFun(
    """(engine, volume) => {
        const clamped = Math.min(Math.max(volume, 0), 1);
        engine.masterVolume = clamped;
        if (engine.masterGain && engine.ctx) {
            engine.masterGain.gain.setValueAtTime(clamped, engine.ctx.currentTime);
        }
    }"""
)
private external fun webAudioSetVolume(engine: JsAny, volume: Double)

@JsFun(
    """(engine, linearGain) => {
        engine.primary.replayGain = linearGain;
        if (engine.primary.gain && engine.ctx) {
            const clamped = Math.min(Math.max(linearGain, 0), 4.0);
            engine.primary.gain.gain.setValueAtTime(clamped, engine.ctx.currentTime);
        }
    }"""
)
private external fun webAudioSetReplayGain(engine: JsAny, linearGain: Double)

@JsFun(
    """(engine) => {
        engine.stopTicker();
        engine.stopDeck(engine.primary);
        engine.stopDeck(engine.secondary);
        engine.primary.buffer = null;
        engine.secondary.buffer = null;
        if (engine.ctx && engine.ctx.state !== 'closed') {
            try { engine.ctx.close(); } catch (_) {}
        }
        engine.ctx = null;
        engine.masterGain = null;
    }"""
)
private external fun webAudioRelease(engine: JsAny)

@JsFun(
    """async (base64Bytes) => {
        const bin = atob(base64Bytes);
        const bytes = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);

        let ctx = null;
        let shouldClose = false;
        const OfflineCtor = globalThis.OfflineAudioContext || globalThis.webkitOfflineAudioContext;
        const LiveCtor = globalThis.AudioContext || globalThis.webkitAudioContext;
        if (OfflineCtor) {
            ctx = new OfflineCtor(1, 1, 44100);
        } else if (LiveCtor) {
            ctx = new LiveCtor();
            shouldClose = true;
        } else {
            return null;
        }
        try {
            const decoded = await ctx.decodeAudioData(bytes.buffer.slice(0));
            const channelCount = Math.min(Math.max(decoded.numberOfChannels, 1), 2);
            const maxFrames = Math.min(decoded.length, decoded.sampleRate * 360);
            const CHUNK = 0x8000;
            const channels = [];
            for (let ch = 0; ch < channelCount; ch++) {
                const full = decoded.getChannelData(ch);
                const slice = full.length > maxFrames ? full.subarray(0, maxFrames) : full;
                const copy = new Float32Array(slice);
                const u8 = new Uint8Array(copy.buffer);
                let out = '';
                for (let i = 0; i < u8.length; i += CHUNK) {
                    out += String.fromCharCode.apply(null, u8.subarray(i, i + CHUNK));
                }
                channels.push(btoa(out));
            }
            return JSON.stringify({
                sampleRate: Math.round(decoded.sampleRate),
                channels,
            });
        } catch (_) {
            return null;
        } finally {
            if (shouldClose && ctx && typeof ctx.close === 'function') {
                try { await ctx.close(); } catch (_) {}
            }
        }
    }"""
)
private external fun webAudioDecodeForLoudness(base64Bytes: String): Promise<JsString?>

/**
 * Dual-deck Web Audio API engine for Kotlin/WasmJs with real PCM decoding,
 * ReplayGain scaling, seek/volume/pause control, timed crossfade curves, and
 * ITU-R BS.1770 loudness decoding via OfflineAudioContext.
 */
class WasmWebAudioEngine : PlatformAudioEngine {
    private val json = Json { ignoreUnknownKeys = true }
    private val handle: JsAny = createWebAudioHandle()
    private val _deckState = MutableStateFlow(AudioDeckSnapshot())
    override val deckState: StateFlow<AudioDeckSnapshot> = _deckState.asStateFlow()

    init {
        webAudioSetTickCallback(handle) { snapshotJson ->
            applySnapshot(snapshotJson)
        }
    }

    private fun applySnapshot(snapshotJson: String, crossfading: Boolean = _deckState.value.isCrossfading) {
        val parsed = runCatching { json.decodeFromString<DeckPositionPayload>(snapshotJson) }.getOrNull() ?: return
        _deckState.value = AudioDeckSnapshot(
            isPlaying = parsed.isPlaying,
            positionSec = parsed.positionSec,
            durationSec = parsed.durationSec,
            isCrossfading = crossfading,
        )
    }

    override suspend fun loadAndPlay(audioBytes: ByteArray, mimeType: String, linearGain: Double) {
        if (audioBytes.isEmpty()) return
        val b64 = Base64.encode(audioBytes)
        val snapshotJson = webAudioLoadAndPlay(handle, b64, linearGain).await<JsString>().toString()
        applySnapshot(snapshotJson, crossfading = false)
    }

    override suspend fun preloadNext(audioBytes: ByteArray, mimeType: String, linearGain: Double) {
        if (audioBytes.isEmpty()) return
        val b64 = Base64.encode(audioBytes)
        runCatching { webAudioPreloadNext(handle, b64, linearGain).await<JsAny?>() }
    }

    override suspend fun crossfadeToNext(durationSec: Double, curve: CrossfadeCurve) {
        val started = webAudioStartSecondaryForCrossfade(handle)
        if (!started) return
        val steps = 20
        val stepMs = ((durationSec * 1000.0) / steps).toLong().coerceAtLeast(15L)
        _deckState.value = _deckState.value.copy(isCrossfading = true)
        for (i in 0..steps) {
            val pair = AudioTransitions.evaluateCurve(i.toDouble() / steps, curve)
            webAudioSetCrossfadeGains(handle, pair.outgoing, pair.incoming)
            if (i < steps) delay(stepMs)
        }
        val snapshotJson = webAudioFinishCrossfade(handle)
        applySnapshot(snapshotJson, crossfading = false)
    }

    override fun play() {
        applySnapshot(webAudioPlay(handle))
    }

    override fun pause() {
        applySnapshot(webAudioPause(handle))
    }

    override fun seekTo(seconds: Double) {
        applySnapshot(webAudioSeek(handle, seconds.coerceAtLeast(0.0)))
    }

    override fun setVolume(volume: Float) {
        webAudioSetVolume(handle, volume.coerceIn(0f, 1f).toDouble())
    }

    override fun setReplayGainLinear(linearGain: Double) {
        webAudioSetReplayGain(handle, linearGain)
    }

    override suspend fun decodeForLoudness(audioBytes: ByteArray): DecodedPcmAudio? {
        if (audioBytes.isEmpty()) return null
        val b64 = Base64.encode(audioBytes)
        val raw = runCatching { webAudioDecodeForLoudness(b64).await<JsString?>()?.toString() }.getOrNull()
            ?: return null
        val payload = runCatching { json.decodeFromString<DecodedPcmPayload>(raw) }.getOrNull() ?: return null
        if (payload.sampleRate <= 0 || payload.channels.isEmpty()) return null
        val channels = payload.channels.map { chBase64 ->
            val bytes = Base64.decode(chBase64)
            val count = bytes.size / 4
            FloatArray(count) { i ->
                val o = i * 4
                val bits = (bytes[o].toInt() and 0xFF) or
                    ((bytes[o + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[o + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[o + 3].toInt() and 0xFF) shl 24)
                Float.fromBits(bits)
            }
        }
        return DecodedPcmAudio(channels = channels, sampleRate = payload.sampleRate)
    }

    override fun release() {
        webAudioRelease(handle)
        _deckState.value = AudioDeckSnapshot()
    }
}
