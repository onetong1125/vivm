package com.ttt.vivm.cycle.domain.operation.repo;

import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.port.VirtualizationGateway.VirtualMachineRuntime;
import java.util.Optional;

public interface PoolAdmissionRepository {
    /** Creates the operation only if it can reserve the pool in the same transaction. */
    boolean tryAdmit(int poolId, OperationE operation);

    /** Reserves the bound pool and image chain together with the VM start task. */
    boolean tryAdmitVmStart(int vmId, OperationE operation);

    /** Returns the captured start holder only after the stop task has reserved the pool. */
    Optional<String> tryAdmitVmDestroy(int vmId, OperationE operation);

    /** A template claims both names. A clone claims its VM name and the existing image pool. */
    void admitVmCreation(String name, Integer imageId, OperationE task);

    void reserveCreationChain(int imageId, OperationE task);

    void completeVmCreation(OperationE expected, OperationE completed, String name, int imageId,
                            VirtualMachineRuntime runtime);

    void recordRejectedVmCreation(OperationE expected, OperationE result);

    class CreationConflict extends RuntimeException {
        public CreationConflict(String message) {
            super(message);
        }
    }

    void release(int poolId, String operationId);
}
