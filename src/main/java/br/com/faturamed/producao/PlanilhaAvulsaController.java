package br.com.faturamed.producao;

import java.text.Normalizer;
import java.time.LocalDate;
import java.util.Locale;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** Endpoint stateless para exportar planilha Excel avulsa a partir da ferramenta Gerar planilha (IA). */
@RestController
@RequestMapping("/api/producao/planilha-avulsa")
public class PlanilhaAvulsaController {
    private static final MediaType XLSX = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private final ExportadorPlanilhaAvulsa exportador;

    public PlanilhaAvulsaController(ExportadorPlanilhaAvulsa exportador) {
        this.exportador = exportador;
    }

    @PostMapping("/exportar")
    public ResponseEntity<byte[]> exportar(@RequestBody ExportadorPlanilhaAvulsa.Pedido pedido) {
        byte[] bytes = exportador.exportar(pedido);
        String base = slug(pedido.titulo() != null && !pedido.titulo().isBlank() ? pedido.titulo() : pedido.hospital());
        String nome = "producao-" + (base.isEmpty() ? LocalDate.now().toString() : base) + ".xlsx";
        return ResponseEntity.ok()
                .contentType(XLSX)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + nome + "\"")
                .body(bytes);
    }

    static String slug(String texto) {
        if (texto == null || texto.isBlank()) return "";
        String norm = Normalizer.normalize(texto.trim(), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return norm.length() > 60 ? norm.substring(0, 60) : norm;
    }
}
