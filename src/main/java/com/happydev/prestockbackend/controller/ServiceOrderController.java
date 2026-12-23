package com.happydev.prestockbackend.controller;

import com.happydev.prestockbackend.dto.ServiceOrderStaffDto;
import com.happydev.prestockbackend.dto.QuickStaffRequest;
import com.happydev.prestockbackend.entity.Employee;
import com.happydev.prestockbackend.entity.EmployeeDepartment;
import com.happydev.prestockbackend.entity.EmployeeStatus;
import com.happydev.prestockbackend.repository.EmployeeRepository;
import com.happydev.prestockbackend.service.WorkFolderService;
import com.happydev.prestockbackend.service.SelectionService;
import com.happydev.prestockbackend.dto.SelectionDtos;

import com.happydev.prestockbackend.dto.*;
import com.happydev.prestockbackend.entity.ServiceOrderStatus;
import com.happydev.prestockbackend.entity.ServiceOrderType;
import com.happydev.prestockbackend.service.AppointmentScheduleService;
import com.happydev.prestockbackend.service.ServiceOrderAccessGuard;
import com.happydev.prestockbackend.service.ServiceOrderService;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.NonNull;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/service-orders")
@PreAuthorize("hasAnyAuthority('ROLE_GESTOR', 'ROLE_ADMIN', 'view.service_orders')")
public class ServiceOrderController {

    private final ServiceOrderService serviceOrderService;
    private final ServiceOrderAccessGuard accessGuard;
    private final WorkFolderService workFolderService;
    private final EmployeeRepository employeeRepository;
    private final SelectionService selectionService;
    private final com.happydev.prestockbackend.service.SelectionPreviewGenerator previewGenerator;
    private final com.happydev.prestockbackend.service.SelectionAutomation selectionAutomation;
    private final AppointmentScheduleService scheduleService;
    private com.happydev.prestockbackend.service.DeliveryService deliveryService;
    private com.happydev.prestockbackend.service.DeliveryAutomation deliveryAutomation;

    @org.springframework.beans.factory.annotation.Autowired
    void setDelivery(com.happydev.prestockbackend.service.DeliveryService deliveryService,
                     com.happydev.prestockbackend.service.DeliveryAutomation deliveryAutomation) {
        this.deliveryService = deliveryService;
        this.deliveryAutomation = deliveryAutomation;
    }

    public ServiceOrderController(ServiceOrderService serviceOrderService,
                                  ServiceOrderAccessGuard accessGuard,
                                  WorkFolderService workFolderService,
                                  EmployeeRepository employeeRepository,
                                  SelectionService selectionService,
                                  AppointmentScheduleService scheduleService,
                                  com.happydev.prestockbackend.service.SelectionPreviewGenerator previewGenerator,
                                  com.happydev.prestockbackend.service.SelectionAutomation selectionAutomation) {
        this.previewGenerator = previewGenerator;
        this.selectionAutomation = selectionAutomation;
        this.serviceOrderService = serviceOrderService;
        this.accessGuard = accessGuard;
        this.workFolderService = workFolderService;
        this.employeeRepository = employeeRepository;
        this.selectionService = selectionService;
        this.scheduleService = scheduleService;
    }

    // ── Selección de fotos por el cliente (enlace público) ─────────────────

    /** Enlace actual (o null) y valores sugeridos: cupo según los combos, previas disponibles. */
    @GetMapping("/{id}/selection")
    public ResponseEntity<java.util.Map<String, Object>> getSelection(@PathVariable Long id) {
        accessGuard.requireEnabled();
        java.util.Map<String, Object> body = new java.util.HashMap<>();
        body.put("selection", selectionService.get(id));
        body.put("suggestion", selectionService.suggest(id));
        var p = previewGenerator.progress(id);
        body.put("previews", p == null ? null : new SelectionDtos.PreviewProgress(p.running(), p.total(), p.done(),
                p.created(), p.failed(), p.error(), p.startedAt(), p.finishedAt()));
        return ResponseEntity.ok(body);
    }

    /** Arma (en segundo plano) las previas de "2 Seleccion" desde las fotos de "1 Camara". */
    @PostMapping("/{id}/selection/previews")
    public ResponseEntity<Void> generatePreviews(@PathVariable Long id) {
        accessGuard.requireEnabled();
        selectionAutomation.start(id, false);
        return ResponseEntity.accepted().build();
    }

    /** Nueva contraseña del cliente (se muestra una sola vez). */
    @PostMapping("/{id}/selection/password")
    public ResponseEntity<SelectionDtos.AdminSelection> resetSelectionPassword(@PathVariable Long id) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(selectionService.resetPassword(id));
    }

    /** Órdenes con fotos adicionales esperando pago y autorización. */
    @GetMapping("/selection/pending-extras")
    public ResponseEntity<List<SelectionDtos.AdminSelection>> pendingExtras() {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(selectionService.pendingExtras());
    }

    /**
     * Autoriza las fotos adicionales (pasan a "3 Edicion/Adicionales"). Exige el saldo cubierto;
     * {@code force} (autorizar con saldo pendiente) solo para administración.
     */
    @PostMapping("/{id}/selection/extras/approve")
    public ResponseEntity<SelectionDtos.AdminSelection> approveExtras(
            @PathVariable Long id,
            @RequestBody(required = false) SelectionDtos.ApproveExtrasRequest request,
            org.springframework.security.core.Authentication auth) {
        accessGuard.requireEnabled();
        boolean force = request != null && request.force();
        if (force && (auth == null || auth.getAuthorities().stream().map(a -> a.getAuthority())
                .noneMatch(a -> a.equals("ROLE_ADMIN") || a.equals("ROLE_GESTOR")))) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Solo administración puede autorizar fotos adicionales con saldo pendiente.");
        }
        return ResponseEntity.ok(selectionService.approveExtras(id, force, auth != null ? auth.getName() : null));
    }

    @PostMapping("/{id}/selection/extras/reject")
    public ResponseEntity<SelectionDtos.AdminSelection> rejectExtras(
            @PathVariable Long id,
            @Valid @RequestBody(required = false) SelectionDtos.RejectExtrasRequest request,
            Principal principal) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(selectionService.rejectExtras(id, request != null ? request.reason() : null,
                principal != null ? principal.getName() : null));
    }

    @PostMapping("/{id}/selection")
    public ResponseEntity<SelectionDtos.AdminSelection> createSelection(
            @PathVariable Long id,
            @Valid @RequestBody SelectionDtos.CreateSelectionRequest request,
            Principal principal) {
        accessGuard.requireEnabled();
        int days = request.expiresInDays() != null ? request.expiresInDays() : 15;
        return ResponseEntity.ok(selectionService.create(id, request.quota(), days,
                principal != null ? principal.getName() : null));
    }

    @DeleteMapping("/{id}/selection")
    public ResponseEntity<Void> revokeSelection(@PathVariable Long id) {
        accessGuard.requireEnabled();
        selectionService.revoke(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * Reabre una selección ya confirmada: el cliente vuelve a elegir (cambiar o agregar fotos, nunca
     * menos de las ya pagadas). Genera acceso nuevo y devuelve la orden a Selección.
     */
    @PostMapping("/{id}/selection/reopen")
    public ResponseEntity<SelectionDtos.AdminSelection> reopenSelection(
            @PathVariable Long id,
            @Valid @RequestBody(required = false) SelectionDtos.ReopenSelectionRequest request,
            Principal principal) {
        accessGuard.requireEnabled();
        boolean keep = request != null && request.keepPrevious();
        int days = request != null && request.expiresInDays() != null ? request.expiresInDays() : 15;
        return ResponseEntity.ok(selectionService.reopen(id, keep, days,
                principal != null ? principal.getName() : null));
    }

    // ── Entrega digital (archivos de «4 Final») ────────────────────────────

    /** Acceso actual (o null), si se puede generar ya y por qué no. */
    @GetMapping("/{id}/delivery")
    public ResponseEntity<DeliveryDtos.AdminDeliveryState> getDelivery(@PathVariable Long id) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(deliveryService.state(id));
    }

    /** Genera la entrega o la reactiva por N días desde hoy (15 por defecto). Exige la orden pagada. */
    @PostMapping("/{id}/delivery")
    public ResponseEntity<DeliveryDtos.AdminDelivery> createDelivery(
            @PathVariable Long id,
            @Valid @RequestBody(required = false) DeliveryDtos.CreateDeliveryRequest request,
            Principal principal) {
        accessGuard.requireEnabled();
        DeliveryDtos.AdminDelivery d = deliveryService.create(id, request != null ? request.days() : null,
                principal != null ? principal.getName() : null);
        deliveryAutomation.warmUpLater(id);
        return ResponseEntity.ok(d);
    }

    @PostMapping("/{id}/delivery/password")
    public ResponseEntity<DeliveryDtos.AdminDelivery> resetDeliveryPassword(@PathVariable Long id) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(deliveryService.resetPassword(id));
    }

    /** Desactiva el acceso del cliente ya (se puede reactivar después). */
    @DeleteMapping("/{id}/delivery")
    public ResponseEntity<DeliveryDtos.AdminDelivery> revokeDelivery(@PathVariable Long id) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(deliveryService.revoke(id));
    }

    /** Empleados activos para asignar como fotógrafo o editor (solo id, nombre y cargo). */
    @GetMapping("/staff")
    public ResponseEntity<List<ServiceOrderStaffDto>> staff() {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(employeeRepository.findAll().stream()
                .filter(e -> e.getStatus() == EmployeeStatus.ACTIVO)
                .sorted(java.util.Comparator.comparing(Employee::getNombreCompleto, String.CASE_INSENSITIVE_ORDER))
                .map(this::toStaffDto)
                .toList());
    }

    /**
     * Crea un empleado con lo mínimo (nombre y funciones) desde el formulario de la orden.
     * El resto de datos (cédula, salario…) se completa luego en Empleados.
     */
    @PostMapping("/staff")
    @PreAuthorize("hasAnyAuthority('ROLE_GESTOR', 'employees.create')")
    public ResponseEntity<ServiceOrderStaffDto> createStaff(@Valid @RequestBody QuickStaffRequest request,
                                                            Principal principal) {
        accessGuard.requireEnabled();
        if (!request.fotografo() && !request.editor()) {
            throw new IllegalArgumentException("Marca al menos una función: fotógrafo o editor.");
        }
        Employee e = new Employee();
        e.setNombreCompleto(request.nombreCompleto().trim());
        e.setCargo(request.fotografo() && request.editor() ? "Fotógrafo y editor"
                : request.fotografo() ? "Fotógrafo" : "Editor");
        e.setDepartamento(EmployeeDepartment.PRODUCCION);
        e.setFechaIngreso(java.time.LocalDate.now());
        e.setEsFotografo(request.fotografo());
        e.setEsEditor(request.editor());
        e.setCreatedBy(principal != null ? principal.getName() : null);
        return ResponseEntity.status(org.springframework.http.HttpStatus.CREATED)
                .body(toStaffDto(employeeRepository.save(e)));
    }

    private ServiceOrderStaffDto toStaffDto(Employee e) {
        return new ServiceOrderStaffDto(e.getId(), e.getNombreCompleto(), e.getCargo(), e.isEsFotografo(), e.isEsEditor());
    }

    @GetMapping("/work-folders/status")
    public ResponseEntity<java.util.Map<String, Boolean>> workFoldersStatus() {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(java.util.Map.of("enabled", workFolderService.isEnabled()));
    }

    /** Crea la carpeta en el NAS si falta (o reescribe INFO.txt). Para reintentar o para órdenes antiguas. */
    @PostMapping("/{id}/work-folder")
    public ResponseEntity<ServiceOrderDto> syncWorkFolder(@PathVariable Long id) throws java.io.IOException {
        accessGuard.requireEnabled();
        if (!workFolderService.isEnabled()) {
            throw new IllegalStateException("Las carpetas de trabajo no están configuradas en este servidor.");
        }
        workFolderService.sync(id);
        return ResponseEntity.ok(serviceOrderService.findById(id));
    }

    @GetMapping
    public ResponseEntity<List<ServiceOrderDto>> getAll(
            @RequestParam(required = false) ServiceOrderType type,
            @RequestParam(defaultValue = "false") boolean activeOnly
    ) {
        accessGuard.requireEnabled();
        List<ServiceOrderDto> result;
        if (type != null) {
            result = serviceOrderService.findByType(type);
        } else if (activeOnly) {
            result = serviceOrderService.findActiveOrders();
        } else {
            result = serviceOrderService.findAll();
        }
        return ResponseEntity.ok(result);
    }

    @GetMapping("/paginated")
    public ResponseEntity<Page<ServiceOrderDto>> getPage(
            @RequestParam(required = false) ServiceOrderType type,
            @RequestParam(required = false) ServiceOrderStatus status,
            @RequestParam(defaultValue = "false") boolean activeOnly,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Long staffId,
            @PageableDefault(size = 40, sort = "createdAt") @NonNull Pageable pageable
    ) {
        accessGuard.requireEnabled();
        String term = search != null && !search.isBlank() ? search : q;
        return ResponseEntity.ok(serviceOrderService.findPage(pageable, type, status, activeOnly, term, staffId));
    }

    /** Calendario: citas del rango (máx. 62 días), sin las canceladas. */
    @GetMapping("/calendar")
    public ResponseEntity<List<ServiceOrderDto>> calendar(
            @RequestParam LocalDate from,
            @RequestParam LocalDate to,
            @RequestParam(required = false) ServiceOrderType type,
            @RequestParam(required = false) Long staffId
    ) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(serviceOrderService.findScheduled(from, to, type, staffId));
    }

    /** Choques de una cita con la agenda del fotógrafo y fechas bloqueadas. Solo informa; no impide agendar. */
    @GetMapping("/availability")
    public ResponseEntity<ScheduleDtos.AvailabilityResponse> availability(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime start,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime end,
            @RequestParam(required = false) Boolean allDay,
            @RequestParam(required = false) Long photographerId,
            @RequestParam(required = false) Long excludeOrderId
    ) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(scheduleService.availability(start, end, allDay, photographerId, excludeOrderId));
    }

    @GetMapping("/blocks")
    public ResponseEntity<List<ScheduleDtos.CalendarBlockDto>> blocks(@RequestParam LocalDate from,
                                                                      @RequestParam LocalDate to) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(scheduleService.blocks(from, to));
    }

    @PostMapping("/blocks")
    public ResponseEntity<ScheduleDtos.CalendarBlockDto> createBlock(
            @Valid @RequestBody ScheduleDtos.CreateCalendarBlockRequest request, Principal principal) {
        accessGuard.requireEnabled();
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(scheduleService.createBlock(request, principal != null ? principal.getName() : null));
    }

    @DeleteMapping("/blocks/{blockId}")
    public ResponseEntity<Void> deleteBlock(@PathVariable Long blockId, Principal principal) {
        accessGuard.requireEnabled();
        scheduleService.deleteBlock(blockId, principal != null ? principal.getName() : null);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/stats")
    public ResponseEntity<ServiceOrderStatsDto> getStats() {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(serviceOrderService.getStats());
    }

    @GetMapping("/report")
    public ResponseEntity<ServiceOrderReportDto> getReport(
            @RequestParam LocalDate startDate,
            @RequestParam LocalDate endDate
    ) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(serviceOrderService.getReport(startDate, endDate));
    }

    @GetMapping("/customer/{customerId}")
    public ResponseEntity<List<ServiceOrderDto>> getByCustomer(@PathVariable Long customerId) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(serviceOrderService.findByCustomer(customerId));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ServiceOrderDto> getById(@PathVariable Long id) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(serviceOrderService.findById(id));
    }

    @PostMapping
    public ResponseEntity<ServiceOrderDto> create(
            @Valid @RequestBody CreateServiceOrderRequest request,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        ServiceOrderDto created = serviceOrderService.create(request, actor);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/{id}")
    public ResponseEntity<ServiceOrderDto> update(
            @PathVariable Long id,
            @Valid @RequestBody UpdateServiceOrderRequest request,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        return ResponseEntity.ok(serviceOrderService.update(id, request, actor));
    }

    public record TeamRequest(Long photographerId, Long editorId) {}

    /** Fotógrafo y editor desde el detalle de la orden, sin reenviar la orden completa. */
    @PutMapping("/{id}/team")
    public ResponseEntity<ServiceOrderDto> assignTeam(@PathVariable Long id, @RequestBody TeamRequest request,
                                                      Principal principal) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(serviceOrderService.assignTeam(id, request.photographerId(), request.editorId(),
                principal != null ? principal.getName() : null));
    }

    @PostMapping("/{id}/advance-stage")
    public ResponseEntity<ServiceOrderDto> advanceStage(
            @PathVariable Long id,
            @Valid @RequestBody AdvanceStageRequest request,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        return ResponseEntity.ok(serviceOrderService.advanceStage(id, request, actor));
    }

    @PostMapping("/{id}/approve-budget")
    public ResponseEntity<ServiceOrderDto> approveBudget(
            @PathVariable Long id,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        return ResponseEntity.ok(serviceOrderService.approveBudget(id, actor));
    }

    @PostMapping("/{id}/complete")
    public ResponseEntity<ServiceOrderDto> complete(
            @PathVariable Long id,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        return ResponseEntity.ok(serviceOrderService.complete(id, actor));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<ServiceOrderDto> cancel(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        String notes = body != null && body.get("notes") != null ? body.get("notes").toString() : null;
        boolean refundDeposits = body != null && Boolean.parseBoolean(String.valueOf(body.get("refundDeposits")));
        return ResponseEntity.ok(serviceOrderService.cancel(id, notes, refundDeposits, actor));
    }

    /** Cobra un anticipo (monto libre): factura con NCF + pago, vinculada a la orden. */
    @PostMapping("/{id}/deposits")
    public ResponseEntity<SaleDto> registerDeposit(
            @PathVariable Long id,
            @Valid @RequestBody ServiceOrderPaymentRequest request,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        return ResponseEntity.status(HttpStatus.CREATED).body(serviceOrderService.registerDeposit(id, request, actor));
    }

    /** Anula un anticipo con nota de crédito (corrección o devolución). */
    @PostMapping("/{id}/deposits/{saleId}/void")
    public ResponseEntity<ServiceOrderDto> voidDeposit(
            @PathVariable Long id,
            @PathVariable Long saleId,
            @RequestBody(required = false) Map<String, String> body,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        String reason = body != null ? body.get("reason") : null;
        return ResponseEntity.ok(serviceOrderService.voidDeposit(id, saleId, reason, actor));
    }

    /** Factura y cobra el saldo pendiente de la orden (total − anticipos). */
    @PostMapping("/{id}/balance-invoice")
    public ResponseEntity<SaleDto> billBalance(
            @PathVariable Long id,
            @Valid @RequestBody ServiceOrderPaymentRequest request,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        return ResponseEntity.status(HttpStatus.CREATED).body(serviceOrderService.billBalance(id, request, actor));
    }

    @PostMapping("/{id}/notes")
    public ResponseEntity<ServiceOrderNoteDto> addNote(
            @PathVariable Long id,
            @Valid @RequestBody AddNoteRequest request,
            Principal principal
    ) {
        accessGuard.requireEnabled();
        String actor = principal != null ? principal.getName() : null;
        ServiceOrderNoteDto note = serviceOrderService.addNote(id, request, actor);
        return ResponseEntity.status(HttpStatus.CREATED).body(note);
    }

    @DeleteMapping("/{orderId}/notes/{noteId}")
    public ResponseEntity<Void> deleteNote(
            @PathVariable Long orderId,
            @PathVariable Long noteId
    ) {
        accessGuard.requireEnabled();
        serviceOrderService.deleteNote(orderId, noteId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/items")
    public ResponseEntity<ServiceOrderItemDto> addItem(
            @PathVariable Long id,
            @Valid @RequestBody AddServiceOrderItemRequest request
    ) {
        accessGuard.requireEnabled();
        return ResponseEntity.status(HttpStatus.CREATED).body(serviceOrderService.addItem(id, request));
    }

    @PutMapping("/{orderId}/items/{itemId}")
    public ResponseEntity<ServiceOrderItemDto> updateItem(
            @PathVariable Long orderId,
            @PathVariable Long itemId,
            @Valid @RequestBody UpdateServiceOrderItemRequest request
    ) {
        accessGuard.requireEnabled();
        return ResponseEntity.ok(serviceOrderService.updateItem(orderId, itemId, request));
    }

    @DeleteMapping("/{orderId}/items/{itemId}")
    public ResponseEntity<Void> removeItem(
            @PathVariable Long orderId,
            @PathVariable Long itemId
    ) {
        accessGuard.requireEnabled();
        serviceOrderService.removeItem(orderId, itemId);
        return ResponseEntity.noContent().build();
    }
}
