package com.happydev.prestockbackend.controller;

import com.happydev.prestockbackend.ecf.EcfOutbox;
import com.happydev.prestockbackend.ecf.EcfProperties;
import com.happydev.prestockbackend.entity.EcfDocument;
import com.happydev.prestockbackend.entity.EcfDocumentStatus;
import com.happydev.prestockbackend.repository.EcfDocumentRepository;
import com.happydev.prestockbackend.security.Authz;
import com.happydev.prestockbackend.service.FeatureConfigService;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Estado de la facturación electrónica: configuración, comprobantes por venta y bandeja con reenvío. */
@RestController
public class EcfController {

    public record DocumentView(Long id, Long saleId, Long creditNoteId, String tipoEcf, String encf,
                               String environment, String status, String statusDetail, String providerStatus,
                               String securityCode, String qrUrl, LocalDateTime signedAt, int attempts,
                               Instant createdAt, Instant updatedAt) {
        static DocumentView of(EcfDocument d) {
            return new DocumentView(d.getId(), d.getSale() == null ? null : d.getSale().getId(),
                    d.getCreditNote() == null ? null : d.getCreditNote().getId(), d.getTipoEcf(), d.getEncf(),
                    d.getEnvironment(), d.getStatus().name(), d.getStatusDetail(), d.getProviderStatus(),
                    d.getSecurityCode(), d.getQrUrl(), d.getSignedAt(), d.getAttempts(), d.getCreatedAt(),
                    d.getUpdatedAt());
        }
    }

    /** Lo que la pantalla necesita para explicar en qué modo está la facturación electrónica. */
    public record StatusView(boolean moduleEnabled, String mode, String environment, boolean production,
                             boolean configured, boolean validateOnly, Map<String, Long> counts) {}

    private final EcfDocumentRepository repository;
    private final EcfOutbox outbox;
    private final EcfProperties props;
    private final FeatureConfigService features;

    public EcfController(EcfDocumentRepository repository, EcfOutbox outbox, EcfProperties props,
                         FeatureConfigService features) {
        this.repository = repository;
        this.outbox = outbox;
        this.props = props;
        this.features = features;
    }

    @GetMapping("/api/ecf/status")
    @PreAuthorize(Authz.ECF_READ)
    public StatusView status() {
        Map<String, Long> counts = new java.util.LinkedHashMap<>();
        Map<EcfDocumentStatus, Long> byStatus = new EnumMap<>(EcfDocumentStatus.class);
        for (EcfDocumentStatus s : EcfDocumentStatus.values()) {
            byStatus.put(s, repository.countByStatusIn(List.of(s)));
        }
        byStatus.forEach((k, v) -> counts.put(k.name(), v));
        return new StatusView(features.isEnabled(EcfOutbox.MODULE), props.getMode().name(), props.getEnvironment(),
                props.isProduction(), props.isConfigured(), props.isValidateOnly(), counts);
    }

    /** Bandeja: todos o solo los estados pedidos ({@code ?status=FAILED,REJECTED}). */
    @GetMapping("/api/ecf/documents")
    @PreAuthorize(Authz.ECF_READ)
    @Transactional(readOnly = true)
    public List<DocumentView> documents(@RequestParam(required = false) String status,
                                        @RequestParam(defaultValue = "100") int limit) {
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 500)));
        if (status == null || status.isBlank()) {
            return repository.findAllByOrderByIdDesc(page).map(DocumentView::of).getContent();
        }
        List<EcfDocumentStatus> statuses = Arrays.stream(status.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).map(EcfDocumentStatus::valueOf).toList();
        return repository.findByStatusInOrderByIdDesc(statuses, page).map(DocumentView::of).getContent();
    }

    @GetMapping("/api/sales/{id}/ecf")
    @PreAuthorize(Authz.ECF_READ)
    @Transactional(readOnly = true)
    public ResponseEntity<DocumentView> forSale(@PathVariable Long id) {
        return repository.findFirstBySaleIdOrderByIdDesc(id).map(DocumentView::of)
                .map(ResponseEntity::ok).orElse(ResponseEntity.noContent().build());
    }

    @GetMapping("/api/credit-notes/{id}/ecf")
    @PreAuthorize(Authz.ECF_READ)
    @Transactional(readOnly = true)
    public ResponseEntity<DocumentView> forCreditNote(@PathVariable Long id) {
        return repository.findFirstByCreditNoteIdOrderByIdDesc(id).map(DocumentView::of)
                .map(ResponseEntity::ok).orElse(ResponseEntity.noContent().build());
    }

    /** Arma de nuevo y reenvía un comprobante que el proveedor no aceptó (p. ej. tras corregir el RNC). */
    @PostMapping("/api/ecf/documents/{id}/retry")
    @PreAuthorize(Authz.ECF_MANAGE)
    public DocumentView retry(@PathVariable Long id) {
        EcfDocument doc = outbox.retry(id);
        return repository.findById(doc.getId()).map(DocumentView::of).orElse(DocumentView.of(doc));
    }
}
