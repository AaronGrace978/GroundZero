#!/usr/bin/env python3
"""Synthesizes GroundZero's original UI sound effects (no samples, no licensing).

    python3 tools/sfx/generate.py

Writes 16-bit mono 44.1 kHz WAVs to android/app/src/main/res/raw/ and ios/GroundZero/Sounds/.
"""
import os
import wave

import numpy as np

SR = 44100
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
OUT = [
    os.path.join(ROOT, "android", "app", "src", "main", "res", "raw"),
    os.path.join(ROOT, "ios", "GroundZero", "Sounds"),
]


def t(dur):
    return np.arange(int(SR * dur)) / SR


def env(n, attack=0.005, release=0.2, curve=3.0):
    """Attack + exponential-ish release envelope over n samples."""
    x = np.linspace(0, 1, n)
    a = np.clip(x / max(attack * SR / n, 1e-6), 0, 1)
    r = np.clip((1 - x) / max(release, 1e-6), 0, 1) ** curve
    return a * r


def tone(freq, dur, kind="sine", detune=0.0):
    tt = t(dur)
    if callable(freq):
        phase = 2 * np.pi * np.cumsum(freq(tt)) / SR
    else:
        phase = 2 * np.pi * freq * tt
    if kind == "sine":
        s = np.sin(phase)
    elif kind == "tri":
        s = 2 / np.pi * np.arcsin(np.sin(phase))
    elif kind == "saw":
        s = 2 * ((phase / (2 * np.pi)) % 1) - 1
    else:
        raise ValueError(kind)
    if detune:
        s = 0.5 * s + 0.5 * np.sin(phase * (1 + detune))
    return s


def lowpass(x, cutoff):
    # one-pole low-pass
    a = np.exp(-2 * np.pi * cutoff / SR)
    y = np.zeros_like(x)
    acc = 0.0
    for i, v in enumerate(x):
        acc = (1 - a) * v + a * acc
        y[i] = acc
    return y


def noise(dur, seed=1):
    return np.random.default_rng(seed).uniform(-1, 1, int(SR * dur))


def reverb(x, decay=0.35, delays=(0.031, 0.047, 0.071, 0.097, 0.13)):
    out = np.concatenate([x, np.zeros(int(SR * 0.6))])
    for i, d in enumerate(delays):
        k = int(d * SR)
        g = decay * (0.8 ** i)
        out[k:k + len(x)] += x * g
    return out


def mix(*parts):
    n = max(len(p) for p in parts)
    out = np.zeros(n)
    for p in parts:
        out[: len(p)] += p
    return out


def at(x, sec):
    return np.concatenate([np.zeros(int(SR * sec)), x])


def write(name, x, gain=0.8):
    x = x / (np.max(np.abs(x)) + 1e-9) * gain
    # short fade-out to avoid clicks
    f = min(len(x), int(0.01 * SR))
    x[-f:] *= np.linspace(1, 0, f)
    data = (x * 32767).astype("<i2").tobytes()
    for d in OUT:
        os.makedirs(d, exist_ok=True)
        with wave.open(os.path.join(d, f"sfx_{name}.wav"), "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(SR)
            w.writeframes(data)


def blip(f, dur=0.09, kind="sine"):
    s = tone(f, dur, kind)
    return s * env(len(s), 0.002, 0.9, 4)


# --- sounds -----------------------------------------------------------------

def boot():
    # Rising shimmer + soft three-note chord: the app "powering up".
    sweep = tone(lambda tt: 180 + 1600 * (tt / 0.9) ** 2, 0.9, "tri") * env(int(SR * 0.9), 0.3, 0.4, 2) * 0.35
    chord = mix(*[at(tone(f, 1.4, "sine", 0.003) * env(int(SR * 1.4), 0.02, 1.0, 2.5) * 0.4, 0.55 + i * 0.07)
                  for i, f in enumerate([523.25, 783.99, 1046.5])])
    return reverb(mix(sweep, chord), 0.3)


def scan_ping():
    # Sonar-like ping when the ground is found.
    s = tone(1318.5, 0.6) * env(int(SR * 0.6), 0.002, 1.0, 6)
    s2 = tone(2637, 0.3) * env(int(SR * 0.3), 0.002, 1.0, 8) * 0.25
    return reverb(mix(s, s2), 0.45)


def deploy():
    # Whoosh (filtered noise sweep) into a bright landing chord.
    n = noise(0.7, 3)
    n = lowpass(n, 2500) * env(len(n), 0.35, 0.5, 2) * 0.6
    rise = tone(lambda tt: 120 + 700 * tt / 0.6, 0.6, "saw")
    rise = lowpass(rise, 1800) * env(len(rise), 0.4, 0.3, 2) * 0.25
    land = mix(*[tone(f, 1.0, "tri") * env(int(SR * 1.0), 0.005, 1.0, 3) * 0.35 for f in (392, 587.3, 784, 1174.7)])
    return reverb(mix(n, rise, at(land, 0.55)), 0.35)


def select():
    return reverb(mix(blip(1760, 0.07), at(blip(2349, 0.09), 0.045)), 0.25)


def waypoint():
    # Two-tone rising confirm.
    return reverb(mix(blip(880, 0.12, "tri"), at(blip(1318.5, 0.22, "tri"), 0.09)), 0.35)


def route():
    # Quick arpeggio: route calculated.
    notes = [659.25, 830.6, 987.8, 1318.5]
    return reverb(mix(*[at(blip(f, 0.16, "tri") * 0.8, i * 0.06) for i, f in enumerate(notes)]), 0.35)


def turn():
    # Soft double chime before a manoeuvre.
    return reverb(mix(blip(1046.5, 0.25), at(blip(1046.5, 0.3), 0.16)), 0.4)


def arrive():
    chord = [523.25, 659.25, 783.99, 1046.5]
    s = mix(*[at(tone(f, 1.6, "sine", 0.002) * env(int(SR * 1.6), 0.01, 1.0, 2.5) * 0.4, i * 0.09)
              for i, f in enumerate(chord)])
    return reverb(s, 0.4)


def error():
    s = tone(146.8, 0.32, "saw")
    s = lowpass(s, 900) * env(len(s), 0.005, 1.0, 2)
    return mix(s, at(s * 0.7, 0.16))


def listen():
    # AI starts listening: soft rising bloop.
    s = tone(lambda tt: 500 + 500 * tt / 0.18, 0.2) * env(int(SR * 0.2), 0.01, 1.0, 2)
    return reverb(s, 0.3)


def thinking():
    # Gentle pulsing "processing" texture.
    tt = t(0.9)
    s = tone(660, 0.9, "sine", 0.004) * (0.5 + 0.5 * np.sin(2 * np.pi * 6 * tt)) * env(len(tt), 0.1, 0.5, 2) * 0.5
    return reverb(s, 0.3)


def reply():
    return reverb(mix(blip(1174.7, 0.1), at(blip(880, 0.16), 0.07)), 0.35)


def shutter():
    n = noise(0.12, 9)
    n = lowpass(n, 6000) * env(len(n), 0.001, 1.0, 5)
    return mix(n, at(blip(2093, 0.08) * 0.5, 0.05))


def hum():
    # Seamless 4 s ambient hologram hum loop (integer cycles => loops cleanly).
    dur = 4.0
    tt = t(dur)
    s = (np.sin(2 * np.pi * 55 * tt) * 0.5 + np.sin(2 * np.pi * 110.25 * tt) * 0.25 +
         np.sin(2 * np.pi * 220 * tt) * 0.08 * (0.5 + 0.5 * np.sin(2 * np.pi * 0.5 * tt)))
    s += lowpass(noise(dur, 5), 400) * 0.15
    return s


if __name__ == "__main__":
    for name, fn, gain in [
        ("boot", boot, 0.7), ("scan", scan_ping, 0.6), ("deploy", deploy, 0.75), ("select", select, 0.55),
        ("waypoint", waypoint, 0.6), ("route", route, 0.6), ("turn", turn, 0.7), ("arrive", arrive, 0.7),
        ("error", error, 0.55), ("listen", listen, 0.5), ("thinking", thinking, 0.35), ("reply", reply, 0.5),
        ("shutter", shutter, 0.6), ("hum", hum, 0.25),
    ]:
        write(name, fn(), gain)
        print("wrote", name)
