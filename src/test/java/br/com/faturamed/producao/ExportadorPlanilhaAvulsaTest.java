package br.com.faturamed.producao;

import static org.assertj.core.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.util.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

class ExportadorPlanilhaAvulsaTest {
    private final ExportadorPlanilhaAvulsa exportador = new ExportadorPlanilhaAvulsa();

    private static ExportadorPlanilhaAvulsa.Linha linha(String data, String atend, String periodo, String conv, String nome, String proc, String med) {
        return new ExportadorPlanilhaAvulsa.Linha(data, atend, periodo, conv, nome, proc, med, "Nacional", "12345", "01/01/2020", "02/11/2026 08:00", "Dr Sol");
    }

    @Test
    void recusaExportacaoSemLinhas() {
        assertThatThrownBy(() -> exportador.exportar(new ExportadorPlanilhaAvulsa.Pedido("t", "H", true, false, false, List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ao menos uma etiqueta");
    }

    @Test
    void exportaLayoutDoJorgeComColunasValorESemDetalhesExtras() throws Exception {
        var pedido = new ExportadorPlanilhaAvulsa.Pedido("ECO Infantil", "São Luiz São Caetano", true, false, false, List.of(
                linha("2026-11-02", "57518808", "MANHA", "BRADESCO SEGUR", "Rafaela Ribeiro Moretti", "AVALIAÇÃO", "VANESKA"),
                linha("2026-11-03", "58556050", "TARDE", "Sul América", "Camila Mascaro Coelho", "FETAL", "DANIELLE")));
        byte[] xlsx = exportador.exportar(pedido);
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            Sheet s = wb.getSheet("Produção");
            assertThat(s).isNotNull();
            List<String> cab = new ArrayList<>();
            s.getRow(0).forEach(c -> cab.add(c.getStringCellValue()));
            assertThat(cab).containsExactly("DATA", "ATEND", "PERÍODO", "CONV", "NOME", "PROCEDIMENTO", "MÉDICO", "VALOR", "REGRA", "VALOR TOTAL");

            Row r1 = s.getRow(1);
            assertThat(r1.getCell(0).getStringCellValue()).isEqualTo("02/11/2026");
            assertThat(r1.getCell(1).getStringCellValue()).isEqualTo("57518808");
            assertThat(r1.getCell(2).getStringCellValue()).isEqualTo("MANHÃ");
            assertThat(r1.getCell(3).getStringCellValue()).isEqualTo("BRADESCO SEGUR");
            assertThat(r1.getCell(4).getStringCellValue()).isEqualTo("Rafaela Ribeiro Moretti");
            assertThat(r1.getCell(5).getStringCellValue()).isEqualTo("AVALIAÇÃO");
            assertThat(r1.getCell(6).getStringCellValue()).isEqualTo("VANESKA");
            assertThat(r1.getCell(7).getStringCellValue()).isEmpty();
        }
    }

    @Test
    void suportaDetalhesExtrasESeparadoresPorGrupoEControllerSanitizaNome() throws Exception {
        var pedido = new ExportadorPlanilhaAvulsa.Pedido("São Luiz — Nov/26!", "Hosp", false, true, true, List.of(
                linha("2026-11-02", "57518808", "", "BRADESCO", "Pac 1", "ECO", "VANESKA"),
                linha("2026-11-03", "58556050", "MANHA", "Amil", "Pac 2", "FETAL", "DANIELLE")));
        var controller = new PlanilhaAvulsaController(exportador);
        var resp = controller.exportar(pedido);
        assertThat(resp.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .contains("producao-sao-luiz-nov-26.xlsx");
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(resp.getBody()))) {
            Sheet s = wb.getSheet("Produção");
            List<String> cab = new ArrayList<>();
            s.getRow(0).forEach(c -> cab.add(c.getStringCellValue()));
            assertThat(cab).containsExactly("DATA", "ATEND", "PERÍODO", "CONV", "NOME", "PROCEDIMENTO", "MÉDICO",
                    "PLANO", "PRONTUÁRIO", "NASCIMENTO", "DATA/HORA", "SOLICITANTE");
            // Linha 1 = Pac 1, Linha 2 = separador amarelo, Linha 3 = Pac 2
            assertThat(s.getLastRowNum()).isEqualTo(3);
            assertThat(s.getRow(2).getCell(0).getCellStyle().getFillForegroundColor()).isEqualTo(IndexedColors.YELLOW.getIndex());
            assertThat(s.getRow(3).getCell(4).getStringCellValue()).isEqualTo("Pac 2");
        }
    }
}
