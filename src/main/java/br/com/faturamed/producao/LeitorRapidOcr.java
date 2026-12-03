package br.com.faturamed.producao;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Motor OCR local baseado em RapidOCR (PP-OCRv5 Latin via ONNX Runtime em CPU) + leitor de codigo de barras.
 * Executa um worker Python sob demanda com encerramento automatico por ociosidade para economizar RAM.
 */
@Component
public class LeitorRapidOcr {
    private static final Logger LOG = LoggerFactory.getLogger(LeitorRapidOcr.class);

    public record CaixaTexto(int x, int y, int w, int h, String texto, double confianca, int yEsq, int yDir) {
        public CaixaTexto(int x, int y, int w, int h, String texto, double confianca) {
            this(x, y, w, h, texto, confianca, y + h / 2, y + h / 2);
        }
        public int centroX() { return x + w / 2; }
        public int centroY() { return (yEsq + yDir) / 2; }
        public int xFim() { return x + w; }
        public int yFim() { return y + h; }
        /** Estima a coordenada Y da linha desta caixa numa posicao horizontal X (compensa inclinacao da folha). */
        public double yNaPosicao(int px) {
            if (w <= 10) return centroY();
            double inclinacao = (double) (yDir - yEsq) / w;
            // Limita inclinacao extrema para caixas curtas
            inclinacao = Math.max(-0.25, Math.min(0.25, inclinacao));
            return yEsq + inclinacao * (px - x);
        }
    }

    public record CodigoBarras(int x, int y, int w, int h, String texto, String formato) {
        public int centroY() { return y + h / 2; }
    }

    public record LeituraEspacial(int largura, int altura, List<CaixaTexto> caixas, List<CodigoBarras> codigosBarras) {}

    private final ObjectMapper json = new ObjectMapper();
    private final String python;
    private final String scriptConfigurado;
    private final int idleSegundos;
    private final int timeoutSegundos;
    private volatile Boolean disponivel;

    private final Object lockWorker = new Object();
    private Process worker;
    private BufferedWriter workerIn;
    private BufferedReader workerOut;

    public LeitorRapidOcr(
            @Value("${faturamed.ocr.rapidocr.python:${RAPIDOCR_PYTHON:/opt/ocr-venv/bin/python}}") String python,
            @Value("${faturamed.ocr.rapidocr.script:${RAPIDOCR_SCRIPT:/app/ocr_etiquetas.py}}") String scriptConfigurado,
            @Value("${faturamed.ocr.rapidocr.idle-seconds:300}") int idleSegundos,
            @Value("${faturamed.ocr.rapidocr.timeout-segundos:120}") int timeoutSegundos) {
        this.python = python == null ? "" : python.trim();
        this.scriptConfigurado = scriptConfigurado == null ? "" : scriptConfigurado.trim();
        this.idleSegundos = Math.max(30, idleSegundos);
        this.timeoutSegundos = Math.max(15, timeoutSegundos);
    }

    Path resolverScript() {
        if (!scriptConfigurado.isEmpty()) {
            Path p = Path.of(scriptConfigurado);
            if (Files.isRegularFile(p)) return p;
        }
        Path local = Path.of("scripts", "ocr_etiquetas.py");
        if (Files.isRegularFile(local)) return local.toAbsolutePath();
        return null;
    }

    String resolverPython() {
        if (!python.isEmpty()) {
            if (!python.contains("/") || Files.isExecutable(Path.of(python))) return python;
        }
        return "python3";
    }

    public boolean disponivel() {
        if (disponivel == null) {
            Path script = resolverScript();
            if (script == null) {
                disponivel = false;
                return false;
            }
            try {
                Process p = new ProcessBuilder(resolverPython(), script.toString(), "--check")
                        .redirectErrorStream(true).start();
                String saida = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                disponivel = p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0 && saida.contains("\"ok\": true");
            } catch (IOException e) {
                disponivel = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return disponivel;
    }

    public LeituraEspacial ler(byte[] imagem, String extensao) {
        if (!disponivel()) {
            throw new IllegalArgumentException("Motor RapidOCR nao disponivel no servidor");
        }
        String ext = (extensao == null || !extensao.matches("\\.[a-z0-9]{2,5}")) ? ".png" : extensao;
        Path arquivo = null;
        try {
            arquivo = Files.createTempFile("producao-rapidocr-", ext);
            Files.write(arquivo, imagem);
            String resposta = consultarWorker(arquivo.toAbsolutePath().toString());
            return parseResposta(resposta);
        } catch (IOException e) {
            throw new IllegalArgumentException("Falha na leitura da foto. Lance as etiquetas manualmente");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Leitura da foto interrompida");
        } finally {
            if (arquivo != null) {
                try { Files.deleteIfExists(arquivo); } catch (IOException ignorado) { }
            }
        }
    }

    private String consultarWorker(String caminhoArquivo) throws IOException, InterruptedException {
        synchronized (lockWorker) {
            for (int tentativa = 0; tentativa < 2; tentativa++) {
                try {
                    garantirWorker();
                    String pedido = json.writeValueAsString(Map.of("caminho", caminhoArquivo));
                    workerIn.write(pedido);
                    workerIn.newLine();
                    workerIn.flush();
                    String linha = lerLinhaComTimeout(workerOut, timeoutSegundos);
                    if (linha == null) {
                        encerrarWorkerInterno();
                        if (tentativa == 0) continue;
                        throw new IOException("Worker OCR encerrou sem resposta");
                    }
                    return linha;
                } catch (IOException e) {
                    encerrarWorkerInterno();
                    if (tentativa == 1) throw e;
                }
            }
            throw new IOException("Nao foi possivel obter resposta do worker OCR");
        }
    }

    private void garantirWorker() throws IOException, InterruptedException {
        if (worker != null && worker.isAlive()) return;
        encerrarWorkerInterno();
        Path script = resolverScript();
        if (script == null) throw new IOException("Script OCR nao encontrado");
        ProcessBuilder pb = new ProcessBuilder(
                resolverPython(), script.toString(), "--worker", "--idle-seconds", String.valueOf(idleSegundos));
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        worker = pb.start();
        workerIn = new BufferedWriter(new OutputStreamWriter(worker.getOutputStream(), StandardCharsets.UTF_8));
        workerOut = new BufferedReader(new InputStreamReader(worker.getInputStream(), StandardCharsets.UTF_8));
        String pronto = lerLinhaComTimeout(workerOut, 60);
        if (pronto == null || !pronto.contains("\"pronto\"")) {
            encerrarWorkerInterno();
            throw new IOException("Worker OCR nao inicializou corretamente");
        }
        LOG.info("Worker RapidOCR iniciado (idle={}s)", idleSegundos);
    }

    private String lerLinhaComTimeout(BufferedReader reader, int segundos) throws IOException, InterruptedException {
        ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "rapidocr-read");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<String> futuro = exec.submit(reader::readLine);
            return futuro.get(segundos, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            encerrarWorkerInterno();
            throw new IllegalArgumentException("Leitura da foto demorou demais");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException("Erro ao ler saida do worker OCR", e.getCause());
        } finally {
            exec.shutdownNow();
        }
    }

    LeituraEspacial parseResposta(String jsonStr) throws IOException {
        JsonNode raiz = json.readTree(jsonStr);
        if (!raiz.path("ok").asBoolean(false)) {
            throw new IllegalArgumentException("Falha na leitura da foto: " + raiz.path("erro").asText("erro desconhecido"));
        }
        int largura = raiz.path("largura").asInt(0);
        int altura = raiz.path("altura").asInt(0);
        List<CaixaTexto> caixas = new ArrayList<>();
        for (JsonNode c : raiz.path("caixas")) {
            String texto = c.path("texto").asText("").trim();
            if (texto.isEmpty()) continue;
            int y = c.path("y").asInt();
            int h = c.path("h").asInt(1);
            int padraoY = y + h / 2;
            caixas.add(new CaixaTexto(c.path("x").asInt(), y, c.path("w").asInt(1), h,
                    texto, c.path("confianca").asDouble(0.0),
                    c.path("yEsq").asInt(padraoY), c.path("yDir").asInt(padraoY)));
        }
        List<CodigoBarras> barcodes = new ArrayList<>();
        for (JsonNode b : raiz.path("codigosBarras")) {
            String texto = b.path("texto").asText("").trim();
            if (texto.isEmpty()) continue;
            barcodes.add(new CodigoBarras(b.path("x").asInt(), b.path("y").asInt(), b.path("w").asInt(1),
                    b.path("h").asInt(1), texto, b.path("formato").asText("")));
        }
        return new LeituraEspacial(largura, altura, caixas, barcodes);
    }

    @PreDestroy
    public void encerrar() {
        synchronized (lockWorker) {
            encerrarWorkerInterno();
        }
    }

    private void encerrarWorkerInterno() {
        if (workerIn != null) {
            try {
                workerIn.write("{\"comando\":\"sair\"}\n");
                workerIn.flush();
                workerIn.close();
            } catch (IOException ignorado) { }
        }
        if (workerOut != null) {
            try { workerOut.close(); } catch (IOException ignorado) { }
        }
        if (worker != null) {
            try {
                if (!worker.waitFor(2, TimeUnit.SECONDS)) worker.destroyForcibly();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                worker.destroyForcibly();
            }
        }
        worker = null;
        workerIn = null;
        workerOut = null;
    }
}
