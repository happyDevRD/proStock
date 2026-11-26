package com.happydev.prestockbackend.repository;

import com.happydev.prestockbackend.entity.ServiceOrder;
import com.happydev.prestockbackend.entity.ServiceOrderStatus;
import com.happydev.prestockbackend.entity.ServiceOrderType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface ServiceOrderRepository extends JpaRepository<ServiceOrder, Long>, JpaSpecificationExecutor<ServiceOrder> {

    List<ServiceOrder> findAllByOrderByCreatedAtDesc();

    /**
     * Citas no canceladas que se cruzan con [start, end). Una cita sin fin (anterior a V55)
     * cuenta como el instante de inicio.
     */
    @Query("""
            SELECT o FROM ServiceOrder o
            WHERE o.status <> com.happydev.prestockbackend.entity.ServiceOrderStatus.CANCELLED
              AND o.appointmentDate IS NOT NULL
              AND o.appointmentDate < :end
              AND COALESCE(o.appointmentEnd, o.appointmentDate) > :start
            ORDER BY o.appointmentDate ASC, o.id ASC
            """)
    List<ServiceOrder> findAppointmentsOverlapping(@Param("start") LocalDateTime start,
                                                   @Param("end") LocalDateTime end);

    /** Órdenes de fotografía en Lista, sin cancelar y sin acceso de entrega digital (revisión periódica). */
    @Query("""
            SELECT o.id FROM ServiceOrder o
            WHERE o.orderType = com.happydev.prestockbackend.entity.ServiceOrderType.PHOTOGRAPHY
              AND o.currentStage = 'READY'
              AND o.status <> com.happydev.prestockbackend.entity.ServiceOrderStatus.CANCELLED
              AND NOT EXISTS (SELECT 1 FROM ServiceOrderDelivery d WHERE d.serviceOrder = o)
            """)
    List<Long> findReadyPhotographyWithoutDelivery();

    List<ServiceOrder> findByStatusInOrderByCreatedAtDesc(List<ServiceOrderStatus> statuses);

    List<ServiceOrder> findByOrderTypeOrderByCreatedAtDesc(ServiceOrderType orderType);

    List<ServiceOrder> findByCustomerIdOrderByCreatedAtDesc(Long customerId);

    List<ServiceOrder> findByCustomerIdAndOrderTypeOrderByCreatedAtDesc(
            Long customerId, ServiceOrderType orderType);

    long countByStatus(ServiceOrderStatus status);

    long countByOrderTypeAndStatus(ServiceOrderType orderType, ServiceOrderStatus status);

    @Query("""
            SELECT COUNT(o) FROM ServiceOrder o
            WHERE o.orderType = :orderType
              AND o.status = com.happydev.prestockbackend.entity.ServiceOrderStatus.COMPLETED
              AND o.updatedAt >= :since
            """)
    long countCompletedSinceByOrderType(
            @Param("orderType") ServiceOrderType orderType,
            @Param("since") LocalDateTime since
    );

    @Query("""
            SELECT COUNT(o) FROM ServiceOrder o
            WHERE o.status = com.happydev.prestockbackend.entity.ServiceOrderStatus.COMPLETED
              AND o.updatedAt >= :since
            """)
    long countCompletedSince(@Param("since") LocalDateTime since);

    @Query("""
            SELECT COUNT(o) FROM ServiceOrder o
            WHERE o.orderType = :orderType
              AND o.createdAt >= :start AND o.createdAt < :end
            """)
    long countCreatedInPeriodByOrderType(
            @Param("orderType") ServiceOrderType orderType,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end
    );

    @Query("""
            SELECT COUNT(o) FROM ServiceOrder o
            WHERE o.createdAt >= :start AND o.createdAt < :end
            """)
    long countCreatedInPeriod(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("""
            SELECT COUNT(o) FROM ServiceOrder o
            WHERE o.orderType = :orderType
              AND o.status = :status AND o.updatedAt >= :start AND o.updatedAt < :end
            """)
    long countByOrderTypeAndStatusUpdatedInPeriod(
            @Param("orderType") ServiceOrderType orderType,
            @Param("status") ServiceOrderStatus status,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end
    );

    @Query("""
            SELECT COUNT(o) FROM ServiceOrder o
            WHERE o.status = :status AND o.updatedAt >= :start AND o.updatedAt < :end
            """)
    long countByStatusUpdatedInPeriod(
            @Param("status") ServiceOrderStatus status,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end
    );

    @Query("""
            SELECT o FROM ServiceOrder o
            WHERE o.orderType = :orderType
              AND o.status = com.happydev.prestockbackend.entity.ServiceOrderStatus.COMPLETED
              AND o.updatedAt >= :start AND o.updatedAt < :end
            """)
    List<ServiceOrder> findCompletedInPeriodByOrderType(
            @Param("orderType") ServiceOrderType orderType,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end
    );

    @Query("""
            SELECT o FROM ServiceOrder o
            WHERE o.status = com.happydev.prestockbackend.entity.ServiceOrderStatus.COMPLETED
              AND o.updatedAt >= :start AND o.updatedAt < :end
            """)
    List<ServiceOrder> findCompletedInPeriod(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("""
            SELECT o.orderType, COUNT(o) FROM ServiceOrder o
            WHERE o.createdAt >= :start AND o.createdAt < :end
            GROUP BY o.orderType
            """)
    List<Object[]> countCreatedGroupByType(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("""
            SELECT o.orderType, COUNT(o) FROM ServiceOrder o
            WHERE o.status = com.happydev.prestockbackend.entity.ServiceOrderStatus.COMPLETED
              AND o.updatedAt >= :start AND o.updatedAt < :end
            GROUP BY o.orderType
            """)
    List<Object[]> countCompletedGroupByType(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    /** Órdenes abiertas donde el empleado es fotógrafo o editor ("Mis trabajos"). */
    @Query("""
            SELECT o FROM ServiceOrder o
            WHERE (o.photographer.id = :employeeId OR o.editor.id = :employeeId)
              AND o.status NOT IN :closed
            ORDER BY o.appointmentDate ASC NULLS LAST, o.id ASC
            """)
    List<ServiceOrder> findAssignedTo(@Param("employeeId") Long employeeId,
                                      @Param("closed") List<ServiceOrderStatus> closed);

    /**
     * Órdenes cuyo evento de Google Calendar está desfasado: cambiaron desde la última sincronización y
     * tienen cita reciente o futura (o ya tuvieron evento, para borrarlo). Las que fallaron hace poco esperan.
     */
    @Query("""
            SELECT o FROM ServiceOrder o
            WHERE (o.calendarSyncedAt IS NULL OR o.calendarSyncedAt < o.updatedAt)
              AND ((o.appointmentDate IS NOT NULL AND o.appointmentDate >= :since) OR o.calendarSyncedAt IS NOT NULL)
              AND (o.calendarSyncAttemptAt IS NULL OR o.calendarSyncAttemptAt < :retryBefore)
            ORDER BY o.updatedAt ASC
            """)
    List<ServiceOrder> findCalendarPending(@Param("since") LocalDateTime since,
                                           @Param("retryBefore") LocalDateTime retryBefore,
                                           org.springframework.data.domain.Pageable page);

    @Query("""
            SELECT count(o) FROM ServiceOrder o
            WHERE (o.calendarSyncedAt IS NULL OR o.calendarSyncedAt < o.updatedAt)
              AND ((o.appointmentDate IS NOT NULL AND o.appointmentDate >= :since) OR o.calendarSyncedAt IS NOT NULL)
            """)
    long countCalendarPending(@Param("since") LocalDateTime since);

    /** Marca sincronizada hasta {@code version} (el updatedAt leído): sin pasar por @PreUpdate, que la volvería a ensuciar. */
    @org.springframework.data.jpa.repository.Modifying
    @Query("""
            UPDATE ServiceOrder o SET o.calendarSyncedAt = :version, o.calendarSyncAttemptAt = NULL, o.calendarSyncError = NULL
            WHERE o.id = :id
            """)
    int markCalendarSynced(@Param("id") Long id, @Param("version") LocalDateTime version);

    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE ServiceOrder o SET o.calendarSyncAttemptAt = :at, o.calendarSyncError = :error WHERE o.id = :id")
    int markCalendarFailed(@Param("id") Long id, @Param("at") LocalDateTime at, @Param("error") String error);
}
