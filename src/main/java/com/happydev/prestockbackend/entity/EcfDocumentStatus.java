package com.happydev.prestockbackend.entity;

/** Estado de un comprobante electrónico en su camino hacia la DGII. */
public enum EcfDocumentStatus {
    /** Esperando su envío al proveedor (o un reintento). */
    PENDING,
    /** Tomado por el despachador; si el proceso se cae aquí, vuelve a PENDING al arrancar. */
    SENDING,
    /** El proveedor lo firmó (ya hay código de seguridad y QR); falta la respuesta de la DGII. */
    SIGNED,
    /** La DGII lo aceptó. */
    ACCEPTED,
    /** La DGII lo aceptó con observaciones. */
    ACCEPTED_CONDITIONAL,
    /** La DGII lo rechazó: hay que corregir y emitir otro comprobante. */
    REJECTED,
    /** El proveedor no lo aceptó (datos inválidos) o se agotaron los reintentos. */
    FAILED,
    /** Modo simulación: se armó el comprobante pero no se envió. */
    SIMULATED;

    /** Ya no cambia: no se vuelve a enviar ni a consultar. */
    public boolean isFinal() {
        return this == ACCEPTED || this == ACCEPTED_CONDITIONAL || this == REJECTED || this == FAILED
                || this == SIMULATED;
    }
}
