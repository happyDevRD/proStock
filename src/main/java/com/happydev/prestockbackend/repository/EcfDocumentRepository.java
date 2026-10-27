package com.happydev.prestockbackend.repository;

import com.happydev.prestockbackend.entity.EcfDocument;
import com.happydev.prestockbackend.entity.EcfDocumentStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface EcfDocumentRepository extends JpaRepository<EcfDocument, Long> {

    boolean existsByEnvironmentAndEncf(String environment, String encf);

    Optional<EcfDocument> findFirstBySaleIdOrderByIdDesc(Long saleId);

    Optional<EcfDocument> findFirstByCreditNoteIdOrderByIdDesc(Long creditNoteId);

    /** Pendientes de enviar al proveedor cuyo turno ya llegó. */
    @Query("""
            select d from EcfDocument d
             where d.status = com.happydev.prestockbackend.entity.EcfDocumentStatus.PENDING
               and (d.nextAttemptAt is null or d.nextAttemptAt <= :now)
             order by d.id""")
    List<EcfDocument> findDue(@Param("now") Instant now, Pageable pageable);

    /** Firmados que esperan la respuesta de la DGII y toca consultar. */
    @Query("""
            select d from EcfDocument d
             where d.status = com.happydev.prestockbackend.entity.EcfDocumentStatus.SIGNED
               and (d.nextPollAt is null or d.nextPollAt <= :now)
             order by d.id""")
    List<EcfDocument> findToPoll(@Param("now") Instant now, Pageable pageable);

    @Modifying
    @Query("update EcfDocument d set d.status = com.happydev.prestockbackend.entity.EcfDocumentStatus.PENDING"
            + " where d.status = com.happydev.prestockbackend.entity.EcfDocumentStatus.SENDING")
    int requeueInterrupted();

    Page<EcfDocument> findByStatusInOrderByIdDesc(Collection<EcfDocumentStatus> statuses, Pageable pageable);

    Page<EcfDocument> findAllByOrderByIdDesc(Pageable pageable);

    long countByStatusIn(Collection<EcfDocumentStatus> statuses);

    /** Lo que el proveedor devolvió al firmar, para la factura impresa. */
    @Modifying
    @Transactional
    @Query("update Sale s set s.codigoSeguridad = :code, s.qrPayloadUrl = :qrUrl, s.qrCodeBase64 = :qrBase64,"
            + " s.fechaFirma = :signedAt where s.id = :id")
    int updateSaleSignature(@Param("id") Long id, @Param("code") String code, @Param("qrUrl") String qrUrl,
                            @Param("qrBase64") String qrBase64, @Param("signedAt") LocalDateTime signedAt);

    @Modifying
    @Transactional
    @Query("update CreditNote n set n.codigoSeguridad = :code, n.qrPayloadUrl = :qrUrl, n.fechaFirma = :signedAt"
            + " where n.id = :id")
    int updateCreditNoteSignature(@Param("id") Long id, @Param("code") String code, @Param("qrUrl") String qrUrl,
                                  @Param("signedAt") LocalDateTime signedAt);
}
