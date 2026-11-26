package com.happydev.prestockbackend.service;

import com.happydev.prestockbackend.dto.DeliveryDtos.AdminDelivery;
import com.happydev.prestockbackend.repository.ServiceOrderDeliveryRepository;
import com.happydev.prestockbackend.repository.ServiceOrderRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Entrega digital sin que nadie tenga que hacer nada: cuando una orden de fotografía queda en
 * Lista, con archivos en «4 Final» y sin saldo (al pasar a Lista o al cobrarse el saldo), se crea
 * el acceso, el cliente recibe el WhatsApp con el botón y el grupo del estudio el usuario. Una
 * revisión cada 10 minutos recoge lo que se escape a los eventos (p. ej. el editor copió los
 * archivos después de pasar la orden a Lista, o el saldo se cubrió desde Facturación).
 *
 * <p>Si el estudio revocó la entrega, no se vuelve a crear sola.
 */
@Service
public class DeliveryAutomation {

    private static final Logger log = LoggerFactory.getLogger(DeliveryAutomation.class);
    static final String ACTOR = "sistema";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d 'de' MMMM", new Locale("es", "DO"));

    private final DeliveryService deliveryService;
    private final ServiceOrderDeliveryRepository deliveryRepository;
    private final ServiceOrderRepository orderRepository;
    private final StudioNotifier notifier;
    private final boolean enabled;
    /** Órdenes cuyo fallo ya se avisó (la revisión periódica no repite el aviso). */
    private final java.util.Set<Long> failed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "entrega-digital");
        t.setDaemon(true);
        return t;
    });

    public DeliveryAutomation(DeliveryService deliveryService, ServiceOrderDeliveryRepository deliveryRepository,
                              ServiceOrderRepository orderRepository, StudioNotifier notifier,
                              @Value("${app.delivery.auto:true}") boolean enabled) {
        this.deliveryService = deliveryService;
        this.deliveryRepository = deliveryRepository;
        this.orderRepository = orderRepository;
        this.notifier = notifier;
        this.enabled = enabled;
    }

    /** Después de mover la carpeta (WorkFolderService): por eso va al final. */
    @Order(Ordered.LOWEST_PRECEDENCE)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderChanged(ServiceOrderChangedEvent event) {
        consider(event.orderId());
    }

    @Order(Ordered.LOWEST_PRECEDENCE)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onPayment(ServiceOrderPaymentEvent event) {
        consider(event.orderId());
    }

    @Scheduled(fixedDelayString = "${app.delivery.sweep-ms:600000}", initialDelayString = "${app.delivery.sweep-initial-ms:120000}")
    public void sweep() {
        if (!enabled) return;
        try {
            for (Long id : orderRepository.findReadyPhotographyWithoutDelivery()) consider(id);
        } catch (Exception e) {
            log.warn("Revisión de entregas digitales: {}", e.getMessage());
        }
    }

    void consider(Long orderId) {
        if (!enabled || deliveryRepository.existsByServiceOrderId(orderId)) return;
        executor.submit(() -> create(orderId));
    }

    /** En el hilo propio, de a una: crear el acceso y luego las miniaturas. */
    void create(Long orderId) {
        try {
            if (deliveryRepository.existsByServiceOrderId(orderId) || !deliveryService.isEligible(orderId)) return;
            AdminDelivery d = deliveryService.create(orderId, null, ACTOR);
            String label = orderRepository.findById(orderId)
                    .map(o -> o.getOrderNumber() + " (" + DeliveryService.customerName(o) + ")").orElse("#" + orderId);
            notifier.send("📦 Entrega digital lista: " + label + ".\nEnlace: " + d.accessUrl()
                    + "\nUsuario: " + d.username()
                    + "\nContraseña: " + (d.password() != null ? d.password() : "la misma de la selección")
                    + "\nDisponible hasta el " + d.expiresAt().format(DATE) + ".");
        } catch (Exception e) {
            log.warn("Entrega digital de la orden {}: {}", orderId, e.getMessage());
            if (failed.add(orderId)) notifier.send("⚠️ No se pudo crear la entrega digital de la orden #" + orderId + ": " + e.getMessage()
                    + ". Hazlo a mano en la orden.");
            return;
        }
        warmUp(orderId);
    }

    /** Miniaturas de antemano para que la galería abra rápido. */
    public void warmUpLater(Long orderId) {
        executor.submit(() -> warmUp(orderId));
    }

    private void warmUp(Long orderId) {
        for (Map.Entry<Path, String> img : deliveryService.images(orderId)) {
            try {
                deliveryService.imageOf(img.getKey(), img.getValue(), PreviewImageService.Size.THUMB);
            } catch (Exception e) {
                log.debug("Miniatura de entrega {}: {}", img.getValue(), e.getMessage());
            }
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
