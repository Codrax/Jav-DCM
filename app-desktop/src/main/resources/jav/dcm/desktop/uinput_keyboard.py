#!/usr/bin/env python3
"""Jav DCM: types text / presses keys through a temporary /dev/uinput keyboard (works on Wayland and X11).
Stdlib only. Input (stdin, JSON): {"text": "...", "keys": "ctrl+s", "delay": 0.012}. US key positions."""
import fcntl, json, os, struct, sys, time

UI_SET_EVBIT, UI_SET_KEYBIT, UI_DEV_CREATE, UI_DEV_DESTROY = 0x40045564, 0x40045565, 0x5501, 0x5502
EV_SYN, EV_KEY = 0, 1

KEYS = {"esc": 1, "backspace": 14, "tab": 15, "enter": 28, "ctrl": 29, "shift": 42, "alt": 56, "space": 57,
        "capslock": 58, "super": 125, "meta": 125, "home": 102, "up": 103, "pageup": 104, "left": 105, "right": 106,
        "end": 107, "down": 108, "pagedown": 109, "insert": 110, "delete": 111, "altgr": 100, "print": 99}
KEYS.update({f"f{i}": 58 + i for i in range(1, 11)}); KEYS.update({"f11": 87, "f12": 88})
ROWS = {"1234567890-=": 2, "qwertyuiop[]": 16, "asdfghjkl;'`": 30, "\\zxcvbnm,./": 43}
SHIFTED = dict(zip('!@#$%^&*()_+{}:"~|<>?', "1234567890-=[];'`\\,./"))
for row, start in ROWS.items():
    for i, ch in enumerate(row):
        KEYS[ch] = start + i
CHAR = {" ": (57, False), "\n": (28, False), "\t": (15, False)}
for ch, code in list(KEYS.items()):
    if len(ch) == 1:
        CHAR[ch] = (code, False)
        if ch.isalpha(): CHAR[ch.upper()] = (code, True)
for s, base in SHIFTED.items():
    CHAR[s] = (KEYS[base], True)

def main():
    req = json.load(sys.stdin)
    text, combo, delay = req.get("text") or "", req.get("keys") or "", float(req.get("delay", 0.012))
    bad = sorted({c for c in text if c not in CHAR})
    if bad:
        sys.exit("can't type these characters with a US key map: " + "".join(bad))
    chord = []
    for k in filter(None, combo.lower().replace(" ", "").split("+")):
        if k not in KEYS: sys.exit(f"unknown key: {k}")
        chord.append(KEYS[k])

    fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
    try:
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
        for code in range(1, 128):
            fcntl.ioctl(fd, UI_SET_KEYBIT, code)
        dev = struct.pack("80sHHHHi", b"Jav DCM keyboard", 0x06, 0x1234, 0x7730, 1, 0) + b"\0" * (256 * 4)
        os.write(fd, dev)
        fcntl.ioctl(fd, UI_DEV_CREATE)
        time.sleep(0.7)  # let the compositor pick the new keyboard up

        def ev(t, c, v): os.write(fd, struct.pack("llHHi", 0, 0, t, c, v))
        def key(c, v): ev(EV_KEY, c, v); ev(EV_SYN, 0, 0)

        if chord:
            for c in chord: key(c, 1); time.sleep(0.02)
            for c in reversed(chord): key(c, 0); time.sleep(0.02)
        for ch in text:
            code, shift = CHAR[ch]
            if shift: key(42, 1)
            key(code, 1); key(code, 0)
            if shift: key(42, 0)
            time.sleep(delay)
        time.sleep(0.2)
        fcntl.ioctl(fd, UI_DEV_DESTROY)
    finally:
        os.close(fd)
    print(json.dumps({"typed": len(text), "keys": combo}))

main()
