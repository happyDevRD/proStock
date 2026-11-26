package com.happydev.prestockbackend.service;

import java.time.LocalDateTime;

/**
 * Se generó o reactivó la entrega digital de una orden.
 *
 * @param accessKey llave del enlace directo (va en el botón del WhatsApp: iridiscencia.com/entrega/{accessKey})
 * @param expiresAt hasta cuándo está disponible (cada reactivación es un aviso nuevo)
 */
public record DeliveryCreatedEvent(Long orderId, Long deliveryId, String accessKey, LocalDateTime expiresAt) {}
