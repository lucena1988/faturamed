package br.com.faturamed.conciliacao;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Gravacao em lotes: uma ida ao banco por lote em vez de uma por linha da planilha. */
final class Lotes {
    static final int TAMANHO = 1_000;
    private Lotes() {}

    static void gravar(JdbcTemplate jdbc, String sql, List<Object[]> linhas) {
        for (int i = 0; i < linhas.size(); i += TAMANHO) {
            jdbc.batchUpdate(sql, linhas.subList(i, Math.min(i + TAMANHO, linhas.size())));
        }
    }
}
