package com.happydev.prestockbackend.service;

import com.happydev.prestockbackend.dto.DeliveryDtos.AdminDelivery;
import com.happydev.prestockbackend.dto.DeliveryDtos.AdminDeliveryState;
import com.happydev.prestockbackend.dto.DeliveryDtos.DeliveryFile;
import com.happydev.prestockbackend.dto.DeliveryDtos.PublicDelivery;
import com.happydev.prestockbackend.entity.*;
import com.happydev.prestockbackend.exception.ResourceNotFoundException;
import com.happydev.prestockbackend.repository.CompanyConfigRepository;
import com.happydev.prestockbackend.repository.ServiceOrderDeliveryRepository;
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
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Entrega digital (fase 4): cuando la orden de fotografía está Lista y sin saldo, el cliente ve
 * y descarga los archivos de «4 Final» tal como los dejó el editor (formato y calidad originales),
 * uno a uno o todos en un ZIP. El acceso dura {@code app.delivery.days} días (15) y el estudio
 * puede reactivarlo. El saldo cubierto es obligatorio: no hay forma de saltarlo.
 *
 * <p>Las miniaturas se guardan en {@code <orden>/.web/}, fuera de «4 Final», para que lo que se
 * entrega (o se copia a una USB) sea solo lo del editor.
 */
@Service
public class DeliveryService {

    private static final Logger log = LoggerFactory.getLogger(DeliveryService.class);

    public static final String FINAL = "4 Final";
    static final String CACHE_DIR = ".web";
    /** Saldo por debajo del cual la orden se considera pagada (redondeos), igual que la selección. */
    static final BigDecimal PAID_TOLERANCE = new BigDecimal("1.00");
    private static final Set<String> IMAGE_EXT = Set.of("jpg", "jpeg", "png", "webp", "tif", "tiff");
    private static final Set<String> VIDEO_EXT = Set.of("mp4", "mov", "m4v", "avi", "mkv", "webm");
    private static final Set<String> IGNORED = Set.of(".ds_store", "thumbs.db", "desktop.ini");
    private static final int MAX_DEPTH = 4;
    private static final int MAX_FILES = 5_000;
    /** ZIP a la vez en todo el backend: cada uno ocupa un hilo y el disco del NAS. */
    private static final Semaphore ZIPS = new Semaphore(2);

    private final ServiceOrderDeliveryRepository repository;
    private final ServiceOrderRepository orderRepository;
    private final ServiceOrderSelectionRepository selectionRepository;
    private final ServiceOrderService serviceOrderService;
    private final WorkFolderService workFolderService;
    private final CompanyConfigRepository companyConfigRepository;
    private final DeliveryAccessService access;
    private final PreviewImageService imageService;
    private final StudioNotifier notifier;
    private final String publicUrl;
    private final int defaultDays;

    private ApplicationEventPublisher events = event -> { };

    @Autowired
    void setEvents(ApplicationEventPublisher events) {
        this.events = events;
    }

    public DeliveryService(ServiceOrderDeliveryRepository repository,
                           ServiceOrderRepository orderRepository,
                           ServiceOrderSelectionRepository selectionRepository,
                           ServiceOrderService serviceOrderService,
                           WorkFolderService workFolderService,
                           CompanyConfigRepository companyConfigRepository,
                           DeliveryAccessService access,
                           PreviewImageService imageService,
                           StudioNotifier notifier,
                           @Value("${app.delivery.public-url:}") String publicUrl,
                           @Value("${app.selection.public-url:}") String selectionUrl,
                           @Value("${app.delivery.days:15}") int defaultDays) {
        this.repository = repository;
        this.orderRepository = orderRepository;
        this.selectionRepository = selectionRepository;
        this.serviceOrderService = serviceOrderService;
        this.workFolderService = workFolderService;
        this.companyConfigRepository = companyConfigRepository;
        this.access = access;
        this.imageService = imageService;
        this.notifier = notifier;
        this.publicUrl = resolvePublicUrl(publicUrl, selectionUrl);
        this.defaultDays = defaultDays;
    }

    /** Sin DELIVERY_PUBLIC_URL: la de la selección con /entrega (https://iridiscencia.com/seleccion → /entrega). */
    static String resolvePublicUrl(String deliveryUrl, String selectionUrl) {
        String url = deliveryUrl == null ? "" : deliveryUrl.trim();
        if (url.isEmpty() && selectionUrl != null && selectionUrl.trim().replaceAll("/+$", "").endsWith("/seleccion")) {
            url = selectionUrl.trim().replaceAll("/+$", "").replaceAll("/seleccion$", "/entrega");
        }
        return url.replaceAll("/+$", "");
    }

    public int defaultDays() {
        return defaultDays;
    }

    // ── Administración ─────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public AdminDeliveryState state(Long orderId) {
        ServiceOrder order = order(orderId);
        List<DeliveryFile> files = files(order);
        BigDecimal balance = balance(orderId);
        String blockedBy = blockedBy(order, files, balance);
        AdminDelivery current = repository.findByServiceOrderId(orderId).map(d -> toAdmin(d, null)).orElse(null);
        return new AdminDeliveryState(current, blockedBy == null, blockedBy, files.size(),
                files.stream().mapToLong(DeliveryFile::size).sum(), balance, defaultDays);
    }

    /** ¿Se puede entregar ya? (la usa la automatización antes de crear el acceso) */
    @Transactional(readOnly = true)
    public boolean isEligible(Long orderId) {
        ServiceOrder order = orderRepository.findById(orderId).orElse(null);
        // Automática solo en Lista (en Entregada, a mano); primero lo barato.
        if (order == null || order.getOrderType() != ServiceOrderType.PHOTOGRAPHY
                || !"READY".equals(order.getCurrentStage()) || order.getStatus() == ServiceOrderStatus.CANCELLED) {
            return false;
        }
        return blockedBy(order, files(order), balance(orderId)) == null;
    }

    /** "OS-2026-00077 (Ana María Pérez)" para los avisos al estudio. */
    @Transactional(readOnly = true)
    public String label(Long orderId) {
        return orderRepository.findById(orderId)
                .map(o -> o.getOrderNumber() + " (" + customerName(o) + ")").orElse("#" + orderId);
    }

    /** null si se puede entregar; si no, el motivo para mostrarlo al estudio. */
    @Nullable
    String blockedBy(ServiceOrder order, List<DeliveryFile> files, BigDecimal balance) {
        if (order.getOrderType() != ServiceOrderType.PHOTOGRAPHY) return "Solo las órdenes de fotografía tienen entrega digital.";
        if (order.getStatus() == ServiceOrderStatus.CANCELLED) return "La orden está cancelada.";
        String stage = order.getCurrentStage();
        if (!"READY".equals(stage) && !"DELIVERED".equals(stage)) {
            return "La orden debe estar en «Lista para entregar».";
        }
        if (!workFolderService.isEnabled() || workFolderService.resolve(order.getWorkFolder()) == null) {
            return "La orden no tiene carpeta de trabajo en el NAS.";
        }
        if (files.isEmpty()) return "No hay archivos en «" + FINAL + "».";
        if (balance.compareTo(PAID_TOLERANCE) > 0) {
            return "La orden tiene saldo pendiente (" + money(balance) + "): se entrega con todo pagado.";
        }
        return null;
    }

    /**
     * Genera el acceso o, si ya existe, lo reactiva por {@code days} días desde hoy. Exige la orden
     * lista y pagada. La contraseña: la misma de la selección si la orden la tuvo; si no, una nueva
     * (en claro solo en esta respuesta).
     */
    @Transactional
    public AdminDelivery create(Long orderId, @Nullable Integer days, @Nullable String actor) {
        ServiceOrder order = order(orderId);
        String blocked = blockedBy(order, files(order), balance(orderId));
        if (blocked != null) throw new IllegalStateException(blocked);
        int validDays = days == null ? defaultDays : days;
        LocalDateTime now = LocalDateTime.now();
        String password = null;
        ServiceOrderDelivery d = repository.findByServiceOrderId(orderId).orElse(null);
        if (d == null) {
            d = new ServiceOrderDelivery();
            d.setServiceOrder(order);
            d.setToken(DeliveryAccessService.newToken());
            d.setCreatedBy(actor);
            d.setCreatedAt(now);
            ServiceOrderSelection sel = selectionRepository.findByServiceOrderId(orderId).orElse(null);
            String username = sel != null && sel.getUsername() != null && !sel.getUsername().isBlank()
                    && !repository.existsByUsernameIgnoreCase(sel.getUsername()) ? sel.getUsername() : null;
            d.setUsername(username != null ? username : uniqueUsername(order));
            if (username != null && sel.getPasswordHash() != null) {
                d.setPasswordHash(sel.getPasswordHash()); // misma contraseña que ya conoce el cliente
            } else {
                password = access.newPassword(d);
            }
        }
        d.setRevokedAt(null);
        d.setExpiresAt(now.plusDays(validDays));
        ServiceOrderDelivery saved = repository.save(d);
        events.publishEvent(new DeliveryCreatedEvent(orderId, saved.getId(), access.accessKey(saved), saved.getExpiresAt()));
        return toAdmin(saved, password);
    }

    /** Contraseña nueva (las sesiones abiertas dejan de servir; el enlace directo sigue sirviendo). */
    @Transactional
    public AdminDelivery resetPassword(Long orderId) {
        ServiceOrderDelivery d = repository.findByServiceOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("La orden no tiene entrega digital."));
        String password = access.newPassword(d);
        return toAdmin(repository.save(d), password);
    }

    /** Desactiva el acceso ya (no se borra: queda el historial y la automatización no lo recrea). */
    @Transactional
    public AdminDelivery revoke(Long orderId) {
        ServiceOrderDelivery d = repository.findByServiceOrderId(orderId)
                .orElseThrow(() -> new IllegalStateException("La orden no tiene entrega digital."));
        d.setRevokedAt(LocalDateTime.now());
        return toAdmin(repository.save(d), null);
    }

    // ── Cliente ────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public PublicDelivery view(String token) {
        ServiceOrderDelivery d = open(token);
        ServiceOrder order = d.getServiceOrder();
        List<DeliveryFile> files = files(order);
        return new PublicDelivery(companyName(), order.getTitle(),
                order.getCustomer() != null ? firstWord(order.getCustomer().getFirstName()) : null,
                order.getOrderNumber(), d.getExpiresAt(), files,
                files.stream().mapToLong(DeliveryFile::size).sum(), zipName(order));
    }

    /** Archivo original de «4 Final» (validado contra el listado: sin rutas inventadas). */
    @Transactional(readOnly = true)
    public Path file(String token, String name) {
        ServiceOrderDelivery d = open(token);
        Path folder = folder(d.getServiceOrder());
        if (folder == null || files(d.getServiceOrder()).stream().noneMatch(f -> f.name().equals(name))) {
            throw new ResourceNotFoundException("Archivo", "nombre", name);
        }
        return folder.resolve(FINAL).resolve(name);
    }

    /**
     * Miniatura (thumb) o vista ampliada (view) de un archivo ya validado con {@link #file}, sin
     * marca de agua. No toca la BD (puede tardar: una imagen a la vez en todo el backend).
     */
    public Path imageOf(Path original, String name, PreviewImageService.Size size) throws IOException {
        Path orderFolder = original;
        for (int i = 0; i <= name.split("/").length; i++) orderFolder = orderFolder.getParent();
        Path cached = orderFolder.resolve(CACHE_DIR)
                .resolve(size == PreviewImageService.Size.THUMB ? "miniaturas" : "vista").resolve(name + ".jpg");
        return imageService.resizedTo(original, cached, size);
    }

    /** Imágenes de la entrega (ruta y nombre) para generar las miniaturas de antemano. */
    @Transactional(readOnly = true)
    public List<Map.Entry<Path, String>> images(Long orderId) {
        ServiceOrderDelivery d = repository.findByServiceOrderId(orderId).orElse(null);
        Path folder = d == null ? null : folder(d.getServiceOrder());
        if (folder == null) return List.of();
        return files(d.getServiceOrder()).stream().filter(f -> "IMAGE".equals(f.kind()))
                .map(f -> Map.entry(folder.resolve(FINAL).resolve(f.name()), f.name())).toList();
    }

    /** Cuenta la descarga; la primera avisa al estudio. */
    @Transactional
    public void recordDownload(String token, boolean zip) {
        ServiceOrderDelivery d = open(token);
        LocalDateTime now = LocalDateTime.now();
        boolean first = d.getFirstDownloadAt() == null;
        if (first) d.setFirstDownloadAt(now);
        d.setLastDownloadAt(now);
        if (zip) d.setZipDownloads(d.getZipDownloads() + 1);
        else d.setFileDownloads(d.getFileDownloads() + 1);
        repository.save(d);
        if (first) {
            notifier.send("⬇️ " + customerName(d.getServiceOrder()) + " descargó sus fotos ("
                    + d.getServiceOrder().getOrderNumber() + (zip ? ", todo en ZIP" : "") + ").");
        }
    }

    /** Lo necesario para armar el ZIP, leído en una transacción corta. */
    public record ZipPlan(Path base, List<Path> files, String root, String fileName) {}

    @Transactional(readOnly = true)
    public ZipPlan zipPlan(String token) {
        ServiceOrderDelivery d = open(token);
        Path folder = folder(d.getServiceOrder());
        if (folder == null) throw new ResourceNotFoundException("Entrega", "orden", d.getServiceOrder().getOrderNumber());
        Path base = folder.resolve(FINAL);
        String fileName = zipName(d.getServiceOrder());
        return new ZipPlan(base, files(d.getServiceOrder()).stream().map(f -> base.resolve(f.name())).toList(),
                fileName.replaceAll("\\.zip$", "") + "/", fileName);
    }

    /**
     * Escribe todos los archivos en un ZIP sin comprimir (fotos y videos ya vienen comprimidos:
     * comprimir de nuevo solo gasta CPU del NAS). Zip64 automático para entregas de más de 4 GB.
     * Como mucho dos a la vez en todo el backend.
     */
    public static void writeZip(ZipPlan plan, OutputStream out) throws IOException {
        if (!ZIPS.tryAcquire()) {
            throw new IllegalStateException("Hay otras descargas en curso. Vuelve a intentarlo en unos minutos.");
        }
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.setLevel(Deflater.NO_COMPRESSION);
            byte[] buffer = new byte[64 * 1024];
            for (Path p : plan.files()) {
                ZipEntry entry = new ZipEntry(plan.root() + plan.base().relativize(p).toString().replace('\\', '/'));
                entry.setTime(Files.getLastModifiedTime(p).toMillis());
                zip.putNextEntry(entry);
                try (InputStream in = Files.newInputStream(p)) {
                    int n;
                    while ((n = in.read(buffer)) > 0) zip.write(buffer, 0, n);
                }
                zip.closeEntry();
            }
        } finally {
            ZIPS.release();
        }
    }

    /** Tamaño total de los archivos del plan (para avisar del peso; el ZIP mide un poco más). */
    public static long totalBytes(ZipPlan plan) {
        long total = 0;
        for (Path p : plan.files()) {
            try {
                total += Files.size(p);
            } catch (IOException ignored) {
                // se omite del cálculo
            }
        }
        return total;
    }

    // ── Archivos ───────────────────────────────────────────────────────────

    /** Archivos de «4 Final» (también en subcarpetas), sin ocultos ni basura del sistema. */
    List<DeliveryFile> files(ServiceOrder order) {
        Path folder = folder(order);
        if (folder == null) return List.of();
        Path dir = folder.resolve(FINAL);
        if (!Files.isDirectory(dir)) return List.of();
        List<DeliveryFile> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir, MAX_DEPTH, new FileVisitOption[0])) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> visible(dir.relativize(p)))
                    .limit(MAX_FILES)
                    .forEach(p -> {
                        String rel = dir.relativize(p).toString().replace('\\', '/');
                        long size;
                        try {
                            size = Files.size(p);
                        } catch (IOException e) {
                            return;
                        }
                        out.add(new DeliveryFile(rel, size, kind(rel)));
                    });
        } catch (IOException | java.io.UncheckedIOException e) {
            log.warn("No se pudo leer {}: {}", dir, e.getMessage());
            return List.of();
        }
        out.sort(Comparator.comparing(DeliveryFile::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /** Ninguna parte de la ruta oculta (.algo), de Synology (@eaDir, #recycle) ni basura (Thumbs.db). */
    static boolean visible(Path relative) {
        for (Path part : relative) {
            String n = part.toString();
            if (n.startsWith(".") || n.startsWith("@") || n.startsWith("#") || n.startsWith("~$")
                    || IGNORED.contains(n.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    static String kind(String name) {
        String ext = extension(name);
        return IMAGE_EXT.contains(ext) ? "IMAGE" : VIDEO_EXT.contains(ext) ? "VIDEO" : "OTHER";
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    @Nullable
    private Path folder(ServiceOrder order) {
        return workFolderService.resolve(order.getWorkFolder());
    }

    /** "Iridiscencia - OS-2026-00007 Maria.zip" (sin caracteres que Windows no acepta). */
    String zipName(ServiceOrder order) {
        String first = order.getCustomer() != null ? firstWord(order.getCustomer().getFirstName()) : "";
        String name = (companyName() + " - " + order.getOrderNumber() + (first == null || first.isEmpty() ? "" : " " + first))
                .replaceAll("[\\\\/:*?\"<>|]", "").trim();
        return name + ".zip";
    }

    // ── Comunes ────────────────────────────────────────────────────────────

    /** Para el portal: vigente, no revocada, orden no cancelada. */
    private ServiceOrderDelivery open(String token) {
        ServiceOrderDelivery d = repository.findByToken(token)
                .orElseThrow(() -> new ResourceNotFoundException("Entrega", "enlace", "-"));
        if (d.getRevokedAt() != null || d.getServiceOrder().getStatus() == ServiceOrderStatus.CANCELLED) {
            throw new IllegalStateException("Esta entrega ya no está disponible. Escribe al estudio si necesitas tus fotos.");
        }
        if (d.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new IllegalStateException("El enlace de tus fotos venció. Escríbenos y te lo activamos de nuevo.");
        }
        return d;
    }

    private AdminDelivery toAdmin(ServiceOrderDelivery d, @Nullable String password) {
        LocalDateTime now = LocalDateTime.now();
        boolean sameAsSelection = selectionRepository.findByServiceOrderId(d.getServiceOrder().getId())
                .map(s -> d.getPasswordHash().equals(s.getPasswordHash())).orElse(false);
        String key = d.getId() == null ? null : access.accessKey(d);
        return new AdminDelivery(
                publicUrl.isEmpty() ? d.getUsername() : publicUrl + "/" + d.getUsername(),
                key == null ? null : publicUrl.isEmpty() ? key : publicUrl + "/" + key,
                d.getUsername(), password, sameAsSelection,
                d.getCreatedAt(), d.getExpiresAt(), d.getExpiresAt().isBefore(now), d.getRevokedAt(),
                d.getLockedUntil() != null && d.getLockedUntil().isAfter(now),
                d.getLastLoginAt(), d.getLastLoginMethod(), d.getLastLoginDevice(),
                d.getFirstDownloadAt(), d.getLastDownloadAt(), d.getFileDownloads(), d.getZipDownloads());
    }

    /** "Nathalie Félix" + OS-2026-00013 → "nathalie13" (si la orden no tuvo selección). */
    private String uniqueUsername(ServiceOrder order) {
        String first = order.getCustomer() != null && order.getCustomer().getFirstName() != null
                ? order.getCustomer().getFirstName().trim().split("\\s+")[0] : "";
        String name = Normalizer.normalize(first, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (name.isEmpty()) name = "cliente";
        if (name.length() > 20) name = name.substring(0, 20);
        String digits = order.getOrderNumber() == null ? "" : order.getOrderNumber().replaceAll(".*?(\\d+)$", "$1");
        String number = digits.matches("\\d+") ? String.valueOf(Long.parseLong(digits)) : String.valueOf(order.getId());
        String candidate = name + number;
        for (int i = 2; repository.existsByUsernameIgnoreCase(candidate)
                || selectionRepository.existsByUsernameIgnoreCase(candidate); i++) {
            candidate = name + number + "-" + i;
        }
        return candidate;
    }

    private BigDecimal balance(Long orderId) {
        BigDecimal b = serviceOrderService.findById(orderId).balance();
        return b == null ? BigDecimal.ZERO : b;
    }

    private ServiceOrder order(Long id) {
        return orderRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("Orden de servicio", "id", id));
    }

    private String companyName() {
        return companyConfigRepository.findFirstByOrderByIdAsc()
                .map(c -> c.getNombreComercial() != null && !c.getNombreComercial().isBlank() ? c.getNombreComercial() : c.getRazonSocial())
                .filter(n -> n != null && !n.isBlank())
                .orElse("Estudio");
    }

    @Nullable
    private static String firstWord(@Nullable String s) {
        return s == null || s.isBlank() ? null : s.trim().split("\\s+")[0];
    }

    static String customerName(@Nullable ServiceOrder order) {
        if (order == null || order.getCustomer() == null) return "El cliente";
        Customer c = order.getCustomer();
        return (c.getFirstName() + " " + Objects.toString(c.getLastName(), "")).replace(" -", "").trim();
    }

    private static String money(BigDecimal amount) {
        return "RD$" + String.format(Locale.US, "%,.2f", amount);
    }
}
