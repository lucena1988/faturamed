package br.com.faturamed.producao;

import br.com.faturamed.producao.LeitorRapidOcr.*;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.*;

/**
 * Parser espacial 2D para etiquetas de producao medica a partir das caixas de texto (x, y, confianca)
 * e codigos de barras retornados pelo motor RapidOCR.
 *
 * Separa colunas e etiquetas pela geometria (evitando misturar etiquetas lado a lado ou sobrepostas),
 * confirma o numero de atendimento pelo codigo de barras quando disponivel, faz validacao cruzada entre
 * etiquetas repetidas da mesma folha e calcula pendencia de revisao baseada na confianca real.
 */
final class InterpretadorEtiquetasEspacial {
    private InterpretadorEtiquetasEspacial() {}

    record ResultadoEspacial(List<ProducaoService.Item> itens, ExtratorEtiquetasOcr.Cabecalho cabecalho, int barcodesConfirmados) {}

    private static final int I = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    // Ancora de inicio de etiqueta: tolerante a variacoes de OCR (Atend, Alend, Arend, Aend, JAtend, Mend...)
    private static final Pattern ANCORA_ATEND = Pattern.compile(
            "(?:^|[^a-zA-Z])[A-Za-z]{0,2}[AaMm][ltri1e]?[eo][nmr]?[dt]\\s*[:;.,]?\\s*(\\d{7,10})(?!\\d)", I);
    private static final Pattern ANCORA_ENTR = Pattern.compile(
            "(\\d{7,10})\\s+(?:[D0O][t1li][.,\\s]*E[nm]|[-—–]\\s*\\d{2}/\\d{2}/\\d{4})", I);
    private static final Pattern EH_MODELO_INTERNACAO = Pattern.compile("[D0O][t1li][.,\\s]*E[nm]|Cod\\s*[-—–]", I);

    private static final Pattern DATA_HORA = Pattern.compile("(\\d{2}/\\d{2}/\\d{4})\\s*[-—–=.]*\\s*(\\d{1,2}[:.]\\d{2})?");
    private static final Pattern PRESCRICAO = Pattern.compile("N[rt][.,]?\\s*Pr[e8o]?\\w*\\s*[:;.,]?\\s*(\\d{7,11})", I);
    private static final Pattern PACIENTE = Pattern.compile("P?aciente\\s*[:;\\-.]?\\s*(.+?)(?:\\s{2,}|\\s+[FAPRH][il1]{1,2}[il1]?[aeo][cçs][aeo0]{1,2}|$)", I);
    private static final Pattern PAC_ROTULO = Pattern.compile("^(?:[PF][Aa][Ccrt])(?:\\s*[:;.,\\-]\\s*|\\s+)([A-Za-zÀ-ÿ].+)", I);
    private static final Pattern RODAPE_TARJA = Pattern.compile("^(?:A[ltri1]?[eo]nd\\s*:|CT\\s*:)", I);
    private static final Pattern PRONTUARIO = Pattern.compile("(?<!Nr\\.\\s)Pr[o0a][nmr]?[tl1uβßb]?[a-zA-Zβß]*\\s*[:;.,#]?\\s*(\\d{4,9})(?!\\d)", I);
    private static final Pattern NASCIMENTO = Pattern.compile("(?:\\b[D0O][NT71]|N[aeo][scn58]\\w*)\\s*[:;.,]?\\s*(\\d{2}/\\d{2}/\\d{4})", I);
    private static final Pattern COD_CONV_PLANO = Pattern.compile(
            "(?:C[o0a][d1l]\\s*[-—–=]?\\s*)?C[o0][nmr]?[vyw]\\w*\\s*[:;.,]?\\s*(\\d{1,4})\\s*[-—–=]\\s*(.+?)\\s+P[li1][aeo][nmr][o0aes]*\\s*[:;.,]\\s*(.+?)(?:\\s{2,}|\\s+(?:Cart|Cert|Carl|Guia|Senha)\\s*[:;]|$)", I);
    private static final Pattern COD_CONV_SEM_PLANO = Pattern.compile(
            "(?:C[o0a][d1l]\\s*[-—–=]?\\s*)?C[o0][nmr]?[vyw]\\w*\\s*[:;.,]?\\s*(\\d{1,4})\\s*[-—–=]\\s*(.+?)(?:\\s{2,}|$)", I);
    private static final Pattern CONVENIO = Pattern.compile(
            "(?:C[o0]nv[eêo]?[nmr]?[il1t]?o|Conv\\.)\\s*[:;.]?\\s*(.+?)(?:\\s{2,}|\\s+P[li1][aeo][nmr][o0aes]*\\s*[:;]|$)", I);
    private static final Pattern PLANO = Pattern.compile(
            "P[li1][aeo][nmr][o0aes]*\\s*[:;]\\s*(.+?)(?:\\s{2,}|\\s+(?:Cart|Cert|Carl|Guia|Senha)\\s*[:;]|$)", I);
    private static final Pattern CARTEIRINHA = Pattern.compile(
            "C[ae]?r?t?(?:e?i?r?i?n?h?a?)?\\s*[:;.]?\\s*([A-Z0-9][A-Z0-9 ]{7,24}[0-9])", I);
    private static final Pattern CART_ROTULO = Pattern.compile(
            "(?:Carteirinha|Cart|Cert|Carl|Car1|Cat|Crt|Ct|Careir\\w*)\\s*[:;.]?\\s*([A-Z0-9][A-Z0-9 ]{7,24}[0-9])", I);
    private static final Pattern GUIA = Pattern.compile(
            "(?:Nr\\.?\\s*)?[GQO0C][uo][il1a][as]?\\s*[:;]\\s*(\\d{4,15})", I);
    private static final Pattern SENHA = Pattern.compile(
            "S[eo][nmr]h[as8]\\s*[:;]?\\s*([A-Z0-9]{5,20})", I);
    private static final Pattern PROCEDIMENTO = Pattern.compile("(SADT\\s+.+?)(?:\\s{2,}|$)", I);
    private static final Pattern MEDICO_SOL = Pattern.compile(
            "\\bMD\\s*[.,]?\\s*[:;]?\\s*(.+?)(?:\\s+N[rt][.,]?\\s*[GQ]|\\s{2,}|$)", I);
    private static final Pattern FILIACAO = Pattern.compile(
            "[FAPRH][il1]{1,2}[il1]?[aeo][cçs][aeo0]{1,2}\\s*1?\\s*[:;]?\\s*(.+)", I);
    private static final Pattern NOME_SOCIAL = Pattern.compile("N[o0][mr][sre1i]{1,2}\\s*_?\\s*S[o0a][cçt][il1t][aeo][l1]?", I);
    private static final Set<String> PREPOSICOES_NOME = Set.of("DA", "DE", "DO", "DI", "DU", "LA", "LE", "EL", "AL", "E");
    private static final Pattern LINHA_ROTULO = Pattern.compile(
            "(?i).*(?:Atend|Alend|Arend|Aend|Aiend|Dt\\.?\\s*Entr|Cod\\s*-|Conv|Convento|Convenlo|CAIV|Plano|Pleno|Plenio|Cart|Guia|Gula|Senha|Nasc|Pront|Filiac|Nome\\s*_?\\s*Soc|Nr\\.?\\s*Guia|Apos\\s*[:/]|Leito\\s*:|Idade\\s*:|CT\\s*:|MD\\s*\\.|SADT|DN\\s*:).*");
    private static final Pattern NAO_E_NOME_PESSOA = Pattern.compile(
            "(?i).*(?:bradesc|braden|sul\\s*amer|amariaa|amil|unimed|notre\\s*dame|care\\s*plus|mediservice|cabesp|omint|porto\\s*saud|nacional|naslonal|especial|adaptado|premium|rede\\s+nac|eletiv|internad|avalia[cç]|\\beco\\b|ecott|fetal|holter|mapa\\b|ecg\\b|infantil|sufantie|crm/?sp).*");
    private static final Pattern SO_NUMERO_ATEND = Pattern.compile("^\\d{7,10}$");

    private static final class EtiquetaEmConstrucao {
        String nrAtendimento = "";
        double confAtend = 0.0;
        boolean barcodeConfirmado = false;
        String dataHora = "";
        String paciente = "";
        double confPaciente = 0.0;
        String prontuario = "";
        double confPront = 0.0;
        String dataNascimento = "";
        String filiacao = "";
        String convenio = "";
        double confConv = 0.0;
        String convenioCodigo = "";
        String plano = "";
        double confPlano = 0.0;
        String carteirinha = "";
        double confCart = 0.0;
        String guia = "";
        String senha = "";
        String nrPrescricao = "";
        String procedimento = "";
        String medicoSolicitante = "";
    }

    static ResultadoEspacial interpretar(LeituraEspacial leitura) {
        if (leitura == null || leitura.caixas() == null || leitura.caixas().isEmpty()) {
            return new ResultadoEspacial(List.of(), null, 0);
        }
        int largura = leitura.largura() > 0 ? leitura.largura() : maxX(leitura.caixas());
        int altura = leitura.altura() > 0 ? leitura.altura() : maxY(leitura.caixas());

        List<CaixaTexto> caixas = leitura.caixas().stream()
                .filter(c -> c.texto() != null && !c.texto().isBlank())
                .toList();

        // 1. Localiza ancoras de inicio de etiqueta
        List<CaixaTexto> ancoras = caixas.stream()
                .filter(c -> extrairNumeroAncora(c.texto()) != null)
                .toList();

        if (ancoras.isEmpty()) {
            // Fallback linear se nao houver nenhuma ancora reconhecivel
            String texto = caixas.stream()
                    .sorted(Comparator.comparingInt(CaixaTexto::y).thenComparingInt(CaixaTexto::x))
                    .map(CaixaTexto::texto)
                    .reduce((a, b) -> a + "\n" + b)
                    .orElse("");
            return new ResultadoEspacial(InterpretadorEtiquetas.interpretar(texto), null, 0);
        }

        // 2. Agrupa ancoras em colunas pela coordenada X
        List<List<CaixaTexto>> colunas = detectarColunas(ancoras, largura);

        // Calcula espacamento vertical tipico entre etiquetas para limitar a ultima etiqueta de cada coluna
        int espacoTipico = calcularEspacoTipico(colunas, altura);

        // Calcula limites horizontais de cada coluna
        int[] limitesEsq = calcularLimitesColunas(colunas, largura);

        // Extrai cabecalho das caixas acima da primeira etiqueta da pagina
        int minYPrimeiro = ancoras.stream().mapToInt(CaixaTexto::y).min().orElse(0);
        ExtratorEtiquetasOcr.Cabecalho cabecalho = extrairCabecalho(
                caixas.stream().filter(c -> c.yFim() <= minYPrimeiro + 8).toList());

        List<CodigoBarras> barcodesValidos = leitura.codigosBarras() == null ? List.of() : leitura.codigosBarras().stream()
                .filter(b -> b.texto() != null && SO_NUMERO_ATEND.matcher(b.texto().trim()).matches())
                .toList();

        // 3. Para cada coluna, recorta as caixas de cada etiqueta e interpreta os campos
        List<EtiquetaEmConstrucao> construidas = new ArrayList<>();
        int barcodesUsados = 0;

        for (int colIdx = 0; colIdx < colunas.size(); colIdx++) {
            List<CaixaTexto> ancorasCol = new ArrayList<>(colunas.get(colIdx));
            ancorasCol.sort(Comparator.comparingInt(CaixaTexto::y));
            int xMin = limitesEsq[colIdx];
            int xMax = (colIdx + 1 < colunas.size()) ? limitesEsq[colIdx + 1] : Integer.MAX_VALUE;

            List<CaixaTexto> caixasCol = caixas.stream()
                    .filter(c -> c.x() >= xMin && c.x() < xMax)
                    .toList();

            // Pre-classifica cada ancora: etiquetas ambulatoriais com tarja preta ("PAC: Nome") tem Atend: no rodape;
            // etiquetas internado/ECG/SADT tem Atend: no topo. Os dois modelos podem aparecer misturados na mesma folha.
            int nAnc = ancorasCol.size();
            boolean[] rodape = new boolean[nAnc];
            int[] topoAnc = new int[nAnc];
            for (int i = 0; i < nAnc; i++) {
                CaixaTexto anc = ancorasCol.get(i);
                int yPrevFim = i > 0 ? ancorasCol.get(i - 1).yFim() : -1000;
                int maxBuscaAcima = Math.max(150, (int) Math.round(espacoTipico * 0.85));
                CaixaTexto pacAcima = caixasCol.stream()
                        .filter(c -> c != anc && c.y() > yPrevFim && c.y() < anc.y() - 18 && (anc.y() - c.y()) <= maxBuscaAcima)
                        .filter(c -> Math.abs(c.x() - anc.x()) <= 180)
                        .filter(c -> PAC_ROTULO.matcher(c.texto().trim()).find())
                        .max(Comparator.comparingInt(CaixaTexto::y))
                        .orElse(null);
                boolean temRodapeTarja = !anc.texto().toLowerCase(Locale.ROOT).contains("prontuario")
                        && caixasCol.stream().anyMatch(c -> c != anc
                                && c.y() > anc.y() + 4 && (c.y() - anc.y()) <= 48
                                && Math.abs(c.x() - anc.x()) <= 360
                                && RODAPE_TARJA.matcher(c.texto().trim()).find());
                if (pacAcima != null || temRodapeTarja) {
                    rodape[i] = true;
                    topoAnc[i] = pacAcima != null
                            ? pacAcima.y() - 12
                            : Math.max(yPrevFim + 4, anc.y() - Math.max(95, (int) Math.round(espacoTipico * 0.62)));
                } else {
                    rodape[i] = false;
                    topoAnc[i] = anc.y() - 14;
                }
            }

            for (int i = 0; i < nAnc; i++) {
                CaixaTexto anc = ancorasCol.get(i);
                CaixaTexto prox = (i + 1 < nAnc) ? ancorasCol.get(i + 1) : null;
                int folgaTopo = 14;
                int yMinBc = rodape[i] ? topoAnc[i] : anc.centroY() - 25;
                int yMaxBc = rodape[i]
                        ? anc.yFim() + 55
                        : (prox != null ? (rodape[i + 1] ? topoAnc[i + 1] : prox.centroY() - 12) : anc.centroY() + (int) Math.round(espacoTipico * 1.28));

                final int idx = i;
                List<CaixaTexto> bloco = caixasCol.stream()
                        .filter(c -> {
                            int cx = c.centroX();
                            int cy = c.centroY();
                            double limiteSup = rodape[idx]
                                    ? topoAnc[idx] + (anc.yNaPosicao(cx) - anc.centroY())
                                    : anc.yNaPosicao(cx) - folgaTopo;
                            double limiteInf;
                            if (prox != null) {
                                limiteInf = rodape[idx + 1]
                                        ? topoAnc[idx + 1] + (prox.yNaPosicao(cx) - prox.centroY())
                                        : prox.yNaPosicao(cx) - folgaTopo;
                                if (rodape[idx]) {
                                    limiteInf = Math.min(limiteInf, anc.yFim() + 48);
                                }
                            } else {
                                limiteInf = rodape[idx]
                                        ? anc.yFim() + 48
                                        : anc.yNaPosicao(cx) + espacoTipico * 1.28;
                            }
                            return cy >= limiteSup && cy < limiteInf;
                        })
                        .toList();

                EtiquetaEmConstrucao et = montarEtiqueta(anc, bloco);

                // Tenta casar codigo de barras na mesma coluna e faixa vertical
                CodigoBarras bc = casarBarcode(anc, xMin, xMax, yMinBc, yMaxBc, barcodesValidos);
                if (bc != null) {
                    et.nrAtendimento = bc.texto().trim();
                    et.confAtend = 1.0;
                    et.barcodeConfirmado = true;
                    barcodesUsados++;
                }

                if (!et.nrAtendimento.isEmpty() || !et.paciente.isEmpty()) {
                    construidas.add(et);
                }
            }
        }

        // 4. Validacao cruzada entre etiquetas repetidas da mesma folha
        validarCruzadoNaFolha(construidas);

        // 5. Converte para ProducaoService.Item com pendencia baseada em confianca
        List<ProducaoService.Item> itens = new ArrayList<>(construidas.size());
        for (EtiquetaEmConstrucao e : construidas) {
            boolean atendValido = SO_NUMERO_ATEND.matcher(e.nrAtendimento).matches();
            boolean confiavel = atendValido
                    && (e.barcodeConfirmado || e.confAtend >= 0.90)
                    && !e.paciente.isBlank()
                    && e.confPaciente >= 0.85
                    && !nomeSuspeitoImpressao(e.paciente);
            itens.add(new ProducaoService.Item(
                    null,
                    e.nrAtendimento,
                    limitar(e.dataHora, 30),
                    limitar(e.paciente, 180),
                    limitar(e.prontuario, 30),
                    limitar(e.dataNascimento, 12),
                    limitar(e.filiacao, 180),
                    limitar(e.convenio, 120),
                    limitar(e.convenioCodigo, 20),
                    limitar(e.plano, 120),
                    limitar(e.carteirinha, 40),
                    limitar(e.guia, 40),
                    limitar(e.senha, 40),
                    limitar(e.nrPrescricao, 30),
                    limitar(e.procedimento, 180),
                    limitar(e.medicoSolicitante, 180),
                    "OCR",
                    !confiavel,
                    null,
                    null));
        }
        return new ResultadoEspacial(itens, cabecalho, barcodesUsados);
    }

    static String extrairNumeroAncora(String texto) {
        if (texto == null || texto.isBlank()) return null;
        Matcher m = ANCORA_ATEND.matcher(texto);
        if (m.find()) {
            String num = m.group(1).replaceAll("\\s+", "");
            if (SO_NUMERO_ATEND.matcher(num).matches()) return num;
        }
        Matcher m2 = ANCORA_ENTR.matcher(texto);
        if (m2.find()) {
            String num = m2.group(1).replaceAll("\\s+", "");
            if (SO_NUMERO_ATEND.matcher(num).matches()) return num;
        }
        return null;
    }

    private static List<List<CaixaTexto>> detectarColunas(List<CaixaTexto> ancoras, int largura) {
        List<CaixaTexto> ordenadas = new ArrayList<>(ancoras);
        ordenadas.sort(Comparator.comparingInt(CaixaTexto::x));
        int limiarColuna = Math.max(220, (int) Math.round(largura * 0.25));
        List<List<CaixaTexto>> colunas = new ArrayList<>();
        for (CaixaTexto a : ordenadas) {
            if (colunas.isEmpty()) {
                colunas.add(new ArrayList<>(List.of(a)));
            } else {
                List<CaixaTexto> ultima = colunas.get(colunas.size() - 1);
                int refX = ultima.get(ultima.size() - 1).x();
                if (a.x() - refX > limiarColuna) {
                    colunas.add(new ArrayList<>(List.of(a)));
                } else {
                    ultima.add(a);
                }
            }
        }
        return colunas;
    }

    private static int[] calcularLimitesColunas(List<List<CaixaTexto>> colunas, int largura) {
        int[] limites = new int[colunas.size()];
        limites[0] = 0;
        for (int c = 1; c < colunas.size(); c++) {
            int minXCol = colunas.get(c).stream().mapToInt(CaixaTexto::x).min().orElse(largura / 2);
            boolean internacao = colunas.get(c).stream().anyMatch(a -> EH_MODELO_INTERNACAO.matcher(a.texto()).find());
            int margem = internacao ? Math.max(120, (int) Math.round(largura * 0.15)) : 35;
            limites[c] = Math.max(limites[c - 1] + 100, minXCol - margem);
        }
        return limites;
    }

    private static int calcularEspacoTipico(List<List<CaixaTexto>> colunas, int altura) {
        List<Integer> espacos = new ArrayList<>();
        for (List<CaixaTexto> col : colunas) {
            if (col.size() < 2) continue;
            List<CaixaTexto> ord = new ArrayList<>(col);
            ord.sort(Comparator.comparingInt(CaixaTexto::y));
            for (int i = 1; i < ord.size(); i++) {
                int diff = ord.get(i).y() - ord.get(i - 1).y();
                if (diff > 40) espacos.add(diff);
            }
        }
        if (espacos.isEmpty()) return Math.max(200, altura / 5);
        Collections.sort(espacos);
        return espacos.get(espacos.size() / 2);
    }

    private static CodigoBarras casarBarcode(CaixaTexto ancora, int xMin, int xMax, int yMin, int yMax, List<CodigoBarras> barcodes) {
        CodigoBarras melhor = null;
        int melhorDist = Integer.MAX_VALUE;
        for (CodigoBarras b : barcodes) {
            if (b.x() < xMin - 80 || b.x() >= xMax) continue;
            if (b.centroY() < yMin - 30 || b.centroY() > yMax) continue;
            int dist = Math.abs(b.centroY() - ancora.centroY());
            if (dist < melhorDist) {
                melhorDist = dist;
                melhor = b;
            }
        }
        return melhor;
    }

    private static EtiquetaEmConstrucao montarEtiqueta(CaixaTexto ancora, List<CaixaTexto> bloco) {
        EtiquetaEmConstrucao e = new EtiquetaEmConstrucao();
        String numAnc = extrairNumeroAncora(ancora.texto());
        if (numAnc != null) {
            e.nrAtendimento = numAnc;
            e.confAtend = ancora.confianca();
        }

        // Agrupa caixas na mesma linha visual (y semelhante)
        List<List<CaixaTexto>> linhasVisuais = agruparLinhasVisuais(bloco);

        // Localiza a caixa "Nome Social:" (referencia geometrica do nome do paciente no modelo internacao/ECG)
        CaixaTexto caixaNomeSocial = bloco.stream()
                .filter(c -> NOME_SOCIAL.matcher(c.texto()).find())
                .findFirst().orElse(null);

        for (List<CaixaTexto> linhaCaixas : linhasVisuais) {
            String linha = linhaCaixas.stream().map(CaixaTexto::texto).reduce((a, b) -> a + "  " + b).orElse("").trim();
            double confLinha = linhaCaixas.stream().mapToDouble(CaixaTexto::confianca).average().orElse(0.8);

            if (e.dataHora.isEmpty()) {
                Matcher dh = DATA_HORA.matcher(linha);
                if (dh.find() && (linhaCaixas.contains(ancora) || EH_MODELO_INTERNACAO.matcher(linha).find() || linha.contains("Prescr"))) {
                    String hora = dh.group(2) == null ? "" : " " + dh.group(2).replace('.', ':');
                    e.dataHora = dh.group(1) + hora;
                }
            }
            if (e.nrPrescricao.isEmpty()) e.nrPrescricao = grupo(PRESCRICAO, linha);

            if (e.paciente.isEmpty()) {
                String p = grupo(PACIENTE, linha);
                if (p.isEmpty()) {
                    for (CaixaTexto c : linhaCaixas) {
                        String tp = grupo(PAC_ROTULO, c.texto().trim());
                        if (!tp.isEmpty()) {
                            p = tp;
                            confLinha = c.confianca();
                            break;
                        }
                    }
                }
                if (!p.isEmpty()) {
                    e.paciente = limparPontuacaoFinal(p);
                    e.confPaciente = confLinha;
                }
            }
            if (e.prontuario.isEmpty()) {
                String pr = grupo(PRONTUARIO, linha);
                if (!pr.isEmpty()) {
                    e.prontuario = pr;
                    e.confPront = confLinha;
                }
            }
            if (e.dataNascimento.isEmpty()) e.dataNascimento = grupo(NASCIMENTO, linha);

            if (e.convenioCodigo.isEmpty()) {
                Matcher cc = COD_CONV_PLANO.matcher(linha);
                if (cc.find()) {
                    e.convenioCodigo = cc.group(1).trim();
                    e.convenio = limparPontuacaoFinal(cc.group(2));
                    e.confConv = confLinha;
                    if (e.plano.isEmpty()) {
                        e.plano = limparPontuacaoFinal(cc.group(3));
                        e.confPlano = confLinha;
                    }
                } else {
                    Matcher cc2 = COD_CONV_SEM_PLANO.matcher(linha);
                    if (cc2.find()) {
                        e.convenioCodigo = cc2.group(1).trim();
                        e.convenio = limparPontuacaoFinal(cc2.group(2));
                        e.confConv = confLinha;
                    }
                }
            }
            if (e.convenio.isEmpty()) {
                String c = grupo(CONVENIO, linha);
                if (!c.isEmpty()) {
                    e.convenio = limparPontuacaoFinal(c);
                    e.confConv = confLinha;
                }
            }
            if (e.plano.isEmpty()) {
                String pl = grupo(PLANO, linha);
                if (!pl.isEmpty()) {
                    e.plano = limparPontuacaoFinal(pl);
                    e.confPlano = confLinha;
                }
            }
            if (e.carteirinha.isEmpty()) {
                String cart = grupo(CART_ROTULO, linha).replace(" ", "");
                if (cart.isEmpty() && linha.toLowerCase(Locale.ROOT).contains("cart")) {
                    cart = grupo(CARTEIRINHA, linha).replace(" ", "");
                }
                if (!cart.isEmpty()) {
                    e.carteirinha = cart;
                    e.confCart = confLinha;
                }
            }
            if (e.guia.isEmpty()) e.guia = grupo(GUIA, linha);
            if (e.senha.isEmpty()) e.senha = grupo(SENHA, linha);
            if (e.procedimento.isEmpty()) e.procedimento = limparPontuacaoFinal(grupo(PROCEDIMENTO, linha));
            if (e.medicoSolicitante.isEmpty()) e.medicoSolicitante = limparPontuacaoFinal(grupo(MEDICO_SOL, linha));
            if (e.filiacao.isEmpty()) e.filiacao = limparPontuacaoFinal(grupo(FILIACAO, linha));
        }

        // Modelo internacao/ECG: o nome do paciente vem sem rotulo, imediatamente acima de "Nome Social:"
        if (e.paciente.isEmpty()) {
            CaixaTexto candidato = encontrarPacienteSemRotulo(ancora, bloco, caixaNomeSocial);
            if (candidato != null) {
                e.paciente = limparPontuacaoFinal(candidato.texto());
                e.confPaciente = candidato.confianca();
            }
        }

        // Limpa eventual "Nr.Guia" ou "Apos" que vazou no final do procedimento/medico
        if (e.procedimento.contains("Apos:")) e.procedimento = e.procedimento.substring(0, e.procedimento.indexOf("Apos:")).trim();
        return e;
    }

    private static CaixaTexto encontrarPacienteSemRotulo(CaixaTexto ancora, List<CaixaTexto> bloco, CaixaTexto nomeSocial) {
        if (nomeSocial != null) {
            CaixaTexto melhor = null;
            int menorDist = Integer.MAX_VALUE;
            for (CaixaTexto c : bloco) {
                if (c == nomeSocial || c == ancora) continue;
                if (c.y() >= nomeSocial.y() + 5) continue;
                if (Math.abs(c.x() - nomeSocial.x()) > Math.max(80, nomeSocial.w())) continue;
                if (LINHA_ROTULO.matcher(c.texto()).matches()) continue;
                if (!pareceNomePessoa(c.texto())) continue;
                int dist = nomeSocial.y() - c.y();
                if (dist > 0 && dist < menorDist) {
                    menorDist = dist;
                    melhor = c;
                }
            }
            if (melhor != null) return melhor;
        }
        // Fallback: caixa com cara de nome de pessoa logo abaixo da ancora (ignorando anotacoes a direita)
        int limiteDir = Math.max(ancora.xFim() + 40, ancora.x() + 360);
        return bloco.stream()
                .filter(c -> c != ancora && c.y() > ancora.y() && c.x() < limiteDir)
                .filter(c -> !LINHA_ROTULO.matcher(c.texto()).matches())
                .filter(c -> pareceNomePessoa(c.texto()))
                .max(Comparator.comparingDouble(CaixaTexto::confianca))
                .orElse(null);
    }

    static boolean nomeSuspeitoImpressao(String nome) {
        if (nome == null || nome.isBlank()) return false;
        String[] partes = nome.trim().split("\\s+");
        if (partes.length < 2) return false;
        // Falha vertical da impressora termica quebra o primeiro nome (ex.: "An ta Maria" ou "M aria")
        String p0 = partes[0];
        String p1 = partes[1];
        if (p0.length() == 1 && !p0.endsWith(".")) return true;
        if (p0.length() == 2 && p1.length() <= 2 && !PREPOSICOES_NOME.contains(p1.toUpperCase(Locale.ROOT))) return true;
        return false;
    }

    static boolean pareceNomePessoa(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.length() < 5 || t.length() > 80) return false;
        if (t.contains(":") || t.matches(".*\\d.*")) return false;
        if (NAO_E_NOME_PESSOA.matcher(t).matches()) return false;
        String[] palavras = t.split("\\s+");
        if (palavras.length < 2 || palavras.length > 9) return false;
        long letras = t.chars().filter(Character::isLetter).count();
        return letras >= 5 && letras >= t.replace(" ", "").length() * 0.85;
    }

    private static List<List<CaixaTexto>> agruparLinhasVisuais(List<CaixaTexto> caixas) {
        List<CaixaTexto> ordenadas = new ArrayList<>(caixas);
        ordenadas.sort(Comparator.comparingInt(CaixaTexto::centroY).thenComparingInt(CaixaTexto::x));
        List<List<CaixaTexto>> linhas = new ArrayList<>();
        for (CaixaTexto c : ordenadas) {
            if (linhas.isEmpty()) {
                linhas.add(new ArrayList<>(List.of(c)));
            } else {
                List<CaixaTexto> ult = linhas.get(linhas.size() - 1);
                int refY = ult.get(0).centroY();
                int tol = Math.max(8, Math.min(ult.get(0).h(), c.h()) / 2);
                if (Math.abs(c.centroY() - refY) <= tol) {
                    ult.add(c);
                } else {
                    linhas.add(new ArrayList<>(List.of(c)));
                }
            }
        }
        for (List<CaixaTexto> l : linhas) l.sort(Comparator.comparingInt(CaixaTexto::x));
        return linhas;
    }

    private static void validarCruzadoNaFolha(List<EtiquetaEmConstrucao> lista) {
        // Primeiro reconcilia nrAtendimento entre etiquetas repetidas do mesmo prontuario ou paciente+nascimento na mesma folha
        Map<String, List<EtiquetaEmConstrucao>> porPessoa = new LinkedHashMap<>();
        for (EtiquetaEmConstrucao e : lista) {
            String chave = null;
            if (!e.prontuario.isEmpty() && e.prontuario.length() >= 5) {
                chave = "P:" + e.prontuario;
            } else if (!e.paciente.isBlank() && !e.dataNascimento.isBlank()) {
                chave = "N:" + AprendizadoOcrService.normalizarChave(e.paciente) + "|" + e.dataNascimento;
            }
            if (chave != null) {
                porPessoa.computeIfAbsent(chave, k -> new ArrayList<>()).add(e);
            }
        }
        // Prefixo mais frequente dos atendimentos da folha (ex.: "583") ajuda a desempatar 1 digito errado
        String prefixoComum = prefixoMaisFrequente(lista);
        for (List<EtiquetaEmConstrucao> grupo : porPessoa.values()) {
            if (grupo.size() < 2) continue;
            EtiquetaEmConstrucao melhorAtend = grupo.stream()
                    .filter(x -> SO_NUMERO_ATEND.matcher(x.nrAtendimento).matches())
                    .max(Comparator.comparingInt((EtiquetaEmConstrucao x) -> (!prefixoComum.isEmpty() && x.nrAtendimento.startsWith(prefixoComum)) ? 1 : 0)
                            .thenComparingDouble(x -> x.confAtend))
                    .orElse(null);
            if (melhorAtend != null) {
                for (EtiquetaEmConstrucao e : grupo) {
                    if (e.nrAtendimento.isEmpty() || (!e.barcodeConfirmado && !e.nrAtendimento.equals(melhorAtend.nrAtendimento)
                            && AprendizadoOcrService.levenshtein(e.nrAtendimento, melhorAtend.nrAtendimento) <= 1)) {
                        e.nrAtendimento = melhorAtend.nrAtendimento;
                        e.confAtend = Math.max(e.confAtend, melhorAtend.confAtend);
                    }
                }
            }
        }

        Map<String, List<EtiquetaEmConstrucao>> porChave = new LinkedHashMap<>();
        for (EtiquetaEmConstrucao e : lista) {
            String chave = SO_NUMERO_ATEND.matcher(e.nrAtendimento).matches()
                    ? "A:" + e.nrAtendimento
                    : (!e.prontuario.isEmpty() ? "P:" + e.prontuario : null);
            if (chave != null) porChave.computeIfAbsent(chave, k -> new ArrayList<>()).add(e);
        }
        for (List<EtiquetaEmConstrucao> grupo : porChave.values()) {
            if (grupo.size() < 2) continue;
            // Escolhe os valores de maior confianca / mais completos dentro do grupo
            EtiquetaEmConstrucao melhorPac = grupo.stream().filter(x -> !x.paciente.isBlank())
                    .max(Comparator.comparingDouble(x -> x.confPaciente)).orElse(null);
            EtiquetaEmConstrucao melhorConv = grupo.stream().filter(x -> !x.convenio.isBlank())
                    .max(Comparator.comparingDouble(x -> x.confConv)).orElse(null);
            EtiquetaEmConstrucao melhorPlano = grupo.stream().filter(x -> !x.plano.isBlank())
                    .max(Comparator.comparingDouble(x -> x.confPlano)).orElse(null);
            EtiquetaEmConstrucao melhorCart = grupo.stream().filter(x -> !x.carteirinha.isBlank())
                    .max(Comparator.comparingDouble((EtiquetaEmConstrucao x) -> x.confCart)
                            .thenComparingInt(x -> x.carteirinha.length())).orElse(null);
            String melhorPront = grupo.stream().map(x -> x.prontuario).filter(s -> !s.isBlank()).findFirst().orElse("");
            String melhorNasc = grupo.stream().map(x -> x.dataNascimento).filter(s -> !s.isBlank()).findFirst().orElse("");
            String melhorProc = grupo.stream().map(x -> x.procedimento).filter(s -> !s.isBlank())
                    .max(Comparator.comparingInt(String::length)).orElse("");
            String melhorMed = grupo.stream().map(x -> x.medicoSolicitante).filter(s -> !s.isBlank())
                    .max(Comparator.comparingInt(String::length)).orElse("");

            for (EtiquetaEmConstrucao e : grupo) {
                if (melhorPac != null && (e.paciente.isBlank() || e.confPaciente < 0.85)) {
                    e.paciente = melhorPac.paciente;
                    e.confPaciente = Math.max(e.confPaciente, melhorPac.confPaciente);
                }
                if (melhorConv != null && (e.convenio.isBlank() || e.confConv < 0.88)) {
                    e.convenio = melhorConv.convenio;
                    if (e.convenioCodigo.isBlank()) e.convenioCodigo = melhorConv.convenioCodigo;
                }
                if (melhorPlano != null && (e.plano.isBlank() || e.confPlano < 0.88)) e.plano = melhorPlano.plano;
                if (melhorCart != null && (e.carteirinha.isBlank() || e.confCart < 0.85)) e.carteirinha = melhorCart.carteirinha;
                if (e.prontuario.isBlank()) e.prontuario = melhorPront;
                if (e.dataNascimento.isBlank()) e.dataNascimento = melhorNasc;
                if (e.procedimento.isBlank()) e.procedimento = melhorProc;
                if (e.medicoSolicitante.isBlank()) e.medicoSolicitante = melhorMed;
            }
        }
    }

    private static String prefixoMaisFrequente(List<EtiquetaEmConstrucao> lista) {
        Map<String, Integer> cont = new HashMap<>();
        for (EtiquetaEmConstrucao e : lista) {
            if (e.nrAtendimento.length() >= 3) {
                cont.merge(e.nrAtendimento.substring(0, 3), 1, Integer::sum);
            }
        }
        return cont.entrySet().stream()
                .filter(en -> en.getValue() >= 2)
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("");
    }

    private static ExtratorEtiquetasOcr.Cabecalho extrairCabecalho(List<CaixaTexto> topo) {
        if (topo.isEmpty()) return null;
        String tudo = topo.stream()
                .sorted(Comparator.comparingInt(CaixaTexto::y).thenComparingInt(CaixaTexto::x))
                .map(CaixaTexto::texto)
                .reduce((a, b) -> a + " " + b).orElse("");
        String norm = Normalizer.normalize(tudo, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toUpperCase(Locale.ROOT);
        String tipoAgenda = "";
        if (norm.contains("ECOCARDIOGRAMA")) tipoAgenda = "Ecocardiograma";
        else if (norm.matches(".*\\bECG\\b.*")) tipoAgenda = "ECG";
        else if (norm.contains("HOLTER")) tipoAgenda = "Holter";
        else if (norm.contains("MAPA")) tipoAgenda = "MAPA";
        else if (norm.contains("ERGOM")) tipoAgenda = "Teste Ergometrico";

        String periodo = "";
        if (norm.contains("MANHA")) periodo = "MANHA";
        else if (norm.contains("TARDE")) periodo = "TARDE";
        else if (norm.contains("NOITE")) periodo = "NOITE";
        else if (norm.contains("INTEGRAL")) periodo = "INTEGRAL";

        if (tipoAgenda.isEmpty() && periodo.isEmpty()) return null;
        return new ExtratorEtiquetasOcr.Cabecalho("", "", periodo, tipoAgenda, "");
    }

    private static int maxX(List<CaixaTexto> caixas) { return caixas.stream().mapToInt(CaixaTexto::xFim).max().orElse(1000); }
    private static int maxY(List<CaixaTexto> caixas) { return caixas.stream().mapToInt(CaixaTexto::yFim).max().orElse(1000); }
    private static String grupo(Pattern p, String l) { Matcher m = p.matcher(l); return m.find() ? m.group(1).trim() : ""; }
    private static String limparPontuacaoFinal(String s) { return s == null ? "" : s.trim().replaceAll("[.,;:\\-]+$", "").trim(); }
    private static String limitar(String v, int max) { return v == null ? "" : (v.length() > max ? v.substring(0, max) : v); }
}
