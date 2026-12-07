package com.ttt.vivm.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationStatus;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationStep;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;

public record OperationViewDTO(String operationId, OperationType operationType,
                               OperationStatus status, OperationStep step, long version,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String message) {
    public OperationViewDTO(OperationE operation) {
        this(operation, null);
    }

    public OperationViewDTO(OperationE operation, String message) {
        this(operation.id(), operation.operationType(), operation.status(), operation.step(), operation.version(), message);
    }
}
