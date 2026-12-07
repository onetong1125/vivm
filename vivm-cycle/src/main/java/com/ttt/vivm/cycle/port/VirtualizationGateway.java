package com.ttt.vivm.cycle.port;

import java.util.Optional;

public interface VirtualizationGateway {

    VirtualMachineRuntime createModelVm(String vmName, String diskPath, String isoPath);

    VirtualMachineRuntime createCloneVm(String vmName, String diskPath);

    VirtualMachineRuntime startVm(String vmName);

    /** Empty for an inactive VM. An unavailable state or endpoint raises ExternalOperationException. */
    Optional<String> findRunningVncEndpoint(String vmName);

    boolean isVmStopped(String vmName);

    /** Returns true only when the VM is confirmed inactive. */
    boolean forceStopVm(String vmName);

    VirtualMachineRuntime restartVm(String vmName);

    void deleteVm(String vmName);

    record VirtualMachineRuntime(
            boolean running,
            long diskCapacityBytes,
            String macAddress,
            String vncEndpoint,
            String uuid) {
    }
}
