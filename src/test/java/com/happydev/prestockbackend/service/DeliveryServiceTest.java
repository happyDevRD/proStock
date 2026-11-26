package com.happydev.prestockbackend.service;

import com.happydev.prestockbackend.dto.DeliveryDtos.AdminDelivery;
import com.happydev.prestockbackend.dto.DeliveryDtos.DeliveryFile;
import com.happydev.prestockbackend.dto.ServiceOrderDto;
import com.happydev.prestockbackend.entity.*;
import com.happydev.prestockbackend.exception.ResourceNotFoundException;
import com.happydev.prestockbackend.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DeliveryServiceTest {

    @Mock private ServiceOrderDeliveryRepository repository;
    @Mock private ServiceOrderRepository orderRepository;
    @Mock private ServiceOrderSelectionRepository selectionRepository;
    @Mock private ServiceOrderItemRepository itemRepository;
    @Mock private ServiceOrderService serviceOrderService;
    @Mock private CompanyConfigRepository companyConfigRepository;
    @Mock private StudioNotifier notifier;
    @Mock private ApplicationEventPublisher events;
    @TempDir Path root;

    private DeliveryService service;
    private ServiceOrder order;
    private Path finalDir;
    private ServiceOrderDelivery saved;

    @BeforeEach
    void setUp() throws Exception {
        WorkFolderService folders = new WorkFolderService(orderRepository, itemRepository, root.toString(), "");
        DeliveryAccessService access = new DeliveryAccessService(repository, new BCryptPasswordEncoder(4), "secreto",
                Clock.systemUTC());
        service = new DeliveryService(repository, orderRepository, selectionRepository, serviceOrderService, folders,
                companyConfigRepository, access, new PreviewImageService(), notifier, "",
                "https://iridiscencia.com/seleccion/", 15);
        service.setEvents(events);

        Path folder = Files.createDirectories(root.resolve("5 Listas para entregar").resolve("OS-2026-00009 Ana"));
        finalDir = Files.createDirectories(folder.resolve("4 Final"));
        Files.writeString(finalDir.resolve("IMG_0001.jpg"), "foto-1");
        Files.writeString(finalDir.resolve("IMG_0002.JPG"), "foto-2");
        Files.createDirectories(finalDir.resolve("Video"));
        Files.writeString(finalDir.resolve("Video").resolve("resumen.mp4"), "video");
        Files.writeString(finalDir.resolve("Thumbs.db"), "x");
        Files.writeString(finalDir.resolve(".DS_Store"), "x");
        Files.createDirectories(finalDir.resolve("@eaDir"));
        Files.writeString(finalDir.resolve("@eaDir").resolve("IMG_0001.jpg"), "x");
        Files.writeString(folder.resolve("INFO.txt"), "datos del cliente");

        Customer c = new Customer();
        c.setFirstName("Ana María");
        c.setLastName("Pérez");
        order = new ServiceOrder();
        order.setId(9L);
        order.setOrderNumber("OS-2026-00009");
        order.setOrderType(ServiceOrderType.PHOTOGRAPHY);
        order.setCurrentStage("READY");
        order.setStatus(ServiceOrderStatus.IN_PROGRESS);
        order.setTitle("Combo XV Años 2");
        order.setCustomer(c);
        order.setWorkFolder("5 Listas para entregar/OS-2026-00009 Ana");
        given(orderRepository.findById(9L)).willReturn(Optional.of(order));

        CompanyConfig cfg = new CompanyConfig();
        cfg.setNombreComercial("Iridiscencia");
        given(companyConfigRepository.findFirstByOrderByIdAsc()).willReturn(Optional.of(cfg));

        given(repository.save(any())).willAnswer(inv -> {
            ServiceOrderDelivery d = inv.getArgument(0);
            if (d.getId() == null) d.setId(31L);
            saved = d;
            given(repository.findByServiceOrderId(9L)).willReturn(Optional.of(d));
            given(repository.findByToken(d.getToken())).willReturn(Optional.of(d));
            return d;
        });
        owes("0.00");
    }

    private void owes(String balance) {
        ServiceOrderDto dto = mock(ServiceOrderDto.class);
        given(dto.balance()).willReturn(new BigDecimal(balance));
        given(serviceOrderService.findById(9L)).willReturn(dto);
    }

    @Test
    void listaLosArchivosDelEditorSinOcultosNiBasuraDelSistema() {
        List<DeliveryFile> files = service.files(order);
        assertEquals(List.of("IMG_0001.jpg", "IMG_0002.JPG", "Video/resumen.mp4"), files.stream().map(DeliveryFile::name).toList());
        assertEquals(List.of("IMAGE", "IMAGE", "VIDEO"), files.stream().map(DeliveryFile::kind).toList());
    }

    @Test
    void conSaldoPendienteNoSeEntregaNiAMano() {
        owes("1500.00");
        var state = service.state(9L);
        assertFalse(state.eligible());
        assertTrue(state.blockedBy().contains("saldo pendiente"));
        assertThrows(IllegalStateException.class, () -> service.create(9L, null, "secretaria"));
        assertFalse(service.isEligible(9L));
        verify(repository, never()).save(any());
    }

    @Test
    void unPesoDeRedondeoNoBloquea() {
        owes("0.75");
        assertTrue(service.state(9L).eligible());
    }

    @Test
    void sinArchivosEnFinalNoSeEntrega() throws Exception {
        try (var walk = Files.walk(finalDir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).filter(p -> !p.equals(finalDir)).forEach(p -> p.toFile().delete());
        }
        assertEquals("No hay archivos en «4 Final».", service.state(9L).blockedBy());
    }

    @Test
    void laAutomaticaSoloEnListaPeroAManoTambienEntregada() {
        order.setCurrentStage("DELIVERED");
        assertFalse(service.isEligible(9L));
        assertTrue(service.state(9L).eligible());
        order.setCurrentStage("EDITING");
        assertFalse(service.state(9L).eligible());
    }

    @Test
    void usaElMismoUsuarioYContrasenaDeLaSeleccion() {
        ServiceOrderSelection sel = new ServiceOrderSelection();
        sel.setUsername("ana9");
        sel.setPasswordHash("$2a$04$hashDeLaSeleccion");
        given(selectionRepository.findByServiceOrderId(9L)).willReturn(Optional.of(sel));

        AdminDelivery d = service.create(9L, null, "sistema");

        assertEquals("ana9", d.username());
        assertNull(d.password(), "no hay contraseña nueva que mostrar");
        assertTrue(d.sameAsSelection());
        assertEquals("$2a$04$hashDeLaSeleccion", saved.getPasswordHash());
        assertEquals("https://iridiscencia.com/entrega/ana9", d.url());
        assertTrue(d.accessUrl().startsWith("https://iridiscencia.com/entrega/e_31_"));
        assertTrue(d.expiresAt().isAfter(LocalDateTime.now().plusDays(14)));
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(events).publishEvent(event.capture());
        DeliveryCreatedEvent created = (DeliveryCreatedEvent) event.getValue();
        assertEquals(9L, created.orderId());
        assertTrue(created.accessKey().startsWith("e_31_"));
    }

    @Test
    void sinSeleccionCreaUsuarioYContrasenaNuevos() {
        AdminDelivery d = service.create(9L, 7, "secretaria");
        assertEquals("ana9", d.username());
        assertTrue(d.password().matches("\\d{6}"));
        assertFalse(d.sameAsSelection());
        assertTrue(d.expiresAt().isBefore(LocalDateTime.now().plusDays(8)));
    }

    @Test
    void reactivarAlargaLaVigenciaYQuitaLaRevocacion() {
        service.create(9L, null, "sistema");
        String token = saved.getToken();
        service.revoke(9L);
        assertNotNull(saved.getRevokedAt());
        saved.setExpiresAt(LocalDateTime.now().minusDays(1));

        AdminDelivery d = service.create(9L, 15, "secretaria");

        assertNull(saved.getRevokedAt());
        assertFalse(d.expired());
        assertEquals(token, saved.getToken(), "el enlace del WhatsApp sigue siendo el mismo");
    }

    @Test
    void elClienteVeSusArchivosYNoPuedePedirOtrosDeLaCarpeta() {
        service.create(9L, null, "sistema");
        var view = service.view(saved.getToken());
        assertEquals("Ana", view.customerFirstName());
        assertEquals(3, view.files().size());
        assertEquals("Iridiscencia - OS-2026-00009 Ana.zip", view.zipName());
        assertEquals("foto-1".length() + "foto-2".length() + "video".length(), view.totalBytes());

        assertTrue(Files.exists(service.file(saved.getToken(), "Video/resumen.mp4")));
        assertThrows(ResourceNotFoundException.class, () -> service.file(saved.getToken(), "../INFO.txt"));
        assertThrows(ResourceNotFoundException.class, () -> service.file(saved.getToken(), "Thumbs.db"));
    }

    @Test
    void vencidaORevocadaNoSeVe() {
        service.create(9L, null, "sistema");
        saved.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        assertThrows(IllegalStateException.class, () -> service.view(saved.getToken()));
        saved.setExpiresAt(LocalDateTime.now().plusDays(1));
        saved.setRevokedAt(LocalDateTime.now());
        assertThrows(IllegalStateException.class, () -> service.view(saved.getToken()));
    }

    @Test
    void elZipLlevaTodoDentroDeUnaCarpetaConElNombreDeLaEntrega() throws Exception {
        service.create(9L, null, "sistema");
        var plan = service.zipPlan(saved.getToken());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DeliveryService.writeZip(plan, out);

        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                names.add(e.getName());
                if (e.getName().endsWith("IMG_0001.jpg")) assertEquals("foto-1", new String(zip.readAllBytes()));
            }
        }
        assertEquals(List.of(
                "Iridiscencia - OS-2026-00009 Ana/IMG_0001.jpg",
                "Iridiscencia - OS-2026-00009 Ana/IMG_0002.JPG",
                "Iridiscencia - OS-2026-00009 Ana/Video/resumen.mp4"), names);
    }

    @Test
    void laPrimeraDescargaAvisaAlEstudioYLasDemasSoloSeCuentan() {
        service.create(9L, null, "sistema");
        service.recordDownload(saved.getToken(), true);
        service.recordDownload(saved.getToken(), false);
        service.recordDownload(saved.getToken(), false);
        assertEquals(1, saved.getZipDownloads());
        assertEquals(2, saved.getFileDownloads());
        assertNotNull(saved.getFirstDownloadAt());
        verify(notifier).send(anyString());
    }

    @Test
    void lasMiniaturasVanFueraDeLaCarpetaQueSeEntrega() throws Exception {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(800, 600, java.awt.image.BufferedImage.TYPE_INT_RGB);
        javax.imageio.ImageIO.write(img, "jpg", finalDir.resolve("IMG_0001.jpg").toFile());
        service.create(9L, null, "sistema");

        Path original = service.file(saved.getToken(), "IMG_0001.jpg");
        Path thumb = service.imageOf(original, "IMG_0001.jpg", PreviewImageService.Size.THUMB);

        assertEquals(finalDir.getParent().resolve(".web/miniaturas/IMG_0001.jpg.jpg"), thumb);
        assertTrue(Files.exists(thumb));
        assertEquals(3, service.files(order).size(), "la miniatura no aparece como archivo de la entrega");
    }

    @Test
    void laUrlPublicaSaleDeLaDeSeleccion() {
        assertEquals("https://iridiscencia.com/entrega", DeliveryService.resolvePublicUrl("", "https://iridiscencia.com/seleccion/"));
        assertEquals("https://otra.com/fotos", DeliveryService.resolvePublicUrl("https://otra.com/fotos/", "https://iridiscencia.com/seleccion"));
        assertEquals("", DeliveryService.resolvePublicUrl("", ""));
    }
}
