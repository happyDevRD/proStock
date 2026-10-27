package com.happydev.prestockbackend.ecf;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.happydev.prestockbackend.entity.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EcfDocumentBuilderTest {

    private static final LocalDateTime DATE = LocalDateTime.of(2026, 11, 3, 10, 30);

    private final EcfDocumentBuilder builder = new EcfDocumentBuilder(new ObjectMapper());

    @Test
    void consumoSinClienteNoLlevaCompradorNiVencimiento() {
        Sale sale = sale("E320000000001", item(product("Sesión", IndicadorFacturacion.ITBIS_18, true), 1, "2923.73"));
        totals(sale, "2923.73", "0", "526.27", "3450.00");

        JsonNode ecf = builder.forSale(sale, company(), LocalDate.of(2028, 12, 31)).path("ECF");

        JsonNode idDoc = ecf.path("Encabezado").path("IdDoc");
        assertThat(idDoc.path("TipoeCF").asText()).isEqualTo("32");
        assertThat(idDoc.path("eNCF").asText()).isEqualTo("E320000000001");
        assertThat(idDoc.has("FechaVencimientoSecuencia")).isFalse();
        assertThat(idDoc.path("TipoPago").asText()).isEqualTo("1");
        assertThat(ecf.path("Encabezado").has("Comprador")).isFalse();
        assertThat(ecf.path("Encabezado").path("Emisor").path("FechaEmision").asText()).isEqualTo("03-11-2026");

        JsonNode t = ecf.path("Encabezado").path("Totales");
        assertThat(t.path("MontoGravadoI1").decimalValue()).isEqualByComparingTo("2923.73");
        assertThat(t.path("TotalITBIS1").decimalValue()).isEqualByComparingTo("526.27");
        assertThat(t.path("MontoTotal").decimalValue()).isEqualByComparingTo("3450.00");
        assertThat(t.has("MontoExento")).isFalse();

        JsonNode item = ecf.path("DetallesItems").path("Item").path(0);
        assertThat(item.path("IndicadorFacturacion").asText()).isEqualTo("1");
        assertThat(item.path("IndicadorBienoServicio").asText()).isEqualTo("2");
        assertThat(item.path("MontoItem").decimalValue()).isEqualByComparingTo("2923.73");
        assertThat(item.has("DescuentoMonto")).isFalse();
    }

    @Test
    void creditoFiscalExigeRncDelCliente() {
        Sale sale = sale("E310000000001", item(product("Marco", IndicadorFacturacion.ITBIS_18, false), 2, "500.00"));
        totals(sale, "1000.00", "0", "180.00", "1180.00");

        assertThatThrownBy(() -> builder.forSale(sale, company(), LocalDate.of(2028, 12, 31)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RNC");

        Customer customer = new Customer();
        customer.setFirstName("Comercial Ejemplo SRL");
        customer.setLastName("-");
        customer.setRncCedula("1-01-02312-2");
        sale.setCustomer(customer);
        JsonNode ecf = builder.forSale(sale, company(), LocalDate.of(2028, 12, 31)).path("ECF");

        JsonNode comprador = ecf.path("Encabezado").path("Comprador");
        assertThat(comprador.path("RNCComprador").asText()).isEqualTo("101023122");
        assertThat(comprador.path("RazonSocialComprador").asText()).isEqualTo("Comercial Ejemplo SRL");
        assertThat(ecf.path("Encabezado").path("IdDoc").path("FechaVencimientoSecuencia").asText())
                .isEqualTo("31-12-2028");
    }

    @Test
    void descuentoGlobalSeReparteYLasLineasCuadranConLosTotales() {
        Product gravado = product("Impresión 8x10", IndicadorFacturacion.ITBIS_18, false);
        Product exento = product("Foto carnet", IndicadorFacturacion.EXENTO, true);
        Sale sale = sale("E320000000002",
                item(gravado, 3, "333.33"), item(gravado, 1, "101.01"), item(exento, 2, "150.00"));
        // Bruto: gravado 1000.00 + 101.01 = 1101.00, exento 300.00; descuento 140.10 (10 %)
        // factor 0.9: gravado 990.90, exento 270.00, ITBIS round(round(999.99*.18)+round(101.01*.18))*.9
        sale.setDiscountAmount(new BigDecimal("140.10"));
        totals(sale, "990.90", "270.00", "178.36", "1439.26");

        ObjectNode doc = builder.forSale(sale, company(), null);
        JsonNode items = doc.path("ECF").path("DetallesItems").path("Item");
        JsonNode t = doc.path("ECF").path("Encabezado").path("Totales");

        BigDecimal gravadoItems = BigDecimal.ZERO;
        BigDecimal exentoItems = BigDecimal.ZERO;
        for (JsonNode item : items) {
            BigDecimal gross = item.path("PrecioUnitarioItem").decimalValue()
                    .multiply(item.path("CantidadItem").decimalValue());
            BigDecimal descuento = item.path("DescuentoMonto").isMissingNode() ? BigDecimal.ZERO
                    : item.path("DescuentoMonto").decimalValue();
            assertThat(gross.subtract(descuento)).isEqualByComparingTo(item.path("MontoItem").decimalValue());
            if (item.path("IndicadorFacturacion").asText().equals("4")) {
                exentoItems = exentoItems.add(item.path("MontoItem").decimalValue());
            } else {
                gravadoItems = gravadoItems.add(item.path("MontoItem").decimalValue());
            }
        }
        assertThat(gravadoItems).isEqualByComparingTo(t.path("MontoGravadoI1").decimalValue());
        assertThat(exentoItems).isEqualByComparingTo(t.path("MontoExento").decimalValue());
        assertThat(t.path("MontoGravadoTotal").decimalValue()).isEqualByComparingTo("990.90");
        assertThat(t.path("TotalITBIS").decimalValue()).isEqualByComparingTo("178.36");
        assertThat(t.path("TotalITBIS1").decimalValue()).isEqualByComparingTo("178.36");
        assertThat(t.path("MontoGravadoI1").decimalValue().add(t.path("MontoExento").decimalValue())
                .add(t.path("TotalITBIS").decimalValue())).isEqualByComparingTo(t.path("MontoTotal").decimalValue());
    }

    @Test
    void elCentavoDelCobroConItbisIncluidoVaAlItbis() {
        // Anticipo de RD$1,000.00 con ITBIS incluido: base 847.46, ITBIS calculado 152.54 → total 1000.00
        Sale sale = sale("E320000000003", item(product("Anticipo", IndicadorFacturacion.ITBIS_18, true), 1, "847.46"));
        totals(sale, "847.46", "0", "152.54", "1000.00");
        JsonNode t = builder.forSale(sale, company(), null).path("ECF").path("Encabezado").path("Totales");
        assertThat(t.path("TotalITBIS1").decimalValue()).isEqualByComparingTo("152.54");

        // Si ProStock absorbió un centavo (152.55), el e-CF lo respeta
        totals(sale, "847.46", "0", "152.55", "1000.01");
        t = builder.forSale(sale, company(), null).path("ECF").path("Encabezado").path("Totales");
        assertThat(t.path("TotalITBIS1").decimalValue()).isEqualByComparingTo("152.55");
        assertThat(t.path("MontoTotal").decimalValue()).isEqualByComparingTo("1000.01");
    }

    @Test
    void notaDeCreditoReferenciaLaFacturaOriginal() {
        Product marco = product("Marco 8x10", IndicadorFacturacion.ITBIS_18, false);
        Sale sale = sale("E320000000004", item(marco, 2, "500.00"));
        CreditNote note = new CreditNote();
        note.setSale(sale);
        note.setNcf("E340000000001");
        note.setNcfModificado("E320000000004");
        note.setReason("Devolución de un marco");
        note.setCreatedAt(DATE.plusDays(3));
        CreditNoteItem line = new CreditNoteItem();
        line.setProduct(marco);
        line.setProductName("Marco 8x10");
        line.setQuantity(1);
        line.setUnitPrice(new BigDecimal("500.00"));
        note.setItems(List.of(line));
        note.setMontoGravadoTotal(new BigDecimal("500.00"));
        note.setMontoExento(BigDecimal.ZERO);
        note.setTotalItbis(new BigDecimal("90.00"));
        note.setMontoTotal(new BigDecimal("590.00"));

        JsonNode ecf = builder.forCreditNote(note, company(), false).path("ECF");

        JsonNode idDoc = ecf.path("Encabezado").path("IdDoc");
        assertThat(idDoc.path("TipoeCF").asText()).isEqualTo("34");
        assertThat(idDoc.path("IndicadorNotaCredito").asText()).isEqualTo("0");
        JsonNode ref = ecf.path("InformacionReferencia");
        assertThat(ref.path("NCFModificado").asText()).isEqualTo("E320000000004");
        assertThat(ref.path("FechaNCFModificado").asText()).isEqualTo("03-11-2026");
        assertThat(ref.path("CodigoModificacion").asText()).isEqualTo("3");
        assertThat(ecf.path("Encabezado").path("Totales").path("MontoTotal").decimalValue())
                .isEqualByComparingTo("590.00");

        note.setCreatedAt(DATE.plusDays(45));
        idDoc = builder.forCreditNote(note, company(), true).path("ECF").path("Encabezado").path("IdDoc");
        assertThat(idDoc.path("IndicadorNotaCredito").asText()).isEqualTo("1");
    }

    @Test
    void elCentavoSinLineasPasaAlOtroTipoDeMonto() {
        Product marco = product("Marco 8x10", IndicadorFacturacion.ITBIS_18, false);
        Sale sale = sale("E320000000005", item(marco, 1, "500.00"));
        CreditNote note = new CreditNote();
        note.setSale(sale);
        note.setNcf("E340000000002");
        note.setNcfModificado("E320000000005");
        note.setCreatedAt(DATE);
        CreditNoteItem line = new CreditNoteItem();
        line.setProduct(marco);
        line.setProductName("Marco 8x10");
        line.setQuantity(1);
        line.setUnitPrice(new BigDecimal("500.00"));
        note.setItems(List.of(line));
        note.setMontoGravadoTotal(new BigDecimal("450.00"));
        note.setMontoExento(new BigDecimal("-0.01"));
        note.setTotalItbis(new BigDecimal("81.00"));
        note.setMontoTotal(new BigDecimal("530.99"));

        JsonNode ecf = builder.forCreditNote(note, company(), false).path("ECF");
        JsonNode t = ecf.path("Encabezado").path("Totales");
        assertThat(t.has("MontoExento")).isFalse();
        assertThat(t.path("MontoGravadoTotal").decimalValue()).isEqualByComparingTo("449.99");
        assertThat(ecf.path("DetallesItems").path("Item").path(0).path("MontoItem").decimalValue())
                .isEqualByComparingTo("449.99");
        assertThat(t.path("MontoGravadoTotal").decimalValue().add(t.path("TotalITBIS").decimalValue()))
                .isEqualByComparingTo(t.path("MontoTotal").decimalValue());
    }

    @Test
    void repartoSinPerderCentavos() {
        List<BigDecimal> parts = EcfDocumentBuilder.allocate(new BigDecimal("100.00"),
                List.of(new BigDecimal("1"), new BigDecimal("1"), new BigDecimal("1")));
        assertThat(parts).extracting(BigDecimal::toPlainString).containsExactly("33.34", "33.33", "33.33");
        assertThat(EcfDocumentBuilder.allocate(new BigDecimal("0.05"), List.of(BigDecimal.ZERO, BigDecimal.ZERO)))
                .extracting(BigDecimal::toPlainString).containsExactly("0.03", "0.02");
    }

    @Test
    void rechazaNcfQueNoEsElectronico() {
        assertThatThrownBy(() -> EcfDocumentBuilder.tipoOf("B0200000001")).isInstanceOf(IllegalArgumentException.class);
        assertThat(EcfDocumentBuilder.tipoOf("E310000000150")).isEqualTo("31");
    }

    private static Sale sale(String ncf, SaleItem... items) {
        Sale sale = new Sale();
        sale.setNcf(ncf);
        sale.setTipoComprobante(ncf.substring(1, 3));
        sale.setSaleDate(DATE);
        for (SaleItem item : items) {
            item.setSale(sale);
            sale.getItems().add(item);
        }
        return sale;
    }

    private static void totals(Sale sale, String gravado, String exento, String itbis, String total) {
        sale.setMontoGravadoTotal(new BigDecimal(gravado));
        sale.setMontoExento(new BigDecimal(exento));
        sale.setTotalItbis(new BigDecimal(itbis));
        sale.setMontoTotal(new BigDecimal(total));
    }

    private static SaleItem item(Product product, int qty, String unitPrice) {
        SaleItem item = new SaleItem();
        item.setProduct(product);
        item.setProductName(product.getName());
        item.setQuantity(qty);
        item.setUnitPrice(new BigDecimal(unitPrice));
        return item;
    }

    private static Product product(String name, IndicadorFacturacion indicador, boolean service) {
        Product p = new Product();
        p.setName(name);
        p.setIndicadorFacturacion(indicador);
        p.setTipoBienServicio(service ? TipoBienServicio.SERVICIO : TipoBienServicio.BIEN);
        return p;
    }

    private static CompanyConfig company() {
        CompanyConfig c = new CompanyConfig();
        c.setRnc("133-35064-5");
        c.setRazonSocial("GRUPO J&B IRISDISCENCIA SRL");
        c.setNombreComercial("Iridiscencia Film");
        c.setDireccion("Plaza Dora, calle Porvenir, San Pedro de Macorís");
        return c;
    }
}
