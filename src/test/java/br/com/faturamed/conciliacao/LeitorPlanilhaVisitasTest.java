package br.com.faturamed.conciliacao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import br.com.faturamed.producao.ExportadorPlanilhaAvulsa;
import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.util.List;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;

class LeitorPlanilhaVisitasTest {

    @Test
    @DisplayName("CH-2026-0018: producao com 28.000 linhas e aceita e acima do limite e recusada")
    void aceitaPlanilhaGrandeERecusaAcimaDoLimite() throws Exception {
        var linhas = ler(false, planilhaDeProducao(28_000));
        assertThat(linhas).hasSize(28_000);
        assertThat(linhas.getLast().numero()).isEqualTo(28_001);
        assertThatThrownBy(() -> ler(false, planilhaDeProducao(LeitorPlanilhaVisitas.LIMITE_LINHAS + 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Limite de 50000 linhas por aba");
    }

    @Test
    @DisplayName("CH-2026-0018: linhas apenas formatadas ate o fim da aba nao contam no limite")
    void ignoraLinhasFormatadasSemConteudo() throws Exception {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("Atendimento");
            sheet.createRow(1).createCell(0).setCellValue("123");
            var estilo = workbook.createCellStyle();
            estilo.setWrapText(true);
            sheet.createRow(3).setRowStyle(estilo);
            sheet.createRow(4).createCell(0).setCellValue("456");
            sheet.createRow(60_000).setRowStyle(estilo);
            sheet.createRow(70_000).createCell(0).setCellStyle(estilo);
            sheet.createRow(1_048_575).setRowStyle(estilo);
            workbook.write(output);
            var linhas = new LeitorPlanilhaVisitas().ler(new MockMultipartFile("producao", "medico.xlsx",
                    "application/octet-stream", output.toByteArray()), false);
            assertThat(linhas).extracting(LeitorPlanilhaVisitas.Linha::numero).containsExactly(2, 5);
            assertThat(linhas.getLast().campo("Atendimento")).isEqualTo("456");
        }
    }

    @Test
    @DisplayName("Linhas de soma no inicio ou no fim sao desconsideradas na producao e no hospital")
    void desconsideraLinhasDeSoma() throws Exception {
        var producao = ler(false, new String[][] {
                {"", "", "", "28952.01"},
                {"Atendimento", "Dt.", "Medico", "Valor"},
                {"", "", "", "28952.01"},
                {"123", "2026-06-18", "Medico A", "133.06"},
                {"", "2026-06-19", "", "10"},
                {"456", "", "", "10"},
                {"", "", "", "28952.01"},
                {"", "", "", ""},
                {"", "", "", "1600"},
                {"Total", "", "", "30552.01"}});
        assertThat(producao).extracting(LeitorPlanilhaVisitas.Linha::numero).containsExactly(4, 5, 6);

        var hospital = ler(true, new String[][] {
                {"Atendimento", "Data Consumo", "Medico", "Cod Produto", "Valor Tot", "Vl. A Repassar", "Setor"},
                {"", "", "", "", "200", "100", ""},
                {"123", "2026-06-18", "Medico A", "10102019", "100", "50", "Faturado"},
                {"", "", "SUBTOTAL", "", "100", "50", ""},
                {"TOTAL GERAL", "", "", "", "100", "50", ""}});
        assertThat(hospital).extracting(LeitorPlanilhaVisitas.Linha::numero).containsExactly(3);
    }

    @Test
    @DisplayName("Formula de soma, mesmo com erro, nao impede a leitura; erro em linha de visita continua recusado")
    void formulaDeSomaNaoImpedeALeitura() throws Exception {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            var cabecalho = sheet.createRow(0);
            cabecalho.createCell(0).setCellValue("Atendimento");
            cabecalho.createCell(1).setCellValue("Dt.");
            cabecalho.createCell(2).setCellValue("Valor");
            var visita = sheet.createRow(1);
            visita.createCell(0).setCellValue("123");
            visita.createCell(1).setCellValue("2026-06-18");
            visita.createCell(2).setCellValue(133.06);
            sheet.createRow(2).createCell(2).setCellFormula("SUM(C2:C2)");
            sheet.createRow(3).createCell(2).setCellFormula("1/0");
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            workbook.write(output);
            var linhas = new LeitorPlanilhaVisitas().ler(new MockMultipartFile("producao", "medico.xlsx",
                    "application/octet-stream", output.toByteArray()), false);
            assertThat(linhas).extracting(LeitorPlanilhaVisitas.Linha::numero).containsExactly(2);

            visita.createCell(2).setCellFormula("1/0");
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            var comErro = new ByteArrayOutputStream();
            workbook.write(comErro);
            assertThatThrownBy(() -> new LeitorPlanilhaVisitas().ler(new MockMultipartFile("producao", "medico.xlsx",
                    "application/octet-stream", comErro.toByteArray()), false))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Celula invalida: C2");
        }
    }

    @Test
    @DisplayName("Layout alternativo do hospital reconhece a coluna Vl Repasse")
    void layoutAlternativoReconheceVlRepasse() throws Exception {
        var linhas = ler(true, new String[][] {
                {"Nr atendimento", "Dt procedimento", "Nm medico laudo", "Cd procedimento", "Valor", "Vl Repasse"},
                {"123", "2026-06-18", "Medico A", "40901106", "266.12", "133.06"}});
        assertThat(linhas.getFirst().campo("Vl. A Repassar")).isEqualTo("133.06");
    }

    @Test
    @DisplayName("Producao medica no layout Nr atendimento / Dt procedimento e aceita sem a linha de soma")
    void producaoNoLayoutAlternativo() throws Exception {
        var linhas = ler(false, new String[][] {
                {"Nm medico laudo", "Nr atendimento", "Cd procedimento", "Ds procedimento", "Dt procedimento", "Nm paciente", "Vl Repasse"},
                {"Medico A", "123", "40901106", "Ecocardiograma", "2026-06-18", "Paciente A", "133.06"},
                {"", "", "", "", "", "", "133.06"}});
        assertThat(linhas).hasSize(1);
        var linha = linhas.getFirst();
        assertThat(linha.campo("Atendimento")).isEqualTo("123");
        assertThat(linha.campo("Dt.")).isEqualTo("2026-06-18");
        assertThat(linha.campo("Medico")).isEqualTo("Medico A");
        assertThat(linha.campo("Paciente")).isEqualTo("Paciente A");
        assertThat(ConciliadorVisitas.codigoProducao(linha.campos())).isEqualTo("40901106");
        assertThat(ConciliadorVisitas.nomeProducao(linha.campos())).isEqualTo("Ecocardiograma");
    }

    private static String[][] planilhaDeProducao(int registros) {
        var linhas = new String[registros + 1][];
        linhas[0] = new String[] {"Atendimento", "Dt."};
        for (int i = 1; i <= registros; i++) linhas[i] = new String[] {Integer.toString(i), "2026-01-05"};
        return linhas;
    }

    @Test
    void importaProducaoComUmaColunaEPreservaRepeticoes() throws Exception {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            sheet.createRow(0).createCell(0).setCellValue("Atendimento");
            sheet.createRow(1).createCell(0).setCellValue("00123");
            sheet.createRow(2).createCell(0).setCellValue("00123");
            workbook.write(output);
            var linhas = new LeitorPlanilhaVisitas().ler(new MockMultipartFile("producao", "medico.xlsx",
                    "application/octet-stream", output.toByteArray()), false);
            assertThat(linhas).hasSize(2);
            assertThat(linhas.getFirst().campo("Atendimento")).isEqualTo("00123");
            assertThat(linhas.getFirst().campo("Dt.")).isEmpty();
            assertThat(linhas.get(1).numero()).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("Producao no layout de exportacao de exames usa Data execucao como Dt. e Laudado por como Medico")
    void importaProducaoNoLayoutDeExames() throws Exception {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            var cab = sheet.createRow(0);
            String[] rotulos = {"Status", "Atendimento", "Paciente", "Procedimento", "Data prescrição", "Laudado por", "Executado por", "Data execução"};
            for (int i = 0; i < rotulos.length; i++) cab.createCell(i).setCellValue(rotulos[i]);
            var linha = sheet.createRow(1);
            linha.createCell(0).setCellValue("Laudo liberado");
            linha.createCell(1).setCellValue(55729388);
            linha.createCell(2).setCellValue("Paciente Teste");
            linha.createCell(3).setCellValue("Doppler Colorido Arterias Cervicais Bilateral");
            linha.createCell(4).setCellValue(46205.5);
            linha.createCell(5).setCellValue("Medico Laudo");
            linha.createCell(6).setCellValue("Medico Executor");
            linha.createCell(7).setCellValue(46207.326840277776);
            workbook.write(output);
            var linhas = new LeitorPlanilhaVisitas().ler(new MockMultipartFile("producao", "Exames.xlsx",
                    "application/octet-stream", output.toByteArray()), false);
            assertThat(linhas).hasSize(1);
            var l = linhas.getFirst();
            assertThat(LeitorPlanilhaVisitas.identificador(l.campo("Atendimento"))).isEqualTo("55729388");
            assertThat(LeitorPlanilhaVisitas.data(l.campo("Dt."), l.numero())).isEqualTo(LocalDate.of(2026, 7, 4));
            assertThat(l.campo("Medico")).isEqualTo("Medico Laudo");
        }
    }

    @Test
    void producaoAceitaAtendimentoVazioOuColunaAusenteMasHospitalNao() throws Exception {
        assertThat(ler(false, new String[][] {{"Dt.", "Medico"}, {"2026-01-05", "Medico A"}}).getFirst().campo("Atendimento")).isEmpty();
        var vazio = ler(false, new String[][] {{"Atendimento", "Dt."}, {"", "2026-01-05"}, {"00123", "2026-01-06"}});
        assertThat(vazio).hasSize(2);
        assertThat(vazio.getFirst().campo("Atendimento")).isEmpty();
        assertThatThrownBy(() -> ler(true, new String[][] {
                {"Atendimento", "Data Consumo", "Medico", "Cod Produto", "Valor Tot", "Vl. A Repassar", "Setor"},
                {"", "2026-01-05", "Medico A", "10102019", "100", "100", "Faturado"}}))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Atendimento ausente");
    }

    private java.util.List<LeitorPlanilhaVisitas.Linha> ler(boolean hospital, String[][] linhas) throws Exception {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Planilha2");
            for (int i = 0; i < linhas.length; i++) {
                var row = sheet.createRow(i);
                for (int j = 0; j < linhas[i].length; j++) row.createCell(j).setCellValue(linhas[i][j]);
            }
            workbook.write(output);
            return new LeitorPlanilhaVisitas().ler(new MockMultipartFile("arquivo", "planilha.xlsx", "application/octet-stream", output.toByteArray()), hospital);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "2026-10-30",
            "30/10/2026",
            "30-10-2026",
            "30.10.2026",
            "2026/10/30",
            "2026.10.30",
            "30/10/2026 00:00:00",
            "30/10/2026 00:00",
            "30/10/2026 14:35:10",
            "2026-10-30 00:00:00",
            "2026-10-30T00:00:00",
            "2026-10-30T14:30:00Z",
            "30-10-2026 00:00:00",
            "30.10.2026 08:30:00",
            "30/10/26",
            "30/10/26 00:00:00",
            "30-10-26",
            " 30/10/2026 ",
            "30/10/2026\u00a000:00:00"
    })
    @DisplayName("CH-2026-0004: Valida formatos padroes e variacoes de data e horario para 30/10/2026")
    void interpretaDatasComHorarioEVariacoesPadrao(String valor) {
        LocalDate data = LeitorPlanilhaVisitas.data(valor, 12);
        assertThat(data).isEqualTo(LocalDate.of(2026, 10, 30));
    }

    @Test
    @DisplayName("CH-2026-0004: Aceita datas com um digito de dia e mes")
    void aceitaDatasComUmDigito() {
        assertThat(LeitorPlanilhaVisitas.data("1/5/2026", 12)).isEqualTo(LocalDate.of(2026, 5, 1));
        assertThat(LeitorPlanilhaVisitas.data("1/5/2026 00:00:00", 12)).isEqualTo(LocalDate.of(2026, 5, 1));
        assertThat(LeitorPlanilhaVisitas.data("01/05/2026", 12)).isEqualTo(LocalDate.of(2026, 5, 1));
        assertThat(LeitorPlanilhaVisitas.data("1-5-2026", 12)).isEqualTo(LocalDate.of(2026, 5, 1));
    }

    @Test
    @DisplayName("CH-2026-0004: Aceita serial date numerico do Excel")
    void aceitaNumeroSerialExcel() {
        // 46024 no Excel representa 2026-01-02
        assertThat(LeitorPlanilhaVisitas.data("46024", 12)).isEqualTo(LocalDate.of(2026, 1, 2));
        assertThat(LeitorPlanilhaVisitas.data("46024.0", 12)).isEqualTo(LocalDate.of(2026, 1, 2));
        assertThat(LeitorPlanilhaVisitas.data("46024.5", 12)).isEqualTo(LocalDate.of(2026, 1, 2));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "31/02/2026",
            "31/02/2026 00:00:00",
            "2026-02-31",
            "2026-13-01",
            "32/10/2026",
            "",
            "   ",
            "nao_e_uma_data"
    })
    @DisplayName("CH-2026-0004: Rejeita estritamente datas invalidas mantendo mensagem de erro")
    void rejeitaDatasInvalidas(String valor) {
        assertThatThrownBy(() -> LeitorPlanilhaVisitas.data(valor, 12))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Data invalida na linha 12");
    }

    @Test
    @DisplayName("CH-2026-0004: Importacao de planilha hospitalar com coluna Data Consumo contendo data com horario")
    void importaPlanilhaHospitalComDataEHorario() throws Exception {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Planilha2");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("Atendimento");
            header.createCell(1).setCellValue("Data Consumo");
            header.createCell(2).setCellValue("Medico");
            header.createCell(3).setCellValue("Cod Produto");
            header.createCell(4).setCellValue("Valor Tot");
            header.createCell(5).setCellValue("Vl. A Repassar");
            header.createCell(6).setCellValue("Setor");

            var row1 = sheet.createRow(1);
            row1.createCell(0).setCellValue("99001");
            row1.createCell(1).setCellValue("30/10/2026 00:00:00");
            row1.createCell(2).setCellValue("Dr. Teste");
            row1.createCell(3).setCellValue("1010");
            row1.createCell(4).setCellValue("100.00");
            row1.createCell(5).setCellValue("80.00");
            row1.createCell(6).setCellValue("UTI");

            workbook.write(output);
            var linhas = new LeitorPlanilhaVisitas().ler(new MockMultipartFile("hospital", "hospital.xlsx",
                    "application/octet-stream", output.toByteArray()), true);
            assertThat(linhas).hasSize(1);
            assertThat(linhas.getFirst().campo("Atendimento")).isEqualTo("99001");
            assertThat(linhas.getFirst().campo("Data Consumo")).isEqualTo("30/10/2026 00:00:00");

            LocalDate data = LeitorPlanilhaVisitas.data(linhas.getFirst().campo("Data Consumo"), linhas.getFirst().numero());
            assertThat(data).isEqualTo(LocalDate.of(2026, 10, 30));
        }
    }

    @Test
    @DisplayName("Planilha hospitalar no layout alternativo (Nr atendimento, Dt procedimento, BOM no primeiro rotulo)")
    void importaPlanilhaHospitalNoLayoutAlternativo() throws Exception {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Planilha1");
            String[] rotulos = {"þÿDs setor atendimento", "Nm medico laudo", "Convênio", "Nr atendimento",
                    "Cd procedimento", "Ds procedimento", "Dt procedimento", "Nm paciente", "Vl procedimento", "Regra", "Repasse"};
            var header = sheet.createRow(0);
            for (int i = 0; i < rotulos.length; i++) header.createCell(i).setCellValue(rotulos[i]);
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue("SADT");
            row.createCell(1).setCellValue("Dr. Teste");
            row.createCell(2).setCellValue("Plano");
            row.createCell(3).setCellValue(55001);
            row.createCell(4).setCellValue(40901106);
            row.createCell(5).setCellValue("Exame");
            row.createCell(6).setCellValue(46207);
            row.createCell(7).setCellValue("Paciente Teste");
            row.createCell(8).setCellValue(200.0);
            row.createCell(9).setCellValue(0.5);
            row.createCell(10).setCellValue(100.0);
            workbook.write(output);
            var linhas = new LeitorPlanilhaVisitas().ler(new MockMultipartFile("hospital", "hospital.xlsx",
                    "application/octet-stream", output.toByteArray()), true);
            assertThat(linhas).hasSize(1);
            var linha = linhas.getFirst();
            assertThat(linha.campo("Atendimento")).isEqualTo("55001");
            assertThat(linha.campo("Medico")).isEqualTo("Dr. Teste");
            assertThat(linha.campo("Cod Produto")).isEqualTo("40901106");
            assertThat(linha.campo("Valor Tot")).isEqualTo("200");
            assertThat(linha.campo("Vl. A Repassar")).isEqualTo("100");
            assertThat(LeitorPlanilhaVisitas.data(linha.campo("Data Consumo"), linha.numero())).isEqualTo(LocalDate.of(2026, 7, 4));
            var registros = new ConciliadorVisitas().conciliar("H", "", "base", java.util.List.of(), linhas).hospitalSemProducao();
            assertThat(registros).hasSize(1);
        }
    }

    @Test
    @DisplayName("Layout alternativo com coluna Valor no lugar de Vl procedimento e linha de total acima do cabecalho")
    void importaPlanilhaHospitalNoLayoutAlternativoComColunaValor() throws Exception {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Planilha1");
            var total = sheet.createRow(0);
            total.createCell(0).setCellValue("Repasse");
            total.createCell(1).setCellValue(14402.05);
            String[] rotulos = {"Ds setor atendimento", "Nm medico laudo", "Convênio", "Nr atendimento",
                    "Cd procedimento", "Ds procedimento", "Dt procedimento", "Nm paciente", "Valor", "Regra", "Repasse"};
            var header = sheet.createRow(1);
            for (int i = 0; i < rotulos.length; i++) header.createCell(i).setCellValue(rotulos[i]);
            var row = sheet.createRow(2);
            row.createCell(0).setCellValue("SADT");
            row.createCell(1).setCellValue("Dr. Teste");
            row.createCell(2).setCellValue("Plano");
            row.createCell(3).setCellValue(55729388);
            row.createCell(4).setCellValue(40901360);
            row.createCell(5).setCellValue("Doppler");
            row.createCell(6).setCellValue(46207);
            row.createCell(7).setCellValue("Paciente Teste");
            row.createCell(8).setCellValue(273.95);
            row.createCell(9).setCellValue(0.5);
            row.createCell(10).setCellValue(136.97499999999999);
            workbook.write(output);
            var linhas = new LeitorPlanilhaVisitas().ler(new MockMultipartFile("hospital", "AF JULHO.xlsx",
                    "application/octet-stream", output.toByteArray()), true);
            assertThat(linhas).hasSize(1);
            assertThat(linhas.getFirst().campo("Valor Tot")).isEqualTo("273.95");
            var registros = new ConciliadorVisitas().conciliar("H", "", "base", java.util.List.of(), linhas).hospitalSemProducao();
            assertThat(registros).hasSize(1);
            assertThat(registros.getFirst().valorTotal()).isEqualByComparingTo("273.95");
        }
    }

    @Test
    @DisplayName("CH-2026-0022: Planilha gerada por ExportadorPlanilhaAvulsa (com separadores amarelos) e aceita direto em Importar e conciliar")
    void importaPlanilhaGeradaPelaFerramentaAvulsaSemAlterarLayout() throws Exception {
        byte[] xlsx = new ExportadorPlanilhaAvulsa().exportar(new ExportadorPlanilhaAvulsa.Pedido(
                "ECO Infantil",
                "Hospital Sao Luiz Sao Caetano",
                true,
                true,
                true,
                List.of(
                        new ExportadorPlanilhaAvulsa.Linha("2026-11-02", "57518808", "MANHA", "BRADESCO SEGUR",
                                "Rafaela Ribeiro Moretti", "ECO", "VANESKA", "Top Nacional", "1234", "10/05/2018", "02/11/2026 08:10", "Dr. Sol"),
                        new ExportadorPlanilhaAvulsa.Linha("2026-11-03", "58556050", "TARDE", "Sul America",
                                "Camila Mascaro Coelho", "FETAL", "DANIELLE", "", "", "", "", ""))));

        var linhas = new LeitorPlanilhaVisitas().ler(new MockMultipartFile("producao", "producao-eco-infantil.xlsx",
                "application/octet-stream", xlsx), false);

        assertThat(linhas).hasSize(2);
        var primeira = linhas.getFirst();
        assertThat(primeira.campo("Atendimento")).isEqualTo("57518808");
        assertThat(LeitorPlanilhaVisitas.data(primeira.campo("Dt."), primeira.numero())).isEqualTo(LocalDate.of(2026, 11, 2));
        assertThat(primeira.campo("Paciente")).isEqualTo("Rafaela Ribeiro Moretti");
        assertThat(primeira.campo("Convenio")).isEqualTo("BRADESCO SEGUR");
        assertThat(primeira.campo("Medico")).isEqualTo("VANESKA");
        assertThat(ConciliadorVisitas.nomeProducao(primeira.campos())).isEqualTo("ECO");

        var segunda = linhas.get(1);
        assertThat(segunda.campo("Atendimento")).isEqualTo("58556050");
        assertThat(LeitorPlanilhaVisitas.data(segunda.campo("Dt."), segunda.numero())).isEqualTo(LocalDate.of(2026, 11, 3));
        assertThat(segunda.campo("Medico")).isEqualTo("DANIELLE");
        assertThat(ConciliadorVisitas.nomeProducao(segunda.campos())).isEqualTo("FETAL");

        var hospital = ler(true, new String[][] {
                {"Atendimento", "Data Consumo", "Medico", "Cod Produto", "Produto", "Valor Tot", "Vl. A Repassar", "Setor"},
                {"57518808", "2026-11-02", "VANESKA", "40901106", "ECO", "200.00", "100.00", "Faturado"}});
        var relatorio = new ConciliadorVisitas().conciliar("Hospital", "producao.xlsx", "hospital.xlsx", linhas, hospital);
        assertThat(relatorio.visitas().getFirst().status()).isEqualTo(ConciliadorVisitas.Status.PAGA);
        assertThat(relatorio.visitas().get(1).status()).isEqualTo(ConciliadorVisitas.Status.PENDENTE);
    }

    @Test
    @DisplayName("CH-2026-0022: Linha de metadados com rotulo Data acima do cabecalho real nao gera falso positivo")
    void linhaDeMetadadosComDataAcimaDoCabecalhoRealNaoConfundeLeitor() throws Exception {
        var linhas = ler(false, new String[][] {
                {"Data", "02/11/2026", ""},
                {"Atendimento", "Dt.", "Medico"},
                {"99100", "02/11/2026", "Dra. Carla"}});
        assertThat(linhas).hasSize(1);
        assertThat(linhas.getFirst().campo("Atendimento")).isEqualTo("99100");
        assertThat(linhas.getFirst().campo("Medico")).isEqualTo("Dra. Carla");
    }
}
