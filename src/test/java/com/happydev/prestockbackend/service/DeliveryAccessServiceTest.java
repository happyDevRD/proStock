package com.happydev.prestockbackend.service;

import com.happydev.prestockbackend.entity.ServiceOrder;
import com.happydev.prestockbackend.entity.ServiceOrderDelivery;
import com.happydev.prestockbackend.entity.ServiceOrderStatus;
import com.happydev.prestockbackend.repository.ServiceOrderDeliveryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class DeliveryAccessServiceTest {

    private ServiceOrderDeliveryRepository repository;
    private DeliveryAccessService access;
    private ServiceOrderDelivery d;
    private String password;

    @BeforeEach
    void setUp() {
        repository = mock(ServiceOrderDeliveryRepository.class);
        access = new DeliveryAccessService(repository, new BCryptPasswordEncoder(4), "secreto", Clock.systemUTC());
        ServiceOrder order = new ServiceOrder();
        order.setId(9L);
        order.setOrderNumber("OS-2026-00009");
        order.setStatus(ServiceOrderStatus.COMPLETED);
        d = new ServiceOrderDelivery();
        d.setId(31L);
        d.setServiceOrder(order);
        d.setToken(DeliveryAccessService.newToken());
        d.setUsername("ana9");
        d.setExpiresAt(LocalDateTime.now().plusDays(15));
        password = access.newPassword(d);
        given(repository.findById(31L)).willReturn(Optional.of(d));
        given(repository.findByToken(d.getToken())).willReturn(Optional.of(d));
        given(repository.findByUsernameIgnoreCase("ana9")).willReturn(Optional.of(d));
        given(repository.save(any())).willAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void conElEnlaceEntraAunqueLaOrdenYaSeEntregara() {
        var login = access.loginWithKey(access.accessKey(d), "Mozilla/5.0 (iPhone) Safari/604.1");
        assertEquals("ana9", login.username());
        assertEquals(d.getToken(), access.resolve(login.session()));
        assertEquals("ENLACE", d.getLastLoginMethod());
        assertEquals("iPhone · Safari", d.getLastLoginDevice());
    }

    @Test
    void unEnlaceAlteradoNoEntra() {
        String key = access.accessKey(d);
        var e = assertThrows(ResponseStatusException.class, () -> access.loginWithKey(key + "x", null));
        assertEquals(HttpStatus.UNAUTHORIZED, e.getStatusCode());
        assertThrows(ResponseStatusException.class, () -> access.loginWithKey("k_31_" + key.substring(5), null));
    }

    @Test
    void laSesionDeLaSeleccionNoSirveEnLaEntrega() {
        SelectionAccessService selection = new SelectionAccessService(
                mock(com.happydev.prestockbackend.repository.ServiceOrderSelectionRepository.class),
                new BCryptPasswordEncoder(4), "secreto", Clock.systemUTC());
        com.happydev.prestockbackend.entity.ServiceOrderSelection sel = new com.happydev.prestockbackend.entity.ServiceOrderSelection();
        sel.setToken(d.getToken());
        sel.setPasswordHash(d.getPasswordHash());
        String foreign = selection.session(sel);
        assertThrows(ResponseStatusException.class, () -> access.resolve(foreign));
    }

    @Test
    void contrasenaCorrectaEntraYCambiarlaCierraLasSesiones() {
        var login = access.login(" ana9 ", password, null);
        assertEquals(d.getToken(), access.resolve(login.session()));
        access.newPassword(d);
        assertThrows(ResponseStatusException.class, () -> access.resolve(login.session()));
    }

    @Test
    void cincoFallosBloqueanQuinceMinutos() {
        for (int i = 0; i < DeliveryAccessService.MAX_ATTEMPTS; i++) {
            assertThrows(ResponseStatusException.class, () -> access.login("ana9", "000000x", null));
        }
        assertNotNull(d.getLockedUntil());
        var e = assertThrows(ResponseStatusException.class, () -> access.login("ana9", password, null));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, e.getStatusCode());
    }

    @Test
    void vencidaRevocadaOCanceladaRespondenGone() {
        d.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        assertEquals(HttpStatus.GONE, assertThrows(ResponseStatusException.class,
                () -> access.login("ana9", password, null)).getStatusCode());
        d.setExpiresAt(LocalDateTime.now().plusDays(1));
        d.setRevokedAt(LocalDateTime.now());
        assertEquals(HttpStatus.GONE, assertThrows(ResponseStatusException.class,
                () -> access.loginWithKey(access.accessKey(d), null)).getStatusCode());
        d.setRevokedAt(null);
        d.getServiceOrder().setStatus(ServiceOrderStatus.CANCELLED);
        assertEquals(HttpStatus.GONE, assertThrows(ResponseStatusException.class,
                () -> access.login("ana9", password, null)).getStatusCode());
    }

    @Test
    void usuarioInexistenteResponde401() {
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException.class,
                () -> access.login("nadie", "123456", null)).getStatusCode());
    }
}
