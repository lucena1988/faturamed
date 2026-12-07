package br.com.faturamed.seguranca;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class PoliticaConteudoTest {
    @Test void semVideoMantemPoliticaRestrita() {
        String csp = SegurancaConfig.politicaConteudo("");
        assertTrue(csp.contains("script-src 'self';"));
        assertTrue(csp.contains("img-src 'self' data: blob:;"));
        assertTrue(csp.contains("frame-src 'self' blob:;"));
        assertTrue(csp.contains("object-src 'self' blob:;"));
        assertTrue(csp.contains("frame-ancestors 'self';"));
        assertFalse(csp.contains("https://"));
    }

    @Test void comVideoLiberaSoOServidorJitsi() {
        String csp = SegurancaConfig.politicaConteudo("https://video.empresa.com.br");
        assertTrue(csp.contains("script-src 'self' https://video.empresa.com.br;"));
        assertTrue(csp.contains("frame-src 'self' blob: https://video.empresa.com.br;"));
        assertTrue(csp.contains("frame-ancestors 'self';"));
    }
}
