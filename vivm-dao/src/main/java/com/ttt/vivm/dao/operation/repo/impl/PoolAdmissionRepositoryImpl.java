package com.ttt.vivm.dao.operation.repo.impl;

import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationStatus;
import com.ttt.vivm.cycle.domain.operation.repo.OperationRepository;
import com.ttt.vivm.cycle.domain.operation.repo.PoolAdmissionRepository;
import com.ttt.vivm.cycle.domain.resource.image.repo.ImageOccupancyRepository;
import com.ttt.vivm.cycle.port.VirtualizationGateway.VirtualMachineRuntime;
import com.ttt.vivm.dao.operation.assembler.OperationAssembler;
import com.ttt.vivm.dao.operation.mapper.CreationNameMapper;
import com.ttt.vivm.dao.operation.mapper.VmLifecycleMapper;
import com.ttt.vivm.dao.operation.mapper.OperationMapper;
import com.ttt.vivm.dao.operation.mapper.PoolAdmissionMapper;
import com.ttt.vivm.dao.operation.mapper.VmPermissionMapper;
import com.ttt.vivm.dao.operation.record.OperationRecord;
import com.ttt.vivm.dao.operation.record.VmRecord;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class PoolAdmissionRepositoryImpl implements PoolAdmissionRepository {
    private final PoolAdmissionMapper admissions;
    private final VmPermissionMapper permissions;
    private final OperationMapper operations;
    private final ImageOccupancyRepository occupancy;
    private final CreationNameMapper names;
    private final VmLifecycleMapper lifecycle;
    private final OperationRepository tasks;

    public PoolAdmissionRepositoryImpl(PoolAdmissionMapper admissions, VmPermissionMapper permissions,
                                       OperationMapper operations, ImageOccupancyRepository occupancy,
                                       CreationNameMapper names, VmLifecycleMapper lifecycle, OperationRepository tasks) {
        this.names = names;
        this.lifecycle = lifecycle;
        this.tasks = tasks;
        this.admissions = admissions;
        this.permissions = permissions;
        this.operations = operations;
        this.occupancy = occupancy;
    }

    @Override
    @Transactional(transactionManager = "jdbcTransactionManager", isolation = Isolation.READ_COMMITTED)
    public boolean tryAdmit(int poolId, OperationE operation) {
        admissions.lockPool(poolId);
        if (poolBusy(poolId)) {
            return false;
        }

        reserveAndCreateTask(poolId, operation, null, null);
        return true;
    }

    @Override
    @Transactional(transactionManager = "jdbcTransactionManager", isolation = Isolation.READ_COMMITTED)
    public boolean tryAdmitVmStart(int vmId, OperationE operation) {
        PoolAdmissionMapper.VmTarget target = lockAuthorizedVmTarget(vmId, operation.actorId(), OperationType.START_VM);
        if (poolBusy(target.poolId())) {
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
        if (poolBusy(target.poolId())) {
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

    @Override
    @Transactional(transactionManager = "jdbcTransactionManager", isolation = Isolation.READ_COMMITTED)
    public void admitVmCreation(String name, Integer imageId, OperationE task) {
        Integer poolId = null;
        if (imageId != null) {
            poolId = names.lockImagePool(imageId);
            if (poolBusy(poolId)) {
                throw new CreationConflict("Image pool is busy");
            }
        }
        try {
            names.reserve("VM", name, task.id());
            if (imageId == null) {
                names.reserve("POOL", name, task.id());
            }
        } catch (DuplicateKeyException conflict) {
            throw new CreationConflict("Creation name is already reserved");
        }
        // Recheck committed resources after acquiring the name, including a previous winner's completed VM.
        if (names.vmExists(name) || (imageId == null && names.poolExists(name))) {
            throw new CreationConflict("Creation name is already in use");
        }
        if (imageId != null) {
            reserveCreationChain(imageId, task);
        }
        reserveAndCreateTask(poolId, task, null, name);
    }

    @Override
    public void reserveCreationChain(int imageId, OperationE task) {
        if (!occupancy.tryAcquireForVmStart(imageId, null, task.id(), task.createdAt())) {
            throw new CreationConflict("Image chain is occupied");
        }
    }

    @Override
    @Transactional("jdbcTransactionManager")
    public void completeVmCreation(OperationE expected, OperationE completed, String name, int imageId,
                                   VirtualMachineRuntime runtime) {
        VmRecord vm = new VmRecord();
        vm.vmName = name;
        vm.vmType = expected.operationType() == OperationType.CREATE_MODEL_VM ? 0 : 1;
        vm.vmStatus = runtime.running() ? 1 : 0;
        vm.vmCreateTime = completed.finishedAt();
        vm.vmSize = runtime.diskCapacityBytes();
        vm.vmMac = runtime.macAddress();
        vm.vmVnc = runtime.vncEndpoint();
        vm.vmUuid = runtime.uuid();
        lifecycle.insert(vm);
        lifecycle.linkUser(expected.actorId(), vm.vmId);
        lifecycle.linkImage(imageId, vm.vmId);
        if (runtime.running()) {
            lifecycle.markLegacyImageLocked(expected.id());
        }
        finishVmCreation(expected, completed, runtime.running() ? vm.vmId : null);
    }

    @Override
    @Transactional("jdbcTransactionManager")
    public void recordRejectedVmCreation(OperationE expected, OperationE result) {
        finishVmCreation(expected, result, null);
    }

    private void finishVmCreation(OperationE expected, OperationE result, Integer runningVmId) {
        tasks.update(expected, result);
        if (runningVmId == null) {
            lifecycle.releaseCreationOccupancy(expected.id());
        } else if (lifecycle.bindCreationOccupancy(expected.id(), runningVmId) == 0) {
            throw new DataRetrievalFailureException("Missing creation occupancy for " + expected.id());
        }
        if (result.status() != OperationStatus.REQUIRES_REVIEW) {
            names.release(expected.id());
            lifecycle.releasePool(expected.id());
        }
    }

    private boolean poolBusy(int poolId) {
        return admissions.findActiveOperation(poolId) != null || names.poolBeingCreated(poolId);
    }

    private PoolAdmissionMapper.VmTarget lockAuthorizedVmTarget(int vmId, int actorId, OperationType requiredPermission) {
        PoolAdmissionMapper.VmTarget target = admissions.lockVmTarget(vmId);
        if (target == null || !permissions.canOperateVm(actorId, vmId, target.poolId(), requiredPermission)) {
            throw new NoSuchElementException("VM unavailable");
        }
        return target;
    }

    private void reserveAndCreateTask(Integer poolId, OperationE operation, String resourceId, String commandSnapshot) {
        if (poolId != null) {
            admissions.reserve(poolId, operation.id(), operation.createdAt());
        }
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
