-- Reabrir la selección (feat/reabrir-seleccion): el estudio puede devolver una orden ya
-- confirmada a Selección para que el cliente vuelva a elegir. El cliente puede cambiar las
-- fotos o agregar más, pero NUNCA elegir menos de las ya incluidas/pagadas: ese piso se guarda
-- aquí. min_selection = cupo del paquete + adicionales ya facturados al reabrir (0 = sin piso,
-- selección normal). No se revierte ningún cobro ya hecho.
ALTER TABLE service_order_selections
    ADD COLUMN IF NOT EXISTS min_selection INTEGER NOT NULL DEFAULT 0;
