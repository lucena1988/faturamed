package br.com.faturamed.producao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** Testes do motor de aprendizado continuo local de OCR (zero PII, LGPD). */
class AprendizadoOcrServiceTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AprendizadoOcrService service = new AprendizadoOcrService(jdbc);

    private static ProducaoService.Item item(String conv, String cod, String plano, String proc, String med) {
        return new ProducaoService.Item(null, "58373882", "06/11/2026 08:30", "Maria", "123", "10/10/1980",
                "", conv, cod, plano, "99999999", "", "", "", proc, med, "OCR", false, null, null);
    }

    @Test
    void aplicaLimpezaBaseDicionarioDoHospitalEFuzzySemAlterarDadosDePaciente() {
        // Regras aprendidas: hospital 10 sobressai sobre regra global
        when(jdbc.queryForList(contains("from ocr_correcao_aprendida"), eq(10L))).thenReturn(List.of(
                Map.of("hospital_id", 10L, "campo", "CONVENIO_CODIGO", "chave_origem", "12", "valor_correto", "BRADESCO SEGUR"),
                Map.of("hospital_id", 10L, "campo", "PLANO", "chave_origem", "naciona plus", "valor_correto", "Nacional Plus"),
                Map.of("hospital_id", 10L, "campo", "PROCEDIMENTO", "chave_origem", "sadt cardiologia itm", "valor_correto", "SADT Cardiologia (ITM)")));
        when(jdbc.queryForList(contains("from producao_item"), eq(10L))).thenReturn(List.of(
                Map.of("convenio", "Sul America", "convenio_codigo", "35", "plano", "Especial 100",
                        "procedimento", "SADT Cardiologia (ITM)", "medico_solicitante", "Dr. Roberto Silva")));

        var i1 = item("BRADESC", "12", "Naciona Plus", "SADT Cardiologia ITM", "Dr. Roberto Silv");
        var i2 = item("SuI Americ", "", "Especial 10O", "", "");
        var i3 = item("Unimed", "", "Gold", "", "");

        var r = service.aplicar(10L, List.of(i1, i2, i3));
        assertThat(r.itens()).hasSize(3);
        assertThat(r.correcoesAplicadas()).isGreaterThanOrEqualTo(5);

        // Item 1: codigo 12 -> BRADESCO SEGUR, plano exato, procedimento exato, medico fuzzy
        assertThat(r.itens().get(0).convenio()).isEqualTo("BRADESCO SEGUR");
        assertThat(r.itens().get(0).plano()).isEqualTo("Nacional Plus");
        assertThat(r.itens().get(0).procedimento()).isEqualTo("SADT Cardiologia (ITM)");
        assertThat(r.itens().get(0).medicoSolicitante()).isEqualTo("Dr. Roberto Silva");
        assertThat(r.itens().get(0).paciente()).isEqualTo("Maria");
        assertThat(r.itens().get(0).carteirinha()).isEqualTo("99999999");

        // Item 2: fuzzy contra base / historico confirmado
        assertThat(r.itens().get(1).convenio()).isEqualTo("Sul America");
        assertThat(r.itens().get(1).plano()).isEqualTo("Especial 100");

        // Item 3: ja estava limpo, mantido sem modificacao
        assertThat(r.itens().get(2)).isSameAs(i3);
    }

    @Test
    void listaVaziaOuNulaRetornaZeroCorrecoes() {
        assertThat(service.aplicar(1L, null).itens()).isEmpty();
        assertThat(service.aplicar(1L, List.of()).correcoesAplicadas()).isZero();
        verifyNoInteractions(jdbc);
    }

    @Test
    void aprendeDoLoteConferidoMemorizandoApenasCamposEstruturais() {
        var i1 = item("BRADESCO SEGUR", "12", "Nacional Plus", "SADT Cardiologia (ITM)", "Dr. Joao");
        int n = service.aprenderDoLoteConferido(5L, List.of(i1));
        assertThat(n).isEqualTo(5);
        verify(jdbc).update(contains("insert into ocr_correcao_aprendida"),
                eq(5L), eq("CONVENIO_CODIGO"), eq("12"), eq("BRADESCO SEGUR"));
        verify(jdbc).update(contains("insert into ocr_correcao_aprendida"),
                eq(5L), eq("CONVENIO"), eq("bradesco segur"), eq("BRADESCO SEGUR"));
        verify(jdbc).update(contains("insert into ocr_correcao_aprendida"),
                eq(5L), eq("PLANO"), eq("nacional plus"), eq("Nacional Plus"));
        // Nunca grava dados de paciente
        verify(jdbc, never()).update(anyString(), any(), eq("PACIENTE"), any(), any());
        verify(jdbc, never()).update(anyString(), any(), eq("CARTEIRINHA"), any(), any());
    }

    @Test
    void registrarFeedbackIgnoraCamposPiiEGravaMetricasAgregadas() {
        var fb = new AprendizadoOcrService.FeedbackOcr(
                42L, 7L, "rapidocr", 10, 10, 8, 3, 2, 4, 2100,
                List.of(
                        new AprendizadoOcrService.CorrecaoCampo("CONVENIO", "BRADESC", "BRADESCO SEGUR"),
                        new AprendizadoOcrService.CorrecaoCampo("PLANO", "Naciona", "Nacional"),
                        // Campos PII devem ser estritamente rejeitados!
                        new AprendizadoOcrService.CorrecaoCampo("PACIENTE", "MARIA SILV", "MARIA SILVA"),
                        new AprendizadoOcrService.CorrecaoCampo("CARTEIRINHA", "1234", "12345"),
                        // Origem vazia deve ser ignorada
                        new AprendizadoOcrService.CorrecaoCampo("PLANO", "", "Gold")));

        service.registrarFeedback(fb);

        verify(jdbc).update(contains("insert into ocr_metrica_lote"),
                eq(42L), eq(7L), eq("rapidocr"), eq(10), eq(10), eq(8), eq(3), eq(2), eq(4), eq(2100));
        verify(jdbc).update(contains("insert into ocr_correcao_aprendida"),
                eq(7L), eq("CONVENIO"), eq("bradesc"), eq("BRADESCO SEGUR"));
        verify(jdbc).update(contains("insert into ocr_correcao_aprendida"),
                eq(7L), eq("PLANO"), eq("naciona"), eq("Nacional"));
        verify(jdbc, never()).update(anyString(), any(), eq("PACIENTE"), any(), any());
        verify(jdbc, never()).update(anyString(), any(), eq("CARTEIRINHA"), any(), any());

        // Feedback nulo nao faz nada
        service.registrarFeedback(null);
    }

    @Test
    void resumoMetricasCalculaTaxaDeAcertoSemAjuste() {
        when(jdbc.queryForMap(contains("from ocr_metrica_lote"), any(Object[].class)))
                .thenReturn(Map.of("lotes", 5, "lidas", 50, "sem_ajuste", 45));
        when(jdbc.queryForObject(contains("from ocr_correcao_aprendida"), eq(Integer.class), any(Object[].class)))
                .thenReturn(12);

        var r = service.resumoMetricas(null);
        assertThat(r.totalLotes()).isEqualTo(5);
        assertThat(r.totalEtiquetasLidas()).isEqualTo(50);
        assertThat(r.totalSemAjuste()).isEqualTo(45);
        assertThat(r.taxaAcertoSemAjuste()).isEqualTo(90.0);
        assertThat(r.regrasAprendidas()).isEqualTo(12);

        // Filtrado por hospital com zero etiquetas
        when(jdbc.queryForMap(contains("where hospital_id = ?"), any(Object[].class)))
                .thenReturn(Map.of("lotes", 0, "lidas", 0, "sem_ajuste", 0));
        when(jdbc.queryForObject(contains("where hospital_id is null or hospital_id = ?"), eq(Integer.class), any(Object[].class)))
                .thenReturn(4);
        var rHosp = service.resumoMetricas(3L);
        assertThat(rHosp.taxaAcertoSemAjuste()).isEqualTo(0.0);
        assertThat(rHosp.regrasAprendidas()).isEqualTo(4);
    }

    @Test
    void normalizacaoEDistanciaFuncionamEmCasosDeBorda() {
        assertThat(AprendizadoOcrService.normalizarChave("  São   José - 10  ")).isEqualTo("sao jose 10");
        assertThat(AprendizadoOcrService.normalizarChave(null)).isEmpty();
        assertThat(AprendizadoOcrService.similaridade("BRADESCO", "BRADESCO")).isEqualTo(1.0);
        assertThat(AprendizadoOcrService.similaridade("BRADESCO", "BRADESC")).isGreaterThan(0.85);
        assertThat(AprendizadoOcrService.similaridade("", "ABC")).isEqualTo(0.0);
    }
}
