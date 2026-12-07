package com.ttt.vivm.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record OperationResponseDTO(String operationId, String status, String message, String outcome) {
    public static OperationResponseDTO success(String id, String message) {
        return new OperationResponseDTO(id, "success", message, null);
    }

    public static OperationResponseDTO error(String id, String message) {
        return new OperationResponseDTO(id, "error", message, null);
    }
}
