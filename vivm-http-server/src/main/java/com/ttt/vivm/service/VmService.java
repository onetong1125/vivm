package com.ttt.vivm.service;

import com.ttt.vivm.cycle.application.VmAppService.VmOperationFailure;
import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.operation.repo.OperationRepository;
import com.ttt.vivm.cycle.domain.operation.repo.PoolAdmissionRepository;
import com.ttt.vivm.cycle.port.ExternalOperationException;
import com.ttt.vivm.cycle.port.VirtualizationGateway;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import com.ttt.vivm.model.*;
import com.ttt.vivm.repository.ImgRepository;
import com.ttt.vivm.repository.ImgVmRepository;
import com.ttt.vivm.repository.UserVmRepository;
import com.ttt.vivm.repository.VmRepository;
import jakarta.transaction.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.util.*;

@Service
public class VmService {
    private final VirtualizationGateway virtualizationGateway;
    private final VmRepository vmRepository;
    private final UserVmRepository userVmRepository;
    private final ImgVmRepository imgVmRepository;
    private final ImgRepository imgRepository;
    private final ImageService imageService;
    private final PoolAdmissionRepository admissions;
    private final OperationRepository operations;

    private static final Logger logger = LoggerFactory.getLogger(VmService.class);

    public static final String isoFileDir = "/home/xuyitong/isoFile/";

    public VmService(
            VirtualizationGateway virtualizationGateway,
            VmRepository vmRepository,
            UserVmRepository userVmRepository,
            ImgVmRepository imgVmRepository,
            ImgRepository imgRepository,
            ImageService imageService, PoolAdmissionRepository admissions, OperationRepository operations) {
        this.admissions = admissions;
        this.operations = operations;
        this.virtualizationGateway = virtualizationGateway;
        this.vmRepository = vmRepository;
        this.userVmRepository = userVmRepository;
        this.imgVmRepository = imgVmRepository;
        this.imgRepository = imgRepository;
        this.imageService = imageService;
    }


    /**
     * 检查虚拟机是否已经存在
     * @param vmName 虚拟机名称
     * @return true:虚拟机存在; false:虚拟机不存在
     */
    public boolean existsVm(String vmName) {
        return vmRepository.existsByVmName(vmName);
    }
    // --------------------------------创建虚拟机-----------------------------------
    public String createModelVm(String name, long size, String iso, User actor) {
        return createReserved(name, actor, OperationType.CREATE_MODEL_VM, null,
                () -> imageService.createBaseImage(name, name, size, actor),
                img -> virtualizationGateway.createModelVm(name, img.getBackImgPath(), isoFileDir + iso));
    }

    public String createCloneVm(String name, Img image, User actor) {
        return createReserved(name, actor, OperationType.CREATE_CLONE_VM, image.getImgId(), () -> image,
                img -> virtualizationGateway.createCloneVm(name, img.getVmImgPath()));
    }

    private String createReserved(String name, User actor, OperationType type, Integer imageId,
                                  Supplier<Img> resolveImage, Function<Img, VirtualizationGateway.VirtualMachineRuntime> defineVm) {
        OperationE task = OperationE.start(UUID.randomUUID().toString(), actor.getUserId(), type, LocalDateTime.now());
        admissions.admitVmCreation(name, imageId, task);
        try {
            OperationE executing = operations.update(task, task.beginRemoteExecution());
            executeCreation(name, actor, type, resolveImage, defineVm, executing);
            return task.id();
        } catch (DataAccessException | TransactionException | ConcurrentModificationException error) {
            throw new VmOperationFailure(task, error);
        }
    }

    private void executeCreation(String name, User actor, OperationType type, Supplier<Img> resolveImage,
                                 Function<Img, VirtualizationGateway.VirtualMachineRuntime> defineVm, OperationE executing) {
        Img img;
        VirtualizationGateway.VirtualMachineRuntime runtime;
        try {
            img = resolveImage.get();
            if (type == OperationType.CREATE_MODEL_VM) {
                admissions.reserveCreationChain(img.getImgId(), executing);
            }
            runtime = defineVm.apply(img);
        } catch (PoolAdmissionRepository.CreationConflict conflict) {
            // The template pool and base image already exist.
            throw new VmOperationFailure(operations.update(executing, executing.requireReview()), conflict);
        } catch (ExternalOperationException external) {
            boolean poolRejected = type == OperationType.CREATE_MODEL_VM
                    && Set.of("CREATE_POOL", "CREATE_POOL_DIRECTORY").contains(external.operation());
            boolean vmRejected = Set.of("CREATE_VM", type.name()).contains(external.operation());
            if (external.outcome() == ExternalOperationException.Outcome.FAILED && (poolRejected || vmRejected)) {
                // A rejected template VM leaves its already-created pool and base image for review.
                OperationE result = type == OperationType.CREATE_MODEL_VM && vmRejected
                        ? executing.requireReview() : executing.failRemoteExecution(LocalDateTime.now());
                admissions.finishVmCreation(executing, result, null);
                throw new VmOperationFailure(result, external);
            }
            throw new VmOperationFailure(operations.update(executing, executing.requireReview()), external);
        } catch (DataAccessException error) {
            throw new VmOperationFailure(operations.update(executing, executing.requireReview()), error);
        }

        OperationE current = executing;
        try {
            current = operations.update(current, current.markRemoteSucceeded());
            current = operations.update(current, current.beginMetadataUpdate());
            int vmId = saveCreatedVm(name, type, img, runtime, actor);
            admissions.finishVmCreation(current, current.succeed(LocalDateTime.now()), runtime.running() ? vmId : null);
        } catch (DataAccessException error) {
            throw new VmOperationFailure(operations.update(current, current.requireReview()), error);
        }
    }

    private int saveCreatedVm(String vmName, OperationType type, Img img,
                               VirtualizationGateway.VirtualMachineRuntime runtime, User currentUser) {
        // 保存虚拟机元数据到数据库
        Vm vm = new Vm();
        vm.setVmName(vmName);
        vm.setVmType(type == OperationType.CREATE_MODEL_VM ? Vm.MODEL_VM_TYPE : Vm.CLONE_VM_TYPE);
        vm.setVmStatus(runtime.running() ? Vm.RUNNING_STATUS : Vm.STOPPED_STATUS);
        vm.setVmCreateTime(LocalDateTime.now());
        vm.setVmSize(runtime.diskCapacityBytes());
        vm.setVmMac(runtime.macAddress());
        vm.setVmVnc(runtime.vncEndpoint());
        vm.setVmUuid(runtime.uuid());
        vmRepository.save(vm);

        // 保存用户和虚拟机的关系数据到数据库
        UserVmId userVmId = new UserVmId(currentUser.getUserId(), vm.getVmId());
        UserVm userVm = new UserVm();
        userVm.setId(userVmId);
        userVm.setUser(currentUser);
        userVm.setVm(vm);
        userVmRepository.save(userVm);

        // 保存虚拟机和虚拟镜像的关系到数据库
        ImgVmId imgVmId = new ImgVmId(img.getImgId(), vm.getVmId());
        ImgVm imgVm = new ImgVm();
        imgVm.setId(imgVmId);
        imgVm.setImg(img);
        imgVm.setVm(vm);
        imgVmRepository.save(imgVm);

        // 如果虚拟机在运行，锁定虚拟镜像
        if (runtime.running()) {
            imageService.lockImageById(img.getImgId());
        }
        return vm.getVmId();
    }

    // --------------------------------操作虚拟机-----------------------------------
    // 重启虚拟机
    public String restartVm(String vmName) {
        VirtualizationGateway.VirtualMachineRuntime runtime = virtualizationGateway.restartVm(vmName);
        // 同步数据库中的虚拟机状态
        Optional<Vm> vmOptional = vmRepository.findByVmName(vmName);

        if (vmOptional.isPresent()) {
            Vm vm = vmOptional.get();
            vm.setVmStatus(runtime.running() ? Vm.RUNNING_STATUS : Vm.STOPPED_STATUS);
            vm.setVmVnc(runtime.vncEndpoint());
            vmRepository.save(vm);   // 保存到数据库
            // 对虚拟机对应的虚拟镜像上锁
            int imgId = vm.getImgVm().getImg().getImgId();
            imageService.lockImageById(imgId);
            return "VM " + vmName + " restarted";
        }

        return "VM " + vmName + " restarted but doesn't exist in database.";
    }

    /**
     * 删除虚拟机
     * @param vmName 虚拟机名称
     * @return 操作结果
     */
    @Transactional
    public String deleteVm(String vmName) {
        virtualizationGateway.deleteVm(vmName);
        // 从数据库中查找并删除对应的vm记录，user_vm记录，img_vm记录
        Optional<Vm> vmOptional = vmRepository.findByVmName(vmName);
        if (vmOptional.isPresent()) {
            Vm vm = vmOptional.get();
            int vmId = vm.getVmId();
            // 删除user_vm相关记录
            List<UserVm> userVms = userVmRepository.findByVm_VmId(vmId);
            for (UserVm userVm : userVms) {
                userVmRepository.delete(userVm);
            }
            // 对img解锁（如果上锁了）
            int imgId = vm.getImgVm().getImg().getImgId();
            imageService.unlockImageById(imgId);
            // 在数据库删除img_vm相关记录
            Optional<ImgVm> imgVmOptional = imgVmRepository.findByVm_VmId(vmId);
            ImgVm imgVm = imgVmOptional.get();      // 不检查isPresent，否则会有引用非持久化对象报错
            imgVmRepository.delete(imgVm);
            // 删除数据库中vm相关记录
            vmRepository.delete(vm);
            return "VM " + vmName + " undefined";
        }


        return "VM " + vmName + " undefined but didn't exist in database.";
    }

    // --------------------------------获取虚拟机-----------------------------------

    /**
     * 获取可作为模版虚拟机的列表
     * @return
     */
    public List<Vm> getAllAvailableModelVms() {
        return vmRepository.findByVmStatusNot(Vm.RUNNING_STATUS);
    }

    /**
     * 获取所有虚拟机
     * @return
     */
    public List<Vm> getAllVms() {
        return  vmRepository.findAll();
    }

    /**
     * 根据名称搜索虚拟机
     * @param name
     * @return
     */
    public List<Vm> searchVmsByName(String name) {
        return vmRepository.findByVmNameContaining(name);
    }

    /**
     * 根据ID查找虚拟机
     *
     * @param id 虚拟机ID
     * @return 包含虚拟机信息的Optional对象
     */
    public Optional<Vm> findById(int id) {
        return vmRepository.findById(id);
    }
    // --------------------------------获取虚拟机数据-----------------------------------

    /**
     * 查看是否有以img为镜像的正在运行的虚拟机
     * @param img 镜像对象
     * @return true有正在运行的，false无正在运行的
     */
    public boolean hasRunningVm(Img img) {
        List<ImgVm> imgVms = imgVmRepository.findByImg_ImgId(img.getImgId());
        for (ImgVm imgVm : imgVms) {
            if (imgVm.getVm().getVmStatus() == Vm.RUNNING_STATUS) {
                return  true;
            }
        }
        return false;
    }

}
