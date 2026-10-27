package com.happydev.prestockbackend.ecf;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.happydev.prestockbackend.entity.EcfDocument;
import com.happydev.prestockbackend.entity.EcfDocumentStatus;
import com.happydev.prestockbackend.entity.Sale;
import com.happydev.prestockbackend.repository.*;
import com.happydev.prestockbackend.service.FeatureConfigService;
import com.happydev.prestockbackend.service.InvoiceQrService;
import com.happydev.prestockbackend.service.StudioNotifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EcfOutboxTest {

    private final EcfDocumentRepository repository = mock(EcfDocumentRepository.class);
    private final MSellerClient client = mock(MSellerClient.class);
    private final FeatureConfigService features = mock(FeatureConfigService.class);
    private final InvoiceQrService qr = mock(InvoiceQrService.class);
    private final StudioNotifier notifier = mock(StudioNotifier.class);
    private final EcfProperties props = new EcfProperties();
    private EcfOutbox outbox;
    private EcfDocument doc;

    @BeforeEach
    void setUp() {
        props.setMode(EcfProperties.Mode.LIVE);
        outbox = new EcfOutbox(repository, mock(SaleRepository.class), mock(CreditNoteRepository.class),
                mock(NcfSequenceRepository.class), mock(CompanyConfigRepository.class),
                new EcfDocumentBuilder(new ObjectMapper()), client, props, features, qr, notifier,
                new ObjectMapper(), mock(PlatformTransactionManager.class));
        when(features.isEnabled(EcfOutbox.MODULE)).thenReturn(true);

        Sale sale = new Sale();
        sale.setId(7L);
        doc = new EcfDocument();
        doc.setId(1L);
        doc.setSale(sale);
        doc.setEncf("E320000000001");
        doc.setPayload("{\"ECF\":{}}");
        doc.setStatus(EcfDocumentStatus.PENDING);
        when(repository.findById(1L)).thenAnswer(i -> Optional.of(doc));
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(qr.generateBase64Qr(anyString())).thenReturn("QR");
    }

    @Test
    void alFirmarseGuardaElCodigoYLoCopiaALaVenta() {
        when(client.send(any(), eq(false))).thenReturn(MSellerClient.SendResult.signed(new MSellerClient.Signed(
                "E320000000001", "fWCZCV", "https://ecf.dgii.gov.do/testecf/consultatimbre?x", "14-05-2026 02:57:33",
                "track-1")));

        outbox.send(1L);

        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.SIGNED);
        assertThat(doc.getSecurityCode()).isEqualTo("fWCZCV");
        assertThat(doc.getSignedAt()).isEqualTo(LocalDateTime.of(2026, 5, 14, 2, 57, 33));
        assertThat(doc.getNextPollAt()).isNotNull();
        verify(repository).updateSaleSignature(7L, "fWCZCV", "https://ecf.dgii.gov.do/testecf/consultatimbre?x",
                "QR", LocalDateTime.of(2026, 5, 14, 2, 57, 33));
    }

    @Test
    void sinConexionQuedaPendienteParaReintentar() {
        when(client.send(any(), eq(false))).thenReturn(MSellerClient.SendResult.retry("sin conexión"));

        outbox.send(1L);

        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.PENDING);
        assertThat(doc.getAttempts()).isEqualTo(1);
        assertThat(doc.getNextAttemptAt()).isNotNull();
        verifyNoInteractions(notifier);
    }

    @Test
    void datosInvalidosFallanYAvisanAlEstudio() {
        when(client.send(any(), eq(false)))
                .thenReturn(MSellerClient.SendResult.failed("HTTP 400 ECF_VALIDATION_FAILED: MontoTotal"));

        outbox.send(1L);

        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.FAILED);
        assertThat(doc.getStatusDetail()).contains("MontoTotal");
        verify(notifier).send(contains("E320000000001"));
    }

    @Test
    void agotadosLosReintentosQuedaFallido() {
        doc.setAttempts(EcfOutbox.MAX_ATTEMPTS - 1);
        when(client.send(any(), eq(false))).thenReturn(MSellerClient.SendResult.retry("HTTP 503"));

        outbox.send(1L);

        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.FAILED);
    }

    @Test
    void enSimulacionNoLlamaAlProveedor() {
        props.setMode(EcfProperties.Mode.SIMULATE);

        outbox.send(1L);

        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.SIMULATED);
        verifyNoInteractions(client);
    }

    @Test
    void soloValidarNoFirma() {
        props.setValidateOnly(true);
        when(client.send(any(), eq(true))).thenReturn(MSellerClient.SendResult.validated());

        outbox.send(1L);

        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.SIMULATED);
        verify(repository, never()).updateSaleSignature(any(), any(), any(), any(), any());
    }

    @Test
    void laRespuestaDeLaDgiiCierraElComprobante() {
        doc.setStatus(EcfDocumentStatus.SIGNED);
        when(client.query("E320000000001")).thenReturn(new MSellerClient.Status("En Proceso", List.of(), null, null));
        outbox.refresh(1L);
        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.SIGNED);
        assertThat(doc.getPolls()).isEqualTo(1);

        when(client.query("E320000000001")).thenReturn(new MSellerClient.Status("Rechazado",
                List.of("1920: El campo MontoGravadoTotal del área Totales"), null, null));
        outbox.refresh(1L);
        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.REJECTED);
        assertThat(doc.getStatusDetail()).contains("1920");
        verify(notifier).send(contains("rechazó"));
    }

    @Test
    void aceptadoCondicionalGuardaLasObservaciones() {
        doc.setStatus(EcfDocumentStatus.SIGNED);
        when(client.query("E320000000001")).thenReturn(new MSellerClient.Status("Aceptado Condicional",
                List.of("1924: excede la tolerancia"), null, null));
        outbox.refresh(1L);
        assertThat(doc.getStatus()).isEqualTo(EcfDocumentStatus.ACCEPTED_CONDITIONAL);
        assertThat(doc.getStatusDetail()).contains("1924");
    }

    @Test
    void ritmoDeConsultasYReintentos() {
        assertThat(EcfOutbox.pollDelay(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(EcfOutbox.pollDelay(2)).isEqualTo(Duration.ofMinutes(2));
        assertThat(EcfOutbox.pollDelay(3)).isEqualTo(Duration.ofMinutes(15));
        assertThat(EcfOutbox.pollDelay(EcfOutbox.FAST_POLLS)).isEqualTo(Duration.ofHours(1));
        assertThat(EcfOutbox.backoff(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(EcfOutbox.backoff(3)).isEqualTo(Duration.ofMinutes(4));
        assertThat(EcfOutbox.backoff(9)).isEqualTo(Duration.ofMinutes(60));
    }

    @Test
    void soloManejaNcfElectronicosConElModuloEncendido() {
        assertThat(outbox.handles("E320000000001")).isTrue();
        assertThat(outbox.handles("B0200000001")).isFalse();
        assertThat(outbox.signsRemotely("E320000000001")).isTrue();
        when(features.isEnabled(EcfOutbox.MODULE)).thenReturn(false);
        assertThat(outbox.handles("E320000000001")).isFalse();
    }
}
