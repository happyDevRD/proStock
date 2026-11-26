package com.happydev.prestockbackend.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** Entrega digital de los archivos de «4 Final» (fase 4). */
public final class DeliveryDtos {

    private DeliveryDtos() {}

    /**
     * Lo que ve administración en el detalle de la orden.
     *
     * @param delivery    acceso actual, o null si todavía no hay
     * @param eligible    true si se puede generar o reactivar ahora
     * @param blockedBy   por qué no se puede (saldo pendiente, sin archivos, etapa…); null si se puede
     */
    public record AdminDeliveryState(AdminDelivery delivery, boolean eligible, String blockedBy,
                                     int fileCount, long totalBytes, BigDecimal balance, int defaultDays) {}

    public record AdminDelivery(
            String url,
            /** Enlace directo (entra sin contraseña): el que se le manda al cliente */
            String accessUrl,
            String username,
            /** Contraseña en claro: SOLO al generarla o restablecerla; si no, null */
            String password,
            /** true si el cliente entra con la misma contraseña de su selección */
            boolean sameAsSelection,
            LocalDateTime createdAt,
            LocalDateTime expiresAt,
            boolean expired,
            LocalDateTime revokedAt,
            boolean locked,
            LocalDateTime lastLoginAt,
            String lastLoginMethod,
            String lastLoginDevice,
            LocalDateTime firstDownloadAt,
            LocalDateTime lastDownloadAt,
            int fileDownloads,
            int zipDownloads
    ) {}

    /** Generar o reactivar: días de vigencia desde hoy (15 por defecto). */
    public record CreateDeliveryRequest(@Min(1) @Max(90) Integer days) {}

    /** Lo que ve el cliente. Sin montos ni datos de otras órdenes. */
    public record PublicDelivery(
            String studio,
            String title,
            String customerFirstName,
            String orderNumber,
            LocalDateTime expiresAt,
            List<DeliveryFile> files,
            long totalBytes,
            /** Nombre sugerido del ZIP */
            String zipName
    ) {}

    /**
     * @param name  ruta relativa dentro de «4 Final» (con «/» si está en una subcarpeta)
     * @param kind  IMAGE (tiene miniatura), VIDEO u OTHER
     */
    public record DeliveryFile(String name, long size, String kind) {}
}
