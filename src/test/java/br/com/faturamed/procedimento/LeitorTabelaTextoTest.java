package br.com.faturamed.procedimento;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

class LeitorTabelaTextoTest {
    @Test
    void leLinhasDeCodigoEDescricaoDescartandoValores() {
        var lista = LeitorTabelaTexto.ler("""
                TABELA AMB 92 - Pagina 1
                CODIGO  PROCEDIMENTO  CH
                28.01.003-4 Ecocardiograma transtoracico 300
                28010042  Eletrocardiograma convencional  60 1,50
                00.01.001-0 Consulta em consultorio (no horario normal ou
                preestabelecido) 100
                """);
        assertThat(lista).extracting(CatalogoController.Procedimento::codigo).containsExactly("28010034", "28010042", "00010010");
        assertThat(lista.get(0).descricao()).isEqualTo("Ecocardiograma transtoracico");
        assertThat(lista.get(1).descricao()).isEqualTo("Eletrocardiograma convencional");
        assertThat(lista.get(2).descricao()).isEqualTo("Consulta em consultorio (no horario normal ou preestabelecido)");
    }

    @Test
    void wordComTabelaUsaOCabecalho() throws Exception {
        var doc = new XWPFDocument();
        var t = doc.createTable(3, 2);
        t.getRow(0).getCell(0).setText("Codigo"); t.getRow(0).getCell(1).setText("Descricao");
        t.getRow(1).getCell(0).setText("28.01.003-4"); t.getRow(1).getCell(1).setText("Ecocardiograma");
        t.getRow(2).getCell(0).setText("28010042"); t.getRow(2).getCell(1).setText("ECG");
        var out = new ByteArrayOutputStream(); doc.write(out); doc.close();
        var lista = LeitorTabelaTuss.ler("amb.docx", out.toByteArray());
        assertThat(lista).extracting(CatalogoController.Procedimento::codigo).containsExactly("28010034", "28010042");
    }

    @Test
    void removeCaracteresNulosDoPdfOuWord() {
        var lista = LeitorTabelaTexto.ler("28010034 Eco\u0000cardiograma\u0007 300\n");
        assertThat(lista.get(0).descricao()).isEqualTo("Eco cardiograma");
        assertThat(CatalogoService.semControle("ECG\u0000 conv\u0001encional ")).isEqualTo("ECG conv encional");
    }

    @Test
    void semCodigosAvisa() {
        assertThatThrownBy(() -> LeitorTabelaTexto.ler("texto qualquer")).hasMessageContaining("Nenhum procedimento");
    }
}
