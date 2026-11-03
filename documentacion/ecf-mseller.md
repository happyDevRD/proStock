# Facturación electrónica (e-CF) vía MSeller

Ley 32-23: los micro y pequeños contribuyentes deben emitir e-CF desde el **15-nov-2026**
(prórroga del aviso DGII de mayo 2026). ProStock no se certifica como emisor propio: integra
un **proveedor certificado (PSFE)**, MSeller ECF (`ecf.mseller.app`), que convierte nuestro
JSON en el XML de la DGII, lo firma con el certificado `.p12` del negocio, lo envía y lo
guarda 10 años. Documentación completa del proveedor: `https://docs.ecf.mseller.app/llms-full.txt`.

## Cómo funciona

1. Una venta (o nota de crédito) se completa con un NCF de prefijo **E** (secuencia `E` en
   Ajustes → Secuencias NCF) y el módulo `module.ecf` está encendido.
2. En la misma transacción se arma el e-CF (`EcfDocumentBuilder`) y se guarda en
   `ecf_documents` (estado `PENDING`). Si faltan datos obligatorios (RNC del cliente en un 31
   o en un 32 de RD$250,000 o más, RNC de la empresa) la venta **no** se completa.
3. Al confirmarse la transacción se envía al proveedor (`EcfOutbox`, en la misma petición).
   La respuesta trae al instante el **código de seguridad**, la **fecha de firma** y el **QR**,
   que se copian a la venta/nota para la factura impresa. En envío real ProStock ya no inventa
   el código de seguridad.
4. Si el proveedor o internet fallan, el comprobante queda `PENDING` y el despachador
   (cada 15 s) lo reintenta: 1, 2, 4… hasta 60 min, 8 intentos. La venta nunca espera a la DGII.
5. Firmado (`SIGNED`), se consulta el estado a los ~5 s, 30 s, 2 min, luego cada 15 min y al
   final cada hora, hasta `ACCEPTED`, `ACCEPTED_CONDITIONAL` o `REJECTED`. Rechazos y fallos
   avisan al estudio por Telegram (`StudioNotifier`).

El JSON sigue el formato e-CF v1.0 de la DGII. Los totales de ProStock mandan: el gravado se
reparte por tasa y las líneas se cuadran al centavo con el descuento global prorrateado como
`DescuentoMonto` de cada línea (método del mayor resto). Un centavo de redondeo en un tipo de
monto sin líneas pasa al otro. La factura de consumo menor de RD$250,000 se envía completa; el
proveedor decide si a la DGII va el resumen (RFCE).

Nota de crédito: E34 con `InformacionReferencia` (`CodigoModificacion` 1 si anula todo, 3 si
corrige montos; `IndicadorNotaCredito` 1 pasados 30 días). Desde V60 el **descuento global se
devuelve en proporción** a lo devuelto (antes el monto fijo se repartía entre lo que quedaba
y la nota acreditaba de más y con un exento negativo).

| Estado | Significado |
| --- | --- |
| `PENDING` / `SENDING` | En cola / enviándose al proveedor |
| `SIGNED` | Firmado, con código y QR; falta la respuesta de la DGII |
| `ACCEPTED` / `ACCEPTED_CONDITIONAL` | Aceptado (con observaciones) |
| `REJECTED` | La DGII lo rechazó: el e-NCF se consumió, hay que emitir otro comprobante |
| `FAILED` | El proveedor no lo aceptó o se agotaron los reintentos: corregir y **Reenviar** |
| `SIMULATED` | Modo simulación o solo validación |

## API

- `GET /api/ecf/status` — módulo, modo, entorno, credenciales configuradas y conteo por estado.
- `GET /api/ecf/documents?status=FAILED,REJECTED&limit=100` — bandeja.
- `GET /api/sales/{id}/ecf`, `GET /api/credit-notes/{id}/ecf` — último e-CF (204 si no hay).
- `POST /api/ecf/documents/{id}/retry` — rearma con los datos actuales y reenvía (solo `FAILED`/`PENDING`).

## Configuración (variables de entorno)

| Variable | Valor |
| --- | --- |
| `ECF_MODE` | `OFF`, `SIMULATE` (por defecto) o `LIVE` |
| `ECF_ENVIRONMENT` | `TesteCF` (pruebas), `CerteCF` (certificación) o `eCF` (producción) |
| `ECF_EMAIL`, `ECF_PASSWORD` | Cuenta del negocio en MSeller (también son las credenciales del API) |
| `ECF_API_KEY` | API Key **del entorno elegido** (hay una por entorno) |
| `ECF_VALIDATE_ONLY` | `true` = solo `?validate=true` (no firma ni consume e-NCF) |

Además: encender `module.ecf` en el Centro de Módulos y cambiar las secuencias 31/32/34 a
prefijo `E` con el rango autorizado por la DGII.

## Pasos para salir a producción (Iridiscencia)

1. Certificado digital `.p12` a nombre de GRUPO J&B IRISDISCENCIA SRL (Cámara de Comercio de
   Santo Domingo). Obligatorio incluso para pruebas.
2. Cuenta en MSeller (Proveedor «ConectorIA» + subcuenta del cliente, o cuenta propia del
   negocio); subir el `.p12`; crear API Keys de TesteCF y CerteCF.
3. **TesteCF**: `ECF_MODE=LIVE ECF_ENVIRONMENT=TesteCF`, secuencias de prueba `E…0000000001`
   a `E…0000020000` con vencimiento 31-12-2028. Probar ventas reales de cada tipo y una nota.
4. **Certificación**: postulación en la OFV de la DGII, asistente CerteCF de MSeller
   (simulación, representación impresa, URLs de producción, declaración jurada).
5. **Producción**: API Key de eCF, `ECF_ENVIRONMENT=eCF`, secuencias E autorizadas.

## Pendiente

- Frontend: estado del e-CF en la factura y la venta, esperar la firma antes de imprimir,
  bandeja con reenvío, aviso de modo/entorno.
- Webhooks del proveedor (solo planes de pago); hoy se consulta.
- Anulación de secuencias no usadas (ANECF) y tipos 33/41/43/44/45.
- Revisar el formato de los NCF `B`: `SequenceServiceImpl` arma 10 dígitos para todos los
  prefijos; los `B` llevan 8 (11 caracteres).
