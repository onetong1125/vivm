package com.ttt.vivm.dao.operation.repo.impl;

import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.operation.repo.OperationRepository;
import com.ttt.vivm.cycle.domain.resource.image.repo.ImageOccupancyRepository;
import com.ttt.vivm.cycle.domain.resource.machine.repo.VmLifecycleRepository;
import com.ttt.vivm.dao.operation.mapper.VmLifecycleMapper;
import com.ttt.vivm.dao.operation.mapper.VmPermissionMapper;
import java.util.Optional;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class VmLifecycleRepositoryImpl implements VmLifecycleRepository {
    private final VmLifecycleMapper mapper;
    private final OperationRepository operations;
    private final ImageOccupancyRepository occupancy;

    private final VmPermissionMapper permissions;

    public VmLifecycleRepositoryImpl(VmLifecycleMapper mapper, OperationRepository operations,
                                     ImageOccupancyRepository occupancy, VmPermissionMapper permissions) {
        this.permissions = permissions;
        this.mapper = mapper;
        this.operations = operations;
        this.occupancy = occupancy;
    }

    @Override
    public Optional<VmOperationTarget> findAuthorizedVmOperationTarget(String operationId, int actorId, OperationType type) {
        return mapper.findVmOperationTarget(operationId, actorId, type).filter(target ->
                permissions.canOperateVm(actorId, target.vmId(), target.poolId(), type));
    }

    @Override
    public Optional<Integer> findVmId(String vmName) {
        return mapper.findVmId(vmName);
    }

    @Override
    @Transactional("jdbcTransactionManager")
    public void completeStart(int vmId, String vncEndpoint, OperationE updating, OperationE completed) {
        operations.update(updating, completed);
        if (mapper.markRunning(vmId, vncEndpoint) != 1) {
            throw new DataRetrievalFailureException("Missing VM " + vmId);
        }
        mapper.markLegacyImageLocked(completed.id());
        mapper.releasePool(completed.id());
    }

    @Override
    @Transactional("jdbcTransactionManager")
    public void completeDestroy(int vmId, String startHolder, OperationE updating, OperationE completed) {
        operations.update(updating, completed);
        if (mapper.markStopped(vmId, startHolder) != 1) {
            throw new DataRetrievalFailureException("Missing VM or start occupancy for VM " + vmId);
        }
        mapper.markLegacyImageUnlocked(vmId, startHolder);
        occupancy.releaseForVm(vmId, startHolder);
        mapper.releasePool(completed.id());
    }

    @Override
    @Transactional("jdbcTransactionManager")
    public void recordFailure(int vmId, OperationE executing, OperationE failed) {
        operations.update(executing, failed);
        if (failed.operationType() == OperationType.START_VM) {
            occupancy.releaseForVm(vmId, failed.id());
        }
        mapper.releasePool(failed.id());
    }
}
