#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
OculoDiag -- registro diagnóstico de motilidade ocular com duas câmeras IR
near-eye (HBVCAM-1914S V44 / sensor GC0308) e uma câmera extra opcional.

Quatro telas (F1 / F2 / F3 / F4):
  1. Câmeras     qual câmera é de cada olho (e a extra, opcional), rotação,
                 espelhamento e recorte (ROI) de cada olho (salvo em
                 ~/.oculodiag.json e reaplicado na próxima vez)
  2. Motilidade  8 direções + longe (PPO) + perto; ESPAÇO registra os dois
                 olhos; ao final salva a página de resultado (PNG, PDF e HTML)
  3. Gravação    gravar / pausar / continuar / salvar / descartar, com FPS
                 alvo; salva um vídeo por câmera, OD|OE lado a lado,
                 OD|OE|extra lado a lado e os tempos de cada quadro;
                 opcionalmente mede a pupila em cada quadro
  4. Pupila      mede a pupila de cada olho (relativa à íris) durante a
                 avaliação e guarda o maior (menos luz) e o menor (mais luz)
                 diâmetro de cada olho, com a foto de cada um; DPAR (lanterna
                 alternada); LED (estimulador do headset: "prontidão" espera o
                 código de flashes e registra o fim de cada etapa do protocolo)

Toda imagem é mostrada e salva na VISTA DO EXAMINADOR (de frente para o
paciente): OD à esquerda, OE à direita.

Uso:
  python3 oculo_diag.py                  câmeras reais
  python3 oculo_diag.py --simular        olhos sintéticos, sem hardware
  python3 oculo_diag.py --saida ~/Exames
  python3 oculo_diag.py --cam-backend v4l2|gstreamer|dshow|msmf|any

Dependências: opencv-python, numpy, pillow, tkinter
  Raspberry Pi OS:  sudo apt install python3-opencv python3-pil python3-pil.imagetk python3-tk
"""
from __future__ import annotations

import argparse
import bisect
import glob
import json
import math
import os
import queue
import re
import shutil
import struct
import subprocess
import sys
import threading
import time
from collections import deque
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

try:
    import tkinter as tk
    import tkinter.font as tkfont
    from tkinter import filedialog, messagebox
    from PIL import ImageTk
except ImportError:  # permite usar/testar o núcleo sem interface
    tk = None

VERSION = "1.6"
CONFIG_PATH = Path.home() / ".oculodiag.json"

EYES = ("OD", "OE")
EXTRA = "EXT"                  # câmera extra opcional (rosto, cena...), só gravada
ROLES = EYES + (EXTRA,)
EYE_NAMES = {"OD": "olho direito", "OE": "olho esquerdo", EXTRA: "opcional"}
ROLE_TITLES = {"OD": "OD", "OE": "OE", EXTRA: "Extra"}

# Modos de captura. "fps" é o que se PEDE ao driver (ficha técnica); o que
# a câmera entrega de verdade é medido e mostrado ao vivo. Em bancada:
# 320x240 -> ~123 fps, 640x480 -> ~29 fps.
# "janela" = parte do sensor que o modo entrega (x, y, w, h em frações do
# sensor inteiro). O GC0308 em 320×240 NÃO reduz a imagem: entrega o CENTRO
# do sensor na mesma escala (medido nas duas câmeras: deslocamento exato
# de 160, 120 px). Por ser centrada, a janela é a mesma com giro/espelho.
MODES = {
    "rapido":  {"w": 320, "h": 240, "fps": 128, "rotulo": "320×240 · rápido", "janela": (0.25, 0.25, 0.5, 0.5)},
    "detalhe": {"w": 640, "h": 480, "fps": 30,  "rotulo": "640×480 · detalhe", "janela": (0.0, 0.0, 1.0, 1.0)},
}
MOTILITY_MODE = "detalhe"   # fotos estáticas: resolução vale mais que FPS
PUPIL_MODE = "detalhe"      # reflexo pupilar é lento: resolução vale mais que FPS
EXTRA_MODE = "detalhe"      # câmera extra: modo que qualquer webcam UVC aceita

# As 10 posições do exame. "rc" = linha/coluna na página de resultado, na
# VISTA DO EXAMINADOR: o lado DIREITO do paciente fica à ESQUERDA da página.
# "vec" = para onde a pupila vai na tela (x: +direita da tela, y: +baixo).
POSITIONS = [
    {"key": "longe", "nome": "Longe · PPO", "descr": "posição primária, olhar distante",
     "comando": "Olhe para um ponto distante, bem à sua frente", "rc": (1, 1), "vec": (0, 0)},
    {"key": "supra", "nome": "Supraversão", "descr": "para cima",
     "comando": "Olhe para cima", "rc": (0, 1), "vec": (0, -1)},
    {"key": "supradextro", "nome": "Supradextroversão", "descr": "para cima e à direita do paciente",
     "comando": "Olhe para cima e para a sua direita", "rc": (0, 0), "vec": (-1, -1)},
    {"key": "dextro", "nome": "Dextroversão", "descr": "à direita do paciente",
     "comando": "Olhe para a sua direita", "rc": (1, 0), "vec": (-1, 0)},
    {"key": "infradextro", "nome": "Infradextroversão", "descr": "para baixo e à direita do paciente",
     "comando": "Olhe para baixo e para a sua direita", "rc": (2, 0), "vec": (-1, 1)},
    {"key": "infra", "nome": "Infraversão", "descr": "para baixo",
     "comando": "Olhe para baixo", "rc": (2, 1), "vec": (0, 1)},
    {"key": "infralevo", "nome": "Infralevoversão", "descr": "para baixo e à esquerda do paciente",
     "comando": "Olhe para baixo e para a sua esquerda", "rc": (2, 2), "vec": (1, 1)},
    {"key": "levo", "nome": "Levoversão", "descr": "à esquerda do paciente",
     "comando": "Olhe para a sua esquerda", "rc": (1, 2), "vec": (1, 0)},
    {"key": "supralevo", "nome": "Supralevoversão", "descr": "para cima e à esquerda do paciente",
     "comando": "Olhe para cima e para a sua esquerda", "rc": (0, 2), "vec": (1, -1)},
    {"key": "perto", "nome": "Perto · convergência", "descr": "alvo a ~30 cm, na linha média",
     "comando": "Olhe para a ponta do meu dedo", "rc": (3, 1), "vec": None},
]


# ════════════════════════════════════════════════════════════════════════
#  Configuração
# ════════════════════════════════════════════════════════════════════════

# Textos prontos para a anotação da gravação (editáveis em Preferências).
DEFAULT_NOTES = ("Dix-Hallpike para direita", "Dix-Hallpike para esquerda", "Oculocefálico")


def default_config(sim: bool = False) -> dict:
    rot = 0 if sim else 90
    return {
        "cameras": {e: {"id": None, "index": None, "rotation": 0 if e == EXTRA else rot, "flip": False,
                        "roi": None} for e in ROLES},
        "saida": str(Path.home() / "OculoDiag"),
        "gravacao": {"modo": "rapido", "fps": 123, "pupila": False, "formato": "mp4"},
        "anotacoes": list(DEFAULT_NOTES),
        "tema": "escuro",
    }


def load_config(path: Path, sim: bool = False) -> dict:
    cfg = default_config(sim)
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        for e in ROLES:
            cfg["cameras"][e].update(data.get("cameras", {}).get(e, {}))
        cfg["saida"] = data.get("saida", cfg["saida"])
        cfg["gravacao"].update(data.get("gravacao", {}))
        notes = data.get("anotacoes")
        if isinstance(notes, list):
            cfg["anotacoes"] = [str(t).strip() for t in notes if str(t).strip()]
        if data.get("tema") in ("escuro", "claro", "contraste"):
            cfg["tema"] = data["tema"]
    except FileNotFoundError:
        pass
    except Exception as ex:  # arquivo corrompido: começa do padrão
        print(f"[config] ignorando {path}: {ex}")
    for e in ROLES:
        cfg["cameras"][e]["roi"] = clean_roi(cfg["cameras"][e].get("roi"))
    cfg["cameras"][EXTRA]["roi"] = None
    if cfg["gravacao"].get("modo") not in MODES:
        cfg["gravacao"]["modo"] = "rapido"
    if cfg["gravacao"].get("formato") not in VIDEO_FORMATS:
        cfg["gravacao"]["formato"] = "mp4"
    return cfg


# ── recorte (ROI) ──────────────────────────────────────────────────────
# O recorte é guardado em FRAÇÕES DO SENSOR INTEIRO já orientado (x, y, w, h
# em 0..1) -- o quadro de 640×480. Cada modo vê só a sua janela do sensor
# (MODES[...]["janela"]): roi_to_frame/roi_from_frame convertem. Assim o
# mesmo recorte cai sobre o mesmo pedaço do olho nos dois modos; em 320×240
# a parte que fica fora da janela é cortada. Recortes de versões antigas
# foram desenhados na tela Câmeras em 640×480, onde quadro = sensor.
ROI_MIN = 0.03   # menor lado aceito, em fração (≈ 19 px do sensor)


def clean_roi(r):
    try:
        x, y, w, h = (float(v) for v in r)
    except (TypeError, ValueError):
        return None
    x, y = min(max(x, 0.0), 1.0), min(max(y, 0.0), 1.0)
    w, h = min(w, 1.0 - x), min(h, 1.0 - y)
    if w < ROI_MIN or h < ROI_MIN or (w > 0.999 and h > 0.999):
        return None
    return [round(x, 5), round(y, 5), round(w, 5), round(h, 5)]


def roi_rotate(r, deg: int):
    """Leva o recorte junto quando a imagem gira (múltiplos de 90°)."""
    if r is None:
        return None
    x, y, w, h = r
    for _ in range((deg // 90) % 4):          # 90° horário por vez
        x, y, w, h = 1.0 - (y + h), x, h, w
    return clean_roi([x, y, w, h])


def roi_flip(r):
    if r is None:
        return None
    x, y, w, h = r
    return clean_roi([1.0 - (x + w), y, w, h])


def roi_to_frame(r, mode_key: str | None):
    """Recorte no sensor -> recorte no quadro deste modo (None = inteiro)."""
    if r is None or mode_key not in MODES:
        return r
    wx, wy, ww, wh = MODES[mode_key]["janela"]
    x0, y0 = max(0.0, (r[0] - wx) / ww), max(0.0, (r[1] - wy) / wh)
    x1, y1 = min(1.0, (r[0] + r[2] - wx) / ww), min(1.0, (r[1] + r[3] - wy) / wh)
    if x1 - x0 < ROI_MIN or y1 - y0 < ROI_MIN:      # recorte fora da janela: quadro inteiro
        return None
    if x1 - x0 > 0.999 and y1 - y0 > 0.999:
        return None
    return [x0, y0, x1 - x0, y1 - y0]


def roi_from_frame(r, mode_key: str | None):
    """Recorte desenhado no quadro deste modo -> recorte no sensor."""
    if r is None or mode_key not in MODES:
        return clean_roi(r)
    wx, wy, ww, wh = MODES[mode_key]["janela"]
    return clean_roi([wx + r[0] * ww, wy + r[1] * wh, r[2] * ww, r[3] * wh])


def roi_pixels(r, W: int, H: int):
    """(x0, y0, x1, y1) em pixels, ou None para quadro inteiro."""
    if r is None:
        return None
    x0, y0 = int(round(r[0] * W)), int(round(r[1] * H))
    x1, y1 = int(round((r[0] + r[2]) * W)), int(round((r[1] + r[3]) * H))
    x0, y0 = min(max(x0, 0), W - 16), min(max(y0, 0), H - 16)
    x1, y1 = min(max(x1, x0 + 16), W), min(max(y1, y0 + 16), H)
    return x0, y0, x1, y1


def roi_text(r, W: int, H: int) -> str:
    px = roi_pixels(r, W, H)
    if px is None:
        return f"quadro inteiro {W}×{H}"
    return f"recorte {px[2] - px[0]}×{px[3] - px[1]} de {W}×{H}"


def save_config(path: Path, cfg: dict) -> None:
    try:
        path.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), encoding="utf-8")
    except Exception as ex:
        print(f"[config] não foi possível salvar {path}: {ex}")


def safe_name(text: str) -> str:
    s = re.sub(r"[^\w\-]+", "_", (text or "").strip()).strip("_")
    return s[:40] or "sem_id"


def asset(name: str) -> Path:
    """Arquivo de assets/ (ao lado do script, ou dentro do .exe do PyInstaller)."""
    base = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
    return base / "assets" / name


def open_folder(path: Path) -> None:
    try:
        if sys.platform.startswith("win"):
            os.startfile(str(path))  # type: ignore[attr-defined]
        elif sys.platform == "darwin":
            subprocess.Popen(["open", str(path)])
        else:
            subprocess.Popen(["xdg-open", str(path)])
    except Exception as ex:
        print(f"[abrir pasta] {ex}")


# ════════════════════════════════════════════════════════════════════════
#  Câmeras
# ════════════════════════════════════════════════════════════════════════

BACKENDS = {
    "v4l2": "CAP_V4L2", "gstreamer": "CAP_GSTREAMER", "dshow": "CAP_DSHOW",
    "msmf": "CAP_MSMF", "avfoundation": "CAP_AVFOUNDATION", "ffmpeg": "CAP_FFMPEG",
    "any": "CAP_ANY",
}


def backend_api(name: str = "auto") -> int:
    """V4L2 no Linux (o GStreamer do Raspberry Pi OS ignora os ajustes e
    derruba o streaming), DirectShow no Windows, AVFoundation no macOS."""
    if name != "auto":
        return getattr(cv2, BACKENDS[name])
    if sys.platform.startswith("linux"):
        return cv2.CAP_V4L2
    if sys.platform.startswith("win"):
        return cv2.CAP_DSHOW
    if sys.platform == "darwin":
        return cv2.CAP_AVFOUNDATION
    return cv2.CAP_ANY


def _read_text(p: str) -> str:
    try:
        with open(p, encoding="utf-8", errors="replace") as f:
            return f.read().strip()
    except OSError:
        return ""


def list_cameras(backend: str = "auto", in_use: tuple = ()) -> list[dict]:
    """Lista as câmeras. No Linux usa o sysfs (não abre nada) e identifica
    cada câmera pela PORTA USB (/dev/v4l/by-path), que é estável mesmo com
    duas câmeras idênticas -- o número /dev/videoN pode mudar entre boots."""
    if sys.platform.startswith("linux") and os.path.isdir("/sys/class/video4linux"):
        by_path: dict[str, str] = {}
        for link in sorted(glob.glob("/dev/v4l/by-path/*")):
            by_path.setdefault(os.path.realpath(link), os.path.basename(link))
        usb, other = [], []
        for sysdir in glob.glob("/sys/class/video4linux/video*"):
            m = re.search(r"video(\d+)$", sysdir)
            if not m:
                continue
            n = int(m.group(1))
            if _read_text(sysdir + "/index") not in ("", "0"):
                continue  # nó de metadados da mesma câmera UVC
            name = _read_text(sysdir + "/name") or f"video{n}"
            pid = by_path.get(f"/dev/video{n}")
            port = re.search(r"usb-\d+:([\d.]+):", pid or "")
            cam = {"index": n, "id": pid or f"video{n}",
                   "label": f"#{n} · {name}" + (f" · USB {port.group(1)}" if port else "")}
            # O Pi 5 expõe vários /dev/video internos (pispbe, hevc...):
            # só interessam as câmeras USB.
            (usb if "usb" in os.path.realpath(sysdir + "/device") else other).append(cam)
        found = usb or other
        return sorted(found, key=lambda c: c["index"])

    api = backend_api(backend)
    found = []
    for i in range(6):
        if i in in_use:
            found.append({"index": i, "id": f"idx{i}", "label": f"#{i} · câmera"})
            continue
        cap = cv2.VideoCapture(i, api)
        ok = cap.isOpened()
        cap.release()
        if ok:
            found.append({"index": i, "id": f"idx{i}", "label": f"#{i} · câmera"})
    return found


@dataclass
class Frame:
    img: np.ndarray      # já rotacionada/espelhada (vista do examinador)
    t: float             # time.monotonic() na chegada do quadro
    t_drv: float         # timestamp do driver V4L2 em s (nan se indisponível)
    n: int               # contador de quadros da câmera
    full: np.ndarray | None = None   # quadro inteiro antes do recorte (só para a tela de recorte)


class SimCapture:
    """Imita cv2.VideoCapture com um olho sintético (modo --simular).
    `target` é ajustado pela tela de motilidade; None = sacadas aleatórias.
    O movimento é conjugado: as duas câmeras simuladas seguem o mesmo alvo.
    Uma "lanterna" alterna em ciclos de 9 s (escuro, câmera par, câmera
    ímpar): o olho iluminado fica mais claro e as DUAS pupilas contraem,
    menos quando a luz está no olho da câmera par (simula DPAR nesse olho).
    `scene=True` (câmera extra) desenha um rosto em vez de um olho."""
    target = None
    _goal = (0.0, 0.0)
    _next_sacc = 0.0

    def __init__(self, index: int, w: int, h: int, fps: float, scene: bool = False):
        self.index, self.w, self.h, self.fps, self.scene = index, w, h, fps, scene
        self.t_next = time.monotonic()
        self.t_last = self.t_next
        self.gx = self.gy = 0.0
        rng = np.random.default_rng(index)
        self.noise = [rng.integers(0, 14, (h, w, 3), dtype=np.uint8) for _ in range(5)]
        self.k = 0
        # olho: mesmo tamanho em pixels nos dois modos, como o GC0308 (que em
        # 320×240 entrega o centro do sensor); o rosto da extra escala
        s = h / 240 if scene else 1.0
        self.s = s
        self.skin = np.full((h, w, 3), 62, np.uint8)
        mask = np.zeros((h, w), np.uint8)
        cv2.ellipse(mask, (w // 2, h // 2), (int(125 * s), int(68 * s)), 0, 0, 360, 255, -1, cv2.LINE_AA)
        self.mask = cv2.merge([mask] * 3).astype(np.float32) / 255.0
        self.rng = rng
        self.pr = 22.0

    # estimulador LED simulado (modo LED, teclas 2/3/4): (início, nº de flashes);
    # o "relógio do ATtiny" anda 3 % devagar, para exercitar a correção de escala
    led = None
    led_par = {"OD": 0, "OE": 1}       # paridade da câmera de cada olho
    led_scale = 1.03
    lantern = True                     # lanterna em ciclos (desligada no modo LED)

    @staticmethod
    def lit(now: float) -> set:
        """Paridades das câmeras com luz (vazio = escuro)."""
        if SimCapture.led is not None:
            t0, n = SimCapture.led
            t = (now - t0) / SimCapture.led_scale
            if t < 0:
                return set()
            if t < 0.25 * n:                                   # código: 100 ms aceso / 150 apagado
                return {0, 1} if t % 0.25 < 0.1 else set()
            t -= 0.25 * n + LED_BASAL_S
            for s, d in LED_PROTOCOLS[n]["passos"] if t >= 0 and n in LED_PROTOCOLS else ():
                if t < d:
                    return {SimCapture.led_par[x] for x in LED_LIT[s]}
                t -= d
            if t > 0:
                SimCapture.led = None
            return set()
        if not SimCapture.lantern:
            return set()
        return (set(), {0}, {1})[int(now / 3.0) % 3]

    def isOpened(self):
        return True

    def set(self, *a):
        return True

    def get(self, prop):
        return 0.0

    def release(self):
        pass

    def read(self):
        now = time.monotonic()
        if self.t_next > now:
            time.sleep(self.t_next - now)
        now = time.monotonic()
        self.t_next = max(self.t_next + 1.0 / self.fps, now - 0.05)
        dt, self.t_last = now - self.t_last, now

        if SimCapture.target is None:
            if now >= SimCapture._next_sacc:
                SimCapture._goal = (float(self.rng.uniform(-0.9, 0.9)), float(self.rng.uniform(-0.6, 0.6)))
                SimCapture._next_sacc = now + float(self.rng.uniform(0.5, 1.2))
            goal = SimCapture._goal
        else:
            goal = SimCapture.target
        a = 1.0 - math.exp(-dt / 0.015)
        self.gx += (goal[0] - self.gx) * a
        self.gy += (goal[1] - self.gy) * a

        s, w, h = self.s, self.w, self.h
        if self.scene:
            img = self._face(now)
        else:
            eye = np.full((h, w, 3), 200, np.uint8)
            ix, iy = int(w / 2 + self.gx * 60 * s), int(h / 2 + self.gy * 34 * s)
            lit = SimCapture.lit(now)
            drive = min(1.0, sum({0: 0.55, 1: 1.0}[p] for p in lit))   # câmera par: resposta menor (DPAR)
            self.pr += (22.0 * (1 - 0.5 * drive) - self.pr) * (1.0 - math.exp(-dt / 0.45))
            pr = self.pr * s
            cv2.circle(eye, (ix, iy), int(54 * s), (92, 92, 92), -1, cv2.LINE_AA)
            cv2.circle(eye, (ix, iy), int(pr), (28, 28, 28), -1, cv2.LINE_AA)
            cv2.circle(eye, (ix + int(9 * s), iy - int(9 * s)), max(2, int(4 * s)), (250, 250, 250), -1, cv2.LINE_AA)
            img = eye * self.mask + self.skin * (1 - self.mask)
            gain = 1.25 if self.index % 2 in lit else 0.8
            img = np.clip(img * gain, 0, 255).astype(np.uint8)
        img = cv2.add(img, self.noise[self.k % len(self.noise)])
        self.k += 1
        cv2.putText(img, f"SIM #{self.index}", (int(8 * s), int(22 * s)), cv2.FONT_HERSHEY_SIMPLEX,
                    0.5 * s, (170, 170, 170), 1, cv2.LINE_AA)
        return True, img

    def _face(self, now):
        s, w, h = self.s, self.w, self.h
        img = np.full((h, w, 3), 48, np.uint8)
        cx, cy = w // 2 + int(10 * s * math.sin(now / 3)), h // 2
        cv2.ellipse(img, (cx, cy), (int(80 * s), int(105 * s)), 0, 0, 360, (150, 150, 150), -1, cv2.LINE_AA)
        for sx in (-1, 1):
            ex, ey = cx + sx * int(34 * s), cy - int(18 * s)
            cv2.ellipse(img, (ex, ey), (int(18 * s), int(9 * s)), 0, 0, 360, (215, 215, 215), -1, cv2.LINE_AA)
            cv2.circle(img, (ex + int(self.gx * 9 * s), ey + int(self.gy * 4 * s)), int(6 * s), (40, 40, 40), -1)
        cv2.ellipse(img, (cx, cy + int(48 * s)), (int(24 * s), int(8 * s)), 0, 0, 180, (90, 90, 90), 2, cv2.LINE_AA)
        return img


class Camera:
    """Uma câmera em thread própria. Cada quadro recebe o instante de
    chegada e é entregue a) como `latest` para a interface e b) aos
    `listeners` (o gravador), sem perder quadros."""

    def __init__(self, eye: str, backend: str = "auto", sim: bool = False):
        self.eye = eye
        self.backend = backend
        self.sim = sim
        self.cap = None
        self.thread = None
        self.running = False
        self.lock = threading.Lock()
        self.latest: Frame | None = None
        self.listeners: list = []
        self.rotation = 0
        self.flip = False
        self.roi = None          # [x, y, w, h] em frações do sensor, ou None
        self.index: int | None = None
        self.mode_key: str | None = None
        self.status = "fechada"
        self.note = ""
        self.n = 0
        self._times: deque = deque(maxlen=300)

    # -- abrir / fechar ---------------------------------------------------
    def _open_cap(self, index: int, m: dict):
        if self.sim:
            return SimCapture(index, m["w"], m["h"], m["fps"], scene=self.eye == EXTRA), ""
        api = backend_api(self.backend)
        # 1a tentativa pede o FPS; se o driver engasgar, reabre sem pedir.
        for set_fps in (True, False):
            cap = cv2.VideoCapture(index, api)
            if not cap.isOpened():
                cap.release()
                return None, "não abriu"
            cap.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*"MJPG"))
            cap.set(cv2.CAP_PROP_FRAME_WIDTH, m["w"])
            cap.set(cv2.CAP_PROP_FRAME_HEIGHT, m["h"])
            if set_fps:
                cap.set(cv2.CAP_PROP_FPS, m["fps"])
            t0 = time.monotonic()
            while time.monotonic() - t0 < 3.0:
                ok, img = cap.read()
                if ok and img is not None and img.size:
                    return cap, ("" if set_fps else "o driver recusou o pedido de FPS")
            cap.release()
        return None, "abriu mas não entrega quadros"

    def open(self, index: int | None, mode_key: str) -> bool:
        """Bloqueante (chamar fora da thread da interface)."""
        self.close()
        self.index, self.mode_key = index, mode_key
        if index is None:
            self.status = "sem câmera"
            return False
        self.status = "abrindo"
        cap, note = self._open_cap(index, MODES[mode_key])
        self.note = note
        if cap is None:
            self.status = "falhou: " + note
            return False
        self.cap = cap
        self.n = 0
        self._times.clear()
        self.running = True
        self.thread = threading.Thread(target=self._loop, name=f"cam-{index}", daemon=True)
        self.thread.start()
        self.status = "ok"
        return True

    def close(self) -> None:
        self.running = False
        if self.thread is not None:
            self.thread.join(timeout=2.0)
        if self.cap is not None:
            try:
                self.cap.release()
            except Exception:
                pass
        self.cap = None
        self.thread = None
        with self.lock:
            self.latest = None
        self._times.clear()
        self.status = "fechada"

    # -- laço de captura --------------------------------------------------
    def _orient(self, img: np.ndarray) -> np.ndarray:
        r = self.rotation % 360
        if r == 90:
            img = cv2.rotate(img, cv2.ROTATE_90_CLOCKWISE)
        elif r == 180:
            img = cv2.rotate(img, cv2.ROTATE_180)
        elif r == 270:
            img = cv2.rotate(img, cv2.ROTATE_90_COUNTERCLOCKWISE)
        if self.flip:
            img = cv2.flip(img, 1)
        return img

    def _loop(self) -> None:
        cap = self.cap
        use_drv = (not self.sim) and sys.platform.startswith("linux")
        last_ok = time.monotonic()
        while self.running:
            ok, img = cap.read()
            t = time.monotonic()
            if not ok or img is None:
                if t - last_ok > 1.0:
                    self.status = "sem sinal"
                time.sleep(0.005)
                continue
            last_ok = t
            if self.status != "ok":
                self.status = "ok"
            t_drv = float("nan")
            if use_drv:
                v = cap.get(cv2.CAP_PROP_POS_MSEC)
                if v and v > 0:
                    t_drv = v / 1000.0
            if img.ndim == 2:
                img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
            full = self._orient(img)
            px = roi_pixels(roi_to_frame(self.roi, self.mode_key), full.shape[1], full.shape[0])
            img = full if px is None else np.ascontiguousarray(full[px[1]:px[3], px[0]:px[2]])
            self.n += 1
            fr = Frame(img, t, t_drv, self.n, full)
            with self.lock:
                self.latest = fr
            self._times.append(t)
            for cb in list(self.listeners):
                try:
                    cb(fr)
                except Exception as ex:
                    print(f"[{self.eye}] listener: {ex}")

    # -- consulta ---------------------------------------------------------
    def latest_frame(self) -> Frame | None:
        with self.lock:
            return self.latest

    @property
    def fps(self) -> float:
        try:
            ts = tuple(self._times)
        except RuntimeError:
            return 0.0
        now = time.monotonic()
        ts = [t for t in ts if now - t < 1.5]
        if len(ts) < 3 or ts[-1] - ts[0] <= 0:
            return 0.0
        return (len(ts) - 1) / (ts[-1] - ts[0])

    @property
    def ok(self) -> bool:
        return self.status == "ok" and self.latest is not None


class CameraRig:
    """As câmeras dos dois olhos, a extra (opcional) e a configuração.
    A extra só abre se o usuário escolheu uma câmera para ela. Abrir/fechar é lento e às vezes
    trava por segundos, então toda operação de hardware roda serializada
    numa thread própria (nunca duas aberturas simultâneas do mesmo
    dispositivo -- causa de 'Device busy' numa versão anterior)."""

    def __init__(self, cfg: dict, save_cb=None, sim: bool = False, backend: str = "auto"):
        self.cfg = cfg
        self.save_cb = save_cb or (lambda: None)
        self.sim = sim
        self.backend = backend
        self.cams = {e: Camera(e, backend, sim) for e in ROLES}
        for e in ROLES:
            self.cams[e].rotation = int(cfg["cameras"][e].get("rotation", 0))
            self.cams[e].flip = bool(cfg["cameras"][e].get("flip", False))
            self.cams[e].roi = clean_roi(cfg["cameras"][e].get("roi"))
        self.mode_key: str | None = None
        self.available: list[dict] = []
        self._jobs: queue.Queue = queue.Queue()
        self._pending = 0
        self._plock = threading.Lock()
        threading.Thread(target=self._worker, name="rig", daemon=True).start()

    # -- fila de trabalho -------------------------------------------------
    def _worker(self):
        while True:
            fn = self._jobs.get()
            if fn is None:
                break
            try:
                fn()
            except Exception as ex:
                print(f"[câmeras] {ex}")
            finally:
                with self._plock:
                    self._pending -= 1

    def _submit(self, fn):
        with self._plock:
            self._pending += 1
        self._jobs.put(fn)

    @property
    def busy(self) -> bool:
        return self._pending > 0

    def wait_idle(self, timeout: float = 15.0) -> bool:
        t0 = time.monotonic()
        while self.busy and time.monotonic() - t0 < timeout:
            time.sleep(0.05)
        return not self.busy

    # -- descoberta e atribuição -----------------------------------------
    def scan(self):
        if self.sim:
            self.available = [{"index": i, "id": f"sim{i}", "label": f"#{i} · câmera simulada"} for i in range(3)]
        else:
            in_use = tuple(c.index for c in self.cams.values() if c.cap is not None)
            self.available = list_cameras(self.backend, in_use)

    def _resolve(self) -> dict:
        by_id = {c["id"]: c["index"] for c in self.available}
        idxs = [c["index"] for c in self.available]
        used, out = set(), {}
        for e in ROLES:
            cc = self.cfg["cameras"][e]
            idx = by_id.get(cc.get("id")) if cc.get("id") else None
            # a extra só volta pelo número se não tinha id (o número muda entre boots)
            if idx is None and cc.get("index") in idxs and cc.get("index") not in used \
                    and (e != EXTRA or not cc.get("id")):
                idx = cc.get("index")
            if idx in used:
                idx = None
            out[e] = idx
            if idx is not None:
                used.add(idx)
        for e in EYES:
            if out[e] is None:
                free = [i for i in idxs if i not in used]
                if free:
                    out[e] = free[0]
                    used.add(free[0])
        return out

    def _assign(self, eye: str, index: int | None):
        cc = self.cfg["cameras"][eye]
        cc["index"] = index
        cc["id"] = next((c["id"] for c in self.available if c["index"] == index), None)

    def label_for(self, index) -> str:
        for c in self.available:
            if c["index"] == index:
                return c["label"]
        return "—" if index is None else f"#{index}"

    # -- operações --------------------------------------------------------
    def start(self, mode_key: str):
        """(Re)descobre as câmeras e abre as duas no modo pedido."""
        def job():
            for c in self.cams.values():
                c.close()
            self.scan()
            idx = self._resolve()
            self.mode_key = mode_key
            for e in ROLES:
                self._assign(e, idx[e])
                self.cams[e].open(idx[e], EXTRA_MODE if e == EXTRA else mode_key)
            self.save_cb()
        self.mode_key = mode_key
        self._submit(job)

    def set_mode(self, mode_key: str, force: bool = False):
        if mode_key == self.mode_key and not force:
            return
        self.mode_key = mode_key

        def job():
            # fecha as duas antes de abrir: libera banda USB e evita 'busy'
            # (a extra fica como está: o modo dela não muda)
            idx = {e: self.cams[e].index for e in EYES}
            for e in EYES:
                self.cams[e].close()
            for e in EYES:
                self.cams[e].open(idx[e], mode_key)
        self._submit(job)

    def swap(self):
        """Troca OD <-> OE. Rotação e espelhamento acompanham a câmera física
        (dependem de como ELA está montada), por isso trocam junto."""
        a, b = self.cams["OD"], self.cams["OE"]
        self.cams = {**self.cams, "OD": b, "OE": a}     # a extra fica
        b.eye, a.eye = "OD", "OE"
        c = self.cfg["cameras"]
        c["OD"], c["OE"] = c["OE"], c["OD"]
        self.save_cb()

    def set_orientation(self, eye: str, rotation: int | None = None, flip: bool | None = None):
        """Gira/espelha e leva o recorte junto (ele continua sobre o olho)."""
        cam, cc = self.cams[eye], self.cfg["cameras"][eye]
        roi = cam.roi
        if rotation is not None:
            roi = roi_rotate(roi, (rotation - cam.rotation) % 360)
            cam.rotation = rotation % 360
            cc["rotation"] = cam.rotation
        if flip is not None and bool(flip) != cam.flip:
            roi = roi_flip(roi)
            cam.flip = bool(flip)
            cc["flip"] = cam.flip
        cam.roi = cc["roi"] = roi
        self.save_cb()

    def set_roi(self, eye: str, roi):
        roi = clean_roi(roi)
        self.cams[eye].roi = roi
        self.cfg["cameras"][eye]["roi"] = roi
        self.save_cb()

    def _mode_for(self, role: str) -> str:
        return EXTRA_MODE if role == EXTRA else (self.mode_key or MOTILITY_MODE)

    def cycle(self, role: str, step: int):
        """Passa este papel (OD, OE ou extra) para a próxima câmera da lista
        -- TODAS as câmeras, inclusive as que estão em outro papel (na extra
        a lista começa com 'nenhuma'). Se a câmera escolhida está em outro
        papel, os dois trocam: OD <-> OE é a troca normal (orientação e
        recorte vão junto); entre um olho e a extra só as câmeras trocam, e
        um olho que ficaria sem câmera pega a primeira livre (ex.: a webcam
        do notebook caiu num olho -- ◀ ▶ na extra a puxa para lá e o olho
        fica com a câmera IR que sobrou)."""
        idxs = [c["index"] for c in self.available]
        if role == EXTRA:
            idxs = [None] + idxs
        if not idxs:
            return
        cur = self.cams[role].index
        pos = idxs.index(cur) if cur in idxs else -1
        new = idxs[(pos + step) % len(idxs)]
        if new == cur:
            return
        holder = next((r for r in ROLES if r != role and new is not None and self.cams[r].index == new), None)
        if holder is not None and role in EYES and holder in EYES:
            self.swap()
            return
        give = cur                                  # o que o outro papel recebe na troca
        if holder is not None and give is None and holder in EYES:
            used = {self.cams[r].index for r in ROLES}
            give = next((i for i in idxs if i is not None and i not in used), None)

        def job():
            if holder is not None:
                self.cams[holder].close()           # nunca abrir o mesmo dispositivo duas vezes
                self.cams[role].close()
                self._assign(holder, give)
                self._assign(role, new)
                self.cams[role].open(new, self._mode_for(role))
                self.cams[holder].open(give, self._mode_for(holder))
            else:
                self._assign(role, new)
                self.cams[role].open(new, self._mode_for(role))
            self.save_cb()
        self._submit(job)

    def snapshot(self) -> dict:
        return {e: self.cams[e].latest_frame() for e in EYES}

    def shutdown(self):
        for c in self.cams.values():
            c.close()
        self._jobs.put(None)


# ════════════════════════════════════════════════════════════════════════
#  Pupila
# ════════════════════════════════════════════════════════════════════════

# Tamanho do olho na posição atual das câmeras, em PIXELS: raio da íris
# ~54 px (gravações de teste em 320×240: 43–67 px, mediana 54; fotos em
# 640×480: 54 px). É o mesmo nos dois modos porque o GC0308 em 320×240 NÃO
# reduz a imagem: entrega o CENTRO do sensor na mesma escala (1 px = 1 px,
# medido) -- só o campo de visão muda. Também não muda com recorte nem
# giro. Círculos fora dessa faixa (pele, sobrancelha, a órbita inteira)
# são descartados; depois de ~15 medidas boas a faixa se estreita em
# volta da íris real do paciente.
IRIS_R_PX = 54.0
IRIS_R_RANGE = (0.70, 1.35)       # tolerância sobre o esperado: 38–73 px
PUPIL_IRIS_RANGE = (0.12, 0.72)   # pupila / íris: ~1,4 a 8,4 mm numa íris de 11,7 mm (6,5–39 px de raio)
HVID_MM = 11.7                    # diâmetro horizontal médio da íris (adulto)
PUPIL_MIN_CONF = 0.35


@dataclass
class PupilReading:
    x: float              # centro da pupila (px do quadro analisado)
    y: float
    r: float              # raio da pupila = semieixo MAIOR da elipse (o olhar oblíquo encurta o menor)
    ellipse: tuple        # ((cx, cy), (eixo1, eixo2), ângulo) para desenhar
    iris: tuple           # (cx, cy, raio) -- raio = mediana aprendida
    ratio: float          # diâmetro pupila / diâmetro íris
    mm: float             # estimativa: ratio × HVID_MM
    conf: float           # 0..1


def _disk_mean(g, cx, cy, r0, r1):
    """(média, pixels) do anel r0..r1 em volta de (cx, cy), ou None."""
    h, w = g.shape[:2]
    x0, x1 = max(0, int(cx - r1)), min(w, int(cx + r1) + 1)
    y0, y1 = max(0, int(cy - r1)), min(h, int(cy + r1) + 1)
    if x1 - x0 < 2 or y1 - y0 < 2:
        return None
    yy, xx = np.ogrid[y0:y1, x0:x1]
    d2 = (xx - cx) ** 2 + (yy - cy) ** 2
    m = (d2 >= r0 * r0) & (d2 <= r1 * r1)
    if m.sum() < 8:
        return None
    px = g[y0:y1, x0:x1][m]
    return float(px.mean()), px


def _has_glint(g, x, y, r, base) -> bool:
    """Reflexo corneano dos LEDs IR dentro da íris: pele, pálpebra fechada e
    sobrancelha não têm. `base` = nível de cinza da íris."""
    inner = _disk_mean(g, x, y, 0, r * 0.85)
    if inner is None:
        return False
    bright = inner[1] >= max(150.0, base + 70)
    return bool(bright.any()) and bright.mean() < 0.05


LIMBUS_SECTOR_DEG = 35.0    # meia abertura dos setores horizontais (3 e 9 h)
LIMBUS_STEP_DEG = 2.5


def _circle_lsq(pts):
    """Círculo de mínimos quadrados (Kåsa) pelos pontos."""
    x, y = pts[:, 0].astype(np.float64), pts[:, 1].astype(np.float64)
    a = np.stack([2 * x, 2 * y, np.ones_like(x)], 1)
    cx, cy, c = np.linalg.lstsq(a, x * x + y * y, rcond=None)[0]
    return float(cx), float(cy), float(math.sqrt(max(1e-9, c + cx * cx + cy * cy)))


def _limbus_fit(g, cx, cy, r_ref, r_min=None):
    """Borda da íris (limbo) medida só nos setores HORIZONTAIS, onde pálpebra,
    cílios e sobrancelha não cobrem a íris -- é também onde se define o
    diâmetro horizontal (HVID) de 11,7 mm. Em cada raio a partir de (cx, cy),
    a borda escuro->claro (íris->esclera) mais forte; círculo por RANSAC
    (amostras com os dois lados) e refinado nos inliers. `r_min` (além da
    borda da pupila) evita confundir a pupila dilatada com o limbo.
    Devolve (cx, cy, r) ou None se os dois lados não forem achados."""
    h, w = g.shape[:2]
    r0, r1 = max(r_ref * 0.70, r_min or 0.0), r_ref * 1.35
    rs = np.arange(int(r0), int(r1) + 1, dtype=np.float32)
    if len(rs) < 6:
        return None
    half = np.arange(-LIMBUS_SECTOR_DEG, LIMBUS_SECTOR_DEG + 1e-6, LIMBUS_STEP_DEG)
    angs = np.deg2rad(np.r_[half, 180.0 + half])
    side = np.r_[np.zeros(len(half), int), np.ones(len(half), int)]       # 0 = direita da imagem, 1 = esquerda
    xs = (cx + np.outer(np.cos(angs), rs)).astype(np.float32)
    ys = (cy + np.outer(np.sin(angs), rs)).astype(np.float32)
    inside = (xs.min(1) >= 1) & (xs.max(1) <= w - 2) & (ys.min(1) >= 1) & (ys.max(1) <= h - 2)
    # só a região dos raios (mais rápido que a imagem inteira)
    m = int(r1) + 8
    x0, y0 = max(0, int(cx) - m), max(0, int(cy - r1 * 0.6) - 8)
    x1, y1 = min(w, int(cx) + m + 1), min(h, int(cy + r1 * 0.6) + 9)
    if x1 - x0 < 8 or y1 - y0 < 8:
        return None
    blur = cv2.GaussianBlur(g[y0:y1, x0:x1], (0, 0), max(1.0, r_ref * 0.035)).astype(np.float32)
    prof = cv2.remap(blur, xs - x0, ys - y0, cv2.INTER_LINEAR)
    d = prof[:, 3:] - prof[:, :-3]
    k = d.argmax(1)
    strength = d.max(1)
    ok = inside & (strength > 0)
    if ok.sum() < 10:
        return None
    ok &= strength > max(4.0, 0.4 * float(np.median(strength[ok])))
    if (ok & (side == 0)).sum() < 4 or (ok & (side == 1)).sum() < 4:
        return None
    rr = rs[k] + 1.5
    pts = np.stack([cx + np.cos(angs) * rr, cy + np.sin(angs) * rr], 1)[ok]
    sd = side[ok]
    i0, i1 = np.where(sd == 0)[0], np.where(sd == 1)[0]
    # RANSAC vetorizado: 80 círculos, cada um com 2 pontos de um lado e 1 do outro
    rng = np.random.default_rng(1)
    n = 40
    tri = np.concatenate([np.stack([rng.choice(i0, n), rng.choice(i0, n), rng.choice(i1, n)], 1),
                          np.stack([rng.choice(i1, n), rng.choice(i1, n), rng.choice(i0, n)], 1)])
    tri = tri[tri[:, 0] != tri[:, 1]]
    (x1, y1), (x2, y2), (x3, y3) = [(pts[tri[:, k], 0], pts[tri[:, k], 1]) for k in range(3)]
    dd = 2 * (x1 * (y2 - y3) + x2 * (y3 - y1) + x3 * (y1 - y2))
    keep = np.abs(dd) > 1e-6
    dd = np.where(keep, dd, 1.0)
    q1, q2, q3 = x1 * x1 + y1 * y1, x2 * x2 + y2 * y2, x3 * x3 + y3 * y3
    ux = (q1 * (y2 - y3) + q2 * (y3 - y1) + q3 * (y1 - y2)) / dd
    uy = (q1 * (x3 - x2) + q2 * (x1 - x3) + q3 * (x2 - x1)) / dd
    ur = np.hypot(x1 - ux, y1 - uy)
    keep &= (ur >= r0) & (ur <= r1)
    tol = max(1.5, r_ref * 0.03)
    inl = np.abs(np.hypot(pts[None, :, 0] - ux[:, None], pts[None, :, 1] - uy[:, None]) - ur[:, None]) <= tol
    n_in = inl.sum(1)
    sides_ok = (inl[:, sd == 0].sum(1) >= 3) & (inl[:, sd == 1].sum(1) >= 3)
    score = np.where(keep & sides_ok, n_in, -1)
    k = int(score.argmax()) if len(score) else 0
    best, best_n = (inl[k], int(score[k])) if len(score) and score[k] > 0 else (None, 0)
    if best is None or best_n < 12:
        return None
    fx, fy, fr = _circle_lsq(pts[best])
    if not (r0 <= fr <= r1) or math.hypot(fx - cx, fy - cy) > 0.35 * r_ref:
        return None
    return fx, fy, fr


class PupilTracker:
    """Acha íris e pupila quadro a quadro (um por olho, guarda estado).

    1. Íris (localização): círculo de Hough só na faixa de tamanho
       esperada, mais escuro que a volta e com o reflexo dos LEDs dentro.
    2. Pupila: 'starburst' a partir de alguns pontos de partida dentro da
       íris; em cada raio, a borda escuro->claro mais forte na faixa
       possível; elipse nas bordas coerentes. Reflexos são apagados antes.
    3. Íris (medida): limbo só nos setores horizontais (_limbus_fit), a
       partir do centro da pupila; se o centro mudou, a pupila é refeita.
       Pupila fora do centro da íris (> 0,3 raio) = medida descartada.
    O raio da íris não muda: a mediana das medidas do limbo serve para
    estreitar a busca e é a régua da pupila (mm = razão × 11,7 mm)."""

    def __init__(self, iris_r_px: float = IRIS_R_PX):
        self.r_prior = float(iris_r_px)
        self.iris_r: deque = deque(maxlen=150)
        self.prev = None
        self.miss = 0

    @property
    def learned(self) -> bool:
        return len(self.iris_r) >= 15

    @property
    def r_iris(self) -> float:
        return float(np.median(self.iris_r)) if self.learned else self.r_prior

    def _find_iris(self, g):
        r = self.r_iris
        lo, hi = (0.85, 1.18) if self.learned else IRIS_R_RANGE
        s = min(1.0, 36.0 / r)
        small = cv2.resize(g, None, fx=s, fy=s, interpolation=cv2.INTER_AREA) if s < 1 else g
        small = cv2.medianBlur(small, 5)
        rs = r * s
        c = cv2.HoughCircles(small, cv2.HOUGH_GRADIENT, dp=1.5, minDist=max(4.0, rs * 0.5), param1=60,
                             param2=18, minRadius=max(3, int(rs * lo)), maxRadius=int(rs * hi) + 1)
        best, best_sc = None, -1e9
        if c is not None:
            for x, y, rr in c[0][:8]:
                a = _disk_mean(small, x, y, 0, rr * 0.85)
                b = _disk_mean(small, x, y, rr * 1.1, rr * 1.4)
                if a is None or b is None or b[0] - a[0] < 6:
                    continue
                if not _has_glint(g, x / s, y / s, rr / s, a[0]):
                    continue
                sc = b[0] - a[0]
                if self.prev is not None and self.miss < 15:
                    sc -= 20 * math.hypot(x / s - self.prev[0], y / s - self.prev[1]) / r
                if sc > best_sc:
                    best, best_sc = (x / s, y / s, rr / s), sc
        return best

    def _find_pupil(self, g, iris):
        icx, icy, ir = iris
        R = int(ir * 0.95)
        h, w = g.shape[:2]
        x0, y0 = max(0, int(icx - R)), max(0, int(icy - R))
        x1, y1 = min(w, int(icx + R) + 1), min(h, int(icy + R) + 1)
        crop = g[y0:y1, x0:x1]
        if crop.shape[0] < 12 or crop.shape[1] < 12:
            return None
        med = float(np.median(crop))
        glint = (crop >= max(200, med + 90)).astype(np.uint8)
        seeds = []
        if glint.any():
            glint = cv2.dilate(glint, np.ones((5, 5), np.uint8))
            crop = cv2.inpaint(crop, glint, 3, cv2.INPAINT_TELEA)
            m = cv2.moments(glint, True)
            seeds.append((m["m10"] / m["m00"], m["m01"] / m["m00"]))
        blur = cv2.GaussianBlur(crop, (0, 0), max(1.0, ir * 0.025))
        dark = cv2.GaussianBlur(crop, (0, 0), max(1.5, ir * 0.08))
        cx, cy = icx - x0, icy - y0
        yy, xx = np.ogrid[:crop.shape[0], :crop.shape[1]]
        allowed = ((xx - cx) ** 2 + (yy - cy) ** 2) <= (0.5 * ir) ** 2
        _, _, dmin, _ = cv2.minMaxLoc(np.where(allowed, dark, 255).astype(np.uint8))
        best = None
        for seed in [dmin, (cx, cy)] + seeds:
            fit = self._fit_pupil(blur, glint, seed, (cx, cy), ir)
            if fit is not None and (best is None or fit[4] > best[4]):
                best = fit
        if best is None:
            return None
        px, py, rp, ((ex, ey), ax, ea), conf = best
        return px + x0, py + y0, rp, ((ex + x0, ey + y0), ax, ea), conf

    @staticmethod
    def _fit_pupil(blur, glint, seed, center, ir):
        """Raios a partir do `seed`; raios cuja borda cai sobre um reflexo são
        ignorados. Elipse nas bordas coerentes, duas passadas (a 2ª parte do
        centro da 1ª elipse)."""
        px, py = float(seed[0]), float(seed[1])
        rmin = max(2, int(PUPIL_IRIS_RANGE[0] * ir))
        rmax = max(rmin + 3, int(PUPIL_IRIS_RANGE[1] * ir))
        n_ang = 64
        fl = cv2.WARP_POLAR_LINEAR + cv2.INTER_LINEAR + cv2.WARP_FILL_OUTLIERS
        for _ in range(2):
            pol = cv2.warpPolar(blur, (rmax + 3, n_ang), (px, py), rmax + 3, fl).astype(np.float32)
            band = (pol[:, 2:] - pol[:, :-2])[:, rmin - 1:rmax - 1]
            idx = band.argmax(axis=1) + rmin
            strength = band.max(axis=1)
            good = strength > max(1.0, 0.35 * float(np.median(strength)))
            if glint.any():
                gp = cv2.warpPolar(glint * 255, (rmax + 3, n_ang), (px, py), rmax + 3, fl)
                hit = np.concatenate([np.zeros((n_ang, 1), int), np.cumsum(gp > 0, axis=1)], 1)
                a_, b_ = np.maximum(idx - 3, 0), np.minimum(idx + 4, rmax + 3)
                good &= (hit[np.arange(n_ang), b_] - hit[np.arange(n_ang), a_]) == 0
            if good.sum() < n_ang * 0.3:
                return None
            rmed = float(np.median(idx[good]))
            inl = good & (np.abs(idx - rmed) <= max(2.0, 0.2 * rmed))
            if inl.sum() < 10:
                return None
            ang = np.arange(n_ang)[inl] * 2 * np.pi / n_ang
            pts = np.stack([px + idx[inl] * np.cos(ang), py + idx[inl] * np.sin(ang)], 1).astype(np.float32)
            (ex, ey), (a1, a2), ea = cv2.fitEllipse(pts)
            if not (np.isfinite(a1) and np.isfinite(a2)) or min(a1, a2) < 0.6 * max(a1, a2):
                return None
            px, py = ex, ey
        rp = max(a1, a2) / 2
        if not (PUPIL_IRIS_RANGE[0] * ir <= rp <= PUPIL_IRIS_RANGE[1] * ir):
            return None
        if math.hypot(px - center[0], py - center[1]) > 0.5 * ir:
            return None
        a = _disk_mean(blur, px, py, 0, rp * 0.7)
        b = _disk_mean(blur, px, py, rp * 1.15, rp * 1.45)
        if a is None or b is None or b[0] - a[0] < 4:
            return None
        # contraste em relação ao ruído da íris: vale em imagem escura e clara
        noise = max(1.5, float(np.std(b[1])))
        conf = float(inl.sum() / n_ang * min(1.0, (b[0] - a[0]) / (2.5 * noise)))
        return px, py, rp, ((ex, ey), (a1, a2), ea), conf

    def update(self, img: np.ndarray) -> PupilReading | None:
        g = img if img.ndim == 2 else cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
        iris = self._find_iris(g)
        if iris is None and self.prev is not None and self.miss < 10:
            a = _disk_mean(g, self.prev[0], self.prev[1], 0, self.prev[2] * 0.85)
            if a is not None and _has_glint(g, *self.prev, a[0]):
                iris = self.prev
        if iris is None:
            self.miss += 1
            return None
        # O Hough só LOCALIZA: o círculo inteiro é puxado para cima pelos
        # cílios e pela dobra da pálpebra. Centro e raio vêm do limbo medido
        # nos lados (3 e 9 h), a partir do centro da pupila e além da borda
        # dela; só essas medidas ensinam o raio da íris.
        r_ref = self.r_iris if self.learned else iris[2]
        p = self._find_pupil(g, (iris[0], iris[1], r_ref))
        if p is not None and p[4] >= PUPIL_MIN_CONF:
            limb = _limbus_fit(g, p[0], p[1], r_ref, r_min=1.15 * p[2] + 2)
        else:
            limb = _limbus_fit(g, iris[0], iris[1], r_ref)
        if limb is not None and self.learned and not (0.88 * r_ref <= limb[2] <= 1.12 * r_ref):
            limb = None
        if limb is not None:
            ir = self.r_iris if self.learned else limb[2]
            if p is None or math.hypot(p[0] - limb[0], p[1] - limb[1]) > 0.15 * ir:
                p = self._find_pupil(g, (limb[0], limb[1], ir))   # a íris mudou de lugar: procura de novo
            iris = limb
        else:
            ir = r_ref
        if p is None or p[4] < PUPIL_MIN_CONF:
            self.miss += 1
            return None
        # pupila e íris são quase concêntricas; um centro da íris fora do lugar
        # (pálpebra, sobrancelha) faz a "pupila" virar a própria íris
        if limb is not None and math.hypot(p[0] - iris[0], p[1] - iris[1]) > 0.3 * ir:
            self.miss += 1
            return None
        self.miss = 0
        self.prev = (iris[0], iris[1], ir)
        if limb is not None:
            self.iris_r.append(limb[2])
            ir = self.r_iris if self.learned else limb[2]
        ratio = p[2] / ir
        return PupilReading(p[0], p[1], p[2], p[3], (iris[0], iris[1], ir), ratio, ratio * HVID_MM, p[4])


def draw_pupil(img: np.ndarray, rd: PupilReading | None, label: bool = True) -> np.ndarray:
    """Desenha íris (verde), pupila (laranja) e o diâmetro, NO PRÓPRIO `img`."""
    h, w = img.shape[:2]
    s = max(1, int(round(min(h, w) / 240)))
    if rd is not None:
        ix, iy, ir = rd.iris
        cv2.circle(img, (int(ix), int(iy)), int(ir), (90, 200, 90), s, cv2.LINE_AA)
        cv2.ellipse(img, rd.ellipse, (40, 160, 255), s, cv2.LINE_AA)
        cv2.drawMarker(img, (int(rd.x), int(rd.y)), (40, 160, 255), cv2.MARKER_CROSS, 6 * s, s)
    if label:
        txt = f"pupila {rd.mm:.1f} mm  P/I {rd.ratio:.2f}" if rd is not None else "pupila --"
        fs = 0.42 * max(1.0, min(h, w) / 240)
        cv2.putText(img, txt, (6, h - 8), cv2.FONT_HERSHEY_SIMPLEX, fs, (0, 0, 0), 3 * s, cv2.LINE_AA)
        cv2.putText(img, txt, (6, h - 8), cv2.FONT_HERSHEY_SIMPLEX, fs, (40, 160, 255) if rd else (170, 170, 170),
                    s, cv2.LINE_AA)
    return img


class PupilMonitor:
    """Mede a pupila de uma câmera ao vivo numa thread própria. Pega sempre
    o quadro mais recente e pula os que chegam enquanto está ocupada (nunca
    atrasa a captura nem a gravação). `max_hz` limita o uso de CPU.
    `on_reading(frame, leitura)` é chamado na thread do monitor."""

    def __init__(self, cam: Camera, max_hz: float = 30.0, on_reading=None):
        self.cam, self.max_hz, self.on_reading = cam, max_hz, on_reading
        self.latest: tuple | None = None       # (Frame, PupilReading | None)
        # um tracker só: o olho tem o mesmo tamanho em pixels nos dois modos
        self.tracker = PupilTracker()
        self._slot = None
        self._ev = threading.Event()
        self.running = True
        cam.listeners.append(self._on_frame)
        self.thread = threading.Thread(target=self._run, name=f"pupila-{cam.eye}", daemon=True)
        self.thread.start()

    def _on_frame(self, fr: Frame):
        self._slot = fr
        self._ev.set()

    def _run(self):
        while self.running:
            if not self._ev.wait(0.25):
                continue
            self._ev.clear()
            fr, t0 = self._slot, time.monotonic()
            if fr is None:
                continue
            try:
                rd = self.tracker.update(fr.img)
            except Exception as ex:
                print(f"[pupila {self.cam.eye}] {ex}")
                rd = None
            self.latest = (fr, rd)
            if self.on_reading:
                self.on_reading(fr, rd)
            wait = 1.0 / self.max_hz - (time.monotonic() - t0)
            if wait > 0:
                time.sleep(wait)

    def reading(self, max_age: float = 0.5) -> PupilReading | None:
        lt = self.latest
        if lt is None or time.monotonic() - lt[0].t > max_age:
            return None
        return lt[1]

    def stop(self):
        self.running = False
        try:
            self.cam.listeners.remove(self._on_frame)
        except ValueError:
            pass
        self._ev.set()


def analyze_pupil_video(path: Path, progress=None, total: int = 0) -> list:
    """Mede a pupila em todos os quadros de um vídeo: lista de
    PupilReading | None, um por quadro (na ordem do vídeo)."""
    cap = cv2.VideoCapture(str(path), cv2.CAP_OPENCV_MJPEG)
    if not cap.isOpened():
        cap = cv2.VideoCapture(str(path))
    tr, out = PupilTracker(), []
    while True:
        ok, img = cap.read()
        if not ok:
            break
        out.append(tr.update(img))
        if progress and total and len(out) % 50 == 0:
            progress(len(out) / total)
    cap.release()
    return out


# ════════════════════════════════════════════════════════════════════════
#  Gravação
# ════════════════════════════════════════════════════════════════════════

def patch_avi_fps(path: Path, fps: float) -> bool:
    """Reescreve a taxa no cabeçalho do AVI. O FPS real só é conhecido no
    fim (depende do que a câmera entregou e das pausas); gravar o vídeo
    com o FPS medido faz ele tocar em TEMPO REAL."""
    if not fps or fps <= 0 or not path.exists():
        return False
    with open(path, "r+b") as f:
        head = f.read(1 << 16)
        i = head.find(b"avih")
        if i < 0:
            return False
        f.seek(i + 8)
        f.write(struct.pack("<I", int(round(1e6 / fps))))
        j = head.find(b"strh")
        while j >= 0:
            if head[j + 8:j + 12] == b"vids":
                f.seek(j + 8 + 20)   # dwScale, dwRate
                f.write(struct.pack("<II", 1000, int(round(fps * 1000))))
                break
            j = head.find(b"strh", j + 4)
    return True


def new_writer(path: Path, fps: float, size: tuple) -> cv2.VideoWriter:
    # CAP_OPENCV_MJPEG = gravador AVI embutido do OpenCV: igual em qualquer
    # sistema, não depende de FFmpeg/GStreamer, e o layout do cabeçalho é
    # conhecido (patch_avi_fps).
    return cv2.VideoWriter(str(path), cv2.CAP_OPENCV_MJPEG, cv2.VideoWriter_fourcc(*"MJPG"),
                           float(fps), size, True)


# ── câmera lenta e MP4 ─────────────────────────────────────────────────
VIDEO_FORMATS = ("mp4", "avi")
SLOW_FACTOR = 3          # câmera lenta: toca a 1/3 da velocidade real
SLOW_MIN_FPS = 30.0      # ... só quando a gravação passou de 30 fps


def slow_caption(rec_fps: float) -> str:
    # Fonte Hershey do OpenCV: só ASCII (sem acentos)
    return f"CAMERA LENTA - 1/{SLOW_FACTOR} da velocidade real (gravado a {rec_fps:.0f} fps)"


def add_caption_band(frame: np.ndarray, text: str, s: float) -> np.ndarray:
    """Acrescenta uma faixa ABAIXO da imagem com o texto (não cobre o olho)."""
    bh = max(26, int(round(32 * s)))
    bh += bh % 2
    band = np.full((bh, frame.shape[1], 3), 0, np.uint8)
    band[:2] = (0, 165, 255)
    scale = max(0.42, 0.6 * s)
    (tw, th), _ = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, scale, 1)
    if tw > frame.shape[1] - 12:                 # vídeo estreito: encolhe o texto
        scale *= (frame.shape[1] - 12) / tw
        (tw, th), _ = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, scale, 1)
    cv2.putText(band, text, (6, (bh + th) // 2 + 1), cv2.FONT_HERSHEY_SIMPLEX, scale, (0, 200, 255), 1,
                cv2.LINE_AA)
    return np.vstack([frame, band])


def note_band(text: str, width: int, s: float) -> np.ndarray:
    """Faixa ABAIXO da imagem com a anotação do examinador (ex. "Dix-Hallpike
    para direita"). Desenhada com PIL por causa dos acentos. Altura par
    (o H.264 exige dimensões pares)."""
    bh = max(30, int(round(40 * s)))
    bh += bh % 2
    im = Image.new("RGB", (width, bh), (0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rectangle((0, 0, width, 1), fill=(76, 141, 255))
    if text:
        size = max(12, int(bh * 0.55))
        font = load_font(size, True)
        while size > 9 and d.textlength(text, font=font) > width - 16:
            size -= 1
            font = load_font(size, True)
        d.text((8, bh / 2 + 1), text, font=font, fill=(255, 255, 255), anchor="lm")
    return cv2.cvtColor(np.asarray(im), cv2.COLOR_RGB2BGR)


def _mp4_codecs() -> list:
    """(nome, backend, fourcc) em ordem de preferência. H.264 toca em
    qualquer lugar (Windows, celular, WhatsApp, navegador); no Windows vem do
    Media Foundation do próprio sistema. MPEG-4 parte 2 é o último recurso."""
    c = []
    if sys.platform == "win32":
        c.append(("H.264 (Media Foundation)", cv2.CAP_MSMF, "H264"))
    c += [("H.264", cv2.CAP_FFMPEG, "avc1"), ("MPEG-4", cv2.CAP_FFMPEG, "mp4v")]
    return c


def _check_video(path: Path, frames: int, fps: float) -> bool:
    if not path.exists() or path.stat().st_size == 0:
        return False
    cap = cv2.VideoCapture(str(path))
    try:
        if not cap.isOpened():
            return False
        n, f = cap.get(cv2.CAP_PROP_FRAME_COUNT), cap.get(cv2.CAP_PROP_FPS)
        return n >= 0.95 * frames and (f <= 0 or abs(f - fps) <= 0.03 * fps)
    finally:
        cap.release()


def avi_to_mp4(src: Path, dst: Path, fps: float, progress=None) -> str | None:
    """Converte o AVI (MJPEG) em MP4 tocando a `fps`. Tenta os codecs de
    _mp4_codecs e confere o arquivo gerado (quadros e FPS) antes de aceitar.
    Devolve o nome do codec usado, ou None se nenhum funcionou."""
    for name, api, cc in _mp4_codecs():
        dst.unlink(missing_ok=True)
        cap = _open_avi(src)
        total = max(1, int(cap.get(cv2.CAP_PROP_FRAME_COUNT)))
        ok, img = cap.read()
        if not ok:
            cap.release()
            return None
        h, w = img.shape[:2]
        W, H = w + w % 2, h + h % 2           # H.264 exige dimensões pares
        try:
            wr = cv2.VideoWriter(str(dst), api, cv2.VideoWriter_fourcc(*cc), float(fps), (W, H), True)
        except cv2.error:
            wr = None
        if wr is None or not wr.isOpened():
            cap.release()
            continue
        n = 0
        while ok:
            if (W, H) != (w, h):
                img = cv2.copyMakeBorder(img, 0, H - h, 0, W - w, cv2.BORDER_CONSTANT, value=(0, 0, 0))
            wr.write(img)
            n += 1
            if progress and n % 50 == 0:
                progress(min(1.0, n / total))
            ok, img = cap.read()
        wr.release()
        cap.release()
        if _check_video(dst, n, fps):
            return name
    dst.unlink(missing_ok=True)
    return None


class EyeWriter:
    """Codifica os quadros de um olho numa thread própria, para a captura
    nunca esperar o disco."""

    def __init__(self, path: Path, header_fps: float):
        self.path = path
        self.header_fps = header_fps
        self.q: queue.Queue = queue.Queue(maxsize=600)
        self.rows: list[tuple] = []   # (quadro_camera, t, t_drv, segmento)
        self.dropped = 0
        self.size = None
        self.error = None
        self.writer = None
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def put(self, fr: Frame, seg: int):
        try:
            self.q.put_nowait((Frame(fr.img, fr.t, fr.t_drv, fr.n), seg))   # sem o quadro inteiro
        except queue.Full:
            self.dropped += 1

    def _run(self):
        while True:
            item = self.q.get()
            if item is None:
                break
            fr, seg = item
            img = fr.img
            h, w = img.shape[:2]
            if self.writer is None and self.error is None:
                self.size = (w, h)
                self.writer = new_writer(self.path, self.header_fps, self.size)
                if not self.writer.isOpened():
                    self.error = f"não foi possível criar {self.path.name}"
                    self.writer = None
            if self.writer is None or (w, h) != self.size:
                self.dropped += 1
                continue
            self.writer.write(img)
            self.rows.append((fr.n, fr.t, fr.t_drv, seg))
        if self.writer is not None:
            self.writer.release()

    def finish(self):
        self.q.put(None)
        self.thread.join()


def _open_avi(path: Path):
    cap = cv2.VideoCapture(str(path), cv2.CAP_OPENCV_MJPEG)
    if not cap.isOpened():
        cap = cv2.VideoCapture(str(path))
    return cap


def build_side_by_side(streams: list, outputs: list, fps: float, t0: float, progress=None,
                       notes: list | None = None) -> int:
    """Vídeo com os streams lado a lado (ex. OD | OE | extra). O 1º stream
    é a referência de tempo: cada quadro dele é pareado com o quadro mais
    próximo no tempo de cada um dos outros (as câmeras não são
    sincronizadas por hardware; a extra, mais lenta, repete quadros).
    Altura = a do 1º stream; os outros são reescalados.

    streams: [{"label", "path", "ts": [t por quadro], "pupil": None | [leitura por quadro]}]
    outputs: [(caminho, legenda | None)] -- os mesmos quadros vão para todas
    as saídas; a legenda, se houver, vai numa faixa abaixo da imagem (usado na
    versão em câmera lenta).
    notes: [(t, texto)] -- anotação do examinador vigente em cada instante,
    numa faixa logo abaixo da imagem (todos os quadros ganham a faixa, vazia
    quando não há texto, para o tamanho do vídeo não mudar)."""
    notes = sorted(notes or [], key=lambda n: n[0])
    note_ts = [n[0] for n in notes]
    with_notes = any(n[1] for n in notes)
    bands: dict = {}
    caps = [_open_avi(st["path"]) for st in streams]
    cur, idx = [None] * len(streams), [0] * len(streams)
    for k in range(1, len(streams)):
        ok, cur[k] = caps[k].read()
        if not ok:
            return 0
    n, writers = 0, None
    ref = streams[0]["ts"]
    total = max(1, len(ref))
    for i, t in enumerate(ref):
        ok, cur[0] = caps[0].read()
        if not ok:
            break
        idx[0] = i
        for k in range(1, len(streams)):
            ts = streams[k]["ts"]
            while idx[k] + 1 < len(ts) and abs(ts[idx[k] + 1] - t) <= abs(ts[idx[k]] - t):
                ok2, img = caps[k].read()
                if not ok2:
                    break
                idx[k] += 1
                cur[k] = img
        H = cur[0].shape[0]
        s = max(0.4, H / 480)
        tiles, xs = [], []
        for k, st in enumerate(streams):
            img = cur[k]
            if st.get("pupil") is not None:
                rd = st["pupil"][idx[k]] if idx[k] < len(st["pupil"]) else None
                img = draw_pupil(img.copy(), rd)
            if img.shape[0] != H:
                img = cv2.resize(img, (int(img.shape[1] * H / img.shape[0]), H), interpolation=cv2.INTER_AREA)
            if tiles:
                tiles.append(np.full((H, 4, 3), 40, np.uint8))
            xs.append(sum(tl.shape[1] for tl in tiles))
            tiles.append(img)
        frame = np.hstack(tiles)
        for st, x in zip(streams, xs):
            cv2.putText(frame, st["label"], (x + 6, int(20 * s + 4)), cv2.FONT_HERSHEY_SIMPLEX, 0.6 * s,
                        (255, 255, 255), max(1, int(2 * s)), cv2.LINE_AA)
        cv2.putText(frame, f"{t - t0:8.3f} s", (frame.shape[1] - int(125 * s), H - 8),
                    cv2.FONT_HERSHEY_SIMPLEX, 0.5 * s, (220, 220, 220), 1, cv2.LINE_AA)
        if with_notes:
            k = bisect.bisect_right(note_ts, t) - 1
            text = notes[k][1] if k >= 0 else ""
            band = bands.get(text)
            if band is None or band.shape[1] != frame.shape[1]:
                band = bands[text] = note_band(text, frame.shape[1], s)
            frame = np.vstack([frame, band])
        outs = [(frame if cap_ is None else add_caption_band(frame, cap_, s)) for _, cap_ in outputs]
        if writers is None:
            writers = [new_writer(p, fps, (o.shape[1], o.shape[0])) for (p, _), o in zip(outputs, outs)]
        for wr, o in zip(writers, outs):
            wr.write(o)
        n += 1
        if progress and i % 25 == 0:
            progress(i / total)
    for wr in writers or []:
        wr.release()
    for c in caps:
        c.release()
    return n


VIDEO_FILES = {"OD": "OD.avi", "OE": "OE.avi", EXTRA: "extra.avi"}
PAIR_FILE = "OD_OE_lado_a_lado.avi"
TRIPLE_FILE = "OD_OE_extra_lado_a_lado.avi"
SLOW_FILES = {PAIR_FILE: "OD_OE_lado_a_lado_camera_lenta.avi",
              TRIPLE_FILE: "OD_OE_extra_lado_a_lado_camera_lenta.avi"}


class Recorder:
    """Um registro: pode ser pausado e continuado várias vezes (cada trecho
    é um 'segmento'), e no fim é salvo ou descartado. Grava os dois olhos e,
    se estiver com imagem, a câmera extra.

    FPS: guarda o maior FPS possível até o alvo. Se a câmera entrega mais
    que o alvo, os quadros são dizimados por relógio (próximo quadro devido
    a cada 1/alvo s), o que dá o alvo em média; se entrega menos, guarda
    todos. O FPS gravado no arquivo é o EFETIVO medido.

    `pupil=True`: ao salvar, mede a pupila em cada quadro de cada olho
    (pupila.csv) e desenha a medida nos vídeos lado a lado. Os vídeos de
    cada olho ficam sem marcação.

    Câmera lenta: gravando a mais de 30 fps, cada vídeo lado a lado ganha
    uma cópia que toca a 1/3 da velocidade, com a indicação numa faixa abaixo.

    `video_format`: "avi" (MJPEG, sem perdas além do JPEG da câmera) ou "mp4"
    (H.264, menor e toca em qualquer lugar). A captura é sempre em AVI; o MP4
    é convertido ao salvar."""

    def __init__(self, rig: CameraRig, out_root: Path, patient: str, target_fps: float, mode_key: str,
                 pupil: bool = False, video_format: str = "mp4", note: str = ""):
        self.rig = rig
        self.notes: list = [(0.0, note.strip())]   # (t relativo a t0, texto); o 1º vale desde o início
        self.out_root = Path(out_root).expanduser()
        self.patient = patient
        self.target = float(target_fps)
        self.mode_key = mode_key
        self.pupil = pupil
        self.video_format = video_format if video_format in VIDEO_FORMATS else "mp4"
        self.state = "idle"     # idle rec paused saving saved discarded error
        self.progress = 0.0
        self.error = None
        self.saved_path: Path | None = None
        self.summary: dict = {}
        self.roles = EYES + ((EXTRA,) if rig.cams[EXTRA].ok else ())

    # -- controle ---------------------------------------------------------
    def start(self):
        self.started_at = datetime.now()
        self.out_root.mkdir(parents=True, exist_ok=True)
        self.tmp = self.out_root / f".gravando_{self.started_at:%Y%m%d_%H%M%S}"
        self.tmp.mkdir(parents=True, exist_ok=True)
        self.cam_fps = {e: self.rig.cams[e].fps for e in self.roles}
        self.cam_info = {e: {"camera": self.rig.label_for(self.rig.cams[e].index),
                             "rotacao": self.rig.cams[e].rotation,
                             "espelhado": self.rig.cams[e].flip,
                             "recorte_fracao_xywh": self.rig.cams[e].roi} for e in self.roles}
        hdr = {e: (min(self.target, self.cam_fps[e]) if self.cam_fps[e] > 1 else self.target) for e in self.roles}
        self.writers = {e: EyeWriter(self.tmp / VIDEO_FILES[e], hdr[e]) for e in self.roles}
        self.cam_period = {e: 1.0 / self.cam_fps[e] if self.cam_fps[e] > 1 else 1.0 / 120 for e in self.roles}
        self.next_due = {e: None for e in self.roles}
        self.segment = 1
        self.t0 = time.monotonic()
        self.notes[0] = (self.t0, self.notes[0][1])
        self.seg_start = self.t0
        self.active = 0.0
        self._hooks = []
        for e in self.roles:
            cam = self.rig.cams[e]
            fn = (lambda fr, e=e: self._on_frame(e, fr))
            cam.listeners.append(fn)
            self._hooks.append((cam, fn))
        self.state = "rec"

    def _on_frame(self, eye: str, fr: Frame):
        if self.state != "rec" or fr.t < self.seg_start:
            return
        P = 1.0 / self.target
        nd = self.next_due[eye]
        if nd is None or fr.t >= nd - 0.5 * self.cam_period[eye]:
            base = fr.t if nd is None else nd
            nd = base + P
            if nd < fr.t - P:          # ficou para trás (câmera travou): ressincroniza
                nd = fr.t + P
            self.next_due[eye] = nd
            self.writers[eye].put(fr, self.segment)

    def set_note(self, text: str):
        """Troca a anotação a partir de agora (vale para os quadros seguintes)."""
        text = (text or "").strip()
        if self.state not in ("rec", "paused") or text == self.notes[-1][1]:
            return
        now = time.monotonic()
        if now - self.notes[-1][0] < 0.25 and len(self.notes) > 1:   # digitando: junta as teclas
            self.notes[-1] = (self.notes[-1][0], text)
        else:
            self.notes.append((now, text))

    def pause(self):
        if self.state == "rec":
            self.state = "paused"
            self.active += time.monotonic() - self.seg_start

    def resume(self):
        if self.state == "paused":
            self.segment += 1
            self.next_due = {e: None for e in self.roles}
            self.seg_start = time.monotonic()
            self.state = "rec"

    def elapsed(self) -> float:
        if self.state == "rec":
            return self.active + time.monotonic() - self.seg_start
        return self.active

    def frames(self, eye: str) -> int:
        return len(self.writers[eye].rows) if eye in getattr(self, "writers", {}) else 0

    def dropped(self) -> int:
        return sum(w.dropped for w in self.writers.values()) if hasattr(self, "writers") else 0

    @property
    def active_registro(self) -> bool:
        return self.state in ("rec", "paused", "saving")

    def _stop_capture(self):
        if self.state == "rec":
            self.active += time.monotonic() - self.seg_start
        self.state = "stopping"
        for cam, fn in self._hooks:
            try:
                cam.listeners.remove(fn)
            except ValueError:
                pass
        self._hooks = []
        for w in self.writers.values():
            w.finish()

    # -- descartar / salvar ----------------------------------------------
    def discard(self):
        if self.state in ("idle", "discarded", "saved"):
            return
        self._stop_capture()
        shutil.rmtree(self.tmp, ignore_errors=True)
        self.state = "discarded"

    def save_async(self):
        self.progress = 0.0
        self.pause()              # fecha a contagem do trecho atual
        self.state = "saving"
        threading.Thread(target=self._save, name="salvar", daemon=True).start()

    def _pupil_pass(self, p0: float, p1: float) -> dict:
        """Mede a pupila em todos os quadros dos dois olhos (uma thread por
        olho) e escreve pupila.csv. Devolve {olho: [leitura | None]}."""
        eyes = [e for e in EYES if self.writers[e].rows]
        part = {e: 0.0 for e in eyes}
        res: dict = {}

        def run(e):
            def prog(f):
                part[e] = f
                self.progress = p0 + (p1 - p0) * sum(part.values()) / len(eyes)
            res[e] = analyze_pupil_video(self.writers[e].path, prog, len(self.writers[e].rows))

        threads = [threading.Thread(target=run, args=(e,), daemon=True) for e in eyes]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        with open(self.tmp / "pupila.csv", "w", encoding="utf-8") as f:
            f.write("olho,quadro_video,t_s,pupila_diam_px,iris_diam_px,razao_pupila_iris,pupila_mm_estimado,"
                    "confianca,pupila_x,pupila_y\n")
            for e in eyes:
                rows = self.writers[e].rows
                for k, rd in enumerate(res[e]):
                    t = f"{rows[k][1] - self.t0:.6f}" if k < len(rows) else ""
                    if rd is None:
                        f.write(f"{e},{k},{t},,,,,,,\n")
                    else:
                        f.write(f"{e},{k},{t},{2 * rd.r:.2f},{2 * rd.iris[2]:.2f},{rd.ratio:.4f},{rd.mm:.2f},"
                                f"{rd.conf:.2f},{rd.x:.1f},{rd.y:.1f}\n")
        return res

    @staticmethod
    def _pupil_stats(readings: list) -> dict:
        mm = np.array([rd.mm for rd in readings if rd is not None])
        st = {"quadros_medidos": int(len(mm)), "quadros_total": len(readings)}
        if len(mm):
            p5, p50, p95 = np.percentile(mm, [5, 50, 95])
            st.update(mediana_mm=round(float(p50), 2), p5_mm=round(float(p5), 2), p95_mm=round(float(p95), 2))
        return st

    def _save(self):
        try:
            self._stop_capture()
            self.state = "saving"
            self.progress = 0.08
            active = max(self.active, 1e-3)
            eff = {}
            for e, w in self.writers.items():
                n = len(w.rows)
                eff[e] = n / active if n else 0.0
                if n:
                    patch_avi_fps(w.path, eff[e])
            self.progress = 0.12

            with open(self.tmp / "quadros.csv", "w", encoding="utf-8") as f:
                f.write("olho,quadro_video,quadro_camera,t_s,t_driver_s,segmento\n")
                for e, w in self.writers.items():
                    for k, (ncam, t, tdrv, seg) in enumerate(w.rows):
                        td = "" if math.isnan(tdrv) else f"{tdrv:.6f}"
                        f.write(f"{e},{k},{ncam},{t - self.t0:.6f},{td},{seg}\n")

            notes = [(t, txt) for t, txt in self.notes]
            if any(txt for _, txt in notes):
                with open(self.tmp / "anotacoes.csv", "w", encoding="utf-8") as f:
                    f.write("t_s,texto\n")
                    for t, txt in notes:
                        f.write(f"{t - self.t0:.3f},\"{txt.replace(chr(34), chr(39))}\"\n")

            pupil = self._pupil_pass(0.12, 0.40) if self.pupil else {}
            p0 = self.progress = 0.40 if self.pupil else 0.12

            def stream(e):
                w = self.writers[e]
                return {"label": "extra" if e == EXTRA else e, "path": w.path, "ts": [r[1] for r in w.rows],
                        "pupil": pupil.get(e)}

            both = all(self.writers[e].rows for e in EYES)
            jobs = []
            if both:
                jobs.append((PAIR_FILE, [stream("OD"), stream("OE")]))
                if EXTRA in self.writers and self.writers[EXTRA].rows:
                    jobs.append((TRIPLE_FILE, [stream("OD"), stream("OE"), stream(EXTRA)]))
            # FPS real do lado a lado = o do OD (1º stream, referência de tempo)
            sbs_fps = len(self.writers["OD"].rows) / active if both else 0.0
            slow = sbs_fps > SLOW_MIN_FPS + 0.5     # folga: 30 fps medidos dão 30,2 às vezes
            to_mp4 = self.video_format == "mp4"
            p1 = 0.70 if to_mp4 else 0.96
            made = []
            play_fps = {VIDEO_FILES[e]: eff[e] for e in self.writers if self.writers[e].rows}
            for j, (name, streams) in enumerate(jobs):
                a, b = p0 + (p1 - p0) * j / len(jobs), p0 + (p1 - p0) * (j + 1) / len(jobs)
                outs = [(self.tmp / name, None)]
                if slow:
                    outs.append((self.tmp / SLOW_FILES[name], slow_caption(sbs_fps)))
                n = build_side_by_side(streams, outs, eff["OD"], self.t0,
                                       progress=lambda p, a=a, b=b: setattr(self, "progress", a + (b - a) * p),
                                       notes=self.notes)
                if n:
                    play_fps[name] = n / active
                    made.append(name)
                    if slow:
                        play_fps[SLOW_FILES[name]] = n / active / SLOW_FACTOR
                        made.append(SLOW_FILES[name])
            for name, f in play_fps.items():
                patch_avi_fps(self.tmp / name, f)
            self.progress = p1

            # nome final de cada vídeo (muda a extensão se virou MP4)
            final_name = {name: name for name in play_fps}
            codec, mp4_fail = None, []
            if to_mp4:
                names = list(play_fps)
                for j, name in enumerate(names):
                    a, b = p1 + (0.97 - p1) * j / len(names), p1 + (0.97 - p1) * (j + 1) / len(names)
                    dst = (self.tmp / name).with_suffix(".mp4")
                    c = avi_to_mp4(self.tmp / name, dst, play_fps[name],
                                   progress=lambda p, a=a, b=b: setattr(self, "progress", a + (b - a) * p))
                    if c:
                        codec = codec or c
                        (self.tmp / name).unlink(missing_ok=True)
                        final_name[name] = dst.name
                    else:
                        mp4_fail.append(name)
            self.progress = 0.97
            self.final_names = final_name

            def info(e):
                return {
                    "arquivo": final_name.get(VIDEO_FILES[e]) if self.writers[e].rows else None,
                    "quadros": len(self.writers[e].rows),
                    "fps_efetivo": round(eff[e], 2),
                    "fps_camera_no_inicio": round(self.cam_fps[e], 2),
                    "resolucao": list(self.writers[e].size) if self.writers[e].size else None,
                    "perdidos_fila_disco": self.writers[e].dropped,
                    "erro": self.writers[e].error,
                    **self.cam_info[e]}

            self.summary = {
                "programa": f"OculoDiag {VERSION}",
                "paciente": self.patient,
                "inicio": self.started_at.isoformat(timespec="seconds"),
                "duracao_gravada_s": round(self.active, 3),
                "segmentos": self.segment,
                "fps_alvo": self.target,
                "modo": MODES[self.mode_key]["rotulo"],
                "formato_video": self.video_format,
                "codec_mp4": codec,
                "video_lado_a_lado": final_name[PAIR_FILE] if PAIR_FILE in made else None,
                "video_lado_a_lado_com_extra": final_name[TRIPLE_FILE] if TRIPLE_FILE in made else None,
                "camera_lenta": ({
                    "fator": f"1/{SLOW_FACTOR}",
                    "videos": [final_name[SLOW_FILES[k]] for k in (PAIR_FILE, TRIPLE_FILE) if SLOW_FILES[k] in made],
                    "fps_gravado": round(sbs_fps, 2),
                    "fps_reproducao": round(sbs_fps / SLOW_FACTOR, 2),
                    "observacao": f"Mesmos quadros do vídeo lado a lado, tocando a 1/{SLOW_FACTOR} da "
                                  "velocidade real (feito quando a gravação passa de "
                                  f"{SLOW_MIN_FPS:.0f} fps). O tempo no canto continua em segundos reais.",
                } if slow and any(SLOW_FILES[k] in made for k in (PAIR_FILE, TRIPLE_FILE)) else None),
                "anotacoes": ({
                    "arquivo": "anotacoes.csv",
                    "trechos": [{"t_s": round(t - self.t0, 3), "texto": txt} for t, txt in notes],
                    "observacao": "Texto do examinador, numa faixa abaixo da imagem dos vídeos lado a lado, "
                                  "a partir de t_s (mesmo relógio de quadros.csv).",
                } if any(txt for _, txt in notes) else None),
                "olhos": {e: info(e) for e in EYES},
                "camera_extra": info(EXTRA) if EXTRA in self.writers else None,
                "observacao": ("Vídeos na vista do examinador (OD à esquerda). Pausas não aparecem nos "
                               "vídeos: veja t_s e 'segmento' em quadros.csv (olho EXT = câmera extra). "
                               "t_s é o relógio do computador na chegada do quadro; t_driver_s, quando "
                               "existe, é o timestamp do driver V4L2."),
            }
            if mp4_fail:
                self.summary["aviso_mp4"] = ("Não foi possível converter para MP4; ficaram em AVI: "
                                             + ", ".join(mp4_fail))
            if self.pupil:
                self.summary["pupila"] = {
                    "arquivo": "pupila.csv",
                    "olhos": {e: self._pupil_stats(r) for e, r in pupil.items()},
                    "observacao": (f"Medida marcada só nos vídeos lado a lado. mm estimado = razão "
                                   f"pupila/íris × {HVID_MM} mm (diâmetro médio da íris de adulto)."),
                }
            (self.tmp / "registro.json").write_text(json.dumps(self.summary, indent=2, ensure_ascii=False),
                                                    encoding="utf-8")
            final = self.out_root / f"{self.started_at:%Y-%m-%d_%H%M%S}_{safe_name(self.patient)}_gravacao"
            k = 2
            while final.exists():
                final = final.with_name(final.name.rsplit("~", 1)[0] + f"~{k}")
                k += 1
            os.replace(self.tmp, final)
            self.saved_path = final
            self.progress = 1.0
            self.state = "saved"
        except Exception as ex:
            self.error = f"{type(ex).__name__}: {ex}"
            self.state = "error"


# ════════════════════════════════════════════════════════════════════════
#  Página de resultado da motilidade
# ════════════════════════════════════════════════════════════════════════

_FONT_CACHE: dict = {}


def load_font(size: int, bold: bool = False):
    key = (size, bold)
    if key in _FONT_CACHE:
        return _FONT_CACHE[key]
    names = (["DejaVuSans-Bold.ttf", "segoeuib.ttf", "arialbd.ttf", "Arial Bold.ttf", "LiberationSans-Bold.ttf"]
             if bold else ["DejaVuSans.ttf", "segoeui.ttf", "arial.ttf", "Arial.ttf", "LiberationSans-Regular.ttf"])
    font = None
    for n in names:
        try:
            font = ImageFont.truetype(n, size)
            break
        except OSError:
            continue
    if font is None:
        try:
            font = ImageFont.load_default(size=size)
        except TypeError:
            font = ImageFont.load_default()
    _FONT_CACHE[key] = font
    return font


def _wrap(d: ImageDraw.ImageDraw, text: str, font, width: int) -> list[str]:
    out, line = [], ""
    for word in text.split():
        cand = f"{line} {word}".strip()
        if line and d.textlength(cand, font=font) > width:
            out.append(line)
            line = "  " + word if text.startswith("•") else word
        else:
            line = cand
    return out + ([line] if line else [])


def _fit(img: np.ndarray, w: int, h: int) -> Image.Image:
    """Encaixa sem cortar (tarja preta nas sobras)."""
    rgb = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
    ih, iw = rgb.shape[:2]
    s = min(w / iw, h / ih)
    nw, nh = max(1, int(iw * s)), max(1, int(ih * s))
    pim = Image.fromarray(rgb).resize((nw, nh), Image.LANCZOS)
    box = Image.new("RGB", (w, h), (0, 0, 0))
    box.paste(pim, ((w - nw) // 2, (h - nh) // 2))
    return box


def compose_motility_report(captures: dict, info: dict) -> Image.Image:
    sample = next((c[e].img for c in captures.values() for e in EYES if c.get(e) is not None), None)
    ar = (sample.shape[1] / sample.shape[0]) if sample is not None else 4 / 3
    ih = 250 if ar < 1.1 else 200                  # retrato (câmera girada) x paisagem
    iw = int(round(ih * ar))
    gap, pad, label_h = 6, 16, 54
    cell_w = 2 * iw + gap + 2 * pad
    cell_h = pad + label_h + ih + pad
    margin, gx, gy = 44, 18, 18
    header_h, footer_h = 132, 64
    W = 2 * margin + 3 * cell_w + 2 * gx
    H = header_h + 4 * cell_h + 3 * gy + footer_h + margin // 2

    ink, muted, card, accent = (17, 24, 39), (107, 114, 128), (243, 245, 248), (37, 99, 235)
    im = Image.new("RGB", (W, H), "white")
    d = ImageDraw.Draw(im)
    f_title, f_h, f_b, f_s, f_tag = load_font(30, True), load_font(18, True), load_font(15), load_font(13), load_font(12, True)

    d.text((margin, 34), "Motilidade ocular · versões", font=f_title, fill=ink)
    d.text((margin, 78), "Vista do examinador (como se o paciente olhasse para quem lê): "
                         "OD à esquerda, OE à direita · o lado DIREITO do paciente fica à ESQUERDA da página",
           font=f_s, fill=muted)
    right = [f"Paciente: {info.get('paciente') or '—'}", info.get("data", "")]
    for k, line in enumerate(right):
        tw = d.textlength(line, font=f_h if k == 0 else f_b)
        d.text((W - margin - tw, 34 + 28 * k), line, font=f_h if k == 0 else f_b, fill=ink if k == 0 else muted)
    d.line((margin, header_h - 18, W - margin, header_h - 18), fill=(226, 230, 236), width=2)

    def cell_xy(r, c):
        return margin + c * (cell_w + gx), header_h + r * (cell_h + gy)

    for pos in POSITIONS:
        r, c = pos["rc"]
        x, y = cell_xy(r, c)
        special = pos["key"] in ("longe", "perto")
        d.rounded_rectangle((x, y, x + cell_w, y + cell_h), radius=14, fill=card,
                            outline=accent if special else None, width=2 if special else 0)
        d.text((x + pad, y + pad - 2), pos["nome"], font=f_h, fill=ink)
        d.text((x + pad, y + pad + 24), pos["descr"], font=f_s, fill=muted)
        cap = captures.get(pos["key"])
        for k, e in enumerate(EYES):
            ex, ey = x + pad + k * (iw + gap), y + pad + label_h
            fr = cap.get(e) if cap else None
            if fr is None:
                d.rounded_rectangle((ex, ey, ex + iw, ey + ih), radius=6, fill=(225, 228, 233))
                msg = "não registrado" if cap is None else "sem imagem"
                tw = d.textlength(msg, font=f_s)
                d.text((ex + (iw - tw) / 2, ey + ih / 2 - 8), msg, font=f_s, fill=muted)
            else:
                im.paste(_fit(fr.img, iw, ih), (ex, ey))
            d.rounded_rectangle((ex + 6, ey + 6, ex + 36, ey + 26), radius=4, fill=(17, 24, 39))
            d.text((ex + 10, ey + 8), e, font=f_tag, fill="white")

    # linha 4: legenda à esquerda e dados técnicos à direita do "perto"
    def note(col, title, items):
        x, y = cell_xy(3, col)
        d.text((x + pad, y + pad), title, font=f_h, fill=ink)
        yy = y + pad + 32
        for item in items:
            for ln in _wrap(d, item, f_s, cell_w - 2 * pad):
                d.text((x + pad, yy), ln, font=f_s, fill=muted)
                yy += 20
            yy += 4

    note(0, "Como ler", ["• Cada quadro mostra os dois olhos na mesma direção do olhar.",
                         "• Colunas: direita do paciente à esquerda da página.",
                         "• Centro = posição primária (longe).",
                         "• Abaixo = perto, para avaliar a convergência."])
    note(2, "Registro", info.get("tecnico", []))

    d.text((margin, H - footer_h + 14),
           f"OculoDiag {VERSION} · gerado em {datetime.now():%d/%m/%Y %H:%M} · imagens originais sem "
           f"compressão na pasta imagens/", font=f_s, fill=muted)
    return im


def motility_html(captures: dict, info: dict, files: dict) -> str:
    cells = []
    for pos in POSITIONS:
        r, c = pos["rc"]
        figs = []
        for e in EYES:
            fn = files.get((pos["key"], e))
            if fn:
                figs.append(f'<figure><a href="{fn}"><img src="{fn}" alt="{e} {pos["nome"]}"></a>'
                            f'<span class="tag">{e}</span></figure>')
            else:
                msg = "não registrado" if pos["key"] not in captures else "sem imagem"
                figs.append(f'<figure class="empty"><span>{msg}</span><span class="tag">{e}</span></figure>')
        cls = "cell hl" if pos["key"] in ("longe", "perto") else "cell"
        cells.append(f'<div class="{cls}" style="grid-row:{r + 1};grid-column:{c + 1}">'
                     f'<h2>{pos["nome"]}</h2><p>{pos["descr"]}</p><div class="pair">{"".join(figs)}</div></div>')
    tech = "".join(f"<li>{t.lstrip('• ')}</li>" for t in info.get("tecnico", []))
    return f"""<!doctype html>
<html lang="pt-BR"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Motilidade ocular — {info.get('paciente') or 'sem ID'}</title>
<style>
body{{font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;margin:28px;color:#111827;background:#fff}}
header{{display:flex;justify-content:space-between;align-items:flex-start;gap:24px;border-bottom:2px solid #e2e6ec;padding-bottom:14px;margin-bottom:18px}}
h1{{margin:0 0 6px;font-size:26px}} .sub{{color:#6b7280;font-size:13px;margin:0}}
.pt{{text-align:right}} .pt b{{font-size:17px}} .pt div{{color:#6b7280;font-size:14px}}
.grid{{display:grid;grid-template-columns:repeat(3,1fr);gap:14px}}
.cell{{background:#f3f5f8;border-radius:12px;padding:12px;border:2px solid transparent}} .cell.hl{{border-color:#2563eb}}
.cell h2{{font-size:15px;margin:0}} .cell p{{margin:3px 0 8px;color:#6b7280;font-size:12px}}
.pair{{display:flex;gap:6px}} figure{{margin:0;flex:1;position:relative;background:#000;border-radius:6px;overflow:hidden}}
figure img{{display:block;width:100%}} figure.empty{{background:#e1e4e9;min-height:120px;display:flex;align-items:center;justify-content:center;color:#6b7280;font-size:12px}}
.tag{{position:absolute;top:6px;left:6px;background:#111827;color:#fff;font:600 11px system-ui;padding:2px 6px;border-radius:4px}}
.note{{font-size:12px;color:#6b7280}} .note ul{{margin:4px 0 0;padding-left:16px}}
@media print{{body{{margin:10mm}} .cell{{break-inside:avoid}}}}
</style></head><body>
<header><div><h1>Motilidade ocular · versões</h1>
<p class="sub">Vista do examinador: OD à esquerda, OE à direita · o lado DIREITO do paciente fica à ESQUERDA da página</p></div>
<div class="pt"><b>Paciente: {info.get('paciente') or '—'}</b><div>{info.get('data', '')}</div></div></header>
<div class="grid">{''.join(cells)}
<div class="note" style="grid-row:4;grid-column:1"><b>Como ler</b><ul><li>Cada quadro: os dois olhos na mesma direção do olhar.</li>
<li>Centro = posição primária (longe); abaixo = perto.</li><li>Clique numa imagem para abrir o original.</li></ul></div>
<div class="note" style="grid-row:4;grid-column:3"><b>Registro</b><ul>{tech}</ul></div>
</div></body></html>"""


def save_motility_exam(folder: Path, captures: dict, info: dict) -> dict:
    folder.mkdir(parents=True, exist_ok=True)
    imgdir = folder / "imagens"
    imgdir.mkdir(exist_ok=True)
    files, meta = {}, {"programa": f"OculoDiag {VERSION}", "paciente": info.get("paciente"),
                       "data": info.get("data"), "vista": "examinador (OD à esquerda)", "posicoes": []}
    for i, pos in enumerate(POSITIONS):
        cap = captures.get(pos["key"])
        entry = {"ordem": i + 1, "posicao": pos["key"], "nome": pos["nome"], "registrado": cap is not None}
        if cap:
            entry["hora"] = cap["hora"]
            for e in EYES:
                fr = cap.get(e)
                if fr is None:
                    entry[e] = None
                    continue
                fn = f"imagens/{i + 1:02d}_{pos['key']}_{e}.png"
                cv2.imwrite(str(folder / fn), fr.img)
                files[(pos["key"], e)] = fn
                entry[e] = {"arquivo": fn, "quadro": fr.n, "t_monotonic": round(fr.t, 6),
                            "resolucao": [fr.img.shape[1], fr.img.shape[0]]}
            if cap.get("OD") is not None and cap.get("OE") is not None:
                entry["defasagem_OD_OE_ms"] = round(abs(cap["OD"].t - cap["OE"].t) * 1000, 1)
        meta["posicoes"].append(entry)
    meta["cameras"] = info.get("cameras", {})
    report = compose_motility_report(captures, info)
    report.save(folder / "resultado.png")
    report.save(folder / "resultado.pdf", resolution=150)
    (folder / "resultado.html").write_text(motility_html(captures, info, files), encoding="utf-8")
    (folder / "exame.json").write_text(json.dumps(meta, indent=2, ensure_ascii=False), encoding="utf-8")
    return {"png": folder / "resultado.png", "pdf": folder / "resultado.pdf",
            "html": folder / "resultado.html", "pasta": folder}


# ════════════════════════════════════════════════════════════════════════
#  Página de resultado da pupila
# ════════════════════════════════════════════════════════════════════════

PUPIL_KINDS = {
    "luz": (("max", "Maior pupila", "menos luz · midríase"), ("min", "Menor pupila", "mais luz · miose")),
    "dpar": (("luz_OD", "Luz em OD", "lanterna no olho direito"), ("luz_OE", "Luz em OE", "lanterna no olho esquerdo"),
             ("escuro", "Menor luz", "penumbra")),
    "led": (),          # modo LED: registros por etapa, não extremos
}
KIND_FILES = {"max": "maior", "min": "menor", "luz_OD": "luz_em_OD", "luz_OE": "luz_em_OE", "escuro": "menor_luz"}
PUPIL_TITLES = {"luz": "Pupila · resposta à luz", "dpar": "DPAR · defeito pupilar aferente relativo",
                "led": "Pupila · estímulo LED padronizado"}
EYE_RGB = {"OD": (37, 99, 235), "OE": (234, 88, 12)}
REJECT_RGB = (220, 38, 38)


def _tint(rgb, k=0.55):
    """Cor clareada (mistura com branco): linhas de luz."""
    return tuple(int(c + (255 - c) * k) for c in rgb)


def _pupil_chart(d: ImageDraw.ImageDraw, box: tuple, snap: dict, fonts: tuple):
    """Diâmetro (mm) × tempo, um traço por olho (só medidas válidas), as
    descartadas como pontos vermelhos, os extremos marcados; no DPAR, a luz
    de cada câmera (escala à direita, %)."""
    x0, y0, x1, y1 = box
    f_s, f_tag = fonts
    muted, grid = (107, 114, 128), (226, 230, 236)
    series, light, mode = snap["series"], snap.get("light", {}), snap.get("mode", "luz")
    kinds = [k for k, _, _ in PUPIL_KINDS[mode]]
    good = {e: [p for p in series.get(e, []) if p[6]] for e in EYES}
    vals = [p[1] for e in EYES for p in good[e]]
    ts = [p[0] for e in EYES for p in series.get(e, [])] + [t for e in EYES for t, _ in light.get(e, [])]
    if not vals:
        d.text((x0, (y0 + y1) / 2), "sem medidas", font=f_s, fill=muted)
        return
    lo, hi = math.floor(min(vals) - 0.3), math.ceil(max(vals) + 0.3)
    T = max(1.0, max(ts))
    T0 = min(0.0, min(ts)) if mode == "led" else 0.0     # LED: código e basal antes de t = 0
    with_light = mode in ("dpar", "led")
    px0, py0, px1, py1 = x0 + 46, y0 + 8, x1 - (44 if with_light else 10), y1 - 28
    X = lambda t: px0 + (px1 - px0) * (t - T0) / (T - T0)
    Y = lambda v: py1 - (py1 - py0) * (min(hi, max(lo, v)) - lo) / max(1e-6, hi - lo)
    YL = lambda v: py1 - (py1 - py0) * v / 100.0
    step = 1 if hi - lo <= 8 else 2
    for p in snap.get("etapas", []):             # LED: faixa de cada etapa, na cor do cenário
        if p.get("ini") is not None and p.get("fim") is not None:
            col = LED_SCEN_RGB[p["cenario"]] if p["valida"] else (248, 249, 250)
            d.rectangle((X(p["ini"]), py0, X(p["fim"]), py1), fill=col)
    for v in range(int(lo), int(hi) + 1, step):
        d.line((px0, Y(v), px1, Y(v)), fill=grid, width=1)
        d.text((x0, Y(v) - 8), f"{v} mm", font=f_s, fill=muted)
    if with_light:
        for v in (0, 50, 100):
            d.text((px1 + 6, YL(v) - 8), f"{v}%", font=f_s, fill=muted)
    tstep = next(s for s in (1, 2, 5, 10, 15, 30, 60, 120, 300) if (T - T0) / s <= 12)
    for k in range(int(math.ceil(T0 / tstep)) * tstep, int(T) + 1, tstep):
        d.line((X(k), py1, X(k), py1 + 4), fill=muted)
        d.text((X(k) - 8, py1 + 8), f"{k} s", font=f_s, fill=muted)

    def poly(pts, col, width, gap):
        seg = []
        for i, (t, v) in enumerate(pts):
            if seg and t - pts[i - 1][0] > gap:       # falha de medida (piscada): quebra a linha
                if len(seg) > 1:
                    d.line(seg, fill=col, width=width)
                seg = []
            seg.append((X(t), v))
        if len(seg) > 1:
            d.line(seg, fill=col, width=width)

    if with_light:
        for e in EYES:
            poly([(t, YL(v)) for t, v in light.get(e, [])], _tint(EYE_RGB[e]), 2, 0.5)
    for e in EYES:
        for p in series.get(e, []):
            if not p[6]:
                cx, cy = X(p[0]), Y(p[1])
                d.ellipse((cx - 2, cy - 2, cx + 2, cy + 2), fill=REJECT_RGB)
        poly([(p[0], Y(p[1])) for p in good[e]], EYE_RGB[e], 2, 0.5)
        marks = [snap["extremes"].get(e, {}).get(kind) for kind in kinds]
        marks += [r.get(e) for r in snap.get("registros", {}).values()]      # LED: registro de cada etapa
        for ex in marks:
            if ex:
                cx, cy = X(ex["t"]), Y(ex["mm"])
                d.ellipse((cx - 5, cy - 5, cx + 5, cy + 5), outline=EYE_RGB[e], width=2, fill="white")
    items = [(e, EYE_RGB[e], "line") for e in EYES]
    if with_light:
        items += [(f"luz {e}", _tint(EYE_RGB[e]), "line") for e in EYES]
    items.append(("descartada", REJECT_RGB, "dot"))
    lx = px1
    for label, col, kind in reversed(items):
        lx -= d.textlength(label, font=f_tag) + 46
        if kind == "line":
            d.line((lx, py0 + 8, lx + 22, py0 + 8), fill=col, width=3)
        else:
            d.ellipse((lx + 8, py0 + 5, lx + 14, py0 + 11), fill=col)
        d.text((lx + 28, py0), label, font=f_tag, fill=(17, 24, 39))


def _kind_sub(mode, sub, r, eye):
    """Linha de baixo do título de cada foto (no DPAR: a luz nos dois olhos)."""
    if mode != "dpar" or r is None or not r.get("luzes"):
        return sub
    return "luz " + " · ".join(f"{x} {r['luzes'][x]:.0f}%" for x in EYES)


def compose_pupil_report(exam: dict, info: dict) -> Image.Image:
    mode = exam.get("mode", "luz")
    kinds = PUPIL_KINDS[mode]
    nk = len(kinds)
    summary = dpar_summary(exam) if mode == "dpar" else None
    sample = next((x["frame"].img for e in EYES for x in exam["extremes"].get(e, {}).values() if x), None)
    ar = (sample.shape[1] / sample.shape[0]) if sample is not None else 4 / 3
    ih = (230 if ar < 1.1 else 190) if nk == 2 else (190 if ar < 1.1 else 150)
    iw = int(round(ih * ar))
    margin, pad, gap, gx = 44, 18, 10, 24
    card_w = nk * iw + (nk - 1) * gap + 2 * pad
    W = max(2 * margin + 2 * card_w + gx, 1100)
    card_w = (W - 2 * margin - gx) // 2
    ink, muted, card = (17, 24, 39), (107, 114, 128), (243, 245, 248)
    f_title, f_h, f_b, f_s, f_tag = load_font(30, True), load_font(18, True), load_font(15), load_font(13), load_font(12, True)
    f_big = load_font(26, True)
    sum_h, head_lines, body_lines = 0, [], []
    if summary:
        dd = ImageDraw.Draw(Image.new("RGB", (8, 8)))
        tw = W - 2 * margin - 2 * pad
        head_lines = _wrap(dd, "Resultado: " + summary["texto"], f_h, tw)
        if summary["dif_por_olho"]:
            parts = []
            for e in EYES:
                a_, b_ = exam["extremes"][e].get("luz_OD"), exam["extremes"][e].get("luz_OE")
                if a_ and b_:
                    parts.append(f"pupila {e}: {a_['mm']:.1f} mm com luz em OD, {b_['mm']:.1f} mm com luz em OE")
            txt = ("Com a lanterna em OD vs. em OE — " + "; ".join(parts) + ". Indício para apoiar o exame "
                   "clínico; não substitui o teste da lanterna alternada observado pelo examinador.")
        else:
            txt = "Ilumine cada olho por ~3 s e alterne rapidamente, 3–4 vezes, em penumbra."
        body_lines = [(ln, muted) for ln in _wrap(dd, txt, f_s, tw)]
        for a in summary["avisos"]:
            body_lines += [(ln, (180, 83, 9)) for ln in _wrap(dd, "⚠ " + a, f_s, tw)]
        sum_h = 24 + 2 * pad + 26 * len(head_lines) + 4 + 20 * len(body_lines)
    header_h, card_h, chart_h, footer_h = 132, pad + 34 + ih + 84 + 54 + pad + (22 if nk == 3 else 0), 300, 54
    H = header_h + card_h + sum_h + 24 + chart_h + footer_h + margin // 2

    im = Image.new("RGB", (W, H), "white")
    d = ImageDraw.Draw(im)

    d.text((margin, 34), PUPIL_TITLES[mode], font=f_title, fill=ink)
    sub = ("Vista do examinador: OD à esquerda, OE à direita · diâmetro relativo à íris "
           f"(mm estimado com íris de {HVID_MM} mm)")
    if mode == "dpar":
        sub = ("Teste da lanterna alternada em penumbra · OD à esquerda · mm estimado com íris de "
               f"{HVID_MM} mm · luz = brilho relativo da imagem de cada câmera")
    d.text((margin, 78), sub, font=f_s, fill=muted)
    right = [f"Paciente: {info.get('paciente') or '—'}", info.get("data", "")]
    for k, line in enumerate(right):
        tw = d.textlength(line, font=f_h if k == 0 else f_b)
        d.text((W - margin - tw, 34 + 28 * k), line, font=f_h if k == 0 else f_b, fill=ink if k == 0 else muted)
    d.line((margin, header_h - 18, W - margin, header_h - 18), fill=(226, 230, 236), width=2)

    for c, e in enumerate(EYES):
        x, y = margin + c * (card_w + gx), header_h
        d.rounded_rectangle((x, y, x + card_w, y + card_h), radius=14, fill=card)
        d.text((x + pad, y + pad - 2), f"{e} · {EYE_NAMES[e]}", font=f_h, fill=EYE_RGB[e])
        ex = exam["extremes"].get(e, {})
        tw_ = (card_w - 2 * pad - (nk - 1) * gap) // nk
        for k, (kind, title, sub) in enumerate(kinds):
            ex_, ey_ = x + pad + k * (tw_ + gap), y + pad + 34
            r = ex.get(kind)
            if r is None:
                d.rounded_rectangle((ex_, ey_, ex_ + tw_, ey_ + ih), radius=6, fill=(225, 228, 233))
                msg = "sem medida"
                d.text((ex_ + (tw_ - d.textlength(msg, font=f_s)) / 2, ey_ + ih / 2 - 8), msg, font=f_s, fill=muted)
            else:
                im.paste(_fit(draw_pupil(r["frame"].img.copy(), r["reading"], label=False), tw_, ih), (ex_, ey_))
            ty = ey_ + ih + 8
            d.text((ex_, ty), title, font=f_b, fill=ink)
            d.text((ex_, ty + 20), _kind_sub(mode, sub, r, e), font=f_s, fill=muted)
            if r is not None:
                d.text((ex_, ty + 40), f"{r['mm']:.1f} mm", font=f_big, fill=ink)
                pi = f"P/I {r['ratio']:.2f} · aos {r['t']:.1f} s"
                if nk == 3:
                    d.text((ex_, ty + 74), pi, font=f_s, fill=muted)
                else:
                    d.text((ex_ + d.textlength(f"{r['mm']:.1f} mm", font=f_big) + 10, ty + 50), pi, font=f_s,
                           fill=muted)
        k0, k1 = kinds[0][0], kinds[1][0]
        if mode == "dpar":
            o = summary["olhos"][e]
            pc = lambda v: "--" if v is None else f"{v:.0f}%"
            line = f"Constrição direta {pc(o['direta_pct'])} · consensual {pc(o['consensual_pct'])}"
            if o["luz_min"] is not None:
                line += f"  ·  luz {o['luz_min']:.0f}–{o['luz_max']:.0f}%"
        else:
            mx, mn = ex.get(k0), ex.get(k1)
            if mx and mn:
                amp = mx["mm"] - mn["mm"]
                line = f"Amplitude {amp:.1f} mm  ·  constrição {100 * amp / mx['mm']:.0f}% do maior diâmetro"
            else:
                line = "Amplitude: sem medidas suficientes"
        d.text((x + pad, y + card_h - pad - 22), line, font=f_b, fill=ink)

    cy = header_h + card_h + 24
    if summary:
        d.rounded_rectangle((margin, cy, W - margin, cy + sum_h - 24), radius=14, fill=card)
        col = (185, 28, 28) if summary["lado"] else ink
        yy = cy + pad - 2
        for ln in head_lines:
            d.text((margin + pad, yy), ln, font=f_h, fill=col)
            yy += 26
        yy += 4
        for ln, c_ in body_lines:
            d.text((margin + pad, yy), ln, font=f_s, fill=c_)
            yy += 20
        cy += sum_h
    d.rounded_rectangle((margin, cy, W - margin, cy + chart_h), radius=14, fill=card)
    d.text((margin + pad, cy + pad - 2), "Diâmetro e luz ao longo do exame" if mode == "dpar"
           else "Diâmetro ao longo da avaliação", font=f_h, fill=ink)
    _pupil_chart(d, (margin + pad, cy + 50, W - margin - pad, cy + chart_h - 8), exam, (f_s, f_tag))

    tech = "  ·  ".join(info.get("tecnico", []))
    d.text((margin, H - footer_h + 8), tech, font=f_s, fill=muted)
    d.text((margin, H - footer_h + 28),
           f"OculoDiag {VERSION} · gerado em {datetime.now():%d/%m/%Y %H:%M} · medidas quadro a quadro em "
           f"pupila.csv (válidas e descartadas) · luz em luz.csv · fotos originais em imagens/", font=f_s, fill=muted)
    return im


def save_pupil_exam(folder: Path, exam: dict, info: dict) -> dict:
    folder.mkdir(parents=True, exist_ok=True)
    imgdir = folder / "imagens"
    imgdir.mkdir(exist_ok=True)
    mode = exam.get("mode", "luz")
    meta = {"programa": f"OculoDiag {VERSION}", "exame": "dpar" if mode == "dpar" else "pupila",
            "paciente": info.get("paciente"), "data": info.get("data"),
            "duracao_s": round(exam["duracao"], 2), "vista": "examinador (OD à esquerda)",
            "regua": f"mm = (diâmetro pupila / diâmetro íris) × {HVID_MM} mm",
            "filtro": f"Hampel ±{HAMPEL_HALF_S} s sobre reta de Theil–Sen, {HAMPEL_K}×MAD (mín. {HAMPEL_MIN_MM} mm); "
                      f"extremos pela "
                      f"mediana dos válidos em {SMOOTH_S} s", "olhos": {}}
    summary = dpar_summary(exam) if mode == "dpar" else None
    for e in EYES:
        ser = exam["series"].get(e, [])
        ent = {"quadros_medidos": len(ser), "quadros_descartados": sum(1 for p in ser if not p[6])}
        for kind, title, sub in PUPIL_KINDS[mode]:
            r = exam["extremes"].get(e, {}).get(kind)
            if r is None:
                ent[kind] = None
                continue
            name = KIND_FILES[kind]
            raw, marked = f"imagens/{e}_{name}.png", f"imagens/{e}_{name}_marcada.png"
            cv2.imwrite(str(folder / raw), r["frame"].img)
            cv2.imwrite(str(folder / marked), draw_pupil(r["frame"].img.copy(), r["reading"]))
            rd = r["reading"]
            ent[kind] = {"descricao": f"{title} ({sub})", "mm_estimado": round(r["mm"], 2),
                         "razao_pupila_iris": round(r["ratio"], 4), "pupila_diam_px": round(2 * rd.r, 2),
                         "iris_diam_px": round(2 * rd.iris[2], 2), "t_s": round(r["t"], 3),
                         "imagem": raw, "imagem_marcada": marked}
            if mode == "dpar" and r.get("luzes"):
                ent[kind]["luz_pct"] = {x: round(v, 1) for x, v in r["luzes"].items()}
                if r.get("estimulo") is not None:
                    ent[kind]["estimulo_pontos"] = round(r["estimulo"], 1)
        if mode == "dpar":
            o = summary["olhos"][e]
            r1 = lambda v: None if v is None else round(v, 1)
            ent["constricao_direta_pct"] = r1(o["direta_pct"])
            ent["constricao_consensual_pct"] = r1(o["consensual_pct"])
            ent["luz_min_pct"] = None if o["luz_min"] is None else round(o["luz_min"], 1)
            ent["luz_max_pct"] = None if o["luz_max"] is None else round(o["luz_max"], 1)
        elif ent.get("max") and ent.get("min"):
            ent["amplitude_mm"] = round(ent["max"]["mm_estimado"] - ent["min"]["mm_estimado"], 2)
        meta["olhos"][e] = ent
    if summary:
        meta["resultado"] = {
            "texto": summary["texto"], "lado_suspeito": summary["lado"],
            "diferenca_mm": None if summary["diferenca_mm"] is None else round(summary["diferenca_mm"], 2),
            "comparacao": "pupila com luz em OD − com luz em OE, média dos dois olhos",
            "diferenca_por_olho_mm": {k: round(v, 2) for k, v in summary["dif_por_olho"].items()},
            "limiar_mm": DPAR_LIMIAR_MM, "avisos": summary["avisos"]}
    meta["cameras"] = info.get("cameras", {})
    with open(folder / "pupila.csv", "w", encoding="utf-8") as f:
        f.write("olho,t_s,pupila_mm_estimado,razao_pupila_iris,pupila_diam_px,iris_diam_px,confianca,valida,luz_pct\n")
        for e in EYES:
            for t, mm, ratio, dp, di, conf, ok, lum in exam["series"].get(e, []):
                f.write(f"{e},{t:.3f},{mm:.2f},{ratio:.4f},{dp:.2f},{di:.2f},{conf:.2f},{int(ok)},"
                        f"{'' if lum is None else f'{lum:.1f}'}\n")
    with open(folder / "luz.csv", "w", encoding="utf-8") as f:
        f.write("olho,t_s,luz_pct\n")
        for e in EYES:
            for t, lum in exam.get("light", {}).get(e, []):
                f.write(f"{e},{t:.3f},{lum:.1f}\n")
    report = compose_pupil_report(exam, info)
    report.save(folder / "resultado.png")
    report.save(folder / "resultado.pdf", resolution=150)
    (folder / "exame.json").write_text(json.dumps(meta, indent=2, ensure_ascii=False), encoding="utf-8")
    return {"png": folder / "resultado.png", "pdf": folder / "resultado.pdf", "pasta": folder}


# Limpeza da série de medidas (vale para os dois exames). Uma medida só é
# aceita se estiver perto da TENDÊNCIA dos vizinhos (±0,5 s; filtro de Hampel
# sobre uma reta robusta de Theil–Sen, para não cortar a contração rápida
# real): pupila não muda 4 mm num quadro, então um quadro em que a íris caiu na
# pálpebra (e a "pupila" virou a íris) é descartado mesmo em rajadas. A
# decisão sai com 0,5 s de atraso (precisa dos vizinhos dos dois lados).
HAMPEL_HALF_S = 0.5
HAMPEL_K = 3.0             # desvios (MAD) aceitos
HAMPEL_MIN_MM = 0.3        # tolerância mínima, mm
HAMPEL_MIN_N = 5           # amostras na janela para poder julgar
HAMPEL_MAX_SPREAD_MM = 0.8  # janela espalhada demais em volta da reta (1,4826·MAD): nada nela é confiável
PUPIL_MAX_SPEED = 8.0      # mm/s: inclinação máxima aceita para a reta (fisiológico: ~3–6 mm/s)
# "Ilhas": trechos curtos separados do resto por saltos impossíveis (ou falhas)
# e diferentes do entorno -- p. ex. meia piscada, a pupila "pula" de 4 para 2 mm
# num quadro, fica 0,3 s e volta. A reta robusta aceitaria se forem maioria.
JUMP_GAP_S = 0.25          # falha maior que isso separa trechos
JUMP_MM, JUMP_SPEED = 0.4, 6.0   # salto entre quadros vizinhos > 0,4 mm + 6 mm/s·Δt
ISLAND_S = 0.45            # trecho mais curto que isso pode ser ilha
ISLAND_MM = 0.5            # ... se a mediana dele difere do entorno (±1 s) por mais que isso
SMOOTH_S = 0.25            # extremos: mediana dos válidos dos últimos 0,25 s
LIGHT_S = 0.3              # luz: média dos últimos 0,3 s
DPAR_LIMIAR_MM = 0.3       # diferença entre os lados que o laudo destaca
DPAR_MIN_LUZ = 8.0         # variação mínima de luz (pontos %) para considerar o lado estimulado
DPAR_DIF_LUZ = 15.0        # luz máxima muito diferente entre os lados: avisa


def frame_light(img: np.ndarray) -> float:
    """Luz relativa no olho: brilho médio da imagem da câmera, 0–100 %. A
    câmera regula a exposição sozinha, então é uma medida RELATIVA (serve
    para saber qual olho está sob a lanterna e quando)."""
    return float(cv2.resize(img, (64, 48), interpolation=cv2.INTER_AREA).mean()) / 2.55


class PupilExam:
    """Estado de uma avaliação de pupila (modo "luz" ou "dpar"): série de
    medidas, luz de cada câmera e, por olho, dois extremos com a foto.

    Medidas com confiança baixa nem entram; as outras passam pelo filtro de
    Hampel (acima) e só as válidas formam os extremos, pela mediana dos
    últimos 0,25 s (a foto é a do quadro mais perto dessa mediana).

    "luz":  maior e menor pupila.
    "dpar": a pupila de CADA olho com a lanterna em OD, com a lanterna em OE
            (a menor pupila enquanto aquele lado está perto do máximo de
            estímulo) e com a menor luz no próprio olho (a maior pupila).
            Estímulo de um lado = quanto a luz daquela câmera subiu acima do
            próprio mínimo, menos o quanto a do outro olho subiu (luz da sala,
            que chega aos dois, não conta). Chamado das threads dos monitores."""

    MIN_CONF = 0.5

    def __init__(self, mode: str = "luz"):
        self.mode = mode
        self.kinds = tuple(k for k, _, _ in PUPIL_KINDS[mode])
        self.lock = threading.Lock()
        self.series = {e: [] for e in EYES}      # (t, mm, razão, diam_px, iris_px, conf, válida, luz)
        self.light = {e: [] for e in EYES}       # (t, luz %) de todos os quadros
        self.extremes = {e: {k: None for k in self.kinds} for e in EYES}
        self._mm = {e: deque() for e in EYES}       # (t, mm) recentes: contexto do filtro
        self._pending = {e: deque() for e in EYES}  # (t, fr, rd) à espera dos vizinhos
        self._valid = {e: deque() for e in EYES}    # (t, fr, rd, luz) válidos recentes
        self.lum_range = {e: [math.inf, -math.inf] for e in EYES}
        self.t0 = time.monotonic()
        self.t_end = None
        self.changed = 0                          # conta trocas de extremo (a tela redesenha)

    @property
    def duration(self) -> float:
        return (self.t_end or time.monotonic()) - self.t0

    def add(self, eye: str, fr: Frame, rd: PupilReading | None):
        if self.t_end is not None:
            return
        t = fr.t - self.t0
        lum = frame_light(fr.img)
        with self.lock:
            if self.t_end is not None:
                return
            self.light[eye].append((t, lum))
            if rd is not None and rd.conf >= self.MIN_CONF:
                self._mm[eye].append((t, rd.mm))
                self._pending[eye].append((t, fr, rd))
            self._advance(eye, t)

    def _advance(self, eye, t_now, final=False):
        pend = self._pending[eye]
        # no fim não há vizinhos depois: os últimos usam a última janela inteira
        last = self._mm[eye][-1][0] if final and self._mm[eye] else None
        while pend and (final or pend[0][0] <= t_now - HAMPEL_HALF_S):
            self._judge(eye, *pend.popleft(), last=last)
        mm = self._mm[eye]
        while mm and mm[0][0] < t_now - 2.5 * HAMPEL_HALF_S:
            mm.popleft()

    def _island(self, eye, t, hi) -> bool:
        seq = [x for x in self._mm[eye] if t - 1.0 <= x[0] <= hi]
        k = next((i for i, x in enumerate(seq) if x[0] == t), None)
        if k is None:
            return False
        brk = lambda a, b: b[0] - a[0] > JUMP_GAP_S or abs(b[1] - a[1]) > JUMP_MM + JUMP_SPEED * (b[0] - a[0])
        i0, i1 = k, k
        while i0 > 0 and not brk(seq[i0 - 1], seq[i0]):
            i0 -= 1
        while i1 < len(seq) - 1 and not brk(seq[i1], seq[i1 + 1]):
            i1 += 1
        run = [m for _, m in seq[i0:i1 + 1]]
        ctx = [m for _, m in seq[:i0] + seq[i1 + 1:]]
        return (seq[i1][0] - seq[i0][0] < ISLAND_S and len(ctx) >= max(HAMPEL_MIN_N, len(run))
                and abs(float(np.median(run)) - float(np.median(ctx))) > ISLAND_MM)

    def _light_at(self, eye, t):
        vals = []
        for tl, v in reversed(self.light[eye]):
            if tl > t:
                continue
            if tl < t - LIGHT_S:
                break
            vals.append(v)
        return float(np.mean(vals)) if vals else None

    def _judge(self, eye, t, fr, rd, last=None):
        lo, hi = t - HAMPEL_HALF_S, t + HAMPEL_HALF_S
        if last is not None and hi > last:
            lo, hi = min(lo, last - 2 * HAMPEL_HALF_S), last
        win = [(tm, m) for tm, m in self._mm[eye] if lo <= tm <= hi]
        ok = False
        if len(win) >= HAMPEL_MIN_N and not self._island(eye, t, hi):
            tw = np.array([x[0] for x in win]) - t
            w = np.array([x[1] for x in win])
            # Theil–Sen: mediana das inclinações entre pares (robusta a rajadas)
            i, j = np.triu_indices(len(tw), 1)
            dt = tw[j] - tw[i]
            sel = dt > 0.05
            slope = float(np.median((w[j] - w[i])[sel] / dt[sel])) if sel.any() else 0.0
            slope = max(-PUPIL_MAX_SPEED, min(PUPIL_MAX_SPEED, slope))
            res = w - slope * tw
            med = float(np.median(res))
            mad = 1.4826 * float(np.median(np.abs(res - med)))
            ok = mad <= HAMPEL_MAX_SPREAD_MM and abs(rd.mm - med) <= max(HAMPEL_MIN_MM, HAMPEL_K * mad)
        lum = self._light_at(eye, t)
        self.series[eye].append((t, rd.mm, rd.ratio, 2 * rd.r, 2 * rd.iris[2], rd.conf, ok, lum))
        if ok:
            self._on_valid(eye, t, fr, rd, lum)

    def _on_valid(self, eye, t, fr, rd, lum):
        v = self._valid[eye]
        v.append((t, fr, rd, lum))
        while v and v[0][0] < t - SMOOTH_S:
            v.popleft()
        if len(v) < 3:
            return
        med = float(np.median([x[2].mm for x in v]))
        near = min(v, key=lambda x: abs(x[2].mm - med))
        self._update(eye, med, near, lum)

    def _update(self, eye, mm, near, lum):
        t_, fr_, rd_, _ = near
        ex = self.extremes[eye]
        rec = {"mm": mm, "ratio": mm / HVID_MM, "t": t_, "luz": lum}
        if self.mode == "luz":
            want = {k: cur is None or (mm > cur["mm"] if k == "max" else mm < cur["mm"]) for k, cur in ex.items()}
        else:
            lums = {x: self._light_at(x, t_) for x in EYES}
            if any(v is None for v in lums.values()):
                return
            for x in EYES:
                lr = self.lum_range[x]
                lr[0], lr[1] = min(lr[0], lums[x]), max(lr[1], lums[x])
            exc = {x: lums[x] - self.lum_range[x][0] for x in EYES}
            tol = {x: max(3.0, 0.1 * (self.lum_range[x][1] - self.lum_range[x][0])) for x in EYES}
            rec["luzes"] = lums
            want, scores = {}, {}
            for x in EYES:
                sc = exc[x] - exc[EYES[1 - EYES.index(x)]]
                cur = ex[f"luz_{x}"]
                scores[f"luz_{x}"] = sc
                # mais estímulo daquele lado que o recorde, ou parecido e pupila menor
                want[f"luz_{x}"] = (cur is None or sc > cur["estimulo"] + tol[x]
                                    or (sc >= cur["estimulo"] - tol[x] and mm < cur["mm"]))
            d = ex["escuro"]
            # menos luz no próprio olho que o recorde, ou parecida e pupila maior
            want["escuro"] = (d is None or lums[eye] < d["luz"] - tol[eye]
                              or (lums[eye] <= d["luz"] + tol[eye] and mm > d["mm"]))
        for k, yes in want.items():
            if yes:
                r = dict(rec, frame=Frame(fr_.img.copy(), fr_.t, fr_.t_drv, fr_.n), reading=rd_)
                if self.mode == "dpar":
                    r["luz"] = rec["luzes"][eye]
                    r["estimulo"] = scores.get(k)
                ex[k] = r
                self.changed += 1

    def finish(self):
        with self.lock:
            self.t_end = time.monotonic()
            for e in EYES:
                self._advance(e, math.inf, final=True)
            self.changed += 1

    def snapshot(self) -> dict:
        with self.lock:
            return {"mode": self.mode,
                    "series": {e: list(v) for e, v in self.series.items()},
                    "light": {e: list(v) for e, v in self.light.items()},
                    "extremes": {e: dict(v) for e, v in self.extremes.items()},
                    "duracao": self.duration}


def dpar_summary(snap: dict) -> dict:
    """Comparação entre os lados no DPAR (teste da lanterna alternada). Com a
    lanterna num olho com DPAR as DUAS pupilas ficam maiores do que com a
    lanterna no outro olho. Para cada pupila: (com luz em OD) − (com luz em
    OE); a média dos dois olhos > 0 aponta OD, < 0 aponta OE. Cada pupila é
    comparada com ela mesma, o que cancela anisocoria."""
    ex = snap["extremes"]
    out = {"olhos": {}, "avisos": [], "dif_por_olho": {}}
    for e in EYES:
        vals = [v for _, v in snap["light"].get(e, [])]
        lo, hi = (min(vals), max(vals)) if vals else (None, None)
        other = EYES[1 - EYES.index(e)]
        esc, dire, cons = ex[e].get("escuro"), ex[e].get(f"luz_{e}"), ex[e].get(f"luz_{other}")
        pct = lambda r: 100 * (esc["mm"] - r["mm"]) / esc["mm"] if r and esc and esc["mm"] > 0 else None
        out["olhos"][e] = {"direta_pct": pct(dire), "consensual_pct": pct(cons), "luz_min": lo, "luz_max": hi}
        if vals and hi - lo < DPAR_MIN_LUZ:
            out["avisos"].append(f"Pouca variação de luz em {e} ({hi - lo:.0f} pontos): a lanterna atingiu esse "
                                 f"olho? A sala estava em penumbra?")
    # um lado só conta como estimulado se a luz dele subiu bem mais que a do outro
    stim = {}
    for x in EYES:
        sc = [ex[e][f"luz_{x}"]["estimulo"] for e in EYES if ex[e].get(f"luz_{x}")]
        stim[x] = max(sc) if sc else None
        if stim[x] is None or stim[x] < DPAR_MIN_LUZ:
            out["avisos"].append(f"Lanterna em {x} não detectada (a luz de {x} quase não subiu acima da do outro "
                                 f"olho).")
    ok = {x: stim[x] is not None and stim[x] >= DPAR_MIN_LUZ for x in EYES}
    if all(ok.values()):
        for e in EYES:
            a_, b_ = ex[e].get("luz_OD"), ex[e].get("luz_OE")
            if a_ and b_:
                out["dif_por_olho"][e] = a_["mm"] - b_["mm"]
        if abs(stim["OD"] - stim["OE"]) > DPAR_DIF_LUZ:
            out["avisos"].append(f"O estímulo foi diferente nos dois lados (OD +{stim['OD']:.0f}, OE "
                                 f"+{stim['OE']:.0f} pontos): mantenha a mesma distância e o mesmo ângulo.")
    difs = list(out["dif_por_olho"].values())
    out["diferenca_mm"] = float(np.mean(difs)) if difs else None
    out["lado"] = None
    if out["diferenca_mm"] is None:
        out["texto"] = "Sem medidas suficientes com a lanterna em cada olho."
    else:
        diff = out["diferenca_mm"]
        if abs(diff) >= DPAR_LIMIAR_MM:
            out["lado"] = L = "OD" if diff > 0 else "OE"
            out["texto"] = (f"Pupilas {abs(diff):.1f} mm maiores com a luz em {L}: resposta mais fraca ao "
                            f"estimular {L} — compatível com DPAR em {L}.")
        else:
            out["texto"] = (f"Diferença de {abs(diff):.1f} mm entre luz em OD e em OE (abaixo de "
                            f"{DPAR_LIMIAR_MM} mm): sem assimetria relevante.")
    return out


# ════════════════════════════════════════════════════════════════════════
#  Estímulo LED padronizado (estimulador DPAR Digispark, ver modoled.md)
# ════════════════════════════════════════════════════════════════════════
# O estimulador acende 2 LEDs brancos em cada olho dentro do headset. Ao
# apertar o botão ele pisca os DOIS lados N vezes (100 ms aceso / 150 ms
# apagado; N diz o protocolo), espera 10 s no escuro (recuperação + basal) e
# roda o protocolo (t = 0 no acendimento do 1º passo). A sincronia é óptica:
# o programa vê os LEDs pelo brilho das próprias câmeras dos olhos.

LED_SCEN = ("OD", "OE", "ambos", "escuro")           # os quatro cenários
LED_SCEN_NAMES = {"OD": "Luz em OD", "OE": "Luz em OE", "ambos": "Ambos acesos", "escuro": "Ambos apagados"}
LED_LIT = {"OD": ("OD",), "OE": ("OE",), "ambos": EYES, "escuro": ()}
LED_PROTOCOLS = {     # nº de flashes do código -> protocolo
    4: {"key": "completo", "nome": "Protocolo completo (39 s)", "curto": "Completo · 4 flashes",
        "passos": (("OD", 1), ("OE", 1), ("OD", 1), ("OE", 1), ("escuro", 5), ("OD", 8), ("OE", 8),
                   ("ambos", 5), ("escuro", 5), ("OD", 1), ("OE", 1), ("OD", 1), ("OE", 1))},
    2: {"key": "1s", "nome": "Trials de 1 s: OD, OE, OD, OE", "curto": "1 s · 2 flashes",
        "passos": (("OD", 1), ("OE", 1), ("OD", 1), ("OE", 1))},
    3: {"key": "8s", "nome": "Trials de 8 s: OD, OE", "curto": "8 s · 3 flashes",
        "passos": (("OD", 8), ("OE", 8))},
}
LED_ORDER = (4, 2, 3)        # ordem dos protocolos na tela
LED_BASAL_S = 10.0           # escuro entre o código e o 1º passo
LED_PULSE_MAX_S = 0.25       # pulso do código: 100 ms (folga para a cadência das câmeras)
LED_GAP_MAX_S = 0.40         # apagado entre pulsos do código: 150 ms
LED_CODE_END_S = 1.0         # escuro que fecha o código
LED_ON_DELTA = 8.0           # LED aceso: luz (pontos %) acima do fundo do último 1 s
LED_EDGE = 6.0               # degrau mínimo de luz (pontos %) para aceitar a troca de etapa
LED_EDGE_PRE, LED_EDGE_POST = 0.2, 0.15   # janelas (s) antes/depois de uma troca
LED_REG_S = 0.1              # registro: últimos 0,1 s de cada etapa
LED_REG_WIDEN = (0.3, 0.5)   # sem medida válida nos 0,1 s (piscada): janela maior
LED_BUFFER_S = 15.0          # buffer circular enquanto armado
LED_FRAMES_S = 2.5           # quadros guardados para as fotos dos registros
LED_TAIL_S = 1.0             # gravação depois do último passo
LED_T0_WIN = (8.5, 12.0)     # onde procurar o 1º passo depois do código (relógio do ATtiny ±10 %)
LED_SCALE_LIM = (0.9, 1.1)
LED_SCEN_RGB = {"OD": (219, 230, 254), "OE": (254, 226, 205), "ambos": (233, 220, 252), "escuro": (229, 231, 235)}


def _led_steps(n: int) -> list:
    """Etapas de um protocolo: a basal (k = 0) e os passos (k = 1..)."""
    steps = [{"k": 0, "cenario": "escuro", "dur": LED_BASAL_S, "nome": "Basal (escuro)"}]
    for k, (s, d) in enumerate(LED_PROTOCOLS[n]["passos"], 1):
        steps.append({"k": k, "cenario": s, "dur": float(d), "nome": f"{LED_SCEN_NAMES[s]} {d} s"})
    return steps


def _mean_sd(vals):
    if not vals:
        return None, None
    a = np.asarray(vals, float)
    return float(a.mean()), (float(a.std(ddof=1)) if len(a) > 1 else None)


class LedExam(PupilExam):
    """Modo LED: armado ("prontidão"), espera o código de flashes de um dos
    protocolos marcados e registra a prova inteira.

    armado    buffer circular (LED_BUFFER_S) de pupila e luz; um detector
              procura pulsos curtos SIMULTÂNEOS nas duas câmeras; > 1 s de
              escuro fecha o código e o nº de pulsos diz o protocolo (≥ 2:
              um toque isolado no botão não dispara nada).
    basal     10 s de escuro; o 1º passo (sempre OD) marca t = 0.
    protocolo cada troca de etapa é achada pelo degrau de luz esperado
              (sobe/desce em cada olho) perto do tempo previsto pela tabela,
              corrigindo a escala do relógio do estimulador. Degrau que não
              aparece = execução abortada (botão) ou ruído: a prova termina e
              as etapas dali em diante não valem.
    fim       nos últimos 0,1 s de cada etapa: registro da pupila dos dois
              olhos (mediana das medidas válidas), da luz de cada lado e do
              tempo, com a foto de cada olho.

    `ignore_abort`: degrau que não aparece NÃO termina a prova; a troca fica no
    tempo previsto pela tabela (etapa marcada "não conferida pela luz") e a
    prova segue até o fim. Para quando a exposição automática da câmera
    apaga os degraus de luz (o botão do estimulador deixa de abortar aqui;
    use Desarmar).

    A luz vem de TODOS os quadros das câmeras (add_light, listener da câmera);
    a pupila, dos monitores (add)."""

    def __init__(self, protocols=LED_ORDER, ignore_abort=False):
        super().__init__("led")
        self.allowed = set(protocols)
        self.ignore_abort = ignore_abort
        self.state = "armado"
        self.frames = {e: deque() for e in EYES}     # (t, Frame, leitura) válidos recentes: fotos
        self._ix = {e: 0 for e in EYES}              # próxima amostra de luz a passar pelo detector
        self._on_e = {e: False for e in EYES}
        self._on, self._t_on = False, 0.0
        self.pulses: list = []                       # (t_on, t_off) do código em andamento
        self.manual_since = None                     # LEDs acesos (botão no modo manual)
        self.code = None                             # {"n", "pulsos"}
        self.n = None
        self.steps: list = []
        self.t_proto = None                          # t = 0 do protocolo (relógio interno)
        self.bounds: list = []                       # fim de cada passo achado (k = 1..)
        self.scale = 1.0
        self.abort = None                            # motivo, se a prova não foi até o fim
        self.regs: dict = {}                         # k -> {"t", "luzes", OD: rec, OE: rec}
        self._reg_due: list = []                     # (k, t do fim) à espera do filtro
        self._finish_at = None
        self.events = deque()                        # (tipo, dado) para a tela

    # -- entradas ---------------------------------------------------------
    def add(self, eye: str, fr: Frame, rd: PupilReading | None):
        if self.t_end is not None:
            return
        t = fr.t - self.t0
        with self.lock:
            if self.t_end is not None:
                return
            if rd is not None and rd.conf >= self.MIN_CONF:
                self._mm[eye].append((t, rd.mm))
                self._pending[eye].append((t, fr, rd))
            self._advance(eye, t)

    def add_light(self, eye: str, fr: Frame):
        if self.t_end is not None:
            return
        lum = frame_light(fr.img)
        with self.lock:
            if self.t_end is None:
                self.light[eye].append((fr.t - self.t0, lum))

    def _on_valid(self, eye, t, fr, rd, lum):
        q = self.frames[eye]
        q.append((t, Frame(fr.img, fr.t, fr.t_drv, fr.n), rd))
        while q and q[0][0] < t - LED_FRAMES_S:
            q.popleft()

    # -- luz --------------------------------------------------------------
    def _win(self, eye, a, b) -> list:
        L = self.light[eye]
        i = bisect.bisect_left(L, a, key=lambda p: p[0])
        j = bisect.bisect_left(L, b, key=lambda p: p[0])
        return [v for _, v in L[i:j]]

    def _mean_light(self, eye, a, b):
        v = self._win(eye, a, b)
        return float(np.mean(v)) if v else None

    def _latest(self):
        """Até onde há luz das câmeras que estão mandando quadros."""
        ts = [self.light[e][-1][0] for e in EYES if self.light[e]]
        if not ts:
            return None
        live = [t for t in ts if t > max(ts) - 1.0]  # câmera parada não segura o relógio
        return min(live)

    # -- detector do código -----------------------------------------------
    def _detect_code(self):
        # funde as duas câmeras em ordem de tempo; LED aceso num olho = luz
        # acima do fundo (percentil 30 do último 1 s) por LED_ON_DELTA
        new = sorted((self.light[e][i][0], e, i) for e in EYES for i in range(self._ix[e], len(self.light[e])))
        for t, e, i in new:
            self._ix[e] = i + 1
            base = self._win(e, t - 1.0, t - 0.3)
            if len(base) < 4:
                continue
            thr = float(np.percentile(base, 30)) + LED_ON_DELTA
            v = self.light[e][i][1]
            self._on_e[e] = v > thr if not self._on_e[e] else v > thr - LED_ON_DELTA / 2
            seen = [x for x in EYES if self.light[x] and self.light[x][-1][0] > t - 0.3]
            fused = bool(seen) and all(self._on_e[x] for x in seen) and len(seen) == len(EYES)
            if fused and not self._on:
                self._on, self._t_on = True, t
            elif not fused and self._on:
                self._on = False
                d = t - self._t_on
                if d <= LED_PULSE_MAX_S:
                    if self.pulses and self._t_on - self.pulses[-1][1] > LED_GAP_MAX_S:
                        self.pulses = []
                    self.pulses.append((self._t_on, t))
                else:
                    self.pulses = []
                    if d >= 1.0:
                        self.events.append(("manual", d))
            self.manual_since = self._t_on if self._on and t - self._t_on > LED_PULSE_MAX_S else None
        now = self._latest()
        if self.pulses and not self._on and now is not None and now - self.pulses[-1][1] > LED_CODE_END_S:
            n, pulses = len(self.pulses), self.pulses
            self.pulses = []
            if n < 2:
                return
            if n not in LED_PROTOCOLS:
                self.events.append(("desconhecido", n))
            elif n not in self.allowed:
                self.events.append(("ignorado", n))
            else:
                self.n, self.code = n, {"n": n, "pulsos": pulses}
                self.steps = _led_steps(n)
                self.state = "basal"
                self._trim(pulses[0][0] - 1.0)
                self.events.append(("codigo", n))
                self.changed += 1

    def _trim(self, cut):
        for e in EYES:
            k = bisect.bisect_left(self.light[e], cut, key=lambda p: p[0])
            if k:
                del self.light[e][:k]
                self._ix[e] = max(0, self._ix[e] - k)
            k = bisect.bisect_left(self.series[e], cut, key=lambda p: p[0])
            if k:
                del self.series[e][:k]

    # -- trocas de etapa --------------------------------------------------
    def _edge(self, changes: dict, lo: float, hi: float, now: float):
        """Primeiro instante em [lo, hi] em que a luz de cada olho de
        `changes` (olho -> +1 sobe / -1 desce) dá um degrau ≥ LED_EDGE.
        Devolve (t, degraus), "cedo" se ainda não dá para decidir, ou None."""
        ref = next(iter(changes))
        L = self.light[ref]
        i = bisect.bisect_left(L, lo, key=lambda p: p[0])
        best = None
        for c, _ in L[i:]:
            if c > hi or c + LED_EDGE_POST > now:
                break
            steps = {}
            for x, sg in changes.items():
                pre, post = self._win(x, c - LED_EDGE_PRE, c), self._win(x, c, c + LED_EDGE_POST)
                if len(pre) < 2 or len(post) < 2:
                    steps = None
                    break
                steps[x] = float(np.mean(post) - np.mean(pre))
            if steps is None:
                continue
            score = min(sg * steps[x] for x, sg in changes.items())
            if best is not None and c > best[0] + 0.2:
                break
            if score >= LED_EDGE and (best is None or score > best[2]):
                best = (c, steps, score)
        if best is not None and (best[0] + 0.2 + LED_EDGE_POST <= now or now >= hi + LED_EDGE_POST):
            # as câmeras não são sincronizadas: a troca vale a partir do 1º
            # quadro mudado em QUALQUER olho (o registro termina antes dele)
            c0 = best[0]
            for x, sg in changes.items():
                cand = []
                for c in (t for t, _ in self.light[x] if abs(t - best[0]) <= 0.1):
                    pre, post = self._win(x, c - LED_EDGE_PRE, c), self._win(x, c, c + LED_EDGE_POST)
                    if pre and post:
                        cand.append((sg * (np.mean(post) - np.mean(pre)), c))
                if cand:
                    c0 = min(c0, max(cand)[1])
            return c0, best[1]
        if now < hi + LED_EDGE_POST:
            return "cedo"
        return None

    @staticmethod
    def _changes(a: str, b: str | None) -> dict:
        la, lb = set(LED_LIT[a]), set(LED_LIT[b]) if b else set()
        return {x: (1 if x in lb else -1) for x in EYES if (x in la) != (x in lb)}

    def _track(self, now):
        if self.state == "basal":
            off = self.code["pulsos"][-1][1]
            r = self._edge({"OD": 1}, off + LED_T0_WIN[0], off + LED_T0_WIN[1], now)
            if r is None and self.ignore_abort:        # sem degrau: t = 0 no tempo previsto
                r = (off + 0.15 + LED_BASAL_S, None)
                self.steps[0]["fim_previsto"] = True
            if r is None:
                self._abort("o 1º passo (luz em OD) não apareceu depois do código")
            elif r != "cedo":
                self.t_proto = r[0]
                if r[1] is not None:
                    self.scale = min(LED_SCALE_LIM[1], max(LED_SCALE_LIM[0], (r[0] - off) / LED_BASAL_S))
                self.steps[0]["ini"], self.steps[0]["fim"] = off, r[0]
                self.steps[0]["degraus"] = r[1]
                self._reg_due.append((0, r[0]))
                self.state = "protocolo"
                self.events.append(("inicio", self.n))
                self.changed += 1
        while self.state == "protocolo":
            k = len(self.bounds) + 1                       # passo cujo fim procuramos
            st = self.steps[k]
            prev = self.t_proto if k == 1 else self.bounds[-1]
            st.setdefault("ini", prev)
            nxt = self.steps[k + 1]["cenario"] if k + 1 < len(self.steps) else None
            P = prev + st["dur"] * self.scale
            tol = max(0.35, 0.08 * st["dur"])
            r = self._edge(self._changes(st["cenario"], nxt), P - tol, P + tol, now)
            if r == "cedo":
                break
            if r is None and self.ignore_abort:        # sem degrau: fim no tempo previsto
                r = (P, None)
                st["fim_previsto"] = True
            if r is None:
                self._abort(f"a troca no fim da etapa {k} ({st['nome']}) não apareceu: "
                            f"execução interrompida no botão ou falha na leitura da luz")
                break
            st["fim"], st["degraus"] = r[0], r[1]
            self.bounds.append(r[0])
            nominal = sum(s["dur"] for s in self.steps[1:k + 1])
            if nominal >= 2 and r[1] is not None:
                self.scale = min(LED_SCALE_LIM[1], max(LED_SCALE_LIM[0], (r[0] - self.t_proto) / nominal))
            self._reg_due.append((k, r[0]))
            self.changed += 1
            if k == len(self.steps) - 1:
                self.state = "fim"
                self._finish_at = r[0] + LED_TAIL_S

    def _abort(self, why):
        self.abort = why
        self.state = "fim"
        self._finish_at = -math.inf
        self.events.append(("abortado", why))

    # -- registros (últimos 0,1 s de cada etapa) ---------------------------
    def _registro(self, k, b):
        rec = {"t": b, "luzes": {x: self._mean_light(x, b - LED_REG_S, b) for x in EYES}}
        for e in EYES:
            rec[e] = None
            for w in (LED_REG_S,) + LED_REG_WIDEN:
                v = [x for x in self.frames[e] if b - w <= x[0] < b]
                if v:
                    med = float(np.median([x[2].mm for x in v]))
                    t_, fr_, rd_ = min(v, key=lambda x: abs(x[2].mm - med))
                    rec[e] = {"mm": med, "ratio": med / HVID_MM, "t": t_, "n": len(v), "janela_s": w,
                              "frame": fr_, "reading": rd_}
                    break
        self.regs[k] = rec
        self.changed += 1

    def _due_regs(self, now, final=False):
        keep = []
        for k, b in self._reg_due:
            ready = final or (now is not None and now >= b + HAMPEL_HALF_S + 0.2 and
                              all(not self._pending[e] or self._pending[e][0][0] >= b for e in EYES))
            if ready:
                self._registro(k, b)
            else:
                keep.append((k, b))
        self._reg_due = keep

    # -- laço (chamado pela tela) -------------------------------------------
    def poll(self) -> list:
        """Avança o detector e a prova; devolve os eventos novos."""
        with self.lock:
            if self.t_end is None:
                now = self._latest()
                if self.state == "armado":
                    self._detect_code()
                    if self.state == "armado" and now is not None:
                        self._trim(now - LED_BUFFER_S)
                if now is not None and self.state in ("basal", "protocolo"):
                    self._track(now)
                self._due_regs(now)
                if self.state == "fim" and now is not None and now >= self._finish_at:
                    self.events.append(("fim", self.abort))
            ev = list(self.events)
            self.events.clear()
        if any(k == "fim" for k, _ in ev):
            self.finish()
        return ev

    def stop(self, why="interrompido pelo operador"):
        """Desarmar: se havia prova em andamento, ela termina abortada."""
        with self.lock:
            if self.state in ("basal", "protocolo"):
                self.abort = why
            self.state = "fim"
        self.finish()

    def finish(self):
        super().finish()
        with self.lock:
            self._due_regs(None, final=True)

    @property
    def running(self) -> bool:
        return self.t_end is None and self.state in ("basal", "protocolo", "fim")

    @property
    def valid(self) -> bool:
        """Há o que salvar: o protocolo começou."""
        return self.t_proto is not None

    def status(self) -> dict:
        """Para a tela: estado, etapa atual e tempo no relógio do protocolo."""
        with self.lock:
            now = self._latest()
            z = self.t_proto
            st = {"state": self.state, "n": self.n, "manual": self.manual_since is not None,
                  "pulsos": len(self.pulses), "abort": self.abort}
            if self.state == "basal" and self.code:
                st["t"] = None if now is None else now - (self.code["pulsos"][-1][1] + LED_BASAL_S)
            elif z is not None and now is not None:
                st["t"] = now - z
                k = min(len(self.bounds) + 1, len(self.steps) - 1)
                st["etapa"] = (k, len(self.steps) - 1, self.steps[k]["nome"])
            return st

    def snapshot(self) -> dict:
        with self.lock:
            if self.t_proto is not None:
                z = self.t_proto
            elif self.code:
                z = self.code["pulsos"][-1][1] + LED_BASAL_S
            else:
                z = self._latest() or 0.0
            sh = lambda v: None if v is None else v - z
            series = {e: [(p[0] - z,) + tuple(p[1:]) for p in v] for e, v in self.series.items()}
            light = {e: [(t - z, v) for t, v in L] for e, L in self.light.items()}
            n_ok = len(self.bounds) if self.abort else len(self.steps) - 1
            steps = []
            for s in self.steps:
                d = dict(s, ini=sh(s.get("ini")), fim=sh(s.get("fim")))
                d["valida"] = self.t_proto is not None and s["k"] <= n_ok and s.get("fim") is not None
                steps.append(d)
            regs = {}
            for k, r in self.regs.items():
                rr = dict(r, t=r["t"] - z)
                for e in EYES:
                    if r[e]:
                        rr[e] = dict(r[e], t=r[e]["t"] - z)
                regs[k] = rr
            code = None
            if self.code:
                code = {"n": self.code["n"], "pulsos": [(a - z, b - z) for a, b in self.code["pulsos"]]}
            t_end = (self.t_end or time.monotonic()) - self.t0
            return {"mode": "led", "series": series, "light": light, "extremes": {e: {} for e in EYES},
                    "protocolo": self.n, "codigo": code, "etapas": steps, "registros": regs,
                    "escala_relogio": self.scale, "abortado": self.abort, "estado": self.state,
                    "ignorar_aborto": self.ignore_abort,
                    "t_fim": t_end - z, "duracao": t_end - z if self.t_proto is not None else self.duration}


def led_stats(snap: dict) -> dict:
    """Média e desvio-padrão da pupila de cada olho em cada cenário (OD, OE,
    ambos acesos, ambos apagados), só nas etapas válidas:
      linha do tempo   todas as medidas válidas dentro das etapas do cenário
      fim das etapas   os registros (últimos 0,1 s de cada etapa)
    e a luz média de cada lado nas etapas do cenário."""
    out = {}
    steps = [p for p in snap.get("etapas", []) if p["valida"]]
    for s in LED_SCEN:
        ss = [p for p in steps if p["cenario"] == s]
        row = {"etapas": len(ss), "olhos": {}, "luz": {}}
        for e in EYES:
            vals = [p[1] for p in snap["series"].get(e, []) if p[6] and any(q["ini"] <= p[0] < q["fim"] for q in ss)]
            regs = [snap["registros"][q["k"]][e]["mm"] for q in ss
                    if q["k"] in snap["registros"] and snap["registros"][q["k"]].get(e)]
            m, sd = _mean_sd(vals)
            rm, rsd = _mean_sd(regs)
            row["olhos"][e] = {"media_mm": m, "dp_mm": sd, "n": len(vals),
                               "registros_media_mm": rm, "registros_dp_mm": rsd, "registros_n": len(regs)}
            lums = [v for t, v in snap["light"].get(e, []) if any(q["ini"] <= t < q["fim"] for q in ss)]
            row["luz"][e] = float(np.mean(lums)) if lums else None
        out[s] = row
    return out


def _fmt_ms(m, sd, n=None):
    if m is None:
        return "—"
    txt = f"{m:.2f}" + (f" ± {sd:.2f}" if sd is not None else "")
    return txt + (f"  (n {n})" if n is not None else "")


def compose_led_report(snap: dict, info: dict) -> Image.Image:
    """Página do modo LED: tabela dos 4 cenários (média ± DP de cada olho),
    o gráfico com as etapas e o registro de cada etapa com as fotos."""
    stats = led_stats(snap)
    steps, regs = snap["etapas"], snap["registros"]
    prot = LED_PROTOCOLS.get(snap.get("protocolo"), {})
    sample = next((r[e]["frame"].img for r in regs.values() for e in EYES if r.get(e)), None)
    ar = (sample.shape[1] / sample.shape[0]) if sample is not None else 4 / 3
    W, margin, pad, gap = 1400, 44, 18, 14
    ink, muted, card, warn = (17, 24, 39), (107, 114, 128), (243, 245, 248), (180, 83, 9)
    f_title, f_h, f_b, f_s, f_tag = load_font(30, True), load_font(18, True), load_font(15), load_font(13), load_font(12, True)
    f_bb = load_font(15, True)
    ncol = 4
    cw = (W - 2 * margin - (ncol - 1) * gap) // ncol
    tw_ = (cw - 2 * 12 - 8) // 2
    th_ = int(round(tw_ / ar))
    ch = 12 + 22 + 20 + th_ + 8 + 40 + 12
    nrows = max(1, math.ceil(len(steps) / ncol))
    header_h, table_h, chart_h, footer_h = 132, 2 * pad + 34 + 30 + 4 * 30, 330, 54
    warn_h = 0
    dd = ImageDraw.Draw(Image.new("RGB", (8, 8)))
    warn_lines = []
    if snap.get("abortado"):
        warn_lines = _wrap(dd, "⚠ Prova incompleta: " + snap["abortado"] + ". Só as etapas conferidas entram "
                           "nos cálculos.", f_b, W - 2 * margin - 2 * pad)
    blind = [str(p["k"]) for p in steps if p.get("fim_previsto")]
    if blind:
        warn_lines += _wrap(dd, "⚠ Aborto ignorado: a troca de luz no fim da(s) etapa(s) " + ", ".join(blind) +
                            " não foi vista; usado o tempo previsto pela tabela do protocolo.", f_b,
                            W - 2 * margin - 2 * pad)
    if warn_lines:
        warn_h = 2 * pad + 22 * len(warn_lines) + 16
    regs_h = 50 + nrows * (ch + gap)
    H = header_h + warn_h + table_h + 24 + chart_h + 24 + regs_h + footer_h + margin // 2
    im = Image.new("RGB", (W, H), "white")
    d = ImageDraw.Draw(im)

    d.text((margin, 34), PUPIL_TITLES["led"], font=f_title, fill=ink)
    sub = (f"{prot.get('nome', '—')} · código de {snap.get('protocolo')} flashes · estimulador LED no headset · "
           f"OD à esquerda · mm estimado com íris de {HVID_MM} mm · luz = brilho relativo de cada câmera")
    d.text((margin, 78), sub, font=f_s, fill=muted)
    right = [f"Paciente: {info.get('paciente') or '—'}", info.get("data", "")]
    for k, line in enumerate(right):
        tw = d.textlength(line, font=f_h if k == 0 else f_b)
        d.text((W - margin - tw, 34 + 28 * k), line, font=f_h if k == 0 else f_b, fill=ink if k == 0 else muted)
    d.line((margin, header_h - 18, W - margin, header_h - 18), fill=(226, 230, 236), width=2)
    y = header_h
    if warn_lines:
        d.rounded_rectangle((margin, y, W - margin, y + warn_h - 16), radius=14, fill=(254, 243, 199))
        for i, ln in enumerate(warn_lines):
            d.text((margin + pad, y + pad + 22 * i), ln, font=f_b, fill=warn)
        y += warn_h

    # tabela dos cenários
    d.rounded_rectangle((margin, y, W - margin, y + table_h), radius=14, fill=card)
    d.text((margin + pad, y + pad - 2), "Pupila por cenário · média ± desvio-padrão (mm)", font=f_h, fill=ink)
    cols = [("Cenário", 0), ("Etapas", 190), ("OD · linha do tempo", 260), ("OD · fim das etapas", 470),
            ("OE · linha do tempo", 680), ("OE · fim das etapas", 890), ("Luz OD / OE", 1100)]
    tx, ty = margin + pad, y + pad + 34
    for name, dx in cols:
        d.text((tx + dx, ty), name, font=f_tag, fill=muted)
    for i, s in enumerate(LED_SCEN):
        row, yy = stats[s], ty + 30 + 30 * i
        d.rectangle((tx - 6, yy - 4, tx + 10, yy + 18), fill=LED_SCEN_RGB[s])
        d.text((tx + 16, yy), LED_SCEN_NAMES[s], font=f_bb, fill=ink)
        d.text((tx + 190, yy), str(row["etapas"]), font=f_b, fill=ink)
        for j, e in enumerate(EYES):
            o = row["olhos"][e]
            d.text((tx + 260 + 420 * j, yy), _fmt_ms(o["media_mm"], o["dp_mm"], o["n"] or None), font=f_b,
                   fill=EYE_RGB[e] if o["media_mm"] is not None else muted)
            d.text((tx + 470 + 420 * j, yy), _fmt_ms(o["registros_media_mm"], o["registros_dp_mm"],
                                                     o["registros_n"] or None), font=f_b, fill=ink)
        lz = row["luz"]
        d.text((tx + 1100, yy), " / ".join("—" if lz[e] is None else f"{lz[e]:.0f}%" for e in EYES), font=f_b,
               fill=ink)
    y += table_h + 24

    d.rounded_rectangle((margin, y, W - margin, y + chart_h), radius=14, fill=card)
    d.text((margin + pad, y + pad - 2), "Diâmetro e luz ao longo da prova · faixas = etapas (t = 0 no 1º passo)",
           font=f_h, fill=ink)
    _pupil_chart(d, (margin + pad, y + 50, W - margin - pad, y + chart_h - 8), snap, (f_s, f_tag))
    y += chart_h + 24

    d.text((margin, y), f"Registro no fim de cada etapa (últimos {LED_REG_S * 1000:.0f} ms)", font=f_h, fill=ink)
    y += 36
    for i, p in enumerate(steps):
        cx, cy = margin + (i % ncol) * (cw + gap), y + (i // ncol) * (ch + gap)
        d.rounded_rectangle((cx, cy, cx + cw, cy + ch), radius=12, fill=LED_SCEN_RGB[p["cenario"]] if p["valida"]
                            else card)
        d.text((cx + 12, cy + 10), f"{p['k']}. {p['nome']}", font=f_bb, fill=ink if p["valida"] else muted)
        when = "não conferida" if not p["valida"] else f"{p['ini']:.1f} → {p['fim']:.1f} s"
        if p["valida"] and p.get("fim_previsto"):
            when += " · fim previsto"
        d.text((cx + 12, cy + 32), when, font=f_s, fill=muted)
        r = regs.get(p["k"], {})
        for j, e in enumerate(EYES):
            ix, iy = cx + 12 + j * (tw_ + 8), cy + 54
            rec = r.get(e) if p["valida"] else None
            if rec is None:
                d.rounded_rectangle((ix, iy, ix + tw_, iy + th_), radius=6, fill=(225, 228, 233))
                d.text((ix + 8, iy + th_ / 2 - 8), "sem medida", font=f_s, fill=muted)
            else:
                im.paste(_fit(draw_pupil(rec["frame"].img.copy(), rec["reading"], label=False), tw_, th_), (ix, iy))
            d.text((ix, iy + th_ + 6), f"{e} " + ("--" if rec is None else f"{rec['mm']:.2f} mm"), font=f_bb,
                   fill=EYE_RGB[e])
            lz = r.get("luzes", {}).get(e)
            d.text((ix, iy + th_ + 24), "luz " + ("--" if lz is None else f"{lz:.0f}%"), font=f_s, fill=muted)

    tech = "  ·  ".join(info.get("tecnico", []))
    d.text((margin, H - footer_h + 8), tech, font=f_s, fill=muted)
    d.text((margin, H - footer_h + 28),
           f"OculoDiag {VERSION} · gerado em {datetime.now():%d/%m/%Y %H:%M} · linha do tempo a cada 0,1 s em "
           f"linha_do_tempo.csv · etapas.csv · cenarios.csv · medidas quadro a quadro em pupila.csv e luz.csv",
           font=f_s, fill=muted)
    return im


def save_led_exam(folder: Path, snap: dict, info: dict) -> dict:
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "imagens").mkdir(exist_ok=True)
    prot = LED_PROTOCOLS[snap["protocolo"]]
    stats = led_stats(snap)
    r2 = lambda v, n=2: None if v is None else round(v, n)
    meta = {"programa": f"OculoDiag {VERSION}", "exame": "led", "paciente": info.get("paciente"),
            "data": info.get("data"), "protocolo": {"codigo_flashes": snap["protocolo"], "chave": prot["key"],
                                                    "nome": prot["nome"]},
            "completo": not snap.get("abortado"), "abortado": snap.get("abortado"),
            "escala_relogio_estimulador": round(snap["escala_relogio"], 4),
            "ignorar_aborto": snap.get("ignorar_aborto", False),
            "tempo": "t = 0 no acendimento do 1º passo (tempos negativos: código e basal)",
            "vista": "examinador (OD à esquerda)",
            "regua": f"mm = (diâmetro pupila / diâmetro íris) × {HVID_MM} mm",
            "registro": f"mediana das medidas válidas nos últimos {LED_REG_S} s de cada etapa (sem medida: "
                        f"janela de {' ou '.join(str(w) for w in LED_REG_WIDEN)} s), foto = quadro mais perto "
                        f"da mediana",
            "codigo": snap.get("codigo"), "etapas": [], "cenarios": {}}
    with open(folder / "etapas.csv", "w", encoding="utf-8") as f:
        f.write("etapa,nome,cenario,duracao_nominal_s,inicio_s,fim_s,valida,fim_visto_pela_luz,t_registro_s,"
                "luz_OD_pct,luz_OE_pct,"
                "OD_mm,OD_razao,OD_medidas,OD_janela_s,OE_mm,OE_razao,OE_medidas,OE_janela_s,foto_OD,foto_OE\n")
        for p in snap["etapas"]:
            r = snap["registros"].get(p["k"], {}) if p["valida"] else {}
            ent = {"etapa": p["k"], "nome": p["nome"], "cenario": p["cenario"], "duracao_nominal_s": p["dur"],
                   "inicio_s": r2(p.get("ini"), 3), "fim_s": r2(p.get("fim"), 3), "valida": p["valida"],
                   "fim_visto_pela_luz": not p.get("fim_previsto", False),
                   "t_registro_s": r2(r.get("t"), 3),
                   "luz_pct": {x: r2(v, 1) for x, v in r.get("luzes", {}).items()}, "olhos": {}}
            cells = {}
            for e in EYES:
                rec = r.get(e)
                if rec is None:
                    ent["olhos"][e] = None
                    cells[e] = ["", "", "", "", ""]
                    continue
                base = f"imagens/etapa_{p['k']:02d}_{p['cenario']}_{e}"
                cv2.imwrite(str(folder / f"{base}.png"), rec["frame"].img)
                cv2.imwrite(str(folder / f"{base}_marcada.png"), draw_pupil(rec["frame"].img.copy(), rec["reading"]))
                rd = rec["reading"]
                ent["olhos"][e] = {"mm_estimado": r2(rec["mm"]), "razao_pupila_iris": r2(rec["ratio"], 4),
                                   "medidas": rec["n"], "janela_s": rec["janela_s"], "t_foto_s": r2(rec["t"], 3),
                                   "pupila_diam_px": r2(2 * rd.r), "iris_diam_px": r2(2 * rd.iris[2]),
                                   "imagem": f"{base}.png", "imagem_marcada": f"{base}_marcada.png"}
                cells[e] = [f"{rec['mm']:.2f}", f"{rec['ratio']:.4f}", str(rec["n"]), f"{rec['janela_s']}",
                            f"{base}.png"]
            meta["etapas"].append(ent)
            lz = r.get("luzes", {})
            row = [p["k"], f'"{p["nome"]}"', p["cenario"], f"{p['dur']:g}",
                   "" if p.get("ini") is None else f"{p['ini']:.3f}", "" if p.get("fim") is None else f"{p['fim']:.3f}",
                   int(p["valida"]), int(not p.get("fim_previsto", False)),
                   "" if r.get("t") is None else f"{r['t']:.3f}"]
            row += ["" if lz.get(x) is None else f"{lz[x]:.1f}" for x in EYES]
            row += cells["OD"][:4] + cells["OE"][:4] + [cells["OD"][4], cells["OE"][4]]
            f.write(",".join(str(c) for c in row) + "\n")
    with open(folder / "cenarios.csv", "w", encoding="utf-8") as f:
        f.write("cenario,olho,etapas_validas,media_mm,dp_mm,medidas,registros_media_mm,registros_dp_mm,registros,"
                "luz_media_pct\n")
        for s in LED_SCEN:
            row = stats[s]
            meta["cenarios"][s] = {"nome": LED_SCEN_NAMES[s], "etapas_validas": row["etapas"], "olhos": {}}
            for e in EYES:
                o = row["olhos"][e]
                meta["cenarios"][s]["olhos"][e] = {
                    "linha_do_tempo": {"media_mm": r2(o["media_mm"]), "dp_mm": r2(o["dp_mm"]), "medidas": o["n"]},
                    "fim_das_etapas": {"media_mm": r2(o["registros_media_mm"]), "dp_mm": r2(o["registros_dp_mm"]),
                                       "registros": o["registros_n"]},
                    "luz_media_pct": r2(row["luz"][e], 1)}
                fm = lambda v, n=3: "" if v is None else f"{v:.{n}f}"
                f.write(f"{s},{e},{row['etapas']},{fm(o['media_mm'])},{fm(o['dp_mm'])},{o['n']},"
                        f"{fm(o['registros_media_mm'])},{fm(o['registros_dp_mm'])},{o['registros_n']},"
                        f"{fm(row['luz'][e], 1)}\n")
    meta["cenarios_calculo"] = ("linha do tempo: todas as medidas válidas dentro das etapas conferidas de cada "
                                "cenário (a basal conta como ambos apagados); fim das etapas: os registros")
    # linha do tempo a cada 0,1 s
    steps = [p for p in snap["etapas"] if p.get("ini") is not None]
    ts = [p[0] for e in EYES for p in snap["series"].get(e, [])] + [t for e in EYES for t, _ in snap["light"][e]]
    with open(folder / "linha_do_tempo.csv", "w", encoding="utf-8") as f:
        f.write("t_s,etapa,cenario,valida,OD_mm,OE_mm,luz_OD_pct,luz_OE_pct\n")
        if ts:
            b0, b1 = math.floor(min(ts) * 10), math.ceil(max(ts) * 10)
            mm = {e: {} for e in EYES}
            lz = {e: {} for e in EYES}
            for e in EYES:
                for p in snap["series"].get(e, []):
                    if p[6]:
                        mm[e].setdefault(math.floor(p[0] * 10), []).append(p[1])
                for t, v in snap["light"][e]:
                    lz[e].setdefault(math.floor(t * 10), []).append(v)
            for b in range(b0, b1):
                t = b / 10
                p = next((q for q in steps if q["ini"] <= t < (q["fim"] if q.get("fim") is not None else math.inf)),
                         None)
                row = [f"{t:.1f}", "" if p is None else p["k"], "codigo" if p is None and t < 0 else
                       ("" if p is None else p["cenario"]), "" if p is None else int(p["valida"])]
                row += ["" if not mm[e].get(b) else f"{float(np.median(mm[e][b])):.2f}" for e in EYES]
                row += ["" if not lz[e].get(b) else f"{float(np.mean(lz[e][b])):.1f}" for e in EYES]
                f.write(",".join(str(c) for c in row) + "\n")
    with open(folder / "pupila.csv", "w", encoding="utf-8") as f:
        f.write("olho,t_s,pupila_mm_estimado,razao_pupila_iris,pupila_diam_px,iris_diam_px,confianca,valida,luz_pct\n")
        for e in EYES:
            for t, mm_, ratio, dp, di, conf, ok, lum in snap["series"].get(e, []):
                f.write(f"{e},{t:.3f},{mm_:.2f},{ratio:.4f},{dp:.2f},{di:.2f},{conf:.2f},{int(ok)},"
                        f"{'' if lum is None else f'{lum:.1f}'}\n")
    with open(folder / "luz.csv", "w", encoding="utf-8") as f:
        f.write("olho,t_s,luz_pct\n")
        for e in EYES:
            for t, lum in snap["light"].get(e, []):
                f.write(f"{e},{t:.3f},{lum:.1f}\n")
    meta["cameras"] = info.get("cameras", {})
    report = compose_led_report(snap, info)
    report.save(folder / "resultado.png")
    report.save(folder / "resultado.pdf", resolution=150)
    (folder / "exame.json").write_text(json.dumps(meta, indent=2, ensure_ascii=False), encoding="utf-8")
    return {"png": folder / "resultado.png", "pdf": folder / "resultado.pdf", "pasta": folder}


# ════════════════════════════════════════════════════════════════════════
#  Interface
# ════════════════════════════════════════════════════════════════════════

# Esquemas de cores (Preferências). C é o esquema em uso: os widgets leem as
# cores ao serem criados, por isso trocar o tema reconstrói a interface.
THEMES = {
    "escuro": {
        "bg": "#0e1116", "panel": "#141920", "card": "#1a2029", "card2": "#232a35", "card3": "#2d3543",
        "border": "#2a3140", "text": "#e9edf3", "muted": "#8b95a7", "faint": "#586274",
        "accent": "#4c8dff", "accent_h": "#6ea3ff", "rec": "#ff4d5e", "rec_h": "#ff6d7b",
        "ok": "#34d399", "ok_h": "#5fe0b0", "warn": "#f5b041",
        "dis_bg": "#181d25", "dis_fg": "#475064", "video": "#06080b",
    },
    "claro": {
        "bg": "#e9edf2", "panel": "#f7f8fa", "card": "#ffffff", "card2": "#e6eaf0", "card3": "#d8dee8",
        "border": "#d3d9e3", "text": "#151a22", "muted": "#566072", "faint": "#8a93a3",
        "accent": "#2f6fe0", "accent_h": "#4a84ec", "rec": "#e03445", "rec_h": "#ea5361",
        "ok": "#22a873", "ok_h": "#2fbf86", "warn": "#c98410",
        "dis_bg": "#eceff3", "dis_fg": "#a7afbc", "video": "#06080b",
    },
    "contraste": {
        "bg": "#000000", "panel": "#0a0a0a", "card": "#121212", "card2": "#262626", "card3": "#3a3a3a",
        "border": "#5a5a5a", "text": "#ffffff", "muted": "#d6d6d6", "faint": "#a8a8a8",
        "accent": "#3d8bff", "accent_h": "#66a3ff", "rec": "#ff3344", "rec_h": "#ff5c6a",
        "ok": "#22e08a", "ok_h": "#5cf0ab", "warn": "#ffc233",
        "dis_bg": "#1a1a1a", "dis_fg": "#6a6a6a", "video": "#000000",
    },
}
THEME_NAMES = {"escuro": "Escuro", "claro": "Claro", "contraste": "Alto contraste"}
C = dict(THEMES["escuro"])


def apply_theme(name: str) -> None:
    C.clear()
    C.update(THEMES.get(name, THEMES["escuro"]))


def mix(c1: str, c2: str, k: float) -> str:
    """Cor entre c1 (k=0) e c2 (k=1)."""
    a = [int(c1[i:i + 2], 16) for i in (1, 3, 5)]
    b = [int(c2[i:i + 2], 16) for i in (1, 3, 5)]
    return "#" + "".join(f"{round(x + (y - x) * k):02x}" for x, y in zip(a, b))


def rounded_rect(cv, x1, y1, x2, y2, r, **kw):
    r = max(0, min(r, (x2 - x1) / 2, (y2 - y1) / 2))
    pts = [x1 + r, y1, x2 - r, y1, x2, y1, x2, y1 + r, x2, y2 - r, x2, y2,
           x2 - r, y2, x1 + r, y2, x1, y2, x1, y2 - r, x1, y1 + r, x1, y1]
    return cv.create_polygon(pts, smooth=True, splinesteps=16, **kw)


if tk is not None:

    class RoundButton(tk.Canvas):
        KINDS = {  # fundo, texto, fundo com o mouse em cima
            "primary": ("accent", "#ffffff", "accent_h"),
            "danger": ("rec", "#ffffff", "rec_h"),
            "success": ("ok", "#05261a", "ok_h"),
            "neutral": ("card2", "text", "card3"),
            "ghost": ("panel", "muted", "card2"),
        }

        def __init__(self, parent, text, command=None, kind="neutral", width=None, height=38,
                     hint=None, font=None, hint_font=None, radius=10):
            self.bgc = parent.cget("bg")
            self.text, self.command, self.kind, self.hint = text, command, kind, hint
            self.font, self.hint_font, self.radius = font, hint_font or font, radius
            if width is None:
                width = self.font.measure(text) + 34
                if hint:
                    width += self.hint_font.measure(hint) + 22
            super().__init__(parent, width=width, height=height, bg=self.bgc, highlightthickness=0,
                             bd=0, cursor="hand2")
            self.enabled, self.hover, self.pressed, self.selected = True, False, False, False
            self.bind("<Enter>", lambda e: self._set(hover=True))
            self.bind("<Leave>", lambda e: self._set(hover=False, pressed=False))
            self.bind("<ButtonPress-1>", lambda e: self._set(pressed=True) if self.enabled else None)
            self.bind("<ButtonRelease-1>", self._release)
            self.bind("<Configure>", lambda e: self._draw())
            self._draw()

        def _set(self, **kw):
            for k, v in kw.items():
                setattr(self, k, v)
            self._draw()

        def _release(self, e):
            was = self.pressed
            self._set(pressed=False)
            if was and self.enabled and 0 <= e.x <= self.winfo_width() and 0 <= e.y <= self.winfo_height():
                if self.command:
                    self.command()

        def _colors(self):
            if not self.enabled:
                return C["dis_bg"], C["dis_fg"]
            kind = "primary" if self.selected else self.kind
            bg, fg, hv = self.KINDS[kind]
            return C[hv] if self.hover else C[bg], C.get(fg, fg)

        def _draw(self):
            self.delete("all")
            w = self.winfo_width() if self.winfo_width() > 1 else int(self["width"])
            h = self.winfo_height() if self.winfo_height() > 1 else int(self["height"])
            bg, fg = self._colors()
            o = 1 if self.pressed else 0
            rounded_rect(self, 1, 1 + o, w - 1, h - 1 + o, self.radius, fill=bg, outline="")
            if self.hint:
                tw = self.font.measure(self.text)
                hw = self.hint_font.measure(self.hint) + 12
                x0 = (w - (tw + 10 + hw)) / 2
                self.create_text(x0, h / 2 + o, text=self.text, anchor="w", fill=fg, font=self.font)
                hx = x0 + tw + 10
                rounded_rect(self, hx, h / 2 - 10 + o, hx + hw, h / 2 + 10 + o, 5, fill="", outline=fg)
                self.create_text(hx + hw / 2, h / 2 + o, text=self.hint, fill=fg, font=self.hint_font)
            else:
                self.create_text(w / 2, h / 2 + o, text=self.text, fill=fg, font=self.font)

        def set_enabled(self, en: bool):
            en = bool(en)
            if en != self.enabled:
                self.enabled = en
                self.configure(cursor="hand2" if en else "arrow")
                self._draw()

        def set_selected(self, sel: bool):
            if bool(sel) != self.selected:
                self.selected = bool(sel)
                self._draw()

        def set_text(self, text: str):
            if text != self.text:
                self.text = text
                self._draw()

    class Segmented(tk.Frame):
        def __init__(self, parent, options, command, font, height=34, width=None):
            super().__init__(parent, bg=parent.cget("bg"))
            self.command, self.value, self.btns = command, None, {}
            for key, label in options:
                b = RoundButton(self, label, command=lambda k=key: self._click(k), kind="ghost",
                                height=height, font=font, width=width)
                b.pack(side="left", padx=2)
                self.btns[key] = b

        def _click(self, k):
            if k != self.value:
                self.command(k)

        def set(self, k):
            self.value = k
            for key, b in self.btns.items():
                b.set_selected(key == k)

        def set_enabled(self, en):
            for b in self.btns.values():
                b.set_enabled(en)

    class Slider(tk.Canvas):
        def __init__(self, parent, from_, to, value, command=None, width=300, height=34):
            super().__init__(parent, width=width, height=height, bg=parent.cget("bg"),
                             highlightthickness=0, cursor="hand2")
            self.from_, self.to, self.value, self.command, self.enabled = from_, to, value, command, True
            self.bind("<Button-1>", self._drag)
            self.bind("<B1-Motion>", self._drag)
            self.bind("<MouseWheel>", lambda e: self._step(1 if e.delta > 0 else -1))
            self.bind("<Button-4>", lambda e: self._step(1))
            self.bind("<Button-5>", lambda e: self._step(-1))
            self.bind("<Configure>", lambda e: self._draw())

        def _span(self):
            w = self.winfo_width() if self.winfo_width() > 1 else int(self["width"])
            return 12, w - 12

        def _draw(self):
            self.delete("all")
            h = self.winfo_height() if self.winfo_height() > 1 else int(self["height"])
            x0, x1 = self._span()
            cy = h / 2
            frac = 0 if self.to == self.from_ else (self.value - self.from_) / (self.to - self.from_)
            xv = x0 + frac * (x1 - x0)
            col = C["accent"] if self.enabled else C["faint"]
            self.create_line(x0, cy, x1, cy, width=6, fill=C["card3"], capstyle="round")
            self.create_line(x0, cy, xv, cy, width=6, fill=col, capstyle="round")
            self.create_oval(xv - 9, cy - 9, xv + 9, cy + 9, fill="#ffffff" if self.enabled else C["card3"],
                             outline=col, width=2)

        def _apply(self, v):
            v = int(round(min(self.to, max(self.from_, v))))
            if v != self.value:
                self.value = v
                self._draw()
                if self.command:
                    self.command(v)

        def _drag(self, e):
            if self.enabled:
                x0, x1 = self._span()
                self._apply(self.from_ + (e.x - x0) / max(1, x1 - x0) * (self.to - self.from_))

        def _step(self, d):
            if self.enabled:
                self._apply(self.value + d)

        def set(self, v):
            self.value = int(round(min(self.to, max(self.from_, v))))
            self._draw()

        def set_range(self, from_, to):
            self.from_, self.to = from_, to
            self.set(self.value)

        def set_enabled(self, en):
            self.enabled = bool(en)
            self.configure(cursor="hand2" if en else "arrow")
            self._draw()

    class Preview(tk.Frame):
        """Imagem ao vivo de um olho, reescalada para caber."""

        def __init__(self, parent, eye, fonts, min_w=320, min_h=240):
            super().__init__(parent, bg=C["card"], highlightthickness=2,
                             highlightbackground=C["card"], highlightcolor=C["card"])
            head = tk.Frame(self, bg=C["card"])
            head.pack(fill="x", padx=12, pady=(10, 6))
            tk.Label(head, text=ROLE_TITLES[eye], font=fonts["h2"], fg=C["text"], bg=C["card"]).pack(side="left")
            tk.Label(head, text=EYE_NAMES[eye], font=fonts["small"], fg=C["muted"], bg=C["card"]).pack(
                side="left", padx=(8, 0), pady=(3, 0))
            self.info = tk.Label(head, text="", font=fonts["mono"], fg=C["muted"], bg=C["card"])
            self.info.pack(side="right")
            self.cv = tk.Canvas(self, bg=C["video"], highlightthickness=0, width=min_w, height=min_h)
            self.cv.pack(fill="both", expand=True, padx=12, pady=(0, 12))
            self.fonts = fonts
            self.photo = None
            self.img_id = None
            self.last = (None, None)
            self.map = None          # (ox, oy, largura, altura) da imagem dentro do canvas
            self.cv.bind("<Configure>", lambda e: self.invalidate())

        def invalidate(self):
            self.last = (None, None)

        def to_norm(self, x, y):
            """Canvas -> fração do quadro (limitada a 0..1)."""
            if not self.map:
                return None
            ox, oy, dw, dh = self.map
            return min(max((x - ox) / dw, 0.0), 1.0), min(max((y - oy) / dh, 0.0), 1.0)

        def to_canvas(self, u, v):
            ox, oy, dw, dh = self.map
            return ox + u * dw, oy + v * dh

        def show(self, fr: Frame | None, info: str = "", msg: str = "", edit=None, pupil=False):
            """`edit` = None (normal) ou {"rect": [x,y,w,h] | None}: mostra o
            quadro INTEIRO com o recorte desenhado por cima. `pupil` = False
            ou a leitura (PupilReading | None) a desenhar sobre o quadro."""
            if self.info.cget("text") != info:
                self.info.configure(text=info)
            cw, ch = max(2, self.cv.winfo_width()), max(2, self.cv.winfo_height())
            if fr is None:
                if self.last != ("msg", msg):
                    self.cv.delete("img", "msg")
                    self.img_id = None
                    self.cv.create_text(cw / 2, ch / 2, text=msg, fill=C["muted"], font=self.fonts["body"],
                                        tags="msg", justify="center")
                    self.last = ("msg", msg)
                return
            rect = tuple(edit["rect"]) if edit and edit.get("rect") else None
            key = (fr.n, (cw, ch), edit is not None, rect, id(pupil) if pupil is not False else False)
            if self.last == key and self.img_id is not None:
                return
            src = fr.full if (edit is not None and fr.full is not None) else fr.img
            if pupil is not False and edit is None:
                src = draw_pupil(src.copy(), pupil, label=False)
            h, w = src.shape[:2]
            s = min(cw / w, ch / h)
            nw, nh = max(1, int(w * s)), max(1, int(h * s))
            small = cv2.resize(src, (nw, nh), interpolation=cv2.INTER_AREA if s < 1 else cv2.INTER_LINEAR)
            self.map = ((cw - nw) / 2, (ch - nh) / 2, nw, nh)
            if rect is not None:            # escurece o que fica fora do recorte
                px = roi_pixels(rect, nw, nh)
                dim = (small * 0.35).astype(np.uint8)
                dim[px[1]:px[3], px[0]:px[2]] = small[px[1]:px[3], px[0]:px[2]]
                small = dim
            self.photo = ImageTk.PhotoImage(Image.fromarray(cv2.cvtColor(small, cv2.COLOR_BGR2RGB)))
            if self.img_id is None:
                self.cv.delete("msg")
                self.img_id = self.cv.create_image(cw / 2, ch / 2, image=self.photo, tags="img")
            else:
                self.cv.coords(self.img_id, cw / 2, ch / 2)
                self.cv.itemconfigure(self.img_id, image=self.photo)
            self._draw_roi(edit, rect, w, h)
            self.cv.tag_raise("badge")
            self.last = key

        def _draw_roi(self, edit, rect, W, H):
            self.cv.delete("roi")
            if edit is None:
                return
            ox, oy, dw, dh = self.map
            if rect is not None:
                x0, y0 = self.to_canvas(rect[0], rect[1])
                x1, y1 = self.to_canvas(rect[0] + rect[2], rect[1] + rect[3])
                self.cv.create_rectangle(x0, y0, x1, y1, outline=C["accent"], width=2, tags="roi")
                for gx in (1 / 3, 2 / 3):   # terços: ajudam a centralizar o olho
                    self.cv.create_line(x0 + (x1 - x0) * gx, y0, x0 + (x1 - x0) * gx, y1,
                                        fill=C["accent"], dash=(3, 5), tags="roi")
                    self.cv.create_line(x0, y0 + (y1 - y0) * gx, x1, y0 + (y1 - y0) * gx,
                                        fill=C["accent"], dash=(3, 5), tags="roi")
                for cx, cy in ((x0, y0), (x1, y0), (x0, y1), (x1, y1)):
                    self.cv.create_rectangle(cx - 6, cy - 6, cx + 6, cy + 6, fill="#ffffff",
                                             outline=C["accent"], width=2, tags="roi")
                label = roi_text(rect, W, H)
            else:
                label = "arraste sobre a imagem para marcar o olho"
            f = self.fonts["small"]
            tw = f.measure(label) + 20
            cx = ox + dw / 2
            rounded_rect(self.cv, cx - tw / 2, oy + dh - 34, cx + tw / 2, oy + dh - 8, 8,
                         fill=C["card3"], outline="", tags="roi")
            self.cv.create_text(cx, oy + dh - 21, text=label, fill=C["text"], font=f, tags="roi")

        def set_highlight(self, color=None):
            c = color or C["card"]
            if self.cget("highlightbackground") != c:
                self.configure(highlightbackground=c, highlightcolor=c)

        def set_badge(self, text=None, color=None):
            self.cv.delete("badge")
            if text:
                f = self.fonts["btn"]
                w = f.measure(text) + 20
                rounded_rect(self.cv, 10, 10, 10 + w, 38, 8, fill=color or C["card3"], outline="", tags="badge")
                self.cv.create_text(10 + w / 2, 24, text=text, fill="#ffffff", font=f, tags="badge")

    class GazeDiagram(tk.Canvas):
        """Mostra a posição pedida na vista do examinador."""

        def __init__(self, parent, fonts, size=150):
            super().__init__(parent, width=size, height=size, bg=parent.cget("bg"), highlightthickness=0)
            self.size, self.fonts = size, fonts

        def draw(self, pos):
            self.delete("all")
            s = self.size
            rounded_rect(self, 2, 2, s - 2, s - 2, 16, fill=C["card2"], outline="")
            x0 = 38
            step = (s - 2 * x0) / 2

            def xy(c, r):
                return x0 + c * step, x0 + r * step

            for r in range(3):
                for c in range(3):
                    x, y = xy(c, r)
                    self.create_oval(x - 4, y - 4, x + 4, y + 4, fill=C["faint"], outline="")
            self.create_text(14, s / 2, text="D", fill=C["muted"], font=self.fonts["btn"])
            self.create_text(s - 14, s / 2, text="E", fill=C["muted"], font=self.fonts["btn"])
            cx, cy = xy(1, 1)
            if pos["vec"] is None:  # perto: convergência
                for sx in (-1, 1):
                    self.create_line(cx + sx * 34, cy + 22, cx + sx * 12, cy + 4, fill=C["accent"], width=3,
                                     arrow="last", arrowshape=(9, 10, 4))
                self.create_oval(cx - 8, cy - 8, cx + 8, cy + 8, fill=C["accent"], outline="#ffffff", width=2)
                return
            vx, vy = pos["vec"]
            tx, ty = xy(1 + vx, 1 + vy)
            if (vx, vy) != (0, 0):
                self.create_line(cx, cy, tx, ty, fill=C["accent"], width=3, arrow="last", arrowshape=(10, 12, 4))
                self.create_oval(tx - 9, ty - 9, tx + 9, ty + 9, fill=C["accent"], outline="#ffffff", width=2)
            else:
                self.create_oval(cx - 14, cy - 14, cx + 14, cy + 14, outline=C["accent"], width=2)
                self.create_oval(cx - 8, cy - 8, cx + 8, cy + 8, fill=C["accent"], outline="#ffffff", width=2)

    class Toast:
        def __init__(self, root, font):
            self.root = root
            self.lbl = tk.Label(root, font=font, bg=C["card3"], fg=C["text"], padx=18, pady=10)
            self.job = None

        def show(self, msg, kind="info", ms=3800):
            col = {"info": C["text"], "ok": C["ok"], "warn": C["warn"], "erro": C["rec"]}[kind]
            self.lbl.configure(text=msg, fg=col)
            self.lbl.place(relx=0.5, rely=1.0, y=-44, anchor="s")
            self.lbl.lift()
            if self.job:
                self.root.after_cancel(self.job)
            self.job = self.root.after(ms, self.lbl.place_forget)

    # ─── telas ──────────────────────────────────────────────────────────

    class Screen(tk.Frame):
        def __init__(self, parent, app):
            super().__init__(parent, bg=C["bg"])
            self.app = app

        def on_show(self):
            pass

        def on_hide(self):
            pass

        def tick(self):
            pass

        def on_key(self, key: str) -> bool:
            return False

        def can_leave(self):
            return True, ""

        def cam_view(self, eye):
            """(frame, info, mensagem) para um Preview."""
            cam = self.app.rig.cams[eye]
            fr = cam.latest_frame()
            if fr is not None:
                h, w = fr.img.shape[:2]
                return fr, f"{cam.fps:5.1f} fps · {w}×{h}", ""
            st = cam.status
            if self.app.rig.busy or st == "abrindo":
                msg = "abrindo câmera…"
            elif st == "sem câmera":
                msg = ("câmera extra desligada\n(opcional · escolha com ◀ ▶ na tela Câmeras)" if eye == EXTRA
                       else "nenhuma câmera atribuída\n(use ◀ ▶ na tela Câmeras)")
            else:
                msg = f"sem imagem\n({st})"
            return None, "", msg

    class CamerasScreen(Screen):
        def __init__(self, parent, app):
            super().__init__(parent, app)
            F = app.fonts
            info = tk.Frame(self, bg=C["card"])
            info.pack(fill="x", padx=20, pady=(16, 12))
            tk.Label(info, text="Identifique e oriente cada câmera", font=F["h2"], fg=C["text"],
                     bg=C["card"]).pack(anchor="w", padx=16, pady=(12, 4))
            steps = [
                ("1", "Peça ao paciente que olhe para CIMA → a pupila deve SUBIR na tela. Se não, gire 90° com ↺ / ↻."),
                ("2", "Peça que olhe para a DIREITA DELE → a pupila deve ir para a ESQUERDA da tela "
                      "(vista de frente). Se for para o outro lado, use Espelhar."),
                ("3", "O olho direito (OD) fica à esquerda da tela. Se estiverem trocados, use ⇄ Trocar."),
                ("4", "Recorte (✂) a região de cada olho para centralizá-lo. O recorte vale para a "
                      "motilidade, a pupila e a gravação."),
                ("5", "Câmera extra (opcional, ex. rosto ou cena): escolha com ◀ ▶. Ela só é gravada "
                      "na tela Gravação, junto com os olhos. ◀ ▶ passam por TODAS as câmeras: se a "
                      "escolhida está em outro papel (ex. a webcam caiu num olho), os dois trocam."),
            ]
            for n, s in steps:
                row = tk.Frame(info, bg=C["card"])
                row.pack(fill="x", padx=16, pady=2)
                tk.Label(row, text=n, font=F["btn"], fg=C["accent"], bg=C["card"], width=2).pack(side="left", anchor="n")
                tk.Label(row, text=s, font=F["body"], fg=C["muted"], bg=C["card"], justify="left",
                         anchor="w").pack(side="left", fill="x")
            tk.Frame(info, bg=C["card"], height=10).pack()

            row = tk.Frame(self, bg=C["bg"])
            row.pack(fill="both", expand=True, padx=20)
            for c in (0, 2, 3):
                row.columnconfigure(c, weight=1, uniform="cam")
            row.rowconfigure(0, weight=1)
            self.previews, self.dev_labels, self.flip_btns = {}, {}, {}
            self.roi_btn, self.roi_clear_btn, self.roi_rows = {}, {}, {}
            self.editing = None        # olho cujo recorte está sendo editado
            self.edit_rect = None
            self._drag = None
            for eye, col in (("OD", 0), ("OE", 2), (EXTRA, 3)):
                box = tk.Frame(row, bg=C["bg"])
                box.grid(row=0, column=col, sticky="nsew", padx=(16, 0) if eye == EXTRA else 0)
                p = Preview(box, eye, F, min_w=260, min_h=120)
                p.pack(fill="both", expand=True)
                self.previews[eye] = p
                ctl = tk.Frame(box, bg=C["bg"])
                ctl.pack(fill="x", pady=(10, 0))
                RoundButton(ctl, "↺", lambda e=eye: self.rotate(e, -90), font=F["title"], width=42).pack(side="left")
                RoundButton(ctl, "↻", lambda e=eye: self.rotate(e, 90), font=F["title"], width=42).pack(
                    side="left", padx=6)
                fb = RoundButton(ctl, "Espelhar", lambda e=eye: self.flip(e), font=F["btn"])
                fb.pack(side="left")
                self.flip_btns[eye] = fb
                sel = tk.Frame(box, bg=C["bg"])
                sel.pack(fill="x", pady=(8, 0))
                RoundButton(sel, "◀", lambda e=eye: self.cycle(e, -1), font=F["btn"], width=38).pack(side="left")
                lbl = tk.Label(sel, text="", font=F["small"], fg=C["muted"], bg=C["bg"], width=24)
                lbl.pack(side="left", padx=6, fill="x", expand=True)
                self.dev_labels[eye] = lbl
                RoundButton(sel, "▶", lambda e=eye: self.cycle(e, 1), font=F["btn"], width=38).pack(side="left")
                if eye == EXTRA:      # sem recorte: a extra é gravada inteira
                    continue

                # linha do recorte: modo normal / modo de edição
                rr = tk.Frame(box, bg=C["bg"])
                rr.pack(fill="x", pady=(8, 0))
                normal, editing = tk.Frame(rr, bg=C["bg"]), tk.Frame(rr, bg=C["bg"])
                self.roi_btn[eye] = RoundButton(normal, "✂  Recortar região", lambda e=eye: self.roi_start(e),
                                                font=F["btn"])
                self.roi_btn[eye].pack(side="left")
                self.roi_clear_btn[eye] = RoundButton(normal, "Quadro inteiro", lambda e=eye: self.roi_clear(e),
                                                      font=F["btn"])
                self.roi_clear_btn[eye].pack(side="left", padx=6)
                RoundButton(editing, "✓  Aplicar", self.roi_apply, kind="primary", hint="Enter",
                            font=F["btn"], hint_font=F["hint"]).pack(side="left")
                RoundButton(editing, "Cancelar", self.roi_cancel, hint="Esc", font=F["btn"],
                            hint_font=F["hint"]).pack(side="left", padx=6)
                RoundButton(editing, "Limpar", self.roi_reset_edit, kind="ghost", font=F["btn"]).pack(side="left")
                normal.pack(fill="x")
                self.roi_rows[eye] = (normal, editing)

                p.cv.bind("<ButtonPress-1>", lambda ev, e=eye: self._roi_press(e, ev))
                p.cv.bind("<B1-Motion>", lambda ev, e=eye: self._roi_motion(e, ev))
                p.cv.bind("<ButtonRelease-1>", lambda ev, e=eye: self._roi_release(e, ev))

            mid = tk.Frame(row, bg=C["bg"])
            mid.grid(row=0, column=1, padx=16)
            self.swap_btn = RoundButton(mid, "⇄", self.swap, kind="primary", width=58, height=58,
                                        font=F["h1"], radius=29)
            self.swap_btn.pack()
            tk.Label(mid, text="Trocar\nOD ↔ OE", font=F["small"], fg=C["muted"], bg=C["bg"]).pack(pady=(6, 0))

            bottom = tk.Frame(self, bg=C["bg"])
            bottom.pack(fill="x", padx=20, pady=14)
            RoundButton(bottom, "Procurar / reconectar câmeras", self.reconnect, font=F["btn"]).pack(side="left")
            RoundButton(bottom, "Alterar pasta", self.choose_dir, font=F["btn"]).pack(side="right")
            self.dir_lbl = tk.Label(bottom, text="", font=F["small"], fg=C["muted"], bg=C["bg"])
            self.dir_lbl.pack(side="right", padx=10)

        # -- recorte ----------------------------------------------------------
        def roi_start(self, eye):
            if self.editing and self.editing != eye:
                self.roi_cancel()
            if self.app.rig.cams[eye].latest_frame() is None:
                self.app.toast.show("Essa câmera está sem imagem.", "warn")
                return
            self.editing = eye
            cam = self.app.rig.cams[eye]       # o editor trabalha no quadro do modo atual
            self.edit_rect = roi_to_frame(cam.roi, cam.mode_key)
            normal, editing = self.roi_rows[eye]
            normal.pack_forget()
            editing.pack(fill="x")
            self.previews[eye].cv.configure(cursor="crosshair")
            self.previews[eye].invalidate()

        def _roi_end(self):
            eye = self.editing
            if eye is None:
                return
            normal, editing = self.roi_rows[eye]
            editing.pack_forget()
            normal.pack(fill="x")
            self.previews[eye].cv.configure(cursor="")
            self.previews[eye].cv.delete("roi")
            self.previews[eye].invalidate()
            self.editing, self.edit_rect, self._drag = None, None, None

        def roi_apply(self):
            if self.editing is None:
                return
            eye = self.editing
            rect = roi_from_frame(clean_roi(self.edit_rect), self.app.rig.cams[eye].mode_key)
            self.app.rig.set_roi(eye, rect)
            self._roi_end()
            self.app.toast.show(f"{eye}: recorte aplicado." if rect else f"{eye}: quadro inteiro.", "ok", 1800)

        def roi_cancel(self):
            self._roi_end()

        def roi_reset_edit(self):
            self.edit_rect = None
            if self.editing:
                self.previews[self.editing].invalidate()

        def roi_clear(self, eye):
            if self.app.rig.cams[eye].roi is not None:
                self.app.rig.set_roi(eye, None)
                self.app.toast.show(f"{eye}: quadro inteiro.", "ok", 1600)

        def _roi_press(self, eye, ev):
            if self.editing != eye:
                return
            p = self.previews[eye]
            n = p.to_norm(ev.x, ev.y)
            if n is None:
                return
            r = self.edit_rect
            self._drag = {"prev": list(r) if r else None, "mode": "new", "anchor": n}
            if r:
                x0, y0, x1, y1 = r[0], r[1], r[0] + r[2], r[1] + r[3]
                corners = {(x0, y0): (x1, y1), (x1, y0): (x0, y1), (x0, y1): (x1, y0), (x1, y1): (x0, y0)}
                for (cx, cy), opp in corners.items():
                    px, py = p.to_canvas(cx, cy)
                    if abs(px - ev.x) <= 12 and abs(py - ev.y) <= 12:
                        self._drag.update(mode="resize", anchor=opp)
                        return
                if x0 <= n[0] <= x1 and y0 <= n[1] <= y1:
                    self._drag.update(mode="move", off=(n[0] - x0, n[1] - y0))

        def _roi_motion(self, eye, ev):
            if self.editing != eye or not self._drag:
                return
            p = self.previews[eye]
            n = p.to_norm(ev.x, ev.y)
            if n is None:
                return
            d = self._drag
            if d["mode"] == "move":
                w, h = self.edit_rect[2], self.edit_rect[3]
                x = min(max(n[0] - d["off"][0], 0.0), 1.0 - w)
                y = min(max(n[1] - d["off"][1], 0.0), 1.0 - h)
                self.edit_rect = [x, y, w, h]
            else:
                ax, ay = d["anchor"]
                self.edit_rect = [min(ax, n[0]), min(ay, n[1]), abs(n[0] - ax), abs(n[1] - ay)]
            p.invalidate()

        def _roi_release(self, eye, ev):
            if self.editing != eye or not self._drag:
                return
            r = self.edit_rect
            if r is None or r[2] < ROI_MIN or r[3] < ROI_MIN:   # clique solto / área minúscula
                self.edit_rect = self._drag["prev"]
            self._drag = None
            self.previews[eye].invalidate()

        def on_key(self, key):
            if self.editing and key in ("Return", "KP_Enter"):
                self.roi_apply()
                return True
            if self.editing and key == "Escape":
                self.roi_cancel()
                return True
            return False

        def on_hide(self):
            self._roi_end()

        def rotate(self, eye, d):
            if self.editing:
                self.roi_cancel()
            cam = self.app.rig.cams[eye]
            self.app.rig.set_orientation(eye, rotation=cam.rotation + d)

        def flip(self, eye):
            if self.editing:
                self.roi_cancel()
            self.app.rig.set_orientation(eye, flip=not self.app.rig.cams[eye].flip)

        def cycle(self, eye, step):
            if self.app.rig.busy:
                return
            self.roi_cancel()
            rig = self.app.rig
            if not rig.available:
                self.app.toast.show("Nenhuma câmera encontrada.", "warn")
                return
            if eye != EXTRA and len(rig.available) < 2 and rig.cams[eye].index is not None:
                self.app.toast.show("Só uma câmera encontrada.", "warn")
            rig.cycle(eye, step)

        def swap(self):
            if not self.app.rig.busy:
                self.roi_cancel()
                self.app.rig.swap()
                self.app.toast.show("OD e OE trocados.", "ok", 1800)

        def reconnect(self):
            if not self.app.rig.busy:
                self.app.rig.start(self.app.rig.mode_key or MOTILITY_MODE)
                self.app.toast.show("Procurando câmeras…", "info", 2000)

        def choose_dir(self):
            self.app.choose_dir()

        def tick(self):
            rig = self.app.rig
            for eye in ROLES:
                fr, info, msg = self.cam_view(eye)
                cam = rig.cams[eye]
                if fr is not None:          # curto: três colunas; a resolução está na barra de status
                    info = f"{cam.fps:4.0f} fps"
                extra = f" · {cam.rotation}°" + (" · espelhado" if cam.flip else "")
                edit = {"rect": self.edit_rect} if self.editing == eye else None
                if edit is not None and fr is not None and fr.full is not None:
                    info = f"{cam.fps:5.1f} fps · editando recorte"
                elif fr is not None and cam.roi:
                    extra += " · ✂"
                self.previews[eye].show(fr, info + extra if fr is not None else info, msg, edit=edit)
                if eye in self.roi_clear_btn:
                    self.roi_clear_btn[eye].set_enabled(cam.roi is not None)
                self.dev_labels[eye].configure(text=rig.label_for(cam.index) if cam.index is not None
                                               else ("nenhuma" if eye == EXTRA else "—"))
                self.flip_btns[eye].set_selected(cam.flip)
            self.swap_btn.set_enabled(not rig.busy)
            self.dir_lbl.configure(text=f"Salvar em: {self.app.cfg['saida']}")

    class MotilityScreen(Screen):
        def __init__(self, parent, app):
            super().__init__(parent, app)
            F = app.fonts
            self.caps: dict = {}
            self.order: list = []
            self.cur = 0
            self.folder: Path | None = None
            self.saving = False
            self.result_img = None
            self.result_photo = None
            self.columnconfigure(1, weight=1)
            self.rowconfigure(0, weight=1)

            # barra lateral: sequência
            side = tk.Frame(self, bg=C["panel"], width=290)
            side.grid(row=0, column=0, sticky="ns")
            side.pack_propagate(False)
            hd = tk.Frame(side, bg=C["panel"])
            hd.pack(fill="x", padx=18, pady=(18, 10))
            tk.Label(hd, text="Sequência", font=F["h2"], fg=C["text"], bg=C["panel"]).pack(side="left")
            self.count_lbl = tk.Label(hd, text="", font=F["mono"], fg=C["muted"], bg=C["panel"])
            self.count_lbl.pack(side="right")
            self.rows = []
            for i, pos in enumerate(POSITIONS):
                r = tk.Frame(side, bg=C["panel"], cursor="hand2")
                r.pack(fill="x", padx=10, pady=1)
                dot = tk.Canvas(r, width=16, height=16, bg=C["panel"], highlightthickness=0)
                dot.pack(side="left", padx=(8, 8), pady=8)
                num = tk.Label(r, text=f"{i + 1:>2}", font=F["mono"], fg=C["faint"], bg=C["panel"])
                num.pack(side="left")
                name = tk.Label(r, text=pos["nome"], font=F["body"], fg=C["text"], bg=C["panel"], anchor="w")
                name.pack(side="left", padx=(8, 0), fill="x", expand=True)
                for w in (r, dot, num, name):
                    w.bind("<Button-1>", lambda e, k=i: self.select(k))
                self.rows.append((r, dot, num, name))
            btns = tk.Frame(side, bg=C["panel"])
            btns.pack(side="bottom", fill="x", padx=16, pady=16)
            self.finish_btn = RoundButton(btns, "Gerar resultado", self.finalize, kind="success",
                                          font=F["btn"], width=256)
            self.finish_btn.pack(fill="x", pady=(0, 6))
            self.undo_btn = RoundButton(btns, "Refazer anterior", self.redo_previous, hint="⌫",
                                        font=F["btn"], hint_font=F["hint"], width=256)
            self.undo_btn.pack(fill="x", pady=(0, 6))
            RoundButton(btns, "Novo exame", self.reset, kind="ghost", font=F["btn"], width=256).pack(fill="x")

            # área principal: captura / resultado
            main = tk.Frame(self, bg=C["bg"])
            main.grid(row=0, column=1, sticky="nsew")
            main.rowconfigure(0, weight=1)
            main.columnconfigure(0, weight=1)
            self.capture_view = cv_ = tk.Frame(main, bg=C["bg"])
            self.result_view = rv = tk.Frame(main, bg=C["bg"])
            for f in (cv_, rv):
                f.grid(row=0, column=0, sticky="nsew")

            guide = tk.Frame(cv_, bg=C["card"])
            guide.pack(fill="x", padx=20, pady=(16, 12))
            self.diagram = GazeDiagram(guide, F, size=150)
            self.diagram.pack(side="left", padx=14, pady=14)
            txt = tk.Frame(guide, bg=C["card"])
            txt.pack(side="left", fill="both", expand=True, pady=14)
            self.step_lbl = tk.Label(txt, text="", font=F["small"], fg=C["muted"], bg=C["card"], anchor="w")
            self.step_lbl.pack(fill="x")
            self.name_lbl = tk.Label(txt, text="", font=F["h1"], fg=C["text"], bg=C["card"], anchor="w")
            self.name_lbl.pack(fill="x", pady=(2, 0))
            self.cmd_lbl = tk.Label(txt, text="", font=F["title"], fg=C["accent"], bg=C["card"], anchor="w")
            self.cmd_lbl.pack(fill="x", pady=(4, 0))
            self.descr_lbl = tk.Label(txt, text="", font=F["small"], fg=C["muted"], bg=C["card"], anchor="w")
            self.descr_lbl.pack(fill="x", pady=(4, 0))
            self.cap_btn = RoundButton(guide, "Registrar", self.capture, kind="primary", hint="Espaço",
                                       font=F["title"], hint_font=F["hint"], height=56, width=230, radius=14)
            self.cap_btn.pack(side="right", padx=18)

            pv = tk.Frame(cv_, bg=C["bg"])
            pv.pack(fill="both", expand=True, padx=20)
            pv.columnconfigure(0, weight=1, uniform="p")
            pv.columnconfigure(1, weight=1, uniform="p")
            pv.rowconfigure(0, weight=1)
            self.previews = {}
            for k, eye in enumerate(EYES):
                p = Preview(pv, eye, F)
                p.grid(row=0, column=k, sticky="nsew", padx=(0, 8) if k == 0 else (8, 0))
                self.previews[eye] = p
            tk.Label(cv_, text="Vista do examinador · OD à esquerda, OE à direita · "
                                "↑ ↓ ou clique na lista para escolher a posição",
                     font=F["small"], fg=C["faint"], bg=C["bg"]).pack(pady=(8, 12))

            # resultado
            top = tk.Frame(rv, bg=C["bg"])
            top.pack(fill="x", padx=20, pady=(16, 10))
            tk.Label(top, text="Resultado salvo", font=F["h1"], fg=C["text"], bg=C["bg"]).pack(side="left")
            RoundButton(top, "Novo exame", self.reset, kind="primary", font=F["btn"]).pack(side="right")
            RoundButton(top, "Voltar e refazer uma posição", self.back_to_capture,
                        font=F["btn"]).pack(side="right", padx=8)
            RoundButton(top, "Abrir pasta", lambda: self.folder and open_folder(self.folder),
                        font=F["btn"]).pack(side="right")
            self.path_lbl = tk.Label(rv, text="", font=F["small"], fg=C["muted"], bg=C["bg"], anchor="w")
            self.path_lbl.pack(fill="x", padx=20)
            self.res_cv = tk.Canvas(rv, bg=C["bg"], highlightthickness=0)
            self.res_cv.pack(fill="both", expand=True, padx=20, pady=12)
            self.res_cv.bind("<Configure>", lambda e: self._draw_result())

            self.view = "capture"
            self._show_view("capture")
            self._refresh()

        # -- estado ---------------------------------------------------------
        def _show_view(self, v):
            self.view = v
            (self.capture_view if v == "capture" else self.result_view).tkraise()

        def _refresh(self):
            pos = POSITIONS[self.cur]
            self.diagram.draw(pos)
            self.step_lbl.configure(text=f"POSIÇÃO {self.cur + 1} DE {len(POSITIONS)}"
                                         + ("  ·  já registrada — Espaço substitui" if pos["key"] in self.caps else ""))
            self.name_lbl.configure(text=pos["nome"])
            self.cmd_lbl.configure(text=f"“{pos['comando']}”")
            self.descr_lbl.configure(text=f"Olhar {pos['descr']}")
            for i, (r, dot, num, name) in enumerate(self.rows):
                sel = i == self.cur
                bg = C["card2"] if sel else C["panel"]
                for w in (r, dot, num, name):
                    w.configure(bg=bg)
                dot.delete("all")
                if POSITIONS[i]["key"] in self.caps:
                    dot.create_oval(2, 2, 14, 14, fill=C["ok"], outline="")
                    dot.create_line(5, 8, 7, 11, 11, 5, fill="#05261a", width=2)
                else:
                    dot.create_oval(3, 3, 13, 13, outline=C["accent"] if sel else C["faint"], width=2)
                name.configure(fg=C["text"] if sel or POSITIONS[i]["key"] in self.caps else C["muted"])
            self.count_lbl.configure(text=f"{len(self.caps)}/{len(POSITIONS)}")
            self.undo_btn.set_enabled(bool(self.order))
            self.finish_btn.set_enabled(bool(self.caps) and not self.saving)
            if self.app.rig.sim:
                v = pos["vec"]
                SimCapture.target = (0.0, 0.3) if v is None else (float(v[0]), float(v[1]))

        def select(self, i):
            if self.saving:
                return
            self.cur = i % len(POSITIONS)
            self._show_view("capture")
            self._refresh()

        def on_show(self):
            self.app.rig.set_mode(MOTILITY_MODE)
            self._refresh()

        def on_hide(self):
            SimCapture.target = None

        def on_key(self, key):
            if self.saving:
                return False
            if key == "space":
                self.capture()
                return True
            if key == "BackSpace":
                self.redo_previous()
                return True
            if key in ("Up", "Down"):
                self.select(self.cur + (1 if key == "Down" else -1))
                return True
            return False

        # -- ações ----------------------------------------------------------
        def capture(self):
            if self.saving or self.view != "capture":
                return
            if self.app.rig.busy:
                self.app.toast.show("As câmeras ainda estão sendo configuradas…", "warn")
                return
            snap = self.app.rig.snapshot()
            if all(fr is None for fr in snap.values()):
                self.app.toast.show("Nenhuma câmera com imagem — nada foi registrado.", "erro")
                return
            pos = POSITIONS[self.cur]
            self.caps[pos["key"]] = {e: (Frame(fr.img.copy(), fr.t, fr.t_drv, fr.n) if fr else None)
                                     for e, fr in snap.items()}
            self.caps[pos["key"]]["hora"] = datetime.now().isoformat(timespec="milliseconds")
            if pos["key"] in self.order:
                self.order.remove(pos["key"])
            self.order.append(pos["key"])
            missing = [e for e, fr in snap.items() if fr is None]
            if missing:
                self.app.toast.show(f"{pos['nome']}: registrado sem o {missing[0]} (câmera sem imagem).", "warn")
            for p in self.previews.values():
                p.set_highlight(C["ok"])
            self.after(180, lambda: [p.set_highlight() for p in self.previews.values()])
            nxt = next((i for i in list(range(self.cur + 1, len(POSITIONS))) + list(range(0, self.cur))
                        if POSITIONS[i]["key"] not in self.caps), None)
            if nxt is None:
                self._refresh()
                self.finalize(auto=True)
            else:
                self.cur = nxt
                self._refresh()

        def redo_previous(self):
            if not self.order or self.saving:
                return
            key = self.order.pop()
            self.caps.pop(key, None)
            self.cur = next(i for i, p in enumerate(POSITIONS) if p["key"] == key)
            self._show_view("capture")
            self._refresh()
            self.app.toast.show(f"{POSITIONS[self.cur]['nome']} apagada — registre de novo.", "info", 2200)

        def reset(self):
            if self.saving:
                return
            if self.caps and self.folder is None:
                if not messagebox.askyesno("Novo exame", "Descartar as posições registradas e começar de novo?"):
                    return
            self.caps, self.order, self.cur, self.folder = {}, [], 0, None
            self.result_img = None
            self._show_view("capture")
            self._refresh()

        def back_to_capture(self):
            self._show_view("capture")
            self._refresh()

        def finalize(self, auto=False):
            if self.saving or not self.caps:
                return
            missing = len(POSITIONS) - len(self.caps)
            if missing and not auto:
                if not messagebox.askyesno("Gerar resultado",
                                           f"Faltam {missing} posição(ões). Gerar a página assim mesmo?"):
                    return
            app = self.app
            now = datetime.now()
            if self.folder is None:
                root = Path(app.cfg["saida"]).expanduser()
                self.folder = root / f"{now:%Y-%m-%d_%H%M%S}_{safe_name(app.patient_raw())}_motilidade"
            rig = app.rig
            info = {
                "paciente": app.patient_raw(),
                "data": now.strftime("%d/%m/%Y %H:%M"),
                "tecnico": [f"• {e}: {rig.label_for(rig.cams[e].index)}, {rig.cams[e].rotation}°"
                            + (", espelhado" if rig.cams[e].flip else "")
                            + (", recortado" if rig.cams[e].roi else "") for e in EYES]
                           + [f"• Modo: {MODES[MOTILITY_MODE]['rotulo']}",
                              f"• Posições registradas: {len(self.caps)}/{len(POSITIONS)}"],
                "cameras": {e: {"camera": rig.label_for(rig.cams[e].index), "rotacao": rig.cams[e].rotation,
                                "espelhado": rig.cams[e].flip,
                                "recorte_fracao_xywh": rig.cams[e].roi} for e in EYES},
            }
            caps = dict(self.caps)
            folder = self.folder
            self.saving = True
            self._refresh()
            self.app.toast.show("Gerando a página de resultado…", "info", 2000)

            def work():
                try:
                    res = save_motility_exam(folder, caps, info)
                    img = Image.open(res["png"])
                    img.load()
                    self.after(0, lambda: self._saved(img, res))
                except Exception as ex:
                    msg = f"{type(ex).__name__}: {ex}"
                    self.after(0, lambda: self._save_failed(msg))
            threading.Thread(target=work, daemon=True).start()

        def _saved(self, img, res):
            self.saving = False
            self.result_img = img
            self.path_lbl.configure(text=f"{res['pasta'].name}   ·   resultado.png · .pdf · .html · imagens/")
            self._show_view("result")
            self._draw_result()
            self._refresh()
            self.app.toast.show("Resultado salvo.", "ok")

        def _save_failed(self, msg):
            self.saving = False
            self._refresh()
            self.app.toast.show(f"Erro ao salvar: {msg}", "erro", 8000)

        def _draw_result(self):
            if self.result_img is None:
                return
            cw, ch = self.res_cv.winfo_width(), self.res_cv.winfo_height()
            if cw < 10 or ch < 10:
                return
            iw, ih = self.result_img.size
            s = min(cw / iw, ch / ih)
            im = self.result_img.resize((max(1, int(iw * s)), max(1, int(ih * s))), Image.LANCZOS)
            self.result_photo = ImageTk.PhotoImage(im)
            self.res_cv.delete("all")
            self.res_cv.create_image(cw / 2, 0, image=self.result_photo, anchor="n")

        def tick(self):
            for eye in EYES:
                fr, info, msg = self.cam_view(eye)
                self.previews[eye].show(fr, info, msg)
            self.cap_btn.set_enabled(not self.saving and not self.app.rig.busy)

    class RecordingScreen(Screen):
        def __init__(self, parent, app):
            super().__init__(parent, app)
            F = app.fonts
            self.rec: Recorder | None = None
            self.last_saved: Path | None = None
            self._save_job = None
            self.monitors: dict = {}       # olho -> PupilMonitor (só com "Medir pupila" ligado)
            self._extra_shown = None

            self.pv = pv = tk.Frame(self, bg=C["bg"])
            pv.pack(fill="both", expand=True, padx=20, pady=(16, 12))
            pv.rowconfigure(0, weight=1)
            self.previews = {e: Preview(pv, e, F, min_w=260, min_h=195) for e in ROLES}
            # a anotação aparece aqui como vai sair no vídeo: faixa abaixo da imagem
            self.note_banner = tk.Label(pv, text="", font=F["title"], fg="#ffffff", bg="#000000", anchor="w",
                                        padx=12, pady=6, highlightthickness=2, highlightbackground="#4c8dff")
            self._banner_shown = False

            card = tk.Frame(self, bg=C["card"])
            card.pack(fill="x", padx=20, pady=(0, 16))
            r0 = tk.Frame(card, bg=C["card"])
            r0.pack(fill="x", padx=16, pady=(14, 0))
            tk.Label(r0, text="Anotação", font=F["small"], fg=C["muted"], bg=C["card"]).pack(side="left")
            self.notes_btn = RoundButton(r0, "Textos  ▾", self._notes_menu, font=F["btn"])
            self.notes_btn.pack(side="left", padx=(10, 8))
            self.note_var = tk.StringVar(value="")
            self.note_entry = tk.Entry(r0, textvariable=self.note_var, font=F["body"], bg=C["card2"], fg=C["text"],
                                       insertbackground=C["text"], relief="flat", highlightthickness=1,
                                       highlightbackground=C["border"], highlightcolor=C["accent"])
            self.note_entry.pack(side="left", fill="x", expand=True, ipady=6, ipadx=6)
            RoundButton(r0, "✕", lambda: self.note_var.set(""), kind="ghost", font=F["btn"], width=38).pack(
                side="left", padx=(6, 0))
            tk.Label(r0, text="sai numa faixa abaixo da imagem nos vídeos lado a lado; pode trocar durante a "
                              "gravação", font=F["small"], fg=C["faint"], bg=C["card"]).pack(side="left", padx=(12, 0))
            self.note_var.trace_add("write", lambda *_: self._on_note())
            r1 = tk.Frame(card, bg=C["card"])
            r1.pack(fill="x", padx=16, pady=(10, 6))
            tk.Label(r1, text="Resolução", font=F["small"], fg=C["muted"], bg=C["card"]).pack(side="left")
            self.mode_seg = Segmented(r1, [(k, m["rotulo"]) for k, m in MODES.items()], self.on_mode, F["btn"])
            self.mode_seg.pack(side="left", padx=(10, 28))
            tk.Label(r1, text="FPS alvo", font=F["small"], fg=C["muted"], bg=C["card"]).pack(side="left")
            self.slider = Slider(r1, 1, 128, 123, self.on_fps, width=260)
            self.slider.pack(side="left", padx=8)
            self.fps_lbl = tk.Label(r1, text="", font=F["title"], fg=C["text"], bg=C["card"], width=4, anchor="w")
            self.fps_lbl.pack(side="left")
            self.pupil_btn = RoundButton(r1, "◎  Medir pupila", self.toggle_pupil, font=F["btn"])
            self.pupil_btn.pack(side="right")
            self.fmt_seg = Segmented(r1, [("mp4", "MP4"), ("avi", "AVI")], self.on_format, F["btn"])
            self.fmt_seg.pack(side="right", padx=(0, 14))
            tk.Label(r1, text="Formato", font=F["small"], fg=C["muted"], bg=C["card"]).pack(side="right", padx=(0, 8))
            self.eff_lbl = tk.Label(r1, text="", font=F["small"], fg=C["muted"], bg=C["card"], anchor="w",
                                    justify="left")
            self.eff_lbl.pack(side="left", padx=(10, 0), fill="x", expand=True)

            tk.Frame(card, bg=C["border"], height=1).pack(fill="x", padx=16, pady=6)

            r2 = tk.Frame(card, bg=C["card"])
            r2.pack(fill="x", padx=16, pady=(6, 14))
            stk = tk.Frame(r2, bg=C["card"])
            stk.pack(side="left")
            self.state_lbl = tk.Label(stk, text="", font=F["hint"], bg=C["card"], fg=C["muted"], anchor="w")
            self.state_lbl.pack(fill="x")
            self.timer_lbl = tk.Label(stk, text="00:00.0", font=F["big"], fg=C["text"], bg=C["card"], anchor="w")
            self.timer_lbl.pack(fill="x")
            tk.Frame(r2, bg=C["card"], width=18).pack(side="left")
            self.count_lbl = tk.Label(r2, text="", font=F["mono"], fg=C["muted"], bg=C["card"], justify="left")
            self.count_lbl.pack(side="left")
            bf = tk.Frame(r2, bg=C["card"])
            bf.pack(side="right")
            # Gravar / Pausar / Continuar ocupam o MESMO lugar (só um aparece
            # por vez, conforme o estado) -- o botão principal fica sempre
            # sob o mesmo ponto da tela.
            slot = tk.Frame(bf, bg=C["card"])
            slot.pack(side="left", padx=4)
            w1 = max(F["btn"].measure(t) + F["hint"].measure(h) + 60
                     for t, h in (("●  Gravar", "R"), ("❚❚  Pausar", "Espaço"), ("▶  Continuar", "Espaço")))
            mk = lambda parent, t, cmd, kind, hint, w=None: RoundButton(
                parent, t, cmd, kind=kind, hint=hint, font=F["btn"], hint_font=F["hint"], height=44, width=w)
            self.b_rec = mk(slot, "●  Gravar", self.start, "danger", "R", w1)
            self.b_pause = mk(slot, "❚❚  Pausar", self.pause, "neutral", "Espaço", w1)
            self.b_resume = mk(slot, "▶  Continuar", self.resume, "primary", "Espaço", w1)
            self.b_save = mk(bf, "✓  Salvar registro", self.save, "success", "S")
            self.b_discard = mk(bf, "Descartar", self.discard, "neutral", "Del")
            self.b_save.pack(side="left", padx=4)
            self.b_discard.pack(side="left", padx=4)
            RoundButton(bf, "Pasta dos exames  ↗", self.app.open_output, kind="ghost", font=F["btn"],
                        height=44).pack(side="left", padx=(4, 0))
            self._slot_btn = None

            self.saved_row = tk.Frame(card, bg=C["card"])
            self.saved_lbl = tk.Label(self.saved_row, text="", font=F["small"], fg=C["ok"], bg=C["card"], anchor="w")
            self.saved_lbl.pack(side="left", fill="x", expand=True)
            RoundButton(self.saved_row, "Abrir pasta", lambda: self.last_saved and open_folder(self.last_saved),
                        font=F["small"], height=30).pack(side="right")

            g = app.cfg["gravacao"]
            self.mode_seg.set(g["modo"])
            self.slider.set_range(1, MODES[g["modo"]]["fps"])
            self.slider.set(g["fps"])
            self.pupil_btn.set_selected(bool(g.get("pupila")))
            self.fmt_seg.set(g.get("formato", "mp4"))
            self._layout_previews()
            self._update_buttons()

        def _layout_previews(self):
            """OD | OE, ou OD | OE | Extra quando há câmera extra atribuída."""
            shown = self.app.rig.cams[EXTRA].index is not None
            if shown == self._extra_shown:
                return
            self._extra_shown = shown
            roles = ROLES if shown else EYES
            for c in range(3):
                self.pv.columnconfigure(c, weight=1 if c < len(roles) else 0, uniform="p" if c < len(roles) else "")
            for k, e in enumerate(roles):
                self.previews[e].grid(row=0, column=k, sticky="nsew",
                                      padx=(0 if k == 0 else 8, 0 if k == len(roles) - 1 else 8))
            if not shown:
                self.previews[EXTRA].grid_remove()

        # -- anotação --------------------------------------------------------
        def _notes_menu(self):
            m = tk.Menu(self, tearoff=0, bg=C["card2"], fg=C["text"], activebackground=C["accent"],
                        activeforeground="#ffffff", font=self.app.fonts["body"], bd=0)
            for t in self.app.cfg.get("anotacoes", []):
                m.add_command(label=t, command=lambda t=t: self._pick_note(t))
            if self.app.cfg.get("anotacoes"):
                m.add_separator()
            m.add_command(label="Editar lista…", command=lambda: self.app.open_prefs("anotacoes"))
            b = self.notes_btn
            m.tk_popup(b.winfo_rootx(), b.winfo_rooty() + b.winfo_height() + 2)

        def _pick_note(self, text):
            self.note_var.set(text)
            self.note_entry.focus_set()
            self.note_entry.icursor("end")

        def _on_note(self):
            text = self.note_var.get().strip()
            if self.rec is not None:
                self.rec.set_note(text)
            self.note_banner.configure(text=text)
            if bool(text) != self._banner_shown:
                self._banner_shown = bool(text)
                if text:
                    self.note_banner.grid(row=1, column=0, columnspan=3, sticky="ew", pady=(8, 0))
                else:
                    self.note_banner.grid_remove()

        # -- pupila ----------------------------------------------------------
        def toggle_pupil(self):
            if self.rec and self.rec.active_registro:
                return
            g = self.app.cfg["gravacao"]
            g["pupila"] = not g.get("pupila")
            self.pupil_btn.set_selected(g["pupila"])
            self.app.save_cfg()
            self._sync_monitors()

        def _sync_monitors(self, on: bool | None = None):
            """Ao vivo só para mostrar a marcação: 15 Hz poupa CPU para a
            gravação. A medida de todos os quadros é feita ao salvar."""
            if on is None:
                on = bool(self.app.cfg["gravacao"].get("pupila")) and self.app.current == "rec"
            for e in EYES:
                cam = self.app.rig.cams[e]
                m = self.monitors.get(e)
                if m is not None and (not on or m.cam is not cam):
                    m.stop()
                    self.monitors.pop(e)
                if on and e not in self.monitors:
                    self.monitors[e] = PupilMonitor(cam, max_hz=15)

        def on_hide(self):
            self._sync_monitors(False)

        # -- configuração ----------------------------------------------------
        def on_mode(self, k):
            if self.rec and self.rec.active_registro:
                return
            self.mode_seg.set(k)
            g = self.app.cfg["gravacao"]
            g["modo"] = k
            self.slider.set_range(1, MODES[k]["fps"])
            g["fps"] = self.slider.value
            self.app.save_cfg()
            self.app.rig.set_mode(k)

        def on_format(self, k):
            if self.rec and self.rec.active_registro:
                return
            self.fmt_seg.set(k)
            self.app.cfg["gravacao"]["formato"] = k
            self.app.save_cfg()

        def on_fps(self, v):
            self.app.cfg["gravacao"]["fps"] = v
            if self._save_job:
                self.after_cancel(self._save_job)
            self._save_job = self.after(600, self.app.save_cfg)

        def on_show(self):
            self.app.rig.set_mode(self.app.cfg["gravacao"]["modo"])
            self._sync_monitors(bool(self.app.cfg["gravacao"].get("pupila")))

        def can_leave(self):
            if self.rec and self.rec.active_registro:
                return False, "Salve ou descarte o registro antes de sair da Gravação."
            return True, ""

        # -- ações ----------------------------------------------------------
        def start(self):
            if self.rec and self.rec.active_registro:
                return
            rig = self.app.rig
            if rig.busy:
                self.app.toast.show("As câmeras ainda estão sendo configuradas…", "warn")
                return
            live = [e for e in EYES if rig.cams[e].ok]
            if not live:
                self.app.toast.show("Nenhuma câmera com imagem.", "erro")
                return
            if len(live) == 1:
                self.app.toast.show(f"Gravando só o {live[0]} — a outra câmera está sem imagem.", "warn", 5000)
            elif rig.cams[EXTRA].index is not None and not rig.cams[EXTRA].ok:
                self.app.toast.show("Câmera extra sem imagem — gravando só os olhos.", "warn", 5000)
            self.rec = Recorder(rig, Path(self.app.cfg["saida"]), self.app.patient_raw(),
                                self.slider.value, rig.mode_key, pupil=bool(self.app.cfg["gravacao"].get("pupila")),
                                video_format=self.app.cfg["gravacao"].get("formato", "mp4"),
                                note=self.note_var.get())
            try:
                self.rec.start()
            except Exception as ex:
                self.app.toast.show(f"Não foi possível iniciar: {ex}", "erro", 8000)
                self.rec = None
            self._update_buttons()

        def pause(self):
            if self.rec and self.rec.state == "rec":
                self.rec.pause()
                self._update_buttons()

        def resume(self):
            if self.rec and self.rec.state == "paused":
                self.rec.resume()
                self._update_buttons()

        def save(self):
            if self.rec and self.rec.state in ("rec", "paused"):
                self.rec.pause()
                if self.rec.frames("OD") + self.rec.frames("OE") == 0:
                    self.rec.discard()
                    self.app.toast.show("Nada foi gravado — registro descartado.", "warn")
                    self._update_buttons()
                    return
                self.rec.save_async()
                self._update_buttons()

        def discard(self):
            if not (self.rec and self.rec.state in ("rec", "paused")):
                return
            was_rec = self.rec.state == "rec"
            self.rec.pause()
            if messagebox.askyesno("Descartar registro",
                                   f"Apagar o registro atual ({fmt_time(self.rec.elapsed())})?\n"
                                   "Isso não pode ser desfeito."):
                self.rec.discard()
                self.app.toast.show("Registro descartado.", "info")
            elif was_rec:
                self.rec.resume()
            self._update_buttons()

        def on_key(self, key):
            k = key.lower()
            st = self.rec.state if self.rec else "idle"
            if k == "r" and st not in ("rec", "paused", "saving"):
                self.start()
            elif k == "space" and st in ("rec", "paused"):
                self.pause() if st == "rec" else self.resume()
            elif k == "s" and st in ("rec", "paused"):
                self.save()
            elif k in ("delete",) and st in ("rec", "paused"):
                self.discard()
            else:
                return False
            return True

        # -- estado ---------------------------------------------------------
        def _update_buttons(self):
            st = self.rec.state if self.rec else "idle"
            active = st in ("rec", "paused")
            want = {"rec": self.b_pause, "paused": self.b_resume}.get(st, self.b_rec)
            if want is not self._slot_btn:
                if self._slot_btn is not None:
                    self._slot_btn.pack_forget()
                want.pack()
                self._slot_btn = want
            self.b_rec.set_enabled(st not in ("rec", "paused", "saving", "stopping"))
            self.b_pause.set_enabled(st == "rec")
            self.b_resume.set_enabled(st == "paused")
            self.b_save.set_enabled(active)
            self.b_discard.set_enabled(active)
            self.mode_seg.set_enabled(not active and st != "saving")
            self.slider.set_enabled(not active and st != "saving")
            self.pupil_btn.set_enabled(not active and st != "saving")
            self.fmt_seg.set_enabled(not active and st != "saving")

        def tick(self):
            rig, rec = self.app.rig, self.rec
            st = rec.state if rec else "idle"
            self._layout_previews()
            if self.monitors:
                self._sync_monitors()          # OD/OE trocados ou câmera reaberta
            for eye in (ROLES if self._extra_shown else EYES):
                fr, info, msg = self.cam_view(eye)
                p = self.previews[eye]
                m = self.monitors.get(eye)
                if m is not None and fr is not None:
                    lt = m.latest
                    if lt is not None and fr.t - lt[0].t < 0.3:      # quadro e medida do mesmo instante
                        fr, rd = lt
                        info = f"{rig.cams[eye].fps:4.0f} fps · pupila " + (f"{rd.mm:.1f} mm" if rd else "--")
                        p.show(fr, info, msg, pupil=rd)
                    else:
                        p.show(fr, info, msg)
                else:
                    p.show(fr, info, msg)
                if st == "rec":
                    p.set_highlight(C["rec"])
                    p.set_badge("●  REC", C["rec"] if int(time.monotonic() * 2) % 2 == 0 else "#a8323d")
                elif st == "paused":
                    p.set_highlight(C["warn"])
                    p.set_badge("❚❚  PAUSADO", "#a36d12")
                else:
                    p.set_highlight()
                    p.set_badge()

            target = self.slider.value
            self.fps_lbl.configure(text=str(target))
            cams = {e: rig.cams[e].fps for e in EYES}
            live = [v for v in cams.values() if v > 1]
            if live:
                eff = min(target, min(live))
                ext = f" · extra {rig.cams[EXTRA].fps:.1f}" if self._extra_shown else ""
                self.eff_lbl.configure(text=f"câmeras: OD {cams['OD']:.1f} · OE {cams['OE']:.1f}{ext} fps\n"
                                            f"grava ≈ {eff:.0f} fps")
            else:
                self.eff_lbl.configure(text="câmeras sem imagem")

            labels = {"idle": ("PRONTO", C["muted"]), "rec": ("● GRAVANDO", C["rec"]),
                      "paused": ("❚❚ PAUSADO", C["warn"]), "saving": ("SALVANDO", C["accent"]),
                      "stopping": ("SALVANDO", C["accent"]), "saved": ("SALVO", C["ok"]),
                      "discarded": ("PRONTO", C["muted"]), "error": ("ERRO", C["rec"])}
            text, col = labels.get(st, ("", C["muted"]))
            self.state_lbl.configure(text=text, fg=col)
            if rec and st in ("rec", "paused"):
                self.timer_lbl.configure(text=fmt_time(rec.elapsed()))
                el = max(rec.elapsed(), 1e-3)
                seg = f"  ·  trecho {rec.segment}" if rec.segment > 1 else ""
                drop = f"  ·  {rec.dropped()} perdidos" if rec.dropped() else ""
                lines = [f"OD {rec.frames('OD'):>6} q · {rec.frames('OD') / el:5.1f} fps{seg}",
                         f"OE {rec.frames('OE'):>6} q · {rec.frames('OE') / el:5.1f} fps{drop}"]
                if EXTRA in rec.roles:
                    lines.append(f"Ex {rec.frames(EXTRA):>6} q · {rec.frames(EXTRA) / el:5.1f} fps")
                self.count_lbl.configure(text="\n".join(lines))
            elif rec and st in ("saving", "stopping"):
                self.count_lbl.configure(text=f"salvando… {int(rec.progress * 100)}%")
            elif st in ("idle", "discarded"):
                self.timer_lbl.configure(text="00:00.0")
                self.count_lbl.configure(text="")

            if rec and st == "saved" and rec.saved_path != self.last_saved:
                self.last_saved = rec.saved_path
                s = rec.summary["olhos"]
                x = rec.summary.get("camera_extra")
                extra = f" · extra {x['quadros']} a {x['fps_efetivo']:.1f} fps" if x else ""
                pup = " · pupila medida" if rec.pupil else ""
                if rec.summary.get("camera_lenta"):
                    pup += f" · câmera lenta 1/{SLOW_FACTOR}"
                pup += f" · {rec.video_format.upper()}"
                if rec.summary.get("aviso_mp4"):
                    pup += " (alguns ficaram em AVI)"
                self.saved_lbl.configure(
                    text=f"✓ Salvo em {rec.saved_path.name}   ·   OD {s['OD']['quadros']} quadros a "
                         f"{s['OD']['fps_efetivo']:.1f} fps · OE {s['OE']['quadros']} a {s['OE']['fps_efetivo']:.1f} fps"
                         f"{extra}{pup}")
                self.saved_row.pack(fill="x", padx=16, pady=(0, 12))
                self.app.toast.show("Registro salvo.", "ok")
                self.count_lbl.configure(text="")
                self._update_buttons()
            if rec and st == "error" and not getattr(rec, "_reported", False):
                rec._reported = True
                self.app.toast.show(f"Erro ao salvar: {rec.error}. Os arquivos ficaram em {rec.tmp}", "erro", 12000)
                self._update_buttons()
            if rec and st in ("saving", "stopping"):
                self._update_buttons()

    class PupilScreen(Screen):
        """Pupilometria, três modos: "luz" (resposta à luz: maior e menor
        pupila de cada olho), "dpar" (lanterna alternada em penumbra: pupila
        com a maior e a menor luz em cada olho, com a luz de cada câmera) e
        "led" (estimulador LED do headset: "prontidão" espera o código de
        flashes de um dos protocolos marcados, registra a prova e salva
        sozinho; continua armada para a próxima).
        Mede os dois olhos ao vivo; durante a avaliação guarda os extremos
        com a foto (trocada sempre que é superada) e salva a página."""

        EYE_COLORS = {"OD": "#4c8dff", "OE": "#f59e4b"}
        TW, TH = 132, 88               # miniaturas dos extremos
        GUIDE = {
            "luz": "Paciente olhando para longe, à frente. Inicie a avaliação e varie a luz (apague a sala, acenda "
                   "a lanterna em cada olho). O programa guarda o MAIOR e o MENOR diâmetro de cada olho, com a "
                   "foto; um novo recorde substitui o anterior.",
            "dpar": "Sala em PENUMBRA, paciente olhando para longe. Use uma lanterna de foco estreito: ilumine um "
                    "olho por ~3 s e passe rápido para o outro, 3–4 vezes, sempre à mesma distância e no mesmo "
                    "ângulo. O programa mede a luz em cada olho e guarda a pupila de cada olho com a luz em OD, "
                    "com a luz em OE e com a menor luz.",
            "led": "Estimulador LED no headset. Marque os protocolos aceitos e clique em PRONTIDÃO; depois aperte o "
                   "botão do estimulador. Ao ver o código de flashes (2, 3 ou 4) o programa registra a prova: no fim "
                   "de cada etapa, pupila e luz dos dois olhos com a foto. Cada prova é salva sozinha.",
        }

        def __init__(self, parent, app):
            super().__init__(parent, app)
            F = app.fonts
            # cores do gráfico derivadas do tema (no escuro dão as originais)
            self.LIGHT_COLORS = {e: mix(c, C["card"], 0.5) for e, c in self.EYE_COLORS.items()}
            self.LED_BAND = {"OD": mix("#4c8dff", C["card"], 0.88), "OE": mix("#f59e4b", C["card"], 0.86),
                             "ambos": mix("#9b6cff", C["card"], 0.86), "escuro": C["card"]}
            self.exam: PupilExam | None = None
            self.mode = "luz"
            self.monitors: dict = {}
            self.saving = 0                    # gravações em andamento (no LED pode haver mais de uma)
            self.folder: Path | None = None
            self._shown_changed = -1
            self._thumb_photos: dict = {}
            self._chart_of = None
            self._n = 0
            self.led_sel = set(LED_ORDER)      # protocolos aceitos no modo LED
            self.led_ignore = False            # ignorar aborto (degrau de luz não visto: usa o tempo previsto)
            self.light_l: dict = {}            # olho -> (câmera, listener de luz)
            self.last_snap = None              # última prova LED (mostrada enquanto armado)

            guide = tk.Frame(self, bg=C["card"])
            guide.pack(fill="x", padx=20, pady=(16, 12))
            txt = tk.Frame(guide, bg=C["card"])
            txt.pack(side="left", fill="both", expand=True, padx=16, pady=12)
            head = tk.Frame(txt, bg=C["card"])
            head.pack(fill="x")
            self.title_lbl = tk.Label(head, text=PUPIL_TITLES["luz"], font=F["h1"], fg=C["text"], bg=C["card"],
                                      anchor="w")
            self.title_lbl.pack(side="left")
            self.mode_sel = Segmented(head, [("luz", "Resposta à luz"), ("dpar", "DPAR"), ("led", "LED")],
                                      self.set_mode, F["small"], height=28)
            self.mode_sel.pack(side="left", padx=(16, 0))
            self.mode_sel.set("luz")
            self.guide_lbl = tk.Label(txt, text=self.GUIDE["luz"], font=F["small"], fg=C["muted"], bg=C["card"],
                                      anchor="w", justify="left", wraplength=720)
            self.guide_lbl.pack(fill="x", pady=(4, 0))
            self.led_row = tk.Frame(txt, bg=C["card"])
            tk.Label(self.led_row, text="Protocolos aceitos:", font=F["small"], fg=C["muted"], bg=C["card"]).pack(
                side="left")
            self.led_btns = {}
            for n in LED_ORDER:
                b = RoundButton(self.led_row, LED_PROTOCOLS[n]["curto"], lambda n=n: self.toggle_led(n), kind="ghost",
                                font=F["small"], height=26)
                b.pack(side="left", padx=(6, 0))
                b.set_selected(True)
                self.led_btns[n] = b
            self.led_ign_btn = RoundButton(self.led_row, "Ignorar aborto (autoexposição)", self.toggle_ignore,
                                           kind="ghost", font=F["small"], height=26)
            self.led_ign_btn.pack(side="left", padx=(18, 0))
            stk = tk.Frame(guide, bg=C["card"])
            stk.pack(side="left", padx=12)
            self.state_lbl = tk.Label(stk, text="", font=F["hint"], bg=C["card"], fg=C["muted"], anchor="w")
            self.state_lbl.pack(fill="x")
            self.timer_lbl = tk.Label(stk, text="00:00.0", font=F["big"], fg=C["text"], bg=C["card"], anchor="w")
            self.timer_lbl.pack(fill="x")
            bf = tk.Frame(guide, bg=C["card"])
            bf.pack(side="right", padx=16)
            w1 = max(F["btn"].measure(t) + F["hint"].measure("Espaço") + 60
                     for t in ("▶  Iniciar avaliação", "■  Encerrar e salvar", "◉  Prontidão", "■  Desarmar"))
            self.b_start = RoundButton(bf, "▶  Iniciar avaliação", self.start, kind="primary", hint="Espaço",
                                       font=F["btn"], hint_font=F["hint"], height=44, width=w1)
            self.b_stop = RoundButton(bf, "■  Encerrar e salvar", self.stop, kind="success", hint="Espaço",
                                      font=F["btn"], hint_font=F["hint"], height=44, width=w1)
            self.b_reset = RoundButton(bf, "Zerar", self.reset, kind="ghost", font=F["btn"], height=44)
            self.b_start.pack(side="left", padx=4)
            self.b_reset.pack(side="left", padx=4)
            RoundButton(bf, "Pasta dos exames  ↗", self.app.open_output, kind="ghost", font=F["btn"],
                        height=44).pack(side="right", padx=(4, 0))
            self._slot_btn = self.b_start

            row = tk.Frame(self, bg=C["bg"])
            row.pack(fill="both", expand=True, padx=20)
            row.columnconfigure(0, weight=1, uniform="p")
            row.columnconfigure(1, weight=1, uniform="p")
            row.rowconfigure(0, weight=1)
            self.previews, self.now_lbl, self.now_sub, self.thumbs, self.thumb_boxes = {}, {}, {}, {}, {}
            for k, eye in enumerate(EYES):
                col = tk.Frame(row, bg=C["bg"])
                col.grid(row=0, column=k, sticky="nsew", padx=(0, 8) if k == 0 else (8, 0))
                p = Preview(col, eye, F, min_w=300, min_h=120)
                p.pack(fill="both", expand=True)
                self.previews[eye] = p
                st = tk.Frame(col, bg=C["card"])
                st.pack(fill="x", pady=(8, 0))
                cur = tk.Frame(st, bg=C["card"])
                cur.pack(side="left", fill="y", padx=14, pady=10)
                tk.Label(cur, text="AGORA", font=F["hint"], fg=C["muted"], bg=C["card"], anchor="w").pack(fill="x")
                self.now_lbl[eye] = tk.Label(cur, text="--", font=F["big"], fg=self.EYE_COLORS[eye], bg=C["card"],
                                             anchor="w", width=7)
                self.now_lbl[eye].pack(fill="x")
                self.now_sub[eye] = tk.Label(cur, text="", font=F["small"], fg=C["muted"], bg=C["card"], anchor="w",
                                             justify="left")
                self.now_sub[eye].pack(fill="x")
                for k in (2, 1, 0):        # 3ª só no DPAR (menor luz)
                    box = tk.Frame(st, bg=C["card"])
                    box.pack(side="right", padx=(0, 10), pady=10)
                    cv = tk.Canvas(box, width=self.TW, height=self.TH, bg=C["video"], highlightthickness=0)
                    cv.pack()
                    lbl = tk.Label(box, text="", font=F["small"], fg=C["text"], bg=C["card"])
                    lbl.pack(pady=(4, 0))
                    self.thumbs[(eye, k)] = (cv, lbl)
                    self.thumb_boxes[(eye, k)] = box
                self.thumb_boxes[(eye, 2)].pack_forget()

            self.chart = tk.Canvas(self, height=116, bg=C["card"], highlightthickness=0)
            self.chart.pack(fill="x", padx=20, pady=(10, 0))
            self.saved_row = tk.Frame(self, bg=C["bg"])
            self.saved_row.pack(fill="x", padx=20, pady=(8, 12))
            self.saved_lbl = tk.Label(self.saved_row, text="", font=F["small"], fg=C["ok"], bg=C["bg"], anchor="w")
            self.saved_lbl.pack(side="left", fill="x", expand=True)
            self.open_btn = RoundButton(self.saved_row, "Abrir pasta", lambda: self.folder and open_folder(self.folder),
                                        font=F["small"], height=30)
            self._update_buttons()

        # -- monitores --------------------------------------------------------
        def _on_reading(self, eye, fr, rd):
            ex = self.exam
            if ex is not None and ex.t_end is None:
                ex.add(eye, fr, rd)

        def _on_light(self, eye, fr):
            ex = self.exam
            if isinstance(ex, LedExam) and ex.t_end is None:
                ex.add_light(eye, fr)

        def _sync_monitors(self, on: bool):
            for e in EYES:
                cam = self.app.rig.cams[e]
                m = self.monitors.get(e)
                if m is not None and (not on or m.cam is not cam):
                    m.stop()
                    self.monitors.pop(e)
                if on and e not in self.monitors:
                    self.monitors[e] = PupilMonitor(cam, 30, on_reading=lambda fr, rd, e=e: self._on_reading(e, fr, rd))
                # luz de TODOS os quadros (modo LED: os flashes do código duram 100 ms)
                ll = self.light_l.get(e)
                if ll is not None and (not on or ll[0] is not cam):
                    try:
                        ll[0].listeners.remove(ll[1])
                    except ValueError:
                        pass
                    self.light_l.pop(e)
                if on and e not in self.light_l:
                    fn = lambda fr, e=e: self._on_light(e, fr)
                    cam.listeners.append(fn)
                    self.light_l[e] = (cam, fn)

        def on_show(self):
            self.app.rig.set_mode(PUPIL_MODE)
            self._sync_monitors(True)

        def on_hide(self):
            self._sync_monitors(False)

        def can_leave(self):
            if isinstance(self.exam, LedExam) and self.exam.t_end is None:
                return False, "Desarme a prontidão (LED) antes de sair."
            if self.exam is not None and self.exam.t_end is None:
                return False, "Encerre a avaliação da pupila antes de sair."
            if self.saving:
                return False, "Aguarde terminar de salvar…"
            return True, ""

        def on_key(self, key):
            if key == "space":
                if self.exam is not None and self.exam.t_end is None:
                    self.stop()
                else:
                    self.start()
                return True
            if self.app.args.simular and self.mode == "led" and key in ("1", "2", "3", "4"):
                # simulação: aperta o "botão do estimulador" (1 = toque isolado, não dispara)
                SimCapture.led_par = {e: (self.app.rig.cams[e].index or 0) % 2 for e in EYES}
                SimCapture.led = (time.monotonic(), int(key))
                self.app.toast.show(f"Simulação: estimulador com {key} flash(es).", "info")
                return True
            return False

        # -- ações ------------------------------------------------------------
        def set_mode(self, mode):
            if self.saving or (self.exam is not None and self.exam.t_end is None):
                self.mode_sel.set(self.mode)
                return
            self.mode = mode
            self.mode_sel.set(mode)
            self.title_lbl.configure(text=PUPIL_TITLES[mode])
            self.guide_lbl.configure(text=self.GUIDE[mode])
            for e in EYES:
                if mode in ("dpar", "led"):
                    if not self.thumb_boxes[(e, 2)].winfo_ismapped():
                        self.thumb_boxes[(e, 2)].pack(side="right", padx=(0, 10), pady=10,
                                                      before=self.thumb_boxes[(e, 1)])
                else:
                    self.thumb_boxes[(e, 2)].pack_forget()
            if mode == "led":
                self.led_row.pack(fill="x", pady=(8, 0))
            else:
                self.led_row.pack_forget()
            led = mode == "led"
            self.b_start.set_text("◉  Prontidão" if led else "▶  Iniciar avaliação")
            self.b_stop.set_text("■  Desarmar" if led else "■  Encerrar e salvar")
            SimCapture.lantern = not led
            self.last_snap = None
            self.reset()
            self.saved_lbl.configure(text="")
            self.open_btn.pack_forget()
            if mode == "dpar":
                self.app.toast.show("DPAR: apague as luzes da sala e use uma lanterna de foco estreito.", "info", 5000)

        def toggle_ignore(self):
            if self.exam is not None and self.exam.t_end is None:
                return
            self.led_ignore = not self.led_ignore
            self.led_ign_btn.set_selected(self.led_ignore)
            if self.led_ignore:
                self.app.toast("Aborto ignorado: troca de etapa não vista usa o tempo previsto; o botão do "
                               "estimulador não interrompe o registro (use Desarmar).", "info", 7000)

        def toggle_led(self, n):
            if self.exam is not None and self.exam.t_end is None:
                return
            self.led_sel ^= {n}
            self.led_btns[n].set_selected(n in self.led_sel)

        def start(self):
            if self.saving or (self.exam is not None and self.exam.t_end is None):
                return
            if self.app.rig.busy:
                self.app.toast.show("As câmeras ainda estão sendo configuradas…", "warn")
                return
            if not any(self.app.rig.cams[e].ok for e in EYES):
                self.app.toast.show("Nenhuma câmera com imagem.", "erro")
                return
            if self.mode == "led":
                if not all(self.app.rig.cams[e].ok for e in EYES):
                    self.app.toast.show("O modo LED precisa das DUAS câmeras (o código é visto nos dois olhos).",
                                        "erro", 6000)
                    return
                if not self.led_sel:
                    self.app.toast.show("Marque pelo menos um protocolo.", "warn")
                    return
                self.exam = LedExam(self.led_sel, self.led_ignore)
                self.last_snap = None
                self.saved_lbl.configure(text="")
                self.open_btn.pack_forget()
                self._shown_changed = -1
                self._update_buttons()
                names = ", ".join(LED_PROTOCOLS[n]["curto"] for n in LED_ORDER if n in self.led_sel)
                self.app.toast.show(f"Prontidão: aguardando o código do estimulador ({names}).", "info", 5000)
                return
            self.exam = PupilExam(self.mode)
            self.folder = None
            self._shown_changed = -1
            self.saved_lbl.configure(text="")
            self.open_btn.pack_forget()
            self._update_buttons()

        def reset(self):
            if self.saving:
                return
            self.exam = None
            self.last_snap = None
            self._shown_changed = -1
            self._update_buttons()

        def _led_disarm(self):
            ex = self.exam
            was = ex.state in ("basal", "protocolo", "fim")
            ex.stop()
            if was:
                self._led_trial_end(ex, rearm=False)
            else:
                self.exam = None if self.last_snap is None else ex
                self.app.toast.show("Prontidão desarmada.", "info")
            self._update_buttons()

        def _led_trial_end(self, ex, rearm=True):
            """Fim de uma prova LED: salva (se o protocolo começou) e rearma."""
            snap = ex.snapshot()
            if rearm:
                self.exam = LedExam(self.led_sel, self.led_ignore)
            if not ex.valid:
                self.app.toast.show("Código recebido, mas o protocolo não começou (" + (snap["abortado"] or "?") +
                                    "). Nada foi salvo.", "warn", 8000)
                return
            self.last_snap = snap
            self._shown_changed = -1
            prot = LED_PROTOCOLS[snap["protocolo"]]
            self._save(snap, f"led_{prot['key']}", save_led_exam)

        def stop(self):
            ex = self.exam
            if isinstance(ex, LedExam):
                if ex.t_end is None:
                    self._led_disarm()
                return
            if ex is None or ex.t_end is not None or self.saving:
                return
            ex.finish()
            snap = ex.snapshot()
            if not any(snap["series"].values()):
                self.app.toast.show("Nenhuma medida de pupila — nada foi salvo. Confira foco, luz IR e recorte.",
                                    "warn", 6000)
                self._update_buttons()
                return
            self._save(snap, "dpar" if ex.mode == "dpar" else "pupila", save_pupil_exam)

        def _save(self, snap, suffix, saver):
            app, rig, now = self.app, self.app.rig, datetime.now()
            self.folder = Path(app.cfg["saida"]).expanduser() / \
                f"{now:%Y-%m-%d_%H%M%S}_{safe_name(app.patient_raw())}_{suffix}"
            info = {
                "paciente": app.patient_raw(),
                "data": now.strftime("%d/%m/%Y %H:%M"),
                "tecnico": [f"{e}: {rig.label_for(rig.cams[e].index)}" + (", recortado" if rig.cams[e].roi else "")
                            for e in EYES] + [f"Modo: {MODES[PUPIL_MODE]['rotulo']}",
                                              f"Duração: {fmt_time(snap['duracao'])}"],
                "cameras": {e: {"camera": rig.label_for(rig.cams[e].index), "rotacao": rig.cams[e].rotation,
                                "espelhado": rig.cams[e].flip,
                                "recorte_fracao_xywh": rig.cams[e].roi} for e in EYES},
            }
            folder = self.folder
            self.saving += 1
            self._update_buttons()
            self.app.toast.show("Salvando a avaliação da pupila…", "info", 2000)

            def work():
                try:
                    saver(folder, snap, info)
                    self.after(0, lambda: self._saved(folder, snap))
                except Exception as ex_:
                    msg = f"{type(ex_).__name__}: {ex_}"
                    self.after(0, lambda: self._save_failed(msg))
            threading.Thread(target=work, daemon=True).start()

        def _saved(self, folder, snap):
            self.saving -= 1
            self.folder = folder
            led = snap.get("mode") == "led"
            files = ("etapas.csv · cenarios.csv · linha_do_tempo.csv" if led else "pupila.csv · luz.csv")
            self.saved_lbl.configure(text=f"✓ Salvo em {folder.name}   ·   resultado.png · .pdf · {files} · imagens/")
            self.open_btn.pack(side="right")
            self._update_buttons()
            if led:
                prot = LED_PROTOCOLS[snap["protocolo"]]["nome"]
                if snap.get("abortado"):
                    self.app.toast.show(f"{prot}: prova INCOMPLETA salva ({snap['abortado']}).", "warn", 9000)
                else:
                    self.app.toast.show(f"{prot}: prova salva. Prontidão continua armada.", "ok", 6000)
            elif snap.get("mode") == "dpar":
                self.app.toast.show("DPAR salvo. " + dpar_summary(snap)["texto"], "ok", 8000)
            else:
                self.app.toast.show("Avaliação da pupila salva.", "ok")

        def _save_failed(self, msg):
            self.saving -= 1
            self._update_buttons()
            self.app.toast.show(f"Erro ao salvar: {msg}", "erro", 8000)

        # -- tela -------------------------------------------------------------
        def _update_buttons(self):
            running = self.exam is not None and self.exam.t_end is None
            want = self.b_stop if running else self.b_start
            if want is not self._slot_btn:
                self._slot_btn.pack_forget()
                want.pack(side="left", padx=4, before=self.b_reset)
                self._slot_btn = want
            led = isinstance(self.exam, LedExam)
            self.b_start.set_enabled(not running and not self.saving)
            self.b_stop.set_enabled(running and (led or not self.saving))
            self.b_reset.set_enabled(self.exam is not None and not running and not self.saving)
            self.mode_sel.set_enabled(not running and not self.saving)

        def _thumb(self, key, r):
            cv, _ = self.thumbs[key]
            cv.delete("all")
            if r is None:
                cv.create_text(self.TW / 2, self.TH / 2, text="—", fill=C["faint"], font=self.app.fonts["body"])
                return
            img = draw_pupil(r["frame"].img.copy(), r["reading"], label=False)
            h, w = img.shape[:2]
            s = min(self.TW / w, self.TH / h)
            small = cv2.resize(img, (max(1, int(w * s)), max(1, int(h * s))), interpolation=cv2.INTER_AREA)
            ph = ImageTk.PhotoImage(Image.fromarray(cv2.cvtColor(small, cv2.COLOR_BGR2RGB)))
            self._thumb_photos[key] = ph
            cv.create_image(self.TW / 2, self.TH / 2, image=ph)

        LED_SHORT = {"OD": "luz OD", "OE": "luz OE", "ambos": "ambos", "escuro": "escuro"}

        def _draw_thumbs_led(self, snap):
            """Modo LED: os registros das três últimas etapas (a mais nova à direita)."""
            steps = {p["k"]: p for p in snap["etapas"]} if snap else {}
            ks = sorted(snap["registros"])[-3:] if snap else []
            for eye in EYES:
                for k in range(3):
                    _, lbl = self.thumbs[(eye, k)]
                    j = k - (3 - len(ks))
                    if j < 0:
                        self._thumb((eye, k), None)
                        lbl.configure(text="registro: --")
                        continue
                    reg = snap["registros"][ks[j]]
                    r = reg.get(eye)
                    self._thumb((eye, k), r)
                    name = "basal" if ks[j] == 0 else self.LED_SHORT[steps[ks[j]]["cenario"]]
                    lbl.configure(text=f"{ks[j]}·{name}: " + ("--" if r is None else f"{r['mm']:.1f} mm"))

        def _draw_thumbs(self, snap):
            if self.mode == "led":
                self._draw_thumbs_led(snap)
                return
            kinds = PUPIL_KINDS[self.mode]
            for (eye, k), (cv, lbl) in self.thumbs.items():
                if k >= len(kinds):
                    continue
                kind, title, _ = kinds[k]
                r = snap["extremes"][eye].get(kind) if snap else None
                cv.delete("all")
                if r is None:
                    cv.create_text(self.TW / 2, self.TH / 2, text="—", fill=C["faint"], font=self.app.fonts["body"])
                    lbl.configure(text=f"{title}: --")
                    continue
                img = draw_pupil(r["frame"].img.copy(), r["reading"], label=False)
                h, w = img.shape[:2]
                s = min(self.TW / w, self.TH / h)
                small = cv2.resize(img, (max(1, int(w * s)), max(1, int(h * s))), interpolation=cv2.INTER_AREA)
                ph = ImageTk.PhotoImage(Image.fromarray(cv2.cvtColor(small, cv2.COLOR_BGR2RGB)))
                self._thumb_photos[(eye, k)] = ph
                cv.create_image(self.TW / 2, self.TH / 2, image=ph)
                extra = "" if self.mode == "dpar" else f" · {r['t']:.1f} s"
                lbl.configure(text=f"{title}: {r['mm']:.1f} mm{extra}")

        def _draw_chart(self, snap):
            cv = self.chart
            cv.delete("all")
            W, H = max(10, cv.winfo_width()), max(10, cv.winfo_height())
            f = self.app.fonts["small"]
            series = snap["series"] if snap else {}
            light = snap.get("light", {}) if snap else {}
            led = bool(snap) and snap.get("mode") == "led"
            dpar = bool(snap) and snap.get("mode") in ("dpar", "led")      # com as linhas de luz
            vals = [v[1] for e in EYES for v in series.get(e, []) if v[6]]
            if not vals:
                cv.create_text(W / 2, H / 2, fill=C["faint"], font=f,
                               text="o gráfico do diâmetro aparece durante a avaliação (com ~0,5 s de atraso)"
                               + (" · luz de cada olho em traço escuro" if self.mode in ("dpar", "led") else ""))
                return
            lo, hi = math.floor(min(vals) - 0.3), math.ceil(max(vals) + 0.3)
            T0, T = 0.0, max(10.0, snap["duracao"])
            if led:            # tempo do protocolo: código e basal negativos; escala até o fim previsto
                ts = [p[0] for e in EYES for p in series.get(e, [])] + [t for e in EYES for t, _ in light.get(e, [])]
                T0 = min(ts)
                T = max(max(ts), sum(p["dur"] for p in snap["etapas"][1:]) if snap["etapas"] else 0.0, T0 + 5)
            x0, x1, y0, y1 = 56, W - (44 if dpar else 16), 12, H - 22
            X = lambda t: x0 + (x1 - x0) * (t - T0) / (T - T0)
            Y = lambda v: y1 - (y1 - y0) * (min(hi, max(lo, v)) - lo) / max(1e-6, hi - lo)
            YL = lambda v: y1 - (y1 - y0) * v / 100.0
            step = 1 if hi - lo <= 6 else 2
            t_last = max((t for e in EYES for t, _ in light.get(e, [])[-1:]), default=T)
            for p in snap.get("etapas", []):
                if p.get("ini") is not None:
                    fim = p["fim"] if p.get("fim") is not None else t_last
                    cv.create_rectangle(X(p["ini"]), y0, X(fim), y1, outline="",
                                        fill=self.LED_BAND[p["cenario"]] if p["valida"] or p.get("fim") is None
                                        else C["panel"])
            for v in range(int(lo), int(hi) + 1, step):
                cv.create_line(x0, Y(v), x1, Y(v), fill=C["border"])
                cv.create_text(x0 - 8, Y(v), text=f"{v} mm", anchor="e", fill=C["muted"], font=f)
            if dpar:
                for v in (0, 50, 100):
                    cv.create_text(x1 + 6, YL(v), text=f"{v}%", anchor="w", fill=C["muted"], font=f)
            tstep = next(s for s in (1, 2, 5, 10, 15, 30, 60, 120, 300) if (T - T0) / s <= 12)
            for k in range(int(math.ceil(T0 / tstep)) * tstep, int(T) + 1, tstep):
                cv.create_text(X(k), H - 10, text=f"{k} s", fill=C["muted"], font=f)

            def poly(pts, col, width):
                if len(pts) > 400:                     # o gráfico não precisa de todos os pontos
                    pts = pts[:: len(pts) // 400 + 1]
                seg = []
                for i, (t, y) in enumerate(pts):
                    if seg and t - pts[i - 1][0] > 0.6:
                        if len(seg) > 3:
                            cv.create_line(*seg, fill=col, width=width)
                        seg = []
                    seg += [X(t), y]
                if len(seg) > 3:
                    cv.create_line(*seg, fill=col, width=width)

            if dpar:
                for e in EYES:
                    poly([(t, YL(v)) for t, v in light.get(e, [])], self.LIGHT_COLORS[e], 2)
            for e in EYES:
                for p in series.get(e, []):
                    if not p[6]:
                        cx, cy = X(p[0]), Y(p[1])
                        cv.create_oval(cx - 2, cy - 2, cx + 2, cy + 2, fill=C["rec"], outline="")
                poly([(p[0], Y(p[1])) for p in series.get(e, []) if p[6]], self.EYE_COLORS[e], 2)
                marks = list(snap["extremes"][e].values()) + [r.get(e) for r in snap.get("registros", {}).values()]
                for r in marks:
                    if r:
                        cx, cy = X(r["t"]), Y(r["mm"])
                        cv.create_oval(cx - 5, cy - 5, cx + 5, cy + 5, outline=self.EYE_COLORS[e], width=2,
                                       fill=C["card"])
            items = [(e, self.EYE_COLORS[e]) for e in EYES]
            if dpar:
                items += [(f"luz {e}", self.LIGHT_COLORS[e]) for e in EYES]
            lx = x1
            for label, col in reversed(items):
                lx -= f.measure(label) + 34
                cv.create_line(lx, y0 + 6, lx + 18, y0 + 6, fill=col, width=3)
                cv.create_text(lx + 24, y0 + 6, text=label, anchor="w", fill=C["text"], font=f)

        def _led_event(self, ex, kind, val):
            toast = self.app.toast.show
            if kind == "codigo":
                toast(f"Código de {val} flashes: {LED_PROTOCOLS[val]['nome']}. Basal de {LED_BASAL_S:.0f} s no "
                      f"escuro…", "info", 6000)
            elif kind == "ignorado":
                toast(f"Código de {val} flashes ({LED_PROTOCOLS[val]['curto']}) não está marcado: ignorado.", "warn",
                      6000)
            elif kind == "desconhecido":
                toast(f"Sequência de {val} flashes não corresponde a nenhum protocolo: ignorada.", "warn", 6000)
            elif kind == "manual":
                toast(f"LEDs acesos no modo manual ({val:.1f} s): nada foi registrado.", "info", 4000)
            elif kind == "abortado":
                toast(f"Prova interrompida: {val}.", "warn", 8000)
            elif kind == "fim":
                self._led_trial_end(ex)
                self._update_buttons()

        def _tick_led(self):
            ex = self.exam
            if isinstance(ex, LedExam) and ex.t_end is None:
                for kind, val in ex.poll():
                    self._led_event(ex, kind, val)
                ex = self.exam                       # pode ter sido rearmada
            armed = isinstance(ex, LedExam) and ex.t_end is None
            st = ex.status() if armed else None
            trial = st is not None and st["state"] != "armado"
            if trial:
                key, src = (id(ex), ex.changed), ex
            elif self.last_snap is not None:
                key, src = ("ultima", id(self.last_snap)), self.last_snap
            elif armed:
                key, src = ("buffer",), ex
            else:
                key, src = ("nada",), None
            live = src is ex and armed
            if key != self._shown_changed or (live and self._n % 6 == 0):
                snap = src.snapshot() if isinstance(src, LedExam) else src
                if key != self._shown_changed:
                    self._draw_thumbs(snap if snap and snap.get("registros") else None)
                    self._shown_changed = key
                self._draw_chart(snap)
            if trial and st.get("t") is not None:
                self.timer_lbl.configure(text=fmt_time(st["t"]))
            elif not trial:
                self.timer_lbl.configure(text="--:--.-" if armed else "00:00.0")
            if trial:
                n = LED_PROTOCOLS[st["n"]]["curto"]
                if st["state"] == "basal":
                    text, col = f"● BASAL (escuro) · {n}", C["warn"]
                elif st["state"] == "protocolo":
                    k, tot, name = st["etapa"]
                    text, col = f"● ETAPA {k}/{tot} · {name}", C["rec"]
                else:
                    text, col = "● FINALIZANDO", C["rec"]
            elif armed:
                if st["manual"]:
                    text, col = "◉ ARMADO · LEDs acesos (manual)", C["warn"]
                elif st["pulsos"]:
                    text, col = f"◉ ARMADO · código: {st['pulsos']} flash(es)…", C["warn"]
                else:
                    text, col = "◉ ARMADO · aguardando o código", C["ok"]
            elif self.saving:
                text, col = "SALVANDO", C["accent"]
            else:
                text, col = "DESARMADO", C["muted"]
            if self.saving and armed:
                text += " · salvando"
            self.state_lbl.configure(text=text, fg=col)

        def tick(self):
            self._n += 1
            if self.monitors:
                self._sync_monitors(True)
            for eye in EYES:
                fr, info, msg = self.cam_view(eye)
                m = self.monitors.get(eye)
                lt = m.latest if m else None
                rd = None
                if fr is not None and lt is not None and fr.t - lt[0].t < 0.5:
                    fr, rd = lt[0], lt[1]
                    self.previews[eye].show(fr, info, msg, pupil=rd)
                else:
                    self.previews[eye].show(fr, info, msg)
                if rd is not None:
                    self.now_lbl[eye].configure(text=f"{rd.mm:.1f} mm")
                    extra = f" · luz {frame_light(fr.img):.0f}%" if self.mode == "dpar" else ""
                    self.now_sub[eye].configure(text=f"P/I {rd.ratio:.2f} · íris {2 * rd.iris[2]:.0f} px\n"
                                                     f"confiança {rd.conf:.2f}{extra}")
                else:
                    self.now_lbl[eye].configure(text="--")
                    self.now_sub[eye].configure(text="sem medida\n(piscada, foco ou luz IR)" if fr is not None
                                                else "")
            if self.mode == "led":
                self._tick_led()
                return
            ex = self.exam
            running = ex is not None and ex.t_end is None
            if ex is None:
                if self._shown_changed != -2:
                    self._draw_thumbs(None)
                    self._draw_chart(None)
                    self._shown_changed = -2
                self.timer_lbl.configure(text="00:00.0")
            else:
                self.timer_lbl.configure(text=fmt_time(ex.duration))
                snap = None
                if ex.changed != self._shown_changed:
                    snap = ex.snapshot()
                    self._draw_thumbs(snap)
                    self._shown_changed = ex.changed
                # gráfico: ~5×/s durante a avaliação, e uma última vez ao encerrar
                if snap is not None or (running and self._n % 6 == 0) or (not running and self._chart_of is not ex):
                    self._draw_chart(snap or ex.snapshot())
                    if not running:
                        self._chart_of = ex
            if self.saving:
                text, col = "SALVANDO", C["accent"]
            elif running:
                text, col = "● AVALIANDO", C["rec"]
            elif ex is not None:
                text, col = "ENCERRADA", C["ok"]
            else:
                text, col = "PRONTO", C["muted"]
            self.state_lbl.configure(text=text, fg=col)

    def fmt_time(s: float) -> str:
        if s < 0:
            return "-" + fmt_time(-s)
        m, s = divmod(max(0.0, s), 60)
        return f"{int(m):02d}:{s:04.1f}"

    def pick_family(root, names):
        fams = set(tkfont.families(root))
        return next((f for f in names if f in fams), "TkDefaultFont")

    class PrefsDialog(tk.Toplevel):
        """Preferências: textos de anotação, pasta dos exames, cores; e a
        versão do programa com o logo."""

        def __init__(self, app, focus=None):
            super().__init__(app.root, bg=C["bg"])
            self.app = app
            F = app.fonts
            self.title("Preferências · OculoDiag")
            self.transient(app.root)
            self.resizable(False, False)
            self.protocol("WM_DELETE_WINDOW", self.close)
            self.bind("<Escape>", lambda e: self.close())

            head = tk.Frame(self, bg=C["panel"])
            head.pack(fill="x")
            self.logo = None
            try:
                im = Image.open(asset("logo.png"))
                im.thumbnail((92, 92), Image.LANCZOS)
                self.logo = ImageTk.PhotoImage(im)
                tk.Label(head, image=self.logo, bg=C["panel"]).pack(side="left", padx=(20, 14), pady=14)
            except Exception as ex:
                print(f"[logo] {ex}")
            tt = tk.Frame(head, bg=C["panel"])
            tt.pack(side="left", pady=14, padx=(0 if self.logo else 20, 20))
            tk.Label(tt, text="OculoDiag", font=F["h1"], fg=C["text"], bg=C["panel"]).pack(anchor="w")
            tk.Label(tt, text=f"versão {VERSION}", font=F["body"], fg=C["accent"], bg=C["panel"]).pack(anchor="w")
            tk.Label(tt, text="Mori-Carra Industries · Grupo de Neuroengenharia HCFMUSP, de Rafael B Carra",
                     font=F["small"], fg=C["muted"], bg=C["panel"]).pack(anchor="w", pady=(4, 0))

            body = tk.Frame(self, bg=C["bg"])
            body.pack(fill="both", expand=True, padx=20, pady=(8, 0))

            def section(title, sub=""):
                f = tk.Frame(body, bg=C["card"])
                f.pack(fill="x", pady=(12, 0))
                hd = tk.Frame(f, bg=C["card"])
                hd.pack(fill="x", padx=16, pady=(12, 6))
                tk.Label(hd, text=title, font=F["h2"], fg=C["text"], bg=C["card"]).pack(side="left")
                if sub:
                    tk.Label(hd, text=sub, font=F["small"], fg=C["muted"], bg=C["card"]).pack(side="left", padx=10)
                inner = tk.Frame(f, bg=C["card"])
                inner.pack(fill="x", padx=16, pady=(0, 14))
                return inner

            # textos de anotação
            sec = section("Textos de anotação", "lista do botão “Textos ▾” na tela Gravação")
            lf = tk.Frame(sec, bg=C["card"])
            lf.pack(fill="x")
            self.lb = tk.Listbox(lf, font=F["body"], height=7, bg=C["card2"], fg=C["text"], relief="flat",
                                 highlightthickness=1, highlightbackground=C["border"], highlightcolor=C["accent"],
                                 selectbackground=C["accent"], selectforeground="#ffffff", activestyle="none",
                                 exportselection=False)
            self.lb.pack(side="left", fill="both", expand=True)
            self.lb.bind("<Double-Button-1>", lambda e: self._edit_sel())
            side = tk.Frame(lf, bg=C["card"])
            side.pack(side="left", fill="y", padx=(10, 0))
            for t, cmd in (("↑", lambda: self._move(-1)), ("↓", lambda: self._move(1))):
                RoundButton(side, t, cmd, font=F["btn"], width=44).pack(pady=(0, 6))
            RoundButton(side, "Remover", self._remove, kind="ghost", font=F["btn"]).pack(pady=(0, 6))
            add = tk.Frame(sec, bg=C["card"])
            add.pack(fill="x", pady=(10, 0))
            self.new_var = tk.StringVar()
            self.new_entry = tk.Entry(add, textvariable=self.new_var, font=F["body"], bg=C["card2"], fg=C["text"],
                                      insertbackground=C["text"], relief="flat", highlightthickness=1,
                                      highlightbackground=C["border"], highlightcolor=C["accent"])
            self.new_entry.pack(side="left", fill="x", expand=True, ipady=6, ipadx=6)
            self.new_entry.bind("<Return>", lambda e: self._add())
            self.new_entry.bind("<KP_Enter>", lambda e: self._add())
            RoundButton(add, "+  Adicionar", self._add, kind="primary", font=F["btn"]).pack(side="left", padx=(8, 0))
            RoundButton(add, "Restaurar padrão", self._defaults, kind="ghost", font=F["btn"]).pack(side="left",
                                                                                                    padx=(8, 0))
            self._refresh()

            # pasta
            sec = section("Pasta dos exames")
            self.dir_lbl = tk.Label(sec, text="", font=F["mono"], fg=C["text"], bg=C["card"], anchor="w")
            self.dir_lbl.pack(side="left", fill="x", expand=True)
            RoundButton(sec, "Abrir  ↗", app.open_output, kind="ghost", font=F["btn"]).pack(side="right")
            RoundButton(sec, "Alterar…", self._choose_dir, font=F["btn"]).pack(side="right", padx=8)
            self._show_dir()

            # cores
            sec = section("Cores")
            self.theme_seg = Segmented(sec, list(THEME_NAMES.items()), self._theme, F["btn"])
            self.theme_seg.pack(side="left")
            self.theme_seg.set(app.cfg.get("tema", "escuro"))

            foot = tk.Frame(self, bg=C["bg"])
            foot.pack(fill="x", padx=20, pady=16)
            RoundButton(foot, "Fechar", self.close, kind="primary", font=F["btn"], hint="Esc",
                        hint_font=F["hint"]).pack(side="right")

            self.update_idletasks()
            r = app.root
            x = r.winfo_rootx() + (r.winfo_width() - self.winfo_width()) // 2
            y = r.winfo_rooty() + max(0, (r.winfo_height() - self.winfo_height()) // 3)
            self.geometry(f"+{max(0, x)}+{max(0, y)}")
            if focus == "anotacoes":
                self.new_entry.focus_set()
            else:
                self.focus_set()

        # -- lista ----------------------------------------------------------
        @property
        def notes(self) -> list:
            return self.app.cfg.setdefault("anotacoes", [])

        def _refresh(self, sel=None):
            self.lb.delete(0, "end")
            for t in self.notes:
                self.lb.insert("end", t)
            if sel is not None and 0 <= sel < len(self.notes):
                self.lb.selection_set(sel)
                self.lb.see(sel)

        def _sel(self):
            s = self.lb.curselection()
            return s[0] if s else None

        def _add(self):
            t = self.new_var.get().strip()
            if not t:
                return
            if t in self.notes:
                self._refresh(self.notes.index(t))
            else:
                self.notes.append(t)
                self.app.save_cfg()
                self._refresh(len(self.notes) - 1)
            self.new_var.set("")

        def _remove(self):
            i = self._sel()
            if i is None:
                return
            self.notes.pop(i)
            self.app.save_cfg()
            self._refresh(min(i, len(self.notes) - 1))

        def _move(self, d):
            i = self._sel()
            if i is None or not 0 <= i + d < len(self.notes):
                return
            n = self.notes
            n[i], n[i + d] = n[i + d], n[i]
            self.app.save_cfg()
            self._refresh(i + d)

        def _edit_sel(self):
            """Duplo clique: tira o texto da lista e põe na caixa para editar."""
            i = self._sel()
            if i is None:
                return
            self.new_var.set(self.notes.pop(i))
            self.app.save_cfg()
            self._refresh()
            self.new_entry.focus_set()
            self.new_entry.icursor("end")

        def _defaults(self):
            for t in DEFAULT_NOTES:
                if t not in self.notes:
                    self.notes.append(t)
            self.app.save_cfg()
            self._refresh()

        # -- pasta e cores ----------------------------------------------------
        def _show_dir(self):
            self.dir_lbl.configure(text=str(Path(self.app.cfg["saida"]).expanduser()))

        def _choose_dir(self):
            self.app.choose_dir(parent=self)
            self._show_dir()

        def _theme(self, k):
            self.theme_seg.set(k)
            self.app.set_theme(k)

        def close(self):
            self.app.prefs = None
            self.destroy()

    class App:
        def __init__(self, root, args):
            self.root, self.args = root, args
            self.cfg_path = CONFIG_PATH.with_suffix(".sim.json") if args.simular else CONFIG_PATH
            self.cfg = load_config(self.cfg_path, args.simular)
            if args.saida:
                self.cfg["saida"] = args.saida
            fam = pick_family(root, ["Inter", "Segoe UI", "SF Pro Text", "Helvetica Neue", "Cantarell",
                                     "Noto Sans", "DejaVu Sans", "Liberation Sans", "Arial"])
            mono = pick_family(root, ["JetBrains Mono", "Cascadia Mono", "Consolas", "SF Mono", "Menlo",
                                      "DejaVu Sans Mono", "Liberation Mono", "Courier New"])
            self.fonts = {
                "h1": tkfont.Font(family=fam, size=19, weight="bold"),
                "title": tkfont.Font(family=fam, size=15, weight="bold"),
                "h2": tkfont.Font(family=fam, size=13, weight="bold"),
                "body": tkfont.Font(family=fam, size=11),
                "small": tkfont.Font(family=fam, size=10),
                "btn": tkfont.Font(family=fam, size=11, weight="bold"),
                "hint": tkfont.Font(family=fam, size=8, weight="bold"),
                "mono": tkfont.Font(family=mono, size=10),
                "big": tkfont.Font(family=mono, size=22, weight="bold"),
            }
            root.title("OculoDiag")
            root.geometry(args.geometria or "1360x860")
            root.minsize(1200, 720)
            try:                         # ícone da janela e da barra de tarefas
                self._icon = ImageTk.PhotoImage(Image.open(asset("icon.png")).resize((64, 64), Image.LANCZOS))
                root.iconphoto(True, self._icon)
            except Exception as ex:
                print(f"[ícone] {ex}")
            self.prefs: PrefsDialog | None = None

            self.rig = CameraRig(self.cfg, save_cb=self.save_cfg, sim=args.simular, backend=args.cam_backend)
            self._build_ui()
            root.bind_all("<KeyPress>", self._on_key)
            root.bind_all("<Button-1>", self._on_click, add="+")
            root.protocol("WM_DELETE_WINDOW", self.quit)

            self.current = None
            self.rig.start(MOTILITY_MODE)
            self.show("cam")
            self._n_tick = 0
            self._tick()

        def _build_ui(self):
            """Monta a janela no tema atual (de novo a cada troca de tema)."""
            root, args = self.root, self.args
            apply_theme(self.cfg.get("tema", "escuro"))
            root.configure(bg=C["bg"])

            # barra superior
            top = tk.Frame(root, bg=C["panel"])
            top.pack(fill="x")
            brand = tk.Frame(top, bg=C["panel"])
            brand.pack(side="left", padx=20, pady=12)
            tk.Label(brand, text="OculoDiag", font=self.fonts["h1"], fg=C["text"], bg=C["panel"]).pack(side="left")
            tk.Label(brand, text="motilidade ocular · IR", font=self.fonts["small"], fg=C["muted"],
                     bg=C["panel"]).pack(side="left", padx=(10, 0), pady=(6, 0))
            if args.simular:
                tk.Label(brand, text=" SIMULAÇÃO ", font=self.fonts["hint"], fg="#1a1204", bg=C["warn"]).pack(
                    side="left", padx=(12, 0), pady=(4, 0))
            self.tabs = Segmented(top, [("cam", "1  Câmeras"), ("mot", "2  Motilidade"), ("rec", "3  Gravação"),
                                        ("pup", "4  Pupila")], self.show, self.fonts["btn"], height=36)
            self.tabs.pack(side="left", padx=30)
            RoundButton(top, "⚙", self.open_prefs, kind="ghost", font=self.fonts["title"], width=42,
                        height=36).pack(side="right", padx=(0, 16))
            pt = tk.Frame(top, bg=C["panel"])
            pt.pack(side="right", padx=(20, 10))
            tk.Label(pt, text="Paciente", font=self.fonts["small"], fg=C["muted"], bg=C["panel"]).pack(side="left")
            self.patient = tk.Entry(pt, font=self.fonts["body"], bg=C["card2"], fg=C["text"], width=20,
                                    insertbackground=C["text"], relief="flat", highlightthickness=1,
                                    highlightbackground=C["border"], highlightcolor=C["accent"])
            self.patient.pack(side="left", padx=(8, 0), ipady=5, ipadx=6)

            # a barra de status é empacotada ANTES do conteúdo: em janela baixa
            # quem encolhe é o conteúdo, não ela
            status = tk.Frame(root, bg=C["panel"])
            status.pack(fill="x", side="bottom")
            self.status_l = tk.Label(status, text="", font=self.fonts["mono"], fg=C["muted"], bg=C["panel"])
            self.status_l.pack(side="left", padx=20, pady=6)
            self.status_r = tk.Label(status, text="F1 F2 F3 F4 trocam de tela", font=self.fonts["small"],
                                     fg=C["faint"], bg=C["panel"])
            self.status_r.pack(side="right", padx=20)

            content = tk.Frame(root, bg=C["bg"])
            content.pack(fill="both", expand=True)
            content.rowconfigure(0, weight=1)
            content.columnconfigure(0, weight=1)
            self.screens = {"cam": CamerasScreen(content, self), "mot": MotilityScreen(content, self),
                            "rec": RecordingScreen(content, self), "pup": PupilScreen(content, self)}
            for s in self.screens.values():
                s.grid(row=0, column=0, sticky="nsew")
            self.toast = Toast(root, self.fonts["body"])

        def _busy_reason(self) -> str | None:
            """Algo em andamento que se perderia ao reconstruir a interface."""
            rec = self.screens["rec"].rec
            if rec and rec.state in ("rec", "paused", "saving", "stopping"):
                return "há uma gravação em andamento"
            pup = self.screens["pup"]
            if pup.saving or (pup.exam is not None and pup.exam.t_end is None):
                return "há uma avaliação da pupila em andamento"
            mot = self.screens["mot"]
            if mot.saving or (mot.caps and mot.folder is None):
                return "há um exame de motilidade em andamento"
            return None

        def set_theme(self, name: str):
            if name == self.cfg.get("tema"):
                return
            self.cfg["tema"] = name
            self.save_cfg()
            why = self._busy_reason()
            if why:
                self.toast.show(f"Cores salvas — valem ao reabrir o programa ({why}).", "warn", 6000)
                return
            patient, cur = self.patient.get(), self.current
            note = self.screens["rec"].note_var.get()
            for s in self.screens.values():
                s.on_hide()
            if self.prefs is not None:
                self.prefs.destroy()
                self.prefs = None
            for w in self.root.winfo_children():
                w.destroy()
            self._build_ui()
            self.patient.insert(0, patient)
            self.screens["rec"].note_var.set(note)
            self.current = None
            self.show(cur or "cam")
            self.open_prefs()

        def open_prefs(self, focus=None):
            if self.prefs is not None and self.prefs.winfo_exists():
                self.prefs.lift()
                self.prefs.focus_set()
                if focus == "anotacoes":
                    self.prefs.new_entry.focus_set()
                return
            self.prefs = PrefsDialog(self, focus)

        def choose_dir(self, parent=None):
            d = filedialog.askdirectory(parent=parent or self.root,
                                        initialdir=str(Path(self.cfg["saida"]).expanduser()),
                                        title="Pasta onde os exames serão salvos")
            if d:
                self.cfg["saida"] = d
                self.save_cfg()

        def open_output(self):
            d = Path(self.cfg["saida"]).expanduser()
            try:
                d.mkdir(parents=True, exist_ok=True)
            except OSError as ex:
                self.toast.show(f"Não foi possível criar {d}: {ex}", "erro", 6000)
                return
            open_folder(d)

        def save_cfg(self):
            save_config(self.cfg_path, self.cfg)

        def patient_raw(self) -> str:
            return self.patient.get().strip()

        def show(self, key):
            if self.current == key:
                return
            if self.current is not None:
                ok, msg = self.screens[self.current].can_leave()
                if not ok:
                    self.toast.show(msg, "warn")
                    self.tabs.set(self.current)
                    return
                self.screens[self.current].on_hide()
            self.current = key
            self.tabs.set(key)
            self.screens[key].tkraise()
            self.screens[key].on_show()

        def _on_click(self, e):
            if not isinstance(e.widget, (tk.Entry, tk.Listbox)) and self._in_main(e.widget):
                try:
                    self.root.focus_set()
                except Exception:
                    pass

        def _in_main(self, w) -> bool:
            """O evento é da janela principal (e não das Preferências)?"""
            try:
                return w.winfo_toplevel() is self.root
            except Exception:
                return False

        def _on_key(self, e):
            if not self._in_main(e.widget):
                return None
            if isinstance(self.root.focus_get(), tk.Entry):
                if e.keysym in ("Return", "KP_Enter", "Escape", "Tab"):
                    self.root.focus_set()
                    return "break"
                return None
            if e.keysym in ("F1", "F2", "F3", "F4"):
                self.show({"F1": "cam", "F2": "mot", "F3": "rec", "F4": "pup"}[e.keysym])
                return "break"
            if self.current and self.screens[self.current].on_key(e.keysym):
                return "break"
            return None

        def _tick(self):
            try:
                self.screens[self.current].tick()
                self._n_tick += 1
                if self._n_tick % 8 == 0:
                    parts = []
                    for e in ROLES:
                        cam = self.rig.cams[e]
                        if e == EXTRA and cam.index is None:
                            continue
                        parts.append(f"{ROLE_TITLES[e]} {self.rig.label_for(cam.index).split(' · ')[0]} "
                                     f"{cam.fps:5.1f} fps" if cam.ok else f"{ROLE_TITLES[e]} {cam.status}")
                    mode = MODES[self.rig.mode_key]["rotulo"] if self.rig.mode_key else "—"
                    busy = "   ·   configurando câmeras…" if self.rig.busy else ""
                    self.status_l.configure(text="   ·   ".join(parts) + f"   ·   {mode}{busy}")
            except Exception as ex:
                print(f"[interface] {type(ex).__name__}: {ex}")
            self.root.after(33, self._tick)

        def quit(self):
            rec = self.screens["rec"].rec
            if rec and rec.state in ("rec", "paused"):
                if not messagebox.askyesno("Sair", "Há um registro não salvo. Sair e DESCARTAR?"):
                    return
                rec.discard()
            elif rec and rec.state == "saving":
                self.toast.show("Aguarde terminar de salvar…", "warn")
                return
            pup = self.screens["pup"]
            if pup.saving:
                self.toast.show("Aguarde terminar de salvar…", "warn")
                return
            if pup.exam is not None and pup.exam.t_end is None:
                if not messagebox.askyesno("Sair", "Há uma avaliação de pupila em andamento. Sair sem salvar?"):
                    return
            for scr in (pup, self.screens["rec"]):
                scr.on_hide()
            self.save_cfg()
            self.rig.shutdown()
            self.root.destroy()


def main(argv=None):
    ap = argparse.ArgumentParser(description="OculoDiag — motilidade ocular com câmeras IR near-eye")
    ap.add_argument("--simular", action="store_true", help="olhos sintéticos, sem câmeras")
    ap.add_argument("--saida", help="pasta onde os exames são salvos (padrão ~/OculoDiag)")
    ap.add_argument("--cam-backend", default="auto", choices=["auto", *BACKENDS.keys()])
    ap.add_argument("--geometria", help="tamanho da janela, ex. 1280x800")
    args = ap.parse_args(argv)
    if tk is None:
        sys.exit("tkinter não está instalado.  Raspberry Pi OS / Debian:  sudo apt install python3-tk "
                 "python3-pil.imagetk")
    root = tk.Tk()
    App(root, args)
    root.mainloop()


if __name__ == "__main__":
    main()
