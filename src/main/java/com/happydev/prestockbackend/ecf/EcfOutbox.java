package com.happydev.prestockbackend.ecf;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.happydev.prestockbackend.entity.CompanyConfig;
import com.happydev.prestockbackend.entity.CreditNote;
import com.happydev.prestockbackend.entity.EcfDocument;
import com.happydev.prestockbackend.entity.EcfDocumentStatus;
import com.happydev.prestockbackend.entity.NcfSequence;
import com.happydev.prestockbackend.entity.Sale;
import com.happydev.prestockbackend.repository.CompanyConfigRepository;
import com.happydev.prestockbackend.repository.CreditNoteRepository;
import com.happydev.prestockbackend.repository.EcfDocumentRepository;
import com.happydev.prestockbackend.repository.NcfSequenceRepository;
import com.happydev.prestockbackend.repository.SaleRepository;
import com.happydev.prestockbackend.service.FeatureConfigService;
import com.happydev.prestockbackend.service.InvoiceQrService;
import com.happydev.prestockbackend.service.StudioNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * Bandeja de salida de los comprobantes electrónicos. Al completarse una venta con e-NCF (o una
 * nota de crédito E34) el comprobante se guarda en la misma transacción y, apenas se confirma,
 * se envía al proveedor; si el proveedor o internet fallan, el despachador lo reintenta. Así la
 * venta nunca se bloquea esperando a la DGII. Después se consulta el estado hasta que la DGII
 * lo acepta o lo rechaza.
 */
@Service
public class EcfOutbox {

    private static final Logger log = LoggerFactory.getLogger(EcfOutbox.class);
    public static final String MODULE = "module.ecf";
    static final int MAX_ATTEMPTS = 8;
    /** Después de tantas consultas sin respuesta final se sigue, pero cada hora. */
    static final int FAST_POLLS = 40;
    private static final int BATCH = 20;
    private static final DateTimeFormatter SIGNED_DATE = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss");

    private final EcfDocumentRepository repository;
    private final SaleRepository saleRepository;
    private final CreditNoteRepository creditNoteRepository;
    private final NcfSequenceRepository sequenceRepository;
    private final CompanyConfigRepository companyRepository;
    private final EcfDocumentBuilder builder;
    private final MSellerClient client;
    private final EcfProperties props;
    private final FeatureConfigService features;
    private final InvoiceQrService qrService;
    private final StudioNotifier notifier;
    private final ObjectMapper mapper;
    private final TransactionTemplate txNew;
    private final Clock clock;

    public EcfOutbox(EcfDocumentRepository repository, SaleRepository saleRepository,
                     CreditNoteRepository creditNoteRepository, NcfSequenceRepository sequenceRepository,
                     CompanyConfigRepository companyRepository, EcfDocumentBuilder builder, MSellerClient client,
                     EcfProperties props, FeatureConfigService features, InvoiceQrService qrService,
                     StudioNotifier notifier, ObjectMapper mapper, PlatformTransactionManager txManager) {
        this.repository = repository;
        this.saleRepository = saleRepository;
        this.creditNoteRepository = creditNoteRepository;
        this.sequenceRepository = sequenceRepository;
        this.companyRepository = companyRepository;
        this.builder = builder;
        this.client = client;
        this.props = props;
        this.features = features;
        this.qrService = qrService;
        this.notifier = notifier;
        this.mapper = mapper;
        this.txNew = new TransactionTemplate(txManager);
        this.txNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = Clock.systemUTC();
    }

    /** ¿Los comprobantes con prefijo E se envían al proveedor? */
    public boolean isActive() {
        return props.getMode() != EcfProperties.Mode.OFF && features.isEnabled(MODULE);
    }

    /** La nota de crédito anula la factura completa (código de modificación 1) si no le queda monto. */
    public static boolean voidsWholeInvoice(Sale sale) {
        return sale.getMontoTotal() == null || sale.getMontoTotal().signum() == 0;
    }

    /**
     * El código de seguridad y el QR los da el proveedor al firmar: en envío real no se calculan
     * en ProStock (uno inventado en la factura impresa no coincidiría con el de la DGII).
     */
    public boolean signsRemotely(@Nullable String ncf) {
        return handles(ncf) && props.getMode() == EcfProperties.Mode.LIVE && !props.isValidateOnly();
    }

    /** ¿Este NCF es electrónico y el módulo está encendido? */
    public boolean handles(@Nullable String ncf) {
        return ncf != null && ncf.startsWith("E") && isActive();
    }

    /**
     * Registra el e-CF de una venta recién completada (dentro de su transacción) y programa el
     * envío para cuando se confirme. Si faltan datos obligatorios (RNC del cliente en un 31, RNC
     * de la empresa), falla la venta: es mejor corregirlo en caja que emitir un comprobante inválido.
     */
    public void registerSale(Sale sale, @Nullable String actor) {
        if (!handles(sale.getNcf())) return;
        LocalDate expiry = sequenceRepository.findByTipoComprobante(sale.getTipoComprobante())
                .map(NcfSequence::getFechaVencimiento).orElse(null);
        ObjectNode payload = builder.forSale(sale, company(), expiry);
        EcfDocument doc = newDocument(sale.getNcf(), payload, actor);
        doc.setSale(sale);
        sendAfterCommit(repository.save(doc).getId());
    }

    /** Igual que {@link #registerSale}, para la nota de crédito electrónica (E34). */
    public void registerCreditNote(CreditNote note, boolean total, @Nullable String actor) {
        if (!handles(note.getNcf())) return;
        ObjectNode payload = builder.forCreditNote(note, company(), total);
        EcfDocument doc = newDocument(note.getNcf(), payload, actor);
        doc.setCreditNote(note);
        sendAfterCommit(repository.save(doc).getId());
    }

    /**
     * Vuelve a enviar un comprobante que el proveedor no aceptó, armándolo de nuevo con los
     * datos actuales (por ejemplo, después de corregir el RNC). Uno rechazado por la DGII no se
     * reenvía: su e-NCF ya se consumió y hay que emitir otro comprobante.
     */
    public EcfDocument retry(Long id) {
        EcfDocument doc = txNew.execute(s -> {
            EcfDocument d = repository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("No existe el comprobante " + id));
            if (d.getStatus() != EcfDocumentStatus.FAILED && d.getStatus() != EcfDocumentStatus.PENDING) {
                throw new IllegalStateException("Solo se reenvían comprobantes fallidos o pendientes");
            }
            d.setPayload(toJson(rebuild(d)));
            d.setStatus(EcfDocumentStatus.PENDING);
            d.setAttempts(0);
            d.setNextAttemptAt(null);
            d.setStatusDetail(null);
            return repository.save(d);
        });
        send(doc.getId());
        return repository.findById(id).orElse(doc);
    }

    /** Lo que quedó a medio enviar cuando se apagó el servidor vuelve a la cola. */
    @EventListener(ApplicationReadyEvent.class)
    public void requeueInterrupted() {
        Integer count = txNew.execute(s -> repository.requeueInterrupted());
        if (count != null && count > 0) log.info("e-CF: {} comprobante(s) interrumpidos vuelven a la cola", count);
    }

    @Scheduled(fixedDelayString = "${app.ecf.dispatch-every-ms:15000}", initialDelay = 30000)
    public void dispatch() {
        if (props.getMode() == EcfProperties.Mode.OFF) return;
        for (EcfDocument doc : repository.findDue(Instant.now(clock), PageRequest.of(0, BATCH))) {
            send(doc.getId());
        }
    }

    @Scheduled(fixedDelayString = "${app.ecf.poll-every-ms:5000}", initialDelay = 40000)
    public void poll() {
        if (props.getMode() != EcfProperties.Mode.LIVE) return;
        for (EcfDocument doc : repository.findToPoll(Instant.now(clock), PageRequest.of(0, BATCH))) {
            refresh(doc.getId());
        }
    }

    /** Envía un comprobante pendiente y guarda el resultado. */
    void send(Long id) {
        EcfDocument doc = txNew.execute(s -> {
            EcfDocument d = repository.findById(id).orElse(null);
            if (d == null || d.getStatus() != EcfDocumentStatus.PENDING) return null;
            d.setStatus(EcfDocumentStatus.SENDING);
            d.setAttempts(d.getAttempts() + 1);
            return repository.save(d);
        });
        if (doc == null) return;

        Instant now = Instant.now(clock);
        if (props.getMode() == EcfProperties.Mode.SIMULATE) {
            doc.setStatus(EcfDocumentStatus.SIMULATED);
            doc.setStatusDetail("Modo simulación: no se envió al proveedor");
            log.info("e-CF (simulado) {}: {}", doc.getEncf(), doc.getPayload());
            save(doc);
            return;
        }

        MSellerClient.SendResult result;
        try {
            result = client.send((ObjectNode) mapper.readTree(doc.getPayload()), props.isValidateOnly());
        } catch (JsonProcessingException e) {
            result = new MSellerClient.SendResult(null, false, "JSON inválido: " + e.getOriginalMessage(), false);
        }

        if (result.signed() != null) {
            MSellerClient.Signed signed = result.signed();
            doc.setStatus(EcfDocumentStatus.SIGNED);
            doc.setStatusDetail(null);
            doc.setSecurityCode(signed.securityCode());
            doc.setQrUrl(signed.qrUrl());
            doc.setTrackId(signed.trackId());
            doc.setSignedAt(parseSignedDate(signed.signedDate()));
            doc.setNextPollAt(now.plusSeconds(4));
            save(doc);
            applySignature(doc);
        } else if (result.valid()) {
            doc.setStatus(EcfDocumentStatus.SIMULATED);
            doc.setStatusDetail("Validado por el proveedor sin enviarlo a la DGII (ECF_VALIDATE_ONLY)");
            save(doc);
        } else if (result.retryable() && doc.getAttempts() < MAX_ATTEMPTS) {
            doc.setStatus(EcfDocumentStatus.PENDING);
            doc.setNextAttemptAt(now.plus(backoff(doc.getAttempts())));
            doc.setStatusDetail(truncate("Reintento " + doc.getAttempts() + ": " + result.error()));
            save(doc);
        } else {
            doc.setStatus(EcfDocumentStatus.FAILED);
            doc.setStatusDetail(truncate(result.error()));
            save(doc);
            alert(doc, "no se pudo enviar al proveedor");
        }
    }

    /** Consulta la respuesta de la DGII de un comprobante firmado. */
    void refresh(Long id) {
        EcfDocument doc = repository.findById(id).orElse(null);
        if (doc == null || doc.getStatus() != EcfDocumentStatus.SIGNED) return;
        MSellerClient.Status status = client.query(doc.getEncf());
        doc.setPolls(doc.getPolls() + 1);
        doc.setNextPollAt(Instant.now(clock).plus(pollDelay(doc.getPolls())));
        if (status != null) {
            doc.setProviderStatus(truncate(status.status(), 40));
            String messages = String.join(" · ", status.dgiiMessages());
            switch (status.status()) {
                case "Aceptado" -> doc.setStatus(EcfDocumentStatus.ACCEPTED);
                case "Aceptado Condicional" -> {
                    doc.setStatus(EcfDocumentStatus.ACCEPTED_CONDITIONAL);
                    doc.setStatusDetail(truncate(messages));
                }
                case "Rechazado" -> {
                    doc.setStatus(EcfDocumentStatus.REJECTED);
                    doc.setStatusDetail(truncate(messages.isBlank() ? "Rechazado por la DGII" : messages));
                }
                case "Error" -> doc.setStatusDetail(truncate("El proveedor no pudo enviarlo a la DGII; lo reintenta"
                        + (messages.isBlank() ? "" : ": " + messages)));
                default -> { /* En Cola, Enviado a la DGII, En Proceso, No encontrado: se sigue consultando */ }
            }
        }
        save(doc);
        if (doc.getStatus() == EcfDocumentStatus.REJECTED) alert(doc, "la DGII lo rechazó");
    }

    /** 1, 2, 4, 8, 16, 32 minutos, y luego cada hora. */
    static Duration backoff(int attempts) {
        return Duration.ofMinutes(Math.min(60, 1L << Math.min(attempts - 1, 6)));
    }

    /** Ritmo que recomienda el proveedor: a los segundos, 30 s, 2 min, luego cada 15 min y al final cada hora. */
    static Duration pollDelay(int polls) {
        if (polls <= 1) return Duration.ofSeconds(30);
        if (polls == 2) return Duration.ofMinutes(2);
        if (polls < FAST_POLLS) return Duration.ofMinutes(15);
        return Duration.ofHours(1);
    }

    /** Copia el código de seguridad, la fecha de firma y el QR a la venta o nota para su factura impresa. */
    private void applySignature(EcfDocument doc) {
        String qrBase64 = doc.getQrUrl() == null ? null : qrService.generateBase64Qr(doc.getQrUrl());
        LocalDateTime signedAt = doc.getSignedAt() != null ? doc.getSignedAt() : LocalDateTime.now();
        txNew.executeWithoutResult(s -> {
            if (doc.getSale() != null) {
                repository.updateSaleSignature(doc.getSale().getId(), doc.getSecurityCode(), doc.getQrUrl(),
                        qrBase64, signedAt);
            } else if (doc.getCreditNote() != null) {
                repository.updateCreditNoteSignature(doc.getCreditNote().getId(), doc.getSecurityCode(),
                        doc.getQrUrl(), signedAt);
            }
        });
    }

    private ObjectNode rebuild(EcfDocument doc) {
        if (doc.getSale() != null) {
            Sale sale = saleRepository.findById(doc.getSale().getId())
                    .orElseThrow(() -> new IllegalStateException("No existe la venta del comprobante"));
            LocalDate expiry = sequenceRepository.findByTipoComprobante(sale.getTipoComprobante())
                    .map(NcfSequence::getFechaVencimiento).orElse(null);
            return builder.forSale(sale, company(), expiry);
        }
        CreditNote note = creditNoteRepository.findById(doc.getCreditNote().getId())
                .orElseThrow(() -> new IllegalStateException("No existe la nota de crédito del comprobante"));
        return builder.forCreditNote(note, company(), voidsWholeInvoice(note.getSale()));
    }

    private EcfDocument newDocument(String encf, ObjectNode payload, @Nullable String actor) {
        EcfDocument doc = new EcfDocument();
        doc.setTipoEcf(EcfDocumentBuilder.tipoOf(encf));
        doc.setEncf(encf);
        doc.setEnvironment(props.getEnvironment());
        doc.setPayload(toJson(payload));
        doc.setStatus(EcfDocumentStatus.PENDING);
        doc.setCreatedBy(actor);
        doc.setCreatedAt(Instant.now(clock));
        return doc;
    }

    /** Envío inmediato al confirmarse la venta; si falla, queda en la cola para el despachador. */
    private void sendAfterCommit(Long id) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    send(id);
                } catch (RuntimeException e) {
                    log.warn("e-CF {}: el envío inmediato falló, lo reintenta el despachador: {}", id, e.getMessage());
                }
            }
        });
    }

    private void alert(EcfDocument doc, String what) {
        log.warn("e-CF {} {}: {}", doc.getEncf(), what, doc.getStatusDetail());
        try {
            notifier.send("⚠️ Factura electrónica " + doc.getEncf() + ": " + what + ".\n" + doc.getStatusDetail());
        } catch (RuntimeException e) {
            log.warn("No se pudo avisar al estudio: {}", e.getMessage());
        }
    }

    private void save(EcfDocument doc) {
        txNew.executeWithoutResult(s -> repository.save(doc));
    }

    private CompanyConfig company() {
        return companyRepository.findFirstByOrderByIdAsc()
                .orElseThrow(() -> new IllegalStateException("Configure los datos de la empresa antes de emitir e-CF"));
    }

    @Nullable
    static LocalDateTime parseSignedDate(@Nullable String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDateTime.parse(value.trim(), SIGNED_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private String toJson(ObjectNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("No se pudo armar el e-CF", e);
        }
    }

    private static String truncate(@Nullable String text) {
        if (text == null) return null;
        return text.length() > 1000 ? text.substring(0, 999) + "…" : text;
    }

    private static String truncate(@Nullable String text, int max) {
        if (text == null) return null;
        return text.length() > max ? text.substring(0, max) : text;
    }

    /** Comprobantes que necesitan atención o todavía no tienen respuesta final de la DGII. */
    public long openCount() {
        return repository.countByStatusIn(List.of(EcfDocumentStatus.PENDING, EcfDocumentStatus.SENDING,
                EcfDocumentStatus.SIGNED, EcfDocumentStatus.FAILED, EcfDocumentStatus.REJECTED));
    }
}
