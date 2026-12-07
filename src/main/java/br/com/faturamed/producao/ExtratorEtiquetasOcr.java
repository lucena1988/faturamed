package br.com.faturamed.producao;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Orquestrador de leitura automatica de etiquetas de producao medica.
 *
 * Motores suportados (faturamed.ocr.motor):
 *  - "auto" (padrao): usa RapidOCR local (PP-OCRv5 Latin + codigo de barras) se disponivel,
 *    com fallback automatico para Tesseract local ou API Claude (quando configurada).
 *  - "rapidocr" / "tesseract" / "claude": forca um motor especifico.
 *
 * Suporta imagens (JPG, PNG, WEBP, GIF) e PDFs multipagina (texto nativo ou renderizacao via PDFBox),
 * aplicando ao final a camada local de aprendizado continuo (AprendizadoOcrService).
 */
@Component
public class ExtratorEtiquetasOcr {
    private static final int MAX_PAGINAS_PDF = 20;

    public record Metadados(String motor, int paginas, int barcodesLidos, int correcoesAutomaticas, long tempoMs) {}
    public record Resultado(List<ProducaoService.Item> itens, Cabecalho cabecalho, Metadados metadados) {
        public Resultado(List<ProducaoService.Item> itens, Cabecalho cabecalho) {
            this(itens, cabecalho, new Metadados("", 1, 0, 0, 0));
        }
    }
    public record Cabecalho(String dataProducao, String medico, String periodo, String tipoAgenda, String auxiliar) {}

    static final String[] CAMPOS = {"nrAtendimento", "dataHoraAtendimento", "paciente", "prontuario", "dataNascimento", "filiacao",
            "convenio", "convenioCodigo", "plano", "carteirinha", "guia", "senha", "nrPrescricao", "procedimento", "medicoSolicitante"};

    private static final String INSTRUCOES = """
            Voce recebe a foto de uma folha de producao medica com etiquetas de atendimento hospitalar coladas.
            Transcreva TODAS as etiquetas, de cima para baixo, uma entrada por etiqueta fisica.
            Etiquetas repetidas do mesmo atendimento sao procedimentos distintos: NAO junte, registre cada uma.
            Copie os valores exatamente como impressos; nao invente. Campo inexistente na etiqueta: string vazia.
            Mapeamento: "Atend." -> nrAtendimento; data/hora ao lado do Atend. ou "Dt.Entr." -> dataHoraAtendimento;
            "Prontuario"/"Pront." -> prontuario; "DN"/"DT Nasc" -> dataNascimento; "Filiacao 1" -> filiacao;
            "Convenio"/"Conv:" -> convenio (nome) e convenioCodigo (codigo numerico, se houver); "Plano" -> plano;
            "Carteirinha"/"Cart:" -> carteirinha; "Guia"/"Nr.Guia" -> guia; "Senha" -> senha; "Nr. Prescr." -> nrPrescricao;
            linha do procedimento/setor (ex.: "SADT Cardiologia (ITM)") -> procedimento; "MD." -> medicoSolicitante.
            Marque ilegivel=true quando algum caractere do numero de atendimento, paciente ou carteirinha estiver incerto.
            Preencha tambem o cabecalho manuscrito da folha (data, medico, periodo, tipo de agenda, auxiliar), se houver.
            """;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final String chave;
    private final String modelo;
    private final String url;
    private final String motorConfigurado;
    private final LeitorTesseract tesseract;
    private final LeitorRapidOcr rapidOcr;
    private final AprendizadoOcrService aprendizado;

    public ExtratorEtiquetasOcr(String chave, String modelo, String url, String motor, LeitorTesseract tesseract) {
        this(chave, modelo, url, motor, tesseract, null, null);
    }

    @Autowired
    public ExtratorEtiquetasOcr(
            @Value("${faturamed.ocr.api-key:${ANTHROPIC_API_KEY:}}") String chave,
            @Value("${faturamed.ocr.modelo:claude-sonnet-4-5-20250929}") String modelo,
            @Value("${faturamed.ocr.url:https://api.anthropic.com/v1/messages}") String url,
            @Value("${faturamed.ocr.motor:auto}") String motor,
            LeitorTesseract tesseract,
            @Autowired(required = false) LeitorRapidOcr rapidOcr,
            @Autowired(required = false) AprendizadoOcrService aprendizado) {
        this.chave = chave == null ? "" : chave.trim();
        this.modelo = modelo;
        this.url = url;
        this.motorConfigurado = motor == null ? "auto" : motor.trim().toLowerCase(Locale.ROOT);
        this.tesseract = tesseract;
        this.rapidOcr = rapidOcr;
        this.aprendizado = aprendizado;
    }

    /** Motor ativo efetivo: "rapidocr", "tesseract" ou "claude". */
    public String motor() {
        if ("claude".equals(motorConfigurado) && !chave.isEmpty()) return "claude";
        if ("tesseract".equals(motorConfigurado)) return "tesseract";
        if ("rapidocr".equals(motorConfigurado)) return "rapidocr";
        if (rapidOcr != null && rapidOcr.disponivel()) return "rapidocr";
        if (tesseract != null && tesseract.disponivel()) return "tesseract";
        if (!chave.isEmpty()) return "claude";
        return "rapidocr";
    }

    public boolean disponivel() {
        return switch (motor()) {
            case "claude" -> !chave.isEmpty();
            case "rapidocr" -> rapidOcr != null && rapidOcr.disponivel();
            default -> tesseract != null && tesseract.disponivel();
        };
    }

    public Resultado extrair(byte[] conteudo, String tipo) {
        return extrair(conteudo, tipo, null);
    }

    public Resultado extrair(byte[] conteudo, String tipo, Long hospitalId) {
        long inicio = System.currentTimeMillis();
        String tipoNorm = tipo == null ? "" : tipo.trim().toLowerCase(Locale.ROOT);
        Resultado bruto = "application/pdf".equals(tipoNorm)
                ? extrairPdf(conteudo)
                : extrairImagem(conteudo, tipoNorm);

        List<ProducaoService.Item> itens = bruto.itens();
        int correcoes = 0;
        if (aprendizado != null && !itens.isEmpty()) {
            var aplicado = aprendizado.aplicar(hospitalId, itens);
            itens = aplicado.itens();
            correcoes = aplicado.correcoesAplicadas();
        }
        long tempoMs = System.currentTimeMillis() - inicio;
        Metadados m = bruto.metadados();
        return new Resultado(itens, bruto.cabecalho(),
                new Metadados(m.motor(), m.paginas(), m.barcodesLidos(), correcoes, tempoMs));
    }

    private Resultado extrairPdf(byte[] pdfBytes) {
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            int totalPaginas = doc.getNumberOfPages();
            if (totalPaginas == 0) throw new IllegalArgumentException("PDF sem paginas");
            if (totalPaginas > MAX_PAGINAS_PDF) {
                throw new IllegalArgumentException("PDF com mais de " + MAX_PAGINAS_PDF + " paginas. Envie arquivos menores");
            }
            List<ProducaoService.Item> todos = new ArrayList<>();
            Cabecalho primeiroCab = null;
            int barcodes = 0;
            String motorUsado = motor();
            PDFTextStripper stripper = new PDFTextStripper();
            PDFRenderer renderer = new PDFRenderer(doc);

            for (int p = 1; p <= totalPaginas; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String textoNativo = stripper.getText(doc);
                List<ProducaoService.Item> nativos = textoNativo == null ? List.of() : InterpretadorEtiquetas.interpretar(textoNativo);
                if (!nativos.isEmpty()) {
                    todos.addAll(nativos);
                    if (totalPaginas == 1) motorUsado = "pdf-texto";
                    continue;
                }
                BufferedImage paginaImg = renderer.renderImageWithDPI(p - 1, 240, ImageType.RGB);
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                ImageIO.write(paginaImg, "png", png);
                Resultado r = extrairImagem(png.toByteArray(), "image/png");
                todos.addAll(r.itens());
                if (primeiroCab == null && r.cabecalho() != null) primeiroCab = r.cabecalho();
                barcodes += r.metadados().barcodesLidos();
                motorUsado = r.metadados().motor();
            }
            return new Resultado(todos, primeiroCab, new Metadados(motorUsado, totalPaginas, barcodes, 0, 0));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException("Nao foi possivel abrir o PDF enviado");
        }
    }

    private Resultado extrairImagem(byte[] imagem, String tipo) {
        String ativo = motor();
        if ("rapidocr".equals(ativo)) {
            if (rapidOcr == null || !rapidOcr.disponivel()) {
                throw new IllegalArgumentException("Motor RapidOCR nao disponivel no servidor. Lance as etiquetas manualmente");
            }
            var leitura = rapidOcr.ler(imagem, extensaoPorTipo(tipo));
            var esp = InterpretadorEtiquetasEspacial.interpretar(leitura);
            return new Resultado(esp.itens(), esp.cabecalho(), new Metadados("rapidocr", 1, esp.barcodesConfirmados(), 0, 0));
        }
        if ("tesseract".equals(ativo)) {
            if (tesseract == null) {
                throw new IllegalArgumentException("Tesseract nao encontrado no servidor. Lance as etiquetas manualmente");
            }
            return new Resultado(InterpretadorEtiquetas.interpretar(tesseract.ler(imagem)), null,
                    new Metadados("tesseract", 1, 0, 0, 0));
        }
        return extrairComClaude(imagem, tipo);
    }

    private Resultado extrairComClaude(byte[] imagem, String tipo) {
        if (chave.isEmpty()) {
            throw new IllegalArgumentException("Chave de API do OCR nao configurada. Lance os itens manualmente");
        }
        try {
            HttpResponse<String> resposta = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120))
                    .header("x-api-key", chave).header("anthropic-version", "2023-06-01").header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(requisicao(imagem, tipo)))).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resposta.statusCode() / 100 != 2)
                throw new IllegalArgumentException("Falha na leitura automatica (HTTP " + resposta.statusCode() + "). Lance os itens manualmente");
            Resultado r = interpretar(json.readTree(resposta.body()));
            return new Resultado(r.itens(), r.cabecalho(), new Metadados("claude", 1, 0, 0, 0));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Leitura automatica interrompida");
        } catch (IOException e) {
            throw new IllegalArgumentException("Nao foi possivel contatar o servico de leitura automatica. Lance os itens manualmente");
        }
    }

    private static String extensaoPorTipo(String tipo) {
        return switch (tipo) {
            case "image/jpeg" -> ".jpg";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            default -> ".png";
        };
    }

    private ObjectNode requisicao(byte[] imagem, String tipo) {
        ObjectNode corpo = json.createObjectNode();
        corpo.put("model", modelo);
        corpo.put("max_tokens", 16000);
        corpo.put("system", INSTRUCOES);
        ObjectNode ferramenta = corpo.putArray("tools").addObject();
        ferramenta.put("name", "registrar_etiquetas");
        ferramenta.put("description", "Registra o cabecalho da folha e cada etiqueta de atendimento encontrada na foto.");
        ferramenta.set("input_schema", esquema());
        corpo.putObject("tool_choice").put("type", "tool").put("name", "registrar_etiquetas");
        ArrayNode conteudo = corpo.putArray("messages").addObject().put("role", "user").putArray("content");
        ObjectNode img = conteudo.addObject().put("type", "image");
        img.putObject("source").put("type", "base64").put("media_type", tipo).put("data", Base64.getEncoder().encodeToString(imagem));
        conteudo.addObject().put("type", "text").put("text", "Transcreva todas as etiquetas desta folha.");
        return corpo;
    }

    private ObjectNode esquema() {
        ObjectNode s = json.createObjectNode().put("type", "object");
        ObjectNode props = s.putObject("properties");
        ObjectNode cab = props.putObject("cabecalho").put("type", "object");
        ObjectNode cabProps = cab.putObject("properties");
        for (String c : List.of("dataProducao", "medico", "periodo", "tipoAgenda", "auxiliar")) cabProps.putObject(c).put("type", "string");
        ObjectNode item = props.putObject("etiquetas").put("type", "array").putObject("items").put("type", "object");
        ObjectNode itemProps = item.putObject("properties");
        for (String c : CAMPOS) itemProps.putObject(c).put("type", "string");
        itemProps.putObject("ilegivel").put("type", "boolean");
        item.putArray("required").add("nrAtendimento").add("paciente");
        s.putArray("required").add("etiquetas");
        return s;
    }

    Resultado interpretar(JsonNode resposta) {
        JsonNode entrada = null;
        for (JsonNode bloco : resposta.path("content"))
            if ("tool_use".equals(bloco.path("type").asText())) entrada = bloco.path("input");
        if (entrada == null) throw new IllegalArgumentException("A leitura automatica nao retornou etiquetas. Lance os itens manualmente");
        List<ProducaoService.Item> itens = new ArrayList<>();
        for (JsonNode e : entrada.path("etiquetas")) {
            String atendimento = e.path("nrAtendimento").asText("").replaceAll("\\s", "");
            boolean pendente = e.path("ilegivel").asBoolean(false) || !atendimento.matches("\\d{4,}") || e.path("paciente").asText("").isBlank();
            itens.add(new ProducaoService.Item(null, atendimento, t(e, "dataHoraAtendimento"), t(e, "paciente"), t(e, "prontuario"),
                    t(e, "dataNascimento"), t(e, "filiacao"), t(e, "convenio"), t(e, "convenioCodigo"), t(e, "plano"), t(e, "carteirinha"),
                    t(e, "guia"), t(e, "senha"), t(e, "nrPrescricao"), t(e, "procedimento"), t(e, "medicoSolicitante"), "OCR", pendente, null, null));
        }
        JsonNode c = entrada.path("cabecalho");
        return new Resultado(itens, new Cabecalho(t(c, "dataProducao"), t(c, "medico"), t(c, "periodo"), t(c, "tipoAgenda"), t(c, "auxiliar")));
    }

    private static String t(JsonNode n, String campo) { return n.path(campo).asText("").trim(); }
}
