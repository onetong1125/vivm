package com.ttt.vivm.cycle.domain.resource.image.repo;

import java.time.LocalDateTime;

public interface ImageOccupancyRepository {
    /** Acquires the whole chain. A null vmId reserves it under the creation operation ID before the VM row exists. */
    boolean tryAcquireForVmStart(int imageId, Integer vmId, String holderId, LocalDateTime acquiredAt);

    /** Releases the chain for one VM start. Repeating the release is safe. */
    void releaseForVm(int vmId, String holderId);
}
