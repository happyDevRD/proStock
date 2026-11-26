package com.happydev.prestockbackend.controller;

import com.happydev.prestockbackend.dto.DeliveryDtos.PublicDelivery;
import com.happydev.prestockbackend.exception.ResourceNotFoundException;
import com.happydev.prestockbackend.security.JwtAuthenticationFilter;
import com.happydev.prestockbackend.security.LoginRateLimitFilter;
import com.happydev.prestockbackend.service.DeliveryAccessService;
import com.happydev.prestockbackend.service.DeliveryService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(
        controllers = PublicDeliveryController.class,
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = {JwtAuthenticationFilter.class, LoginRateLimitFilter.class}
        )
)
@WithMockUser
class PublicDeliveryControllerTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private DeliveryService deliveryService;
    @MockitoBean private DeliveryAccessService access;
    @TempDir Path dir;

    @Test
    void elEnlaceDejaLaSesionEnUnaCookieDeLaEntrega() throws Exception {
        given(access.loginWithKey("e_31_firma", null)).willReturn(new DeliveryAccessService.Login("SES.firma", "ana9"));

        mockMvc.perform(post("/api/public/delivery/acceso").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"key\":\"e_31_firma\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("ana9"))
                .andExpect(jsonPath("$.session").doesNotExist())
                .andExpect(header().string("Set-Cookie", allOf(
                        containsString("ent_session=SES.firma"),
                        containsString("Path=/api/entrega"),
                        containsString("HttpOnly"),
                        containsString("SameSite=Strict"))));
    }

    @Test
    void conLaCookieSeVeLaEntrega() throws Exception {
        given(access.resolve("SES.firma")).willReturn("tok");
        given(deliveryService.view("tok")).willReturn(new PublicDelivery("Iridiscencia", "Combo", "Ana", "OS-1",
                null, List.of(), 0, "x.zip"));
        mockMvc.perform(get("/api/public/delivery/me").cookie(new Cookie("ent_session", "SES.firma")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.studio").value("Iridiscencia"));
    }

    @Test
    void sinCookieNoHayEntrega() throws Exception {
        mockMvc.perform(get("/api/public/delivery/me")).andExpect(status().isUnauthorized());
        verify(access, never()).resolve(anyString());
    }

    @Test
    void descargaUnOriginalComoAdjuntoYLaCuenta() throws Exception {
        Path file = Files.writeString(dir.resolve("Foto Ñ 1.jpg"), "contenido-original");
        given(access.resolve("SES.firma")).willReturn("tok");
        given(deliveryService.file("tok", "Boda/Foto Ñ 1.jpg")).willReturn(file);

        mockMvc.perform(get("/api/public/delivery/me/file").param("name", "Boda/Foto Ñ 1.jpg")
                        .cookie(new Cookie("ent_session", "SES.firma")))
                .andExpect(status().isOk())
                .andExpect(content().string("contenido-original"))
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(header().string("Content-Disposition", containsString("UTF-8''Foto%20%C3%91%201.jpg")))
                .andExpect(header().string("Cache-Control", "private, no-store"));
        verify(deliveryService).recordDownload("tok", false);
    }

    @Test
    void elZipSeArmaConElPlanDeLaEntrega() throws Exception {
        Path base = Files.createDirectories(dir.resolve("4 Final"));
        Files.writeString(base.resolve("a.jpg"), "a");
        given(access.resolve("SES.firma")).willReturn("tok");
        given(deliveryService.zipPlan("tok")).willReturn(new DeliveryService.ZipPlan(base, List.of(base.resolve("a.jpg")),
                "Iridiscencia - OS-1/", "Iridiscencia - OS-1.zip"));

        mockMvc.perform(get("/api/public/delivery/me/zip").cookie(new Cookie("ent_session", "SES.firma")))
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/zip"))
                .andExpect(header().string("Content-Disposition", containsString("Iridiscencia - OS-1.zip")));
        verify(deliveryService).recordDownload("tok", true);
    }

    @Test
    void unaDescargaVencidaMuestraUnaPaginaClara() throws Exception {
        given(access.resolve("SES.firma")).willThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Tu sesión terminó."));
        mockMvc.perform(get("/api/public/delivery/me/zip").cookie(new Cookie("ent_session", "SES.firma")))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("Tu sesión terminó.")));
    }

    @Test
    void unArchivoQueNoEstaEnLaEntregaDa404() throws Exception {
        given(access.resolve("SES.firma")).willReturn("tok");
        given(deliveryService.file("tok", "../INFO.txt")).willThrow(new ResourceNotFoundException("Archivo", "nombre", "x"));
        mockMvc.perform(get("/api/public/delivery/me/file").param("name", "../INFO.txt")
                        .cookie(new Cookie("ent_session", "SES.firma")))
                .andExpect(status().isNotFound());
        verify(deliveryService, never()).recordDownload(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    }
}
