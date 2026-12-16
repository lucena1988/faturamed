package br.com.faturamed.producao;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

/**
 * Exporta planilha Excel (.xlsx) avulsa gerada a partir de leitura de etiquetas/caderno,
 * no formato operacional usado para organizacao e envio a unidade ou importacao na conciliacao.
 */
@Component
public class ExportadorPlanilhaAvulsa {
    private static final DateTimeFormatter DATA_BR = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final Map<String, String> PERIODOS = Map.of(
            "MANHA", "MANHÃ",
            "TARDE", "TARDE",
            "NOITE", "NOITE",
            "INTEGRAL", "INTEGRAL");

    public record Linha(
            String data,
            String nrAtendimento,
            String periodo,
            String convenio,
            String paciente,
            String procedimento,
            String medico,
            String plano,
            String prontuario,
            String dataNascimento,
            String dataHoraAtendimento,
            String medicoSolicitante) {}

    public record Pedido(
            String titulo,
            String hospital,
            boolean incluirColunasValor,
            boolean incluirDetalhesExtras,
            boolean separarPorGrupo,
            List<Linha> linhas) {}

    public byte[] exportar(Pedido pedido) {
        if (pedido == null || pedido.linhas() == null || pedido.linhas().isEmpty()) {
            throw new IllegalArgumentException("Adicione ao menos uma etiqueta para gerar a planilha");
        }
        List<String> colunas = new ArrayList<>(List.of("DATA", "ATEND", "PERÍODO", "CONV", "NOME", "PROCEDIMENTO", "MÉDICO"));
        if (pedido.incluirColunasValor()) {
            colunas.addAll(List.of("VALOR", "REGRA", "VALOR TOTAL"));
        }
        if (pedido.incluirDetalhesExtras()) {
            colunas.addAll(List.of("PLANO", "PRONTUÁRIO", "NASCIMENTO", "DATA/HORA", "SOLICITANTE"));
        }

        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            CellStyle cab = estiloCabecalho(wb);
            CellStyle normal = estiloNormal(wb);
            CellStyle separador = estiloSeparador(wb);

            Sheet sheet = wb.createSheet("Produção");
            Row header = sheet.createRow(0);
            header.setHeightInPoints(22);
            for (int i = 0; i < colunas.size(); i++) {
                Cell c = header.createCell(i);
                c.setCellValue(colunas.get(i));
                c.setCellStyle(cab);
            }

            int r = 1;
            String grupoAnterior = null;
            for (Linha l : pedido.linhas()) {
                String dataFmt = formatarData(l.data());
                String periodoFmt = formatarPeriodo(l.periodo());
                String medico = limpar(l.medico());
                String grupoAtual = dataFmt + "|" + medico.toUpperCase(Locale.ROOT);
                if (pedido.separarPorGrupo() && grupoAnterior != null && !grupoAnterior.equals(grupoAtual)) {
                    Row sep = sheet.createRow(r++);
                    sep.setHeightInPoints(12);
                    for (int i = 0; i < colunas.size(); i++) {
                        sep.createCell(i).setCellStyle(separador);
                    }
                }
                grupoAnterior = grupoAtual;

                Row row = sheet.createRow(r++);
                int col = 0;
                celula(row, col++, dataFmt, normal);
                celula(row, col++, limpar(l.nrAtendimento()), normal);
                celula(row, col++, periodoFmt, normal);
                celula(row, col++, limpar(l.convenio()), normal);
                celula(row, col++, limpar(l.paciente()), normal);
                celula(row, col++, limpar(l.procedimento()), normal);
                celula(row, col++, medico, normal);
                if (pedido.incluirColunasValor()) {
                    celula(row, col++, "", normal);
                    celula(row, col++, "", normal);
                    celula(row, col++, "", normal);
                }
                if (pedido.incluirDetalhesExtras()) {
                    celula(row, col++, limpar(l.plano()), normal);
                    celula(row, col++, limpar(l.prontuario()), normal);
                    celula(row, col++, limpar(l.dataNascimento()), normal);
                    celula(row, col++, limpar(l.dataHoraAtendimento()), normal);
                    celula(row, col++, limpar(l.medicoSolicitante()), normal);
                }
            }

            sheet.createFreezePane(0, 1);
            if (!pedido.separarPorGrupo() && r > 1) {
                sheet.setAutoFilter(new CellRangeAddress(0, r - 1, 0, colunas.size() - 1));
            }
            for (int i = 0; i < colunas.size(); i++) {
                sheet.autoSizeColumn(i);
                int minWidth = colunas.get(i).startsWith("VALOR") || colunas.get(i).equals("REGRA") ? 14 * 256 : 10 * 256;
                sheet.setColumnWidth(i, Math.max(minWidth, Math.min(sheet.getColumnWidth(i) + 640, 56 * 256)));
            }

            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Falha ao gerar a planilha", e);
        }
    }

    static String formatarData(String data) {
        String s = limpar(data);
        if (s.isEmpty()) return "";
        try {
            return LocalDate.parse(s).format(DATA_BR);
        } catch (DateTimeParseException e) {
            return s;
        }
    }

    static String formatarPeriodo(String periodo) {
        String s = limpar(periodo);
        if (s.isEmpty()) return "";
        return PERIODOS.getOrDefault(s.toUpperCase(Locale.ROOT), s.toUpperCase(Locale.ROOT));
    }

    private static String limpar(String v) {
        return v == null ? "" : v.trim();
    }

    private static void celula(Row row, int col, String valor, CellStyle estilo) {
        Cell c = row.createCell(col);
        c.setCellValue(valor);
        c.setCellStyle(estilo);
    }

    private static CellStyle estiloCabecalho(Workbook wb) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setBold(true);
        f.setFontHeightInPoints((short) 10);
        s.setFont(f);
        s.setFillForegroundColor(IndexedColors.LIGHT_YELLOW.getIndex());
        s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        s.setBorderBottom(BorderStyle.THIN);
        s.setBorderTop(BorderStyle.THIN);
        s.setBorderLeft(BorderStyle.THIN);
        s.setBorderRight(BorderStyle.THIN);
        s.setAlignment(HorizontalAlignment.CENTER);
        s.setVerticalAlignment(VerticalAlignment.CENTER);
        return s;
    }

    private static CellStyle estiloNormal(Workbook wb) {
        CellStyle s = wb.createCellStyle();
        Font f = wb.createFont();
        f.setFontHeightInPoints((short) 10);
        s.setFont(f);
        s.setVerticalAlignment(VerticalAlignment.CENTER);
        return s;
    }

    private static CellStyle estiloSeparador(Workbook wb) {
        CellStyle s = wb.createCellStyle();
        s.setFillForegroundColor(IndexedColors.YELLOW.getIndex());
        s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return s;
    }
}
