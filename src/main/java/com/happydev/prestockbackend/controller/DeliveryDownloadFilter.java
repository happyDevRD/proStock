package com.happydev.prestockbackend.controller;

import com.happydev.prestockbackend.exception.ResourceNotFoundException;
import com.happydev.prestockbackend.service.DeliveryAccessService;
import com.happydev.prestockbackend.service.DeliveryService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.HtmlUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Descargas de la entrega digital: un original ({@code GET /api/public/delivery/me/file?name=…}) o
 * todo en ZIP ({@code GET /api/public/delivery/me/zip}).
 *
 * <p>Es un filtro y no un endpoint de controlador a propósito: los controladores corren con
 * «open-in-view», que retiene una conexión de la BD hasta terminar la respuesta, y una descarga
 * de varios GB puede tardar muchos minutos. Aquí las consultas van en transacciones cortas y el
 * envío ocurre sin conexión. Los errores se muestran como una página sencilla (el cliente llegó
 * por un enlace de descarga, no por la aplicación).
 */
@Component
public class DeliveryDownloadFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(DeliveryDownloadFilter.class);
    static final String FILE = "/api/public/delivery/me/file";
    static final String ZIP = "/api/public/delivery/me/zip";

    // Opcionales: en las pruebas de controlador (@WebMvcTest) se cargan los filtros sin los servicios.
    private final ObjectProvider<DeliveryService> deliveryServices;
    private final ObjectProvider<DeliveryAccessService> accesses;

    public DeliveryDownloadFilter(ObjectProvider<DeliveryService> deliveryServices,
                                  ObjectProvider<DeliveryAccessService> accesses) {
        this.deliveryServices = deliveryServices;
        this.accesses = accesses;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !"GET".equals(request.getMethod()) || !(FILE.equals(path) || ZIP.equals(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        DeliveryService deliveryService = deliveryServices.getIfAvailable();
        DeliveryAccessService access = accesses.getIfAvailable();
        if (deliveryService == null || access == null) {
            chain.doFilter(request, response);
            return;
        }
        boolean zip = request.getRequestURI().endsWith("/zip");
        try {
            String token = access.resolve(cookie(request));
            if (zip) {
                DeliveryService.ZipPlan plan = deliveryService.zipPlan(token);
                deliveryService.recordDownload(token, true);
                response.setContentType("application/zip");
                headers(response, plan.fileName());
                DeliveryService.writeZip(plan, response.getOutputStream());
            } else {
                String name = request.getParameter("name");
                if (name == null || name.isBlank()) throw new ResourceNotFoundException("Archivo", "nombre", "-");
                Path file = deliveryService.file(token, name);
                deliveryService.recordDownload(token, false);
                response.setContentType(MediaTypeFactory.getMediaType(file.getFileName().toString())
                        .orElse(MediaType.APPLICATION_OCTET_STREAM).toString());
                response.setContentLengthLong(Files.size(file));
                headers(response, file.getFileName().toString());
                try (InputStream in = Files.newInputStream(file); OutputStream out = response.getOutputStream()) {
                    in.transferTo(out);
                }
            }
        } catch (ResponseStatusException e) {
            error(response, e.getStatusCode().value(), e.getReason());
        } catch (ResourceNotFoundException e) {
            error(response, 404, "Ese archivo ya no está en la entrega. Vuelve a la galería y actualiza la página.");
        } catch (IllegalStateException e) {
            error(response, e.getMessage() != null && e.getMessage().startsWith("Hay otras descargas") ? 429 : 410, e.getMessage());
        } catch (IOException e) {
            // Normalmente el cliente cerró la descarga a medias: nada que responder.
            log.debug("Descarga de entrega interrumpida: {}", e.getMessage());
        }
    }

    private static void headers(HttpServletResponse response, String fileName) {
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, contentDisposition(fileName));
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    /** {@code filename} en ASCII (navegadores viejos) y {@code filename*} con el nombre real en UTF-8. */
    static String contentDisposition(String fileName) {
        String ascii = java.text.Normalizer.normalize(fileName, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "").replace("\\", "_");
        String encoded = java.net.URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    private static String cookie(HttpServletRequest request) {
        if (request.getCookies() != null) {
            for (Cookie c : request.getCookies()) {
                if (PublicDeliveryController.COOKIE.equals(c.getName())) return c.getValue();
            }
        }
        throw new ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED,
                "Tu sesión terminó. Vuelve a entrar con el enlace que te enviamos.");
    }

    private static void error(HttpServletResponse response, int status, String message) throws IOException {
        if (response.isCommitted()) return;
        response.reset();
        response.setStatus(status);
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        String text = HtmlUtils.htmlEscape(message == null ? "No se pudo descargar." : message, "UTF-8");
        response.getWriter().write("<!doctype html><html lang=\"es\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>Descarga</title></head>"
                + "<body><p>" + text + "</p><p><a href=\"/entrega\">Volver a mis fotos</a></p></body></html>");
    }
}
