package com.ttt.vivm.dao.operation.repo.impl;

import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.operation.repo.PoolAdmissionRepository;
import com.ttt.vivm.cycle.domain.resource.image.repo.ImageOccupancyRepository;
import com.ttt.vivm.dao.operation.assembler.OperationAssembler;
import com.ttt.vivm.dao.operation.mapper.OperationMapper;
import com.ttt.vivm.dao.operation.mapper.PoolAdmissionMapper;
import com.ttt.vivm.dao.operation.mapper.VmPermissionMapper;
import com.ttt.vivm.dao.operation.record.OperationRecord;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PoolAdmissionRepositoryImpl implements PoolAdmissionRepository {
    private final PoolAdmissionMapper admissions;
    private final VmPermissionMapper permissions;
    private final OperationMapper operations;
    private final ImageOccupancyRepository occupancy;

    public PoolAdmissionRepositoryImpl(PoolAdmissionMapper admissions, VmPermissionMapper permissions,
                                       OperationMapper operations, ImageOccupancyRepository occupancy) {
        this.admissions = admissions;
        this.permissions = permissions;
        this.operations = operations;
        this.occupancy = occupancy;
    }

    @Override
    @Transactional(transactionManager = "jdbcTransactionManager", isolation = Isolation.READ_COMMITTED)
    public boolean tryAdmit(int poolId, OperationE operation) {
        admissions.lockPool(poolId);
        if (admissions.findActiveOperation(poolId) != null) {
            return false;
        }

        reserveAndCreateTask(poolId, operation, null, null);
        return true;
    }

    @Override
    @Transactional(transactionManager = "jdbcTransactionManager", isolation = Isolation.READ_COMMITTED)
    public boolean tryAdmitVmStart(int vmId, OperationE operation) {
        PoolAdmissionMapper.VmTarget target = lockAuthorizedVmTarget(vmId, operation.actorId(), OperationType.START_VM);
        if (admissions.findActiveOperation(target.poolId()) != null) {
            return false;
        }
        if (!occupancy.tryAcquireForVmStart(target.imageId(), vmId, operation.id(), operation.createdAt())) {
            return false;
        }
        reserveAndCreateTask(target.poolId(), operation, Integer.toString(vmId), null);
        return true;
    }

    @Override
    @Transactional(transactionManager = "jdbcTransactionManager", isolation = Isolation.READ_COMMITTED)
    public Optional<String> tryAdmitVmDestroy(int vmId, OperationE operation) {
        PoolAdmissionMapper.VmTarget target = lockAuthorizedVmTarget(vmId, operation.actorId(), OperationType.DESTROY_VM);
        if (admissions.findActiveOperation(target.poolId()) != null) {
            return Optional.empty();
        }
        String holder = admissions.findWriteHolder(target.imageId(), vmId);
        if (holder == null) {
            return Optional.empty();
        }
        // The destroy command snapshot is the exact start holder to release after confirmed stop.
        reserveAndCreateTask(target.poolId(), operation, Integer.toString(vmId), holder);
        return Optional.of(holder);
    }

    private PoolAdmissionMapper.VmTarget lockAuthorizedVmTarget(int vmId, int actorId, OperationType requiredPermission) {
        PoolAdmissionMapper.VmTarget target = admissions.lockVmTarget(vmId);
        if (target == null || !permissions.canOperateVm(actorId, vmId, target.poolId(), requiredPermission)) {
            throw new NoSuchElementException("VM unavailable");
        }
        return target;
    }

    private void reserveAndCreateTask(int poolId, OperationE operation, String resourceId, String commandSnapshot) {
        admissions.reserve(poolId, operation.id(), operation.createdAt());
        OperationRecord record = OperationAssembler.toRecord(operation);
        record.poolId = poolId;
        record.resourceId = resourceId;
        record.commandSnapshot = commandSnapshot;
        operations.insert(record);
    }

    @Override
    public void release(int poolId, String operationId) {
        admissions.release(poolId, operationId);
    }
}
