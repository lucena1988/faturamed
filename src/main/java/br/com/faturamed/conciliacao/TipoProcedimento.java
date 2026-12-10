package br.com.faturamed.conciliacao;

import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Tipo do procedimento conciliado no Fechamento Faturado. */
public enum TipoProcedimento {
    VISITA, EXAME, CONSULTA, OUTRO;

    /** Coluna opcional da planilha do hospital (ja normalizada) que informa o tipo. */
    public static final String CAMPO = "tipo";

    private static final Pattern PADRAO_EXAME = Pattern.compile(
            "\\b(exame|eco|eco(cardio|doppler|graf)\\w*|eletro\\w*|ecg|holter|mapa|tomografia|angiotc|ressonancia|rmc|raio|rx|ultrassom\\w*|ultrasson\\w*|usg|"
            + "ergometric\\w*|ergometr\\w*|teste|laborat\\w*|doppler|endoscopia|colonoscopia|cintilografia|mamografia|densitometria|biopsia)\\b");

    /** Busca a descricao do codigo na tabela TUSS/AMB cadastrada; registrada pelo CatalogoTipoProcedimento. */
    /** Codigo encontrado na tabela cadastrada: de qual tabela veio (TUSS ou AMB_92) e a descricao oficial. */
    public record Referencia(String tabela, String descricao) {}

    private static volatile Function<String, Optional<Referencia>> catalogo = codigo -> Optional.empty();

    static void usarCatalogo(Function<String, Optional<Referencia>> busca) {
        catalogo = busca == null ? codigo -> Optional.empty() : busca;
    }

    /**
     * Classifica pela tabela TUSS/AMB cadastrada no sistema: codigo encontrado no catalogo decide o tipo
     * (pela estrutura do codigo TUSS e pela descricao oficial). Sem o codigo no catalogo, usa a coluna Tipo,
     * a descricao da planilha e o codigo, nessa ordem.
     */
    public static TipoProcedimento classificar(String informado, String codigo, String descricao) {
        String cod = codigo == null ? "" : codigo.replaceAll("\\D", "");
        if (!cod.isBlank()) {
            Optional<Referencia> oficial;
            try { oficial = catalogo.apply(cod); } catch (RuntimeException e) { oficial = Optional.empty(); }
            if (oficial.isPresent()) {
                // Codigos TUSS e AMB podem coincidir com significados diferentes: a regra segue a tabela onde o codigo foi achado.
                TipoProcedimento porCodigo = "AMB_92".equals(oficial.get().tabela()) ? porGrupoAmb(cod) : porCodigoTuss(cod);
                if (porCodigo != null) return porCodigo;
                TipoProcedimento porDescricao = porDescricao(oficial.get().descricao());
                if (porDescricao != null) return porDescricao;
            }
        }
        String tipo = LeitorPlanilhaVisitas.normalizar(informado);
        if (!tipo.isBlank()) {
            if (tipo.startsWith("visita")) return VISITA;
            if (tipo.startsWith("exame") || tipo.equals("sadt")) return EXAME;
            if (tipo.startsWith("consulta")) return CONSULTA;
            if (tipo.startsWith("outro")) return OUTRO;
        }
        TipoProcedimento porDescricao = porDescricao(descricao);
        if (porDescricao != null) return porDescricao;
        TipoProcedimento porCodigo = porCodigoTuss(cod);
        return porCodigo == null ? OUTRO : porCodigo;
    }

    private static TipoProcedimento porDescricao(String descricao) {
        String texto = LeitorPlanilhaVisitas.normalizar(descricao);
        if (texto.contains("visita")) return VISITA;
        if (texto.contains("consulta")) return CONSULTA;
        if (PADRAO_EXAME.matcher(texto).find()) return EXAME;
        return null;
    }

    /**
     * AMB 92: capitulos de metodos diagnosticos (os vizinhos terapeuticos, como 20.02 e 23.02, ficam de fora).
     * 20.01 cardiologia (ECG, eco), 21.01 anatomia patologica, 22.01 EEG, 23.01 endoscopia diagnostica,
     * 25.01 eletrodiagnostico, 27.04 sorologia da hemoterapia, 28 patologia clinica, 29.02 funcao pulmonar,
     * 31.01/31.11/31.12 medicina nuclear diagnostica, 32.01 radiologia, 33.01 ultrassonografia,
     * 34.01 tomografia, 36.01 ressonancia, 39.01 investigacao vascular.
     */
    private static final java.util.Set<String> GRUPOS_EXAME_AMB = java.util.Set.of("2001", "2101", "2201", "2301", "2501",
            "2704", "2902", "3101", "3111", "3112", "3201", "3301", "3401", "3601", "3901");

    private static TipoProcedimento porGrupoAmb(String cod) {
        if (cod.length() != 8) return null;
        return cod.startsWith("28") || GRUPOS_EXAME_AMB.contains(cod.substring(0, 4)) ? EXAME : null;
    }

    /** TUSS: 1.01.01.xx consultas, 1.01.02.xx visitas hospitalares, 4.xx.xx.xx procedimentos diagnosticos (SADT). */
    private static TipoProcedimento porCodigoTuss(String cod) {
        if (cod.length() == 8) {
            if (cod.startsWith("101010")) return CONSULTA;
            if (cod.startsWith("101020")) return VISITA;
            if (cod.startsWith("4")) return EXAME;
        }
        return null;
    }

    public static TipoProcedimento de(String valor) {
        try { return valor == null || valor.isBlank() ? null : valueOf(valor.trim().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("Tipo de procedimento invalido: " + valor); }
    }
}
