package com.happydev.prestockbackend.ecf;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.happydev.prestockbackend.entity.CompanyConfig;
import com.happydev.prestockbackend.entity.CreditNote;
import com.happydev.prestockbackend.entity.CreditNoteItem;
import com.happydev.prestockbackend.entity.Customer;
import com.happydev.prestockbackend.entity.IndicadorFacturacion;
import com.happydev.prestockbackend.entity.Product;
import com.happydev.prestockbackend.entity.Sale;
import com.happydev.prestockbackend.entity.SaleItem;
import com.happydev.prestockbackend.entity.TipoBienServicio;
import com.happydev.prestockbackend.util.DgiiTaxUtils;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Convierte una venta o una nota de crédito en el JSON del e-CF (mismos nombres y estructura
 * que el XML de la DGII, formato e-CF v1.0). Los totales de ProStock mandan: las líneas se
 * reparten para que su suma cuadre al centavo con ellos (descuento global prorrateado como
 * descuento de cada línea), que es lo que la DGII valida.
 */
@Component
public class EcfDocumentBuilder {

    static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    /** Desde este monto la factura de consumo exige identificar al comprador. */
    static final BigDecimal CONSUMO_IDENTIFICADO = new BigDecimal("250000");
    private static final int MAX_NOMBRE_ITEM = 80;
    private static final int MAX_RAZON_SOCIAL = 150;

    private final ObjectMapper mapper;

    public EcfDocumentBuilder(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** Línea del comprobante antes de cuadrarla: base sin ITBIS (precio × cantidad). */
    record Line(String name, int quantity, BigDecimal unitPrice, IndicadorFacturacion indicador, boolean service) {
        BigDecimal gross() {
            return DgiiTaxUtils.roundMoney(unitPrice.multiply(BigDecimal.valueOf(quantity)));
        }
    }

    /** Totales del documento tal como los calculó ProStock. */
    record Totals(BigDecimal gravado, BigDecimal exento, BigDecimal itbis, BigDecimal total) {}

    public ObjectNode forSale(Sale sale, CompanyConfig company, @Nullable LocalDate sequenceExpiry) {
        String tipo = tipoOf(sale.getNcf());
        List<Line> lines = new ArrayList<>();
        for (SaleItem item : sale.getItems()) {
            int qty = item.getQuantity() - item.getQuantityReturned();
            if (qty <= 0) continue;
            lines.add(line(item.getProductName(), item.getProduct(), qty, item.getUnitPrice()));
        }
        Totals totals = new Totals(sale.getMontoGravadoTotal(), sale.getMontoExento(), sale.getTotalItbis(),
                sale.getMontoTotal());

        ObjectNode root = mapper.createObjectNode();
        ObjectNode ecf = root.putObject("ECF");
        ObjectNode encabezado = ecf.putObject("Encabezado");
        encabezado.put("Version", "1.0");

        ObjectNode idDoc = encabezado.putObject("IdDoc");
        idDoc.put("TipoeCF", tipo);
        idDoc.put("eNCF", sale.getNcf());
        if (usesSequenceExpiry(tipo) && sequenceExpiry != null) {
            idDoc.put("FechaVencimientoSecuencia", sequenceExpiry.format(DATE));
        }
        idDoc.put("IndicadorMontoGravado", "0"); // los precios de las líneas no incluyen ITBIS
        idDoc.put("TipoIngresos", sale.getTipoIngresos().getCode());
        boolean credit = sale.getDueDate() != null && sale.getSaleDate() != null
                && sale.getDueDate().isAfter(sale.getSaleDate().toLocalDate());
        idDoc.put("TipoPago", credit ? "2" : "1");
        if (credit) idDoc.put("FechaLimitePago", sale.getDueDate().format(DATE));

        emisor(encabezado, company, sale.getSaleDate());
        comprador(encabezado, tipo, sale.getCustomer(), totals.total());
        cuadrar(ecf, encabezado, lines, totals);
        return root;
    }

    /**
     * Nota de crédito electrónica (E34). {@code total} = anula todo el comprobante original
     * (CodigoModificacion 1); si no, corrige montos (3).
     */
    public ObjectNode forCreditNote(CreditNote note, CompanyConfig company, boolean total) {
        Sale sale = note.getSale();
        List<Line> lines = new ArrayList<>();
        for (CreditNoteItem item : note.getItems()) {
            lines.add(line(item.getProductName(), item.getProduct(), item.getQuantity(), item.getUnitPrice()));
        }
        Totals totals = new Totals(note.getMontoGravadoTotal(), note.getMontoExento(), note.getTotalItbis(),
                note.getMontoTotal());

        ObjectNode root = mapper.createObjectNode();
        ObjectNode ecf = root.putObject("ECF");
        ObjectNode encabezado = ecf.putObject("Encabezado");
        encabezado.put("Version", "1.0");

        ObjectNode idDoc = encabezado.putObject("IdDoc");
        idDoc.put("TipoeCF", "34");
        idDoc.put("eNCF", note.getNcf());
        // 0 = dentro de los 30 días de la factura original (el comprador puede usar el ITBIS)
        long days = ChronoUnit.DAYS.between(sale.getSaleDate().toLocalDate(), note.getCreatedAt().toLocalDate());
        idDoc.put("IndicadorNotaCredito", days > 30 ? "1" : "0");
        idDoc.put("IndicadorMontoGravado", "0");
        idDoc.put("TipoIngresos", sale.getTipoIngresos().getCode());
        idDoc.put("TipoPago", "1");

        emisor(encabezado, company, note.getCreatedAt());
        comprador(encabezado, "34", sale.getCustomer(), totals.total());
        cuadrar(ecf, encabezado, lines, totals);

        ObjectNode ref = ecf.putObject("InformacionReferencia");
        ref.put("NCFModificado", note.getNcfModificado());
        ref.put("FechaNCFModificado", sale.getSaleDate().format(DATE));
        ref.put("CodigoModificacion", total ? "1" : "3");
        if (note.getReason() != null && !note.getReason().isBlank()) {
            ref.put("RazonModificacion", truncate(note.getReason().trim(), 90));
        }
        return root;
    }

    /** Tipo de e-CF (dos dígitos) de un e-NCF: E + tipo + 10 dígitos. */
    static String tipoOf(String encf) {
        if (encf == null || !encf.matches("E\\d{12}")) {
            throw new IllegalArgumentException("No es un e-NCF válido: " + encf);
        }
        return encf.substring(1, 3);
    }

    /** Las facturas de consumo y las notas de crédito no llevan fecha de vencimiento de la secuencia. */
    static boolean usesSequenceExpiry(String tipo) {
        return !"32".equals(tipo) && !"34".equals(tipo);
    }

    private Line line(@Nullable String name, @Nullable Product product, int quantity, BigDecimal unitPrice) {
        String label = name != null && !name.isBlank() ? name : product != null ? product.getName() : "Artículo";
        IndicadorFacturacion indicador = product != null && product.getIndicadorFacturacion() != null
                ? product.getIndicadorFacturacion() : IndicadorFacturacion.EXENTO;
        boolean service = product != null && product.getTipoBienServicio() == TipoBienServicio.SERVICIO;
        return new Line(truncate(label.trim(), MAX_NOMBRE_ITEM), quantity, unitPrice, indicador, service);
    }

    private void emisor(ObjectNode encabezado, CompanyConfig company, LocalDateTime fecha) {
        if (company.getRnc() == null || company.getRnc().isBlank()) {
            throw new IllegalStateException("Configure el RNC de la empresa antes de emitir e-CF");
        }
        ObjectNode emisor = encabezado.putObject("Emisor");
        emisor.put("RNCEmisor", digits(company.getRnc()));
        emisor.put("RazonSocialEmisor", truncate(company.getRazonSocial(), MAX_RAZON_SOCIAL));
        if (notBlank(company.getNombreComercial())) {
            emisor.put("NombreComercial", truncate(company.getNombreComercial(), MAX_RAZON_SOCIAL));
        }
        emisor.put("DireccionEmisor", truncate(notBlank(company.getDireccion()) ? company.getDireccion() : "-", 100));
        if (notBlank(company.getCorreoElectronico())) {
            emisor.put("CorreoEmisor", truncate(company.getCorreoElectronico(), 80));
        }
        emisor.put("FechaEmision", fecha.format(DATE));
    }

    /**
     * El crédito fiscal (31) y el consumo de RD$250,000 o más exigen RNC o cédula del comprador.
     * En el consumo menor se omite si el cliente no se identificó.
     */
    private void comprador(ObjectNode encabezado, String tipo, @Nullable Customer customer, BigDecimal total) {
        String rnc = customer != null && notBlank(customer.getRncCedula()) ? digits(customer.getRncCedula()) : "";
        boolean required = "31".equals(tipo) || ("32".equals(tipo) && total.compareTo(CONSUMO_IDENTIFICADO) >= 0);
        if (rnc.isEmpty()) {
            if (required) {
                throw new IllegalStateException("El comprobante " + tipo + " requiere el RNC o la cédula del cliente");
            }
            return;
        }
        ObjectNode comprador = encabezado.putObject("Comprador");
        comprador.put("RNCComprador", rnc);
        comprador.put("RazonSocialComprador", truncate(customerName(customer), MAX_RAZON_SOCIAL));
    }

    /** Totales por tasa y detalle de líneas que suman exactamente lo que facturó ProStock. */
    private void cuadrar(ObjectNode ecf, ObjectNode encabezado, List<Line> lines, Totals totals) {
        if (lines.isEmpty()) throw new IllegalStateException("El comprobante no tiene líneas");

        // Un centavo de redondeo en un tipo de monto sin líneas (p. ej. exento en una nota que solo
        // devuelve gravados) pasa al otro tipo: los totales deben poder justificarse con las líneas.
        BigDecimal gravadoTotal = money(totals.gravado());
        BigDecimal exentoTotal = money(totals.exento());
        boolean hasGravado = lines.stream().anyMatch(l -> !l.indicador().isExento());
        boolean hasExento = lines.stream().anyMatch(l -> l.indicador().isExento());
        if (!hasExento && exentoTotal.signum() != 0) {
            gravadoTotal = gravadoTotal.add(exentoTotal);
            exentoTotal = BigDecimal.ZERO.setScale(2);
        } else if (!hasGravado && gravadoTotal.signum() != 0) {
            exentoTotal = exentoTotal.add(gravadoTotal);
            gravadoTotal = BigDecimal.ZERO.setScale(2);
        }

        // Base bruta por indicador, para repartir el gravado entre 18 %, 16 % y 0 %
        Map<IndicadorFacturacion, BigDecimal> gross = new EnumMap<>(IndicadorFacturacion.class);
        for (Line l : lines) gross.merge(l.indicador(), l.gross(), BigDecimal::add);

        Map<IndicadorFacturacion, BigDecimal> base = new EnumMap<>(IndicadorFacturacion.class);
        List<IndicadorFacturacion> gravados = gross.keySet().stream().filter(i -> !i.isExento()).toList();
        List<BigDecimal> gravadoWeights = gravados.stream().map(gross::get).toList();
        List<BigDecimal> gravadoSplit = allocate(gravadoTotal, gravadoWeights);
        for (int i = 0; i < gravados.size(); i++) base.put(gravados.get(i), gravadoSplit.get(i));
        if (gross.containsKey(IndicadorFacturacion.EXENTO)) base.put(IndicadorFacturacion.EXENTO, exentoTotal);

        // ITBIS por tasa; el centavo que ProStock haya absorbido (cobros con ITBIS incluido) va a la mayor
        Map<IndicadorFacturacion, BigDecimal> itbis = new EnumMap<>(IndicadorFacturacion.class);
        IndicadorFacturacion largest = null;
        BigDecimal sum = BigDecimal.ZERO;
        for (IndicadorFacturacion ind : gravados) {
            BigDecimal tax = DgiiTaxUtils.roundMoney(base.get(ind).multiply(ind.getRate()));
            itbis.put(ind, tax);
            sum = sum.add(tax);
            if (ind.getRate().signum() > 0 && (largest == null || base.get(ind).compareTo(base.get(largest)) > 0)) {
                largest = ind;
            }
        }
        BigDecimal itbisDiff = money(totals.itbis()).subtract(sum);
        if (itbisDiff.signum() != 0 && largest != null) itbis.merge(largest, itbisDiff, BigDecimal::add);

        ObjectNode t = encabezado.putObject("Totales");
        if (!gravados.isEmpty()) t.put("MontoGravadoTotal", gravadoTotal);
        putIfPresent(t, "MontoGravadoI1", base.get(IndicadorFacturacion.ITBIS_18));
        putIfPresent(t, "MontoGravadoI2", base.get(IndicadorFacturacion.ITBIS_16));
        putIfPresent(t, "MontoGravadoI3", base.get(IndicadorFacturacion.ITBIS_0));
        putIfPresent(t, "MontoExento", base.get(IndicadorFacturacion.EXENTO));
        if (base.containsKey(IndicadorFacturacion.ITBIS_18)) t.put("ITBIS1", "18");
        if (base.containsKey(IndicadorFacturacion.ITBIS_16)) t.put("ITBIS2", "16");
        if (base.containsKey(IndicadorFacturacion.ITBIS_0)) t.put("ITBIS3", "0");
        if (!gravados.isEmpty()) t.put("TotalITBIS", money(totals.itbis()));
        putIfPresent(t, "TotalITBIS1", itbis.get(IndicadorFacturacion.ITBIS_18));
        putIfPresent(t, "TotalITBIS2", itbis.get(IndicadorFacturacion.ITBIS_16));
        putIfPresent(t, "TotalITBIS3", itbis.get(IndicadorFacturacion.ITBIS_0));
        t.put("MontoTotal", money(totals.total()));

        // Cada grupo de líneas se reparte su base; la diferencia con el bruto es descuento (o recargo)
        BigDecimal[] montoItem = new BigDecimal[lines.size()];
        for (IndicadorFacturacion ind : base.keySet()) {
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) if (lines.get(i).indicador() == ind) idx.add(i);
            List<BigDecimal> split = allocate(base.get(ind), idx.stream().map(i -> lines.get(i).gross()).toList());
            for (int k = 0; k < idx.size(); k++) montoItem[idx.get(k)] = split.get(k);
        }

        ArrayNode items = ecf.putObject("DetallesItems").putArray("Item");
        for (int i = 0; i < lines.size(); i++) {
            Line l = lines.get(i);
            ObjectNode item = items.addObject();
            item.put("NumeroLinea", String.valueOf(i + 1));
            item.put("IndicadorFacturacion", String.valueOf(l.indicador().getCode()));
            item.put("NombreItem", l.name());
            item.put("IndicadorBienoServicio", l.service() ? "2" : "1");
            item.put("CantidadItem", BigDecimal.valueOf(l.quantity()).setScale(2, RoundingMode.UNNECESSARY));
            item.put("PrecioUnitarioItem", l.unitPrice().setScale(Math.max(2, l.unitPrice().scale()),
                    RoundingMode.UNNECESSARY));
            BigDecimal diff = l.gross().subtract(montoItem[i]);
            if (diff.signum() > 0) {
                item.put("DescuentoMonto", diff);
                item.putObject("TablaSubDescuento").putArray("SubDescuento").addObject()
                        .put("TipoSubDescuento", "$")
                        .put("MontoSubDescuento", diff);
            } else if (diff.signum() < 0) {
                item.put("RecargoMonto", diff.negate());
                item.putObject("TablaSubRecargo").putArray("SubRecargo").addObject()
                        .put("TipoSubRecargo", "$")
                        .put("MontoSubRecargo", diff.negate());
            }
            item.put("MontoItem", montoItem[i]);
        }
    }

    /**
     * Reparte {@code total} en proporción a {@code weights}, en centavos, sin perder ni sobrar
     * ninguno (método del mayor resto). Si todos los pesos son cero, reparte por partes iguales.
     */
    static List<BigDecimal> allocate(BigDecimal total, List<BigDecimal> weights) {
        List<BigDecimal> out = new ArrayList<>();
        if (weights.isEmpty()) return out;
        long cents = total.movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        BigDecimal weightSum = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        List<BigDecimal> w = weightSum.signum() == 0
                ? weights.stream().map(x -> BigDecimal.ONE).toList() : weights;
        BigDecimal sum = weightSum.signum() == 0 ? BigDecimal.valueOf(weights.size()) : weightSum;

        long[] parts = new long[w.size()];
        BigDecimal[] remainders = new BigDecimal[w.size()];
        long assigned = 0;
        for (int i = 0; i < w.size(); i++) {
            BigDecimal exact = BigDecimal.valueOf(cents).multiply(w.get(i)).divide(sum, 10, RoundingMode.HALF_UP);
            parts[i] = exact.setScale(0, RoundingMode.FLOOR).longValueExact();
            remainders[i] = exact.subtract(BigDecimal.valueOf(parts[i]));
            assigned += parts[i];
        }
        long left = cents - assigned;
        while (left > 0) {
            int best = 0;
            for (int i = 1; i < w.size(); i++) if (remainders[i].compareTo(remainders[best]) > 0) best = i;
            parts[best]++;
            remainders[best] = remainders[best].subtract(BigDecimal.ONE);
            left--;
        }
        for (long p : parts) out.add(BigDecimal.valueOf(p, 2));
        return out;
    }

    private static void putIfPresent(ObjectNode node, String field, @Nullable BigDecimal value) {
        if (value != null) node.put(field, value);
    }

    private static BigDecimal money(@Nullable BigDecimal value) {
        return value == null ? BigDecimal.ZERO.setScale(2) : DgiiTaxUtils.roundMoney(value);
    }

    static String customerName(Customer customer) {
        String first = customer.getFirstName() == null ? "" : customer.getFirstName().trim();
        String last = customer.getLastName() == null ? "" : customer.getLastName().trim();
        if (last.equals("-")) last = "";
        String name = (first + " " + last).trim();
        return name.isEmpty() ? "-" : name;
    }

    private static String digits(String value) {
        return value.replaceAll("\\D", "");
    }

    private static boolean notBlank(@Nullable String value) {
        return value != null && !value.isBlank();
    }

    private static String truncate(@Nullable String value, int max) {
        if (value == null) return "";
        return value.length() > max ? value.substring(0, max) : value;
    }
}
