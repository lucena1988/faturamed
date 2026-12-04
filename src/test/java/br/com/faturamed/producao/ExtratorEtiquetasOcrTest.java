package br.com.faturamed.producao;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import br.com.faturamed.producao.LeitorRapidOcr.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

class ExtratorEtiquetasOcrTest {
    private final ExtratorEtiquetasOcr extrator = new ExtratorEtiquetasOcr("", "modelo", "http://localhost", "tesseract", new LeitorTesseract("tesseract-inexistente", "por"));

    @Test
    void semChaveFicaIndisponivel() {
        assertFalse(extrator.disponivel());
        assertThrows(IllegalArgumentException.class, () -> extrator.extrair(new byte[]{1}, "image/jpeg"));
    }

    @Test
    void interpretaEtiquetasMantendoRepetidasEMarcandoPendentes() throws Exception {
        String resposta = """
            {"content":[{"type":"tool_use","name":"registrar_etiquetas","input":{
              "cabecalho":{"medico":"Mayara","periodo":"manha","tipoAgenda":"Ecocardiograma"},
              "etiquetas":[
                {"nrAtendimento":"58373882","paciente":"Neide Aloia de Carvalho","convenio":"Advance","plano":"Gold"},
                {"nrAtendimento":"58373882","paciente":"Neide Aloia de Carvalho","convenio":"Advance","plano":"Gold"},
                {"nrAtendimento":"5837?","paciente":"Juliana Benedini Galli"},
                {"nrAtendimento":"58376460","paciente":"Juliana Benedini Galli","ilegivel":true}]}}]}""";
        ExtratorEtiquetasOcr.Resultado r = extrator.interpretar(new ObjectMapper().readTree(resposta));
        assertEquals(4, r.itens().size());
        assertEquals("58373882", r.itens().get(1).nrAtendimento());
        assertFalse(r.itens().get(0).pendenteRevisao());
        assertTrue(r.itens().get(2).pendenteRevisao());
        assertTrue(r.itens().get(3).pendenteRevisao());
        assertEquals("OCR", r.itens().get(0).origem());
        assertEquals("Ecocardiograma", r.cabecalho().tipoAgenda());
    }

    @Test
    void modoAutoPriorizaRapidOcrEAplicaAprendizado() {
        var rapid = mock(LeitorRapidOcr.class);
        var tess = mock(LeitorTesseract.class);
        var aprendizado = mock(AprendizadoOcrService.class);
        when(rapid.disponivel()).thenReturn(true);
        when(rapid.ler(any(), eq(".jpg"))).thenReturn(new LeituraEspacial(1000, 1200, List.of(
                new CaixaTexto(50, 100, 500, 28, "Atend. 58373882 - 06/11/2026 - 08:30", 0.96),
                new CaixaTexto(50, 132, 500, 26, "Paciente: Maria da Silva", 0.95),
                new CaixaTexto(50, 162, 500, 26, "Convenio: BRADESC  Plano: Gold", 0.90)
        ), List.of(new CodigoBarras(600, 100, 150, 40, "58373882", "Code128"))));
        when(aprendizado.aplicar(eq(7L), anyList())).thenAnswer(inv -> {
            List<ProducaoService.Item> l = inv.getArgument(1);
            return new AprendizadoOcrService.ResultadoAplicacao(l, 2);
        });

        var ext = new ExtratorEtiquetasOcr("", "m", "http://localhost", "auto", tess, rapid, aprendizado);
        assertEquals("rapidocr", ext.motor());
        assertTrue(ext.disponivel());

        var r = ext.extrair(new byte[]{1, 2, 3}, "image/jpeg", 7L);
        assertEquals(1, r.itens().size());
        assertEquals("58373882", r.itens().get(0).nrAtendimento());
        assertEquals("rapidocr", r.metadados().motor());
        assertEquals(1, r.metadados().barcodesLidos());
        assertEquals(2, r.metadados().correcoesAutomaticas());
        verify(aprendizado).aplicar(eq(7L), anyList());
    }

    @Test
    void extraiPdfComTextoNativoEPdfEscaneadoRenderizado() throws Exception {
        // 1. PDF com texto selecionavel nativo
        byte[] pdfTexto;
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            var page = new PDPage();
            doc.addPage(page);
            try (var cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                cs.newLineAtOffset(50, 700);
                cs.showText("Atend. 58373882 - 06/11/2026 - 08:30");
                cs.newLineAtOffset(0, -18);
                cs.showText("Paciente: Maria da Silva");
                cs.newLineAtOffset(0, -18);
                cs.showText("Prontuario: 123456 DN: 15/04/1980");
                cs.endText();
            }
            doc.save(out);
            pdfTexto = out.toByteArray();
        }
        var rapid = mock(LeitorRapidOcr.class);
        var tess = mock(LeitorTesseract.class);
        when(rapid.disponivel()).thenReturn(true);
        var ext = new ExtratorEtiquetasOcr("", "m", "http://localhost", "auto", tess, rapid, null);

        var rTexto = ext.extrair(pdfTexto, "application/pdf");
        assertEquals(1, rTexto.itens().size());
        assertEquals("58373882", rTexto.itens().get(0).nrAtendimento());
        assertEquals("pdf-texto", rTexto.metadados().motor());
        verify(rapid, never()).ler(any(), any());

        // 2. PDF sem texto nativo (pagina em branco -> renderiza imagem e envia ao RapidOCR)
        byte[] pdfImg;
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.save(out);
            pdfImg = out.toByteArray();
        }
        when(rapid.ler(any(), eq(".png"))).thenReturn(new LeituraEspacial(800, 1000, List.of(
                new CaixaTexto(40, 100, 400, 26, "Atend. 58379900 - 06/11/2026 - 09:00", 0.94),
                new CaixaTexto(40, 130, 400, 26, "Paciente: Joao Santos", 0.93)
        ), List.of()));

        var rImg = ext.extrair(pdfImg, "application/pdf");
        assertEquals(1, rImg.itens().size());
        assertEquals("58379900", rImg.itens().get(0).nrAtendimento());
        assertEquals(1, rImg.metadados().paginas());
        verify(rapid).ler(any(), eq(".png"));
    }

    @Test
    void pdfCorrompidoLancaErroClaro() {
        var rapid = mock(LeitorRapidOcr.class);
        when(rapid.disponivel()).thenReturn(true);
        var ext = new ExtratorEtiquetasOcr("", "m", "http://localhost", "auto", mock(LeitorTesseract.class), rapid, null);
        assertThrows(IllegalArgumentException.class, () -> ext.extrair("nao-e-pdf".getBytes(), "application/pdf"));
    }
}
