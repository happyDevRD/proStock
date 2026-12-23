package com.happydev.prestockbackend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.happydev.prestockbackend.dto.AddServiceOrderItemRequest;
import com.happydev.prestockbackend.dto.AdvanceStageRequest;
import com.happydev.prestockbackend.dto.SelectionDtos.AdminSelection;
import com.happydev.prestockbackend.dto.SelectionDtos.PublicSelection;
import com.happydev.prestockbackend.dto.SelectionDtos.SelectionSuggestion;
import com.happydev.prestockbackend.entity.*;
import com.happydev.prestockbackend.exception.ResourceNotFoundException;
import com.happydev.prestockbackend.repository.CompanyConfigRepository;
import com.happydev.prestockbackend.repository.ProductRepository;
import com.happydev.prestockbackend.repository.ServiceOrderItemRepository;
import com.happydev.prestockbackend.repository.ServiceOrderRepository;
import com.happydev.prestockbackend.repository.ServiceOrderSelectionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Selección de fotos por el cliente desde la web (fase 3).
 *
 * <p>Administración genera un enlace privado (token aleatorio) cuando la orden está en
 * Selección. El cliente ve las previas de "2 Seleccion", marca sus favoritas (se guardan
 * como borrador) y confirma. Al confirmar: las fotos extra se agregan a la orden, los
 * originales de "1 Camara" con el mismo nombre se enlazan en "3 Edicion" (hardlinks, sin
 * ocupar espacio), se escribe SELECCION.txt y la orden pasa a Edición.
 */
@Service
public class SelectionService {

    private static final Logger log = LoggerFactory.getLogger(SelectionService.class);

    static final String PREVIEWS = "2 Seleccion";
    static final String CAMERA = "1 Camara";
    static final String EDITING = "3 Edicion";
    static final String EXTRAS_DIR = "Adicionales";
    static final String CLIENT_ACTOR = "cliente (web)";
    public static final String EXTRA_NONE = "NONE";
    public static final String EXTRA_PENDING = "PENDING";
    public static final String EXTRA_APPROVED = "APPROVED";
    public static final String EXTRA_REJECTED = "REJECTED";
    /** Saldo por debajo del cual la orden se considera pagada (redondeos). */
    private static final BigDecimal PAID_TOLERANCE = new BigDecimal("1.00");
    private static final Set<String> IMAGE_EXT = Set.of("jpg", "jpeg", "png", "webp");
    /** "25 fotos digitales", "8 fotos impresas y digitales" → 25, 8 */
    private static final Pattern INCLUDED_PHOTOS = Pattern.compile("(\\d+)\\s+fotos?\\b", Pattern.CASE_INSENSITIVE);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("dd/MM/yyyy hh:mm a", new Locale("es", "DO"));

    private final ServiceOrderSelectionRepository selectionRepository;
    private final ServiceOrderRepository orderRepository;
    private final ServiceOrderItemRepository itemRepository;
    private final ProductRepository productRepository;
    private final CompanyConfigRepository companyConfigRepository;
    private final ServiceOrderService serviceOrderService;
    private final WorkFolderService workFolderService;
    private final ObjectMapper objectMapper;
    private final String publicUrl;
    private final String extraSku;
    private final String watermark;
    private final StudioNotifier notifier;

    /** Por setter para no tocar los constructores que usan las pruebas; sin Spring no publica nada. */
    private ApplicationEventPublisher events = event -> { };

    @Autowired
    void setEvents(ApplicationEventPublisher events) {
        this.events = events;
    }

    private SelectionAccessService access;

    @Autowired
    void setAccess(SelectionAccessService access) {
        this.access = access;
    }

    public SelectionService(ServiceOrderSelectionRepository selectionRepository,
                            ServiceOrderRepository orderRepository,
                            ServiceOrderItemRepository itemRepository,
                            ProductRepository productRepository,
                            CompanyConfigRepository companyConfigRepository,
                            ServiceOrderService serviceOrderService,
                            WorkFolderService workFolderService,
                            ObjectMapper objectMapper,
                            @Value("${app.selection.public-url:}") String publicUrl,
                            @Value("${app.selection.extra-sku:ADI-FOTO-DIG}") String extraSku,
                            @Value("${app.selection.watermark:}") String watermark,
                            StudioNotifier notifier) {
        this.selectionRepository = selectionRepository;
        this.orderRepository = orderRepository;
        this.itemRepository = itemRepository;
        this.productRepository = productRepository;
        this.companyConfigRepository = companyConfigRepository;
        this.serviceOrderService = serviceOrderService;
        this.workFolderService = workFolderService;
        this.objectMapper = objectMapper;
        this.publicUrl = publicUrl.replaceAll("/+$", "");
        this.extraSku = extraSku;
        this.watermark = watermark.trim();
        this.notifier = notifier;
    }

    /**
     * Texto de la marca de agua de las previas: el configurado, o el nombre del estudio.
     * "off" la desactiva.
     */
    @Transactional(readOnly = true)
    @Nullable
    public String watermarkText() {
        if ("off".equalsIgnoreCase(watermark)) return null;
        return watermark.isEmpty() ? companyName() : watermark;
    }

    // ── Administración ──────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public SelectionSuggestion suggest(Long orderId) {
        ServiceOrder order = order(orderId);
        Path folder = workFolderService.resolve(order.getWorkFolder());
        return new SelectionSuggestion(suggestedQuota(orderId), folder == null ? 0 : previews(folder).size(),
                extraProduct().map(this::inclusivePrice).orElse(null), quotaSource(orderId));
    }

    @Transactional(readOnly = true)
    @Nullable
    public AdminSelection get(Long orderId) {
        return selectionRepository.findByServiceOrderId(orderId).map(this::toAdmin).orElse(null);
    }

    /** Crea el enlace o lo regenera (nuevo token: el anterior deja de servir). Conserva lo ya marcado. */
    @Transactional
    public AdminSelection create(Long orderId, int quota, int expiresInDays, @Nullable String actor) {
        ServiceOrder order = order(orderId);
        if (order.getOrderType() != ServiceOrderType.PHOTOGRAPHY || !"SELECTION".equals(order.getCurrentStage())) {
            throw new IllegalStateException("El enlace de selección se genera cuando la orden está en Selección.");
        }
        Path folder = workFolderService.resolve(order.getWorkFolder());
        if (folder == null || previews(folder).isEmpty()) {
            throw new IllegalStateException("No hay previas en «" + PREVIEWS + "». Exporta ahí las fotos en JPG para que el cliente las vea.");
        }
        ServiceOrderSelection sel = selectionRepository.findByServiceOrderId(orderId).orElseGet(() -> {
            ServiceOrderSelection s = new ServiceOrderSelection();
            s.setServiceOrder(order);
            return s;
        });
        if (sel.getSubmittedAt() != null) {
            throw new IllegalStateException("El cliente ya confirmó su selección.");
        }
        sel.setToken(newToken());
        sel.setCreatedAt(LocalDateTime.now());
        sel.setQuota(quota);
        sel.setExpiresAt(LocalDateTime.now().plusDays(expiresInDays));
        sel.setExtraProduct(extraProduct().orElse(null));
        sel.setCreatedBy(actor);
        SelectionAccessService.Credentials credentials = access.assign(sel);
        ServiceOrderSelection saved = selectionRepository.save(sel);
        events.publishEvent(new SelectionLinkCreatedEvent(orderId, saved.getToken(), saved.getUsername(),
                access.accessKey(saved)));
        return toAdmin(saved, credentials.password());
    }

    /** Contraseña nueva (la anterior y sus sesiones dejan de servir). Devuelve la contraseña en claro una sola vez. */
    @Transactional
    public AdminSelection resetPassword(Long orderId) {
        ServiceOrderSelection sel = selectionRepository.findByServiceOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("La orden no tiene acceso de selección."));
        SelectionAccessService.Credentials credentials = access.assign(sel);
        return toAdmin(selectionRepository.save(sel), credentials.password());
    }

    /**
     * Reabre una selección ya confirmada para que el cliente vuelva a elegir: cambiar sus fotos o
     * agregar más. Fija el piso mínimo (cupo del paquete + adicionales ya facturados) que el cliente
     * no podrá bajar, genera token y contraseña nuevos (el acceso anterior deja de servir), reenvía
     * el acceso y devuelve la orden a Selección. <b>No revierte ningún cobro ya hecho</b>: la línea de
     * adicionales ya facturados queda en la orden y cuenta para el piso.
     *
     * @param keepPrevious conserva lo ya marcado como borrador (true) o lo limpia para empezar de
     *                     cero (false); el piso se mantiene en ambos casos
     */
    @Transactional
    public AdminSelection reopen(Long orderId, boolean keepPrevious, int expiresInDays, @Nullable String actor) {
        ServiceOrderSelection sel = selectionRepository.findByServiceOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("La orden no tiene una selección que reabrir."));
        ServiceOrder order = sel.getServiceOrder();
        if (sel.getSubmittedAt() == null) {
            throw new IllegalStateException("La selección todavía no se ha confirmado; no hay nada que reabrir.");
        }
        if (SelectionAccessService.closed(order)) {
            throw new IllegalStateException("La orden ya fue entregada o cancelada; no se puede reabrir la selección.");
        }
        if (order.getOrderType() != ServiceOrderType.PHOTOGRAPHY
                || !("EDITING".equals(order.getCurrentStage()) || "READY".equals(order.getCurrentStage()))) {
            throw new IllegalStateException("Solo se puede reabrir la selección de una orden en Edición o Lista para entregar.");
        }

        // Piso = cupo del paquete + lo ya confirmado y facturado, sin contar los adicionales rechazados.
        // Monótono: nunca baja entre reaperturas sucesivas.
        int rejected = EXTRA_REJECTED.equals(sel.getExtraStatus()) ? sel.getExtraCount() : 0;
        int confirmedPaid = Math.max(sel.getQuota(), selected(sel).size() - rejected);
        int floor = Math.max(sel.getMinSelection(), confirmedPaid);
        sel.setMinSelection(floor);

        // Nueva ronda: se reabre el borrador y se limpian los adicionales de la ronda anterior. No se
        // toca el cobro ya facturado (la línea de adicionales queda en la orden, cuenta para el piso).
        sel.setSubmittedAt(null);
        sel.setExtraStatus(EXTRA_NONE);
        sel.setExtraCount(0);
        sel.setExtraFiles("[]");
        sel.setExtraItemId(null);
        sel.setExtraDecidedAt(null);
        sel.setExtraDecidedBy(null);
        sel.setExtraNotes(null);
        if (!keepPrevious) {
            sel.setSelectedFiles("[]");
        }

        // Acceso nuevo (token + contraseña): el enlace y las sesiones anteriores dejan de servir.
        sel.setToken(newToken());
        sel.setCreatedAt(LocalDateTime.now());
        sel.setExpiresAt(LocalDateTime.now().plusDays(expiresInDays));
        sel.setExtraProduct(extraProduct().orElse(null));
        sel.setCreatedBy(actor);
        SelectionAccessService.Credentials credentials = access.assign(sel);
        ServiceOrderSelection saved = selectionRepository.save(sel);
        events.publishEvent(new SelectionLinkCreatedEvent(orderId, saved.getToken(), saved.getUsername(),
                access.accessKey(saved)));

        // Devuelve la orden a Selección (retroceso de etapa, fuera del avance normal del pipeline).
        serviceOrderService.reopenToSelection(orderId,
                "Selección reabierta" + (keepPrevious ? " conservando lo ya elegido" : " para empezar de cero")
                        + " (mínimo " + floor + " foto(s)).", actor);
        notifier.send("Selección reabierta: " + order.getOrderNumber() + customerSuffix(order)
                + " — el cliente puede volver a elegir (mínimo " + floor + " foto(s)). Se le reenvió el acceso.");
        return toAdmin(saved, credentials.password());
    }

    /** Órdenes con fotos adicionales esperando autorización (bandeja de la secretaria). */
    @Transactional(readOnly = true)
    public List<AdminSelection> pendingExtras() {
        return selectionRepository.findByExtraStatusOrderBySubmittedAtAsc(EXTRA_PENDING).stream()
                .map(this::toAdmin).toList();
    }

    /**
     * Autoriza las fotos adicionales: sus originales pasan a "3 Edicion/Adicionales" para el
     * editor. Exige el saldo de la orden cubierto, salvo {@code force} (administración).
     */
    @Transactional
    public AdminSelection approveExtras(Long orderId, boolean force, @Nullable String actor) {
        ServiceOrderSelection sel = pendingSelection(orderId);
        BigDecimal balance = balance(orderId);
        if (!force && balance.compareTo(PAID_TOLERANCE) > 0) {
            throw new IllegalStateException("La orden todavía debe " + money(balance)
                    + ". Registra el pago de las fotos adicionales antes de autorizarlas.");
        }
        List<String> extras = list(sel.getExtraFiles());
        Path folder = folderOf(sel);
        List<String> missing = linkOriginals(folder, folder.resolve(EDITING).resolve(EXTRAS_DIR), extras, sel);
        sel.setExtraStatus(EXTRA_APPROVED);
        sel.setExtraDecidedAt(LocalDateTime.now());
        sel.setExtraDecidedBy(actor);
        sel.setExtraNotes(force && balance.compareTo(PAID_TOLERANCE) > 0 ? "Autorizadas con saldo pendiente de " + money(balance) : null);
        selectionRepository.save(sel);
        writeSummary(folder.resolve(EDITING), list(sel.getSelectedFiles()), sel, missing);
        ServiceOrder order = sel.getServiceOrder();
        serviceOrderService.addNote(orderId, new com.happydev.prestockbackend.dto.AddNoteRequest(
                extras.size() + " foto(s) adicional(es) autorizada(s)" + (sel.getExtraNotes() != null ? " — " + sel.getExtraNotes() : "")
                        + ". Están en «" + EDITING + "/" + EXTRAS_DIR + "».", true), actor);
        notifier.send("Adicionales autorizadas: " + order.getOrderNumber() + customerSuffix(order) + " — "
                + extras.size() + " foto(s) listas para edición en «" + EDITING + "/" + EXTRAS_DIR + "».");
        return toAdmin(sel);
    }

    /** Rechaza las adicionales (el cliente no las pagó o desistió): se quita su cobro de la orden. */
    @Transactional
    public AdminSelection rejectExtras(Long orderId, @Nullable String reason, @Nullable String actor) {
        ServiceOrderSelection sel = pendingSelection(orderId);
        if (sel.getExtraItemId() != null) {
            serviceOrderService.removeItem(orderId, sel.getExtraItemId());
            sel.setExtraItemId(null);
        }
        sel.setExtraStatus(EXTRA_REJECTED);
        sel.setExtraDecidedAt(LocalDateTime.now());
        sel.setExtraDecidedBy(actor);
        sel.setExtraNotes(reason == null || reason.isBlank() ? null : reason.trim());
        selectionRepository.save(sel);
        Path folder = workFolderService.resolve(sel.getServiceOrder().getWorkFolder());
        if (folder != null) writeSummary(folder.resolve(EDITING), list(sel.getSelectedFiles()), sel, List.of());
        serviceOrderService.addNote(orderId, new com.happydev.prestockbackend.dto.AddNoteRequest(
                "Fotos adicionales no autorizadas" + (sel.getExtraNotes() != null ? ": " + sel.getExtraNotes() : "")
                        + ". Se quitó su cobro de la orden.", true), actor);
        return toAdmin(sel);
    }

    private ServiceOrderSelection pendingSelection(Long orderId) {
        ServiceOrderSelection sel = selectionRepository.findByServiceOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("La orden no tiene selección del cliente."));
        if (!EXTRA_PENDING.equals(sel.getExtraStatus())) {
            throw new IllegalStateException("La orden no tiene fotos adicionales pendientes de autorizar.");
        }
        return sel;
    }

    private BigDecimal balance(Long orderId) {
        BigDecimal b = serviceOrderService.findById(orderId).balance();
        return b == null ? BigDecimal.ZERO : b;
    }

    private static String money(BigDecimal amount) {
        return "RD$" + String.format(Locale.US, "%,.2f", amount);
    }

    private static String customerSuffix(ServiceOrder order) {
        Customer c = order.getCustomer();
        return c == null ? "" : " (" + (c.getFirstName() + " " + Optional.ofNullable(c.getLastName()).orElse("")).trim() + ")";
    }

    @Transactional
    public void revoke(Long orderId) {
        selectionRepository.findByServiceOrderId(orderId).ifPresent(sel -> {
            if (sel.getSubmittedAt() != null) {
                throw new IllegalStateException("El cliente ya confirmó su selección; no se puede anular el enlace.");
            }
            selectionRepository.delete(sel);
        });
    }

    // ── Cliente (público, por token) ────────────────────────────────────────

    @Transactional(readOnly = true)
    public PublicSelection view(String token) {
        ServiceOrderSelection sel = open(token, false);
        ServiceOrder order = sel.getServiceOrder();
        Path folder = folderOf(sel);
        Customer c = order.getCustomer();
        return new PublicSelection(
                companyName(),
                order.getTitle(),
                c != null && c.getFirstName() != null ? c.getFirstName().trim().split("\\s+")[0] : null,
                sel.getQuota(),
                sel.getExtraProduct() != null ? inclusivePrice(sel.getExtraProduct()) : null,
                previews(folder),
                selected(sel),
                sel.getSubmittedAt() != null,
                sel.getExpiresAt(),
                list(sel.getExtraFiles()),
                sel.getExtraStatus(),
                sel.getMinSelection());
    }

    /** Archivo de previa para mostrar; valida que el nombre sea uno de la carpeta (sin rutas). */
    @Transactional(readOnly = true)
    public Path preview(String token, String name) {
        ServiceOrderSelection sel = open(token, false);
        Path folder = folderOf(sel);
        if (!previews(folder).contains(name)) {
            throw new ResourceNotFoundException("Foto", "nombre", name);
        }
        return folder.resolve(PREVIEWS).resolve(name);
    }

    @Transactional
    public PublicSelection saveDraft(String token, List<String> names) {
        ServiceOrderSelection sel = open(token, true);
        sel.setSelectedFiles(json(validNames(sel, names)));
        selectionRepository.save(sel);
        return view(token);
    }

    /**
     * Confirma la selección. Si hay más fotos que el cupo, exige {@code acceptExtra}
     * (el cliente vio el costo) y agrega las extra a la orden.
     */
    @Transactional
    public PublicSelection submit(String token, List<String> names, boolean acceptExtra) {
        ServiceOrderSelection sel = open(token, true);
        List<String> chosen = validNames(sel, names);
        if (chosen.isEmpty()) {
            throw new IllegalArgumentException("Elige al menos una foto.");
        }
        // Selección reabierta: no puede bajar del piso ya incluido/pagado (sí cambiar o agregar).
        int floor = sel.getMinSelection();
        if (floor > 0 && chosen.size() < floor) {
            throw new IllegalArgumentException("No puedes seleccionar menos de " + floor
                    + " foto(s): son las ya incluidas y pagadas. Puedes cambiarlas por otras o agregar más.");
        }
        // Una foto es un adicional NUEVO (a cobrar) solo si pasa del cupo del paquete y del piso ya
        // pagado: así nunca se recobran los adicionales ya facturados de una ronda anterior.
        int chargeThreshold = Math.max(sel.getQuota(), floor);
        int extra = Math.max(0, chosen.size() - chargeThreshold);
        if (extra > 0 && sel.getExtraProduct() == null) {
            throw new IllegalArgumentException("Puedes elegir hasta " + chargeThreshold + " fotos.");
        }
        if (extra > 0 && !acceptExtra) {
            throw new IllegalStateException("Elegiste " + extra + " foto(s) extra. Confirma que aceptas el costo adicional.");
        }
        ServiceOrder order = sel.getServiceOrder();
        // El orden de la lista es el orden en que el cliente marcó: las primeras hasta el umbral ya
        // pagado (cupo del paquete, o el piso al reabrir) son las incluidas; el resto, adicionales.
        List<String> included = chosen.subList(0, Math.min(chosen.size(), chargeThreshold));
        List<String> extras = chosen.subList(included.size(), chosen.size());
        sel.setSelectedFiles(json(chosen));
        sel.setSubmittedAt(LocalDateTime.now());
        sel.setExtraCount(extra);
        sel.setExtraFiles(json(extras));
        sel.setExtraStatus(extra > 0 ? EXTRA_PENDING : EXTRA_NONE);

        if (extra > 0) {
            Product p = sel.getExtraProduct();
            var item = serviceOrderService.addItem(order.getId(), new AddServiceOrderItemRequest(
                    p.getId(), extra, basePrice(p), "Fotos adicionales elegidas por el cliente en la web"));
            sel.setExtraItemId(item != null ? item.id() : null);
        }
        selectionRepository.save(sel);
        prepareEditingFolder(folderOf(sel), included, sel);
        notifier.send("Selección confirmada: " + order.getOrderNumber() + customerSuffix(order)
                + " eligió " + included.size() + " foto(s) del paquete"
                + (extra > 0 ? " y " + extra + " adicional(es) — pendientes de pago y autorización en ProStock" : "")
                + ". Las del paquete ya están en «4 En edicion».");
        serviceOrderService.advanceStage(order.getId(), new AdvanceStageRequest("EDITING", ServiceOrderStatus.IN_PROGRESS,
                "Selección confirmada por el cliente: " + included.size() + " foto(s) del paquete"
                        + (extra > 0 ? ", " + extra + " adicional(es) pendientes de autorizar" : "")),
                CLIENT_ACTOR);
        return view(token);
    }

    // ── Carpeta ─────────────────────────────────────────────────────────────

    /**
     * Enlaza en "3 Edicion" los originales de cámara con el mismo nombre que cada previa
     * incluida (IMG_0001.jpg → IMG_0001.CR3 y IMG_0001.JPG); si no hay original, la previa.
     * Errores de disco no deshacen la confirmación: quedan en el log y en SELECCION.txt.
     */
    void prepareEditingFolder(Path folder, List<String> included, ServiceOrderSelection sel) {
        List<String> missing = linkOriginals(folder, folder.resolve(EDITING), included, sel);
        writeSummary(folder.resolve(EDITING), list(sel.getSelectedFiles()), sel, missing);
    }

    /** Enlaza los originales de {@code names} en {@code target}; devuelve las que no tenían original. */
    private List<String> linkOriginals(Path folder, Path target, List<String> names, ServiceOrderSelection sel) {
        List<String> missing = new ArrayList<>();
        try {
            Files.createDirectories(target);
            Map<String, List<Path>> originals = indexByBaseName(folder.resolve(CAMERA));
            for (String name : names) {
                List<Path> sources = originals.getOrDefault(baseName(name), List.of());
                if (sources.isEmpty()) {
                    missing.add(name);
                    sources = List.of(folder.resolve(PREVIEWS).resolve(name));
                }
                boolean ambiguous = sources.stream().map(Path::getFileName).distinct().count() < sources.size();
                for (Path src : sources) {
                    String file = ambiguous ? src.getParent().getFileName() + " - " + src.getFileName() : src.getFileName().toString();
                    link(src, target.resolve(file));
                }
            }
        } catch (IOException e) {
            log.warn("No se pudo preparar {} para {}: {}", target, sel.getServiceOrder().getOrderNumber(), e.getMessage());
        }
        return missing;
    }

    private static Map<String, List<Path>> indexByBaseName(Path camera) throws IOException {
        if (!Files.isDirectory(camera)) return Map.of();
        try (var paths = Files.walk(camera)) {
            return paths.filter(Files::isRegularFile)
                    .filter(p -> !p.toString().contains("@eaDir") && !p.getFileName().toString().startsWith("."))
                    .collect(Collectors.groupingBy(p -> baseName(p.getFileName().toString())));
        }
    }

    private static void link(Path src, Path target) throws IOException {
        if (Files.exists(target)) return;
        try {
            Files.createLink(target, src);
        } catch (UnsupportedOperationException | IOException e) {
            Files.copy(src, target, StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    private void writeSummary(Path editing, List<String> chosen, ServiceOrderSelection sel, List<String> missing) {
        List<String> extras = list(sel.getExtraFiles());
        List<String> included = chosen.stream().filter(n -> !extras.contains(n)).toList();
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("Selección del cliente — ").append(sel.getServiceOrder().getOrderNumber()).append("\r\n");
        sb.append("Confirmada: ").append(sel.getSubmittedAt().format(DATE_TIME)).append("\r\n");
        sb.append("Fotos del paquete: ").append(included.size()).append(" de ").append(sel.getQuota()).append("\r\n\r\n");
        included.forEach(n -> sb.append("  ").append(n).append("\r\n"));
        if (!extras.isEmpty()) {
            String state = switch (sel.getExtraStatus()) {
                case EXTRA_APPROVED -> "AUTORIZADAS — en la carpeta «" + EXTRAS_DIR + "»";
                case EXTRA_REJECTED -> "NO AUTORIZADAS — no editar";
                default -> "PENDIENTES de pago y autorización — todavía no editar";
            };
            sb.append("\r\nFotos adicionales: ").append(extras.size()).append(" (").append(state).append(")\r\n");
            extras.forEach(n -> sb.append("  ").append(n).append("\r\n"));
        }
        if (!missing.isEmpty()) {
            sb.append("\r\nSin original en «").append(CAMERA).append("» (se copió la previa):\r\n");
            missing.forEach(n -> sb.append("  ").append(n).append("\r\n"));
        }
        try {
            Files.createDirectories(editing);
            Files.writeString(editing.resolve("SELECCION.txt"), sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("No se pudo escribir SELECCION.txt en {}: {}", editing, e.getMessage());
        }
    }

    // ── Apoyo ───────────────────────────────────────────────────────────────

    /** «Combo XV Años 1: 5 fotos» (y «2 × …» si hay más de uno); null si ningún combo indica fotos. */
    @Nullable String quotaSource(Long orderId) {
        List<String> parts = new ArrayList<>();
        for (ServiceOrderItem item : itemRepository.findByServiceOrderIdOrderByPositionAscCreatedAtAsc(orderId)) {
            String text = Optional.ofNullable(item.getProduct().getDescription()).orElse("") + " " + item.getProduct().getName();
            Matcher m = INCLUDED_PHOTOS.matcher(text);
            if (m.find() && !extraSku.equalsIgnoreCase(item.getProduct().getSku())) {
                parts.add((item.getQuantity() > 1 ? item.getQuantity() + " × " : "") + item.getProduct().getName()
                        + ": " + m.group(1) + " fotos");
            }
        }
        return parts.isEmpty() ? null : String.join(" + ", parts);
    }

    /** Fotos incluidas según los combos de la orden: "25 fotos digitales" × cantidad. */
    int suggestedQuota(Long orderId) {
        int total = 0;
        for (ServiceOrderItem item : itemRepository.findByServiceOrderIdOrderByPositionAscCreatedAtAsc(orderId)) {
            String text = Optional.ofNullable(item.getProduct().getDescription()).orElse("") + " " + item.getProduct().getName();
            Matcher m = INCLUDED_PHOTOS.matcher(text);
            if (m.find() && !extraSku.equalsIgnoreCase(item.getProduct().getSku())) {
                total += Integer.parseInt(m.group(1)) * item.getQuantity();
            }
        }
        return total;
    }

    static List<String> previews(Path folder) {
        Path dir = folder.resolve(PREVIEWS);
        if (!Files.isDirectory(dir)) return List.of();
        try (var files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> !n.startsWith(".") && IMAGE_EXT.contains(extension(n)))
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private ServiceOrderSelection open(String token, boolean forWriting) {
        ServiceOrderSelection sel = selectionRepository.findByToken(token)
                .orElseThrow(() -> new ResourceNotFoundException("Selección", "enlace", "-"));
        if (sel.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new IllegalStateException("Este enlace venció. Pide uno nuevo al estudio.");
        }
        if (forWriting && sel.getSubmittedAt() != null) {
            throw new IllegalStateException("Ya confirmaste tu selección. Si necesitas cambiarla, escribe al estudio.");
        }
        return sel;
    }

    private Path folderOf(ServiceOrderSelection sel) {
        Path folder = workFolderService.resolve(sel.getServiceOrder().getWorkFolder());
        if (folder == null) throw new IllegalStateException("Las fotos no están disponibles en este momento.");
        return folder;
    }

    private List<String> validNames(ServiceOrderSelection sel, List<String> names) {
        Set<String> available = new HashSet<>(previews(folderOf(sel)));
        return names.stream().distinct().filter(available::contains).toList();
    }

    private List<String> selected(ServiceOrderSelection sel) {
        return list(sel.getSelectedFiles());
    }

    private List<String> list(String json) {
        try {
            return json == null ? List.of() : objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private String json(List<String> names) {
        try {
            return objectMapper.writeValueAsString(names);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private Optional<Product> extraProduct() {
        return productRepository.findBySku(extraSku)
                .filter(p -> p.getStatus() == null || p.getStatus() == ProductStatus.ACTIVE);
    }

    private boolean pricesIncludeItbis() {
        return companyConfigRepository.findFirstByOrderByIdAsc().map(CompanyConfig::isPreciosIncluyenItbis).orElse(false);
    }

    private BigDecimal rate(Product p) {
        return p.getIndicadorFacturacion() != null ? p.getIndicadorFacturacion().getRate() : BigDecimal.ZERO;
    }

    /** Precio que paga el cliente (con ITBIS). */
    BigDecimal inclusivePrice(Product p) {
        BigDecimal price = p.getSellingPrice();
        return pricesIncludeItbis() ? price : price.multiply(BigDecimal.ONE.add(rate(p))).setScale(2, RoundingMode.HALF_UP);
    }

    /** Precio base que guardan las líneas de la orden (sin ITBIS), como hace la interfaz. */
    BigDecimal basePrice(Product p) {
        BigDecimal price = p.getSellingPrice();
        return pricesIncludeItbis() ? price.divide(BigDecimal.ONE.add(rate(p)), 2, RoundingMode.HALF_UP) : price;
    }

    private String companyName() {
        return companyConfigRepository.findFirstByOrderByIdAsc()
                .map(c -> c.getNombreComercial() != null && !c.getNombreComercial().isBlank() ? c.getNombreComercial() : c.getRazonSocial())
                .orElse("El estudio");
    }

    private AdminSelection toAdmin(ServiceOrderSelection sel) {
        return toAdmin(sel, null);
    }

    private AdminSelection toAdmin(ServiceOrderSelection sel, @Nullable String password) {
        Path folder = workFolderService.resolve(sel.getServiceOrder().getWorkFolder());
        ServiceOrder order = sel.getServiceOrder();
        boolean pending = EXTRA_PENDING.equals(sel.getExtraStatus());
        BigDecimal balance = pending ? balance(order.getId()) : null;
        String user = sel.getUsername();
        return new AdminSelection(
                publicUrl.isEmpty() ? (user != null ? user : "") : publicUrl + (user != null ? "/" + user : ""),
                sel.getQuota(),
                sel.getExpiresAt(),
                sel.getExpiresAt().isBefore(LocalDateTime.now()),
                folder == null ? 0 : previews(folder).size(),
                selected(sel).size(),
                sel.getSubmittedAt(),
                sel.getExtraCount(),
                sel.getExtraProduct() != null ? inclusivePrice(sel.getExtraProduct()) : null,
                selected(sel),
                sel.getCreatedAt(),
                sel.getUpdatedAt(),
                user,
                password,
                sel.getLastLoginAt(),
                sel.getLockedUntil() != null && sel.getLockedUntil().isAfter(LocalDateTime.now()),
                sel.getExtraStatus(),
                list(sel.getExtraFiles()),
                sel.getExtraDecidedAt(),
                sel.getExtraDecidedBy(),
                sel.getExtraNotes(),
                balance,
                pending && balance.compareTo(PAID_TOLERANCE) <= 0,
                order.getId(),
                order.getOrderNumber(),
                order.getCustomer() != null
                        ? (order.getCustomer().getFirstName() + " " + Optional.ofNullable(order.getCustomer().getLastName()).orElse("")).trim()
                        : null,
                accessUrl(sel),
                sel.getLastLoginMethod(),
                sel.getLastLoginDevice(),
                sel.getMinSelection());
    }

    /** Enlace directo para mandarle al cliente; null si el acceso ya no puede abrirse así. */
    private @Nullable String accessUrl(ServiceOrderSelection sel) {
        if (sel.getId() == null || sel.getToken() == null || sel.getPasswordHash() == null || access == null) return null;
        if (SelectionAccessService.closed(sel.getServiceOrder())) return null;
        String key = access.accessKey(sel);
        return publicUrl.isEmpty() ? key : publicUrl + "/" + key;
    }

    private ServiceOrder order(Long id) {
        return orderRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("ServiceOrder", "id", id));
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String baseName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return (dot > 0 ? fileName.substring(0, dot) : fileName).toLowerCase(Locale.ROOT);
    }

    private static String extension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }
}
