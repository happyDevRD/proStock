package com.happydev.prestockbackend.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

public record UpdateServiceOrderRequest(
        Long customerId,
        String title,
        LocalDateTime appointmentDate,
        LocalDate estimatedDelivery,
        BigDecimal estimatedAmount,
        BigDecimal depositAmount,
        String deviceBrand,
        String deviceModel,
        String deviceSerial,
        String deviceCondition,
        String problemDescription,
        String internalNotes,
        Long photographerId,
        Long editorId,
        // Fin de la cita (exclusivo) y día completo. Si ambos faltan y el inicio no cambió, se conserva la duración.
        LocalDateTime appointmentEnd,
        Boolean appointmentAllDay,
        // Entrega exprés (1-2 días) solo fotografía: flag + tarifa (con ITBIS) opcional por orden.
        // null en expressDelivery = el front no envió el dato (no tocar).
        Boolean expressDelivery,
        BigDecimal expressFee
) {}
