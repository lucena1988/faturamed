package br.com.faturamed.conciliacao;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.*;

/**
 * Remove de um xlsx as linhas sem celulas antes de o POI carrega-lo. Quem formata a coluna inteira no Excel
 * grava mais de um milhao delas, o que esgota a memoria mesmo em um arquivo com poucas centenas de registros.
 * As linhas restantes mantem o proprio numero.
 */
final class LinhasVazias {
    private static final long LIMITE_DESCOMPACTADO = 500L * 1024 * 1024;

    private LinhasVazias() {}

    static InputStream descartar(InputStream input) throws IOException {
        byte[] original = input.readAllBytes();
        // O que nao for zip segue como veio, para o POI tratar como sempre.
        if (original.length < 2 || original[0] != 'P' || original[1] != 'K') return new ByteArrayInputStream(original);
        var destino = new ByteArrayOutputStream();
        long total = 0;
        try (var entrada = new ZipInputStream(new ByteArrayInputStream(original));
                var saida = new ZipOutputStream(destino)) {
            for (ZipEntry item = entrada.getNextEntry(); item != null; item = entrada.getNextEntry()) {
                saida.putNextEntry(new ZipEntry(item.getName()));
                boolean aba = item.getName().startsWith("xl/worksheets/") && item.getName().endsWith(".xml");
                var lida = new FilterInputStream(entrada) {
                    long bytes;
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len);
                        if (n > 0) bytes += n;
                        return n;
                    }
                };
                var buffer = new BufferedInputStream(lida);
                var gravacao = new BufferedOutputStream(saida);
                if (aba) filtrar(buffer, gravacao, LIMITE_DESCOMPACTADO - total);
                else copiar(buffer, gravacao, LIMITE_DESCOMPACTADO - total);
                gravacao.flush();
                total += lida.bytes;
                saida.closeEntry();
            }
        }
        return new ByteArrayInputStream(destino.toByteArray());
    }

    private static void copiar(InputStream entrada, OutputStream saida, long restante) throws IOException {
        var bloco = new byte[8192];
        for (int n = entrada.read(bloco); n >= 0; n = entrada.read(bloco)) {
            if ((restante -= n) < 0) throw grande();
            saida.write(bloco, 0, n);
        }
    }

    /** Copia o XML da aba, omitindo apenas elementos {@code <row .../>} numerados e sem conteudo. */
    private static void filtrar(InputStream entrada, OutputStream saida, long restante) throws IOException {
        var tag = new ByteArrayOutputStream();
        boolean dentro = false;
        for (int c = entrada.read(); c >= 0; c = entrada.read()) {
            if (--restante < 0) throw grande();
            if (c == '<') {
                tag.writeTo(saida);
                tag.reset();
                dentro = true;
            }
            if (!dentro) {
                saida.write(c);
                continue;
            }
            tag.write(c);
            if (c == '>') {
                String texto = tag.toString(StandardCharsets.ISO_8859_1);
                if (!(texto.startsWith("<row ") && texto.endsWith("/>") && texto.contains(" r=\""))) tag.writeTo(saida);
                tag.reset();
                dentro = false;
            }
        }
        tag.writeTo(saida);
    }

    private static IllegalArgumentException grande() {
        return new IllegalArgumentException("Planilha grande demais depois de descompactada");
    }
}
