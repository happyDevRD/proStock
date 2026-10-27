package com.happydev.prestockbackend.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.Instant;
import java.time.LocalDateTime;

/**
 * Comprobante fiscal electrónico (e-CF) de una venta o de una nota de crédito. Se guarda antes
 * de enviarse al proveedor y conserva su respuesta y la de la DGII: es a la vez la bandeja de
 * salida y el registro fiscal que consulta el negocio.
 */
@Entity
@Table(name = "ecf_documents")
@Getter
@Setter
@NoArgsConstructor
public class EcfDocument {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "sale_id")
    private Sale sale;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "credit_note_id")
    private CreditNote creditNote;

    @Column(name = "tipo_ecf", nullable = false, length = 2)
    private String tipoEcf;

    @Column(nullable = false, length = 13)
    private String encf;

    @Column(nullable = false, length = 10)
    private String environment;

    /** JSON que se envía al proveedor. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 25)
    private EcfDocumentStatus status;

    @Column(name = "status_detail", length = 1000)
    private String statusDetail;

    @Column(name = "provider_status", length = 40)
    private String providerStatus;

    @Column(name = "track_id", length = 64)
    private String trackId;

    @Column(name = "security_code", length = 10)
    private String securityCode;

    @Column(name = "qr_url", length = 1000)
    private String qrUrl;

    /** Fecha y hora de la firma (hora de República Dominicana, como la devuelve el proveedor). */
    @Column(name = "signed_at")
    private LocalDateTime signedAt;

    @Column(nullable = false)
    private int attempts = 0;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(nullable = false)
    private int polls = 0;

    @Column(name = "next_poll_at")
    private Instant nextPollAt;

    @Column(name = "created_by", length = 100)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
