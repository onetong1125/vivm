package com.ttt.vivm.controller;

import com.ttt.vivm.cycle.application.OperationAppService;
import com.ttt.vivm.cycle.application.VmAppService;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationStatus;
import com.ttt.vivm.cycle.port.ExternalOperationException;
import com.ttt.vivm.dto.OperationResponseDTO;
import com.ttt.vivm.dto.OperationViewDTO;
import com.ttt.vivm.model.User;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/operations")
public class OperationController {
    private static final Logger log = LoggerFactory.getLogger(OperationController.class);
    private final OperationAppService operations;

    private final VmAppService vms;

    public OperationController(OperationAppService operations, VmAppService vms) {
        this.vms = vms;
        this.operations = operations;
    }

    @PostMapping("/{id}/review-start")
    public ResponseEntity<?> reviewStart(@PathVariable String id, @AuthenticationPrincipal User actor) {
        try {
            var result = vms.reviewStart(actor.getUserId(), id);
            if (result.isEmpty()) {
                return ResponseEntity.status(409).body(OperationResponseDTO.error(id, "Operation is not awaiting start review"));
            }
            return ResponseEntity.ok(new OperationViewDTO(result.get()));
        } catch (DataAccessException | TransactionException error) {
            return persistenceFailure(id, error);
        } catch (NoSuchElementException unavailable) {
            return ResponseEntity.notFound().build();
        } catch (ExternalOperationException unavailable) {
            return ResponseEntity.status(503).body(OperationResponseDTO.error(id, "Unable to confirm VM runtime"));
        }
    }

    @PostMapping("/{id}/review-destroy")
    public ResponseEntity<?> reviewDestroy(@PathVariable String id, @AuthenticationPrincipal User actor) {
        try {
            var result = vms.reviewDestroy(actor.getUserId(), id);
            if (result.isEmpty()) {
                return ResponseEntity.status(409).body(OperationResponseDTO.error(id, "Operation is not awaiting destroy review"));
            }
            var task = result.get();
            return ResponseEntity.ok(new OperationViewDTO(task,
                    task.status() == OperationStatus.SUCCEEDED ? "VM stop confirmed" : "VM still active"));
        } catch (DataAccessException | TransactionException error) {
            return persistenceFailure(id, error);
        } catch (NoSuchElementException unavailable) {
            return ResponseEntity.notFound().build();
        } catch (ExternalOperationException unavailable) {
            return ResponseEntity.status(503).body(OperationResponseDTO.error(id, "Unable to confirm VM state"));
        }
    }

    @PostMapping("/{id}/retry-destroy")
    public ResponseEntity<?> retryDestroy(@PathVariable String id, @RequestParam long version,
                                         @AuthenticationPrincipal User actor) {
        try {
            var result = vms.retryDestroy(actor.getUserId(), id, version);
            if (result.isEmpty()) {
                return ResponseEntity.status(409).body(OperationResponseDTO.error(id, "Refresh operation before retrying"));
            }
            return ResponseEntity.ok(new OperationViewDTO(result.get()));
        } catch (DataAccessException | TransactionException error) {
            return persistenceFailure(id, error);
        } catch (NoSuchElementException unavailable) {
            return ResponseEntity.notFound().build();
        } catch (VmAppService.VmOperationFailure failure) {
            return ResponseEntity.status(503).body(new OperationViewDTO(failure.operation()));
        }
    }

    private ResponseEntity<OperationResponseDTO> persistenceFailure(String id, RuntimeException cause) {
        log.error("Failed to process operation {}", id, cause);
        return ResponseEntity.internalServerError().body(OperationResponseDTO.error(id, "Unable to process operation"));
    }

    @GetMapping("/{id}")
    public ResponseEntity<OperationViewDTO> findById(@PathVariable String id, @AuthenticationPrincipal User actor) {
        return ResponseEntity.of(operations.findOwnOperation(actor.getUserId(), id).map(OperationViewDTO::new));
    }
}
