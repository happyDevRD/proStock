package com.happydev.prestockbackend.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Acceso del cliente a la entrega digital de una orden (fase 4): ve y descarga los archivos
 * de «4 Final». Se crea cuando la orden está Lista y sin saldo; vence y se puede reactivar.
 */
@Entity
@Table(name = "service_order_deliveries")
@Getter
@Setter
@NoArgsConstructor
public class ServiceOrderDelivery {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "service_order_id", nullable = false, unique = true)
    private ServiceOrder serviceOrder;

    /** Token interno: firma el enlace directo y las sesiones; cambia al regenerar la contraseña. */
    @Column(nullable = false, unique = true, length = 64)
    private String token;

    /** Usuario del portal; el mismo de la selección cuando la orden la tuvo. */
    @Column(nullable = false, unique = true, length = 60)
    private String username;

    @Column(name = "password_hash", nullable = false, length = 100)
    private String passwordHash;

    @Column(name = "failed_attempts", nullable = false)
    private int failedAttempts;

    @Column(name = "locked_until")
    private LocalDateTime lockedUntil;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    /** El estudio la desactivó a mano (la automatización no la vuelve a crear). */
    @Column(name = "revoked_at")
    private LocalDateTime revokedAt;

    @Column(name = "last_login_at")
    private LocalDateTime lastLoginAt;

    @Column(name = "last_login_method", length = 20)
    private String lastLoginMethod;

    @Column(name = "last_login_device", length = 80)
    private String lastLoginDevice;

    @Column(name = "first_download_at")
    private LocalDateTime firstDownloadAt;

    @Column(name = "last_download_at")
    private LocalDateTime lastDownloadAt;

    @Column(name = "file_downloads", nullable = false)
    private int fileDownloads;

    @Column(name = "zip_downloads", nullable = false)
    private int zipDownloads;

    @Column(name = "created_by", length = 100)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
