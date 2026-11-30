package com.ttt.vivm.cycle.application.impl;

import com.ttt.vivm.cycle.application.VmAppService;
import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.operation.repo.OperationRepository;
import com.ttt.vivm.cycle.domain.operation.repo.PoolAdmissionRepository;
import com.ttt.vivm.cycle.domain.resource.machine.repo.VmLifecycleRepository;
import com.ttt.vivm.cycle.port.ExternalOperationException;
import com.ttt.vivm.cycle.port.VirtualizationGateway;
import java.time.LocalDateTime;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

@Service
public class VmAppServiceImpl implements VmAppService {
    private final VmLifecycleRepository vms;
    private final OperationRepository operations;
    private final PoolAdmissionRepository admissions;
    private final VirtualizationGateway gateway;

    public VmAppServiceImpl(VmLifecycleRepository vms, OperationRepository operations, PoolAdmissionRepository admissions,
                            VirtualizationGateway gateway) {
        this.vms = vms;
        this.operations = operations;
        this.admissions = admissions;
        this.gateway = gateway;
    }

    @Override
    public Optional<OperationE> startVm(int actorId, String vmName) {
        int vmId = findVmId(vmName);
        OperationE task = newTask(actorId, OperationType.START_VM);
        if (!admissions.tryAdmitVmStart(vmId, task)) {
            return Optional.empty();
        }
        OperationE executing = operations.update(task, task.beginRemoteExecution());
        VirtualizationGateway.VirtualMachineRuntime runtime;
        try {
            runtime = gateway.startVm(vmName);
        } catch (ExternalOperationException error) {
            throw remoteFailure(vmId, executing, error);
        }
        if (!runtime.running()) {
            throw review(executing, new IllegalStateException("VM did not report a running state after start"));
        }
        return finish(executing, (updating, completed) -> vms.completeStart(vmId, runtime.vncEndpoint(), updating, completed));
    }

    @Override
    public Optional<OperationE> destroyVm(int actorId, String vmName) {
        int vmId = findVmId(vmName);
        OperationE task = newTask(actorId, OperationType.DESTROY_VM);
        Optional<String> startHolder = admissions.tryAdmitVmDestroy(vmId, task);
        if (startHolder.isEmpty()) {
            return Optional.empty();
        }

        OperationE executing = operations.update(task, task.beginRemoteExecution());
        boolean stopped;
        try {
            stopped = gateway.forceStopVm(vmName);
        } catch (ExternalOperationException error) {
            throw remoteFailure(vmId, executing, error);
        }
        if (!stopped) {
            throw review(executing, new IllegalStateException("VM is still active after forced stop"));
        }
        return finish(executing, (updating, completed) -> vms.completeDestroy(vmId, startHolder.get(), updating, completed));
    }

    private int findVmId(String vmName) {
        return vms.findVmId(vmName).orElseThrow(() -> new NoSuchElementException("Unknown VM " + vmName));
    }

    private OperationE newTask(int actorId, OperationType type) {
        return OperationE.start(UUID.randomUUID().toString(), actorId, type, LocalDateTime.now());
    }

    private VmOperationFailure remoteFailure(int vmId, OperationE executing, ExternalOperationException error) {
        if (error.outcome() == ExternalOperationException.Outcome.FAILED) {
            OperationE failed = executing.failRemoteExecution(LocalDateTime.now());
            vms.recordFailure(vmId, executing, failed);
            return failure(failed, error);
        }
        return review(executing, error);
    }

    private VmOperationFailure review(OperationE task, RuntimeException cause) {
        return failure(operations.update(task, task.requireReview()), cause);
    }

    private VmOperationFailure failure(OperationE task, RuntimeException cause) {
        return task.operationType() == OperationType.START_VM ? new StartFailure(task, cause) : new VmOperationFailure(task, cause);
    }

    private Optional<OperationE> finish(OperationE executing, BiConsumer<OperationE, OperationE> commitMetadata) {
        OperationE current = executing;
        try {
            current = operations.update(current, current.markRemoteSucceeded());
            current = operations.update(current, current.beginMetadataUpdate());
            OperationE completed = current.succeed(LocalDateTime.now());
            commitMetadata.accept(current, completed);
            return Optional.of(completed);
        } catch (DataAccessException error) {
            throw review(current, error);
        }
    }
}
