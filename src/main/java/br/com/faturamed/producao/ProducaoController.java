package br.com.faturamed.producao;

import jakarta.validation.Valid;
import java.io.IOException;
import java.security.Principal;
import java.time.LocalDate;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/producao")
public class ProducaoController {
    private static final Set<String> TIPOS_IMAGEM = Set.of("image/jpeg", "image/png", "image/webp", "image/gif");
    private static final Set<String> TIPOS_OCR = Set.of("image/jpeg", "image/png", "image/webp", "image/gif", "application/pdf");

    private final ProducaoService service;
    @Autowired private RegistroAcesso acessos;
    @Autowired(required = false) private AprendizadoOcrService aprendizadoOcr;
    private final ExtratorEtiquetasOcr ocr;
    private final HistoricoProducao historico;

    public ProducaoController(ProducaoService service, ExtratorEtiquetasOcr ocr, HistoricoProducao historico) {
        this.service = service; this.ocr = ocr; this.historico = historico;
    }

    @GetMapping("/lotes")
    public List<ProducaoService.Resumo> listar(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate de,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate ate,
            @RequestParam(required = false) Long hospitalId, @RequestParam(required = false) Long medicoId,
            @RequestParam(required = false) Long exameId, @RequestParam(required = false) String status) {
        return service.listar(de, ate, hospitalId, medicoId, exameId, status);
    }

    @GetMapping("/lotes/{id}") public ProducaoService.Lote buscar(@PathVariable long id) {
        var lote = service.buscar(id);
        acessos.registrar("ABRIU_LOTE", "LOTE", id, lote.itens().size() + " etiqueta(s)");
        return lote;
    }

    /** O usuario pediu para ver carteirinha, guia e senha sem mascara. */
    public record Revelar(String entidade, Long id) {}
    @PostMapping("/acessos/revelar") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revelar(@RequestBody Revelar r) {
        String e = r.entidade() == null ? "" : r.entidade().toUpperCase(Locale.ROOT);
        if (!Set.of("LOTE", "FECHAMENTO").contains(e)) throw new IllegalArgumentException("Entidade invalida");
        acessos.registrar("REVELOU_DADOS", e, r.id(), "Exibiu carteirinha, guia e senha sem máscara");
    }

    @GetMapping("/acessos/{entidade}/{id}")
    public List<RegistroAcesso.Acesso> acessos(@PathVariable String entidade, @PathVariable long id) {
        String e = entidade.toUpperCase(Locale.ROOT);
        if (!Set.of("LOTE", "FECHAMENTO").contains(e)) throw new IllegalArgumentException("Entidade invalida");
        return acessos.listar(e, id);
    }

    @PostMapping("/lotes") @ResponseStatus(HttpStatus.CREATED)
    public ProducaoService.Lote criar(@Valid @RequestBody ProducaoService.Salvar dados, Principal p) { return service.salvar(null, dados, nome(p)); }
    @PutMapping("/lotes/{id}")
    public ProducaoService.Lote atualizar(@PathVariable long id, @Valid @RequestBody ProducaoService.Salvar dados, Principal p) { return service.salvar(id, dados, nome(p)); }
    @PostMapping("/lotes/{id}/status")
    public ProducaoService.Lote status(@PathVariable long id, @RequestBody Map<String, String> corpo, Principal p) { return service.alterarStatus(id, corpo.get("status"), nome(p)); }
    @DeleteMapping("/lotes/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void excluir(@PathVariable long id) { service.excluir(id); }

    @PostMapping(value = "/lotes/{id}/foto", consumes = MediaType.MULTIPART_FORM_DATA_VALUE) @ResponseStatus(HttpStatus.NO_CONTENT)
    public void enviarFoto(@PathVariable long id, @RequestParam("arquivo") MultipartFile arquivo, Principal p) throws IOException {
        service.salvarFoto(id, arquivo.getBytes(), tipoImagem(arquivo), nome(p));
    }

    @GetMapping("/lotes/{id}/foto")
    public ResponseEntity<byte[]> foto(@PathVariable long id) {
        acessos.registrar("VIU_FOTO", "LOTE", id, "Foto da folha");
        Map<String, Object> f = service.foto(id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType((String) f.get("foto_tipo"))).body((byte[]) f.get("foto"));
    }

    @GetMapping("/lotes/{id}/anexos")
    public List<ProducaoService.AnexoResumo> listarAnexos(@PathVariable long id) {
        return service.listarAnexos(id);
    }

    @PostMapping(value = "/lotes/{id}/anexos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE) @ResponseStatus(HttpStatus.CREATED)
    public ProducaoService.AnexoResumo adicionarAnexo(@PathVariable long id, @RequestParam("arquivo") MultipartFile arquivo, Principal p) throws IOException {
        String tipo = tipoDocumento(arquivo);
        return service.adicionarAnexo(id, arquivo.getOriginalFilename(), arquivo.getBytes(), tipo, nome(p));
    }

    @GetMapping("/lotes/{id}/anexos/{anexoId}")
    public ResponseEntity<byte[]> anexo(@PathVariable long id, @PathVariable long anexoId) {
        acessos.registrar("VIU_FOTO", "LOTE", id, "Anexo #" + anexoId);
        Map<String, Object> a = service.buscarAnexo(id, anexoId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType((String) a.get("tipo"))).body((byte[]) a.get("arquivo"));
    }

    @DeleteMapping("/lotes/{id}/anexos/{anexoId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void excluirAnexo(@PathVariable long id, @PathVariable long anexoId, Principal p) {
        service.excluirAnexo(id, anexoId, nome(p));
    }

    @PostMapping("/duplicidades")
    public List<ProducaoService.Duplicidade> duplicidades(@RequestBody Map<String, Object> corpo) {
        @SuppressWarnings("unchecked") List<String> atendimentos = (List<String>) corpo.getOrDefault("atendimentos", List.of());
        Object lote = corpo.get("loteId");
        return service.duplicidades(atendimentos, lote == null ? null : Long.valueOf(lote.toString()));
    }

    @GetMapping("/exames") public List<ProducaoService.Exame> exames() { return service.exames(); }
    @PostMapping("/exames") @ResponseStatus(HttpStatus.CREATED)
    public ProducaoService.Exame criarExame(@RequestBody Map<String, String> corpo) { return service.criarExame(corpo.get("nome")); }

    @GetMapping("/historico/{entidade}/{id}")
    public List<HistoricoProducao.Evento> historico(@PathVariable String entidade, @PathVariable long id) {
        String e = entidade.toUpperCase(Locale.ROOT);
        if (!Set.of("LOTE", "FECHAMENTO").contains(e)) throw new IllegalArgumentException("Historico invalido");
        return historico.listar(e, id);
    }

    @GetMapping("/ocr/status")
    public Map<String, Object> ocrStatus() {
        return Map.of("disponivel", ocr.disponivel(), "motor", ocr.motor(), "aceitaPdf", true);
    }

    /** Compatibilidade: recebe 1 arquivo (imagem ou PDF) e opcionalmente o hospitalId para aplicar o dicionario aprendido. */
    public ExtratorEtiquetasOcr.Resultado extrair(MultipartFile arquivo) throws IOException {
        return extrair(arquivo, null);
    }

    @PostMapping(value = "/ocr", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ExtratorEtiquetasOcr.Resultado extrair(@RequestParam("arquivo") MultipartFile arquivo,
            @RequestParam(value = "hospitalId", required = false) Long hospitalId) throws IOException {
        String tipo = tipoDocumento(arquivo);
        return hospitalId == null ? ocr.extrair(arquivo.getBytes(), tipo) : ocr.extrair(arquivo.getBytes(), tipo, hospitalId);
    }

    @PostMapping("/ocr/feedback") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void registrarFeedbackOcr(@RequestBody AprendizadoOcrService.FeedbackOcr feedback) {
        if (aprendizadoOcr != null) aprendizadoOcr.registrarFeedback(feedback);
    }

    @GetMapping("/ocr/metricas")
    public AprendizadoOcrService.ResumoMetricas metricasOcr(@RequestParam(required = false) Long hospitalId) {
        if (aprendizadoOcr == null) return new AprendizadoOcrService.ResumoMetricas(0, 0, 0, 0.0, 0);
        return aprendizadoOcr.resumoMetricas(hospitalId);
    }

    private static String tipoImagem(MultipartFile arquivo) {
        String tipo = arquivo.getContentType() == null ? "" : arquivo.getContentType().toLowerCase(Locale.ROOT);
        if (arquivo.isEmpty() || !TIPOS_IMAGEM.contains(tipo)) throw new IllegalArgumentException("Envie uma foto JPG, PNG ou WEBP");
        return tipo;
    }

    private static String tipoDocumento(MultipartFile arquivo) {
        String tipo = arquivo.getContentType() == null ? "" : arquivo.getContentType().toLowerCase(Locale.ROOT);
        if (tipo.isEmpty() && arquivo.getOriginalFilename() != null && arquivo.getOriginalFilename().toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            tipo = "application/pdf";
        }
        if (arquivo.isEmpty() || !TIPOS_OCR.contains(tipo)) {
            throw new IllegalArgumentException("Envie uma foto JPG, PNG, WEBP ou um arquivo PDF");
        }
        return tipo;
    }

    private static String nome(Principal p) { return p == null ? null : p.getName(); }
}
