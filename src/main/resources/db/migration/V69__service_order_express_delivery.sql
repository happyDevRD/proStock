-- Entrega exprés (1-2 días) con tarifa (solo fotografía).
-- El plazo "1-2 días" es informativo (texto/badge/aviso). La TARIFA NO va aquí como monto:
-- se cobra como una LÍNEA de la orden (service_order_items, producto de sistema SYS-EXPRES-OS)
-- para entrar en factura/e-CF con su ITBIS por la cañería normal de cobros. Esta columna solo
-- marca la orden como exprés (flag). La tarifa por defecto se configura por empresa.
--
-- NOTA DE NUMERACIÓN: e-CF/MSeller también planea tomar V68; aquí usamos V69 porque V68 queda
-- reservada por la rama de reabrir-selección. Resolver la colisión de versiones al fusionar.

ALTER TABLE service_orders
    ADD COLUMN IF NOT EXISTS express_delivery BOOLEAN NOT NULL DEFAULT FALSE;

-- Tarifa exprés por defecto (con ITBIS incluido, en la moneda local). El estudio la puede
-- sobreescribir por orden al marcar exprés.
ALTER TABLE company_config
    ADD COLUMN IF NOT EXISTS express_delivery_fee NUMERIC(18,2) NOT NULL DEFAULT 0;
