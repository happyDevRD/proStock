package com.happydev.prestockbackend.controller;

import com.happydev.prestockbackend.dto.DeliveryDtos.PublicDelivery;
import com.happydev.prestockbackend.dto.SelectionDtos.AccessRequest;
import com.happydev.prestockbackend.dto.SelectionDtos.LoginRequest;
import com.happydev.prestockbackend.dto.SelectionDtos.LoginResponse;
import com.happydev.prestockbackend.service.DeliveryAccessService;
import com.happydev.prestockbackend.service.DeliveryService;
import com.happydev.prestockbackend.service.PreviewImageService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Portal de entrega digital para clientes. Se expone a internet solo a través del nginx de
 * iridiscencia.com ({@code /api/entrega/} → {@code /api/public/delivery/}).
 *
 * <p>Igual que la selección: enlace directo del WhatsApp ({@code POST /acceso}) o usuario y
 * contraseña ({@code POST /login}); la sesión va en una cookie HttpOnly ({@value #COOKIE}). Las
 * descargas de originales y del ZIP las atiende {@link DeliveryDownloadFilter}, fuera de este
 * controlador, para no retener una conexión de la BD mientras se envían.
 */
@RestController
@RequestMapping("/api/public/delivery")
public class PublicDeliveryController {

    public static final String COOKIE = "ent_session";

    private final DeliveryService deliveryService;
    private final DeliveryAccessService access;
    private final String cookiePath;
    private final boolean cookieSecure;

    public PublicDeliveryController(DeliveryService deliveryService, DeliveryAccessService access,
                                    @Value("${app.delivery.cookie-path:/api/entrega}") String cookiePath,
                                    @Value("${app.selection.cookie-secure:true}") boolean cookieSecure) {
        this.deliveryService = deliveryService;
        this.access = access;
        this.cookiePath = cookiePath;
        this.cookieSecure = cookieSecure;
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest body,
                                               @RequestHeader(value = HttpHeaders.USER_AGENT, required = false) String userAgent) {
        return withSession(access.login(body.username(), body.password(), userAgent));
    }

    @PostMapping("/acceso")
    public ResponseEntity<LoginResponse> accessWithKey(@Valid @RequestBody AccessRequest body,
                                                       @RequestHeader(value = HttpHeaders.USER_AGENT, required = false) String userAgent) {
        return withSession(access.loginWithKey(body.key(), userAgent));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout() {
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    @GetMapping("/me")
    public ResponseEntity<PublicDelivery> me(@CookieValue(value = COOKIE, required = false) String session) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(deliveryService.view(token(session)));
    }

    /** Miniatura ({@code size=thumb}) o vista ampliada ({@code size=view}) de una imagen. */
    @GetMapping("/me/image")
    public ResponseEntity<Resource> image(@CookieValue(value = COOKIE, required = false) String session,
                                          @RequestParam String name,
                                          @RequestParam(defaultValue = "thumb") String size) {
        Path original = deliveryService.file(token(session), name);
        Path file;
        try {
            file = deliveryService.imageOf(original, name,
                    "view".equals(size) ? PreviewImageService.Size.VIEW : PreviewImageService.Size.THUMB);
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(1, TimeUnit.DAYS).cachePrivate())
                .contentType(MediaType.IMAGE_JPEG)
                .body(new FileSystemResource(file));
    }

    private String token(String session) {
        if (session == null || session.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Entra con el enlace que te enviamos o con tu usuario y contraseña.");
        }
        return access.resolve(session);
    }

    private ResponseEntity<LoginResponse> withSession(DeliveryAccessService.Login login) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie(login.session(), DeliveryAccessService.SESSION).toString())
                .body(new LoginResponse(null, login.username()));
    }

    private ResponseCookie cookie(String value, Duration maxAge) {
        return ResponseCookie.from(COOKIE, value)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Strict")
                .path(cookiePath)
                .maxAge(maxAge)
                .build();
    }
}
