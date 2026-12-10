#!/usr/bin/env python3
"""Wake-word oracle — `tools/WakeWord.kt` ke khilaf asal Python.

CASE lines: `CASE|<tag>|<json>` — compare.py inhe Main.kt ke output se milata hai.

Config/resample/hint/requirements: `tools/wake_word.py` (+ `pm/extras.py`
ka `install_hint`) se liye gaye functions — wahi defaults, wahi kram,
wahi clamping. Detector/confirmation/feed-queue: asal `WakeWordDetector` /
`_OpenWakeWordEngine.process` / `feed` ke niyam dobara chalaye gaye
(threading ke bina — callback count wahi rehta hai).
"""
import json
from collections import deque


def case(tag, value):
    print("CASE|%s|%s" % (tag, json.dumps(value, ensure_ascii=False)))


# ── Config — wake_word.py se ──

SAMPLE_RATE = 16000
_FIRE_COOLDOWN_SECONDS = 2.0
_DEFAULT_CONFIRMATION_FRAMES = 3
_SILENCE_PEAK = 10
_SILENCE_ALERT_SECONDS = 10

_PROVIDERS = {
    "porcupine": ("_PorcupineEngine", "wake-porcupine"),
    **{k: ("_SherpaKwsEngine", "wake-sherpa") for k in ("sherpa", "sherpa-onnx", "kws", "open")},
    **{k: ("_OpenWakeWordEngine", "wake-openwakeword") for k in ("openwakeword", "oww", "local")},
}
_PROVIDER_PREFERENCE = ("openwakeword", "sherpa", "porcupine")

_DEFAULTS = {
    "enabled": False, "surface": "auto", "input_device": None, "capture": "auto",
    "provider": "auto", "phrase": "hey hermes", "sensitivity": 0.6,
    "confirmation_frames": _DEFAULT_CONFIRMATION_FRAMES, "start_new_session": True,
}


def _get(cfg, key):
    val = cfg.get(key)
    return _DEFAULTS.get(key) if val is None else val


def _clamped(cfg, key, cast, lo, hi):
    try:
        n = cast(_get(cfg, key))
    except (TypeError, ValueError):
        n = cast(_DEFAULTS[key])
    return min(max(n, lo), hi)


def _provider(cfg, supported=None):
    provider = str(_get(cfg, "provider")).strip().lower() or "auto"
    if provider != "auto":
        return provider
    if supported is None:
        supported = lambda f: False
    return next((name for name in _PROVIDER_PREFERENCE if supported(_PROVIDERS[name][1])), "porcupine")


def _input_device(cfg):
    raw = _get(cfg, "input_device")
    return None if isinstance(raw, bool) else raw if raw is None or isinstance(raw, int) else (str(raw).strip() or None)


def _sensitivity(cfg):
    return _clamped(cfg, "sensitivity", float, 0.0, 1.0)


def _confirmation_frames(cfg):
    return _clamped(cfg, "confirmation_frames", int, 1, 10)


def wake_phrase(cfg=None):
    cfg = cfg if cfg is not None else {}
    return str(_get(cfg, "phrase")) or "hey hermes"


def resolve_capture_mode(cfg=None, prefer_client=False, force_local=False, local_ready=False):
    cfg = cfg if cfg is not None else {}
    if force_local:
        return "local"
    raw = str(_get(cfg, "capture") or "auto").strip().lower()
    if raw in ("client", "remote", "external"):
        return "client"
    return "client" if raw != "local" and prefer_client and not local_ready else "local"


def wake_surface_enabled(surface, cfg=None):
    cfg = cfg if cfg is not None else {}
    want = str(_get(cfg, "surface")).strip().lower() or "auto"
    return bool(cfg.get("enabled")) and want in ("auto", surface.strip().lower())


def _resample_audio_frame(frame, output_length):
    source = [float(x) for x in frame]
    if len(source) == output_length:
        return list(frame)
    if len(source) == 0:
        return [0] * output_length
    if len(source) > output_length:
        edges = [int(i * len(source) / output_length) for i in range(output_length + 1)]
        values = [
            sum(source[edges[i]:edges[i + 1]]) / (edges[i + 1] - edges[i])
            for i in range(output_length)
        ]
    else:
        values = []
        for j in range(output_length):
            x = j * (len(source) - 1) / (output_length - 1)
            lo = int(x)
            if lo >= len(source) - 1:
                values.append(source[-1])
            else:
                frac = x - lo
                values.append(source[lo] * (1.0 - frac) + source[lo + 1] * frac)
    # round() banker's rounding hai (numpy rint jaisa), phir clip.
    return [max(-32768, min(32767, round(v))) for v in values]


def silent_audio_hint(details, platform):
    if platform == "darwin":
        return ("Microphone delivers only silence. Grant the Hermes backend "
                "microphone access in System Settings > Privacy & Security > "
                "Microphone, then toggle the wake word.")
    fix = ("Set wake_word.input_device to a different PortAudio input device"
           if platform == "win32" else "Check the selected input device")
    selector = details.get("selector")
    label = str(details.get("name") or "").strip() or ("system default" if selector is None else str(selector))
    hostapi = str(details.get("hostapi") or "").strip()
    label = f"{label} ({hostapi})" if hostapi else label
    return f"Microphone delivers only silence from {label}. {fix}, then toggle the wake word."


def install_hint(extra):
    return f"hermes pm install --extra {extra}"


def check_requirements(cfg, deps):
    supported = lambda f: f in deps["supported"]
    provider = _provider(cfg, supported=supported)
    if provider == "porcupine":
        feature = "wake-porcupine"
    elif provider in ("sherpa", "sherpa-onnx", "kws", "open"):
        feature = "wake-sherpa"
    else:
        feature = "wake-openwakeword"
    deps_ok = feature in deps["available"]
    platform_ok = deps_ok or supported(feature)
    lazy_ok = deps["lazy"]
    audio_ok = deps["audio"] if deps_ok else False
    key_ok = True
    stt_ok = deps["stt"]
    tts_ok = deps["tts"]
    hint = ""
    if not platform_ok:
        alternatives = [name for name in ("sherpa", "porcupine")
                        if supported(_PROVIDERS[name][1])]
        hint = f"The {provider} wake engine is not supported on this platform."
        if alternatives:
            hint += f" Set wake_word.provider to {' or '.join(alternatives)}."
    elif provider == "porcupine" and not deps["key"]:
        key_ok = False
        hint = "Set PORCUPINE_ACCESS_KEY (free key at https://console.picovoice.ai)."
    elif not deps_ok and not lazy_ok:
        hint = install_hint(feature)
    elif deps_ok and not audio_ok and resolve_capture_mode(cfg, local_ready=deps["local_ready"]) == "local":
        hint = "Microphone capture needs sounddevice + numpy and a working audio device."
    elif not stt_ok or not tts_ok:
        missing = " and ".join(
            name for name, ok in (("speech-to-text", stt_ok), ("text-to-speech", tts_ok)) if not ok
        )
        hint = (f"Wake word needs {missing} configured — run `hermes tools` "
                f"(Voice section) or see the voice-mode docs.")
    capture_mode = resolve_capture_mode(cfg, local_ready=deps["local_ready"])
    if capture_mode == "client":
        mic_ok = deps_ok or lazy_ok
    else:
        mic_ok = (deps_ok and audio_ok) or (not deps_ok and lazy_ok)
        if deps_ok and not audio_ok and not hint:
            hint = ("No local microphone on this backend. Remote desktop can stream "
                    "the client mic — set wake_word.capture: client or use a desktop "
                    "build with client-capture wake support.")
    return {
        "available": platform_ok and key_ok and stt_ok and tts_ok and mic_ok,
        "provider": provider,
        "deps_available": deps_ok,
        "audio_available": audio_ok,
        "local_input_available": deps["local_ready"] if deps_ok else False,
        "capture": capture_mode,
        "access_key_set": key_ok,
        "stt_available": stt_ok,
        "tts_available": tts_ok,
        "phrase": wake_phrase(cfg),
        "hint": hint,
    }


# ── Confirmation / detector / feed-queue sims ──

class ScoreEngine:
    def __init__(self, threshold, need, scorer):
        self.threshold = threshold
        self.need = need
        self.scorer = scorer
        self.streak = 0

    def process(self, frame):
        if self.scorer(frame) >= self.threshold:
            self.streak += 1
            if self.streak >= self.need:
                self.streak = 0
                return True
            return False
        self.streak = 0
        return False

    def reset(self):
        self.streak = 0


class DetectorSim:
    def __init__(self, engine, on_wake, cooldown=2.0):
        self.engine = engine
        self.on_wake = on_wake
        self.cooldown = cooldown
        self.audio_silent = False
        self._silent_frames = 0
        self._last_fire = -1e9
        self._inflight = False
        self.now = 0.0
        self.silent_alert_frames = max(1, int(_SILENCE_ALERT_SECONDS * SAMPLE_RATE / 1280))

    def feed(self, frame):
        self._note_silence(frame)
        if self.engine.process(frame):
            self._fire()

    def _note_silence(self, frame):
        # numpy int16 abs overflow: -32768 waisa hi rehta hai.
        def _abs16(x):
            return x if x == -32768 else abs(x)
        peak = 0 if frame is None or len(frame) == 0 else max(_abs16(int(x)) for x in frame)
        if peak <= _SILENCE_PEAK:
            self._silent_frames += 1
            if self._silent_frames == self.silent_alert_frames:
                self.audio_silent = True
        elif self._silent_frames:
            self._silent_frames, self.audio_silent = 0, False

    def _fire(self):
        if self.now - self._last_fire < self.cooldown:
            return
        self._last_fire = self.now
        if not self._inflight:
            self._inflight = True
            try:
                self.on_wake()
            finally:
                self._inflight = False


class FeedQueueSim:
    def __init__(self, frame_length, max_frames=64):
        self.fl = frame_length
        self.max = max_frames
        self.q = deque()

    def offer(self, frame):
        if self.fl <= 0:
            return
        off = 0
        while off < len(frame):
            chunk = list(frame[off:off + self.fl])
            if len(chunk) < self.fl:
                chunk = chunk + [0] * (self.fl - len(chunk))
            if len(self.q) >= self.max:
                self.q.popleft()
            self.q.append(chunk)
            off += self.fl

    def poll_all(self):
        out = []
        while self.q:
            out.append(self.q.popleft())
        return out


def main():
    all_sup = lambda f: True
    none_sup = lambda f: False
    sherpa_sup = lambda f: f == "wake-sherpa"
    case("cfg_provider", [
        [{"provider": "auto"}, "all", _provider({"provider": "auto"}, all_sup)],
        [{"provider": "auto"}, "none", _provider({"provider": "auto"}, none_sup)],
        [{"provider": "auto"}, "sherpa", _provider({"provider": "auto"}, sherpa_sup)],
        [{"provider": "Porcupine"}, "all", _provider({"provider": "Porcupine"}, all_sup)],
        [{"provider": "  OWW "}, "all", _provider({"provider": "  OWW "}, all_sup)],
        [{"provider": ""}, "all", _provider({"provider": ""}, all_sup)],
        [{}, "all", _provider({}, all_sup)],
        [{"provider": "weird"}, "all", _provider({"provider": "weird"}, all_sup)],
    ])
    case("cfg_sensitivity", [
        _sensitivity({} if v is None else {"sensitivity": v})
        for v in ["abc", 2.0, -1, "0.3", True, 0, None]
    ])
    case("cfg_confirm", [
        _confirmation_frames({} if v is None else {"confirmation_frames": v})
        for v in [0, 99, "5", "x", 2.7, None, "3"]
    ])
    case("cfg_input_device", [
        _input_device({} if v is None else {"input_device": v})
        for v in [True, 3, "  mic  ", "", None, 3.0]
    ])
    case("cfg_phrase", [
        wake_phrase(cfg) for cfg in [{}, {"phrase": ""}, {"phrase": "hey jarvis"}, {"phrase": 0}]
    ])
    case("cfg_capture", [
        resolve_capture_mode({"capture": c}, prefer_client=p, force_local=f, local_ready=r)
        for (c, p, f, r) in [
            ("auto", False, False, False), ("auto", True, False, False),
            ("auto", True, False, True), ("local", True, False, False),
            ("REMOTE", False, False, False), ("", False, False, False),
            ("auto", False, True, False), ("client", False, False, True),
        ]
    ])
    case("cfg_surface", [
        wake_surface_enabled(s, cfg) for (s, cfg) in [
            ("cli", {"enabled": True, "surface": "auto"}),
            ("cli", {"enabled": True, "surface": "tui"}),
            ("cli", {"enabled": True, "surface": "CLI"}),
            ("cli", {"enabled": False, "surface": "auto"}),
            ("cli", {"enabled": 0, "surface": "auto"}),
            ("cli", {"enabled": "yes", "surface": "auto"}),
            ("gui", {"enabled": True}),
        ]
    ])
    case("resample", {
        "down": _resample_audio_frame([0, 1, 2, 3], 2),
        "up": _resample_audio_frame([10, 20], 5),
        "same": _resample_audio_frame([5, -5, 7], 3),
        "empty": _resample_audio_frame([], 4),
        "big": _resample_audio_frame([(i * 7) % 13 - 6 for i in range(100)], 30),
    })
    case("hint", [
        silent_audio_hint(d, p) for (p, d) in [
            ("darwin", {"selector": None}),
            ("win32", {"selector": 2, "name": "USB Mic", "hostapi": "WASAPI"}),
            ("android", {"selector": None}),
            ("linux", {"selector": "hw:1", "name": "  "}),
            ("linux", {"selector": None, "name": "Default", "hostapi": "ALSA"}),
        ]
    ])
    eng = ScoreEngine(0.6, 3, lambda f: f[0] / 1000.0)
    fires = [eng.process([int(s * 1000)]) for s in [0.1, 0.7, 0.8, 0.4, 0.7, 0.7, 0.7]]
    eng.reset()
    after_reset = eng.process([700])
    case("confirm", {"fires": fires, "after_reset": after_reset})

    # Detector: cooldown + silence (pattern [T,T,T] phir False).
    count = [0]
    pattern = [True, True, True]
    idx = [0]

    def fake_process(frame):
        v = pattern[idx[0]] if idx[0] < len(pattern) else False
        idx[0] += 1
        return v

    class FakeEng:
        def process(self, frame):
            return fake_process(frame)

    det = DetectorSim(FakeEng(), lambda: count.__setitem__(0, count[0] + 1))
    loud = [1000] * 1280
    silent = [0] * 1280
    det.now = 0.0
    det.feed(loud)
    det.now = 0.5
    det.feed(loud)
    det.now = 2.5
    det.feed(loud)
    for _ in range(124):
        det.feed(silent)
    silent_after_124 = det.audio_silent
    det.feed(silent)
    silent_after_125 = det.audio_silent
    det.feed(loud)
    case("detector", {
        "fires": count[0],
        "silent_after_124": silent_after_124,
        "silent_after_125": silent_after_125,
        "silent_after_loud": det.audio_silent,
    })

    q = FeedQueueSim(4, max_frames=3)
    q.offer([i + 1 for i in range(10)])
    q.offer([11, 12, 13, 14])
    case("feed_queue", {"size_after_offer": 3, "polled": q.poll_all()})

    def deps(avail, sup, lazy, audio, local, stt, tts, key):
        return {"available": set(avail), "supported": set(sup), "lazy": lazy,
                "audio": audio, "local_ready": local, "stt": stt, "tts": tts, "key": key}

    all_ok = deps(["wake-openwakeword"], ["wake-openwakeword"], True, True, True, True, True, True)
    porc_no_key = deps(["wake-porcupine"], ["wake-porcupine"], True, True, True, True, True, False)
    nothing = deps([], [], False, False, False, True, True, True)
    no_deps_no_lazy = deps([], ["wake-openwakeword"], False, False, False, True, True, True)
    no_audio = deps(["wake-openwakeword"], ["wake-openwakeword"], True, False, False, True, True, True)
    no_stt = deps(["wake-openwakeword"], ["wake-openwakeword"], True, True, True, False, True, True)
    client_lazy = deps([], ["wake-openwakeword"], True, False, False, True, True, True)
    case("requirements", [
        ["all_ok", {}, check_requirements({}, all_ok)],
        ["porcupine_no_key", {"provider": "porcupine"},
         check_requirements({"provider": "porcupine"}, porc_no_key)],
        ["nothing", {}, check_requirements({}, nothing)],
        ["no_deps_no_lazy", {}, check_requirements({}, no_deps_no_lazy)],
        ["no_audio", {}, check_requirements({}, no_audio)],
        ["no_stt", {}, check_requirements({}, no_stt)],
        ["client_lazy", {"capture": "client"},
         check_requirements({"capture": "client"}, client_lazy)],
    ])


if __name__ == "__main__":
    main()
