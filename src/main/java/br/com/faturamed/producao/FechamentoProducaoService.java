package br.com.faturamed.producao;

import br.com.faturamed.conciliacao.ConflitoRevisaoException;
import br.com.faturamed.shared.RecursoNaoEncontradoException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FechamentoProducaoService {
    static final Set<String> TIPOS = Set.of("POR_EXAME", "POR_AGENDA", "TABELA_AGENDA", "MENSAL_MEDICO");

    public record ExamePeso(@NotNull Long exameId, @Positive int peso) {}
    public record Faixa(@PositiveOrZero int quantidade, @NotNull @PositiveOrZero BigDecimal valor) {}
    public record RegraDados(@NotNull Long hospitalId, @NotBlank @Size(max = 120) String nome, @NotBlank String tipo,
            @NotNull @PositiveOrZero BigDecimal valor, @PositiveOrZero int minimoPorAgenda, @PositiveOrZero BigDecimal incremento,
            Long medicoId, @NotNull LocalDate vigenciaInicio, LocalDate vigenciaFim, @Size(max = 300) String observacao, boolean ativo,
            @Valid List<ExamePeso> exames, @Valid List<Faixa> faixas) {}
    public record Regra(long id, long hospitalId, String hospital, String nome, String tipo, BigDecimal valor, int minimoPorAgenda,
            BigDecimal incremento, Long medicoId, String medico, LocalDate vigenciaInicio, LocalDate vigenciaFim, String observacao,
            boolean ativo, List<ExamePeso> exames, List<Faixa> faixas) {}

    /** Linha de calculo: uma regra aplicada a uma agenda (folha x medico) ou um fixo mensal. */
    public record Calculo(Long loteId, LocalDate data, String periodo, Long medicoId, String medico, Long regraId, String descricao,
            int exames, int pontos, BigDecimal valor) {}
    public record SemRegra(long itemId, long loteId, LocalDate data, String medico, String exame, String nrAtendimento, String paciente) {}
    public record ResumoMedico(String medico, int agendas, int exames, BigDecimal total) {}
    public record Previa(long hospitalId, LocalDate inicio, LocalDate fim, int lotes, int etiquetas, List<Calculo> calculos,
            List<ResumoMedico> resumo, List<SemRegra> semRegra, BigDecimal total) {}
    public record Fechamento(long id, long hospitalId, String hospital, LocalDate dataInicio, LocalDate dataFim, String status,
            BigDecimal total, String aprovadoPor, LocalDate aprovadoEm, String nfNumero, LocalDate nfData, String observacao, int etiquetas,
            java.time.LocalDateTime vistoHospitalEm, BigDecimal valorEnviado, int contestadas, String nfArquivoNome,
            LocalDate prazoConferencia, Integer diasParaPrazo) {}
    public record Etiqueta(LocalDate data, String periodo, String medico, String exame, String nrAtendimento, String paciente,
            String convenio, String plano, String carteirinha, String guia, long itemId, long loteId, String situacao,
            String contestacao, String contestacaoMotivo, String contestacaoResposta, Long medicoId, BigDecimal valor) {}
    /** Etiqueta contestada pelo hospital aguardando decisao da FaturaMed. */
    public record Contestacao(long itemId, long loteId, long fechamentoId, String hospital, LocalDate data, String medico, String exame,
            String nrAtendimento, String paciente, String motivo, String por, java.time.LocalDateTime em) {}
    public record Detalhe(Fechamento fechamento, List<Calculo> calculos, List<ResumoMedico> resumo, List<Etiqueta> etiquetas) {}

    private final JdbcTemplate jdbc;
    private final HistoricoProducao historico;
    private final AvisoHospitalEmail aviso;
    private final PrazoConferencia prazo;
    private final CriptografiaDados cripto;
    public FechamentoProducaoService(JdbcTemplate jdbc, HistoricoProducao historico, AvisoHospitalEmail aviso, PrazoConferencia prazo, CriptografiaDados cripto) {
        this.jdbc = jdbc; this.historico = historico; this.aviso = aviso; this.prazo = prazo; this.cripto = cripto;
    }

    // ================= regras =================
    @Transactional(readOnly = true)
    public List<Regra> regras(Long hospitalId) {
        List<Regra> base = jdbc.query("""
                select r.*, h.nome hospital, m.nome medico from producao_regra_valor r join hospital_cadastro h on h.id=r.hospital_id
                left join medico_cadastro m on m.id=r.medico_id where (?::bigint is null or r.hospital_id=?)
                order by h.nome, r.nome, r.vigencia_inicio desc""", (r, n) -> new Regra(r.getLong("id"), r.getLong("hospital_id"),
                r.getString("hospital"), r.getString("nome"), r.getString("tipo"), r.getBigDecimal("valor"), r.getInt("minimo_por_agenda"),
                r.getBigDecimal("incremento"), (Long) r.getObject("medico_id", Long.class), r.getString("medico"),
                r.getObject("vigencia_inicio", LocalDate.class), r.getObject("vigencia_fim", LocalDate.class), r.getString("observacao"),
                r.getBoolean("ativo"), new ArrayList<>(), new ArrayList<>()), hospitalId, hospitalId);
        Map<Long, Regra> porId = base.stream().collect(Collectors.toMap(Regra::id, r -> r));
        jdbc.query("select * from producao_regra_exame order by regra_id, exame_id", rs -> {
            Regra r = porId.get(rs.getLong("regra_id"));
            if (r != null) r.exames().add(new ExamePeso(rs.getLong("exame_id"), rs.getInt("peso")));
        });
        jdbc.query("select * from producao_regra_faixa order by regra_id, quantidade", rs -> {
            Regra r = porId.get(rs.getLong("regra_id"));
            if (r != null) r.faixas().add(new Faixa(rs.getInt("quantidade"), rs.getBigDecimal("valor")));
        });
        return base;
    }

    @Transactional
    public Regra salvarRegra(Long id, RegraDados d) {
        String tipo = d.tipo().trim().toUpperCase(Locale.ROOT);
        if (!TIPOS.contains(tipo)) throw new IllegalArgumentException("Tipo de regra invalido");
        List<ExamePeso> exames = d.exames() == null ? List.of() : d.exames();
        List<Faixa> faixas = d.faixas() == null ? List.of() : d.faixas();
        if ("MENSAL_MEDICO".equals(tipo) && d.medicoId() == null) throw new IllegalArgumentException("Informe o medico do valor mensal");
        if (!"MENSAL_MEDICO".equals(tipo) && exames.isEmpty()) throw new IllegalArgumentException("Selecione ao menos um exame para a regra");
        if ("TABELA_AGENDA".equals(tipo) && faixas.isEmpty()) throw new IllegalArgumentException("Informe a tabela de faixas (quantidade e valor)");
        if (faixas.stream().map(Faixa::quantidade).distinct().count() != faixas.size()) throw new IllegalArgumentException("Quantidade repetida na tabela de faixas");
        if (d.vigenciaFim() != null && d.vigenciaFim().isBefore(d.vigenciaInicio())) throw new IllegalArgumentException("Fim da vigencia antes do inicio");
        BigDecimal incremento = d.incremento() == null ? BigDecimal.ZERO : d.incremento();
        Long medico = "MENSAL_MEDICO".equals(tipo) ? d.medicoId() : null;
        String obs = d.observacao() == null ? "" : d.observacao().trim();
        if (id == null) {
            id = jdbc.queryForObject("""
                    insert into producao_regra_valor(hospital_id,nome,tipo,valor,minimo_por_agenda,incremento,medico_id,vigencia_inicio,vigencia_fim,observacao,ativo)
                    values(?,?,?,?,?,?,?,?,?,?,?) returning id""", Long.class, d.hospitalId(), d.nome().trim(), tipo, d.valor(), d.minimoPorAgenda(),
                    incremento, medico, d.vigenciaInicio(), d.vigenciaFim(), obs, d.ativo());
        } else {
            if (jdbc.update("""
                    update producao_regra_valor set hospital_id=?,nome=?,tipo=?,valor=?,minimo_por_agenda=?,incremento=?,medico_id=?,vigencia_inicio=?,
                    vigencia_fim=?,observacao=?,ativo=? where id=?""", d.hospitalId(), d.nome().trim(), tipo, d.valor(), d.minimoPorAgenda(), incremento,
                    medico, d.vigenciaInicio(), d.vigenciaFim(), obs, d.ativo(), id) == 0)
                throw new RecursoNaoEncontradoException("Regra nao encontrada");
            jdbc.update("delete from producao_regra_exame where regra_id=?", id);
            jdbc.update("delete from producao_regra_faixa where regra_id=?", id);
        }
        Set<Long> vistos = new HashSet<>();
        for (ExamePeso e : exames)
            if (vistos.add(e.exameId())) jdbc.update("insert into producao_regra_exame(regra_id,exame_id,peso) values(?,?,?)", id, e.exameId(), Math.max(1, e.peso()));
        for (Faixa f : faixas) jdbc.update("insert into producao_regra_faixa(regra_id,quantidade,valor) values(?,?,?)", id, f.quantidade(), f.valor());
        long rid = id;
        return regras(d.hospitalId()).stream().filter(r -> r.id() == rid).findFirst().orElseThrow();
    }

    @Transactional
    public void excluirRegra(long id) {
        Integer usada = jdbc.queryForObject("select count(*) from producao_fechamento_calculo where regra_id=?", Integer.class, id);
        if (usada != null && usada > 0) throw new ConflitoRevisaoException("Regra ja usada em fechamento. Encerre a vigencia ou desative-a em vez de excluir");
        jdbc.update("delete from producao_regra_valor where id=?", id);
    }

    // ================= previa / fechamento =================
    private List<MotorValorProducao.Regra> regrasMotor(long hospitalId) {
        return regras(hospitalId).stream().filter(Regra::ativo).map(r -> new MotorValorProducao.Regra(r.id(), r.nome(), r.tipo(), r.valor(),
                r.minimoPorAgenda(), r.incremento(), r.medicoId(), r.vigenciaInicio(), r.vigenciaFim(),
                r.exames().stream().collect(Collectors.toMap(ExamePeso::exameId, ExamePeso::peso)),
                r.faixas().stream().collect(Collectors.toMap(Faixa::quantidade, Faixa::valor, (a, b) -> a, TreeMap::new)))).toList();
    }

    private record ItemLinha(long itemId, long loteId, LocalDate data, String periodo, Long medicoId, String medico, Long exameId, String exame,
            String nr, String paciente) {}

    private static final String SELECT_ITEM = """
            select i.id, l.id lote_id, coalesce(i.data_realizacao, l.data_producao) data_producao, l.periodo, i.medico_id, m.nome medico, i.exame_id, e.nome exame, i.nr_atendimento, i.paciente
            from producao_item i join producao_lote l on l.id=i.lote_id left join medico_cadastro m on m.id=i.medico_id
            left join producao_exame_tipo e on e.id=i.exame_id
            """;
    /** Etiquetas disponiveis para fechar: lote conferido (ou ja enviado, no caso de etiqueta reincluida), fora de outro fechamento e sem contestacao aberta. */
    private static final String DISPONIVEIS = """
            where l.hospital_id=? and coalesce(i.data_realizacao, l.data_producao) between ? and ? and l.status in ('CONFERIDO','ENVIADO')
              and not exists (select 1 from producao_fechamento_item fi where fi.item_id=i.id and fi.situacao='INCLUIDA')
              and (i.contestacao is null or i.contestacao='REINCLUIR')
            """;
    private static final String DISPONIVEIS_SEM_PERIODO = """
            where l.hospital_id=? and l.status in ('CONFERIDO','ENVIADO')
              and not exists (select 1 from producao_fechamento_item fi where fi.item_id=i.id and fi.situacao='INCLUIDA')
              and (i.contestacao is null or i.contestacao='REINCLUIR')
            """;

    private List<ItemLinha> itens(String filtro, Object... args) {
        return jdbc.query(SELECT_ITEM + filtro + " order by coalesce(i.data_realizacao, l.data_producao), l.id, i.ordem", (r, n) -> new ItemLinha(r.getLong("id"), r.getLong("lote_id"),
                r.getObject("data_producao", LocalDate.class), r.getString("periodo"), (Long) r.getObject("medico_id", Long.class),
                Objects.toString(r.getString("medico"), ""), (Long) r.getObject("exame_id", Long.class), Objects.toString(r.getString("exame"), ""),
                r.getString("nr_atendimento"), r.getString("paciente")), args);
    }

    @Transactional(readOnly = true)
    public Previa previa(long hospitalId, LocalDate inicio, LocalDate fim) {
        if (fim.isBefore(inicio)) throw new IllegalArgumentException("Data final antes da inicial");
        return calcular(hospitalId, inicio, fim, itens(DISPONIVEIS, hospitalId, inicio, fim));
    }

    /** Valoriza uma lista de etiquetas pelas regras do hospital (agenda = lote x medico x data de realizacao). */
    private Previa calcular(long hospitalId, LocalDate inicio, LocalDate fim, List<ItemLinha> itens) {
        Map<List<Object>, List<ItemLinha>> agendas = new LinkedHashMap<>();
        for (ItemLinha i : itens) agendas.computeIfAbsent(Arrays.asList(i.loteId(), i.medicoId(), i.data()), k -> new ArrayList<>()).add(i);
        List<MotorValorProducao.Agenda> lista = agendas.values().stream().filter(v -> v.get(0).medicoId() != null)
                .map(v -> new MotorValorProducao.Agenda(v.get(0).loteId(), v.get(0).medicoId(), v.get(0).data(), v.get(0).periodo(),
                        v.stream().map(i -> new MotorValorProducao.ItemAgenda(i.itemId(), i.exameId())).toList())).toList();
        var resultado = MotorValorProducao.calcular(regrasMotor(hospitalId), lista, inicio, fim);
        Map<Long, String> nomes = medicos();
        List<Calculo> calculos = resultado.calculos().stream().map(c -> new Calculo(c.loteId(), c.data(), c.periodo(), c.medicoId(),
                nomes.getOrDefault(c.medicoId(), ""), c.regraId(), c.descricao(), c.exames(), c.pontos(), c.valor())).toList();
        Set<Long> sem = new HashSet<>(resultado.itensSemRegra());
        itens.stream().filter(i -> i.medicoId() == null).forEach(i -> sem.add(i.itemId()));
        List<SemRegra> semRegra = itens.stream().filter(i -> sem.contains(i.itemId()))
                .map(i -> new SemRegra(i.itemId(), i.loteId(), i.data(), i.medico(), i.exame(), i.nr(), i.paciente())).toList();
        int lotes = (int) itens.stream().map(ItemLinha::loteId).distinct().count();
        return new Previa(hospitalId, inicio, fim, lotes, itens.size(), calculos, resumir(calculos), semRegra, total(calculos));
    }

    private Map<Long, String> medicos() {
        Map<Long, String> m = new HashMap<>();
        jdbc.query("select id, nome from medico_cadastro", rs -> { m.put(rs.getLong(1), rs.getString(2)); });
        return m;
    }

    @Transactional
    public Detalhe fechar(long hospitalId, LocalDate inicio, LocalDate fim, String observacao, String usuario) {
        if (fim.isBefore(inicio)) throw new IllegalArgumentException("Data final antes da inicial");
        return fecharItens(hospitalId, inicio, fim, itens(DISPONIVEIS, hospitalId, inicio, fim), observacao, usuario);
    }

    /** Envia de uma vez os lotes escolhidos na tela de lotes (todos do mesmo hospital). */
    @Transactional
    public Detalhe fecharLotes(List<Long> loteIds, String observacao, String usuario) {
        List<Long> ids = loteIds == null ? List.of() : loteIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) throw new IllegalArgumentException("Selecione ao menos um lote");
        String marcadores = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Map<String, Object>> lotes = jdbc.queryForList("select id, hospital_id, status, data_producao from producao_lote where id in (" + marcadores + ")", ids.toArray());
        if (lotes.size() != ids.size()) throw new RecursoNaoEncontradoException("Lote nao encontrado");
        Set<Long> hospitais = new HashSet<>();
        for (var l : lotes) {
            hospitais.add(((Number) l.get("hospital_id")).longValue());
            if (!"CONFERIDO".equals(l.get("status"))) throw new IllegalArgumentException("Somente lotes conferidos podem ser enviados (lote " + l.get("id") + " está " + l.get("status") + ")");
        }
        if (hospitais.size() > 1) throw new IllegalArgumentException("Os lotes escolhidos são de hospitais diferentes. Envie um hospital por vez");
        long hospitalId = hospitais.iterator().next();
        List<Object> args = new ArrayList<>();
        args.add(hospitalId);
        args.addAll(ids);
        List<ItemLinha> incluidos = itens(DISPONIVEIS_SEM_PERIODO + " and l.id in (" + marcadores + ")", args.toArray());
        LocalDate inicio = incluidos.stream().map(ItemLinha::data).min(LocalDate::compareTo)
                .orElseGet(() -> lotes.stream().map(l -> ((java.sql.Date) l.get("data_producao")).toLocalDate()).min(LocalDate::compareTo).orElseThrow());
        LocalDate fim = incluidos.stream().map(ItemLinha::data).max(LocalDate::compareTo)
                .orElseGet(() -> lotes.stream().map(l -> ((java.sql.Date) l.get("data_producao")).toLocalDate()).max(LocalDate::compareTo).orElseThrow());
        return fecharItens(hospitalId, inicio, fim, incluidos, observacao, usuario);
    }

    private Detalhe fecharItens(long hospitalId, LocalDate inicio, LocalDate fim, List<ItemLinha> incluidos, String observacao, String usuario) {
        Previa p = calcular(hospitalId, inicio, fim, incluidos);
        if (p.etiquetas() == 0) throw new IllegalArgumentException("Nenhum lote conferido neste hospital e periodo");
        if (!p.semRegra().isEmpty())
            throw new IllegalArgumentException(p.semRegra().size() + " etiqueta(s) sem regra de valor ou sem medico. Ajuste antes de fechar");
        long id = jdbc.queryForObject("""
                insert into producao_fechamento(hospital_id,data_inicio,data_fim,total,observacao,criado_por) values(?,?,?,?,?,?) returning id""",
                Long.class, hospitalId, inicio, fim, p.total(), observacao == null ? "" : observacao.trim(), usuario);
        for (Calculo c : p.calculos())
            jdbc.update("""
                    insert into producao_fechamento_calculo(fechamento_id,lote_id,data_producao,periodo,medico_id,regra_id,descricao,exames,pontos,valor)
                    values(?,?,?,?,?,?,?,?,?,?)""", id, c.loteId(), c.data(), c.periodo(), c.medicoId(), c.regraId(), c.descricao(), c.exames(), c.pontos(), c.valor());
        for (ItemLinha i : incluidos) jdbc.update("insert into producao_fechamento_item(fechamento_id,item_id) values(?,?)", id, i.itemId());
        jdbc.update("""
                update producao_item set contestacao=null where contestacao='REINCLUIR'
                and id in (select item_id from producao_fechamento_item where fechamento_id=?)""", id);
        List<Long> lotes = incluidos.stream().map(ItemLinha::loteId).distinct().toList();
        for (Long lote : lotes) {
            jdbc.update("update producao_lote set fechamento_id=?, status='ENVIADO', atualizado_em=now(), versao=versao+1 where id=?", id, lote);
            jdbc.update("insert into producao_fechamento_lote(fechamento_id,lote_id) values(?,?)", id, lote);
        }
        jdbc.update("update producao_fechamento set valor_enviado=total, prazo_conferencia=? where id=?", prazo.calcular(LocalDate.now()), id);
        aviso.fechamentoEnviado(id);
        historico.fechamento(id, "GERADO", "Fechamento gerado com " + lotes.size() + " lote(s) e " + p.etiquetas() + " etiqueta(s), total R$ " + p.total(), usuario);
        for (Long lote : lotes) historico.lote(lote, "ENVIADA", "Incluído no fechamento nº " + id, usuario);
        return detalhe(id);
    }

    private static final String SELECT_FECHAMENTO = """
            select f.id, f.hospital_id, f.data_inicio, f.data_fim, f.status, f.total, f.aprovado_por, f.aprovado_em, f.nf_numero, f.nf_data,
                   f.observacao, f.visto_hospital_em, f.valor_enviado, f.nf_arquivo_nome, f.prazo_conferencia, h.nome hospital, (select count(*) from producao_fechamento_item x where x.fechamento_id=f.id and x.situacao='INCLUIDA') etiquetas,
                   (select count(*) from producao_fechamento_item x join producao_item i on i.id=x.item_id where x.fechamento_id=f.id
                      and (x.situacao='RETIRADA' or i.contestacao='PENDENTE')) contestadas
            from producao_fechamento f join hospital_cadastro h on h.id=f.hospital_id
            """;

    private Fechamento fechamento(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new Fechamento(r.getLong("id"), r.getLong("hospital_id"), r.getString("hospital"), r.getObject("data_inicio", LocalDate.class),
                r.getObject("data_fim", LocalDate.class), r.getString("status"), r.getBigDecimal("total"), r.getString("aprovado_por"),
                r.getObject("aprovado_em", LocalDate.class), r.getString("nf_numero"), r.getObject("nf_data", LocalDate.class),
                r.getString("observacao"), r.getInt("etiquetas"),
                r.getTimestamp("visto_hospital_em") == null ? null : r.getTimestamp("visto_hospital_em").toLocalDateTime(),
                r.getBigDecimal("valor_enviado"), r.getInt("contestadas"), r.getString("nf_arquivo_nome"),
                r.getObject("prazo_conferencia", LocalDate.class),
                "AGUARDANDO".equals(r.getString("status")) && r.getObject("prazo_conferencia", LocalDate.class) != null
                        ? PrazoConferencia.diasUteisAte(LocalDate.now(), r.getObject("prazo_conferencia", LocalDate.class)) : null);
    }

    @Transactional(readOnly = true)
    public List<Fechamento> fechamentos(Long hospitalId) {
        return jdbc.query(SELECT_FECHAMENTO + " where (?::bigint is null or f.hospital_id=?) order by f.data_fim desc, f.id desc",
                this::fechamento, hospitalId, hospitalId);
    }

    @Transactional(readOnly = true)
    public Detalhe detalhe(long id) {
        List<Fechamento> f = jdbc.query(SELECT_FECHAMENTO + " where f.id=?", this::fechamento, id);
        if (f.isEmpty()) throw new RecursoNaoEncontradoException("Fechamento nao encontrado");
        List<Calculo> calculos = jdbc.query("""
                select c.*, m.nome medico from producao_fechamento_calculo c left join medico_cadastro m on m.id=c.medico_id
                where c.fechamento_id=? order by m.nome, c.data_producao nulls last, c.id""", (r, n) -> new Calculo((Long) r.getObject("lote_id", Long.class),
                r.getObject("data_producao", LocalDate.class), r.getString("periodo"), (Long) r.getObject("medico_id", Long.class),
                Objects.toString(r.getString("medico"), ""), (Long) r.getObject("regra_id", Long.class), r.getString("descricao"), r.getInt("exames"),
                r.getInt("pontos"), r.getBigDecimal("valor")), id);
        List<Etiqueta> etiquetas = jdbc.query("""
                select coalesce(i.data_realizacao, l.data_producao) data_producao, l.periodo, m.nome medico, e.nome exame, i.nr_atendimento, i.paciente, i.convenio, i.plano, i.carteirinha, i.guia,
                       i.id item_id, l.id lote_id, i.medico_id, fi.situacao, i.contestacao, i.contestacao_motivo, i.contestacao_resposta
                from producao_fechamento_item fi join producao_item i on i.id=fi.item_id join producao_lote l on l.id=i.lote_id
                left join medico_cadastro m on m.id=i.medico_id left join producao_exame_tipo e on e.id=i.exame_id
                where fi.fechamento_id=? order by m.nome, coalesce(i.data_realizacao, l.data_producao), i.nr_atendimento""", (r, n) -> new Etiqueta(
                r.getObject("data_producao", LocalDate.class), r.getString("periodo"), Objects.toString(r.getString("medico"), ""),
                Objects.toString(r.getString("exame"), ""), r.getString("nr_atendimento"), r.getString("paciente"), r.getString("convenio"),
                r.getString("plano"), cripto.decifrar(r.getString("carteirinha")), cripto.decifrar(r.getString("guia")), r.getLong("item_id"), r.getLong("lote_id"),
                r.getString("situacao"), r.getString("contestacao"), r.getString("contestacao_motivo"), r.getString("contestacao_resposta"),
                (Long) r.getObject("medico_id", Long.class), null), id);
        Map<Long, BigDecimal> valores = ratear(calculos, etiquetas.stream().filter(e -> "INCLUIDA".equals(e.situacao()))
                .map(e -> new RefItem(e.itemId(), e.loteId(), e.medicoId(), e.data())).toList());
        etiquetas = etiquetas.stream().map(e -> new Etiqueta(e.data(), e.periodo(), e.medico(), e.exame(), e.nrAtendimento(), e.paciente(),
                e.convenio(), e.plano(), e.carteirinha(), e.guia(), e.itemId(), e.loteId(), e.situacao(), e.contestacao(), e.contestacaoMotivo(),
                e.contestacaoResposta(), e.medicoId(), valores.get(e.itemId()))).toList();
        return new Detalhe(f.get(0), calculos, resumir(calculos), etiquetas);
    }

    /** Referencia minima de uma etiqueta para o rateio: agenda = lote x medico x data de realizacao. */
    record RefItem(long itemId, long loteId, Long medicoId, LocalDate data) {
        RefItem(long itemId, long loteId, Long medicoId) { this(itemId, loteId, medicoId, null); }
    }

    /**
     * Rateia o valor de cada agenda (soma dos calculos do lote x medico x data) entre as etiquetas dela, em partes iguais;
     * a sobra de centavos vai para a ultima etiqueta, de modo que a soma bate com o valor da agenda.
     * Fixos mensais (sem lote) nao sao atribuidos a etiquetas.
     */
    static Map<Long, BigDecimal> ratear(List<Calculo> calculos, List<RefItem> itens) {
        boolean usarData = itens.stream().anyMatch(i -> i.data() != null);
        Map<List<Object>, BigDecimal> porAgenda = new HashMap<>();
        for (Calculo c : calculos)
            if (c.loteId() != null) {
                List<Object> chave = usarData ? Arrays.asList(c.loteId(), c.medicoId(), c.data()) : Arrays.asList(c.loteId(), c.medicoId());
                porAgenda.merge(chave, c.valor() == null ? BigDecimal.ZERO : c.valor(), BigDecimal::add);
            }
        Map<List<Object>, List<RefItem>> agendas = new LinkedHashMap<>();
        for (RefItem i : itens) {
            List<Object> chave = usarData ? Arrays.asList(i.loteId(), i.medicoId(), i.data()) : Arrays.asList(i.loteId(), i.medicoId());
            agendas.computeIfAbsent(chave, k -> new ArrayList<>()).add(i);
        }
        Map<Long, BigDecimal> valores = new HashMap<>();
        agendas.forEach((k, lista) -> {
            BigDecimal total = porAgenda.getOrDefault(k, BigDecimal.ZERO);
            BigDecimal parte = total.divide(BigDecimal.valueOf(lista.size()), 2, java.math.RoundingMode.DOWN);
            for (int n = 0; n < lista.size(); n++)
                valores.put(lista.get(n).itemId(), n == lista.size() - 1 ? total.subtract(parte.multiply(BigDecimal.valueOf(n))) : parte);
        });
        return valores;
    }

    /** Previa do valor de cada etiqueta de um lote pelas regras vigentes do hospital na data de cada etiqueta. */
    @Transactional(readOnly = true)
    public Map<Long, BigDecimal> valoresLote(long loteId) {
        List<Map<String, Object>> cab = jdbc.queryForList("select hospital_id, data_producao from producao_lote where id=?", loteId);
        if (cab.isEmpty()) throw new RecursoNaoEncontradoException("Lote nao encontrado");
        long hospitalId = ((Number) cab.get(0).get("hospital_id")).longValue();
        LocalDate data = ((java.sql.Date) cab.get(0).get("data_producao")).toLocalDate();
        List<ItemLinha> itens = itens("where i.lote_id=?", loteId);
        LocalDate inicio = itens.stream().map(ItemLinha::data).min(LocalDate::compareTo).orElse(data);
        LocalDate fim = itens.stream().map(ItemLinha::data).max(LocalDate::compareTo).orElse(data);
        Previa p = calcular(hospitalId, inicio, fim, itens);
        return ratear(p.calculos(), itens.stream().map(i -> new RefItem(i.itemId(), i.loteId(), i.medicoId(), i.data())).toList());
    }

    /** AGUARDANDO (enviado ao hospital) -> APROVADO (hospital deu ok) -> NF_EMITIDA. */
    @Transactional
    public Detalhe aprovar(long id, String aprovadoPor, LocalDate em, String usuario) {
        if (aprovadoPor == null || aprovadoPor.isBlank()) throw new IllegalArgumentException("Informe quem aprovou no hospital");
        exigirStatus(id, "AGUARDANDO");
        aplicarContestacoes(id, usuario);
        jdbc.update("update producao_fechamento set status='APROVADO', aprovado_por=?, aprovado_em=? where id=?",
                aprovadoPor.trim(), em == null ? LocalDate.now() : em, id);
        historico.fechamento(id, "APROVADO", "Ok do hospital registrado: aprovado por " + aprovadoPor.trim(), usuario);
        return detalhe(id);
    }

    /**
     * Na aprovacao, as etiquetas contestadas saem do fechamento (ficam "em analise" para a FaturaMed decidir)
     * e o valor e recalculado so com as etiquetas aceitas. Nao trava o fechamento.
     */
    void aplicarContestacoes(long id, String usuario) {
        List<Long> contestadas = jdbc.queryForList("""
                select i.id from producao_fechamento_item fi join producao_item i on i.id=fi.item_id
                where fi.fechamento_id=? and fi.situacao='INCLUIDA' and i.contestacao='PENDENTE'""", Long.class, id);
        if (contestadas.isEmpty()) return;
        for (Long item : contestadas) {
            jdbc.update("update producao_fechamento_item set situacao='RETIRADA' where fechamento_id=? and item_id=?", id, item);
            jdbc.update("update producao_item set contestacao='EM_ANALISE' where id=?", item);
        }
        Map<String, Object> f = jdbc.queryForMap("select hospital_id, data_inicio, data_fim, total from producao_fechamento where id=?", id);
        LocalDate inicio = ((java.sql.Date) f.get("data_inicio")).toLocalDate(), fim = ((java.sql.Date) f.get("data_fim")).toLocalDate();
        Previa p = calcular(((Number) f.get("hospital_id")).longValue(), inicio, fim, itens("""
                where exists (select 1 from producao_fechamento_item fi where fi.item_id=i.id and fi.fechamento_id=? and fi.situacao='INCLUIDA')""", id));
        jdbc.update("delete from producao_fechamento_calculo where fechamento_id=?", id);
        for (Calculo c : p.calculos())
            jdbc.update("""
                    insert into producao_fechamento_calculo(fechamento_id,lote_id,data_producao,periodo,medico_id,regra_id,descricao,exames,pontos,valor)
                    values(?,?,?,?,?,?,?,?,?,?)""", id, c.loteId(), c.data(), c.periodo(), c.medicoId(), c.regraId(), c.descricao(), c.exames(), c.pontos(), c.valor());
        jdbc.update("update producao_fechamento set total=? where id=?", p.total(), id);
        historico.fechamento(id, "CONTESTADAS", contestadas.size() + " etiqueta(s) contestada(s) retirada(s); total recalculado de R$ " + f.get("total") + " para R$ " + p.total(), usuario);
    }

    // ================= contestacoes (lado FaturaMed) =================
    @Transactional(readOnly = true)
    public List<Contestacao> contestacoes() {
        return jdbc.query("""
                select i.id item_id, l.id lote_id, fi.fechamento_id, h.nome hospital, coalesce(i.data_realizacao, l.data_producao) data_producao, m.nome medico, e.nome exame,
                       i.nr_atendimento, i.paciente, i.contestacao_motivo, i.contestacao_por, i.contestacao_em
                from producao_item i join producao_lote l on l.id=i.lote_id join hospital_cadastro h on h.id=l.hospital_id
                left join medico_cadastro m on m.id=i.medico_id left join producao_exame_tipo e on e.id=i.exame_id
                left join lateral (select max(fechamento_id) fechamento_id from producao_fechamento_item x where x.item_id=i.id) fi on true
                where i.contestacao='EM_ANALISE' order by i.contestacao_em""", (r, n) -> new Contestacao(r.getLong("item_id"), r.getLong("lote_id"),
                r.getLong("fechamento_id"), r.getString("hospital"), r.getObject("data_producao", LocalDate.class), Objects.toString(r.getString("medico"), ""),
                Objects.toString(r.getString("exame"), ""), r.getString("nr_atendimento"), r.getString("paciente"), r.getString("contestacao_motivo"),
                r.getString("contestacao_por"), r.getTimestamp("contestacao_em") == null ? null : r.getTimestamp("contestacao_em").toLocalDateTime()));
    }

    /** REINCLUIR: a etiqueta volta a ficar disponivel para um proximo fechamento. ACEITA: nao sera faturada. */
    @Transactional
    public void resolverContestacao(long itemId, String decisao, String resposta, String usuario) {
        String d = decisao == null ? "" : decisao.toUpperCase(Locale.ROOT);
        if (!Set.of("REINCLUIR", "ACEITA").contains(d)) throw new IllegalArgumentException("Decisao invalida");
        if (jdbc.update("update producao_item set contestacao=?, contestacao_resposta=? where id=? and contestacao='EM_ANALISE'",
                d, resposta == null ? "" : resposta.trim(), itemId) == 0)
            throw new ConflitoRevisaoException("Contestacao ja resolvida ou inexistente");
        Long lote = jdbc.queryForObject("select lote_id from producao_item where id=?", Long.class, itemId);
        historico.lote(lote, "CONTESTACAO", ("ACEITA".equals(d) ? "Contestação aceita: etiqueta não será faturada" : "Contestação recusada: etiqueta volta para o próximo fechamento")
                + (resposta == null || resposta.isBlank() ? "" : " (" + resposta.trim() + ")"), usuario);
    }

    @Transactional
    public Detalhe registrarNf(long id, String numero, LocalDate data, String usuario) {
        if (numero == null || numero.isBlank()) throw new IllegalArgumentException("Informe o numero da NF");
        exigirStatus(id, "APROVADO");
        jdbc.update("update producao_fechamento set status='NF_EMITIDA', nf_numero=?, nf_data=? where id=?", numero.trim(),
                data == null ? LocalDate.now() : data, id);
        historico.fechamento(id, "NF_EMITIDA", "NF " + numero.trim() + " registrada", usuario);
        aviso.nfEmitida(id);
        return detalhe(id);
    }

    // ================= arquivo da NF =================
    @Transactional
    public void salvarNfArquivo(long id, byte[] arquivo, String nome, String tipo, String usuario) {
        exigirStatus(id, "NF_EMITIDA");
        jdbc.update("update producao_fechamento set nf_arquivo=?, nf_arquivo_nome=?, nf_arquivo_tipo=? where id=?", arquivo, nome, tipo, id);
        historico.fechamento(id, "NF_ARQUIVO", "Arquivo da NF anexado (" + nome + ")", usuario);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> nfArquivo(long id) {
        List<Map<String, Object>> r = jdbc.queryForList("select nf_arquivo, nf_arquivo_nome, nf_arquivo_tipo from producao_fechamento where id=? and nf_arquivo is not null", id);
        if (r.isEmpty()) throw new RecursoNaoEncontradoException("Fechamento sem arquivo de NF");
        return r.get(0);
    }

    /** Desfaz um fechamento ainda nao aprovado: as folhas voltam a ficar conferidas e disponiveis. */
    @Transactional
    public void cancelar(long id, String usuario) {
        exigirStatus(id, "AGUARDANDO");
        for (Long lote : jdbc.queryForList("select id from producao_lote where fechamento_id=?", Long.class, id))
            historico.lote(lote, "RETIRADA", "Fechamento nº " + id + " cancelado: lote voltou para conferido", usuario);
        historico.fechamento(id, "CANCELADO", "Fechamento cancelado", usuario);
        jdbc.update("update producao_item set contestacao=null, contestacao_motivo='' where contestacao='PENDENTE' and id in (select item_id from producao_fechamento_item where fechamento_id=?)", id);
        jdbc.update("update producao_lote set fechamento_id=null, status='CONFERIDO', atualizado_em=now(), versao=versao+1 where fechamento_id=?", id);
        jdbc.update("delete from producao_fechamento where id=?", id);
    }

    private void exigirStatus(long id, String esperado) {
        List<String> s = jdbc.queryForList("select status from producao_fechamento where id=?", String.class, id);
        if (s.isEmpty()) throw new RecursoNaoEncontradoException("Fechamento nao encontrado");
        if (!esperado.equals(s.get(0))) throw new ConflitoRevisaoException("Operacao nao permitida: fechamento esta " + s.get(0));
    }

    static List<ResumoMedico> resumir(List<Calculo> calculos) {
        Map<String, List<Calculo>> g = new TreeMap<>();
        for (Calculo c : calculos) g.computeIfAbsent(c.medico(), k -> new ArrayList<>()).add(c);
        List<ResumoMedico> r = new ArrayList<>();
        g.forEach((medico, cs) -> r.add(new ResumoMedico(medico,
                (int) cs.stream().filter(c -> c.loteId() != null).map(c -> Arrays.asList(c.loteId(), c.data())).distinct().count(),
                cs.stream().mapToInt(Calculo::exames).sum(), total(cs))));
        return r;
    }

    static BigDecimal total(List<Calculo> calculos) {
        return calculos.stream().map(Calculo::valor).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
