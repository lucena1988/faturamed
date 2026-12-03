package br.com.faturamed.conciliacao;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class VinculoBaseHospitalar {
    private final JdbcTemplate jdbc;
    public VinculoBaseHospitalar(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    public void bloquear(long hospitalId) {
        jdbc.queryForList("select pg_advisory_xact_lock(182018, hashtext(?))",Long.toString(hospitalId));
    }

    public Set<Integer> indisponiveis(long hospitalId) {
        return new HashSet<>(jdbc.queryForList("""
                select v.id from visita_base_hospitalar v where v.hospital_id=? and
                (exists(select 1 from reserva_base_hospitalar b where b.visita_id=v.id)
                 or exists(select 1 from producao_visita p where p.hospital_visita_id=v.id)
                 or exists(select 1 from visita_base_hospitalar repetida where repetida.anterior_id=v.id and repetida.decisao='EM_ANALISE'))
                """,Integer.class,hospitalId));
    }

    public void sincronizar(long relatorioId, ConciliadorVisitas.Relatorio relatorio) {
        var arquivos=jdbc.queryForList("select hospital_id,medico_id from arquivo_base_hospitalar where relatorio_id=?",relatorioId);
        if(arquivos.isEmpty()) return;
        long hospitalId=((Number)arquivos.getFirst().get("hospital_id")).longValue();
        Long medicoId=arquivos.getFirst().get("medico_id")==null?null:((Number)arquivos.getFirst().get("medico_id")).longValue();
        bloquear(hospitalId);
        long raiz=raiz(relatorioId);
        var cadastroService=new MedicoCadastroService(jdbc);
        var cadastros=medicoId==null?cadastroService.listar():List.<MedicoCadastroService.Medico>of();
        Set<Integer> usados=new HashSet<>();
        // Estado do hospital lido uma vez: relatorios grandes nao podem consultar o banco a cada visita.
        Set<Integer> validas=new HashSet<>(jdbc.queryForList("select id from visita_base_hospitalar where hospital_id=? and decisao in ('ORIGINAL','VISITA_DISTINTA')",Integer.class,hospitalId));
        Map<Integer,Vinculo> reservas=vinculosDe("select r.visita_id,r.relatorio_raiz_id,r.linha_producao from reserva_base_hospitalar r join visita_base_hospitalar v on v.id=r.visita_id where v.hospital_id=?",hospitalId);
        Map<Integer,Vinculo> ocupadas=vinculosDe("select b.visita_id,b.relatorio_id,b.linha_producao from vinculo_base_hospitalar b join visita_base_hospitalar v on v.id=b.visita_id where v.hospital_id=?",hospitalId);
        Set<Integer> emAnalise=new HashSet<>(jdbc.queryForList("select anterior_id from visita_base_hospitalar where hospital_id=? and anterior_id is not null and decisao='EM_ANALISE'",Integer.class,hospitalId));
        List<Object[]> novosVinculos=new ArrayList<>(),novasReservas=new ArrayList<>();
        for(var visita:relatorio.visitas()) {
            if(visita.hospital()==null) continue;
            int visitaId=visita.hospital().linha();
            if(!validas.contains(visitaId))
                throw new ConflitoRevisaoException("Visita hospitalar indisponivel. Confira a base");
            if(!usados.add(visitaId)) throw new ConflitoRevisaoException("A mesma visita hospitalar nao pode atender duas linhas de producao");
            var reserva=reservas.get(visitaId);
            if(reserva!=null && (reserva.relatorio()!=raiz || reserva.linha()!=visita.linhaMedico()))
                throw new ConflitoRevisaoException("Visita ID "+visitaId+" ja vinculada ao historico de outra linha ou producao");
            var ocupada=ocupadas.get(visitaId);
            boolean mesmoVinculo=ocupada!=null && ocupada.relatorio()==relatorioId && ocupada.linha()==visita.linhaMedico();
            if(ocupada!=null && !mesmoVinculo) throw new ConflitoRevisaoException("Visita ID "+visitaId+" ja vinculada a outra linha ou producao. Analise a duplicidade");
            if(!mesmoVinculo && emAnalise.contains(visitaId))
                throw new ConflitoRevisaoException("Resolva a possivel duplicidade na base hospitalar antes de vincular esta visita");
            if(medicoId!=null && visita.medicoCadastroId()!=null && !visita.medicoCadastroId().equals(medicoId))
                throw new IllegalArgumentException("O medico deve corresponder ao selecionado na importacao da producao");
            if(medicoId==null) {
                Long efetivo=cadastroService.identificar(visita,cadastros);
                Long origem=cadastroService.identificarNome(visita.original().getOrDefault("medico",""),cadastros);
                if(efetivo==null || !efetivo.equals(cadastroService.identificarNome(visita.hospital().medico(),cadastros))
                        || visita.camposRevisados()==null && origem!=null && !origem.equals(efetivo))
                    throw new IllegalArgumentException("Identifique o medico cadastrado da visita e confira o medico hospitalar antes de vincular a producao coletiva");
            }
        }
        jdbc.update("delete from vinculo_base_hospitalar where relatorio_id=?",relatorioId);
        for(var visita:relatorio.visitas()) if(visita.hospital()!=null) {
            novosVinculos.add(new Object[]{visita.hospital().linha(),relatorioId,visita.linhaMedico()});
            novasReservas.add(new Object[]{visita.hospital().linha(),raiz,visita.linhaMedico()});
        }
        Lotes.gravar(jdbc,"insert into vinculo_base_hospitalar(visita_id,relatorio_id,linha_producao) values(?,?,?)",novosVinculos);
        Lotes.gravar(jdbc,"insert into reserva_base_hospitalar(visita_id,relatorio_raiz_id,linha_producao) values(?,?,?) on conflict(visita_id) do nothing",novasReservas);
    }

    private record Vinculo(long relatorio,int linha) {}
    private Map<Integer,Vinculo> vinculosDe(String sql,long hospitalId) {
        Map<Integer,Vinculo> resultado=new HashMap<>();
        jdbc.query(sql,rs->{ resultado.put(rs.getInt(1),new Vinculo(rs.getLong(2),rs.getInt(3))); },hospitalId);
        return resultado;
    }

    public Set<Integer> reservadas(long relatorioId) {
        return new HashSet<>(jdbc.queryForList("select visita_id from reserva_base_hospitalar where relatorio_raiz_id=?",Integer.class,raiz(relatorioId)));
    }
    private long raiz(long id) {
        return jdbc.queryForObject("""
                with recursive cadeia as (select id,anterior_id from conciliacao_visitas where id=?
                union all select r.id,r.anterior_id from conciliacao_visitas r join cadeia c on r.id=c.anterior_id)
                select id from cadeia where anterior_id is null
                """,Long.class,id);
    }
}
