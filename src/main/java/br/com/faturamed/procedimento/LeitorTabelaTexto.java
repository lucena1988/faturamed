package br.com.faturamed.procedimento;

import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

/**
 * Le tabelas de procedimentos (AMB ou TUSS) que chegam como PDF ou Word, sem colunas de planilha:
 * cada linha que comeca com um codigo (ex.: 28.01.003-4, 28010034, 4.01.01.01-0) seguido da descricao
 * vira um procedimento. Numeros no fim da linha (CH, porte, valores) sao descartados.
 */
public final class LeitorTabelaTexto {
    private static final Pattern LINHA = Pattern.compile("^\\s*(\\d[\\d.\\-/ ]{4,14}\\d)\\s*[-–:]?\\s+(\\p{L}.*)$");
    private static final Pattern FIM_NUMERICO = Pattern.compile("(\\s+(\\d+[A-Za-z]?|[\\d.]*\\d,\\d+|R\\$|-))+\\s*$");

    private LeitorTabelaTexto() {}

    public static List<CatalogoController.Procedimento> ler(String texto) {
        Map<String, CatalogoController.Procedimento> porCodigo = new LinkedHashMap<>();
        String codigoAtual = null;
        for (String bruta : Objects.toString(texto, "").split("\\R")) {
            String linha = bruta.replace(' ', ' ').replaceAll("[\\p{Cntrl}\\x{FFFD}]", " ").strip();
            Matcher m = LINHA.matcher(linha);
            if (m.matches()) {
                String cod = m.group(1).replaceAll("\\D", "");
                if (cod.length() < 6 || cod.length() > 10) { codigoAtual = null; continue; }
                String desc = limpar(m.group(2));
                if (desc.isBlank()) { codigoAtual = null; continue; }
                porCodigo.put(cod, new CatalogoController.Procedimento(cod, corta(desc), null, null));
                codigoAtual = cod;
            } else if (codigoAtual != null && !linha.isBlank() && Character.isLowerCase(linha.charAt(0))) {
                // Descricao quebrada em duas linhas no PDF.
                var p = porCodigo.get(codigoAtual);
                porCodigo.put(codigoAtual, new CatalogoController.Procedimento(codigoAtual, corta(p.descricao() + " " + limpar(linha)), null, null));
            } else {
                codigoAtual = null;
            }
        }
        if (porCodigo.isEmpty()) throw new IllegalArgumentException("Nenhum procedimento encontrado: cada linha precisa comecar pelo codigo seguido da descricao");
        return List.copyOf(porCodigo.values());
    }

    private static String limpar(String descricao) {
        return FIM_NUMERICO.matcher(descricao.replaceAll("\\s+", " ")).replaceAll("").replaceAll("[\\s.]+$", "").trim();
    }

    private static String corta(String d) { return d.length() > 2000 ? d.substring(0, 2000) : d; }

    static String textoPdf(byte[] conteudo) throws Exception {
        try (var pdf = Loader.loadPDF(conteudo)) {
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(pdf);
        }
    }

    static String textoDocx(byte[] conteudo) throws Exception {
        try (var doc = new XWPFDocument(new ByteArrayInputStream(conteudo));
             var ext = new org.apache.poi.xwpf.extractor.XWPFWordExtractor(doc)) {
            return ext.getText();
        }
    }

    static String textoDoc(byte[] conteudo) throws Exception {
        try (var doc = new HWPFDocument(new ByteArrayInputStream(conteudo)); var ext = new WordExtractor(doc)) {
            return ext.getText();
        }
    }

    /** Linhas das tabelas do Word, para usar o mesmo reconhecimento de cabecalho das planilhas. */
    static List<List<String>> tabelasDocx(byte[] conteudo) throws Exception {
        List<List<String>> linhas = new ArrayList<>();
        try (var doc = new XWPFDocument(new ByteArrayInputStream(conteudo))) {
            for (XWPFTable tabela : doc.getTables())
                for (XWPFTableRow row : tabela.getRows()) {
                    List<String> valores = new ArrayList<>();
                    for (XWPFTableCell cell : row.getTableCells()) valores.add(cell.getText());
                    linhas.add(valores);
                }
        }
        return linhas;
    }
}
