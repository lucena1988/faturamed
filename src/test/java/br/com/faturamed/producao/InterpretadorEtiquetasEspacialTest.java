package br.com.faturamed.producao;

import static org.assertj.core.api.Assertions.assertThat;

import br.com.faturamed.producao.LeitorRapidOcr.*;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Testes do parser espacial 2D de etiquetas (multi-coluna, inclinacao, barcode, modelos 1 e 2 e validacao cruzada). */
class InterpretadorEtiquetasEspacialTest {

    private static CaixaTexto cx(int x, int y, int w, int h, String txt, double conf) {
        return new CaixaTexto(x, y, w, h, txt, conf);
    }

    private static CaixaTexto cxTilt(int x, int y, int w, int h, String txt, double conf, int yEsq, int yDir) {
        return new CaixaTexto(x, y, w, h, txt, conf, yEsq, yDir);
    }

    @Test
    void leituraVaziaOuNulaRetornaListaVazia() {
        assertThat(InterpretadorEtiquetasEspacial.interpretar(null).itens()).isEmpty();
        assertThat(InterpretadorEtiquetasEspacial.interpretar(new LeituraEspacial(0, 0, List.of(), List.of())).itens()).isEmpty();
    }

    @Test
    void semAncoraUsaFallbackLinear() {
        var leitura = new LeituraEspacial(800, 600, List.of(
                cx(10, 10, 200, 20, "Texto solto sem ancora", 0.9)), List.of());
        var r = InterpretadorEtiquetasEspacial.interpretar(leitura);
        assertThat(r.itens()).isEmpty();
        assertThat(r.barcodesConfirmados()).isZero();
    }

    @Test
    void interpretaModelo1ComCabecalhoEConfirmacaoPorCodigoDeBarras() {
        var leitura = new LeituraEspacial(1000, 1400, List.of(
                // Cabecalho manuscrito/topo
                cx(50, 20, 400, 30, "Agenda Ecocardiograma - Manha", 0.85),
                cx(50, 55, 300, 28, "Dra. Mayara", 0.82),
                cx(50, 88, 250, 25, "Aux: Carla", 0.80),
                // Etiqueta 1 (OCR errou 1 digito do atendimento, barcode corrige)
                cx(80, 200, 500, 28, "Atend. 58373889 - 06/11/2026 - 08:30", 0.72),
                cx(80, 232, 480, 26, "Paciente: Maria da Silva", 0.95),
                cx(80, 262, 460, 26, "Prontuario: 123456  DN: 15/04/1980", 0.94),
                cx(80, 292, 460, 26, "Filiacao 1: Ana da Silva", 0.90),
                cx(80, 322, 500, 26, "Convenio: Advance   Plano: Gold", 0.92),
                cx(80, 352, 500, 26, "Carteirinha: 1234567890123  Guia: 998877  Senha: ABC12345", 0.91),
                cx(80, 382, 480, 26, "SADT Cardiologia (ITM)", 0.93),
                cx(80, 412, 480, 26, "MD. Joao Souza", 0.89),
                // Etiqueta 2 com baixa confianca e sem paciente -> deve ficar pendenteRevisao=true
                cx(80, 560, 500, 28, "Atend. 58379999 - 06/11/2026 - 09:00", 0.60),
                cx(80, 595, 420, 26, "Convenio: Unimed", 0.65)
        ), List.of(
                // Barcode valido (corrige 58373889 -> 58373882)
                new CodigoBarras(600, 195, 180, 50, "58373882", "Code128"),
                // Barcode ruidoso/nao numerico deve ser ignorado
                new CodigoBarras(600, 555, 180, 50, "57787a&6", "Code128")
        ));

        var r = InterpretadorEtiquetasEspacial.interpretar(leitura);
        assertThat(r.barcodesConfirmados()).isEqualTo(1);
        assertThat(r.cabecalho()).isNotNull();
        assertThat(r.cabecalho().tipoAgenda()).isEqualTo("Ecocardiograma");
        assertThat(r.cabecalho().periodo()).isEqualTo("MANHA");

        assertThat(r.itens()).hasSize(2);
        var e1 = r.itens().get(0);
        assertThat(e1.nrAtendimento()).isEqualTo("58373882");
        assertThat(e1.dataHoraAtendimento()).isEqualTo("06/11/2026 08:30");
        assertThat(e1.paciente()).isEqualTo("Maria da Silva");
        assertThat(e1.prontuario()).isEqualTo("123456");
        assertThat(e1.dataNascimento()).isEqualTo("15/04/1980");
        assertThat(e1.filiacao()).isEqualTo("Ana da Silva");
        assertThat(e1.convenio()).isEqualTo("Advance");
        assertThat(e1.plano()).isEqualTo("Gold");
        assertThat(e1.carteirinha()).isEqualTo("1234567890123");
        assertThat(e1.guia()).isEqualTo("998877");
        assertThat(e1.senha()).isEqualTo("ABC12345");
        assertThat(e1.procedimento()).isEqualTo("SADT Cardiologia (ITM)");
        assertThat(e1.medicoSolicitante()).isEqualTo("Joao Souza");
        assertThat(e1.pendenteRevisao()).isFalse();

        var e2 = r.itens().get(1);
        assertThat(e2.nrAtendimento()).isEqualTo("58379999");
        assertThat(e2.pendenteRevisao()).isTrue();
    }

    @Test
    void separaDuasColunasInclinadasSemVazamentoEInterpretaModelo2ComNomeSemRotulo() {
        // Folha inclinada (lado direito mais baixo) com 2 colunas e modelo 2 (Internacao/ECG)
        var leitura = new LeituraEspacial(2000, 1200, List.of(
                // Coluna esquerda - Etiqueta 1 (inclinada: yEsq=120, yDir=170)
                cxTilt(100, 120, 700, 30, "Atend: 57792424 Dt.Entr: 06/11/2026", 0.95, 120, 170),
                cxTilt(100, 165, 650, 28, "CARLOS EDUARDO MENDES", 0.94, 165, 210),
                cxTilt(100, 200, 400, 26, "Nome Social:", 0.90, 200, 225),
                cxTilt(100, 235, 650, 26, "Prontußrio: 445566  DT Nasc: 10/02/1975", 0.91, 235, 280),
                cxTilt(100, 270, 700, 26, "Cod - Conv: 12 - BRADESCO SEGUR  Plane: Nacional Plus", 0.92, 270, 320),
                cxTilt(100, 305, 680, 26, "Cert: 77889900112233  Nr.Guia: 554433  Nr.Prescr: 131904716", 0.90, 305, 355),

                // Coluna esquerda - Etiqueta 2 logo abaixo (inclinada: yEsq=360, yDir=410)
                // Observe que yDir da linha Cert da Etiqueta 1 (355) esta acima de yNaPosicao da Etiqueta 2
                cxTilt(100, 360, 700, 30, "Atend: 57792425 Dt.Entr: 06/11/2026", 0.96, 360, 410),
                cxTilt(100, 405, 650, 28, "FERNANDA COSTA LIMA", 0.95, 405, 450),
                cxTilt(100, 440, 400, 26, "Nome Social:", 0.90, 440, 465),
                cxTilt(100, 475, 650, 26, "Prontuario: 778899  0T Nasc: 20/08/1990", 0.92, 475, 520),
                cxTilt(100, 510, 700, 26, "Cod - Conv: 35 - Sul America  Plano: Especial 100", 0.93, 510, 560),

                // Coluna direita - Etiqueta 1
                cxTilt(1100, 150, 700, 30, "Atend. 57792500 - 06/11/2026 - 10:15", 0.95, 150, 200),
                cxTilt(1100, 195, 650, 28, "Paciente: PATRICIA ALMEIDA", 0.94, 195, 240),
                cxTilt(1100, 235, 650, 26, "Convenio: Amil  Plano: Gold", 0.92, 235, 280)
        ), List.of());

        var r = InterpretadorEtiquetasEspacial.interpretar(leitura);
        assertThat(r.itens()).hasSize(3);

        var e1 = r.itens().get(0);
        assertThat(e1.nrAtendimento()).isEqualTo("57792424");
        assertThat(e1.paciente()).isEqualTo("CARLOS EDUARDO MENDES");
        assertThat(e1.prontuario()).isEqualTo("445566");
        assertThat(e1.dataNascimento()).isEqualTo("10/02/1975");
        assertThat(e1.convenioCodigo()).isEqualTo("12");
        assertThat(e1.convenio()).isEqualTo("BRADESCO SEGUR");
        assertThat(e1.plano()).isEqualTo("Nacional Plus");
        assertThat(e1.carteirinha()).isEqualTo("77889900112233");
        assertThat(e1.nrPrescricao()).isEqualTo("131904716");

        var e2 = r.itens().get(1);
        assertThat(e2.nrAtendimento()).isEqualTo("57792425");
        assertThat(e2.paciente()).isEqualTo("FERNANDA COSTA LIMA");
        assertThat(e2.dataNascimento()).isEqualTo("20/08/1990");
        assertThat(e2.carteirinha()).isEmpty(); // nao vazou da etiqueta 1!

        var e3 = r.itens().get(2);
        assertThat(e3.nrAtendimento()).isEqualTo("57792500");
        assertThat(e3.paciente()).isEqualTo("PATRICIA ALMEIDA");
        assertThat(e3.convenio()).isEqualTo("Amil");
        assertThat(e3.plano()).isEqualTo("Gold");
    }

    @Test
    void reconciliaEtiquetasIrmasNaMesmaFolhaPorProntuarioEPorPacienteNascimento() {
        // 3 etiquetas do mesmo paciente (1 com 1 digito errado no atendimento e sem plano/carteirinha)
        var leitura = new LeituraEspacial(1000, 1200, List.of(
                cx(50, 100, 500, 26, "Atend. 58376460 - 06/11/2026 - 08:00", 0.96),
                cx(50, 130, 500, 26, "Paciente: JULIANA BENEDINI GALLI", 0.95),
                cx(50, 160, 500, 26, "Prontuario: 223344  DN: 12/03/1985", 0.95),
                cx(50, 190, 500, 26, "Convenio: Bradesco  Plano: Nacional", 0.94),
                cx(50, 220, 500, 26, "Carteirinha: 9001122334455", 0.94),

                // Etiqueta 2: mesmo prontuario, mas OCR errou primeiro digito (68376460 vs 58376460) com confianca menor
                cx(50, 350, 500, 26, "Atend. 68376460 - 06/11/2026 - 08:00", 0.70),
                cx(50, 380, 500, 26, "Paciente: JULIANA BENEDINI GALLI", 0.95),
                cx(50, 410, 500, 26, "Prontuario: 223344  DN: 12/03/1985", 0.95),

                // Etiqueta 3: sem prontuario, mas mesmo paciente+nascimento e mesmo atendimento (herda campos vazios)
                cx(50, 600, 500, 26, "Atend. 58376460 - 06/11/2026 - 08:00", 0.95),
                cx(50, 630, 500, 26, "Paciente: JULIANA BENEDINI GALLI", 0.94),
                cx(50, 660, 500, 26, "DN: 12/03/1985", 0.93)
        ), List.of());

        var r = InterpretadorEtiquetasEspacial.interpretar(leitura);
        assertThat(r.itens()).hasSize(3);
        // Etiqueta 2 teve atendimento corrigido para 58376460 e herdou plano/carteirinha
        assertThat(r.itens().get(1).nrAtendimento()).isEqualTo("58376460");
        assertThat(r.itens().get(1).convenio()).isEqualTo("Bradesco");
        assertThat(r.itens().get(1).plano()).isEqualTo("Nacional");
        assertThat(r.itens().get(1).carteirinha()).isEqualTo("9001122334455");
        // Etiqueta 3 tambem herdou prontuario/convenio/plano/carteirinha
        assertThat(r.itens().get(2).prontuario()).isEqualTo("223344");
        assertThat(r.itens().get(2).carteirinha()).isEqualTo("9001122334455");
    }
}
