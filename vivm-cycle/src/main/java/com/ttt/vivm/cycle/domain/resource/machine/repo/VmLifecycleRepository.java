package com.ttt.vivm.cycle.domain.resource.machine.repo;

import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import java.util.Optional;

public interface VmLifecycleRepository {
    Optional<Integer> findVmId(String vmName);

    record VmOperationTarget(int vmId, String vmName, int poolId, String startHolder) {}

    Optional<VmOperationTarget> findAuthorizedVmOperationTarget(String operationId, int actorId, OperationType type);

    void completeStart(int vmId, String vncEndpoint, OperationE updating, OperationE completed);

    void completeDestroy(int vmId, String startHolder, OperationE updating, OperationE completed);

    void recordFailure(int vmId, OperationE executing, OperationE failed);
}
