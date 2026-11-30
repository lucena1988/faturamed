package br.com.faturamed.api;

import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/health")
public class HealthController {

    /** Codigo do ambiente (APP_AMBIENTE), ex.: HML. Vazio em producao: as telas nao exibem faixa. */
    private final String ambiente;

    public HealthController(@Value("${faturamed.ambiente:}") String ambiente) {
        this.ambiente = ambiente == null ? "" : ambiente.trim().toUpperCase(Locale.ROOT);
    }

    @GetMapping
    public Map<String, Object> health() {
        return Map.of(
                "status", "UP",
                "service", "faturamed",
                "ambiente", ambiente,
                "checkedAt", OffsetDateTime.now()
        );
    }
}
