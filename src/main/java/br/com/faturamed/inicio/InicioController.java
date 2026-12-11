package br.com.faturamed.inicio;

import br.com.faturamed.conciliacao.ConciliacaoUnicaService;
import br.com.faturamed.conciliacao.ConciliadorVisitas;
import br.com.faturamed.conciliacao.RevisaoVisitasService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Resumo rapido de pendencias exibido na tela de inicio (inicio.html). */
@RestController
public class InicioController {
    private final JdbcTemplate jdbc;
    private final RevisaoVisitasService revisoes;
    private final ConciliacaoUnicaService conciliacao;
    public InicioController(JdbcTemplate jdbc, RevisaoVisitasService revisoes, ConciliacaoUnicaService conciliacao) {
        this.jdbc = jdbc; this.revisoes = revisoes; this.conciliacao = conciliacao;
    }

    /**
     * Periodo informado na tela como numero + unidade: "30m" (minutos), "2h" (horas) ou "15d" (dias).
     * Cada unidade tem um limite para o grafico nao ficar com barras demais.
     */
    public record Periodo(int quantidade, char unidade) {
        private static final Pattern FORMATO = Pattern.compile("(\\d{1,4})([mhd])");
        public static Periodo ler(String texto, Periodo padrao) {
            if (texto == null || texto.isBlank()) return padrao;
            var m = FORMATO.matcher(texto.trim().toLowerCase());
            if (!m.matches()) return padrao;
            char u = m.group(2).charAt(0);
            int max = switch (u) { case 'm' -> 120; case 'h' -> 72; default -> 90; };
            return new Periodo(Math.max(1, Math.min(max, Integer.parseInt(m.group(1)))), u);
        }
        /** Duracao do periodo em minutos (usada em "now() - N minutos"). */
        public long minutos() { return switch (unidade) { case 'm' -> quantidade; case 'h' -> quantidade * 60L; default -> quantidade * 1440L; }; }
        String passo() { return switch (unidade) { case 'm' -> "minute"; case 'h' -> "hour"; default -> "day"; }; }
    }

    @GetMapping("/api/inicio/resumo")
    public Map<String, Object> resumo(@RequestParam(required = false) String producao,
            @RequestParam(required = false) String visitas,
            @RequestParam(required = false) String lotes,
            @RequestParam(required = false) String chamados) throws Exception {
        var periodoProducao = Periodo.ler(producao, new Periodo(15, 'd'));
        var r = new LinkedHashMap<String, Object>();
        // mesma regra do Dashboard: visitas nao pagas do relatorio mais recente (com revisoes aplicadas)
        List<Long> ultimo = jdbc.queryForList("select max(id) from conciliacao_visitas", Long.class);
        long atencao = 0, divergentes = 0, pagas = 0; String hospital = null;
        if (!ultimo.isEmpty() && ultimo.get(0) != null) {
            var relatorio = revisoes.carregar(ultimo.get(0)).atual();
            hospital = relatorio.hospital();
            for (var v : relatorio.visitas()) {
                if (v.status() == ConciliadorVisitas.Status.EXCLUIDA) continue;
                if (v.status() != ConciliadorVisitas.Status.PAGA) atencao++; else pagas++;
                if (v.status() == ConciliadorVisitas.Status.DIVERGENTE) divergentes++;
            }
        }
        r.put("visitasAtencao", atencao);
        r.put("visitasDivergentes", divergentes);
        r.put("relatorioHospital", hospital);
        var periodoVisitas = Periodo.ler(visitas, null);
        if (periodoVisitas != null) ciclo(r, periodoVisitas);
        r.put("chamadosAbertos", contar("select count(*) from chamado_suporte where status in ('ABERTO','EM_ATENDIMENTO','AGUARDANDO_USUARIO')"));
        r.put("chamadosBloqueados", contar("select count(*) from chamado_suporte where bloqueado and status in ('ABERTO','EM_ATENDIMENTO','AGUARDANDO_USUARIO')"));
        r.put("lotesPendentes", contar("select count(*) from producao_lote where status <> 'ENVIADO'"));
        r.put("solicitacoesPendentes", contar("select count(*) from solicitacao_medico where resposta is null"));
        // dados dos graficos da tela de inicio
        r.put("visitasPagas", pagas);
        r.put("visitasPendentes", atencao - divergentes);
        r.put("lotesPorStatus", agruparNoPeriodo("producao_lote", lotes));
        r.put("chamadosPorStatus", agruparNoPeriodo("chamado_suporte", chamados));
        r.put("chamadosSla", slaChamados(chamados));
        var ivProducao = intervalo(producao);
        if (ivProducao != null) { r.put("agrupamentoProducao", porMes(ivProducao) ? "mes" : "dia"); r.put("lotesPorDia", serieProducao(ivProducao)); }
        else r.put("lotesPorDia", serieProducao(periodoProducao));
        return r;
    }

    /**
     * Situacao do procedimento, a mesma do modulo Fechamento Faturado (ConciliacaoUnicaService.faturamento):
     * decisao diferente de ORIGINAL/VISITA_DISTINTA vai para "outros"; com producao, reserva ou vinculo e "conciliado";
     * o resto aguarda producao.
     */
    static final String SITUACAO_FF = """
            case when v.decisao not in ('ORIGINAL','VISITA_DISTINTA') then 'outros'
                 when exists (select 1 from producao_visita p where p.hospital_visita_id = v.id)
                   or exists (select 1 from reserva_base_hospitalar r where r.visita_id = v.id)
                   or exists (select 1 from vinculo_base_hospitalar b where b.visita_id = v.id) then 'conciliado'
                 else 'aguardando' end""";

    /**
     * Fechamento Faturado: procedimentos da base hospitalar por intervalo e situacao
     * (conciliado, aguardando producao, divergente), com filtro de hospital e de exame/procedimento.
     * exame: vazio (todos), "tipo:EXAME" (todos de um tipo) ou "cod:40101010" (procedimento especifico).
     * periodo "tudo" agrupa por mes desde o primeiro procedimento. Em dias usa a data do procedimento;
     * em horas e minutos, o momento da importacao do arquivo.
     */
    private static final Pattern INTERVALO = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})_(\\d{4}-\\d{2}-\\d{2})");

    @GetMapping("/api/inicio/fechamento-faturado")
    public Map<String, Object> fechamentoFaturado(@RequestParam(required = false) String periodo,
            @RequestParam(required = false) Long hospitalId, @RequestParam(required = false) String exame) {
        var p = Periodo.ler(periodo, new Periodo(15, 'd'));
        var filtro = new StringBuilder();
        List<Object> args = new java.util.ArrayList<>();
        if (hospitalId != null) { filtro.append(" and v.hospital_id = ?"); args.add(hospitalId); }
        String ex = exame == null ? "" : exame.trim();
        if (ex.startsWith("tipo:")) { filtro.append(" and v.tipo_procedimento = ?"); args.add(ex.substring(5).toUpperCase()); }
        else if (ex.startsWith("cod:")) {
            filtro.append(" and regexp_replace(trim(coalesce(v.campos->>'cod produto','')), '^([0-9]+)\\.0+$', '\\1') = ?");
            args.add(ex.substring(4).trim());
        }
        // Mesmas linhas do modulo: versao atual de cada registro, apenas arquivos do hospital.
        String validos = "from visita_base_hospitalar v join arquivo_base_hospitalar a on a.id = v.arquivo_atual_id"
                + " where a.tipo = 'HOSPITAL' " + filtro;
        // Datas do primeiro e do ultimo procedimento com estes filtros (ajuda quando o periodo nao tem dados).
        var limites = jdbc.queryForMap("select min(v.data_visita) as primeira, max(v.data_visita) as ultima, to_char(max(a.criado_em), 'DD/MM/YYYY HH24:MI') as ultima_importacao " + validos, args.toArray());
        var r = new LinkedHashMap<String, Object>();
        r.put("primeiraData", limites.get("primeira"));
        r.put("ultimaData", limites.get("ultima"));
        r.put("ultimaImportacao", limites.get("ultima_importacao"));
        String colunas = """
                count(base.momento) as total,
                  count(*) filter (where situacao = 'conciliado') as conciliado,
                  count(*) filter (where situacao = 'aguardando') as aguardando,
                  count(*) filter (where situacao = 'outros') as outros""";
        var tipos = new LinkedHashMap<String, Long>();
        if ("tudo".equalsIgnoreCase(Objects.toString(periodo, "").trim())) {
            r.put("agrupamento", "mes");
            if (limites.get("primeira") == null) { r.put("serie", List.of()); r.put("porTipo", tipos); return r; }
            List<Object> argsMes = new java.util.ArrayList<>(args); argsMes.add(limites.get("primeira")); argsMes.add(limites.get("ultima"));
            r.put("serie", jdbc.queryForList("""
                    with base as (select date_trunc('month', v.data_visita)::date as momento, %s as situacao %s)
                    select to_char(d, 'MM/YYYY') as dia, %s
                    from generate_series(date_trunc('month', ?::date), date_trunc('month', greatest(current_date, ?::date)), interval '1 month') d
                    left join base on base.momento = d::date group by d order by d""".formatted(SITUACAO_FF, validos, colunas), argsMes.toArray()));
            jdbc.query("select v.tipo_procedimento, count(*) " + validos + " group by 1 order by 2 desc", rs -> { tipos.put(rs.getString(1), rs.getLong(2)); }, args.toArray());
            r.put("porTipo", tipos);
            r.put("composicao", composicao(validos, args));
            return r;
        }
        // Intervalo livre "AAAA-MM-DD_AAAA-MM-DD" (de ... ate ...): dia a dia ate 92 dias, por mes acima disso.
        var iv = intervalo(periodo);
        if (iv != null) {
            var de = iv[0]; var ate = iv[1];
            boolean porMes = porMes(iv);
            r.put("agrupamento", porMes ? "mes" : "dia");
            String noIntervalo = validos + " and v.data_visita between ?::date and ?::date";
            List<Object> argsIntervalo = new java.util.ArrayList<>(args); argsIntervalo.add(de); argsIntervalo.add(ate);
            List<Object> argsSerieI = new java.util.ArrayList<>(argsIntervalo); argsSerieI.add(de); argsSerieI.add(ate);
            r.put("serie", jdbc.queryForList("""
                    with base as (select %s as momento, %s as situacao %s)
                    select to_char(d, '%s') as dia, %s
                    from generate_series(%s, %s, interval '1 %s') d
                    left join base on base.momento = d::date group by d order by d""".formatted(
                    porMes ? "date_trunc('month', v.data_visita)::date" : "v.data_visita", SITUACAO_FF, noIntervalo,
                    porMes ? "MM/YYYY" : "DD/MM", colunas,
                    porMes ? "date_trunc('month', ?::date)" : "?::date", porMes ? "date_trunc('month', ?::date)" : "?::date",
                    porMes ? "month" : "day"), argsSerieI.toArray()));
            jdbc.query("select v.tipo_procedimento, count(*) " + noIntervalo + " group by 1 order by 2 desc",
                    rs -> { tipos.put(rs.getString(1), rs.getLong(2)); }, argsIntervalo.toArray());
            r.put("porTipo", tipos);
            r.put("composicao", composicao(noIntervalo, argsIntervalo));
            return r;
        }
        boolean dias = p.unidade() == 'd';
        String momento = dias ? "v.data_visita" : "date_trunc('%s', a.criado_em)".formatted(p.passo());
        String series = dias
                ? "generate_series(current_date - (?::int - 1), current_date, interval '1 day')"
                : "generate_series(date_trunc('%1$s', now()) - (?::int - 1) * interval '1 %1$s', date_trunc('%1$s', now()), interval '1 %1$s')".formatted(p.passo());
        List<Object> argsSerie = new java.util.ArrayList<>(args); argsSerie.add(p.quantidade());
        r.put("serie", jdbc.queryForList("""
                with base as (select %s as momento, %s as situacao %s)
                select %s as dia, %s
                from %s d left join base on base.momento = d%s
                group by d order by d""".formatted(momento, SITUACAO_FF, validos, dias ? "to_char(d, 'DD/MM')" : "to_char(d, 'HH24:MI')",
                colunas, series, dias ? "::date" : ""), argsSerie.toArray()));
        List<Object> argsTipo = new java.util.ArrayList<>(args); argsTipo.add(dias ? (Object) p.quantidade() : (Object) p.minutos());
        jdbc.query("select v.tipo_procedimento, count(*) " + validos + " and "
                + (dias ? "v.data_visita >= current_date - (?::int - 1)" : "a.criado_em >= now() - ? * interval '1 minute'") + " group by 1 order by 2 desc",
                rs -> { tipos.put(rs.getString(1), rs.getLong(2)); }, argsTipo.toArray());
        r.put("porTipo", tipos);
        r.put("composicao", composicao(validos + " and " + (dias ? "v.data_visita >= current_date - (?::int - 1)" : "a.criado_em >= now() - ? * interval '1 minute'"), argsTipo));
        return r;
    }

    /**
     * Composicao por tipo: quantidade, conciliados, valor do hospital e repasse efetivo, calculado como no modulo
     * Fechamento Faturado: o da planilha (Vl. a Repassar ou Valor Tot x Regra) e, sem ele, o repasse cadastrado.
     * usa_cadastro conta as linhas sem repasse na planilha; sem_repasse, as que nem o cadastro cobre.
     */
    private List<Map<String, Object>> composicao(String validos, List<Object> args) {
        var linhas = jdbc.queryForList("select v.hospital_id, v.tipo_procedimento as tipo, " + SITUACAO_FF + " as situacao,"
                + " v.campos::text as campos_json " + validos + " order by v.hospital_id, v.id", args.toArray());
        var porTipo = new LinkedHashMap<String, Map<String, Object>>();
        var porHospital = new LinkedHashMap<Long, List<Map<String, Object>>>();
        linhas.forEach(l -> porHospital.computeIfAbsent(((Number) l.get("hospital_id")).longValue(), k -> new java.util.ArrayList<>()).add(l));
        porHospital.forEach((hospital, doHospital) -> {
            var repasses = conciliacao.repassesEfetivos(hospital, doHospital);
            for (int i = 0; i < doHospital.size(); i++) {
                var l = doHospital.get(i);
                var campos = lerCampos((String) l.get("campos_json"));
                var t = porTipo.computeIfAbsent(Objects.toString(l.get("tipo"), "OUTRO"), k -> {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("tipo", k); m.put("total", 0L); m.put("conciliado", 0L); m.put("valor", java.math.BigDecimal.ZERO);
                    m.put("repasse", java.math.BigDecimal.ZERO); m.put("usa_cadastro", 0L); m.put("sem_repasse", 0L);
                    return m;
                });
                somar(t, "total", 1L);
                if ("conciliado".equals(l.get("situacao"))) somar(t, "conciliado", 1L);
                var valor = ConciliacaoUnicaService.valorDaPlanilha(campos.get("valor tot"));
                if (valor != null) t.put("valor", ((java.math.BigDecimal) t.get("valor")).add(valor));
                if (repasses.get(i) != null) t.put("repasse", ((java.math.BigDecimal) t.get("repasse")).add(repasses.get(i)));
                else somar(t, "sem_repasse", 1L);
                if (vazio(campos.get("vl. a repassar")) && vazio(campos.get("regra"))) somar(t, "usa_cadastro", 1L);
            }
        });
        var lista = new java.util.ArrayList<Map<String, Object>>(porTipo.values());
        lista.sort((a, b) -> Long.compare((Long) b.get("total"), (Long) a.get("total")));
        return lista;
    }

    private static void somar(Map<String, Object> m, String chave, long n) { m.put(chave, (Long) m.get(chave) + n); }
    private static boolean vazio(String s) { return s == null || s.isBlank(); }
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static Map<String, String> lerCampos(String json) {
        try { return json == null ? Map.of() : JSON.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {}); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { return Map.of(); }
    }

    /**
     * Lotes por intervalo. Em dias usa a data de producao do lote; em horas e minutos usa o momento
     * em que o lote foi registrado, pois a data de producao nao tem hora.
     */
    /** Intervalo "AAAA-MM-DD_AAAA-MM-DD" (de ... ate ..., em qualquer ordem) ou null se o texto nao for um. */
    static java.time.LocalDate[] intervalo(String texto) {
        var m = INTERVALO.matcher(Objects.toString(texto, "").trim());
        if (!m.matches()) return null;
        try {
            var de = java.time.LocalDate.parse(m.group(1)); var ate = java.time.LocalDate.parse(m.group(2));
            return ate.isBefore(de) ? new java.time.LocalDate[] {ate, de} : new java.time.LocalDate[] {de, ate};
        } catch (java.time.format.DateTimeParseException e) { return null; }
    }
    /** Acima de 92 dias o grafico agrupa por mes para nao virar uma regua de barras. */
    static boolean porMes(java.time.LocalDate[] iv) { return java.time.temporal.ChronoUnit.DAYS.between(iv[0], iv[1]) + 1 > 92; }

    private List<Map<String, Object>> serieProducao(java.time.LocalDate[] iv) {
        boolean mes = porMes(iv);
        return jdbc.queryForList("""
                select to_char(d, '%s') as dia, count(l.id) as total,
                  count(l.id) filter (where l.status = 'RASCUNHO') as rascunho,
                  count(l.id) filter (where l.status = 'CONFERIDO') as conferido,
                  count(l.id) filter (where l.status = 'ENVIADO') as enviado
                from generate_series(%s, %s, interval '1 %s') d
                left join producao_lote l on %s = d::date and l.data_producao between ?::date and ?::date
                group by d order by d""".formatted(mes ? "MM/YYYY" : "DD/MM",
                mes ? "date_trunc('month', ?::date)" : "?::date", mes ? "date_trunc('month', ?::date)" : "?::date",
                mes ? "month" : "day", mes ? "date_trunc('month', l.data_producao)::date" : "l.data_producao"),
                iv[0], iv[1], iv[0], iv[1]);
    }

    private List<Map<String, Object>> serieProducao(Periodo p) {
        if (p.unidade() == 'd') return jdbc.queryForList("""
                select to_char(d, 'DD/MM') as dia, count(l.id) as total,
                  count(l.id) filter (where l.status = 'RASCUNHO') as rascunho,
                  count(l.id) filter (where l.status = 'CONFERIDO') as conferido,
                  count(l.id) filter (where l.status = 'ENVIADO') as enviado
                from generate_series(current_date - (? - 1), current_date, interval '1 day') d
                left join producao_lote l on l.data_producao = d::date
                group by d order by d""", p.quantidade());
        String passo = p.passo();
        return jdbc.queryForList("""
                select to_char(d, 'HH24:MI') as dia, count(l.id) as total,
                  count(l.id) filter (where l.status = 'RASCUNHO') as rascunho,
                  count(l.id) filter (where l.status = 'CONFERIDO') as conferido,
                  count(l.id) filter (where l.status = 'ENVIADO') as enviado
                from generate_series(date_trunc('%1$s', now()) - (? - 1) * interval '1 %1$s', date_trunc('%1$s', now()), interval '1 %1$s') d
                left join producao_lote l on date_trunc('%1$s', l.criado_em) = d
                group by d order by d""".formatted(passo), p.quantidade());
    }

    /**
     * Chamados com prazo de SLA (cancelados ficam de fora) e quantos estao ou ficaram dentro do prazo:
     * resolvido/fechado ate o prazo, ou ainda aberto e com o prazo nao vencido.
     */
    private Map<String, Long> slaChamados(String periodo) {
        var iv = intervalo(periodo); var p = iv == null ? Periodo.ler(periodo, null) : null;
        String sql = """
                select count(*) filter (where prazo_sla_em is not null) as total,
                  count(*) filter (where prazo_sla_em is not null and coalesce(resolvido_em, fechado_em, now()) <= prazo_sla_em) as no_prazo
                from chamado_suporte where status <> 'CANCELADO'""";
        var m = new LinkedHashMap<String, Long>();
        org.springframework.jdbc.core.RowCallbackHandler ler = rs -> { m.put("total", rs.getLong(1)); m.put("noPrazo", rs.getLong(2)); };
        if (iv != null) jdbc.query(sql + " and criado_em::date between ?::date and ?::date", ler, iv[0], iv[1]);
        else if (p == null) jdbc.query(sql, ler);
        else jdbc.query(sql + " and criado_em >= now() - ? * interval '1 minute'", ler, p.minutos());
        m.putIfAbsent("total", 0L); m.putIfAbsent("noPrazo", 0L);
        return m;
    }

    /** Contagem por situacao dos registros criados no periodo (sem periodo: todos). */
    private Map<String, Long> agruparNoPeriodo(String tabela, String periodo) {
        var m = new LinkedHashMap<String, Long>();
        var iv = intervalo(periodo); var p = iv == null ? Periodo.ler(periodo, null) : null;
        if (iv != null) jdbc.query("select status, count(*) from " + tabela + " where criado_em::date between ?::date and ?::date group by status",
                rs -> { m.put(rs.getString(1), rs.getLong(2)); }, iv[0], iv[1]);
        else if (p == null) jdbc.query("select status, count(*) from " + tabela + " group by status", rs -> { m.put(rs.getString(1), rs.getLong(2)); });
        else jdbc.query("select status, count(*) from " + tabela + " where criado_em >= now() - ? * interval '1 minute' group by status",
                rs -> { m.put(rs.getString(1), rs.getLong(2)); }, p.minutos());
        return m;
    }

    /** Ciclo das visitas somando as versoes atuais dos relatorios gerados no periodo. */
    private void ciclo(Map<String, Object> r, Periodo p) throws Exception {
        long pagas = 0, divergentes = 0, outras = 0;
        var ids = jdbc.queryForList("""
                select c.id from conciliacao_visitas c
                where c.criado_em >= now() - ? * interval '1 minute'
                  and not exists (select 1 from conciliacao_visitas n where n.anterior_id = c.id)""", Long.class, p.minutos());
        for (long id : ids) for (var v : revisoes.carregar(id).atual().visitas()) {
            if (v.status() == ConciliadorVisitas.Status.PAGA) pagas++;
            else if (v.status() == ConciliadorVisitas.Status.DIVERGENTE) divergentes++;
            else outras++;
        }
        r.put("visitasPagasPeriodo", pagas);
        r.put("visitasDivergentesPeriodo", divergentes);
        r.put("visitasPendentesPeriodo", outras);
        r.put("relatoriosPeriodo", ids.size());
    }

    private long contar(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }
}
