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

    @Test
    void toleraVariacoesDeNomeSocialESinalizaNomeQuebradoParaRevisao() {
        var leitura = new LeituraEspacial(1600, 1000, List.of(
                // Etiqueta 1: "Nome Soctal:" com nome recuperado logo acima (caso Paulo Reynaldo Becari)
                cx(717, 100, 700, 50, "Atend: 57789485 Dt.Entr: 01/10/2026 - 07:40", 0.96),
                cx(330, 175, 410, 40, "Paulo Reynaldo Becari", 0.97),
                cx(337, 215, 196, 42, "Nome Soctal:", 0.90),
                cx(331, 255, 500, 42, "DT Nasc: 31/10/1964 - Pront: 820253", 0.93),

                // Etiqueta 2: falha termica na letra 'i' ("An ta Maria Leme da Silva") -> marca pendenteRevisao mesmo com alta confianca
                cx(717, 450, 700, 50, "Atend: 57924628 Dt.Entr: 06/10/2026 - 19:03", 0.97),
                cx(330, 520, 400, 35, "An ta Maria Leme da Silva", 0.98),
                cx(337, 555, 196, 35, "Norse Social:", 0.92),
                cx(331, 590, 500, 35, "DT Nasc: 27/12/2002 - Pront: 5847501", 0.96)
        ), List.of());

        var r = InterpretadorEtiquetasEspacial.interpretar(leitura);
        assertThat(r.itens()).hasSize(2);
        assertThat(r.itens().get(0).paciente()).isEqualTo("Paulo Reynaldo Becari");
        assertThat(r.itens().get(0).pendenteRevisao()).isFalse();
        assertThat(r.itens().get(1).paciente()).isEqualTo("An ta Maria Leme da Silva");
        assertThat(r.itens().get(1).pendenteRevisao()).isTrue();

        assertThat(InterpretadorEtiquetasEspacial.nomeSuspeitoImpressao("An ta Maria Leme")).isTrue();
        assertThat(InterpretadorEtiquetasEspacial.nomeSuspeitoImpressao("M aria Silva")).isTrue();
        assertThat(InterpretadorEtiquetasEspacial.nomeSuspeitoImpressao("Ana Paula da Silva")).isFalse();
        assertThat(InterpretadorEtiquetasEspacial.nomeSuspeitoImpressao("Kaoru Abe")).isFalse();
        assertThat(InterpretadorEtiquetasEspacial.nomeSuspeitoImpressao("Li Wei")).isFalse();
        assertThat(InterpretadorEtiquetasEspacial.nomeSuspeitoImpressao("Joao de Souza")).isFalse();
    }

    @Test
    void separaEtiquetasTarjaPretaComAtendNoRodapeMisturadasComInternadoSemVazarConvenioOuManuscrito() {
        // Reproduz folha real do caderno (CH-2026-0022): Etiqueta 1 e 3 tarja preta (PAC: no topo, Atend: no rodape)
        // intercaladas com Etiqueta 2 internado (Atend: no topo, Paciente: embaixo) + anotacoes manuscritas a direita.
        var leitura = new LeituraEspacial(1125, 2000, List.of(
                // Etiqueta 1 (tarja preta)
                cx(184, 403, 220, 29, "PAC: Samuel Felix Bedin", 0.92),
                cx(726, 424, 240, 53, "ecott-eletivo.", 0.89),
                cx(184, 426, 97, 21, "Nome Social:", 0.98),
                cx(181, 438, 264, 26, "Filiacao: Sabrina Felix De Melo Bedin", 0.95),
                cx(452, 444, 180, 26, "Convenio: BRADESCO SEGUR", 0.96),
                cx(181, 473, 124, 23, "Atend: 58676585", 0.99),
                cx(340, 474, 112, 23, "Pront: 7682449", 0.99),
                cx(513, 470, 141, 29, "Dt.Entr: 07/11/2026", 0.95),
                cx(179, 494, 230, 33, "Atend:", 0.74),
                cx(448, 493, 88, 35, "CT:", 0.83),

                // Etiqueta 2 (internado)
                cx(264, 557, 351, 33, "Atend 57518808 - Prontuario: 8574731", 0.97),
                cx(437, 576, 228, 30, "Convenio:BRADESCO SEGUR Plano:", 0.98),
                cx(751, 595, 167, 53, "Avaliacao", 0.85),
                cx(439, 603, 122, 28, "Nome Social:", 0.97),
                cx(262, 628, 290, 28, "Paciente: Rafaela Ribeiro Moretti", 0.98),
                cx(751, 630, 210, 28, "Ecott- Internada", 0.84),
                cx(262, 645, 232, 28, "Filiacao 1: Greyce Ribeiro", 0.97),

                // Etiqueta 3 (tarja preta)
                cx(144, 730, 329, 34, "PAc: Lorenzo Puertas Guerriero", 0.94),
                cx(145, 754, 100, 26, "Nome Social:", 0.99),
                cx(452, 769, 176, 28, "Convento: BRADESCO SEGUR", 0.96),
                cx(724, 777, 234, 47, "eco sufantie", 0.82),
                cx(144, 801, 128, 28, "Atend: 58677324", 0.99),
                cx(305, 798, 115, 28, "Pront: 4340136", 0.99),
                cx(479, 792, 145, 31, "Dt.Entr: 07/11/2026", 0.98),
                cx(142, 820, 235, 36, "Atend:", 0.81),
                cx(416, 819, 88, 34, "CT:", 0.86)
        ), List.of());

        var r = InterpretadorEtiquetasEspacial.interpretar(leitura);
        assertThat(r.itens()).hasSize(3);

        var e1 = r.itens().get(0);
        assertThat(e1.nrAtendimento()).isEqualTo("58676585");
        assertThat(e1.paciente()).isEqualTo("Samuel Felix Bedin");
        assertThat(e1.convenio()).isEqualTo("BRADESCO SEGUR");
        assertThat(e1.prontuario()).isEqualTo("7682449");
        assertThat(e1.pendenteRevisao()).isFalse();

        var e2 = r.itens().get(1);
        assertThat(e2.nrAtendimento()).isEqualTo("57518808");
        assertThat(e2.paciente()).isEqualTo("Rafaela Ribeiro Moretti");
        assertThat(e2.convenio()).isEqualTo("BRADESCO SEGUR");
        assertThat(e2.prontuario()).isEqualTo("8574731");
        assertThat(e2.pendenteRevisao()).isFalse();

        var e3 = r.itens().get(2);
        assertThat(e3.nrAtendimento()).isEqualTo("58677324");
        assertThat(e3.paciente()).isEqualTo("Lorenzo Puertas Guerriero");
        assertThat(e3.convenio()).isEqualTo("BRADESCO SEGUR");
        assertThat(e3.prontuario()).isEqualTo("4340136");
        assertThat(e3.pendenteRevisao()).isFalse();

        // Garante que termos de convenio/plano/anotacao nao passam como nome de pessoa
        assertThat(InterpretadorEtiquetasEspacial.pareceNomePessoa("CAIV BRADENCO BEGUR")).isFalse();
        assertThat(InterpretadorEtiquetasEspacial.pareceNomePessoa("Conv. Sul Amariaa")).isFalse();
        assertThat(InterpretadorEtiquetasEspacial.pareceNomePessoa("Plenio Naslonal")).isFalse();
        assertThat(InterpretadorEtiquetasEspacial.pareceNomePessoa("eco sufantie")).isFalse();
    }
}
