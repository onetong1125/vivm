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

    /** A template claims both names. A clone claims its VM name and the existing image pool. */
    void admitVmCreation(String name, Integer imageId, OperationE task);

    void reserveCreationChain(int imageId, OperationE task);

    /** Settle occupancy after a known VM outcome; a null ID means no running VM to bind. */
    void finishVmCreation(OperationE expected, OperationE result, Integer runningVmId);

    class CreationConflict extends RuntimeException {
        public CreationConflict(String message) {
            super(message);
        }
    }

    void release(int poolId, String operationId);
}
