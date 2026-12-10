package br.com.faturamed.conciliacao;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Liga a classificacao do tipo de procedimento a tabela TUSS/AMB cadastrada (versao mais recente de cada tabela). */
@Component
public class CatalogoTipoProcedimento {
    private static final long VALIDADE_MS = 5 * 60_000L;
    private final JdbcTemplate jdbc;
    private final Map<String, Optional<TipoProcedimento.Referencia>> cache = new ConcurrentHashMap<>();
    private volatile long carregadoEm = System.currentTimeMillis();

    public CatalogoTipoProcedimento(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        TipoProcedimento.usarCatalogo(this::descricao);
    }

    /** Tabela e descricao oficial do codigo; TUSS tem prioridade sobre AMB. */
    Optional<TipoProcedimento.Referencia> descricao(String codigo) {
        long agora = System.currentTimeMillis();
        if (agora - carregadoEm > VALIDADE_MS) { cache.clear(); carregadoEm = agora; }
        return cache.computeIfAbsent(codigo, c -> Optional.ofNullable(jdbc.query("""
                select c.tabela, r.descricao from procedimento_referencia r join catalogo_procedimento c on c.id = r.catalogo_id
                where r.codigo = ? order by (c.tabela = 'TUSS') desc, c.consultado_em desc, c.id desc limit 1""",
                rs -> rs.next() ? new TipoProcedimento.Referencia(rs.getString(1), rs.getString(2)) : null, c)));
    }
}
