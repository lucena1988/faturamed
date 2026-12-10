package br.com.faturamed.producao;

import br.com.faturamed.conciliacao.ConflitoRevisaoException;
import br.com.faturamed.shared.RecursoNaoEncontradoException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProducaoService {
    public static final Set<String> PERIODOS = Set.of("MANHA", "TARDE", "NOITE", "INTEGRAL");
    public static final Set<String> STATUS = Set.of("RASCUNHO", "CONFERIDO", "ENVIADO");

    public record Resumo(long id, long hospitalId, String hospital, String medicos, String exames, LocalDate dataProducao,
            LocalDate dataInicio, LocalDate dataFim, String periodo, String status, int itens, int pendentes, boolean temFoto, Long fechamentoId) {}
    public record Lote(long id, long hospitalId, String hospital, List<Long> medicoIds, List<Long> exameIds, LocalDate dataProducao,
            String periodo, String tipoAgenda, String auxiliar, String observacao, String status, boolean temFoto,
            long versao, List<Item> itens) {}
    public record Item(Long id, @NotBlank @Size(max = 30) String nrAtendimento, @Size(max = 30) String dataHoraAtendimento,
            @Size(max = 180) String paciente, @Size(max = 30) String prontuario, @Size(max = 12) String dataNascimento,
            @Size(max = 180) String filiacao, @Size(max = 120) String convenio, @Size(max = 20) String convenioCodigo,
            @Size(max = 120) String plano, @Size(max = 40) String carteirinha, @Size(max = 40) String guia,
            @Size(max = 40) String senha, @Size(max = 30) String nrPrescricao, @Size(max = 180) String procedimento,
            @Size(max = 180) String medicoSolicitante, String origem, boolean pendenteRevisao, Long medicoId, Long exameId,
            LocalDate dataRealizacao) {
        public Item(Long id, String nrAtendimento, String dataHoraAtendimento, String paciente, String prontuario,
                String dataNascimento, String filiacao, String convenio, String convenioCodigo, String plano,
                String carteirinha, String guia, String senha, String nrPrescricao, String procedimento,
                String medicoSolicitante, String origem, boolean pendenteRevisao, Long medicoId, Long exameId) {
            this(id, nrAtendimento, dataHoraAtendimento, paciente, prontuario, dataNascimento, filiacao, convenio,
                    convenioCodigo, plano, carteirinha, guia, senha, nrPrescricao, procedimento, medicoSolicitante,
                    origem, pendenteRevisao, medicoId, exameId, null);
        }
    }
    public record Cabecalho(@NotNull Long hospitalId, @NotNull @Size(min = 1, message = "Selecione ao menos um medico") List<Long> medicoIds,
            List<Long> exameIds, @NotNull LocalDate dataProducao, @NotBlank String periodo, @Size(max = 120) String tipoAgenda,
            @Size(max = 120) String auxiliar, @Size(max = 500) String observacao, @NotNull @PositiveOrZero Long versao) {}
    public record Salvar(@Valid @NotNull Cabecalho cabecalho, @Valid @NotNull List<Item> itens) {}
    public record Duplicidade(String nrAtendimento, long loteId, LocalDate dataProducao, String hospital) {}
    public record Exame(long id, String nome, boolean ativo) {}
    public record AnexoResumo(long id, int ordem, String nomeArquivo, String tipo) {}

    private final JdbcTemplate jdbc;
    private final HistoricoProducao historico;
    private final CriptografiaDados cripto;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AprendizadoOcrService aprendizadoOcr;
    public ProducaoService(JdbcTemplate jdbc, HistoricoProducao historico, CriptografiaDados cripto) {
        this.jdbc = jdbc; this.historico = historico; this.cripto = cripto;
    }

    private static final String SELECT_LOTE = """
            select l.*, h.nome hospital, (l.foto is not null) tem_foto,
                   coalesce((select min(coalesce(i.data_realizacao, l.data_producao)) from producao_item i where i.lote_id=l.id), l.data_producao) data_inicio,
                   coalesce((select max(coalesce(i.data_realizacao, l.data_producao)) from producao_item i where i.lote_id=l.id), l.data_producao) data_fim,
                   (select string_agg(m.nome, ', ' order by m.nome) from producao_lote_medico lm join medico_cadastro m on m.id=lm.medico_id where lm.lote_id=l.id) medicos,
                   (select string_agg(e.nome, ', ' order by e.nome) from producao_lote_exame le join producao_exame_tipo e on e.id=le.exame_id where le.lote_id=l.id) exames,
                   (select count(*) from producao_item i where i.lote_id=l.id) itens,
                   (select count(*) from producao_item i where i.lote_id=l.id and i.pendente_revisao) pendentes
            from producao_lote l join hospital_cadastro h on h.id=l.hospital_id
            """;

    @Transactional(readOnly = true)
    public List<Resumo> listar(LocalDate de, LocalDate ate, Long hospitalId, Long medicoId, String status) {
        return listar(de, ate, hospitalId, medicoId, null, status);
    }

    @Transactional(readOnly = true)
    public List<Resumo> listar(LocalDate de, LocalDate ate, Long hospitalId, Long medicoId, Long exameId, String status) {
        StringBuilder sql = new StringBuilder(SELECT_LOTE).append(" where 1=1");
        List<Object> args = new ArrayList<>();
        if (de != null && ate != null) {
            sql.append(" and (l.data_producao between ? and ? or exists(select 1 from producao_item i where i.lote_id=l.id and coalesce(i.data_realizacao, l.data_producao) between ? and ?))");
            args.add(de); args.add(ate); args.add(de); args.add(ate);
        } else if (de != null) {
            sql.append(" and (l.data_producao>=? or exists(select 1 from producao_item i where i.lote_id=l.id and coalesce(i.data_realizacao, l.data_producao)>=?))");
            args.add(de); args.add(de);
        } else if (ate != null) {
            sql.append(" and (l.data_producao<=? or exists(select 1 from producao_item i where i.lote_id=l.id and coalesce(i.data_realizacao, l.data_producao)<=?))");
            args.add(ate); args.add(ate);
        }
        if (hospitalId != null) { sql.append(" and l.hospital_id=?"); args.add(hospitalId); }
        if (medicoId != null) { sql.append(" and exists(select 1 from producao_lote_medico lm where lm.lote_id=l.id and lm.medico_id=?)"); args.add(medicoId); }
        // exame: lote que tem o exame na folha ou em alguma etiqueta
        if (exameId != null) { sql.append(" and (exists(select 1 from producao_lote_exame le where le.lote_id=l.id and le.exame_id=?) or exists(select 1 from producao_item i where i.lote_id=l.id and i.exame_id=?))"); args.add(exameId); args.add(exameId); }
        if (status != null && !status.isBlank()) { sql.append(" and l.status=?"); args.add(status); }
        sql.append(" order by l.data_producao desc, l.id desc limit 500");
        return jdbc.query(sql.toString(), (r, n) -> {
            LocalDate dp = r.getObject("data_producao", LocalDate.class);
            LocalDate di = r.getObject("data_inicio", LocalDate.class);
            LocalDate df = r.getObject("data_fim", LocalDate.class);
            return new Resumo(r.getLong("id"), r.getLong("hospital_id"), r.getString("hospital"),
                    Objects.toString(r.getString("medicos"), ""), Objects.toString(r.getString("exames"), ""),
                    dp, di != null ? di : dp, df != null ? df : dp, r.getString("periodo"), r.getString("status"),
                    r.getInt("itens"), r.getInt("pendentes"), r.getBoolean("tem_foto"), (Long) r.getObject("fechamento_id", Long.class));
        }, args.toArray());
    }

    @Transactional(readOnly = true)
    public Lote buscar(long id) {
        List<Lote> lotes = jdbc.query(SELECT_LOTE + " where l.id=?", (r, n) -> {
            LocalDate dataPadrao = r.getObject("data_producao", LocalDate.class);
            return new Lote(r.getLong("id"), r.getLong("hospital_id"),
                    r.getString("hospital"), ids("select medico_id from producao_lote_medico where lote_id=? order by medico_id", id),
                    ids("select exame_id from producao_lote_exame where lote_id=? order by exame_id", id),
                    dataPadrao, r.getString("periodo"), r.getString("tipo_agenda"), r.getString("auxiliar"),
                    r.getString("observacao"), r.getString("status"), r.getBoolean("tem_foto"), r.getLong("versao"), itens(id, dataPadrao));
        }, id);
        if (lotes.isEmpty()) throw new RecursoNaoEncontradoException("Lote de producao nao encontrado");
        return lotes.get(0);
    }

    private List<Long> ids(String sql, long id) { return jdbc.queryForList(sql, Long.class, id); }

    private List<Item> itens(long loteId, LocalDate dataPadrao) {
        return jdbc.query("select * from producao_item where lote_id=? order by ordem, id", (r, n) -> {
            LocalDate dr = r.getObject("data_realizacao", LocalDate.class);
            return new Item(r.getLong("id"),
                    r.getString("nr_atendimento"), r.getString("data_hora_atendimento"), r.getString("paciente"), r.getString("prontuario"),
                    r.getString("data_nascimento"), r.getString("filiacao"), r.getString("convenio"), r.getString("convenio_codigo"),
                    r.getString("plano"), cripto.decifrar(r.getString("carteirinha")), cripto.decifrar(r.getString("guia")), cripto.decifrar(r.getString("senha")), r.getString("nr_prescricao"),
                    r.getString("procedimento"), r.getString("medico_solicitante"), r.getString("origem"), r.getBoolean("pendente_revisao"),
                    (Long) r.getObject("medico_id", Long.class), (Long) r.getObject("exame_id", Long.class), dr != null ? dr : dataPadrao);
        }, loteId);
    }

    /** Cria (id null) ou atualiza o lote inteiro: cabecalho + lista completa de itens (cada etiqueta = um item). */
    @Transactional
    public Lote salvar(Long id, Salvar dados, String usuario) {
        Cabecalho c = dados.cabecalho();
        String periodo = c.periodo().trim().toUpperCase(Locale.ROOT);
        if (!PERIODOS.contains(periodo)) throw new IllegalArgumentException("Periodo invalido");
        Set<Long> medicos = new LinkedHashSet<>(c.medicoIds());
        Set<Long> exames = new LinkedHashSet<>(c.exameIds() == null ? List.of() : c.exameIds());
        if (medicos.isEmpty()) throw new IllegalArgumentException("Selecione ao menos um medico");
        for (Item i : dados.itens()) {
            if (i.medicoId() != null && !medicos.contains(i.medicoId()))
                throw new IllegalArgumentException("Etiqueta " + i.nrAtendimento() + " aponta para medico fora do lote");
            if (i.exameId() != null && !exames.contains(i.exameId()))
                throw new IllegalArgumentException("Etiqueta " + i.nrAtendimento() + " aponta para exame fora do lote");
        }
        if (id == null) {
            if (c.versao() != 0) throw new IllegalArgumentException("Versao inicial invalida");
            id = jdbc.queryForObject("""
                    insert into producao_lote(hospital_id,data_producao,periodo,tipo_agenda,auxiliar,observacao,criado_por)
                    values(?,?,?,?,?,?,?) returning id""", Long.class, c.hospitalId(), c.dataProducao(), periodo,
                    txt(c.tipoAgenda()), txt(c.auxiliar()), txt(c.observacao()), usuario);
            historico.lote(id, "CRIADA", "Lote criado com " + dados.itens().size() + " etiqueta(s)", usuario);
        } else {
            Lote atual = buscar(id);
            if ("ENVIADO".equals(atual.status())) throw new ConflitoRevisaoException("Lote ja incluido em fechamento nao pode ser alterado");
            Integer emFechamento = jdbc.queryForObject("select count(*) from producao_fechamento_item fi join producao_item i on i.id=fi.item_id where i.lote_id=? and fi.situacao='INCLUIDA'", Integer.class, id);
            if (emFechamento != null && emFechamento > 0) throw new ConflitoRevisaoException("Lote tem etiquetas em fechamento ativo e nao pode ser alterado");
            if (jdbc.update("""
                    update producao_lote set hospital_id=?,data_producao=?,periodo=?,tipo_agenda=?,auxiliar=?,observacao=?,
                    atualizado_em=now(),versao=versao+1 where id=? and versao=?""", c.hospitalId(), c.dataProducao(), periodo,
                    txt(c.tipoAgenda()), txt(c.auxiliar()), txt(c.observacao()), id, c.versao()) == 0)
                throw new ConflitoRevisaoException("Lote alterado por outro operador. Recarregue antes de salvar");
            jdbc.update("delete from producao_item where lote_id=?", id);
            jdbc.update("delete from producao_lote_medico where lote_id=?", id);
            jdbc.update("delete from producao_lote_exame where lote_id=?", id);
            int antes = atual.itens().size(), depois = dados.itens().size();
            historico.lote(id, "ALTERADA", "Lote salvo: " + depois + " etiqueta(s)" + (antes != depois ? " (antes " + antes + ")" : ""), usuario);
        }
        for (Long m : medicos) jdbc.update("insert into producao_lote_medico(lote_id,medico_id) values(?,?)", id, m);
        for (Long e : exames) jdbc.update("insert into producao_lote_exame(lote_id,exame_id) values(?,?)", id, e);
        Long medicoUnico = medicos.size() == 1 ? medicos.iterator().next() : null;
        Long exameUnico = exames.size() == 1 ? exames.iterator().next() : null;
        int ordem = 0;
        for (Item i : dados.itens()) {
            String origem = i.origem() == null ? "MANUAL" : i.origem().toUpperCase(Locale.ROOT);
            if (!Set.of("MANUAL", "OCR", "LEITOR").contains(origem)) origem = "MANUAL";
            jdbc.update("""
                    insert into producao_item(lote_id,ordem,nr_atendimento,data_hora_atendimento,paciente,prontuario,data_nascimento,filiacao,
                    convenio,convenio_codigo,plano,carteirinha,guia,senha,nr_prescricao,procedimento,medico_solicitante,origem,pendente_revisao,
                    medico_id,exame_id,data_realizacao) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", id, ordem++, i.nrAtendimento().replaceAll("\\s", ""),
                    txt(i.dataHoraAtendimento()), txt(i.paciente()), txt(i.prontuario()), txt(i.dataNascimento()), txt(i.filiacao()),
                    txt(i.convenio()), txt(i.convenioCodigo()), txt(i.plano()), cripto.cifrar(txt(i.carteirinha())), cripto.cifrar(txt(i.guia())), cripto.cifrar(txt(i.senha())),
                    txt(i.nrPrescricao()), txt(i.procedimento()), txt(i.medicoSolicitante()), origem, i.pendenteRevisao(),
                    i.medicoId() != null ? i.medicoId() : medicoUnico, i.exameId() != null ? i.exameId() : exameUnico,
                    i.dataRealizacao() != null ? i.dataRealizacao() : c.dataProducao());
        }
        return buscar(id);
    }

    @Transactional
    public Lote alterarStatus(long id, String status, String usuario) {
        String s = status == null ? "" : status.toUpperCase(Locale.ROOT);
        if (!STATUS.contains(s)) throw new IllegalArgumentException("Status invalido");
        Lote lote = buscar(id);
        Long fechamento = jdbc.queryForObject("select fechamento_id from producao_lote where id=?", Long.class, id);
        if (fechamento != null) throw new ConflitoRevisaoException("Lote incluido no fechamento n. " + fechamento + ". Cancele o fechamento para altera-la");
        if ("ENVIADO".equals(s)) throw new IllegalArgumentException("O envio ao hospital e feito pela tela Fechamento e envio");
        if (!"RASCUNHO".equals(s)) {
            if (lote.itens().isEmpty()) throw new IllegalArgumentException("Lote sem itens");
            List<String> problemas = new ArrayList<>();
            for (int n = 0; n < lote.itens().size(); n++) {
                Item i = lote.itens().get(n);
                List<String> p = new ArrayList<>();
                if (!i.nrAtendimento().matches("[0-9]{7,10}")) p.add("atendimento invalido");
                if (i.paciente().isBlank()) p.add("sem paciente");
                if (i.medicoId() == null) p.add("sem medico");
                if (!lote.exameIds().isEmpty() && i.exameId() == null) p.add("sem exame");
                if (i.pendenteRevisao()) p.add("nao conferida");
                if (!p.isEmpty()) problemas.add("linha " + (n + 1) + " (" + String.join(", ", p) + ")");
            }
            if (!problemas.isEmpty())
                throw new IllegalArgumentException("Corrija antes de conferir: " + String.join("; ", problemas.subList(0, Math.min(10, problemas.size())))
                        + (problemas.size() > 10 ? " e mais " + (problemas.size() - 10) + " etiqueta(s)" : ""));
        }
        jdbc.update("update producao_lote set status=?,atualizado_em=now(),versao=versao+1 where id=?", s, id);
        if ("CONFERIDO".equals(s) && aprendizadoOcr != null) {
            aprendizadoOcr.aprenderDoLoteConferido(lote.hospitalId(), lote.itens());
        }
        historico.lote(id, "CONFERIDO".equals(s) ? "CONFERIDA" : "REABERTA",
                "CONFERIDO".equals(s) ? "Lote marcado como conferido (" + lote.itens().size() + " etiqueta(s))" : "Lote reaberto para edição", usuario);
        return buscar(id);
    }

    @Transactional
    public void excluir(long id) {
        Lote lote = buscar(id);
        if ("ENVIADO".equals(lote.status())) throw new ConflitoRevisaoException("Lote ja enviado ao faturamento nao pode ser excluido");
        jdbc.update("delete from producao_lote where id=?", id);
    }

    @Transactional
    public void salvarFoto(long id, byte[] foto, String tipo, String usuario) {
        buscar(id);
        jdbc.update("update producao_lote set foto=?,foto_tipo=?,foto_removida_em=null where id=?", cripto.cifrarArquivo(foto), tipo, id);
        historico.lote(id, "FOTO", "Foto da folha anexada", usuario);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> foto(long id) {
        List<Map<String, Object>> r = jdbc.queryForList("select foto,foto_tipo from producao_lote where id=? and foto is not null", id);
        if (r.isEmpty()) throw new RecursoNaoEncontradoException("Lote sem foto");
        Map<String, Object> foto = new HashMap<>(r.get(0));
        foto.put("foto", cripto.decifrarArquivo((byte[]) foto.get("foto")));
        return foto;
    }

    /** Anexa foto ou PDF criptografado ao lote (suporta varios arquivos por lote). */
    @Transactional
    public AnexoResumo adicionarAnexo(long loteId, String nomeArquivo, byte[] dados, String tipo, String usuario) {
        Lote lote = buscar(loteId);
        if ("ENVIADO".equals(lote.status())) throw new ConflitoRevisaoException("Lote ja enviado nao pode receber anexos");
        Integer prox = jdbc.queryForObject("select coalesce(max(ordem), -1) + 1 from producao_lote_anexo where lote_id=?", Integer.class, loteId);
        int ordem = prox == null ? 0 : prox;
        String nome = nomeArquivo == null ? "" : nomeArquivo.trim();
        if (nome.length() > 200) nome = nome.substring(0, 200);
        byte[] cifrado = cripto.cifrarArquivo(dados);
        long anexoId = jdbc.queryForObject(
                "insert into producao_lote_anexo(lote_id, ordem, nome_arquivo, arquivo, tipo) values(?,?,?,?,?) returning id",
                Long.class, loteId, ordem, nome, cifrado, tipo);
        // Mantem producao_lote.foto preenchida com a primeira imagem para compatibilidade legada
        if (!lote.temFoto() && tipo != null && tipo.startsWith("image/")) {
            jdbc.update("update producao_lote set foto=?,foto_tipo=?,foto_removida_em=null where id=?", cifrado, tipo, loteId);
        }
        historico.lote(loteId, "FOTO", "Arquivo anexado: " + (nome.isEmpty() ? tipo : nome), usuario);
        return new AnexoResumo(anexoId, ordem, nome, tipo);
    }

    @Transactional(readOnly = true)
    public List<AnexoResumo> listarAnexos(long loteId) {
        buscar(loteId);
        return jdbc.query(
                "select id, ordem, nome_arquivo, tipo from producao_lote_anexo where lote_id=? order by ordem, id",
                (r, n) -> new AnexoResumo(r.getLong("id"), r.getInt("ordem"), r.getString("nome_arquivo"), r.getString("tipo")),
                loteId);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> buscarAnexo(long loteId, long anexoId) {
        List<Map<String, Object>> r = jdbc.queryForList(
                "select arquivo, tipo, nome_arquivo from producao_lote_anexo where lote_id=? and id=?", loteId, anexoId);
        if (r.isEmpty()) throw new RecursoNaoEncontradoException("Anexo nao encontrado");
        Map<String, Object> m = new HashMap<>(r.get(0));
        m.put("arquivo", cripto.decifrarArquivo((byte[]) m.get("arquivo")));
        return m;
    }

    @Transactional
    public void excluirAnexo(long loteId, long anexoId, String usuario) {
        Lote lote = buscar(loteId);
        if ("ENVIADO".equals(lote.status())) throw new ConflitoRevisaoException("Lote ja enviado nao pode ser alterado");
        int removidos = jdbc.update("delete from producao_lote_anexo where lote_id=? and id=?", loteId, anexoId);
        if (removidos == 0) throw new RecursoNaoEncontradoException("Anexo nao encontrado");
        historico.lote(loteId, "FOTO", "Arquivo removido do lote", usuario);
    }

    @Transactional(readOnly = true)
    public List<Exame> exames() {
        return jdbc.query("select * from producao_exame_tipo order by nome", (r, n) -> new Exame(r.getLong("id"), r.getString("nome"), r.getBoolean("ativo")));
    }

    @Transactional
    public Exame criarExame(String nome) {
        String limpo = nome == null ? "" : nome.trim();
        if (limpo.isEmpty() || limpo.length() > 120) throw new IllegalArgumentException("Informe o nome do exame (ate 120 caracteres)");
        String normalizado = Normalizer.normalize(limpo, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        try {
            long id = jdbc.queryForObject("insert into producao_exame_tipo(nome,nome_normalizado) values(?,?) returning id", Long.class, limpo, normalizado);
            return new Exame(id, limpo, true);
        } catch (DuplicateKeyException e) {
            throw new ConflitoRevisaoException("Exame ja cadastrado");
        }
    }

    /** Atendimentos informados que ja constam em outros lotes. */
    @Transactional(readOnly = true)
    public List<Duplicidade> duplicidades(Collection<String> atendimentos, Long ignorarLoteId) {
        if (atendimentos == null || atendimentos.isEmpty()) return List.of();
        List<String> lista = atendimentos.stream().filter(Objects::nonNull).map(a -> a.replaceAll("\\s", "")).filter(a -> !a.isEmpty()).distinct().toList();
        if (lista.isEmpty()) return List.of();
        String marcadores = String.join(",", Collections.nCopies(lista.size(), "?"));
        List<Object> args = new ArrayList<>(lista);
        args.add(ignorarLoteId == null ? -1L : ignorarLoteId);
        return jdbc.query("""
                select distinct i.nr_atendimento, l.id, coalesce(i.data_realizacao, l.data_producao) data_producao, h.nome hospital
                from producao_item i join producao_lote l on l.id=i.lote_id join hospital_cadastro h on h.id=l.hospital_id
                where i.nr_atendimento in (%s) and l.id<>? order by i.nr_atendimento, l.id""".formatted(marcadores),
                (r, n) -> new Duplicidade(r.getString(1), r.getLong(2), r.getObject(3, LocalDate.class), r.getString(4)),
                args.toArray());
    }

    private static String txt(String v) { return v == null ? "" : v.trim(); }
}
