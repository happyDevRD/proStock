package com.happydev.prestockbackend.service;

import com.happydev.prestockbackend.entity.ServiceOrder;
import com.happydev.prestockbackend.entity.ServiceOrderDelivery;
import com.happydev.prestockbackend.entity.ServiceOrderStatus;
import com.happydev.prestockbackend.repository.ServiceOrderDeliveryRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;

/**
 * Acceso del cliente a su entrega digital. Mismo esquema que la selección
 * ({@link SelectionAccessService}): usuario y contraseña de 6 dígitos con bloqueo tras
 * {@value #MAX_ATTEMPTS} intentos, enlace directo firmado ({@code e_<id>_<firma>}) para el botón
 * del WhatsApp y sesión firmada en cookie HttpOnly. Secreto distinto al de la selección: una
 * sesión de un portal no sirve en el otro.
 *
 * <p>El acceso deja de servir al vencer, al revocarlo o si la orden se cancela. A diferencia de la
 * selección, sigue sirviendo después de entregada la orden (hasta que vence).
 */
@Service
public class DeliveryAccessService {

    static final int MAX_ATTEMPTS = 5;
    static final Duration LOCK = Duration.ofMinutes(15);
    public static final Duration SESSION = Duration.ofHours(12);
    private static final String KEY_PREFIX = "e_";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    private final ServiceOrderDeliveryRepository repository;
    private final PasswordEncoder passwordEncoder;
    private final byte[] secret;
    private final Clock clock;
    private StudioNotifier notifier;

    @Autowired
    public DeliveryAccessService(ServiceOrderDeliveryRepository repository, PasswordEncoder passwordEncoder,
                                 @Value("${app.security.jwt.secret}") String secret) {
        this(repository, passwordEncoder, secret, Clock.systemDefaultZone());
    }

    DeliveryAccessService(ServiceOrderDeliveryRepository repository, PasswordEncoder passwordEncoder,
                          String secret, Clock clock) {
        this.repository = repository;
        this.passwordEncoder = passwordEncoder;
        this.secret = ("delivery:" + secret).getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
    }

    @Autowired(required = false)
    void setNotifier(StudioNotifier notifier) {
        this.notifier = notifier;
    }

    public record Login(String session, String username) {}

    // ── Credenciales ───────────────────────────────────────────────────────

    /** Contraseña nueva de 6 dígitos; devuelve la contraseña en claro (se muestra una sola vez). */
    public String newPassword(ServiceOrderDelivery d) {
        String password = String.format("%06d", RANDOM.nextInt(1_000_000));
        d.setPasswordHash(passwordEncoder.encode(password));
        d.setFailedAttempts(0);
        d.setLockedUntil(null);
        return password;
    }

    public static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return B64.encodeToString(bytes);
    }

    /** Llave del enlace directo ({@code e_<id>_<firma>}); deja de servir si cambia el token. */
    public String accessKey(ServiceOrderDelivery d) {
        return KEY_PREFIX + d.getId() + "_" + B64.encodeToString(Arrays.copyOf(
                hmac(("access|" + d.getId() + "|" + d.getToken()).getBytes(StandardCharsets.UTF_8)), 24));
    }

    // ── Entrar ─────────────────────────────────────────────────────────────

    @Transactional
    public Login loginWithKey(String key, @Nullable String userAgent) {
        String k = key == null ? "" : key.trim();
        ServiceOrderDelivery d = null;
        if (k.startsWith(KEY_PREFIX)) {
            int sep = k.indexOf('_', KEY_PREFIX.length());
            if (sep > KEY_PREFIX.length()) {
                try {
                    d = repository.findById(Long.parseLong(k.substring(KEY_PREFIX.length(), sep))).orElse(null);
                } catch (NumberFormatException ignored) {
                    d = null;
                }
                if (d != null && !MessageDigest.isEqual(accessKey(d).getBytes(StandardCharsets.US_ASCII),
                        k.getBytes(StandardCharsets.US_ASCII))) {
                    d = null;
                }
            }
        }
        if (d == null) {
            throw unauthorized("Este enlace no es válido. Entra con tu usuario y contraseña o escribe al estudio.");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        requireAvailable(d, now);
        return new Login(recordLogin(d, SelectionAccessService.METHOD_LINK, userAgent, now), d.getUsername());
    }

    /** Los intentos fallidos se guardan aunque la llamada termine en error (transacción propia). */
    @Transactional(propagation = Propagation.REQUIRES_NEW, noRollbackFor = ResponseStatusException.class)
    public Login login(String username, String password, @Nullable String userAgent) {
        String user = username == null ? "" : username.trim();
        String pass = password == null ? "" : password.replaceAll("\\s+", "");
        ServiceOrderDelivery d = user.isEmpty() ? null : repository.findByUsernameIgnoreCase(user).orElse(null);
        if (d == null) {
            passwordEncoder.matches(pass, dummyHash()); // mismo tiempo: no revela qué usuarios existen
            throw unauthorized("Usuario o contraseña incorrectos.");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (d.getLockedUntil() != null && d.getLockedUntil().isAfter(now)) {
            long minutes = Math.max(1, Duration.between(now, d.getLockedUntil()).toMinutes() + 1);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "Demasiados intentos. Vuelve a probar en " + minutes + " minuto(s) o pide ayuda al estudio.");
        }
        if (!passwordEncoder.matches(pass, d.getPasswordHash())) {
            int attempts = d.getFailedAttempts() + 1;
            if (attempts >= MAX_ATTEMPTS) {
                d.setFailedAttempts(0);
                d.setLockedUntil(now.plus(LOCK));
            } else {
                d.setFailedAttempts(attempts);
            }
            repository.save(d);
            throw unauthorized("Usuario o contraseña incorrectos.");
        }
        requireAvailable(d, now);
        return new Login(recordLogin(d, SelectionAccessService.METHOD_PASSWORD, userAgent, now), d.getUsername());
    }

    private static void requireAvailable(ServiceOrderDelivery d, LocalDateTime now) {
        ServiceOrder order = d.getServiceOrder();
        if (d.getRevokedAt() != null || (order != null && order.getStatus() == ServiceOrderStatus.CANCELLED)) {
            throw new ResponseStatusException(HttpStatus.GONE,
                    "Esta entrega ya no está disponible. Escribe al estudio si necesitas tus fotos.");
        }
        if (d.getExpiresAt().isBefore(now)) {
            throw new ResponseStatusException(HttpStatus.GONE,
                    "El enlace de tus fotos venció. Escríbenos y te lo activamos de nuevo.");
        }
    }

    private String recordLogin(ServiceOrderDelivery d, String method, @Nullable String userAgent, LocalDateTime now) {
        boolean first = d.getLastLoginAt() == null;
        String device = SelectionAccessService.describeDevice(userAgent);
        d.setFailedAttempts(0);
        d.setLockedUntil(null);
        d.setLastLoginAt(now);
        d.setLastLoginMethod(method);
        d.setLastLoginDevice(device);
        repository.save(d);
        if (first && notifier != null) {
            notifier.send("👀 " + DeliveryService.customerName(d.getServiceOrder()) + " abrió su entrega de fotos"
                    + (d.getServiceOrder() != null ? " (" + d.getServiceOrder().getOrderNumber() + ")" : "")
                    + (device != null ? " · " + device : "") + ".");
        }
        return session(d);
    }

    // ── Sesión ─────────────────────────────────────────────────────────────

    /** Token interno a partir de la sesión de la cookie; 401 si no es válida o venció. */
    @Transactional(readOnly = true)
    public String resolve(@Nullable String session) {
        int dot = session == null ? -1 : session.lastIndexOf('.');
        if (dot <= 0) throw expired();
        String payload;
        try {
            payload = new String(B64D.decode(session.substring(0, dot)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw expired();
        }
        int bar = payload.lastIndexOf('|');
        if (bar <= 0) throw expired();
        long until;
        try {
            until = Long.parseLong(payload.substring(bar + 1));
        } catch (NumberFormatException e) {
            throw expired();
        }
        if (Instant.now(clock).getEpochSecond() > until) throw expired();
        String token = payload.substring(0, bar);
        ServiceOrderDelivery d = repository.findByToken(token).orElseThrow(this::expired);
        byte[] expected = sign(payload, d.getPasswordHash()).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expected, session.substring(dot + 1).getBytes(StandardCharsets.US_ASCII))) {
            throw expired();
        }
        return token;
    }

    String session(ServiceOrderDelivery d) {
        String payload = d.getToken() + "|" + Instant.now(clock).plus(SESSION).getEpochSecond();
        return B64.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + sign(payload, d.getPasswordHash());
    }

    /** La firma incluye el hash de la contraseña: al cambiarla, las sesiones anteriores dejan de servir. */
    private String sign(String payload, String passwordHash) {
        byte[] data = (payload + "\u0000" + passwordHash).getBytes(StandardCharsets.UTF_8);
        return B64.encodeToString(hmac(data));
    }

    private byte[] hmac(byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private volatile String dummyHash;

    private String dummyHash() {
        if (dummyHash == null) dummyHash = passwordEncoder.encode("000000");
        return dummyHash;
    }

    private static ResponseStatusException unauthorized(String message) {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, message);
    }

    private ResponseStatusException expired() {
        return unauthorized("Tu sesión terminó. Vuelve a entrar con el enlace o con tu usuario y contraseña.");
    }
}
