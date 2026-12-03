package br.com.faturamed.conciliacao;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class ConciliadorVisitas {
    public enum Status { PAGA, PENDENTE, DIVERGENTE, EXCLUIDA }

    /** Todo registro que veio na planilha do hospital conta como faturado, independentemente da coluna Setor. */
    public static boolean faturado(RegistroHospital registro) { return registro != null; }
    public record Chave(String atendimento, LocalDate data) {}
    public record RegistroHospital(int linha, String atendimento, LocalDate data, String paciente,
            String convenio, String medico, String codigo, String procedimento, String conta,
            String setor, BigDecimal valorTotal, BigDecimal regra, BigDecimal repasse, String tipo, String origemRepasse) {
        public RegistroHospital {
            // Relatorios antigos (antes do Fechamento Faturado) so tinham visitas e repasse da planilha.
            if (tipo == null) tipo = TipoProcedimento.VISITA.name();
            if (origemRepasse == null && repasse != null) origemRepasse = ORIGEM_PLANILHA;
        }
        public RegistroHospital(int linha, String atendimento, LocalDate data, String paciente,
                String convenio, String medico, String codigo, String procedimento, String conta,
                String setor, BigDecimal valorTotal, BigDecimal regra, BigDecimal repasse) {
            this(linha, atendimento, data, paciente, convenio, medico, codigo, procedimento, conta, setor, valorTotal, regra, repasse,
                    TipoProcedimento.classificar("", codigo, procedimento).name(), repasse == null ? null : ORIGEM_PLANILHA);
        }
    }
    public static final String ORIGEM_PLANILHA = "PLANILHA";
    public static final String ORIGEM_CADASTRO = "CADASTRO";
    /** Coluna interna gravada pelo complemento de repasse cadastrado (nao vem da planilha). */
    public static final String CAMPO_ORIGEM_REPASSE = "origem repasse";
    public record Visita(int linhaMedico, String atendimento, LocalDate data, Status status, String motivo,
            Map<String, String> original, RegistroHospital hospital, List<RegistroHospital> candidatos,
            CamposRevisados camposRevisados, MedicoProducao medicoProducao) {
        public Visita(int linhaMedico, String atendimento, LocalDate data, Status status, String motivo,
                Map<String,String> original, RegistroHospital hospital, List<RegistroHospital> candidatos, CamposRevisados camposRevisados) {
            this(linhaMedico,atendimento,data,status,motivo,original,hospital,candidatos,camposRevisados,null);
        }
        public Visita(int linhaMedico, String atendimento, LocalDate data, Status status, String motivo,
                Map<String, String> original, RegistroHospital hospital, List<RegistroHospital> candidatos) {
            this(linhaMedico, atendimento, data, status, motivo, original, hospital, candidatos, null);
        }
        @com.fasterxml.jackson.annotation.JsonProperty(value = "medico", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public String medicoEfetivo() { return camposRevisados != null ? camposRevisados.medico()
                : medicoProducao != null && !medicoProducao.conflito() ? medicoProducao.nome()
                : hospital != null ? hospital.medico() : original.getOrDefault("medico", ""); }
        @com.fasterxml.jackson.annotation.JsonProperty(value = "procedimento", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public String procedimentoEfetivo() { return camposRevisados != null ? camposRevisados.procedimento()
                : hospital != null ? hospital.procedimento() : original.getOrDefault("procedimento/mat-med", ""); }
        @com.fasterxml.jackson.annotation.JsonProperty(value = "codigoProcedimento", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public String codigoEfetivo() { return camposRevisados != null ? camposRevisados.codigoProcedimento() : hospital == null ? null : hospital.codigo(); }
        /** Codigo e nome do exame como vieram na producao; a tela usa quando ainda nao ha registro do hospital. */
        @com.fasterxml.jackson.annotation.JsonProperty(value = "codigoProducao", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public String codigoProducao() { return ConciliadorVisitas.codigoProducao(original); }
        @com.fasterxml.jackson.annotation.JsonProperty(value = "procedimentoProducao", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public String procedimentoProducao() { return ConciliadorVisitas.nomeProducao(original); }
        @com.fasterxml.jackson.annotation.JsonProperty(value = "tipoProducao", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public String tipoProducao() { String c = codigoProducao(), n = procedimentoProducao(); return c.isBlank() && n.isBlank() ? null : TipoProcedimento.classificar("", c, n).name(); }
        @com.fasterxml.jackson.annotation.JsonProperty(value = "valorHospital", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public BigDecimal valorEfetivo() { return camposRevisados != null ? camposRevisados.valorHospital() : hospital == null ? null : hospital.valorTotal(); }
        @com.fasterxml.jackson.annotation.JsonProperty(value = "repasse", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public BigDecimal repasseEfetivo() {
            BigDecimal valor=camposRevisados != null ? camposRevisados.repasse() : hospital == null ? null : hospital.repasse();
            return valor==null?null:valor.setScale(2,java.math.RoundingMode.HALF_UP);
        }
        @com.fasterxml.jackson.annotation.JsonProperty(value = "medicoCadastroId", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public Long medicoCadastroId() { return camposRevisados != null ? camposRevisados.medicoCadastroId()
                : medicoProducao != null && !medicoProducao.conflito() ? medicoProducao.id() : null; }
    }
    public record MedicoProducao(long id, String nome, boolean preenchido, boolean conflito) {}
    public record CamposRevisados(String medico, String procedimento, String codigoProcedimento,
            BigDecimal valorHospital, BigDecimal repasse, Long medicoCadastroId) {
        public CamposRevisados(String medico, String procedimento, String codigoProcedimento, BigDecimal valorHospital, BigDecimal repasse) {
            this(medico,procedimento,codigoProcedimento,valorHospital,repasse,null);
        }
    }
    public record Relatorio(String hospital, String arquivoMedico, String arquivoHospital,
            String regraStatus, List<Visita> visitas, List<RegistroHospital> hospitalSemProducao,
            Map<Status, Long> resumo, BigDecimal repasseCorrespondente, Long hospitalCadastroId) {
        public Relatorio {
            repasseCorrespondente=visitas.stream().filter(visita->visita.status()==Status.PAGA)
                    .map(Visita::repasseEfetivo).filter(Objects::nonNull)
                    .reduce(new BigDecimal("0.00"),BigDecimal::add);
        }
        public Relatorio(String hospital,String arquivoMedico,String arquivoHospital,String regraStatus,List<Visita> visitas,
                List<RegistroHospital> hospitalSemProducao,Map<Status,Long> resumo,BigDecimal repasseCorrespondente) {
            this(hospital,arquivoMedico,arquivoHospital,regraStatus,visitas,hospitalSemProducao,resumo,repasseCorrespondente,null);
        }
    }

    public Relatorio conciliar(String hospital, String arquivoMedico, String arquivoHospital,
            List<LeitorPlanilhaVisitas.Linha> medico, List<LeitorPlanilhaVisitas.Linha> hospitalLinhas) {
        Map<Chave, List<RegistroHospital>> porChave = new LinkedHashMap<>();
        for (var linha : hospitalLinhas) {
            BigDecimal valorTotal = numero(linha.campo("Valor Tot"), linha.numero());
            BigDecimal regra = percentual(numero(linha.campo("Regra"), linha.numero()));
            BigDecimal repasse = numero(linha.campo("Vl. A Repassar"), linha.numero());
            String origem = repasse == null ? null
                    : linha.campo(CAMPO_ORIGEM_REPASSE).isBlank() ? ORIGEM_PLANILHA : linha.campo(CAMPO_ORIGEM_REPASSE).toUpperCase(Locale.ROOT);
            // Sem o valor de repasse, mas com o percentual (Regra) na planilha: repasse = Valor Tot x Regra.
            if (repasse == null && regra != null && valorTotal != null) { repasse = valorTotal.multiply(regra); origem = ORIGEM_PLANILHA; }
            String codigo = LeitorPlanilhaVisitas.identificador(linha.campo("Cod Produto"));
            String tipo = TipoProcedimento.classificar(linha.campo(TipoProcedimento.CAMPO).isBlank() ? linha.campo("Tipo Procedimento") : linha.campo(TipoProcedimento.CAMPO), codigo, linha.campo("Produto")).name();
            var registro = new RegistroHospital(linha.numero(),
                    LeitorPlanilhaVisitas.identificador(linha.campo("Atendimento")),
                    LeitorPlanilhaVisitas.data(linha.campo("Data Consumo"), linha.numero()),
                    linha.campo("Paciente"), linha.campo("Operadora"), linha.campo("Medico"),
                    codigo, linha.campo("Produto"),
                    LeitorPlanilhaVisitas.identificador(linha.campo("Conta Paciente")), linha.campo("Setor"),
                    valorTotal, regra, repasse, tipo, origem);
            porChave.computeIfAbsent(new Chave(registro.atendimento(), registro.data()), k -> new ArrayList<>()).add(registro);
        }
        var registros = porChave.values().stream().flatMap(List::stream).toList();
        // Indices por atendimento e por data: sem eles cada linha da producao varreria todos os registros do hospital.
        Map<String, List<RegistroHospital>> porAtendimento = new HashMap<>();
        Map<LocalDate, List<RegistroHospital>> porData = new HashMap<>();
        for (var registro : registros) {
            porAtendimento.computeIfAbsent(registro.atendimento(), k -> new ArrayList<>()).add(registro);
            porData.computeIfAbsent(registro.data(), k -> new ArrayList<>()).add(registro);
        }
        Map<Integer, List<RegistroHospital>> porLinha = new HashMap<>();
        Map<Integer, Long> disputas = new HashMap<>();
        // Primeiro as linhas com atendimento; as visitas do hospital que elas encontram ficam
        // fora da busca por data e medico das linhas sem atendimento.
        Set<Integer> reivindicadas = new HashSet<>();
        for (var linha : medico) {
            if (semAtendimento(linha)) continue;
            var candidatos = refinar(candidatos(porAtendimento, chaveMedico(linha)), linha.campos());
            porLinha.put(linha.numero(), candidatos);
            for (var h : candidatos) { disputas.merge(h.linha(), 1L, Long::sum); reivindicadas.add(h.linha()); }
        }
        for (var linha : medico) {
            if (!semAtendimento(linha)) continue;
            var candidatos = refinar(porDataEMedico(porData, chaveMedico(linha).data(), linha.campo("Medico"), reivindicadas), linha.campos());
            porLinha.put(linha.numero(), candidatos);
            for (var h : candidatos) disputas.merge(h.linha(), 1L, Long::sum);
        }
        List<Visita> visitas = new ArrayList<>();
        for (var linha : medico) {
            Chave chave = chaveMedico(linha);
            var candidatos = porLinha.get(linha.numero());
            boolean disputado = candidatos.stream().anyMatch(h -> disputas.get(h.linha()) > 1);
            RegistroHospital unico = candidatos.size() == 1 && !disputado ? candidatos.getFirst() : null;
            Status status;
            String motivo;
            if (candidatos.isEmpty()) {
                status = Status.PENDENTE;
                motivo = "Sem correspondente no arquivo do hospital; pode constar em outra competencia";
            } else if (disputado) {
                status = Status.DIVERGENTE;
                motivo = "Registro hospitalar disputado por varias linhas da producao; conferir cada visita";
            } else if (candidatos.size() > 1) {
                status = Status.DIVERGENTE;
                motivo = "Mais de um registro hospitalar para o atendimento; conferir data, medico, procedimento e conta";
            } else if (!unico.medico().isBlank() && !unico.codigo().isBlank() && unico.valorTotal() != null && unico.repasse() == null) {
                status = Status.DIVERGENTE;
                motivo = "Sem repasse na planilha do hospital e sem repasse cadastrado para o procedimento";
            } else if (unico.medico().isBlank() || unico.codigo().isBlank() || unico.valorTotal() == null || unico.repasse() == null) {
                status = Status.DIVERGENTE;
                motivo = "Registro hospitalar com dados incompletos";
            } else if (conflita(linha, unico)) {
                status = Status.DIVERGENTE;
                motivo = "Dados preenchidos na producao divergem do hospital";
            } else if (unico.regra() != null && unico.valorTotal().multiply(unico.regra()).subtract(unico.repasse()).abs()
                    .compareTo(new BigDecimal("0.01")) > 0) {
                status = Status.DIVERGENTE;
                motivo = "Repasse informado diverge de Valor Tot x Regra";
            } else if (ConciliadorVisitas.faturado(unico)) {
                status = Status.PAGA;
                motivo = "Correspondencia unica no faturamento do hospital";
            } else {
                status = Status.PENDENTE;
                motivo = "Correspondencia encontrada, mas setor do hospital nao indica Faturado";
            }
            String atendimento = chave.atendimento();
            if (semAtendimento(linha)) {
                if (candidatos.isEmpty()) motivo = "Producao sem numero de atendimento; aguardando registro do hospital para a data e o medico";
                else motivo += ". Correspondencia por data e medico (producao sem numero de atendimento)";
                // A visita passa a usar o atendimento do hospital quando a correspondencia e unica.
                if (unico != null) atendimento = unico.atendimento();
            }
            visitas.add(new Visita(linha.numero(), atendimento, unico == null ? chave.data() : unico.data(), status, motivo,
                    linha.campos(), unico, List.copyOf(candidatos)));
        }
        var semProducao = registros.stream().filter(h -> !disputas.containsKey(h.linha())).toList();
        Map<Status, Long> resumo = new EnumMap<>(Status.class);
        for (Status status : Status.values()) resumo.put(status, visitas.stream().filter(v -> v.status() == status).count());
        BigDecimal repasse = visitas.stream().filter(v -> v.status() == Status.PAGA)
                .map(Visita::repasseEfetivo).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Relatorio(hospital, arquivoMedico, arquivoHospital,
                "PAGA significa correspondencia unica no setor Faturado do hospital; nao comprova recebimento financeiro.",
                List.copyOf(visitas), semProducao, resumo, repasse);
    }

    private Chave chaveMedico(LeitorPlanilhaVisitas.Linha linha) {
        return new Chave(LeitorPlanilhaVisitas.identificador(linha.campo("Atendimento")),
                linha.campo("Dt.").isBlank() ? null : LeitorPlanilhaVisitas.data(linha.campo("Dt."), linha.numero()));
    }

    static boolean semAtendimento(LeitorPlanilhaVisitas.Linha linha) {
        return LeitorPlanilhaVisitas.identificador(linha.campo("Atendimento")).isBlank();
    }

    // Sem atendimento, so e seguro procurar com data e medico informados (o nome ja chega
    // normalizado pelo cadastro quando a producao e de um medico identificado).
    private List<RegistroHospital> porDataEMedico(Map<LocalDate, List<RegistroHospital>> porData, LocalDate data, String medico, Set<Integer> reivindicadas) {
        String nome = LeitorPlanilhaVisitas.normalizar(medico);
        if (data == null || nome.isBlank()) return List.of();
        return porData.getOrDefault(data, List.of()).stream().filter(h -> !reivindicadas.contains(h.linha())
                && LeitorPlanilhaVisitas.normalizar(h.medico()).equals(nome)).toList();
    }

    private List<RegistroHospital> candidatos(Map<String, List<RegistroHospital>> porAtendimento, Chave chave) {
        return porAtendimento.getOrDefault(chave.atendimento(), List.of()).stream()
                .filter(h -> chave.data() == null || h.data().equals(chave.data())).toList();
    }

    private boolean conflita(LeitorPlanilhaVisitas.Linha linha, RegistroHospital hospital) {
        String medico = linha.campo("Medico");
        BigDecimal valor = numero(linha.campo("Valor Orig"), linha.numero());
        return !mesmoExame(linha.campos(), hospital)
                || (!medico.isBlank() && !LeitorPlanilhaVisitas.normalizar(medico).equals(LeitorPlanilhaVisitas.normalizar(hospital.medico())))
                || (valor != null && valor.signum() != 0 && valor.compareTo(hospital.valorTotal()) != 0);
    }

    // Colunas da producao que trazem o codigo e o nome do exame, conforme o layout exportado.
    private static final List<String> COLUNAS_CODIGO = List.of("cod produto", "codigo procedimento", "cd procedimento", "codigo do procedimento");
    private static final List<String> COLUNAS_NOME = List.of("procedimento/mat-med", "procedimento", "ds procedimento", "descricao procedimento");

    private static String primeiro(Map<String,String> dados, List<String> colunas) {
        for (String coluna : colunas) { String valor = dados.getOrDefault(coluna, ""); if (valor != null && !valor.isBlank()) return valor.trim(); }
        return "";
    }
    public static String codigoProducao(Map<String,String> dados) { return dados == null ? "" : LeitorPlanilhaVisitas.identificador(primeiro(dados, COLUNAS_CODIGO)); }
    public static String nomeProducao(Map<String,String> dados) { return dados == null ? "" : primeiro(dados, COLUNAS_NOME); }
    private static String codigoLimpo(String codigo) { return LeitorPlanilhaVisitas.identificador(codigo == null ? "" : codigo).replaceAll("[^0-9A-Za-z]", ""); }

    /**
     * Mesmo exame entre a linha da producao e o registro do hospital. Com codigo dos dois lados, decide o codigo
     * (o nome costuma vir escrito diferente em cada sistema); sem codigo, decide o nome.
     */
    static boolean mesmoExame(Map<String,String> dados, RegistroHospital hospital) {
        String codigo = codigoLimpo(primeiro(dados, COLUNAS_CODIGO)), codigoHospital = codigoLimpo(hospital.codigo());
        if (!codigo.isBlank() && !codigoHospital.isBlank()) return codigo.equals(codigoHospital);
        String nome = primeiro(dados, COLUNAS_NOME);
        if (nome.isBlank()) return true;
        return codigoLimpo(nome).equals(codigoHospital)
                || LeitorPlanilhaVisitas.normalizar(nome).equals(LeitorPlanilhaVisitas.normalizar(hospital.procedimento()));
    }

    static List<RegistroHospital> refinar(List<RegistroHospital> candidatos, Map<String,String> dados) {
        if (candidatos.size() < 2) return candidatos;
        String medico = LeitorPlanilhaVisitas.normalizar(dados.getOrDefault("medico", ""));
        var filtrados = candidatos.stream().filter(h -> (medico.isBlank() || medico.equals(LeitorPlanilhaVisitas.normalizar(h.medico())))
                && mesmoExame(dados, h)).toList();
        // Keep mismatching candidates visible for review instead of reporting an absent visit.
        return filtrados.isEmpty() ? candidatos : filtrados;
    }

    /** A coluna Regra pode vir como fracao (0,85) ou como percentual (85). */
    static BigDecimal percentual(BigDecimal regra) {
        if (regra == null) return null;
        return regra.compareTo(BigDecimal.ONE) > 0 ? regra.movePointLeft(2) : regra;
    }

    private static BigDecimal numero(String valor, int linha) {
        if (valor.isBlank()) return null;
        try { return new BigDecimal(valor); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("Valor numerico invalido na linha " + linha); }
    }
}
