#!/usr/bin/env python3
"""
Motor OCR local para folhas de producao medica (RapidOCR PP-OCRv5 Latin + zxing-cpp).

Modos de execucao:
  1) Unico arquivo:
       python3 scripts/ocr_etiquetas.py /caminho/foto.jpg
  2) Worker persistente (JSON-lines em stdin/stdout, com encerramento por ociosidade):
       python3 scripts/ocr_etiquetas.py --worker --idle-seconds 300
     Entrada (uma linha JSON): {"caminho": "/tmp/arquivo.png"}
     Saida   (uma linha JSON): {"ok": true, "largura": ..., "altura": ..., "caixas": [...], "codigosBarras": [...]}
  3) Verificacao de ambiente / pre-download de modelos no build Docker:
       python3 scripts/ocr_etiquetas.py --check
       python3 scripts/ocr_etiquetas.py --warmup
"""

from __future__ import annotations

import argparse
import io
import json
import os
import select
import sys
from pathlib import Path
from typing import Any

# Evita ruido de logs do RapidOCR no stdout (o protocolo usa stdout apenas para JSON)
os.environ.setdefault("OMP_NUM_THREADS", "2")


def _carregar_dependencias():
    import cv2
    import numpy as np
    from PIL import Image, ImageOps
    from rapidocr import LangRec, ModelType, OCRVersion, RapidOCR

    try:
        import zxingcpp
    except ImportError:
        zxingcpp = None
    return cv2, np, Image, ImageOps, RapidOCR, LangRec, OCRVersion, ModelType, zxingcpp


def criar_motor():
    cv2, np, Image, ImageOps, RapidOCR, LangRec, OCRVersion, ModelType, zxingcpp = _carregar_dependencias()
    # Redireciona logs do RapidOCR para stderr para nao poluir o JSON de stdout
    import logging

    logging.getLogger("RapidOCR").setLevel(logging.WARNING)
    params: dict[str, Any] = {
        "Rec.lang_type": LangRec.LATIN,
        "Rec.ocr_version": OCRVersion.PPOCRV5,
        "Rec.model_type": ModelType.MOBILE,
        "Det.box_thresh": 0.42,
        "Det.thresh": 0.25,
        "Det.unclip_ratio": 1.65,
        "Global.text_score": 0.45,
    }
    motor = RapidOCR(params=params)
    return motor, cv2, np, Image, ImageOps, zxingcpp


def abrir_imagem_bgr(caminho: Path, cv2, np, Image, ImageOps):
    """Abre imagem aplicando orientacao EXIF (celular iPhone/Android) e composicao sobre fundo branco."""
    with Image.open(caminho) as raw:
        corrigida = ImageOps.exif_transpose(raw)
        if corrigida.mode in ("RGBA", "LA") or (corrigida.mode == "P" and "transparency" in corrigida.info):
            fundo = Image.new("RGB", corrigida.size, (255, 255, 255))
            rgba = corrigida.convert("RGBA")
            fundo.paste(rgba, mask=rgba.split()[-1])
            rgb = fundo
        else:
            rgb = corrigida.convert("RGB")
        arr = np.asarray(rgb)
    return cv2.cvtColor(arr, cv2.COLOR_RGB2BGR)


def preparar_escala(img_bgr, cv2):
    """Amplia prints/fotos pequenas (ex.: WhatsApp) e limita apenas imagens gigantes (>4200px)."""
    h, w = img_bgr.shape[:2]
    maior = max(h, w)
    if maior < 1800:
        escala = 2000.0 / float(maior)
        return cv2.resize(img_bgr, None, fx=escala, fy=escala, interpolation=cv2.INTER_CUBIC), escala
    if maior > 4200:
        escala = 3600.0 / float(maior)
        return cv2.resize(img_bgr, None, fx=escala, fy=escala, interpolation=cv2.INTER_AREA), escala
    return img_bgr, 1.0


def ler_barcodes(img_bgr, img_escala, escala: float, zxingcpp) -> list[dict[str, Any]]:
    if zxingcpp is None:
        return []
    encontrados: list[dict[str, Any]] = []
    vistos: set[tuple[str, int, int]] = set()
    # Tenta na imagem em escala de trabalho e, se a original era maior, na original tambem
    candidatos = [(img_escala, 1.0)]
    if escala < 0.99:
        candidatos.append((img_bgr, escala))
    for imagem, fator in candidatos:
        for b in zxingcpp.read_barcodes(imagem):
            texto = (b.text or "").strip()
            if not texto:
                continue
            pos = b.position
            xs = [pos.top_left.x, pos.top_right.x, pos.bottom_right.x, pos.bottom_left.x]
            ys = [pos.top_left.y, pos.top_right.y, pos.bottom_right.y, pos.bottom_left.y]
            x0 = int(round(min(xs) * fator))
            y0 = int(round(min(ys) * fator))
            x1 = int(round(max(xs) * fator))
            y1 = int(round(max(ys) * fator))
            chave = (texto, x0 // 40, y0 // 40)
            if chave in vistos:
                continue
            vistos.add(chave)
            encontrados.append(
                {
                    "x": x0,
                    "y": y0,
                    "w": max(1, x1 - x0),
                    "h": max(1, y1 - y0),
                    "texto": texto,
                    "formato": b.format.name,
                }
            )
    return encontrados


def processar_arquivo(caminho_str: str, ctx) -> dict[str, Any]:
    motor, cv2, np, Image, ImageOps, zxingcpp = ctx
    caminho = Path(caminho_str)
    if not caminho.is_file():
        raise FileNotFoundError(f"Arquivo nao encontrado: {caminho}")
    img_orig = abrir_imagem_bgr(caminho, cv2, np, Image, ImageOps)
    img_proc, escala = preparar_escala(img_orig, cv2)
    h, w = img_proc.shape[:2]

    res = motor(img_proc)
    caixas: list[dict[str, Any]] = []
    if res is not None and getattr(res, "boxes", None) is not None and getattr(res, "txts", None) is not None:
        scores = getattr(res, "scores", None) or [1.0] * len(res.txts)
        for box, txt, score in zip(res.boxes, res.txts, scores):
            texto = (txt or "").strip()
            if not texto:
                continue
            xs = [float(p[0]) for p in box]
            ys = [float(p[1]) for p in box]
            x0, x1 = int(round(min(xs))), int(round(max(xs)))
            y0, y1 = int(round(min(ys))), int(round(max(ys)))
            # Poligono retornado pelo detector: [top_left, top_right, bottom_right, bottom_left]
            y_esq = int(round((float(box[0][1]) + float(box[3][1])) / 2.0))
            y_dir = int(round((float(box[1][1]) + float(box[2][1])) / 2.0))
            caixas.append(
                {
                    "x": x0,
                    "y": y0,
                    "w": max(1, x1 - x0),
                    "h": max(1, y1 - y0),
                    "yEsq": y_esq,
                    "yDir": y_dir,
                    "texto": texto,
                    "confianca": round(float(score), 4),
                }
            )

    barcodes = ler_barcodes(img_orig, img_proc, escala, zxingcpp)
    return {
        "ok": True,
        "largura": int(w),
        "altura": int(h),
        "caixas": caixas,
        "codigosBarras": barcodes,
    }


def executar_worker(idle_seconds: int) -> int:
    ctx = criar_motor()
    # Sinaliza pronto ao processo pai
    print(json.dumps({"pronto": True}, ensure_ascii=False), flush=True)
    fd = sys.stdin.fileno()
    while True:
        prontos, _, _ = select.select([fd], [], [], idle_seconds)
        if not prontos:
            # Encerra por ociosidade para liberar RAM no container
            return 0
        linha = sys.stdin.readline()
        if not linha:
            return 0
        linha = linha.strip()
        if not linha:
            continue
        try:
            pedido = json.loads(linha)
            if pedido.get("comando") == "sair":
                return 0
            if pedido.get("comando") == "ping":
                print(json.dumps({"ok": True, "pong": True}), flush=True)
                continue
            caminho = pedido.get("caminho", "")
            saida = processar_arquivo(caminho, ctx)
            print(json.dumps(saida, ensure_ascii=False), flush=True)
        except Exception as exc:
            print(json.dumps({"ok": False, "erro": str(exc)}, ensure_ascii=False), flush=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="Motor OCR local RapidOCR para etiquetas medicas")
    parser.add_argument("arquivo", nargs="?", help="Caminho da imagem para modo de execucao unica")
    parser.add_argument("--worker", action="store_true", help="Executa em modo daemon JSON-lines em stdin/stdout")
    parser.add_argument("--idle-seconds", type=int, default=300, help="Tempo ocioso em segundos ate encerrar o worker")
    parser.add_argument("--check", action="store_true", help="Verifica se as dependencias estao disponiveis")
    parser.add_argument("--warmup", action="store_true", help="Carrega/baixa os modelos ONNX e encerra")
    args = parser.parse_args()

    if args.check:
        try:
            _carregar_dependencias()
            print(json.dumps({"ok": True}))
            return 0
        except Exception as exc:
            print(json.dumps({"ok": False, "erro": str(exc)}))
            return 1

    if args.warmup:
        ctx = criar_motor()
        # Executa uma imagem minima em branco para garantir que todos os modelos (det, cls, rec) foram baixados
        _, _, np, _, _, _ = ctx
        branco = np.full((64, 256, 3), 255, dtype=np.uint8)
        ctx[0](branco)
        print(json.dumps({"ok": True, "warmup": True}))
        return 0

    if args.worker:
        return executar_worker(max(30, args.idle_seconds))

    if not args.arquivo:
        parser.print_help(sys.stderr)
        return 2

    ctx = criar_motor()
    saida = processar_arquivo(args.arquivo, ctx)
    print(json.dumps(saida, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
