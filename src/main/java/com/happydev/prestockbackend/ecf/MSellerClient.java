package com.happydev.prestockbackend.ecf;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Llamadas a la API de MSeller ECF. Solo hace HTTP: qué se envía y cuándo lo decide
 * {@link EcfOutbox}. El token (60 min) se reutiliza y se renueva con el refreshToken (30 días),
 * como pide el proveedor para no gastar la cuota de requests.
 */
@Component
public class MSellerClient {

    private static final Logger log = LoggerFactory.getLogger(MSellerClient.class);
    /** Se renueva un poco antes de que venza. */
    private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(55);
    private static final Duration REFRESH_LIFETIME = Duration.ofDays(29);

    private final EcfProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Clock clock = Clock.systemUTC();

    private String idToken;
    private Instant idTokenExpiresAt = Instant.EPOCH;
    private String refreshToken;
    private String username;
    private Instant refreshExpiresAt = Instant.EPOCH;

    public MSellerClient(EcfProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    /** Respuesta inmediata del envío: el proveedor ya firmó (código de seguridad y QR). */
    public record Signed(String encf, String securityCode, String qrUrl, String signedDate, String trackId) {}

    /** Resultado de enviar: firmado, válido (solo validación) o fallido, y si vale la pena reintentar. */
    public record SendResult(@Nullable Signed signed, boolean valid, @Nullable String error, boolean retryable) {
        static SendResult signed(Signed signed) {
            return new SendResult(signed, true, null, false);
        }

        static SendResult validated() {
            return new SendResult(null, true, null, false);
        }

        static SendResult failed(String error) {
            return new SendResult(null, false, error, false);
        }

        static SendResult retry(String error) {
            return new SendResult(null, false, error, true);
        }
    }

    /** Estado del comprobante en el proveedor y los mensajes de la DGII. */
    public record Status(String status, List<String> dgiiMessages, @Nullable String securityCode,
                         @Nullable String qrUrl) {}

    public boolean isLive() {
        return props.getMode() == EcfProperties.Mode.LIVE && props.isConfigured();
    }

    /** {@code POST /{entorno}/documentos-ecf}; con validateOnly, solo valida (no firma ni consume e-NCF). */
    public SendResult send(ObjectNode document, boolean validateOnly) {
        if (!isLive()) {
            return SendResult.failed("modo " + props.getMode() + (props.isConfigured() ? "" : " sin credenciales"));
        }
        String url = envUrl() + "/documentos-ecf" + (validateOnly ? "?validate=true" : "");
        try {
            HttpResponse<String> res = request(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(document),
                            StandardCharsets.UTF_8)));
            JsonNode json = parse(res.body());
            int code = res.statusCode();
            if (code / 100 == 2) {
                if (validateOnly) {
                    return json.path("valid").asBoolean(true) ? SendResult.validated()
                            : SendResult.failed(json.path("message").asText("El proveedor no validó el documento"));
                }
                String securityCode = json.path("securityCode").asText(null);
                if (securityCode == null) {
                    return SendResult.failed("El proveedor no devolvió el código de seguridad: " + abbreviate(res.body()));
                }
                return SendResult.signed(new Signed(json.path("ecf").asText(null), securityCode,
                        json.path("qr_url").asText(null), json.path("signedDate").asText(null),
                        json.path("internalTrackId").asText(null)));
            }
            String detail = errorDetail(code, json, res.body());
            log.warn("MSeller rechazó el e-CF: {}", detail);
            // 401: token vencido en el camino (se renueva en el próximo intento); 429 y 5xx: pasajeros
            boolean retryable = code == 401 || code == 429 || code >= 500;
            if (code == 401) idTokenExpiresAt = Instant.EPOCH;
            return retryable ? SendResult.retry(detail) : SendResult.failed(detail);
        } catch (AuthException e) {
            return e.retryable ? SendResult.retry(e.getMessage()) : SendResult.failed(e.getMessage());
        } catch (IOException e) {
            log.warn("No se pudo llamar a MSeller: {}", e.getMessage());
            return SendResult.retry("sin conexión con el proveedor: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SendResult.retry("interrumpido");
        }
    }

    /** {@code GET /{entorno}/documentos-ecf?ecf=…}; null si no se pudo consultar. */
    @Nullable
    public Status query(String encf) {
        if (!isLive()) return null;
        String url = envUrl() + "/documentos-ecf?ecf=" + URLEncoder.encode(encf, StandardCharsets.UTF_8);
        try {
            HttpResponse<String> res = request(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20)).GET());
            if (res.statusCode() == 401) idTokenExpiresAt = Instant.EPOCH;
            if (res.statusCode() / 100 != 2) {
                log.warn("MSeller: no se pudo consultar {}: HTTP {}", encf, res.statusCode());
                return null;
            }
            JsonNode json = parse(res.body());
            // La consulta puede devolver el documento suelto o dentro de una lista
            if (json.isArray()) json = json.path(0);
            return new Status(json.path("status").asText(""), dgiiMessages(json.path("dgiiResponse")),
                    json.path("securityCode").asText(null), json.path("qr_url").asText(null));
        } catch (IOException e) {
            log.warn("MSeller: no se pudo consultar {}: {}", encf, e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Textos de los mensajes de la DGII ("1920: El campo MontoGravadoTotal…"). */
    List<String> dgiiMessages(JsonNode responses) {
        List<String> out = new ArrayList<>();
        if (!responses.isArray()) return out;
        for (JsonNode raw : responses) {
            JsonNode node = raw;
            if (raw.isTextual()) {
                try {
                    node = mapper.readTree(raw.asText());
                } catch (IOException e) {
                    continue;
                }
            }
            for (JsonNode m : node.path("mensajes")) {
                String valor = m.path("valor").asText("");
                if (!valor.isBlank()) out.add(m.path("codigo").asText("?") + ": " + valor);
            }
        }
        return out;
    }

    private HttpResponse<String> request(HttpRequest.Builder builder) throws IOException, InterruptedException {
        builder.header("Authorization", "Bearer " + token())
                .header("X-API-KEY", props.getApiKey());
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** Token vigente: reutiliza, renueva con el refreshToken o vuelve a entrar con correo y contraseña. */
    private synchronized String token() throws IOException, InterruptedException {
        Instant now = Instant.now(clock);
        if (idToken != null && now.isBefore(idTokenExpiresAt)) return idToken;

        ObjectNode body = mapper.createObjectNode();
        boolean refreshing = refreshToken != null && username != null && now.isBefore(refreshExpiresAt);
        if (refreshing) {
            body.put("refreshToken", refreshToken);
            body.put("username", username);
        } else {
            body.put("email", props.getEmail());
            body.put("password", props.getPassword());
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(envUrl() + "/customer/authentication"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode json = parse(res.body());
        String token = json.path("idToken").asText(null);
        if (res.statusCode() / 100 != 2 || token == null) {
            if (refreshing) {
                // El refreshToken ya no sirve: la próxima vez se entra con correo y contraseña
                refreshToken = null;
                return token();
            }
            throw new AuthException("No se pudo entrar a MSeller: " + errorDetail(res.statusCode(), json, res.body()),
                    res.statusCode() >= 500 || res.statusCode() == 429);
        }
        idToken = token;
        idTokenExpiresAt = now.plus(TOKEN_LIFETIME);
        if (!refreshing) {
            refreshToken = json.path("refreshToken").asText(null);
            username = subject(token);
            refreshExpiresAt = now.plus(REFRESH_LIFETIME);
        }
        return idToken;
    }

    /** Claim {@code sub} del idToken (lo pide la renovación; no es el correo). */
    @Nullable
    String subject(String jwt) {
        String[] parts = jwt.split("\\.");
        if (parts.length < 2) return null;
        try {
            return mapper.readTree(Base64.getUrlDecoder().decode(parts[1])).path("sub").asText(null);
        } catch (IllegalArgumentException | IOException e) {
            return null;
        }
    }

    private String envUrl() {
        return props.getBaseUrl().replaceAll("/+$", "") + "/" + props.getEnvironment();
    }

    private JsonNode parse(@Nullable String body) {
        if (body == null || body.isBlank()) return mapper.createObjectNode();
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            return mapper.createObjectNode();
        }
    }

    private static String errorDetail(int status, JsonNode json, @Nullable String body) {
        String message = json.path("message").asText("");
        if (message.isBlank()) message = json.path("error").asText("");
        if (message.isBlank()) message = abbreviate(body);
        String code = json.path("code").asText("");
        return "HTTP " + status + (code.isBlank() ? "" : " " + code) + ": " + message.trim();
    }

    private static String abbreviate(@Nullable String text) {
        if (text == null) return "";
        return text.length() > 400 ? text.substring(0, 400) + "…" : text;
    }

    static final class AuthException extends IOException {
        final boolean retryable;

        AuthException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }
    }
}
