package br.com.faturamed.conciliacao;

import static org.assertj.core.api.Assertions.*;
import br.com.faturamed.seguranca.UsuarioAutenticado;
import br.com.faturamed.seguranca.LiberacaoRelatorioService;
import br.com.faturamed.seguranca.PortalMedicoController;
import br.com.faturamed.seguranca.ExtratoMedicoService;
import br.com.faturamed.seguranca.ExportadorDemonstrativoPdf;
import br.com.faturamed.seguranca.PainelEmpresaService;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties="ADMIN_INITIAL_PASSWORD=TesteIntegracaoSomente123")
@EnabledIfEnvironmentVariable(named="BASE_HOSPITALAR_TEST_DB",matches="true")
@Transactional
class BaseHospitalarIntegracaoTest {
    @Autowired BaseHospitalarService service;
    @Autowired ReconciliacaoAutomaticaService reconciliacao;
    @Autowired RevisaoVisitasService revisoes;
    @Autowired RecebimentoService recebimentos;
    @Autowired JdbcTemplate jdbc;
    @Autowired AcompanhamentoBaseHospitalarService acompanhamento;
    @Autowired LiberacaoRelatorioService liberacoes;
    @Autowired PortalMedicoController portal;
    @Autowired ExtratoMedicoService extratos;
    @Autowired ExportadorDemonstrativoPdf pdf;
    @Autowired EmpresaClienteService empresas;
    @Autowired ExclusaoRelatorioService exclusoes;
    @Autowired PainelEmpresaService painel;
    @Autowired RepasseProcedimentoService repasses;
    long hospital, ana, bruno;
    UsuarioAutenticado usuario;

    @BeforeEach void preparar() {
        String sufixo=UUID.randomUUID().toString();
        hospital=idGerado("insert into hospital_cadastro(nome,nome_normalizado) values(?,?) returning id","Hospital "+sufixo,sufixo);
        ana=idGerado("insert into medico_cadastro(nome,crm,uf) values(?,?,'SP') returning id","Ana "+sufixo,Long.toString(System.nanoTime()));
        bruno=idGerado("insert into medico_cadastro(nome,crm,uf) values(?,?,'SP') returning id","Bruno "+sufixo,Long.toString(System.nanoTime()));
        long usuarioId=idGerado("select id from usuario_acesso where perfil='ADMIN' limit 1");
        usuario=new UsuarioAutenticado(usuarioId,"teste@local","Teste","","ADMIN",null,true,false,0);
    }
    long idGerado(String sql,Object... argumentos) { return Objects.requireNonNull(jdbc.queryForObject(sql,Long.class,argumentos)); }
    String nome(long medico) { return jdbc.queryForObject("select nome from medico_cadastro where id=?",String.class,medico); }
    MockMultipartFile hospital(String... medicos) throws Exception {
        List<List<String>> linhas=new ArrayList<>();
        linhas.add(List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor"));
        for(String medico:medicos) linhas.add(List.of("123","2026-09-01",medico,"101","Visita","100","1","100","Faturado"));
        return planilha(linhas);
    }
    MockMultipartFile producao() throws Exception { return planilha(List.of(List.of("Atendimento","Dt."),List.of("123","2026-09-01"))); }
    MockMultipartFile hospitalSituacao(String setor,String valor,String repasse) throws Exception {
        return planilha(List.of(List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor"),
                List.of("123","2026-09-01",nome(ana),"101","Visita",valor,"1",repasse,setor)));
    }
    MockMultipartFile planilha(List<List<String>> linhas) throws Exception {
        try(var workbook=new XSSFWorkbook();var output=new ByteArrayOutputStream()) {
            var sheet=workbook.createSheet("Planilha2");
            for(int indice=0;indice<linhas.size();indice++) {
                var row=sheet.createRow(indice);
                for(int coluna=0;coluna<linhas.get(indice).size();coluna++) row.createCell(coluna).setCellValue(linhas.get(indice).get(coluna));
            }
            workbook.write(output);
            return new MockMultipartFile("arquivo","teste.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",output.toByteArray());
        }
    }
    int id(Map<String,Object> visita) { return ((Number)visita.get("id")).intValue(); }

    @Test void examesDiferentesNoMesmoAtendimentoEDataNaoSaoRepeticao() throws Exception {
        var cabecalho=List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor");
        var resultado=service.importarHospital(hospital,"2026-09",planilha(List.of(cabecalho,
                List.of("57480748","2026-09-18",nome(ana),"40901106","Ecodopplercardiograma Transtoracico","266.12","0.5","133.06","Faturado"),
                List.of("57480748","2026-09-18",nome(ana),"40901360","Doppler Colorido De Vasos Cervicais","273.95","0.5","136.97","Faturado"))),usuario);
        assertThat(resultado.divergencias()).isZero();
        assertThat(service.visitas(hospital)).extracting(v->v.get("decisao")).containsOnly("ORIGINAL");
        var producao=planilha(List.of(List.of("Atendimento","Dt.","Cod Produto"),List.of("57480748","2026-09-18","40901106"),List.of("57480748","2026-09-18","40901360")));
        long relatorio=service.importarProducao(hospital,ana,"2026-09",producao,usuario).relatorioId();
        assertThat(revisoes.carregar(relatorio).atual().visitas()).extracting(ConciliadorVisitas.Visita::status).containsOnly(ConciliadorVisitas.Status.PAGA);
    }
    @Test void repeticaoNoMesmoArquivoGrandeEDetectadaMesmoAtravessandoLotes() throws Exception {
        List<List<String>> linhas=new ArrayList<>();
        linhas.add(List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor"));
        int distintas=Lotes.TAMANHO+5;
        String medico=nome(ana);
        for(int i=0;i<distintas;i++) linhas.add(List.of("G"+i,"2026-09-01",medico,"101","Visita","100","1","100","Faturado"));
        // Repete a primeira (ja gravada no primeiro lote) e a ultima (ainda no lote pendente).
        linhas.add(linhas.get(1));
        linhas.add(linhas.get(distintas));
        var resultado=service.importarHospital(hospital,"2026-09",planilha(linhas),usuario);
        assertThat(resultado.visitas()).isEqualTo(distintas+2);
        assertThat(resultado.divergencias()).isEqualTo(2);
        assertThat(jdbc.queryForList("""
                select a.atendimento from visita_base_hospitalar v join visita_base_hospitalar a on a.id=v.anterior_id
                where v.hospital_id=? and v.decisao='EM_ANALISE' order by v.linha
                """,String.class,hospital)).containsExactly("G0","G"+(distintas-1));
    }
    @Test void migracaoReclassificaRepeticoesAntigasDeExamesDistintos() throws Exception {
        var cabecalho=List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor");
        var eco=List.of("57480748","2026-09-18",nome(ana),"40901106","Ecodopplercardiograma Transtoracico","266.12","0.5","133.06","Faturado");
        var doppler=List.of("57480748","2026-09-18",nome(ana),"40901360","Doppler Colorido De Vasos Cervicais","273.95","0.5","136.97","Faturado");
        service.importarHospital(hospital,"2026-09",planilha(List.of(cabecalho,eco,doppler,eco)),usuario);
        var visitas=service.visitas(hospital);
        int original=visitas.stream().filter(v->"40901106".equals(jdbc.queryForObject("select campos->>'cod produto' from visita_base_hospitalar where id=?",String.class,v.get("id"))) && v.get("decisao").equals("ORIGINAL")).map(this::id).findFirst().orElseThrow();
        int exameDistinto=visitas.stream().filter(v->"40901360".equals(jdbc.queryForObject("select campos->>'cod produto' from visita_base_hospitalar where id=?",String.class,v.get("id")))).map(this::id).findFirst().orElseThrow();
        int repeticaoReal=visitas.stream().filter(v->v.get("decisao").equals("EM_ANALISE")).map(this::id).findFirst().orElseThrow();
        // Estado anterior a correcao: o exame diferente tinha sido marcado como repeticao.
        jdbc.update("update visita_base_hospitalar set decisao='EM_ANALISE',anterior_id=? where id=?",original,exameDistinto);
        String script=new String(getClass().getResourceAsStream("/db/migration/V56__reclassifica_exames_distintos.sql").readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        jdbc.execute(script);
        assertThat(jdbc.queryForMap("select decisao,anterior_id from visita_base_hospitalar where id=?",exameDistinto))
                .containsEntry("decisao","VISITA_DISTINTA").containsEntry("anterior_id",null);
        assertThat(service.historico(exameDistinto)).singleElement().satisfies(e->assertThat(e.get("decisao")).isEqualTo("VISITA_DISTINTA"));
        assertThat(jdbc.queryForObject("select decisao from visita_base_hospitalar where id=?",String.class,repeticaoReal)).isEqualTo("EM_ANALISE");
    }
    @Test void producaoComCodigoProcedimentoSeparaExamesDoMesmoAtendimentoMesmoComNomeDiferente() throws Exception {
        var cabecalho=List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor");
        service.importarHospital(hospital,"2026-09",planilha(List.of(cabecalho,
                List.of("57480748","2026-09-18",nome(ana),"40901106","Ecodopplercardiograma Transtoracico","266.12","0.5","133.06","Faturado"),
                List.of("57480748","2026-09-18",nome(ana),"40901360","Doppler Colorido De Vasos Cervicais Arteriais Bilateral","273.95","0.5","136.97","Faturado"))),usuario);
        // Layout de producao do sistema de laudos: "Codigo procedimento" e nome escrito de outra forma.
        var producao=planilha(List.of(List.of("Atendimento","Dt.","Codigo procedimento","Procedimento"),
                List.of("57480748","2026-09-18","40901360","Doppler Colorido Arterias Cervicais"),
                List.of("57480748","2026-09-18","40901106","Ecodopplercardiograma Transtoracico")));
        long relatorio=service.importarProducao(hospital,ana,"2026-09",producao,usuario).relatorioId();
        var visitas=revisoes.carregar(relatorio).atual().visitas();
        assertThat(visitas).extracting(ConciliadorVisitas.Visita::status).containsOnly(ConciliadorVisitas.Status.PAGA);
        assertThat(visitas).extracting(ConciliadorVisitas.Visita::codigoEfetivo).containsExactly("40901360","40901106");
    }
    @Test void planilhaDoHospitalComExamesDeVariosMesesReconciliaCadaProducaoNaSuaCompetencia() throws Exception {
        var cabecalho=List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor");
        // Base inicial (exigida para importar producao), sem relacao com os exames abaixo.
        service.importarHospital(hospital,"2026-06",planilha(List.of(cabecalho,List.of("100","2026-06-02",nome(ana),"40901106","Ecodoppler","200","0.5","100","Faturado"))),usuario);
        var producaoJulho=service.importarProducao(hospital,ana,"2026-07",planilha(List.of(List.of("Atendimento","Dt."),List.of("700","2026-07-10"))),usuario);
        var producaoAgosto=service.importarProducao(hospital,ana,"2026-08",planilha(List.of(List.of("Atendimento","Dt."),List.of("800","2026-08-20"))),usuario);
        var producaoSemRelacao=service.importarProducao(hospital,ana,"2026-05",planilha(List.of(List.of("Atendimento","Dt."),List.of("500","2026-05-05"))),usuario);
        assertThat(revisoes.carregar(producaoJulho.relatorioId()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PENDENTE);
        // NF de setembro com exames de julho, agosto e setembro.
        var nf=service.importarHospital(hospital,"2026-09",planilha(List.of(cabecalho,
                List.of("700","2026-07-10",nome(ana),"40901106","Ecodoppler","200","0.5","100","Faturado"),
                List.of("800","2026-08-20",nome(ana),"40901106","Ecodoppler","200","0.5","100","Faturado"),
                List.of("900","2026-09-15",nome(ana),"40901106","Ecodoppler","200","0.5","100","Faturado"))),usuario);
        assertThat(reconciliacao.competenciasDosExames(nf.arquivoId())).containsExactly(Map.entry("2026-07",1L),Map.entry("2026-08",1L),Map.entry("2026-09",1L));
        var reconciliadas=reconciliacao.reconciliarAfetadas(hospital,nf.arquivoId());
        assertThat(reconciliadas).extracting(ReconciliacaoAutomaticaService.Reconciliada::competencia).containsExactly("2026-07","2026-08");
        assertThat(reconciliadas).allSatisfy(r->{
            assertThat(r.erro()).isNull();
            assertThat(revisoes.carregar(r.relatorioNovo()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        });
        // A producao sem atendimentos na planilha nao ganha nova versao.
        assertThat(jdbc.queryForObject("select count(*) from conciliacao_visitas where anterior_id=?",Long.class,producaoSemRelacao.relatorioId())).isZero();
        // No acompanhamento, cada exame aparece na competencia do procedimento, faturado em 09.
        var julho=acompanhamento.consultar(hospital,"2026-07").visitas();
        assertThat(julho).singleElement().satisfies(item->{
            assertThat(item.competenciaExame()).isEqualTo("2026-07");
            assertThat(item.competencia()).isEqualTo("2026-09");
            assertThat(item.etapa()).isEqualTo(AcompanhamentoBaseHospitalarService.Etapa.PAGO);
        });
    }
    @Test void mesmoExameRepetidoNoMesmoAtendimentoContinuaEmAnalise() throws Exception {
        var cabecalho=List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor");
        var linha=List.of("57480748","2026-09-18",nome(ana),"40901106","Ecodopplercardiograma Transtoracico","266.12","0.5","133.06","Faturado");
        var resultado=service.importarHospital(hospital,"2026-09",planilha(List.of(cabecalho,linha,linha)),usuario);
        assertThat(resultado.divergencias()).isEqualTo(1);
    }

    @Test void producaoSemAtendimentoAguardaHospitalEConciliaPorDataEMedicoNaAtualizacao() throws Exception {
        var cabecalho=List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor");
        service.importarHospital(hospital,"2026-08",planilha(List.of(cabecalho,List.of("500","2026-08-10",nome(ana),"101","Visita","100","1","100","Faturado"))),usuario);
        var producao=planilha(List.of(List.of("Atendimento","Dt."),List.of("","2026-09-15"),List.of("","2026-09-16")));
        long relatorio=service.importarProducao(hospital,ana,"2026-09",producao,usuario).relatorioId();
        assertThat(revisoes.carregar(relatorio).atual().visitas()).allSatisfy(v->{
            assertThat(v.status()).isEqualTo(ConciliadorVisitas.Status.PENDENTE);
            assertThat(v.atendimento()).isEmpty();
            assertThat(v.motivo()).contains("sem numero de atendimento");
        });
        // Chega a planilha de setembro: uma visita da Ana em 15/09 e uma do Bruno em 16/09.
        service.importarHospital(hospital,"2026-09",planilha(List.of(cabecalho,
                List.of("777","2026-09-15",nome(ana),"101","Visita","120","1","120","Faturado"),
                List.of("778","2026-09-16",nome(bruno),"101","Visita","90","1","90","Faturado"))),usuario);
        long nova=service.atualizar(relatorio,revisoes.carregar(relatorio).versao());
        var visitas=revisoes.carregar(nova).atual().visitas();
        assertThat(visitas.getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        assertThat(visitas.getFirst().atendimento()).isEqualTo("777");
        assertThat(visitas.getFirst().repasseEfetivo()).isEqualByComparingTo("120");
        assertThat(visitas.get(1).status()).as("visita do outro medico na mesma data nao serve").isEqualTo(ConciliadorVisitas.Status.PENDENTE);
        assertThatThrownBy(()->service.importarProducao(hospital,null,"VARIOS","2026-09",
                planilha(List.of(List.of("Atendimento","Dt.","Medico"),List.of("","2026-09-15",""))),usuario))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Informe Atendimento ou o Medico");
    }

    @Test void producaoPorEmpresaAlimentaSomenteODashboardDaEmpresaAtribuida() throws Exception {
        long clinica=empresas.salvar(null,new EmpresaClienteService.Dados("Clinica "+UUID.randomUUID(),null,true,0L)).id();
        long grupo=empresas.salvar(null,new EmpresaClienteService.Dados("Grupo "+UUID.randomUUID(),null,true,0L)).id();
        jdbc.update("insert into medico_empresa(medico_id,empresa_id) values(?,?),(?,?),(?,?)",ana,clinica,ana,grupo,bruno,grupo);
        service.importarHospital(hospital,"2026-09",hospital(nome(ana),nome(bruno)),usuario);
        assertThatThrownBy(()->service.importarProducao(hospital,ana,null,"UNICO","2026-09",producao(),usuario))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mais de uma empresa");
        assertThatThrownBy(()->service.importarProducao(hospital,bruno,clinica,"UNICO","2026-09",producao(),usuario))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nao pertence");
        var daAna=service.importarProducao(hospital,ana,clinica,"UNICO","2026-09",producao(),usuario);
        var doBruno=service.importarProducao(hospital,bruno,null,"UNICO","2026-09",producao(),usuario);
        assertThat(jdbc.queryForObject("select empresa_id from conciliacao_visitas where id=?",Long.class,doBruno.relatorioId())).isEqualTo(grupo);
        liberacoes.liberar(daAna.relatorioId(),new LiberacaoRelatorioService.Dados(0L,"Publicacao",true),usuario);
        liberacoes.liberar(doBruno.relatorioId(),new LiberacaoRelatorioService.Dados(0L,"Publicacao",true),usuario);
        recebimentos.registrar(daAna.relatorioId(),2,new RecebimentoService.Dados(new BigDecimal("40"),LocalDate.of(2026,9,2),"Parcial",0L),usuario);

        var daClinica=painel.consultar(clinica,null,null,null,null);
        assertThat(daClinica.visitas()).extracting(PainelEmpresaService.Visita::medicoId).containsOnly(ana);
        assertThat(daClinica.resumo().faturado()).isEqualByComparingTo("100");
        assertThat(daClinica.resumo().recebido()).isEqualByComparingTo("40");
        assertThat(daClinica.medicos()).extracting(PainelEmpresaService.MedicoResumo::id).containsExactly(ana);
        var doGrupo=painel.consultar(grupo,null,null,null,null);
        assertThat(doGrupo.visitas()).extracting(PainelEmpresaService.Visita::medicoId).containsOnly(bruno);
        assertThat(painel.consultar(grupo,ana,null,null,null).visitas()).isEmpty();
        assertThat(painel.consultar(grupo,bruno,LocalDate.of(2026,10,1),null,null).visitas()).isEmpty();
        assertThatThrownBy(()->painel.consultar(clinica,bruno,null,null,null)).isInstanceOf(IllegalArgumentException.class);

        empresas.atribuir(daAna.relatorioId(),grupo);
        assertThat(painel.consultar(clinica,null,null,null,null).visitas()).isEmpty();
        assertThat(painel.consultar(grupo,null,null,null,null).visitas()).extracting(PainelEmpresaService.Visita::medicoId).containsOnly(ana,bruno);
    }

    @Test void exclusaoApagaCadeiaPublicacoesEFinanceiroMantendoVisitasDoHospital() throws Exception {
        service.importarHospital(hospital,"2026-09",hospitalSituacao("Faturado","100","100"),usuario);
        var producao=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        long primeira=producao.relatorioId();
        var publicada=liberacoes.liberar(primeira,new LiberacaoRelatorioService.Dados(0L,"Publicacao",true),usuario);
        jdbc.update("insert into ciencia_relatorio(liberacao_id,medico_id,usuario_id) values(?,?,?)",publicada.publicado().id(),ana,usuario.id());
        recebimentos.registrar(primeira,2,new RecebimentoService.Dados(new BigDecimal("40"),LocalDate.of(2026,9,2),"Parcial",0L),usuario);
        service.importarHospital(hospital,"2026-09","ATUALIZAR",hospitalSituacao("Faturado","150","150"),usuario);
        long nova=service.atualizar(primeira,0);
        long visitasHospital=jdbc.queryForObject("select count(*) from visita_base_hospitalar where hospital_id=?",Long.class,hospital);

        var resultado=exclusoes.excluir(nova,usuario);

        assertThat(resultado.relatorios()).containsExactly(primeira,nova);
        assertThat(resultado.publicacoes()).isEqualTo(1);
        assertThat(resultado.recebimentos()).isEqualTo(1);
        String cadeia="{"+primeira+","+nova+"}";
        for(String sql:List.of("select count(*) from conciliacao_visitas where id=any(?::bigint[])",
                "select count(*) from liberacao_relatorio where relatorio_raiz_id=any(?::bigint[])",
                "select count(*) from recebimento_visita where relatorio_raiz_id=any(?::bigint[])",
                "select count(*) from vinculo_base_hospitalar where relatorio_id=any(?::bigint[])",
                "select count(*) from reserva_base_hospitalar where relatorio_raiz_id=any(?::bigint[])",
                "select count(*) from arquivo_base_hospitalar where relatorio_id=any(?::bigint[])"))
            assertThat(jdbc.queryForObject(sql,Long.class,cadeia)).as(sql).isZero();
        assertThat(jdbc.queryForObject("select count(*) from visita_base_hospitalar where hospital_id=?",Long.class,hospital)).isEqualTo(visitasHospital);
        assertThat(jdbc.queryForObject("select count(*) from relatorio_exclusao_auditoria where relatorio_raiz_id=? and publicacoes=1 and recebimentos=1",Long.class,primeira)).isEqualTo(1);
        // A mesma planilha pode ser importada de novo e volta a conciliar as visitas liberadas.
        var reimportada=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        assertThat(reimportada.repetido()).isFalse();
        assertThat(revisoes.carregar(reimportada.relatorioId()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        assertThatThrownBy(()->exclusoes.excluir(nova,usuario)).isInstanceOf(br.com.faturamed.shared.RecursoNaoEncontradoException.class);
    }

    @Test void arredondaPorVisitaAntesDeSomarEReceberPreservandoArquivo() throws Exception {
        var arquivo=planilha(List.of(List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor"),
                List.of("123","2026-09-01",nome(ana),"101","Visita","157.76","0.85","134.096","Faturado"),
                List.of("124","2026-09-02",nome(ana),"101","Visita","157.76","0.85","134.096","Faturado")));
        var importacao=service.importarHospital(hospital,"2026-09",arquivo,usuario);
        var producao=planilha(List.of(List.of("Atendimento","Dt."),List.of("123","2026-09-01"),List.of("124","2026-09-02")));
        var resultado=service.importarProducao(hospital,ana,"2026-09",producao,usuario);
        assertThat(revisoes.carregar(resultado.relatorioId()).atual().repasseCorrespondente()).isEqualByComparingTo("268.20");
        assertThat(recebimentos.listar(resultado.relatorioId()).visitas()).allSatisfy(visita->assertThat(visita.faturado()).isEqualByComparingTo("134.10"));
        recebimentos.registrar(resultado.relatorioId(),2,new RecebimentoService.Dados(new BigDecimal("134.10"),LocalDate.of(2026,9,3),"Quitacao pelo valor arredondado",0L),usuario);
        assertThat(recebimentos.listar(resultado.relatorioId()).visitas().getFirst().saldo()).isEqualByComparingTo("0.00");
        assertThat(acompanhamento.consultar(hospital).faturado()).isEqualByComparingTo("268.20");
        assertThat((byte[])service.arquivo(importacao.arquivoId()).get("conteudo")).isEqualTo(arquivo.getBytes());
        long nova=service.atualizar(resultado.relatorioId(),0);
        assertThat(revisoes.carregar(nova).atual().repasseCorrespondente()).isEqualByComparingTo("268.20");
        assertThat(recebimentos.listar(nova).visitas().getFirst().recebido()).isEqualByComparingTo("134.10");
    }

    @Test void guardaHospitalSemProducaoEPreservaOriginalNoReenvio() throws Exception {
        var arquivo=hospital(nome(ana));
        var resultado=service.importarHospital(hospital,"2026-09",arquivo,usuario);
        assertThat(service.visitas(hospital)).singleElement().satisfies(visita->assertThat(visita.get("situacao")).isEqualTo("AGUARDANDO_PRODUCAO"));
        assertThat((byte[])service.arquivo(resultado.arquivoId()).get("conteudo")).isEqualTo(arquivo.getBytes());
        assertThat(service.importarHospital(hospital,"2026-09",arquivo,usuario).repetido()).isTrue();
        assertThat(service.visitas(hospital)).hasSize(1);
    }

    @Test void importacoesDeCompetenciasDiferentesGuardamArquivoEQuantidade() throws Exception {
        var cab=List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Regra","Vl. A Repassar","Setor");
        var jan=service.importarHospital(hospital,"2026/01",planilha(List.of(cab,
                List.of("701","2026-01-05",nome(ana),"101","Visita","100","1","100","Faturado"),
                List.of("702","2026-01-06",nome(ana),"101","Visita","100","1","100","Faturado"))),usuario);
        var fev=service.importarHospital(hospital,"2026/02",planilha(List.of(cab,
                List.of("801","2026-02-05",nome(ana),"101","Visita","100","1","100","Faturado"),
                List.of("802","2026-02-06",nome(ana),"101","Visita","100","1","100","Faturado"),
                List.of("803","2026-01-30",nome(ana),"101","Visita","100","1","100","Faturado"))),usuario);
        assertThat(jan.foraDaCompetencia()).isZero();
        assertThat(fev.foraDaCompetencia()).isEqualTo(1);
        var hospitalares=service.arquivos(hospital).stream().filter(a->"HOSPITAL".equals(a.get("tipo"))).toList();
        assertThat(hospitalares).extracting(a->a.get("competencia")).containsExactly("2026-02","2026-01");
        assertThat(hospitalares).extracting(a->((Number)a.get("quantidade_registros")).intValue()).containsExactly(3,2);
        assertThat(hospitalares).allSatisfy(a->assertThat(a.get("nome")).isNotNull());
        assertThat(acompanhamento.consultar(hospital).visitasDistintas()).isEqualTo(5);
        // O exame de 30/01 veio na planilha de 02, mas pertence a competencia do procedimento (01).
        assertThat(acompanhamento.consultar(hospital,"2026/01").visitasDistintas()).isEqualTo(3);
        assertThat(acompanhamento.consultar(hospital,"2026-02").visitasDistintas()).isEqualTo(2);
    }

    @Test void mesmoAtendimentoDataComDoisMedicosGeraVinculosDiferentes() throws Exception {
        var arquivo=hospital(nome(ana),nome(bruno));
        assertThat(service.importarHospital(hospital,"2026-09",arquivo,usuario).divergencias()).isZero();
        var producao=producao();
        var primeira=service.importarProducao(hospital,ana,"2026-09",producao,usuario);
        var segunda=service.importarProducao(hospital,bruno,"2026-09",producao,usuario);
        var visitaAna=revisoes.carregar(primeira.relatorioId()).atual().visitas().getFirst();
        var visitaBruno=revisoes.carregar(segunda.relatorioId()).atual().visitas().getFirst();
        assertThat(visitaAna.hospital().linha()).isNotEqualTo(visitaBruno.hospital().linha());
        assertThat(visitaAna.medicoCadastroId()).isEqualTo(ana);
        assertThat(service.visitas(hospital)).allSatisfy(visita->assertThat(visita.get("situacao")).isEqualTo("CONCILIADA"));
        assertThat(service.importarProducao(hospital,ana,"2026-09",producao,usuario).relatorioId()).isEqualTo(primeira.relatorioId());
    }

    @Test void duplicidadeNaMesmaCompetenciaPreservaOriginalEHistoricoSemExigirPagamento() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana),nome(ana)),usuario);
        var repetida=service.visitas(hospital).stream().filter(visita->visita.get("decisao").equals("EM_ANALISE")).findFirst().orElseThrow();
        int original=((Number)repetida.get("anterior_id")).intValue();
        var producao=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        assertThat(revisoes.carregar(producao.relatorioId()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        service.decidir(id(repetida),new BaseHospitalarService.Decisao("DUPLICADO_MESMA_COMPETENCIA",original,"Repeticao confirmada no mesmo arquivo",null),usuario);
        assertThat(service.historico(id(repetida))).singleElement().satisfies(item->{
            assertThat(item.get("decisao")).isEqualTo("DUPLICADO_MESMA_COMPETENCIA");
            assertThat(item.get("anterior_id")).isEqualTo(original);
            assertThat(item.get("responsavel")).isNotNull();
        });
        assertThat(service.visitas(hospital)).anySatisfy(item->assertThat(item.get("situacao")).isEqualTo("DUPLICADO_MESMA_COMPETENCIA"));
        long nova=service.atualizar(producao.relatorioId(),0);
        assertThat(revisoes.carregar(nova).atual().visitas().getFirst().hospital().linha()).isEqualTo(original);
        var resumo=acompanhamento.consultar(hospital);
        assertThat(resumo.visitasDistintas()).isEqualTo(1);
        assertThat(resumo.duplicadas()).isEqualTo(1);
        assertThat(resumo.ocorrenciasEmAnalise()).isZero();
        assertThat(resumo.faturado()).isEqualByComparingTo("100");
        assertThat(resumo.recebido()).isEqualByComparingTo("100");
        assertThatThrownBy(()->service.decidir(id(repetida),new BaseHospitalarService.Decisao("VISITA_DISTINTA",null,"Nova tentativa indevida",null),usuario)).isInstanceOf(ConflitoRevisaoException.class);
    }

    @Test void duplicidadeNaMesmaCompetenciaRejeitaMesDiferenteEOriginalIncompativel() throws Exception {
        var arquivo=hospital(nome(ana),nome(bruno));
        service.importarHospital(hospital,"2026-09",arquivo,usuario);
        service.importarHospital(hospital,"2026-10",arquivo,usuario);
        var visitas=service.visitas(hospital);
        var repetida=visitas.stream().filter(item->item.get("decisao").equals("EM_ANALISE") && item.get("medico_nome").equals(nome(ana))).findFirst().orElseThrow();
        int original=((Number)repetida.get("anterior_id")).intValue();
        int outro=id(visitas.stream().filter(item->item.get("decisao").equals("ORIGINAL") && item.get("medico_nome").equals(nome(bruno))).findFirst().orElseThrow());
        assertThatThrownBy(()->service.decidir(id(repetida),new BaseHospitalarService.Decisao("DUPLICADO_MESMA_COMPETENCIA",original,"Repeticao confirmada",null),usuario)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("competencias iguais");
        assertThatThrownBy(()->service.decidir(id(repetida),new BaseHospitalarService.Decisao("DUPLICADO_MESMA_COMPETENCIA",outro,"Repeticao confirmada",null),usuario)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("medico");
        assertThatThrownBy(()->service.decidir(id(repetida),new BaseHospitalarService.Decisao("DUPLICADO_MESMA_COMPETENCIA",null,"Repeticao confirmada",null),usuario)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ID original");
        assertThat(service.historico(id(repetida))).isEmpty();
    }

    @Test void repeticaoEmOutroMesExigeDecisaoENaoDuplicaRecebimentos() throws Exception {
        var arquivo=hospital(nome(ana));
        service.importarHospital(hospital,"2026-09",arquivo,usuario);
        var primeira=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        int original=revisoes.carregar(primeira.relatorioId()).atual().visitas().getFirst().hospital().linha();
        recebimentos.registrar(primeira.relatorioId(),2,new RecebimentoService.Dados(new BigDecimal("100"),LocalDate.of(2026,9,2),"Confirmado",0L),usuario);
        assertThat(service.importarHospital(hospital,"2026-10",arquivo,usuario).divergencias()).isEqualTo(1);
        var repetida=service.visitas(hospital).stream().filter(visita->visita.get("decisao").equals("EM_ANALISE")).findFirst().orElseThrow();
        service.decidir(id(repetida),new BaseHospitalarService.Decisao("DUPLICADO_PAGO_OUTRO_MES",original,"Mesma visita reapresentada","Pagamento confirmado em setembro"),usuario);
        assertThat(service.historico(id(repetida))).hasSize(1);
        var segunda=service.importarProducao(hospital,ana,"2026-10",producao(),usuario);
        assertThat(revisoes.carregar(segunda.relatorioId()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        assertThat(revisoes.carregar(segunda.relatorioId()).atual().visitas().getFirst().motivo())
                .contains("classificada como duplicado pago em outro mes").doesNotContain("em analise");
        assertThat(new AcompanhamentoRevisao().analisar(revisoes.carregar(segunda.relatorioId())).visitas().getFirst().categoria())
                .isEqualTo(AcompanhamentoRevisao.Categoria.DUPLICIDADE);
        long atualizada=service.atualizar(segunda.relatorioId(),0);
        assertThat(revisoes.carregar(atualizada).atual().visitas().getFirst().motivo()).doesNotContain("em analise");
        assertThat(jdbc.queryForObject("select count(*) from vinculo_base_hospitalar where visita_id=?",Long.class,original)).isEqualTo(1);
        assertThat(recebimentos.listar(primeira.relatorioId()).visitas().getFirst().recebido()).isEqualByComparingTo("100");
    }

    @Test void bloqueiaRevisaoQueTentariaConsumirVisitaDeOutraProducao() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var primeira=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        int original=revisoes.carregar(primeira.relatorioId()).atual().visitas().getFirst().hospital().linha();
        var segunda=service.importarProducao(hospital,ana,"2026-10",producao(),usuario);
        var pedido=new RevisaoVisitaRequest(RevisaoVisitaRequest.Acao.CONFIRMAR_CORRESPONDENCIA,original,"Teste","Confirmar mesmo atendimento",0L,null);
        assertThat(revisoes.carregar(segunda.relatorioId()).atual().visitas().getFirst().motivo())
                .contains("historico de outra producao").doesNotContain("em analise");
        assertThatThrownBy(()->revisoes.revisar(segunda.relatorioId(),2,pedido)).isInstanceOf(ConflitoRevisaoException.class).hasMessageContaining("ja vinculada");
    }

    @Test void novaVersaoMantemIdRecebimentoEReavaliaPendencias() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var primeira=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        int original=revisoes.carregar(primeira.relatorioId()).atual().visitas().getFirst().hospital().linha();
        recebimentos.registrar(primeira.relatorioId(),2,new RecebimentoService.Dados(new BigDecimal("40"),LocalDate.of(2026,9,2),"Parcial",0L),usuario);
        long nova=service.atualizar(primeira.relatorioId(),0);
        assertThat(revisoes.carregar(nova).atual().visitas().getFirst().hospital().linha()).isEqualTo(original);
        assertThat(recebimentos.listar(nova).visitas().getFirst().recebido()).isEqualByComparingTo("40");
        assertThat(jdbc.queryForObject("select relatorio_id from vinculo_base_hospitalar where visita_id=?",Long.class,original)).isEqualTo(nova);
    }

    @Test void repeticaoAntesDaProducaoBloqueiaVinculoAteAnalise() throws Exception {
        var arquivo=hospital(nome(ana));
        service.importarHospital(hospital,"2026-09",arquivo,usuario);
        service.importarHospital(hospital,"2026-10",arquivo,usuario);
        var producao=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        assertThat(revisoes.carregar(producao.relatorioId()).atual().visitas().getFirst().hospital()).isNull();
        assertThat(revisoes.carregar(producao.relatorioId()).atual().visitas().getFirst().motivo()).contains("repeticao hospitalar ainda em analise");
        var repetida=service.visitas(hospital).stream().filter(visita->visita.get("decisao").equals("EM_ANALISE")).findFirst().orElseThrow();
        service.decidir(id(repetida),new BaseHospitalarService.Decisao("VISITA_DISTINTA",null,"Duas visitas distintas conferidas",null),usuario);
        long nova=service.atualizar(producao.relatorioId(),0);
        assertThat(revisoes.carregar(nova).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        assertThat(service.visitas(hospital)).hasSize(2);
    }

    @Test void novaVisitaDoHospitalResolveProducaoSemCorrespondencia() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(bruno)),usuario);
        var primeira=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        assertThat(revisoes.carregar(primeira.relatorioId()).atual().visitas().getFirst().hospital()).isNull();
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        long nova=service.atualizar(primeira.relatorioId(),0);
        assertThat(revisoes.carregar(nova).atual().visitas().getFirst().hospital()).isNotNull();
        assertThat(revisoes.carregar(nova).atual().visitas().getFirst().medicoCadastroId()).isEqualTo(ana);
    }

    @Test void revisaoQueRemoveVinculoNaoLiberaVisitaParaOutraProducao() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var primeira=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        revisoes.revisar(primeira.relatorioId(),2,new RevisaoVisitaRequest(RevisaoVisitaRequest.Acao.MANTER_DIVERGENTE,null,"Teste","Conferir informacoes da visita",0L,null));
        var segunda=service.importarProducao(hospital,ana,"2026-10",producao(),usuario);
        assertThat(revisoes.carregar(segunda.relatorioId()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        assertThat(jdbc.queryForObject("select count(*) from reserva_base_hospitalar",Long.class)).isGreaterThan(0);
    }

    @Test void coletivaVinculaDoisMedicosNoMesmoDiaEPreservaIdsNaAtualizacao() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana),nome(bruno)),usuario);
        var arquivo=planilha(List.of(List.of("Atendimento","Dt.","Medico"),
                List.of("123","2026-09-01",nome(ana)),List.of("123","2026-09-01",nome(bruno))));
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario);
        var visitas=revisoes.carregar(resultado.relatorioId()).atual().visitas();
        assertThat(visitas).extracting(ConciliadorVisitas.Visita::medicoCadastroId).containsExactly(ana,bruno);
        assertThat(visitas).allSatisfy(visita->assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.PAGA));
        assertThat(visitas).extracting(visita->visita.hospital().linha()).doesNotHaveDuplicates();
        assertThat(service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario).relatorioId()).isEqualTo(resultado.relatorioId());
        recebimentos.registrar(resultado.relatorioId(),2,new RecebimentoService.Dados(new BigDecimal("30"),LocalDate.of(2026,9,2),"Recebimento Ana",0L),usuario);
        long nova=service.atualizar(resultado.relatorioId(),0);
        assertThat(revisoes.carregar(nova).atual().visitas()).extracting(visita->visita.hospital().linha())
                .containsExactlyElementsOf(visitas.stream().map(visita->visita.hospital().linha()).toList());
        assertThat(recebimentos.listar(nova).visitas().getFirst().recebido()).isEqualByComparingTo("30");
        assertThat(service.arquivos(hospital)).anySatisfy(registro->{
            assertThat(registro.get("modo_producao")).isEqualTo("VARIOS");
            assertThat(registro.get("relatorio_id")).isEqualTo(nova);
        });
    }

    @Test void coletivaSemMedicoOuComHomonimoNaoEscolheHospitalAutomaticamente() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana),nome(bruno)),usuario);
        jdbc.update("update medico_cadastro set nome=? where id=?",nome(ana),bruno);
        var arquivo=planilha(List.of(List.of("Atendimento","Dt.","Medico"),
                List.of("123","2026-09-01",""),List.of("123","2026-09-01",nome(ana)),List.of("123","2026-09-01","Nao cadastrado")));
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario);
        assertThat(revisoes.carregar(resultado.relatorioId()).atual().visitas()).hasSize(3).allSatisfy(visita->{
            assertThat(visita.hospital()).isNull();
            assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
            assertThat(visita.candidatos()).hasSize(2);
        });
    }

    @Test void coletivaAgrupaAliasesEImpedeDuasLinhasUsaremMesmaVisita() throws Exception {
        String alias="Alias "+UUID.randomUUID();
        jdbc.update("insert into medico_alias(medico_id,nome,normalizado) values(?,?,?)",ana,alias,LeitorPlanilhaVisitas.normalizar(alias));
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var arquivo=planilha(List.of(List.of("Atendimento","Dt.","Medico"),
                List.of("123","2026-09-01",alias),List.of("123","2026-09-01",nome(ana))));
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario);
        assertThat(revisoes.carregar(resultado.relatorioId()).atual().visitas()).allSatisfy(visita->{
            assertThat(visita.hospital()).isNull();
            assertThat(visita.medicoCadastroId()).isEqualTo(ana);
            assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        });
    }

    @Test void coletivaNaoReutilizaVisitaConsumidaPorProducaoIndividual() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana),nome(bruno)),usuario);
        service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        var arquivo=planilha(List.of(List.of("Atendimento","Dt.","Medico"),
                List.of("123","2026-09-01",nome(ana)),List.of("123","2026-09-01",nome(bruno))));
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario);
        var visitas=revisoes.carregar(resultado.relatorioId()).atual().visitas();
        assertThat(visitas.getFirst().status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        assertThat(visitas.getFirst().hospital()).isNull();
        assertThat(visitas.get(1).hospital()).isNotNull();
        assertThat(visitas.get(1).medicoCadastroId()).isEqualTo(bruno);
    }

    @Test void validaModoDeProducaoESelecaoDoMedico() throws Exception {
        var arquivo=producao();
        assertThatThrownBy(()->service.importarProducao(hospital,null,"UNICO","2026-09",arquivo,usuario)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.importarProducao(hospital,ana,"VARIOS","2026-09",arquivo,usuario)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->service.importarProducao(hospital,null,"INVALIDO","2026-09",arquivo,usuario)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void revisaoColetivaNaoPodeAssociarMedicoHospitalarDiferenteDaLinha() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana),nome(bruno)),usuario);
        var arquivo=planilha(List.of(List.of("Atendimento","Dt.","Medico"),List.of("123","2026-09-01",nome(ana))));
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario);
        int idBruno=service.visitas(hospital).stream().filter(visita->visita.get("medico_nome").equals(nome(bruno))).mapToInt(this::id).findFirst().orElseThrow();
        var pedido=new RevisaoVisitaRequest(RevisaoVisitaRequest.Acao.CONFIRMAR_CORRESPONDENCIA,idBruno,"Teste","Tentativa de associar outro medico",0L,null);
        assertThatThrownBy(()->revisoes.revisar(resultado.relatorioId(),2,pedido)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("medico hospitalar");
    }

    @Test void coletivaSemMedicoInfereCorrespondenciaUnicaEPreservaFonte() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",producao(),usuario);
        var visita=revisoes.carregar(resultado.relatorioId()).atual().visitas().getFirst();
        assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        assertThat(visita.medicoCadastroId()).isEqualTo(ana);
        assertThat(visita.hospital()).isNotNull();
        assertThat(visita.original().getOrDefault("medico","")).isEmpty();
        assertThat(visita.medicoProducao().preenchido()).isTrue();
        assertThat(visita.motivo()).contains("correspondencia hospitalar unica");
        assertThat(service.visitas(hospital)).singleElement().satisfies(registro->assertThat(registro.get("situacao")).isEqualTo("CONCILIADA"));
    }

    @Test void coletivaSemMedicoESemHospitalFicaPendenteENaoPresumeIdentidade() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var arquivo=planilha(List.of(List.of("Atendimento","Dt."),List.of("999","2026-09-01")));
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario);
        var visita=revisoes.carregar(resultado.relatorioId()).atual().visitas().getFirst();
        assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.PENDENTE);
        assertThat(visita.medicoCadastroId()).isNull();
        assertThat(visita.hospital()).isNull();
    }

    @Test void inferenciaNaoSobrescreveMedicoInformadoDesconhecido() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var arquivo=planilha(List.of(List.of("Atendimento","Dt.","Medico"),List.of("123","2026-09-01","Outro profissional")));
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario);
        var visita=revisoes.carregar(resultado.relatorioId()).atual().visitas().getFirst();
        assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        assertThat(visita.medicoCadastroId()).isNull();
        assertThat(visita.hospital()).isNull();
    }

    @Test void linhasSemMedicoDisputandoUnicoRegistroNaoSaoVinculadas() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var arquivo=planilha(List.of(List.of("Atendimento","Dt.","Medico"),List.of("123","2026-09-01",""),List.of("123","2026-09-01",nome(ana))));
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",arquivo,usuario);
        assertThat(revisoes.carregar(resultado.relatorioId()).atual().visitas()).allSatisfy(visita->{
            assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
            assertThat(visita.hospital()).isNull();
        });
    }

    @Test void inferenciaMantemAmbiguidadeMesmoComDoisRegistrosDoMesmoMedico() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana),nome(ana)),usuario);
        var repetida=service.visitas(hospital).stream().filter(visita->visita.get("decisao").equals("EM_ANALISE")).findFirst().orElseThrow();
        service.decidir(id(repetida),new BaseHospitalarService.Decisao("VISITA_DISTINTA",null,"Procedimentos distintos conferidos",null),usuario);
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",producao(),usuario);
        var visita=revisoes.carregar(resultado.relatorioId()).atual().visitas().getFirst();
        assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        assertThat(visita.medicoCadastroId()).isNull();
        assertThat(visita.hospital()).isNull();
    }

    @Test void atualizacaoResolveInferenciaAposCadastroSemAlterarFonteOriginal() throws Exception {
        String nomeHospital="Sem cadastro "+UUID.randomUUID();
        service.importarHospital(hospital,"2026-09",hospital(nomeHospital),usuario);
        var resultado=service.importarProducao(hospital,null,"VARIOS","2026-09",producao(),usuario);
        assertThat(revisoes.carregar(resultado.relatorioId()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.DIVERGENTE);
        jdbc.update("insert into medico_alias(medico_id,nome,normalizado) values(?,?,?)",ana,nomeHospital,LeitorPlanilhaVisitas.normalizar(nomeHospital));
        long nova=service.atualizar(resultado.relatorioId(),0);
        var visita=revisoes.carregar(nova).atual().visitas().getFirst();
        assertThat(visita.medicoCadastroId()).isEqualTo(ana);
        assertThat(visita.hospital()).isNotNull();
        assertThat(visita.original().getOrDefault("medico","")).isEmpty();
    }

    @Test void atualizacaoHospitalarMantemIdEPermaneceFaturada() throws Exception {
        var original=hospitalSituacao("Em analise","100","100");
        var arquivoOriginal=service.importarHospital(hospital,"2026-09",original,usuario);
        var producao=service.importarProducao(hospital,null,"VARIOS","2026-09",producao(),usuario);
        var primeira=revisoes.carregar(producao.relatorioId()).atual().visitas().getFirst();
        assertThat(primeira.status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        var resultado=service.importarHospital(hospital,"2026-09","ATUALIZAR",hospitalSituacao("Faturado","100","100"),usuario);
        assertThat(resultado.atualizadas()).isEqualTo(1);
        assertThat(resultado.divergencias()).isZero();
        assertThat(service.visitas(hospital)).hasSize(1);
        long nova=service.atualizar(producao.relatorioId(),0);
        var visita=revisoes.carregar(nova).atual().visitas().getFirst();
        assertThat(visita.hospital().linha()).isEqualTo(primeira.hospital().linha());
        assertThat(visita.status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        assertThat((byte[])service.arquivo(arquivoOriginal.arquivoId()).get("conteudo")).isEqualTo(original.getBytes());
        assertThat(service.historico(visita.hospital().linha())).singleElement().satisfies(evento->assertThat(evento.get("decisao")).isEqualTo("ATUALIZACAO_HOSPITALAR"));
    }

    @Test void atualizacaoNaoEscolheEntreDuasVisitasEquivalentes() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana),nome(ana)),usuario);
        var repetida=service.visitas(hospital).stream().filter(visita->visita.get("decisao").equals("EM_ANALISE")).findFirst().orElseThrow();
        service.decidir(id(repetida),new BaseHospitalarService.Decisao("VISITA_DISTINTA",null,"Duas visitas legitimas distintas",null),usuario);
        var resultado=service.importarHospital(hospital,"2026-10","ATUALIZAR",hospitalSituacao("Em analise","100","100"),usuario);
        assertThat(resultado.atualizadas()).isZero();
        assertThat(resultado.divergencias()).isEqualTo(1);
    }

    @Test void repeticaoNoArquivoDeAtualizacaoNaoAtualizaOriginal() throws Exception {
        service.importarHospital(hospital,"2026-09",hospitalSituacao("Em analise","100","100"),usuario);
        var resultado=service.importarHospital(hospital,"2026-09","ATUALIZAR",hospital(nome(ana),nome(ana)),usuario);
        assertThat(resultado.atualizadas()).isZero();
        assertThat(resultado.divergencias()).isEqualTo(2);
        assertThat(jdbc.queryForObject("select campos->>'setor' from visita_base_hospitalar where hospital_id=? and decisao='ORIGINAL'",String.class,hospital)).isEqualTo("Em analise");
    }

    @Test void atualizacaoMantemRevisaoManualESeusValores() throws Exception {
        service.importarHospital(hospital,"2026-09",hospitalSituacao("Em analise","100","100"),usuario);
        var producao=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        var decisao=revisoes.revisar(producao.relatorioId(),2,new RevisaoVisitaRequest(RevisaoVisitaRequest.Acao.MANTER_PENDENTE,null,"Teste","Aguardando apuracao administrativa",0L,null));
        service.importarHospital(hospital,"2026-09","ATUALIZAR",hospitalSituacao("Faturado","100","100"),usuario);
        long nova=service.atualizar(producao.relatorioId(),decisao.versao());
        assertThat(revisoes.carregar(nova).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PENDENTE);
        assertThat(revisoes.carregar(nova).atual().visitas().getFirst().candidatos()).singleElement()
                .satisfies(c->assertThat(c.setor()).isEqualTo("Faturado"));
        assertThat(revisoes.carregar(nova).historico()).hasSize(1);
    }

    @Test void atualizacaoMantemPagaCorrespondenciaConfirmadaComQualquerSetor() throws Exception {
        service.importarHospital(hospital,"2026-09",hospitalSituacao("Em analise","100","100"),usuario);
        var producao=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        int visitaHospitalId=revisoes.carregar(producao.relatorioId()).atual().visitas().getFirst().hospital().linha();
        var decisao=revisoes.revisar(producao.relatorioId(),2,new RevisaoVisitaRequest(RevisaoVisitaRequest.Acao.CONFIRMAR_CORRESPONDENCIA,visitaHospitalId,"Teste","Correspondencia confirmada aguardando faturamento",0L,null));
        assertThat(revisoes.carregar(producao.relatorioId()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        service.importarHospital(hospital,"2026-09","ATUALIZAR",hospitalSituacao("Faturado","100","100"),usuario);
        long nova=service.atualizar(producao.relatorioId(),decisao.versao());
        var visitaAtualizada=revisoes.carregar(nova).atual().visitas().getFirst();
        assertThat(visitaAtualizada.status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        assertThat(visitaAtualizada.hospital().setor()).isEqualTo("Faturado");
        assertThat(revisoes.carregar(nova).historico()).hasSize(1);
    }

    @Test void atualizacaoMantemPagaAposRestaurarAutomaticoComQualquerSetor() throws Exception {
        service.importarHospital(hospital,"2026-09",hospitalSituacao("Em analise","100","100"),usuario);
        var producao=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        var primeira=revisoes.revisar(producao.relatorioId(),2,new RevisaoVisitaRequest(RevisaoVisitaRequest.Acao.MANTER_DIVERGENTE,null,"Teste","Divergencia temporaria",0L,null));
        var restaurada=revisoes.revisar(producao.relatorioId(),2,new RevisaoVisitaRequest(RevisaoVisitaRequest.Acao.RESTAURAR_AUTOMATICO,null,"Teste","Restaurado para calculo automatico",primeira.versao(),null));
        assertThat(revisoes.carregar(producao.relatorioId()).atual().visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        service.importarHospital(hospital,"2026-09","ATUALIZAR",hospitalSituacao("Faturado","100","100"),usuario);
        long nova=service.atualizar(producao.relatorioId(),restaurada.versao());
        var visitaAtualizada=revisoes.carregar(nova).atual().visitas().getFirst();
        assertThat(visitaAtualizada.status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        assertThat(visitaAtualizada.hospital().setor()).isEqualTo("Faturado");
    }

    @Test void diminuicaoDoRepasseNaoApagaRecebimentosESinalizaConferencia() throws Exception {
        service.importarHospital(hospital,"2026-09",hospital(nome(ana)),usuario);
        var producao=service.importarProducao(hospital,ana,"2026-09",producao(),usuario);
        recebimentos.registrar(producao.relatorioId(),2,new RecebimentoService.Dados(new BigDecimal("80"),LocalDate.of(2026,9,2),"Confirmado",0L),usuario);
        service.importarHospital(hospital,"2026-09","ATUALIZAR",hospitalSituacao("Faturado","50","50"),usuario);
        long nova=service.atualizar(producao.relatorioId(),0);
        assertThat(recebimentos.listar(nova).visitas().getFirst().inconsistente()).isTrue();
        var resumo=acompanhamento.consultar(hospital);
        assertThat(resumo.etapas().get(AcompanhamentoBaseHospitalarService.Etapa.EM_CONFERENCIA)).isEqualTo(1);
        assertThat(resumo.faturado()).isEqualByComparingTo("0");
    }

    @Test void cicloCompletoPublicaRecebeExportaEEstornaSemDuplicarVersoes() throws Exception {
        service.importarHospital(hospital,"2026-09",hospitalSituacao("Em analise","100","100"),usuario);
        assertThat(acompanhamento.consultar(hospital).etapas().get(AcompanhamentoBaseHospitalarService.Etapa.AGUARDANDO_PRODUCAO)).isEqualTo(1);
        var producao=service.importarProducao(hospital,null,"VARIOS","2026-09",producao(),usuario);
        assertThat(acompanhamento.consultar(hospital).etapas().get(AcompanhamentoBaseHospitalarService.Etapa.PAGO)).isEqualTo(1);
        var medicoUser=new UsuarioAutenticado(999,"medico@teste.local","Medico","","MEDICO",ana,true,false,0);
        liberacoes.liberar(producao.relatorioId(),new LiberacaoRelatorioService.Dados(0L,"Publicacao inicial",true),usuario);
        service.importarHospital(hospital,"2026-09","ATUALIZAR",hospitalSituacao("Faturado","100","100"),usuario);
        long nova=service.atualizar(producao.relatorioId(),0);
        assertThat(portal.buscar(producao.relatorioId(),medicoUser).visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        var visita=revisoes.carregar(nova).atual().visitas().getFirst();
        var revisao=revisoes.revisar(nova,2,new RevisaoVisitaRequest(RevisaoVisitaRequest.Acao.CONFIRMAR_CORRESPONDENCIA,visita.hospital().linha(),"Teste","Correspondencia conferida pelo administrador",0L,null));
        liberacoes.liberar(nova,new LiberacaoRelatorioService.Dados(revisao.versao(),"Faturamento confirmado",false),usuario);
        assertThat(portal.buscar(nova,medicoUser).visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        assertThatThrownBy(()->portal.buscar(producao.relatorioId(),medicoUser)).isInstanceOf(br.com.faturamed.shared.RecursoNaoEncontradoException.class);
        recebimentos.registrar(nova,2,new RecebimentoService.Dados(new BigDecimal("40"),LocalDate.of(2026,9,2),"Recebimento parcial",0L),usuario);
        var resumo=acompanhamento.consultar(hospital);
        assertThat(resumo.visitasDistintas()).isEqualTo(1);
        assertThat(resumo.faturado()).isEqualByComparingTo("100");
        assertThat(resumo.recebido()).isEqualByComparingTo("100");
        assertThat(resumo.saldo()).isEqualByComparingTo("0");
        assertThat(resumo.etapas().get(AcompanhamentoBaseHospitalarService.Etapa.PAGO)).isEqualTo(1);
        var extrato=extratos.buscar(nova,new ExtratoMedicoService.Filtros(null,null,null,null),medicoUser);
        assertThat(extrato.resumo().recebidoAcumulado()).isEqualByComparingTo("40");
        assertThat(pdf.exportar(extrato)).startsWith("%PDF-".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var financeiro=recebimentos.listar(nova).visitas().getFirst();
        recebimentos.estornar(nova,2,financeiro.historico().getFirst().id(),new RecebimentoService.Estorno("Estorno para conferir documentacao",financeiro.versao()),usuario);
        assertThat(extratos.buscar(nova,new ExtratoMedicoService.Filtros(null,null,null,null),medicoUser).resumo().recebidoAcumulado()).isEqualByComparingTo("0");
        assertThat(acompanhamento.consultar(hospital).etapas().get(AcompanhamentoBaseHospitalarService.Etapa.PAGO)).isEqualTo(1);
    }

    @Test void fechamentoFaturadoUsaRepasseCadastradoQuandoPlanilhaNaoTraz() throws Exception {
        var cabecalho=List.of("Atendimento","Data Consumo","Medico","Cod Produto","Produto","Valor Tot","Setor");
        service.importarHospital(hospital,"2026-09",planilha(List.of(cabecalho,List.of("123","2026-09-01",nome(ana),"40101010","ECG convencional","200","Faturado"))),usuario);
        assertThat(jdbc.queryForObject("select tipo_procedimento from visita_base_hospitalar where hospital_id=?",String.class,hospital)).isEqualTo("EXAME");
        repasses.salvar(null,new RepasseProcedimentoService.Dados(hospital,null,"EXAME",new BigDecimal("60"),null,null,null,true,"teste"));
        long relatorio=service.importarProducao(hospital,ana,"2026-09",producao(),usuario).relatorioId();
        var json=jdbc.queryForObject("select relatorio::text from conciliacao_visitas where id=?",String.class,relatorio);
        var visita=new com.fasterxml.jackson.databind.ObjectMapper().readTree(json).get("visitas").get(0);
        assertThat(visita.get("status").asText()).isEqualTo("PAGA");
        assertThat(new BigDecimal(visita.get("repasse").asText())).isEqualByComparingTo("120");
        assertThat(visita.get("hospital").get("origemRepasse").asText()).isEqualTo("CADASTRO");
        assertThat(visita.get("hospital").get("tipo").asText()).isEqualTo("EXAME");
    }

    @Test void visitasAntigasFicamComoTipoVisita() {
        assertThat(jdbc.queryForObject("select count(*) from visita_base_hospitalar where tipo_procedimento is null",Long.class)).isZero();
    }
}
