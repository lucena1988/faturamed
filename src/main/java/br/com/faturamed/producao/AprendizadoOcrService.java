package br.com.faturamed.producao;

import java.text.Normalizer;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Aprendizado continuo local de OCR, 100% compativel com a LGPD:
 * memoriza apenas termos estruturais (convenios, codigos de convenio, planos, procedimentos e medicos solicitantes)
 * e metricas agregadas de acuracia — nunca armazena dados pessoais de pacientes.
 */
@Service
public class AprendizadoOcrService {
    public static final Set<String> CAMPOS_PERMITIDOS = Set.of(
            "CONVENIO", "CONVENIO_CODIGO", "PLANO", "PROCEDIMENTO", "MEDICO_SOLICITANTE");

    public record CorrecaoCampo(String campo, String origem, String correto) {}
    public record FeedbackOcr(Long loteId, Long hospitalId, String motor, int etiquetasLidas, int etiquetasFinais,
            int etiquetasSemAjuste, int camposCorrigidos, int barcodesLidos, int correcoesAutomaticas, int tempoMs,
            List<CorrecaoCampo> correcoes) {}
    public record ResultadoAplicacao(List<ProducaoService.Item> itens, int correcoesAplicadas) {}
    public record ResumoMetricas(int totalLotes, int totalEtiquetasLidas, int totalSemAjuste,
            double taxaAcertoSemAjuste, int regrasAprendidas) {}

    private static final List<String> CONVENIOS_BASE = List.of(
            "BRADESCO SEGUR", "BRADESCO OPERAD", "Sul America", "Advance", "Porto Saude",
            "Amil", "Notre Dame", "Cabesp", "Central Nacional Unimed", "Unimed", "Omint", "Care Plus", "Mediservice");
    private static final List<String> PLANOS_BASE = List.of(
            "Nacional", "Nacional Plus", "Nacional III", "Rede Nacional", "Especial 100",
            "Especial 1", "Especial Vital", "ESPECIAL CH", "ESPECIAL FEMSA", "ESPECIAL NACIONAL",
            "Gold", "Ouro Mais", "Premium 900", "ADAPTADO MASTER", "ADAPTADO CONTRATO ANUAL", "Cabesp");

    private final JdbcTemplate jdbc;

    public AprendizadoOcrService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Aplica normalizacao base + dicionario aprendido do hospital (e global) sobre os itens lidos pelo OCR. */
    @Transactional(readOnly = true)
    public ResultadoAplicacao aplicar(Long hospitalId, List<ProducaoService.Item> itens) {
        if (itens == null || itens.isEmpty()) return new ResultadoAplicacao(List.of(), 0);
        Dicionario dict = carregarDicionario(hospitalId);
        List<ProducaoService.Item> saida = new ArrayList<>(itens.size());
        int totalCorrecoes = 0;

        for (ProducaoService.Item it : itens) {
            int antes = totalCorrecoes;
            String codigo = limpar(it.convenioCodigo());
            String convenio = limpar(it.convenio());
            String plano = limpar(it.plano());
            String proc = limpar(it.procedimento());
            String medico = limpar(it.medicoSolicitante());

            // 1. Codigo de convenio -> nome exato aprendido
            String convPorCodigo = codigo.isEmpty() ? null : dict.exato("CONVENIO_CODIGO", codigo);
            if (convPorCodigo != null && (convenio.isEmpty() || !normalizarChave(convenio).equals(normalizarChave(convPorCodigo)))) {
                convenio = convPorCodigo;
                totalCorrecoes++;
            } else {
                String novoConv = corrigirCampo(dict, "CONVENIO", limparConvenioBase(convenio), CONVENIOS_BASE);
                if (!novoConv.equals(convenio)) { convenio = novoConv; totalCorrecoes++; }
            }

            String novoPlano = corrigirCampo(dict, "PLANO", limparPlanoBase(plano), PLANOS_BASE);
            if (!novoPlano.equals(plano)) { plano = novoPlano; totalCorrecoes++; }

            String novoProc = corrigirCampo(dict, "PROCEDIMENTO", limparProcedimentoBase(proc), List.of());
            if (!novoProc.equals(proc)) { proc = novoProc; totalCorrecoes++; }

            String novoMed = corrigirCampo(dict, "MEDICO_SOLICITANTE", medico, List.of());
            if (!novoMed.equals(medico)) { medico = novoMed; totalCorrecoes++; }

            if (totalCorrecoes == antes) {
                saida.add(it);
            } else {
                saida.add(new ProducaoService.Item(
                        it.id(), it.nrAtendimento(), it.dataHoraAtendimento(), it.paciente(), it.prontuario(),
                        it.dataNascimento(), it.filiacao(), convenio, codigo, plano, it.carteirinha(),
                        it.guia(), it.senha(), it.nrPrescricao(), proc, medico, it.origem(),
                        it.pendenteRevisao(), it.medicoId(), it.exameId(), it.dataRealizacao()));
            }
        }
        return new ResultadoAplicacao(saida, totalCorrecoes);
    }

    /** Aprende automaticamente a partir de um lote marcado como CONFERIDO (sem guardar dados de pacientes). */
    @Transactional
    public int aprenderDoLoteConferido(Long hospitalId, List<ProducaoService.Item> itens) {
        if (itens == null || itens.isEmpty()) return 0;
        int aprendidas = 0;
        for (ProducaoService.Item it : itens) {
            String cod = limpar(it.convenioCodigo());
            String conv = limpar(it.convenio());
            if (!cod.isEmpty() && !conv.isEmpty()) {
                memorizar(hospitalId, "CONVENIO_CODIGO", cod, conv);
                aprendidas++;
            }
            if (!conv.isEmpty()) { memorizar(hospitalId, "CONVENIO", conv, conv); aprendidas++; }
            String plano = limpar(it.plano());
            if (!plano.isEmpty()) { memorizar(hospitalId, "PLANO", plano, plano); aprendidas++; }
            String proc = limpar(it.procedimento());
            if (!proc.isEmpty()) { memorizar(hospitalId, "PROCEDIMENTO", proc, proc); aprendidas++; }
            String med = limpar(it.medicoSolicitante());
            if (!med.isEmpty()) { memorizar(hospitalId, "MEDICO_SOLICITANTE", med, med); aprendidas++; }
        }
        return aprendidas;
    }

    /** Registra correcoes estruturais feitas pelo operador e metricas agregadas de acuracia do lote. */
    @Transactional
    public void registrarFeedback(FeedbackOcr feedback) {
        if (feedback == null) return;
        if (feedback.correcoes() != null) {
            for (CorrecaoCampo c : feedback.correcoes()) {
                if (c == null || c.campo() == null) continue;
                String campo = c.campo().trim().toUpperCase(Locale.ROOT);
                if (!CAMPOS_PERMITIDOS.contains(campo)) continue;
                String origem = limpar(c.origem());
                String correto = limpar(c.correto());
                if (origem.isEmpty() || correto.isEmpty()) continue;
                memorizar(feedback.hospitalId(), campo, origem, correto);
                // Tambem reforca o valor canonico
                if (!"CONVENIO_CODIGO".equals(campo)) {
                    memorizar(feedback.hospitalId(), campo, correto, correto);
                }
            }
        }
        if (feedback.etiquetasLidas() > 0 || feedback.etiquetasFinais() > 0) {
            String motor = limpar(feedback.motor());
            if (motor.isEmpty()) motor = "rapidocr";
            jdbc.update("""
                    insert into ocr_metrica_lote(lote_id, hospital_id, motor, etiquetas_lidas, etiquetas_finais,
                        etiquetas_sem_ajuste, campos_corrigidos, barcodes_lidos, correcoes_automaticas, tempo_ms)
                    values(?,?,?,?,?,?,?,?,?,?)""",
                    feedback.loteId(), feedback.hospitalId(), limitar(motor, 30),
                    Math.max(0, feedback.etiquetasLidas()), Math.max(0, feedback.etiquetasFinais()),
                    Math.max(0, feedback.etiquetasSemAjuste()), Math.max(0, feedback.camposCorrigidos()),
                    Math.max(0, feedback.barcodesLidos()), Math.max(0, feedback.correcoesAutomaticas()),
                    Math.max(0, feedback.tempoMs()));
        }
    }

    @Transactional(readOnly = true)
    public ResumoMetricas resumoMetricas(Long hospitalId) {
        String filtro = hospitalId == null ? "" : " where hospital_id = ?";
        Object[] args = hospitalId == null ? new Object[0] : new Object[]{hospitalId};
        Map<String, Object> m = jdbc.queryForMap("""
                select count(*) lotes,
                       coalesce(sum(etiquetas_lidas), 0) lidas,
                       coalesce(sum(etiquetas_sem_ajuste), 0) sem_ajuste
                from ocr_metrica_lote""" + filtro, args);
        Integer regras = jdbc.queryForObject(
                hospitalId == null
                        ? "select count(*) from ocr_correcao_aprendida"
                        : "select count(*) from ocr_correcao_aprendida where hospital_id is null or hospital_id = ?",
                Integer.class, args);
        int lotes = ((Number) m.get("lotes")).intValue();
        int lidas = ((Number) m.get("lidas")).intValue();
        int semAjuste = ((Number) m.get("sem_ajuste")).intValue();
        double taxa = lidas > 0 ? Math.round((semAjuste * 1000.0) / lidas) / 10.0 : 0.0;
        return new ResumoMetricas(lotes, lidas, semAjuste, taxa, regras == null ? 0 : regras);
    }

    private void memorizar(Long hospitalId, String campo, String origem, String correto) {
        String chave = "CONVENIO_CODIGO".equals(campo) ? origem.replaceAll("\\s+", "") : normalizarChave(origem);
        if (chave.isEmpty()) return;
        jdbc.update("""
                insert into ocr_correcao_aprendida(hospital_id, campo, chave_origem, valor_correto, ocorrencias, atualizado_em)
                values(?,?,?,?,1,now())
                on conflict (coalesce(hospital_id, 0), campo, chave_origem)
                do update set valor_correto = excluded.valor_correto,
                              ocorrencias = ocr_correcao_aprendida.ocorrencias + 1,
                              atualizado_em = now()""",
                hospitalId, campo, limitar(chave, 200), limitar(correto, 200));
    }

    private Dicionario carregarDicionario(Long hospitalId) {
        Dicionario dict = new Dicionario();
        // 1. Regras explicitas (globais primeiro, depois especificas do hospital para sobrescrever)
        List<Map<String, Object>> regras = hospitalId == null
                ? jdbc.queryForList("""
                        select hospital_id, campo, chave_origem, valor_correto
                        from ocr_correcao_aprendida where hospital_id is null
                        order by ocorrencias asc""")
                : jdbc.queryForList("""
                        select hospital_id, campo, chave_origem, valor_correto
                        from ocr_correcao_aprendida
                        where hospital_id is null or hospital_id = ?
                        order by case when hospital_id is null then 0 else 1 end, ocorrencias asc""", hospitalId);
        for (Map<String, Object> r : regras) {
            dict.registrar((String) r.get("campo"), (String) r.get("chave_origem"), (String) r.get("valor_correto"));
        }
        // 2. Vocabulario historico de lotes ja conferidos/enviados (sem PII)
        String sqlHist = """
                select i.convenio_codigo, i.convenio, i.plano, i.procedimento, i.medico_solicitante
                from producao_item i join producao_lote l on l.id = i.lote_id
                where l.status in ('CONFERIDO', 'ENVIADO')"""
                + (hospitalId == null ? "" : " and l.hospital_id = ?")
                + " order by l.id desc limit 400";
        List<Map<String, Object>> hist = hospitalId == null
                ? jdbc.queryForList(sqlHist)
                : jdbc.queryForList(sqlHist, hospitalId);
        for (Map<String, Object> r : hist) {
            String cod = limpar((String) r.get("convenio_codigo"));
            String conv = limpar((String) r.get("convenio"));
            if (!cod.isEmpty() && !conv.isEmpty()) dict.registrarSeAusente("CONVENIO_CODIGO", cod, conv);
            if (!conv.isEmpty()) dict.adicionarCanonico("CONVENIO", conv);
            String plano = limpar((String) r.get("plano"));
            if (!plano.isEmpty()) dict.adicionarCanonico("PLANO", plano);
            String proc = limpar((String) r.get("procedimento"));
            if (!proc.isEmpty()) dict.adicionarCanonico("PROCEDIMENTO", proc);
            String med = limpar((String) r.get("medico_solicitante"));
            if (!med.isEmpty()) dict.adicionarCanonico("MEDICO_SOLICITANTE", med);
        }
        return dict;
    }

    private static String corrigirCampo(Dicionario dict, String campo, String valor, List<String> basePadrao) {
        if (valor == null || valor.isBlank()) return "";
        String chave = normalizarChave(valor);
        // 1. Mapeamento exato aprendido
        String exato = dict.exato(campo, chave);
        if (exato != null) return exato;

        // 2. Fuzzy match contra vocabulario canonico aprendido + base padrao
        List<String> candidatos = new ArrayList<>(dict.canonicos(campo));
        candidatos.addAll(basePadrao);
        String melhor = null;
        double melhorSim = 0.0;
        for (String cand : candidatos) {
            double sim = similaridade(chave, normalizarChave(cand));
            if (sim > melhorSim) {
                melhorSim = sim;
                melhor = cand;
            }
        }
        if (melhor != null && melhorSim >= 0.78) {
            return melhor;
        }
        return valor;
    }

    static String limparConvenioBase(String s) {
        if (s == null || s.isBlank()) return "";
        String r = s.trim();
        r = r.replaceAll("(?i)\\bB[RFAA]{1,2}ADESC[O0]\\s*SE[GQOU]{1,2}UR\\b", "BRADESCO SEGUR");
        r = r.replaceAll("(?i)\\bB[RFAA]{1,2}ADESC[O0]\\s*OPERAD\\b", "BRADESCO OPERAD");
        r = r.replaceAll("(?i)\\bS[uuiat][li1t]\\s*Amer[il1o][ce][an]\\b", "Sul America");
        r = r.replaceAll("(?i)\\bAdvang[eo]\\b", "Advance");
        r = r.replaceAll("(?i)\\bPor[tl]o\\s*Saud[en]\\b", "Porto Saude");
        return r.trim();
    }

    static String limparPlanoBase(String s) {
        if (s == null || s.isBlank()) return "";
        String r = s.trim();
        r = r.replaceAll("(?i)\\bNac[li1]on[ae]l\\b", "Nacional");
        r = r.replaceAll("(?i)\\bEsp[e8g][sc][il1][ae]l\\b", "Especial");
        r = r.replaceAll("(?i)\\b[OQ]uro\\s*Ma[il1]s\\b", "Ouro Mais");
        r = r.replaceAll("(?i)\\b[AR]ede\\s*[NM]ac[li1]ona[l1]?\\b", "Rede Nacional");
        return r.trim();
    }

    static String limparProcedimentoBase(String s) {
        if (s == null || s.isBlank()) return "";
        String r = s.trim();
        r = r.replaceAll("(?i)Card[il1]o[il1]og[il1]a", "Cardiologia");
        r = r.replaceAll("(?i)\\(TM\\)", "(ITM)");
        return r.trim();
    }

    static String normalizarChave(String s) {
        if (s == null) return "";
        String semAcento = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return semAcento.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    static double similaridade(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        if (a.equals(b)) return 1.0;
        int max = Math.max(a.length(), b.length());
        int dist = levenshtein(a, b);
        return 1.0 - ((double) dist / max);
    }

    static int levenshtein(String a, String b) {
        int m = a.length(), n = b.length();
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= n; j++) {
                int custo = (ca == b.charAt(j - 1)) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + custo);
            }
            int[] tmp = prev; prev = curr; curr = tmp;
        }
        return prev[n];
    }

    private static String limpar(String s) { return s == null ? "" : s.trim(); }
    private static String limitar(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }

    private static final class Dicionario {
        private final Map<String, Map<String, String>> exatos = new HashMap<>();
        private final Map<String, Set<String>> canonicos = new HashMap<>();

        void registrar(String campo, String chave, String valor) {
            if (campo == null || chave == null || valor == null || valor.isBlank()) return;
            exatos.computeIfAbsent(campo, k -> new HashMap<>()).put(chave, valor);
            if (!"CONVENIO_CODIGO".equals(campo)) adicionarCanonico(campo, valor);
        }

        void registrarSeAusente(String campo, String chave, String valor) {
            exatos.computeIfAbsent(campo, k -> new HashMap<>()).putIfAbsent(chave, valor);
        }

        void adicionarCanonico(String campo, String valor) {
            canonicos.computeIfAbsent(campo, k -> new LinkedHashSet<>()).add(valor);
        }

        String exato(String campo, String chave) {
            return exatos.getOrDefault(campo, Map.of()).get(chave);
        }

        Set<String> canonicos(String campo) {
            return canonicos.getOrDefault(campo, Set.of());
        }
    }
}
