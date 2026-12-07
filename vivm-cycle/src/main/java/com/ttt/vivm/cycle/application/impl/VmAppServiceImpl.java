package com.ttt.vivm.cycle.application.impl;

import com.ttt.vivm.cycle.application.VmAppService;
import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationStatus;
import com.ttt.vivm.cycle.domain.resource.machine.repo.VmLifecycleRepository.VmOperationTarget;
import com.ttt.vivm.cycle.domain.operation.repo.OperationRepository;
import com.ttt.vivm.cycle.domain.operation.repo.PoolAdmissionRepository;
import com.ttt.vivm.cycle.domain.resource.machine.repo.VmLifecycleRepository;
import com.ttt.vivm.cycle.port.ExternalOperationException;
import com.ttt.vivm.cycle.port.VirtualizationGateway;
import java.time.LocalDateTime;
import java.util.ConcurrentModificationException;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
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
        return executeAdmitted(task, executing -> start(vmId, vmName, executing));
    }

    private OperationE start(int vmId, String vmName, OperationE executing) {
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
    public Optional<OperationE> reviewStart(int actorId, String operationId) {
        VmOperationTarget target = authorizedVmOperationTarget(actorId, operationId, OperationType.START_VM);
        OperationE task = operations.findByIdAndActorId(operationId, actorId).orElseThrow();
        if (task.status() == OperationStatus.SUCCEEDED) {
            return Optional.of(task);
        }
        if (!task.awaitsStartReview()) {
            return Optional.empty();
        }
        Optional<String> vnc = gateway.findRunningVncEndpoint(target.vmName());
        if (vnc.isEmpty()) {
            return Optional.of(task);
        }
        OperationE completed = task.confirmStartRunning(LocalDateTime.now());
        try {
            vms.completeStart(target.vmId(), vnc.get(), task, completed);
        } catch (ConcurrentModificationException conflict) {
            return completedByConcurrentReview(operationId, actorId);
        }
        return Optional.of(completed);
    }

    private Optional<OperationE> completedByConcurrentReview(String operationId, int actorId) {
        return operations.findByIdAndActorId(operationId, actorId)
                .filter(task -> task.status() == OperationStatus.SUCCEEDED);
    }

    @Override
    public Optional<OperationE> destroyVm(int actorId, String vmName) {
        int vmId = findVmId(vmName);
        OperationE task = newTask(actorId, OperationType.DESTROY_VM);
        Optional<String> startHolder = admissions.tryAdmitVmDestroy(vmId, task);
        if (startHolder.isEmpty()) {
            return Optional.empty();
        }

        return executeAdmitted(task, executing -> destroy(vmId, vmName, startHolder.get(), executing));
    }

    @Override
    public Optional<OperationE> reviewDestroy(int actorId, String operationId) {
        VmOperationTarget target = authorizedVmOperationTarget(actorId, operationId, OperationType.DESTROY_VM);
        OperationE task = operations.findByIdAndActorId(operationId, actorId).orElseThrow();
        if (task.status() == OperationStatus.SUCCEEDED) {
            return Optional.of(task);
        }
        if (!task.awaitsDestroyReview()) {
            return Optional.empty();
        }
        if (!gateway.isVmStopped(target.vmName())) {
            return Optional.of(task);
        }
        OperationE completed = task.confirmDestroyStopped(LocalDateTime.now());
        try {
            vms.completeDestroy(target.vmId(), target.startHolder(), task, completed);
        } catch (ConcurrentModificationException conflict) {
            return completedByConcurrentReview(operationId, actorId);
        }
        return Optional.of(completed);
    }

    @Override
    public Optional<OperationE> retryDestroy(int actorId, String operationId, long expectedVersion) {
        VmOperationTarget target = authorizedVmOperationTarget(actorId, operationId, OperationType.DESTROY_VM);
        OperationE task = operations.findByIdAndActorId(operationId, actorId).orElseThrow();
        if (task.version() != expectedVersion || !task.canRetryDestroy()) {
            return Optional.empty();
        }
        OperationE attempt = task.beginDestroyRetry();
        if (!operations.tryUpdate(task, attempt)) {
            return Optional.empty();
        }

        try {
            if (!gateway.isVmStopped(target.vmName()) && !gateway.forceStopVm(target.vmName())) {
                throw review(attempt, new IllegalStateException("VM is still active after forced stop"));
            }
            OperationE completed = attempt.confirmDestroyStopped(LocalDateTime.now());
            vms.completeDestroy(target.vmId(), target.startHolder(), attempt, completed);
            return Optional.of(completed);
        } catch (ExternalOperationException | DataAccessException | TransactionException error) {
            // Even a rejected retry cannot settle the original unconfirmed stop.
            throw review(attempt, error);
        }
    }

    private VmOperationTarget authorizedVmOperationTarget(int actorId, String operationId, OperationType type) {
        return vms.findAuthorizedVmOperationTarget(operationId, actorId, type)
                .orElseThrow(() -> new NoSuchElementException("Operation unavailable"));
    }

    private OperationE destroy(int vmId, String vmName, String startHolder, OperationE executing) {
        boolean stopped;
        try {
            stopped = gateway.forceStopVm(vmName);
        } catch (ExternalOperationException error) {
            throw remoteFailure(vmId, executing, error);
        }
        if (!stopped) {
            throw review(executing, new IllegalStateException("VM is still active after forced stop"));
        }
        return finish(executing, (updating, completed) -> vms.completeDestroy(vmId, startHolder, updating, completed));
    }

    private Optional<OperationE> executeAdmitted(OperationE task, Function<OperationE, OperationE> execute) {
        try {
            OperationE executing = operations.update(task, task.beginRemoteExecution());
            return Optional.of(execute.apply(executing));
        } catch (DataAccessException | TransactionException | ConcurrentModificationException error) {
            // Admission committed this ID even if a later transition could not be persisted.
            throw failure(task, error);
        }
    }

    private int findVmId(String vmName) {
        return vms.findVmId(vmName).orElseThrow(() -> new NoSuchElementException("VM unavailable"));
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

    private OperationE finish(OperationE executing, BiConsumer<OperationE, OperationE> commitMetadata) {
        OperationE current = executing;
        try {
            current = operations.update(current, current.markRemoteSucceeded());
            current = operations.update(current, current.beginMetadataUpdate());
            OperationE completed = current.succeed(LocalDateTime.now());
            commitMetadata.accept(current, completed);
            return completed;
        } catch (DataAccessException error) {
            throw review(current, error);
        }
    }
}
