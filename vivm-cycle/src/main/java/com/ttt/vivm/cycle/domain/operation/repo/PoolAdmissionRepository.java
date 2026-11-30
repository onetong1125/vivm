package com.ttt.vivm.cycle.domain.operation.repo;

import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import java.util.Optional;

public interface PoolAdmissionRepository {
    /** Creates the operation only if it can reserve the pool in the same transaction. */
    boolean tryAdmit(int poolId, OperationE operation);

    /** Reserves the bound pool and image chain together with the VM start task. */
    boolean tryAdmitVmStart(int vmId, OperationE operation);

    /** Returns the captured start holder only after the stop task has reserved the pool. */
    Optional<String> tryAdmitVmDestroy(int vmId, OperationE operation);

    void release(int poolId, String operationId);
}
