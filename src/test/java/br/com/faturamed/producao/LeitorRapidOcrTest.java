package br.com.faturamed.producao;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** Testes do cliente RapidOCR (parse JSON espacial, inclinacao de caixa, resolucao e indisponibilidade). */
class LeitorRapidOcrTest {

    @Test
    void parseRespostaExtraiCaixasInclinadasECodigosDeBarras() throws Exception {
        var leitor = new LeitorRapidOcr("/nao-existe/python", "/nao-existe/script.py", 30, 15);
        String json = """
                {
                  "ok": true,
                  "largura": 1200,
                  "altura": 1600,
                  "caixas": [
                    {"x": 100, "y": 200, "w": 400, "h": 30, "yEsq": 210, "yDir": 230, "texto": "Atend. 58373882", "confianca": 0.97},
                    {"x": 100, "y": 250, "w": 5, "h": 20, "texto": "X", "confianca": 0.80},
                    {"x": 10, "y": 10, "w": 10, "h": 10, "texto": "   ", "confianca": 0.50}
                  ],
                  "codigosBarras": [
                    {"x": 600, "y": 200, "w": 150, "h": 40, "texto": "58373882", "formato": "Code128"},
                    {"x": 600, "y": 260, "w": 150, "h": 40, "texto": " ", "formato": "Code128"}
                  ]
                }
                """;

        var r = leitor.parseResposta(json);
        assertThat(r.largura()).isEqualTo(1200);
        assertThat(r.altura()).isEqualTo(1600);
        assertThat(r.caixas()).hasSize(2);
        assertThat(r.codigosBarras()).hasSize(1);

        var c0 = r.caixas().get(0);
        assertThat(c0.centroX()).isEqualTo(300);
        assertThat(c0.centroY()).isEqualTo(220);
        assertThat(c0.xFim()).isEqualTo(500);
        assertThat(c0.yFim()).isEqualTo(230);
        assertThat(c0.yNaPosicao(100)).isCloseTo(210.0, within(0.1));
        assertThat(c0.yNaPosicao(500)).isCloseTo(230.0, within(0.1));

        // Caixa estreita (w <= 10) retorna centroY sem extrapolar inclinacao
        var c1 = r.caixas().get(1);
        assertThat(c1.yNaPosicao(500)).isEqualTo(c1.centroY());

        assertThat(r.codigosBarras().get(0).centroY()).isEqualTo(220);
        assertThat(r.codigosBarras().get(0).texto()).isEqualTo("58373882");
    }

    @Test
    void parseRespostaComOkFalseLancaErroClaro() {
        var leitor = new LeitorRapidOcr("/nao-existe/python", "/nao-existe/script.py", 30, 15);
        assertThatThrownBy(() -> leitor.parseResposta("{\"ok\":false,\"erro\":\"imagem corrompida\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("imagem corrompida");
    }

    @Test
    void semPythonValidoFicaIndisponivelERecusaLeitura() {
        var leitor = new LeitorRapidOcr("/caminho/inexistente/python-xyz", "/caminho/inexistente/ocr.py", 10, 5);
        assertThat(leitor.resolverPython()).isEqualTo("python3");
        var leitorBin = new LeitorRapidOcr("python-que-nao-existe-faturamed", "/caminho/inexistente/ocr.py", 30, 15);
        assertThat(leitorBin.disponivel()).isFalse();
        assertThatThrownBy(() -> leitorBin.ler(new byte[]{1, 2, 3}, ".jpg"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("RapidOCR nao disponivel");
        leitorBin.encerrar();
    }
}
