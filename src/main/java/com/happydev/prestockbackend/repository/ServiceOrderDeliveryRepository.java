package com.happydev.prestockbackend.repository;

import com.happydev.prestockbackend.entity.ServiceOrderDelivery;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ServiceOrderDeliveryRepository extends JpaRepository<ServiceOrderDelivery, Long> {

    Optional<ServiceOrderDelivery> findByToken(String token);

    Optional<ServiceOrderDelivery> findByServiceOrderId(Long serviceOrderId);

    Optional<ServiceOrderDelivery> findByUsernameIgnoreCase(String username);

    boolean existsByUsernameIgnoreCase(String username);

    boolean existsByServiceOrderId(Long serviceOrderId);
}
