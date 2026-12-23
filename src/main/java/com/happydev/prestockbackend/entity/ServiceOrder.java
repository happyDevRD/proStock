package com.happydev.prestockbackend.entity;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Entity
@Table(name = "service_orders")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class ServiceOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_number", nullable = false, unique = true, length = 20)
    private String orderNumber;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "customer_id")
    private Customer customer;

    @Enumerated(EnumType.STRING)
    @Column(name = "order_type", nullable = false, length = 20)
    private ServiceOrderType orderType;

    @Column(nullable = false, length = 200)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private ServiceOrderStatus status = ServiceOrderStatus.OPEN;

    @Column(name = "current_stage", nullable = false, length = 50)
    private String currentStage;

    @Column(name = "appointment_date")
    private LocalDateTime appointmentDate;

    /** Fin de la cita (exclusivo). Lo calcula AppointmentWindow a partir del inicio y la duración. */
    @Column(name = "appointment_end")
    private LocalDateTime appointmentEnd;

    /** La cita ocupa días completos: inicio a medianoche y fin a medianoche del día siguiente al último. */
    @Column(name = "appointment_all_day", nullable = false)
    private boolean appointmentAllDay = false;

    @Column(name = "estimated_delivery")
    private LocalDate estimatedDelivery;

    /** Entrega exprés (1-2 días): plazo informativo. La tarifa va como línea de orden (SYS-EXPRES-OS). Solo fotografía. */
    @Column(name = "express_delivery", nullable = false)
    private boolean expressDelivery = false;

    @Column(name = "estimated_amount", precision = 18, scale = 2)
    private BigDecimal estimatedAmount;

    @Column(name = "budget_approved", nullable = false)
    private boolean budgetApproved = false;

    @Column(name = "budget_approved_at")
    private LocalDateTime budgetApprovedAt;

    /** Suma de los anticipos facturados (ventas DEPOSIT vigentes); la mantiene ServiceOrderServiceImpl. */
    @Column(name = "deposit_amount", nullable = false, precision = 18, scale = 2)
    private BigDecimal depositAmount = BigDecimal.ZERO;

    /** Anticipo registrado antes de facturar anticipos (sin NCF). Cuenta para el saldo. */
    @Column(name = "legacy_deposit_amount", nullable = false, precision = 18, scale = 2)
    private BigDecimal legacyDepositAmount = BigDecimal.ZERO;

    // Repair device info
    @Column(name = "device_brand", length = 100)
    private String deviceBrand;

    @Column(name = "device_model", length = 100)
    private String deviceModel;

    @Column(name = "device_serial", length = 100)
    private String deviceSerial;

    @Column(name = "device_condition", length = 500)
    private String deviceCondition;

    @Column(name = "problem_description", columnDefinition = "TEXT")
    private String problemDescription;

    @Column(name = "internal_notes", columnDefinition = "TEXT")
    private String internalNotes;

    // Fotografía: quién hace la sesión y quién edita
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "photographer_id")
    private Employee photographer;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "editor_id")
    private Employee editor;

    /** Ruta relativa a la raíz de carpetas de trabajo; null si aún no se creó. */
    @Column(name = "work_folder", length = 500)
    private String workFolder;

    @Column(name = "created_by", length = 100)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    /** Google Calendar: última vez que el evento quedó igual que la orden (se compara con updatedAt). */
    @Column(name = "calendar_synced_at")
    private LocalDateTime calendarSyncedAt;

    /** Google Calendar: último intento fallido (para reintentar con espera). */
    @Column(name = "calendar_sync_attempt_at")
    private LocalDateTime calendarSyncAttemptAt;

    @Column(name = "calendar_sync_error", length = 500)
    private String calendarSyncError;
}
