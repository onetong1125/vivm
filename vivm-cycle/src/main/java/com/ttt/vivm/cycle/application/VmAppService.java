package com.ttt.vivm.cycle.application;

import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import java.util.Optional;

public interface VmAppService {
    /** Empty means admission was refused and no operation was created. */
    Optional<OperationE> startVm(int actorId, String vmName);

    Optional<OperationE> reviewStart(int actorId, String operationId);

    Optional<OperationE> destroyVm(int actorId, String vmName);

    /** Empty means the operation is outside the manual review step. */
    Optional<OperationE> reviewDestroy(int actorId, String operationId);

    Optional<OperationE> retryDestroy(int actorId, String operationId, long expectedVersion);

    class StartFailure extends VmOperationFailure {
        public StartFailure(OperationE operation, RuntimeException cause) {
            super(operation, cause);
        }
    }

    class VmOperationFailure extends RuntimeException {
        private final OperationE operation;

        public VmOperationFailure(OperationE operation, RuntimeException cause) {
            super(cause.getMessage(), cause);
            this.operation = operation;
        }

        public OperationE operation() {
            return operation;
        }
    }
}
