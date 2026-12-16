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
import re
import select
import sys
from pathlib import Path
from typing import Any

# Padroes usados na recuperacao focalizada (crop de barcode e nome acima de "Nome Social:")
RE_ANCORA_ATEND = re.compile(
    r"(?:^|[^a-zA-Z])[A-Za-z]{0,2}[AaMm][ltri1e]?[eo][nmr]?[dt]\s*[:;.,]?\s*(\d{7,10})(?!\d)",
    re.IGNORECASE,
)
RE_NOME_SOCIAL = re.compile(
    r"N[o0][mr][sre1i]{1,2}\s*_?\s*S[o0a][cçt][il1t][aeo][l1]?",
    re.IGNORECASE,
)
RE_ROTULO_LINHA = re.compile(
    r"(?:Atend|Alend|Arend|Aend|Aiend|Dt\.?\s*Entr|Cod\s*-|Conv|Plano|Cart|Carl|Cert|Guia|Gula|Senha|Nasc|Pront|Filiac|Nome\s*_?\s*Soc|Nr\.?\s*Guia|MD\s*\.|SADT|DN\s*:)",
    re.IGNORECASE,
)
RE_CORTE_ROTULO_FIM = re.compile(
    r"\s+(?:Cart|Carl|Cert|Car1|Cod|Conv|Plano|Guia|Gula|Senha|Atend|Dt\.?\s*Entr)\s*[:;\-].*$",
    re.IGNORECASE,
)
RE_SO_ATEND = re.compile(r"^\d{7,10}$")
RE_TARJA_PAC = re.compile(r"^[PF][Aa][Cc][\s.:;\-]", re.IGNORECASE)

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


def ler_barcodes_por_ancoras(
    img_proc,
    caixas: list[dict[str, Any]],
    barcodes_existentes: list[dict[str, Any]],
    cv2,
    zxingcpp,
) -> list[dict[str, Any]]:
    """Tenta ler o codigo de barras em um recorte focado a esquerda de cada ancora Atend: sem barcode."""
    if zxingcpp is None or not caixas:
        return barcodes_existentes
    h_img, w_img = img_proc.shape[:2]
    saida = list(barcodes_existentes)

    for anc in caixas:
        if not RE_ANCORA_ATEND.search(anc["texto"]):
            continue
        # Verifica se ja existe barcode associado a esta ancora
        anc_cy = anc["y"] + anc["h"] / 2.0
        ja_tem = any(
            b["x"] < anc["x"] + 40
            and abs((b["y"] + b["h"] / 2.0) - anc_cy) <= max(90, anc["h"] * 3.0)
            and anc["x"] - (b["x"] + b["w"]) <= max(180, anc["w"])
            for b in saida
        )
        if ja_tem:
            continue

        x1 = min(w_img, anc["x"] + 20)
        x0 = max(0, anc["x"] - int(round(anc["w"] * 1.15)))
        y0 = max(0, anc["y"] - int(round(anc["h"] * 0.5)))
        y1 = min(h_img, anc["y"] + int(round(anc["h"] * 2.8)))
        if x1 - x0 < 40 or y1 - y0 < 20:
            continue
        crop = img_proc[y0:y1, x0:x1]
        if crop.size == 0:
            continue
        gray = cv2.cvtColor(crop, cv2.COLOR_BGR2GRAY)
        up = cv2.resize(gray, None, fx=2.0, fy=2.0, interpolation=cv2.INTER_CUBIC)
        blur = cv2.GaussianBlur(up, (0, 0), 2.0)
        sharp = cv2.addWeighted(up, 1.8, blur, -0.8, 0)

        achado = None
        for variante, div in ((gray, 1.0), (up, 2.0), (sharp, 2.0)):
            for b in zxingcpp.read_barcodes(variante):
                texto = (b.text or "").strip()
                if not RE_SO_ATEND.match(texto):
                    continue
                pos = b.position
                xs = [pos.top_left.x, pos.top_right.x, pos.bottom_right.x, pos.bottom_left.x]
                ys = [pos.top_left.y, pos.top_right.y, pos.bottom_right.y, pos.bottom_left.y]
                bx0 = x0 + int(round(min(xs) / div))
                by0 = y0 + int(round(min(ys) / div))
                bx1 = x0 + int(round(max(xs) / div))
                by1 = y0 + int(round(max(ys) / div))
                achado = {
                    "x": bx0,
                    "y": by0,
                    "w": max(1, bx1 - bx0),
                    "h": max(1, by1 - by0),
                    "texto": texto,
                    "formato": b.format.name,
                }
                break
            if achado is not None:
                break
        if achado is not None:
            saida.append(achado)
    return saida


def _parece_nome_recuperado(texto: str) -> bool:
    t = (texto or "").strip()
    if len(t) < 5 or len(t) > 80:
        return False
    if ":" in t or any(ch.isdigit() for ch in t):
        return False
    palavras = t.split()
    if len(palavras) < 2 or len(palavras) > 9:
        return False
    letras = sum(1 for ch in t if ch.isalpha())
    sem_espacos = len(t.replace(" ", ""))
    return letras >= 5 and sem_espacos > 0 and letras >= sem_espacos * 0.85


def melhorar_tarjas_pac(
    img_proc,
    caixas: list[dict[str, Any]],
    motor,
    cv2,
) -> list[dict[str, Any]]:
    """
    Nas etiquetas ambulatoriais com tarja preta ('PAC: Nome' em branco no fundo preto),
    quando a faixa sai riscada (confianca < 0.88), testa inverter as cores em 2x e so
    substitui se a leitura invertida tiver confianca superior.
    """
    if not caixas:
        return caixas
    h_img, w_img = img_proc.shape[:2]
    saida = []
    for c in caixas:
        if RE_TARJA_PAC.match(c["texto"]) and c["confianca"] < 0.88:
            x0 = max(0, c["x"] - 6)
            y0 = max(0, c["y"] - 4)
            x1 = min(w_img, c["x"] + c["w"] + 20)
            y1 = min(h_img, c["y"] + c["h"] + 4)
            crop = img_proc[y0:y1, x0:x1]
            if crop.size > 0:
                inv = 255 - crop
                up = cv2.resize(inv, None, fx=2.0, fy=2.0, interpolation=cv2.INTER_CUBIC)
                try:
                    res = motor(up, use_det=False, use_cls=False, use_rec=True)
                    txts = getattr(res, "txts", None) or []
                    scores = getattr(res, "scores", None) or []
                    if txts and scores:
                        txt_inv = (txts[0] or "").strip()
                        sc_inv = float(scores[0])
                        if sc_inv > c["confianca"] + 0.02 and RE_TARJA_PAC.match(txt_inv):
                            c = dict(c)
                            c["texto"] = txt_inv
                            c["confianca"] = round(sc_inv, 4)
                except Exception:
                    pass
        saida.append(c)
    return saida


def recuperar_nomes_acima_nome_social(
    img_proc,
    caixas: list[dict[str, Any]],
    motor,
    cv2,
) -> list[dict[str, Any]]:
    """
    Em etiquetas hospitalares, o nome do paciente em negrito fica colado logo abaixo
    do codigo de barras e imediatamente acima de 'Nome Social:'. Quando o detector global
    pula essa linha por proximidade com as barras, faz um reconhecimento direto 2x na faixa exata.
    """
    if not caixas:
        return caixas
    h_img, w_img = img_proc.shape[:2]
    adicionadas: list[dict[str, Any]] = []

    for ns in caixas:
        if not RE_NOME_SOCIAL.search(ns["texto"]):
            continue
        # Verifica se ja existe uma caixa candidata a nome logo acima de Nome Social:
        faixa_topo = ns["y"] - max(32, int(round(ns["h"] * 1.45)))
        ja_tem_nome = any(
            c is not ns
            and c["y"] < ns["y"] + 4
            and (c["y"] + c["h"]) >= faixa_topo
            and abs(c["x"] - ns["x"]) <= max(80, ns["w"])
            and (
                RE_TARJA_PAC.match(c["texto"])
                or (not RE_ROTULO_LINHA.search(c["texto"]) and _parece_nome_recuperado(c["texto"]))
            )
            for c in caixas
        )
        if ja_tem_nome:
            continue

        y0 = max(0, ns["y"] - int(round(ns["h"] * 0.85)))
        y1 = min(h_img, ns["y"] + int(round(ns["h"] * 0.18)))
        x0 = max(0, ns["x"] - 8)
        x1 = min(w_img, ns["x"] + max(int(round(ns["w"] * 3.0)), int(round(w_img * 0.25))))
        # Evita invadir a linha Cart:/Cod: a direita quando a etiqueta esta ligeiramente inclinada
        for c in caixas:
            if c is ns:
                continue
            if c["x"] > ns["x"] + int(round(ns["w"] * 0.9)) and c["y"] < y1 - 4 and (c["y"] + c["h"]) > y0 + 6:
                if RE_ROTULO_LINHA.search(c["texto"]):
                    x1 = min(x1, c["x"] + 24)
        if x1 - x0 < 60 or y1 - y0 < 14:
            continue

        crop = img_proc[y0:y1, x0:x1]
        if crop.size == 0:
            continue
        up = cv2.resize(crop, None, fx=2.0, fy=2.0, interpolation=cv2.INTER_CUBIC)
        try:
            res = motor(up, use_det=False, use_cls=False, use_rec=True)
        except Exception:
            continue
        txts = getattr(res, "txts", None) or []
        scores = getattr(res, "scores", None) or []
        if not txts:
            continue
        texto_bruto = (txts[0] or "").strip()
        score = float(scores[0]) if scores else 0.0
        texto_limpo = RE_CORTE_ROTULO_FIM.sub("", texto_bruto).strip(" .,:;-_")
        if score < 0.70 or not _parece_nome_recuperado(texto_limpo):
            continue
        y_meio = int(round((y0 + y1) / 2.0))
        adicionadas.append(
            {
                "x": int(x0),
                "y": int(y0),
                "w": max(1, int(x1 - x0)),
                "h": max(1, int(y1 - y0)),
                "yEsq": y_meio,
                "yDir": y_meio,
                "texto": texto_limpo,
                "confianca": round(score, 4),
            }
        )

    return caixas + adicionadas


def processar_arquivo(caminho_str: str, ctx) -> dict[str, Any]:
    motor, cv2, np, Image, ImageOps, zxingcpp = ctx
    caminho = Path(caminho_str)
    if not caminho.is_file():
        raise FileNotFoundError(f"Arquivo nao encontrado: {caminho}")
    img_orig = abrir_imagem_bgr(caminho, cv2, np, Image, ImageOps)
    img_proc, escala = preparar_escala(img_orig, cv2)
    h, w = img_proc.shape[:2]

    res = motor(img_proc, use_det=True, use_cls=True, use_rec=True)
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

    caixas = melhorar_tarjas_pac(img_proc, caixas, motor, cv2)
    caixas = recuperar_nomes_acima_nome_social(img_proc, caixas, motor, cv2)
    barcodes = ler_barcodes(img_orig, img_proc, escala, zxingcpp)
    barcodes = ler_barcodes_por_ancoras(img_proc, caixas, barcodes, cv2, zxingcpp)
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
