package com.ttt.vivm.operation;

import com.jayway.jsonpath.JsonPath;
import com.ttt.vivm.connector.FakeExternalEnvironment;
import com.ttt.vivm.cycle.application.VmAppService;
import com.ttt.vivm.cycle.domain.operation.model.entity.OperationE;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationStatus;
import com.ttt.vivm.cycle.port.ExternalOperationException;
import com.ttt.vivm.cycle.port.VirtualizationGateway;
import com.ttt.vivm.cycle.port.ImageStorageGateway.StoredImage;
import com.ttt.vivm.cycle.domain.operation.model.valueobj.OperationType;
import com.ttt.vivm.cycle.domain.operation.repo.OperationRepository;
import com.ttt.vivm.cycle.domain.operation.repo.PoolAdmissionRepository;
import com.ttt.vivm.cycle.domain.resource.image.repo.ImageOccupancyRepository;
import com.ttt.vivm.model.User;
import com.ttt.vivm.support.MySqlIntegrationSupport;
import java.time.LocalDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdmissionConcurrencyIT {
    private static final String DATABASE = "vivm_r4_admission_it_"
            + UUID.randomUUID().toString().replace("-", "");
    private static final MySqlIntegrationSupport.DatabaseConfig CONFIG = MySqlIntegrationSupport.loadConfig();

    static {
        CONFIG.createDatabase(DATABASE);
    }

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> CONFIG.databaseUrl(DATABASE));
        registry.add("spring.datasource.username", CONFIG::username);
        registry.add("spring.datasource.password", CONFIG::password);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
    }

    @BeforeAll
    static void createActors(@Autowired JdbcTemplate jdbc) {
        // Legacy fixtures use explicit IDs; HTTP creation gets IDs from a separate range.
        jdbc.execute("ALTER TABLE vm AUTO_INCREMENT = 10000");
        jdbc.execute("ALTER TABLE pool AUTO_INCREMENT = 10000");
        jdbc.execute("ALTER TABLE img AUTO_INCREMENT = 10000");
        jdbc.update("""
                INSERT INTO `user` (user_id, user_name, user_pwd, role, oss_space, email, balance) VALUES
                    (7, 'owner', 'unused', 0, 0, 'owner@example.com', 0),
                    (8, 'operator', 'unused', 0, 0, 'operator@example.com', 0),
                    (9, 'admin', 'unused', 1, 0, 'admin@example.com', 0)
                """);
    }

    @AfterAll
    static void removeDatabase() {
        CONFIG.dropDatabase(DATABASE);
    }

    @Autowired private ImageOccupancyRepository occupancy;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private VmAppService vmAppService;
    @MockitoBean private FakeExternalEnvironment gateway;
    @Autowired private PoolAdmissionRepository admissions;
    @Autowired private OperationRepository operations;

    @Test
    void concurrentStartsOnSameLeafCommitExactlyOneWholeChain() throws Exception {
        seedTree(100);
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return acquire(102, 1, "first");
            });
            Future<Boolean> second = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return acquire(102, 2, "second");
            });
            boolean firstWon = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(!firstWon);
            assertThat(rows(100)).containsExactly(
                    "100:READ", "101:READ", "102:WRITE");
            assertThat(jdbc.queryForList("SELECT DISTINCT holder_id FROM image_occupancy WHERE image_id BETWEEN 100 AND 103",
                    String.class)).containsExactly(firstWon ? "first" : "second");
            assertThat(jdbc.queryForList("SELECT DISTINCT vm_id FROM image_occupancy WHERE image_id BETWEEN 100 AND 103",
                    Integer.class)).containsExactly(firstWon ? 1 : 2);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void siblingStartsShareAncestorsAndBlockAWriterOnTheRoot() {
        seedTree(200);
        assertThat(acquire(202, 3, "left")).isTrue();
        assertThat(acquire(203, 4, "right")).isTrue();
        assertThat(acquire(200, 5, "root")).isFalse();
        assertThat(rows(200)).containsExactly("200:READ", "200:READ", "201:READ", "201:READ", "202:WRITE", "203:WRITE");
    }

    @Test
    void insertFailureLeavesNoPartialOccupancyForSibling() {
        seedTree(300);
        assertThat(acquire(302, 6, "original")).isTrue();
        assertThatThrownBy(() -> acquire(303, 7, "original")).isInstanceOf(DuplicateKeyException.class);
        assertThat(rows(300)).containsExactly("300:READ", "301:READ", "302:WRITE");
    }

    @Test
    void releasingOneVmKeepsSiblingReadsUntilTheLastHolderReleases() {
        seedTree(400);
        assertThat(acquire(402, 8, "vm8-first")).isTrue();
        assertThat(acquire(403, 9, "vm9-first")).isTrue();

        occupancy.releaseForVm(8, "vm8-first");
        assertThat(rows(400)).containsExactly("400:READ", "401:READ", "403:WRITE");
        assertThat(acquire(400, 10, "root-after-stop")).isFalse();

        occupancy.releaseForVm(9, "vm9-first");
        assertThat(acquire(400, 10, "root-after-stop")).isTrue();
    }

    @Test
    void staleReleaseCannotClearANewerStartOfTheSameVm() {
        seedTree(500);
        assertThat(acquire(502, 11, "previous-start")).isTrue();
        occupancy.releaseForVm(11, "previous-start");
        assertThat(acquire(502, 11, "current-start")).isTrue();

        occupancy.releaseForVm(11, "previous-start");
        occupancy.releaseForVm(12, "current-start");
        assertThat(rows(500)).containsExactly("500:READ", "501:READ", "502:WRITE");
        assertThat(acquire(502, 12, "contender")).isFalse();
    }

    @Test
    void concurrentAdmissionsCreateOnlyTheWinningTask() throws Exception {
        jdbc.update("INSERT INTO pool (id) VALUES (600)");
        OperationE left = newOperation();
        OperationE right = newOperation();
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return admissions.tryAdmit(600, left);
            });
            Future<Boolean> second = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return admissions.tryAdmit(600, right);
            });
            boolean leftWon = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(!leftWon);
            String winningId = leftWon ? left.id() : right.id();
            assertThat(jdbc.queryForList("SELECT operation_id FROM pool_admission WHERE pool_id = 600", String.class))
                    .containsExactly(winningId);
            assertThat(jdbc.queryForList("SELECT id FROM operation_task WHERE pool_id = 600", String.class))
                    .containsExactly(winningId);
            assertThat(operations.findById(leftWon ? right.id() : left.id())).isEmpty();
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void activePoolDoesNotBlockOtherPoolsAndOnlyItsHolderCanReleaseIt() {
        jdbc.update("INSERT INTO pool (id) VALUES (601), (602)");
        OperationE first = newOperation();
        OperationE other = newOperation();
        OperationE next = newOperation();
        assertThat(admissions.tryAdmit(601, first)).isTrue();
        assertThat(admissions.tryAdmit(602, other)).isTrue();

        admissions.release(601, other.id());
        assertThat(admissions.tryAdmit(601, next)).isFalse();
        admissions.release(601, first.id());
        assertThat(admissions.tryAdmit(601, next)).isTrue();
        admissions.release(601, first.id());
        assertThat(admissions.tryAdmit(601, newOperation())).isFalse();
    }

    @Test
    void failedTaskInsertRollsBackPoolReservation() {
        jdbc.update("INSERT INTO pool (id) VALUES (603)");
        OperationE existing = newOperation();
        operations.create(existing);

        assertThatThrownBy(() -> admissions.tryAdmit(603, existing)).isInstanceOf(DuplicateKeyException.class);
        assertThat(admissions.tryAdmit(603, newOperation())).isTrue();
    }

    @Test
    void vmStartReservesItsBoundPoolAndChainUnderTheOperationId() {
        seedTree(700);
        bindVm(21, 702);
        OperationE operation = newOperation();

        assertThat(admissions.tryAdmitVmStart(21, operation)).isTrue();

        assertThat(jdbc.queryForList("SELECT resource_id FROM operation_task WHERE id = ? AND pool_id = 700",
                String.class, operation.id())).containsExactly("21");
        assertThat(jdbc.queryForList("SELECT operation_id FROM pool_admission WHERE pool_id = 700", String.class))
                .containsExactly(operation.id());
        assertThat(rows(700)).containsExactly("700:READ", "701:READ", "702:WRITE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM image_occupancy WHERE holder_id = ? AND vm_id = 21",
                Integer.class, operation.id())).isEqualTo(3);
    }

    @Test
    void busyPoolRejectsStartBeforeCreatingTaskOrTakingOccupancy() {
        seedTree(710);
        bindVm(22, 712);
        OperationE active = newOperation();
        OperationE rejected = newOperation();
        assertThat(admissions.tryAdmit(710, active)).isTrue();

        assertThat(admissions.tryAdmitVmStart(22, rejected)).isFalse();

        assertThat(operations.findById(rejected.id())).isEmpty();
        assertThat(rows(710)).isEmpty();
        assertThat(jdbc.queryForList("SELECT operation_id FROM pool_admission WHERE pool_id = 710", String.class))
                .containsExactly(active.id());
    }

    @Test
    void occupiedAncestorRejectsStartWithoutReservingPool() {
        seedTree(720);
        bindVm(23, 722);
        assertThat(acquire(720, 24, "running-root")).isTrue();
        OperationE rejected = newOperation();

        assertThat(admissions.tryAdmitVmStart(23, rejected)).isFalse();

        assertThat(operations.findById(rejected.id())).isEmpty();
        assertThat(rows(720)).containsExactly("720:WRITE");
        assertThat(admissions.tryAdmit(720, newOperation())).isTrue();
    }

    @Test
    void taskInsertFailureRollsBackBothPoolAndImageReservations() {
        seedTree(730);
        bindVm(25, 732);
        OperationE duplicate = newOperation();
        operations.create(duplicate);

        assertThatThrownBy(() -> admissions.tryAdmitVmStart(25, duplicate)).isInstanceOf(DuplicateKeyException.class);

        assertThat(rows(730)).isEmpty();
        assertThat(admissions.tryAdmitVmStart(25, newOperation())).isTrue();
    }

    @Test
    void busyPoolPreventsRemoteStart() {
        seedTree(800);
        bindVm(31, 802);
        assertThat(admissions.tryAdmit(800, newOperation())).isTrue();
        assertThat(vmAppService.startVm(7, "vm-31")).isEmpty();
        verifyNoInteractions(gateway);
    }

    @Test
    void confirmedStartCommitsMetadataAndReleasesOnlyThePool() {
        seedTree(810);
        bindVm(32, 812);
        when(gateway.startVm("vm-32")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(rows(810)).hasSize(3);
            return new VirtualizationGateway.VirtualMachineRuntime(true, 0, null, "localhost:5901", "vm-32");
        });

        OperationE result = vmAppService.startVm(7, "vm-32").orElseThrow();

        assertThat(operations.findByIdAndActorId(result.id(), 7).orElseThrow().status()).isEqualTo(OperationStatus.SUCCEEDED);
        assertThat(jdbc.queryForObject("SELECT vm_vnc FROM vm WHERE vm_id=32 AND vm_status=1", String.class))
                .isEqualTo("localhost:5901");
        assertThat(jdbc.queryForObject("SELECT status FROM img WHERE img_id=812", Integer.class)).isZero();
        assertThat(rows(810)).containsExactly("810:READ", "811:READ", "812:WRITE");
        assertThat(admissions.tryAdmit(810, newOperation())).isTrue();
    }

    @Test
    void confirmedStartFailureReleasesPoolAndOccupancy() {
        seedTree(820);
        bindVm(33, 822);
        when(gateway.startVm("vm-33")).thenThrow(new ExternalOperationException(
                "START_VM", ExternalOperationException.Outcome.FAILED, "start rejected"));
        assertThatThrownBy(() -> vmAppService.startVm(7, "vm-33")).isInstanceOfSatisfying(
                VmAppService.StartFailure.class, error -> assertThat(operations.findById(error.operation().id())
                        .orElseThrow().status()).isEqualTo(OperationStatus.FAILED));
        assertThat(rows(820)).isEmpty();
        assertThat(admissions.tryAdmit(820, newOperation())).isTrue();
    }

    @Test
    void unknownRemoteOutcomeKeepsReservationsForReview() {
        seedTree(830);
        bindVm(34, 832);
        when(gateway.startVm("vm-34")).thenThrow(new ExternalOperationException(
                "START_VM", ExternalOperationException.Outcome.UNKNOWN, "response lost"));
        assertThatThrownBy(() -> vmAppService.startVm(7, "vm-34")).isInstanceOfSatisfying(
                VmAppService.StartFailure.class, error -> assertThat(operations.findById(error.operation().id())
                        .orElseThrow().status()).isEqualTo(OperationStatus.REQUIRES_REVIEW));
        assertThat(rows(830)).hasSize(3);
        assertThat(admissions.tryAdmit(830, newOperation())).isFalse();
    }

    @Test
    void startReviewChecksPermissionAndRetainsBothReservationsWithoutRunningEvidence() throws Exception {
        seedTree(2400);
        bindVm(240, 2402);
        String id = pendingStart("vm-240");
        String endpoint = "/api/operations/{id}/review-start";
        jdbc.update("INSERT INTO user_vm (user_id, vm_id) VALUES (8, 240)");
        jdbc.update("DELETE FROM user_vm WHERE user_id=7 AND vm_id=240");
        for (int actorId : List.of(7, 8)) {
            mvc.perform(post(endpoint, id).with(user(actor(actorId))).with(csrf())).andExpect(status().isNotFound());
        }
        verify(gateway, never()).findRunningVncEndpoint("vm-240");

        jdbc.update("INSERT INTO pool_permission (user_id,pool_id,permission) VALUES (7,2400,'START_VM')");
        when(gateway.findRunningVncEndpoint("vm-240")).thenReturn(Optional.empty())
                .thenThrow(new ExternalOperationException("QUERY_VM_VNC", ExternalOperationException.Outcome.UNKNOWN,
                        "VNC unavailable"));
        var request = post(endpoint, id).with(user(actor(7))).with(csrf());
        mvc.perform(request).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REQUIRES_REVIEW"));
        mvc.perform(request).andExpect(status().isServiceUnavailable());
        assertThat(operations.findById(id).orElseThrow().status()).isEqualTo(OperationStatus.REQUIRES_REVIEW);
        assertThat(admissions.tryAdmit(2400, newOperation())).isFalse();
        assertThat(rows(2400)).containsExactly("2400:READ", "2401:READ", "2402:WRITE");
        verify(gateway).startVm("vm-240");
    }

    @Test
    void concurrentStartReviewsCompleteOnceAndKeepTheRunningVmChain() throws Exception {
        seedTree(2410);
        bindVm(241, 2412);
        String id = pendingStart("vm-241");
        long version = operations.findById(id).orElseThrow().version();
        var bothPending = new CyclicBarrier(2);
        when(gateway.findRunningVncEndpoint("vm-241")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            bothPending.await(5, TimeUnit.SECONDS);
            return Optional.of("localhost:5902");
        });
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> vmAppService.reviewStart(7, id).orElseThrow());
            var second = workers.submit(() -> vmAppService.reviewStart(7, id).orElseThrow());
            for (var result : List.of(first, second)) {
                OperationE completed = result.get(10, TimeUnit.SECONDS);
                assertThat(completed.status()).isEqualTo(OperationStatus.SUCCEEDED);
                assertThat(completed.version()).isEqualTo(version + 1);
            }
        } finally {
            workers.shutdownNow();
        }
        mvc.perform(post("/api/operations/{id}/review-start", id).with(user(actor(7))).with(csrf()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
        assertThat(jdbc.queryForObject("SELECT vm_vnc FROM vm WHERE vm_id=241 AND vm_status=1", String.class))
                .isEqualTo("localhost:5902");
        assertThat(rows(2410)).containsExactly("2410:READ", "2411:READ", "2412:WRITE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM image_occupancy WHERE vm_id=241 AND holder_id=?",
                Integer.class, id)).isEqualTo(3);
        assertThat(admissions.tryAdmit(2410, newOperation())).isTrue();
        verify(gateway, org.mockito.Mockito.times(2)).findRunningVncEndpoint("vm-241");
        verify(gateway).startVm("vm-241");
    }

    private String pendingStart(String name) throws Exception {
        when(gateway.startVm(name)).thenThrow(new ExternalOperationException(
                "START_VM", ExternalOperationException.Outcome.UNKNOWN, "start response lost"));
        var response = mvc.perform(post("/api/vms/{name}/start", name).with(user(actor(7))).with(csrf()))
                .andExpect(status().isInternalServerError()).andReturn().getResponse();
        return JsonPath.read(response.getContentAsString(), "$.operationId");
    }

    @Test
    void failedMetadataWriteRollsBackSuccessAndKeepsReservationsForReview() {
        seedTree(840);
        bindVm(35, 842);
        when(gateway.startVm("vm-35")).thenReturn(new VirtualizationGateway.VirtualMachineRuntime(
                true, 0, null, "x".repeat(300), "vm-35"));
        assertThatThrownBy(() -> vmAppService.startVm(7, "vm-35")).isInstanceOfSatisfying(
                VmAppService.StartFailure.class, error -> assertThat(operations.findById(error.operation().id())
                        .orElseThrow().status()).isEqualTo(OperationStatus.REQUIRES_REVIEW));
        assertThat(jdbc.queryForObject("SELECT vm_status FROM vm WHERE vm_id=35", Integer.class)).isZero();
        assertThat(rows(840)).hasSize(3);
        assertThat(admissions.tryAdmit(840, newOperation())).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"REMOTE_SUCCEEDED", "METADATA_UPDATING"})
    void startReviewCompletesAfterMetadataWriteRecovers(String failedAt) throws Exception {
        boolean enteringMetadata = failedAt.equals("REMOTE_SUCCEEDED");
        int vm = enteringMetadata ? 250 : 251;
        int pool = vm * 10;
        String name = "vm-" + vm;
        seedTree(pool);
        bindVm(vm, pool + 2);
        when(gateway.startVm(name)).thenReturn(new VirtualizationGateway.VirtualMachineRuntime(
                true, 0, null, "localhost:5901", name));
        // Interrupt the transition into metadata update, or the last write in the completion transaction.
        jdbc.execute(enteringMetadata ? """
                CREATE TRIGGER reject_start_metadata BEFORE UPDATE ON operation_task FOR EACH ROW
                BEGIN IF OLD.operation_type = 'START_VM' AND OLD.resource_id = '%d'
                    AND NEW.step = 'METADATA_UPDATING' AND NEW.status = 'RUNNING'
                    THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'metadata unavailable'; END IF; END
                """.formatted(vm) : """
                CREATE TRIGGER reject_start_metadata BEFORE DELETE ON pool_admission FOR EACH ROW
                BEGIN IF OLD.pool_id = %d THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'pool release failed'; END IF; END
                """.formatted(pool));
        String id;
        try {
            var response = mvc.perform(post("/api/vms/{name}/start", name).with(user(actor(7))).with(csrf()))
                    .andExpect(status().isInternalServerError()).andReturn().getResponse();
            id = JsonPath.read(response.getContentAsString(), "$.operationId");
        } finally {
            jdbc.execute("DROP TRIGGER reject_start_metadata");
        }
        OperationE pending = operations.findById(id).orElseThrow();
        assertThat(pending.step().name()).isEqualTo(failedAt);
        assertThat(pending.status()).isEqualTo(OperationStatus.REQUIRES_REVIEW);

        when(gateway.findRunningVncEndpoint(name)).thenReturn(Optional.empty())
                .thenThrow(new ExternalOperationException("QUERY_VM_VNC", ExternalOperationException.Outcome.UNKNOWN,
                        "endpoint unavailable"))
                .thenReturn(Optional.of("x".repeat(300)), Optional.of("localhost:5902"));
        var review = post("/api/operations/{id}/review-start", id).with(user(actor(7))).with(csrf());
        mvc.perform(review).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REQUIRES_REVIEW"));
        mvc.perform(review).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.operationId").value(id));
        mvc.perform(review).andExpect(status().isInternalServerError()).andExpect(jsonPath("$.operationId").value(id));
        assertThat(operations.findById(id)).contains(pending);
        assertThat(jdbc.queryForObject("SELECT vm_status FROM vm WHERE vm_id=?", Integer.class, vm)).isZero();
        assertThat(admissions.tryAdmit(pool, newOperation())).isFalse();
        assertThat(rows(pool)).hasSize(3);

        mvc.perform(review).andExpect(status().isOk()).andExpect(jsonPath("$.operationId").value(id))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        assertThat(jdbc.queryForObject("SELECT vm_vnc FROM vm WHERE vm_id=? AND vm_status=1", String.class, vm))
                .isEqualTo("localhost:5902");
        assertThat(admissions.tryAdmit(pool, newOperation())).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM image_occupancy WHERE vm_id=? AND holder_id=?",
                Integer.class, vm, id)).isEqualTo(3);
        assertThat(rows(pool)).containsExactly(pool + ":READ", (pool + 1) + ":READ", (pool + 2) + ":WRITE");
        verify(gateway).startVm(name);
    }

    @Test
    void destroyAdmissionCapturesCurrentStartHolderAndKeepsTheEntireChain() {
        seedTree(900);
        bindVm(41, 902);
        assertThat(acquire(902, 41, "earlier-start")).isTrue();
        occupancy.releaseForVm(41, "earlier-start");
        assertThat(acquire(902, 41, "current-start")).isTrue();
        OperationE stop = newDestroyOperation();

        assertThat(admissions.tryAdmitVmDestroy(41, stop)).contains("current-start");

        assertThat(jdbc.queryForList("""
                SELECT command_snapshot FROM operation_task WHERE id = ? AND pool_id = 900
                  AND resource_id = '41' AND operation_type = 'DESTROY_VM'
                """, String.class, stop.id())).containsExactly("current-start");
        assertThat(rows(900)).containsExactly("900:READ", "901:READ", "902:WRITE");
        OperationE second = newDestroyOperation();
        assertThat(admissions.tryAdmitVmDestroy(41, second)).isEmpty();
        assertThat(operations.findById(second.id())).isEmpty();
        assertThat(jdbc.queryForList("SELECT operation_id FROM pool_admission WHERE pool_id = 900", String.class))
                .containsExactly(stop.id());
    }

    @Test
    void destroyCannotClaimAnotherVmsWriteOnTheSameImage() {
        seedTree(910);
        bindVm(42, 912);
        bindVm(43, 912);
        assertThat(acquire(912, 42, "running-vm")).isTrue();
        OperationE rejected = newDestroyOperation();

        assertThat(admissions.tryAdmitVmDestroy(43, rejected)).isEmpty();

        assertThat(operations.findById(rejected.id())).isEmpty();
        assertThat(admissions.tryAdmitVmDestroy(42, newDestroyOperation())).contains("running-vm");
    }

    @Test
    void failedDestroyTaskInsertLeavesRunningVmOccupiedAndPoolAvailable() {
        seedTree(920);
        bindVm(44, 922);
        assertThat(acquire(922, 44, "running-before-rollback")).isTrue();
        OperationE duplicate = newDestroyOperation();
        operations.create(duplicate);

        assertThatThrownBy(() -> admissions.tryAdmitVmDestroy(44, duplicate)).isInstanceOf(DuplicateKeyException.class);

        assertThat(rows(920)).containsExactly("920:READ", "921:READ", "922:WRITE");
        assertThat(admissions.tryAdmitVmDestroy(44, newDestroyOperation())).contains("running-before-rollback");
    }

    @Test
    void confirmedDestroyReleasesOnlyItsStartAndAllowsTheVmToStartAgain() {
        seedTree(930);
        bindVm(45, 932);
        bindVm(46, 933);
        startRunningVm(45);
        startRunningVm(46);
        when(gateway.forceStopVm("vm-45")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(rows(930)).hasSize(6);
            return true;
        });

        OperationE stopped = vmAppService.destroyVm(7, "vm-45").orElseThrow();

        assertThat(operations.findById(stopped.id()).orElseThrow().status()).isEqualTo(OperationStatus.SUCCEEDED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vm WHERE vm_id=45 AND vm_status=0 AND vm_vnc IS NULL",
                Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT status FROM img WHERE img_id=932", Integer.class)).isOne();
        assertThat(rows(930)).containsExactly("930:READ", "931:READ", "933:WRITE");
        assertThat(vmAppService.startVm(7, "vm-45")).isPresent();
    }

    @Test
    void destroyWithoutWriteHolderDoesNotCallGateway() {
        seedTree(940);
        bindVm(47, 942);
        assertThat(vmAppService.destroyVm(7, "vm-47")).isEmpty();
        verifyNoInteractions(gateway);
    }

    @Test
    void rejectedRemoteDestroyReleasesTheStopReservationButKeepsTheRunningVm() {
        seedTree(950);
        bindVm(48, 952);
        startRunningVm(48);
        when(gateway.forceStopVm("vm-48")).thenThrow(new ExternalOperationException(
                "FORCE_STOP_VM", ExternalOperationException.Outcome.FAILED, "stop rejected"));

        assertThatThrownBy(() -> vmAppService.destroyVm(7, "vm-48")).isInstanceOfSatisfying(
                VmAppService.VmOperationFailure.class, error -> assertThat(operations.findById(error.operation().id())
                        .orElseThrow().status()).isEqualTo(OperationStatus.FAILED));
        assertThat(rows(950)).hasSize(3);
        assertThat(jdbc.queryForObject("SELECT vm_status FROM vm WHERE vm_id=48", Integer.class)).isOne();
        assertThat(admissions.tryAdmit(950, newOperation())).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unconfirmedStopKeepsPoolAndChainForReview(boolean lostResponse) {
        int root = lostResponse ? 960 : 970;
        int vm = lostResponse ? 49 : 50;
        String name = "vm-" + vm;
        seedTree(root);
        bindVm(vm, root + 2);
        startRunningVm(vm);
        if (lostResponse) {
            when(gateway.forceStopVm(name)).thenThrow(new ExternalOperationException(
                    "FORCE_STOP_VM", ExternalOperationException.Outcome.UNKNOWN, "stop response lost"));
        } else {
            when(gateway.forceStopVm(name)).thenReturn(false);
        }

        assertThatThrownBy(() -> vmAppService.destroyVm(7, name)).isInstanceOfSatisfying(
                VmAppService.VmOperationFailure.class, error -> assertThat(operations.findById(error.operation().id())
                        .orElseThrow().status()).isEqualTo(OperationStatus.REQUIRES_REVIEW));
        assertThat(rows(root)).hasSize(3);
        assertThat(admissions.tryAdmit(root, newOperation())).isFalse();
    }

    @Test
    void confirmationForOldHolderCannotMarkNewRunStopped() {
        seedTree(980);
        bindVm(51, 982);
        startRunningVm(51);
        when(gateway.forceStopVm("vm-51")).thenAnswer(call -> {
            jdbc.update("UPDATE image_occupancy SET holder_id = 'new-start' WHERE vm_id = 51");
            return true;
        });

        assertThatThrownBy(() -> vmAppService.destroyVm(7, "vm-51")).isInstanceOfSatisfying(
                VmAppService.VmOperationFailure.class, error -> assertThat(operations.findById(error.operation().id())
                        .orElseThrow().status()).isEqualTo(OperationStatus.REQUIRES_REVIEW));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM image_occupancy WHERE holder_id='new-start' AND vm_id=51",
                Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT vm_status FROM vm WHERE vm_id=51", Integer.class)).isOne();
        assertThat(admissions.tryAdmit(980, newOperation())).isFalse();
    }

    private void startRunningVm(int vmId) {
        String name = "vm-" + vmId;
        when(gateway.startVm(name)).thenReturn(new VirtualizationGateway.VirtualMachineRuntime(
                true, 0, null, "localhost:5901", name));
        assertThat(vmAppService.startVm(7, name)).isPresent();
    }

    @Test
    void roleOrGrantInAnotherPoolCannotAuthorizeTheVm() {
        seedTree(1000);
        bindVm(61, 1002);
        jdbc.update("INSERT INTO pool (id) VALUES (1001)");
        jdbc.update("INSERT INTO pool_permission (pool_id, user_id, permission) VALUES (1001, 8, 'START_VM')");

        for (int actor : List.of(8, 9)) {
            assertThatThrownBy(() -> vmAppService.startVm(actor, "vm-61"))
                    .isInstanceOf(NoSuchElementException.class).hasMessage("VM unavailable");
            assertThatThrownBy(() -> vmAppService.destroyVm(actor, "vm-61"))
                    .isInstanceOf(NoSuchElementException.class).hasMessage("VM unavailable");
        }
        assertThatThrownBy(() -> vmAppService.startVm(8, "absent"))
                .isInstanceOf(NoSuchElementException.class).hasMessage("VM unavailable");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_task WHERE pool_id=1000", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pool_admission WHERE pool_id=1000", Integer.class)).isZero();
        assertThat(rows(1000)).isEmpty();
        verifyNoInteractions(gateway);
    }

    @Test
    void poolOperatorNeedsTheGrantForEachSpecificAction() {
        seedTree(1010);
        bindVm(62, 1012);
        jdbc.update("INSERT INTO pool_permission (pool_id, user_id, permission) VALUES (1010, 8, 'START_VM')");
        when(gateway.startVm("vm-62")).thenReturn(new VirtualizationGateway.VirtualMachineRuntime(
                true, 0, null, "localhost:5901", "vm-62"));
        OperationE start = vmAppService.startVm(8, "vm-62").orElseThrow();
        assertThat(operations.findByIdAndActorId(start.id(), 8)).isPresent();

        assertThatThrownBy(() -> vmAppService.destroyVm(8, "vm-62")).isInstanceOf(NoSuchElementException.class);
        assertThat(rows(1010)).hasSize(3);
        jdbc.update("UPDATE pool_permission SET permission='DESTROY_VM' WHERE pool_id=1010 AND user_id=8");
        when(gateway.forceStopVm("vm-62")).thenReturn(true);
        assertThat(vmAppService.destroyVm(8, "vm-62")).isPresent();
        assertThat(rows(1010)).isEmpty();
        assertThatThrownBy(() -> vmAppService.startVm(8, "vm-62")).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void inactiveActorCannotUseOwnershipOrPoolGrant() {
        seedTree(1020);
        bindVm(63, 1022);
        jdbc.update("""
                INSERT INTO `user` (user_id, user_name, user_pwd, role, oss_space, email, balance, account_status)
                VALUES (10, 'inactive', 'unused', 0, 0, 'inactive@example.com', 0, 'DISABLED')
                """);
        jdbc.update("UPDATE user_vm SET user_id=10 WHERE vm_id=63");
        jdbc.update("INSERT INTO pool_permission (pool_id, user_id, permission) VALUES (1020, 10, 'DESTROY_VM')");

        assertThatThrownBy(() -> vmAppService.startVm(10, "vm-63")).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> vmAppService.destroyVm(10, "vm-63")).isInstanceOf(NoSuchElementException.class);
        verifyNoInteractions(gateway);
    }

    private OperationE newDestroyOperation() {
        return OperationE.start(UUID.randomUUID().toString(), 7, OperationType.DESTROY_VM, LocalDateTime.now());
    }

    @Test
    void httpStartAllowsOnlyOneVmOnTheSameWritableImage() throws Exception {
        seedTree(1100);
        bindVm(71, 1102);
        bindVm(72, 1102);
        User owner = actor(7);
        when(gateway.startVm("vm-71")).thenReturn(new VirtualizationGateway.VirtualMachineRuntime(
                true, 0, null, "localhost:5901", "vm-71"));

        ResultActions start = mvc.perform(post("/api/vms/vm-71/start").with(user(owner)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.message").value("VM vm-71 started"));
        assertOperation(start, owner, "START_VM", "SUCCEEDED");
        mvc.perform(post("/api/vms/vm-72/start").with(user(owner)).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("error"))
                .andExpect(jsonPath("$.operationId").doesNotHaveJsonPath());

        verify(gateway).startVm("vm-71");
        verify(gateway, never()).startVm("vm-72");
        assertThat(rows(1100)).containsExactly("1100:READ", "1101:READ", "1102:WRITE");
    }

    @Test
    void httpStartHidesUnavailableVmEvenWhenCallerSuppliesOwnerId() throws Exception {
        seedTree(1110);
        bindVm(73, 1112);
        User other = actor(8);
        for (String name : List.of("vm-73", "missing")) {
            mvc.perform(post("/api/vms/{name}/start", name).with(user(other)).with(csrf()).param("actorId", "7"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.operationId").doesNotHaveJsonPath())
                    .andExpect(jsonPath("$.message").value("VM unavailable"));
        }
        verifyNoInteractions(gateway);
        assertThat(rows(1110)).isEmpty();
    }

    @Test
    void httpConfirmedDestroyReleasesTheChainAndAllowsAnotherStart() throws Exception {
        seedTree(1120);
        bindVm(74, 1122);
        User owner = actor(7);
        when(gateway.startVm("vm-74")).thenReturn(new VirtualizationGateway.VirtualMachineRuntime(
                true, 0, null, "localhost:5901", "vm-74"));
        when(gateway.forceStopVm("vm-74")).thenReturn(true);

        mvc.perform(post("/api/vms/vm-74/start").with(user(owner)).with(csrf())).andExpect(status().isOk());
        ResultActions destroy = mvc.perform(post("/api/vms/vm-74/destroy").with(user(owner)).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"));
        assertOperation(destroy, owner, "DESTROY_VM", "SUCCEEDED");
        assertThat(rows(1120)).isEmpty();

        mvc.perform(post("/api/vms/vm-74/start").with(user(owner)).with(csrf())).andExpect(status().isOk());
        assertThat(rows(1120)).containsExactly("1120:READ", "1121:READ", "1122:WRITE");
    }

    @Test
    void neitherUnprivilegedDestroyNorLegacyShutdownCanForceStop() throws Exception {
        seedTree(1130);
        bindVm(75, 1132);
        startRunningVm(75);

        mvc.perform(post("/api/vms/vm-75/destroy").with(user(actor(8))).with(csrf()).param("actorId", "7"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.operationId").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.message").value("VM unavailable"));
        mvc.perform(post("/api/vms/vm-75/shutdown").with(user(actor(7))).with(csrf()))
                .andExpect(status().isNotFound());

        verify(gateway, never()).forceStopVm("vm-75");
        assertThat(rows(1130)).hasSize(3);
    }

    @Test
    void httpUnconfirmedDestroyReportsUnknownAndBlocksAnotherStart() throws Exception {
        seedTree(1140);
        bindVm(76, 1142);
        startRunningVm(76);
        when(gateway.forceStopVm("vm-76")).thenReturn(false);
        User owner = actor(7);

        ResultActions destroy = mvc.perform(post("/api/vms/vm-76/destroy").with(user(owner)).with(csrf()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.outcome").value("UNKNOWN"));
        assertOperation(destroy, owner, "DESTROY_VM", "REQUIRES_REVIEW");
        assertThat(rows(1140)).containsExactly("1140:READ", "1141:READ", "1142:WRITE");
        mvc.perform(post("/api/vms/vm-76/start").with(user(owner)).with(csrf())).andExpect(status().isConflict());
        verify(gateway).startVm("vm-76");
    }

    @Test
    void manualReviewChecksCurrentPermissionAndKeepsUnknownOrActiveVmReserved() throws Exception {
        seedTree(2100);
        bindVm(210, 2102);
        String name = "vm-210";
        startRunningVm(210);
        String id = pendingDestroy(210);

        jdbc.update("INSERT INTO user_vm (user_id, vm_id) VALUES (8, 210)");
        jdbc.update("DELETE FROM user_vm WHERE user_id=7 AND vm_id=210");
        for (int actorId : List.of(7, 8)) {
            mvc.perform(post("/api/operations/{id}/review-destroy", id).with(user(actor(actorId))).with(csrf()))
                    .andExpect(status().isNotFound());
        }
        verify(gateway, never()).isVmStopped(name);
        jdbc.update("INSERT INTO user_vm (user_id, vm_id) VALUES (7, 210)");
        when(gateway.isVmStopped(name)).thenThrow(new ExternalOperationException(
                "QUERY_VM_STATE", ExternalOperationException.Outcome.UNKNOWN, "connection lost")).thenReturn(false);

        var review = post("/api/operations/{id}/review-destroy", id).with(user(actor(7))).with(csrf());
        mvc.perform(review).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("Unable to confirm VM state"));
        mvc.perform(review).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REQUIRES_REVIEW"))
                .andExpect(jsonPath("$.message").value("VM still active"));
        assertThat(vmAppService.startVm(7, name)).isEmpty();
        assertThat(rows(2100)).containsExactly("2100:READ", "2101:READ", "2102:WRITE");
        verify(gateway).forceStopVm(name);
    }

    @Test
    void concurrentReviewsCompleteOnceAndReplayAfterRestartKeepsNewOccupancy() throws Exception {
        seedTree(2110);
        bindVm(211, 2112);
        String name = "vm-211";
        startRunningVm(211);
        String id = pendingDestroy(211);
        long initialVersion = operations.findById(id).orElseThrow().version();
        CyclicBarrier bothReadPending = new CyclicBarrier(2);
        when(gateway.isVmStopped(name)).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            bothReadPending.await(5, TimeUnit.SECONDS);
            return true;
        });

        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> vmAppService.reviewDestroy(7, id).orElseThrow());
            var second = workers.submit(() -> vmAppService.reviewDestroy(7, id).orElseThrow());
            for (var result : List.of(first, second)) {
                OperationE completed = result.get(10, TimeUnit.SECONDS);
                assertThat(completed.status()).isEqualTo(OperationStatus.SUCCEEDED);
                assertThat(completed.version()).isEqualTo(initialVersion + 1);
                assertThat(completed.finishedAt()).isNotNull();
            }
        } finally {
            workers.shutdownNow();
        }
        assertThat(rows(2110)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vm WHERE vm_id=211 AND vm_status=0 AND vm_vnc IS NULL",
                Integer.class)).isOne();
        String newHolder = vmAppService.startVm(7, name).orElseThrow().id();
        mvc.perform(post("/api/operations/{id}/review-destroy", id).with(user(actor(7))).with(csrf()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM image_occupancy WHERE vm_id=211 AND holder_id=?",
                Integer.class, newHolder)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT vm_status FROM vm WHERE vm_id=211", Integer.class)).isOne();
        verify(gateway, org.mockito.Mockito.times(2)).isVmStopped(name);
        verify(gateway).forceStopVm(name);
    }

    @Test
    void reviewTransactionRollsBackWhenStopCannotBeRecorded() throws Exception {
        seedTree(2120);
        bindVm(212, 2122);
        startRunningVm(212);
        String id = pendingDestroy(212);
        when(gateway.isVmStopped("vm-212")).thenReturn(true);
        // Fail the last write to verify that the task, VM and occupancy updates roll back together.
        jdbc.execute("""
                CREATE TRIGGER reject_review_release BEFORE DELETE ON pool_admission FOR EACH ROW
                BEGIN IF OLD.pool_id = 2120 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test rollback'; END IF; END
                """);
        try {
            assertThatThrownBy(() -> vmAppService.reviewDestroy(7, id))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(operations.findById(id).orElseThrow().status()).isEqualTo(OperationStatus.REQUIRES_REVIEW);
            assertThat(jdbc.queryForObject("SELECT vm_status FROM vm WHERE vm_id=212", Integer.class)).isOne();
            assertThat(rows(2120)).hasSize(3);
            assertThat(admissions.tryAdmit(2120, newOperation())).isFalse();
        } finally {
            jdbc.execute("DROP TRIGGER reject_review_release");
        }
        assertThat(vmAppService.reviewDestroy(7, id).orElseThrow().status()).isEqualTo(OperationStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REMOTE_SUCCEEDED", "METADATA_UPDATING"})
    void reviewCompletesConfirmedStopAfterMetadataWriteRecovers(String failedAt) throws Exception {
        boolean enteringMetadata = failedAt.equals("REMOTE_SUCCEEDED");
        int vm = enteringMetadata ? 230 : 231;
        int pool = vm * 10;
        String name = "vm-" + vm;
        seedTree(pool);
        bindVm(vm, pool + 2);
        startRunningVm(vm);
        when(gateway.forceStopVm(name)).thenReturn(true);

        // Block the transition into metadata update or its final commit; keep rejecting completion during review.
        jdbc.execute("""
                CREATE TRIGGER reject_destroy_metadata BEFORE UPDATE ON operation_task FOR EACH ROW
                BEGIN IF OLD.operation_type = 'DESTROY_VM' AND OLD.resource_id = '%d'
                    AND NEW.step = 'METADATA_UPDATING' AND (NEW.status = 'SUCCEEDED' OR (NEW.status = 'RUNNING' AND %s))
                    THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'metadata write unavailable'; END IF; END
                """.formatted(vm, enteringMetadata));
        String id;
        try {
            var initial = mvc.perform(post("/api/vms/{name}/destroy", name).with(user(actor(7))).with(csrf()))
                    .andExpect(status().isInternalServerError()).andReturn().getResponse();
            id = JsonPath.read(initial.getContentAsString(), "$.operationId");
            OperationE pending = operations.findById(id).orElseThrow();
            assertThat(pending.step().name()).isEqualTo(failedAt);
            assertThat(pending.status()).isEqualTo(OperationStatus.REQUIRES_REVIEW);
            mvc.perform(post("/api/operations/{id}/retry-destroy", id).with(user(actor(7))).with(csrf())
                            .param("version", Long.toString(pending.version())))
                    .andExpect(status().isConflict());

            var review = post("/api/operations/{id}/review-destroy", id).with(user(actor(7))).with(csrf());
            when(gateway.isVmStopped(name)).thenReturn(false).thenThrow(new ExternalOperationException(
                    "QUERY_VM_STATE", ExternalOperationException.Outcome.UNKNOWN, "query unavailable")).thenReturn(true);
            mvc.perform(review).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REQUIRES_REVIEW"));
            mvc.perform(review).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.operationId").value(id));
            mvc.perform(review).andExpect(status().isInternalServerError()).andExpect(jsonPath("$.operationId").value(id));
            assertThat(operations.findById(id)).contains(pending);
            assertThat(rows(pool)).hasSize(3);
            assertThat(admissions.tryAdmit(pool, newOperation())).isFalse();
        } finally {
            jdbc.execute("DROP TRIGGER reject_destroy_metadata");
        }

        mvc.perform(post("/api/operations/{id}/review-destroy", id).with(user(actor(7))).with(csrf()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.operationId").value(id))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        assertThat(jdbc.queryForObject("SELECT vm_status FROM vm WHERE vm_id=?", Integer.class, vm)).isZero();
        assertThat(rows(pool)).isEmpty();
        startRunningVm(vm);
        verify(gateway).forceStopVm(name);
    }

    @Test
    void oneExplicitRetryOwnsTheOriginalReservationUntilStopIsConfirmed() throws Exception {
        seedTree(2200);
        bindVm(220, 2202);
        String name = "vm-220";
        startRunningVm(220);
        String id = pendingDestroy(220);
        var observed = mvc.perform(post("/api/operations/{id}/review-destroy", id).with(user(actor(7))).with(csrf()))
                .andExpect(status().isOk()).andReturn().getResponse();
        Number version = JsonPath.read(observed.getContentAsString(), "$.version");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return true;
        }).when(gateway).forceStopVm(name);

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            var first = worker.submit(() -> vmAppService.retryDestroy(7, id, version.longValue()).orElseThrow());
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            mvc.perform(post("/api/operations/{id}/retry-destroy", id).param("version", version.toString())
                    .with(user(actor(7))).with(csrf())).andExpect(status().isConflict());
            assertThat(vmAppService.reviewDestroy(7, id)).isEmpty();
            assertThat(admissions.tryAdmit(2200, newOperation())).isFalse();
            assertThat(rows(2200)).hasSize(3);
            release.countDown();
            OperationE completed = first.get(10, TimeUnit.SECONDS);
            assertThat(completed.id()).isEqualTo(id);
            assertThat(completed.status()).isEqualTo(OperationStatus.SUCCEEDED);
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
        assertThat(rows(2200)).isEmpty();
        startRunningVm(220);
        assertThat(vmAppService.retryDestroy(7, id, version.longValue())).isEmpty();
        assertThat(rows(2200)).hasSize(3);
        verify(gateway, org.mockito.Mockito.times(2)).forceStopVm(name);
    }

    @Test
    void retryRequiresCurrentPermissionAndSkipsDestroyWhenAlreadyStopped() throws Exception {
        seedTree(2210);
        bindVm(221, 2212);
        startRunningVm(221);
        String id = pendingDestroy(221);
        String version = Long.toString(operations.findById(id).orElseThrow().version());
        jdbc.update("INSERT INTO user_vm (user_id, vm_id) VALUES (8, 221)");
        jdbc.update("DELETE FROM user_vm WHERE user_id=7 AND vm_id=221");
        for (int actorId : List.of(7, 8)) {
            mvc.perform(post("/api/operations/{id}/retry-destroy", id).param("version", version)
                    .with(user(actor(actorId))).with(csrf())).andExpect(status().isNotFound());
        }
        verify(gateway, never()).isVmStopped("vm-221");
        jdbc.update("INSERT INTO user_vm (user_id, vm_id) VALUES (7, 221)");
        when(gateway.isVmStopped("vm-221")).thenReturn(true);
        mvc.perform(post("/api/operations/{id}/retry-destroy", id).param("version", version)
                .with(user(actor(7))).with(csrf())).andExpect(status().isOk())
                .andExpect(jsonPath("$.operationId").value(id)).andExpect(jsonPath("$.status").value("SUCCEEDED"));
        verify(gateway).forceStopVm("vm-221");
        assertThat(rows(2210)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"query-failed", "unknown", "rejected", "active"})
    void unsuccessfulRetryPreservesOriginalUncertaintyAndRejectsReplayedRequest(String outcome) throws Exception {
        int vm = 222 + List.of("query-failed", "unknown", "rejected", "active").indexOf(outcome);
        int root = vm * 10;
        String name = "vm-" + vm;
        seedTree(root);
        bindVm(vm, root + 2);
        startRunningVm(vm);
        String id = pendingDestroy(vm);
        long version = operations.findById(id).orElseThrow().version();
        if (outcome.equals("query-failed")) {
            when(gateway.isVmStopped(name)).thenThrow(new ExternalOperationException(
                    "QUERY_VM_STATE", ExternalOperationException.Outcome.UNKNOWN, "query unavailable"));
        } else if (outcome.equals("active")) {
            org.mockito.Mockito.doReturn(false).when(gateway).forceStopVm(name);
        } else {
            var failure = outcome.equals("unknown") ? ExternalOperationException.Outcome.UNKNOWN
                    : ExternalOperationException.Outcome.FAILED;
            doThrow(new ExternalOperationException("FORCE_STOP_VM", failure, outcome)).when(gateway).forceStopVm(name);
        }
        var request = post("/api/operations/{id}/retry-destroy", id).param("version", Long.toString(version))
                .with(user(actor(7))).with(csrf());
        mvc.perform(request).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("REQUIRES_REVIEW"));
        mvc.perform(request).andExpect(status().isConflict()).andExpect(jsonPath("$.operationId").value(id));
        verify(gateway, org.mockito.Mockito.times(outcome.equals("query-failed") ? 1 : 2)).forceStopVm(name);
        assertThat(rows(root)).hasSize(3);
        assertThat(admissions.tryAdmit(root, newOperation())).isFalse();
    }

    private String pendingDestroy(int vmId) throws Exception {
        String name = "vm-" + vmId;
        when(gateway.forceStopVm(name)).thenThrow(new ExternalOperationException(
                "FORCE_STOP_VM", ExternalOperationException.Outcome.UNKNOWN, "stop response lost"));
        var response = mvc.perform(post("/api/vms/{name}/destroy", name).with(user(actor(7))).with(csrf()))
                .andExpect(status().isInternalServerError()).andReturn().getResponse();
        return JsonPath.read(response.getContentAsString(), "$.operationId");
    }

    @Test
    void reviewAndRetryConflictsIdentifyTheOriginalTask() throws Exception {
        seedTree(2700);
        bindVm(270, 2702);
        String name = "vm-270";
        User owner = actor(7);
        when(gateway.startVm(name)).thenThrow(new ExternalOperationException(
                "START_VM", ExternalOperationException.Outcome.FAILED, "start rejected"))
                .thenReturn(new VirtualizationGateway.VirtualMachineRuntime(true, 0, null, "host:5900", name));
        var failed = mvc.perform(post("/api/vms/{name}/start", name).with(user(owner)).with(csrf()))
                .andExpect(status().isInternalServerError()).andReturn().getResponse();
        String startId = JsonPath.read(failed.getContentAsString(), "$.operationId");
        mvc.perform(post("/api/operations/{id}/review-start", startId).with(user(owner)).with(csrf()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.operationId").value(startId));

        vmAppService.startVm(7, name).orElseThrow();
        when(gateway.forceStopVm(name)).thenThrow(new ExternalOperationException(
                "FORCE_STOP_VM", ExternalOperationException.Outcome.FAILED, "stop rejected"));
        var stop = mvc.perform(post("/api/vms/{name}/destroy", name).with(user(owner)).with(csrf()))
                .andExpect(status().isInternalServerError()).andReturn().getResponse();
        String stopId = JsonPath.read(stop.getContentAsString(), "$.operationId");
        mvc.perform(post("/api/operations/{id}/review-destroy", stopId).with(user(owner)).with(csrf()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.operationId").value(stopId));
        mvc.perform(post("/api/operations/{id}/retry-destroy", stopId).param("version", "0").with(user(owner)).with(csrf()))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.operationId").value(stopId));
    }

    @Test
    void httpFailedStartReturnsQueryableOperation() throws Exception {
        seedTree(1150);
        bindVm(77, 1152);
        User owner = actor(7);
        when(gateway.startVm("vm-77")).thenThrow(new ExternalOperationException(
                "START_VM", ExternalOperationException.Outcome.FAILED, "start rejected"));

        ResultActions start = mvc.perform(post("/api/vms/vm-77/start").with(user(owner)).with(csrf()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.outcome").value("FAILED"))
                .andExpect(jsonPath("$.message").value("start rejected"));
        assertOperation(start, owner, "START_VM", "FAILED");
    }

    @Test
    void httpStartRetainsOperationIdWhenTaskUpdateLosesVersionRace() throws Exception {
        seedTree(1160);
        bindVm(78, 1162);
        User owner = actor(7);
        when(gateway.startVm("vm-78")).thenAnswer(call -> {
            jdbc.update("UPDATE operation_task SET version = version + 1 WHERE pool_id = 1160");
            return new VirtualizationGateway.VirtualMachineRuntime(true, 0, null, "localhost:5901", "vm-78");
        });

        ResultActions start = mvc.perform(post("/api/vms/vm-78/start").with(user(owner)).with(csrf()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.outcome").value("UNKNOWN"));
        assertOperation(start, owner, "START_VM", "RUNNING");
    }

    private void assertOperation(ResultActions response, User owner, String type, String expectedStatus) throws Exception {
        String id = JsonPath.read(response.andReturn().getResponse().getContentAsString(), "$.operationId");
        mvc.perform(get("/api/operations/{id}", id).with(user(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operationId").value(id))
                .andExpect(jsonPath("$.operationType").value(type))
                .andExpect(jsonPath("$.status").value(expectedStatus));
    }

    @Test
    void concurrentCloneInAnotherPoolCannotClaimTheSameVmName() throws Exception {
        seedTree(1200);
        seedTree(1210);
        jdbc.update("UPDATE img SET img_size=1, status=1, vm_img_path=CONCAT('/images/', img_id) WHERE img_id IN (1202, 1212)");
        CountDownLatch executing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(gateway.createCloneVm("global-name", "/images/1202")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            executing.countDown();
            assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
            return new VirtualizationGateway.VirtualMachineRuntime(false, 1, null, null, "test");
        });
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<ResultActions> first = worker.submit(() -> mvc.perform(post("/api/vms/createClone")
                    .with(user(actor(7))).with(csrf()).param("vmName", "global-name").param("imgId", "1202")));
            assertThat(executing.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(rows(1200)).containsExactly("1200:READ", "1201:READ", "1202:WRITE");
            mvc.perform(post("/api/vms/createClone").with(user(actor(7))).with(csrf())
                            .param("vmName", "global-name").param("imgId", "1212"))
                    .andExpect(status().isConflict());
            verify(gateway, never()).createCloneVm("global-name", "/images/1212");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pool_admission WHERE pool_id=1210", Integer.class)).isZero();
            finish.countDown();
            assertOperation(first.get(10, TimeUnit.SECONDS).andExpect(status().isOk()), actor(7), "CREATE_CLONE_VM", "SUCCEEDED");
            assertThat(rows(1200)).isEmpty(); // The gateway confirmed the new VM is stopped.
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM creation_name_reservation WHERE resource_name='global-name'",
                    Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_task WHERE command_snapshot='global-name'",
                    Integer.class)).isOne();
        } finally {
            finish.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void existingPoolRejectsTemplateAndRollsBackItsVmNameClaim() throws Exception {
        jdbc.update("INSERT INTO pool (name) VALUES ('existing-pool')");
        mvc.perform(post("/api/vms/createModel").with(user(actor(7))).with(csrf())
                        .param("vmName", "existing-pool").param("size", "1").param("isoFileName", "test.iso"))
                .andExpect(status().isConflict());
        verifyNoInteractions(gateway);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM creation_name_reservation WHERE resource_name='existing-pool'",
                Integer.class)).isZero();
    }

    @Test
    void rejectedFirstPoolCreationReleasesNamesAndRetryCanComplete() throws Exception {
        doThrow(new ExternalOperationException("CREATE_POOL", ExternalOperationException.Outcome.FAILED, "pool rejected"))
                .doNothing().when(gateway).createPool("retry-template", "/var/lib/libvirt/images/retry-template");
        when(gateway.createBaseImage("retry-template", "retry-template", 1))
                .thenReturn(new StoredImage(1024, "/images/retry-template"));
        when(gateway.createModelVm("retry-template", "/images/retry-template", "/home/xuyitong/isoFile/test.iso"))
                .thenAnswer(call -> {
                    assertThat(jdbc.queryForObject("""
                            SELECT COUNT(*) FROM image_occupancy o JOIN img i ON i.img_id = o.image_id
                            WHERE i.img_name = 'retry-template' AND o.mode = 'WRITE' AND o.vm_id IS NULL
                            """, Integer.class)).isOne();
                    return new VirtualizationGateway.VirtualMachineRuntime(true, 1024, null, null, "test-model");
                });

        var request = post("/api/vms/createModel").with(user(actor(7))).with(csrf())
                .param("vmName", "retry-template").param("size", "1").param("isoFileName", "test.iso");
        assertOperation(mvc.perform(request).andExpect(status().isInternalServerError()), actor(7), "CREATE_MODEL_VM", "FAILED");
        assertOperation(mvc.perform(request).andExpect(status().isOk()), actor(7), "CREATE_MODEL_VM", "SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM vm v JOIN user_vm u ON u.vm_id=v.vm_id JOIN img_vm iv ON iv.vm_id=v.vm_id
                JOIN image_occupancy o ON o.vm_id=v.vm_id AND o.image_id=iv.img_id
                WHERE v.vm_name='retry-template' AND v.vm_type=0 AND v.vm_status=1 AND u.user_id=7
                  AND v.vm_uuid='test-model' AND v.vm_size=1024 AND o.mode='WRITE'
                """, Integer.class)).isOne();
        when(gateway.forceStopVm("retry-template")).thenReturn(true);
        assertThat(vmAppService.destroyVm(7, "retry-template")).isPresent();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM creation_name_reservation WHERE resource_name='retry-template'",
                Integer.class)).isZero();
    }

    @Test
    void partialTemplateCreationKeepsBothNamesForReview() throws Exception {
        when(gateway.createBaseImage("partial", "partial", 1)).thenThrow(new ExternalOperationException(
                "CREATE_BASE_IMAGE", ExternalOperationException.Outcome.FAILED, "image rejected after pool creation"));
        ResultActions response = mvc.perform(post("/api/vms/createModel").with(user(actor(7))).with(csrf())
                        .param("vmName", "partial").param("size", "1").param("isoFileName", "test.iso"))
                .andExpect(status().isInternalServerError());
        assertOperation(response, actor(7), "CREATE_MODEL_VM", "REQUIRES_REVIEW");
        assertThat(jdbc.queryForList("SELECT resource_type FROM creation_name_reservation WHERE resource_name='partial'",
                String.class)).containsExactlyInAnyOrder("VM", "POOL");
        mvc.perform(post("/api/vms/createModel").with(user(actor(7))).with(csrf())
                        .param("vmName", "partial").param("size", "1").param("isoFileName", "test.iso"))
                .andExpect(status().isConflict());
        int partialPool = jdbc.queryForObject("SELECT id FROM pool WHERE name='partial'", Integer.class);
        assertThat(admissions.tryAdmit(partialPool, newOperation())).isFalse();
        verify(gateway).createPool("partial", "/var/lib/libvirt/images/partial");
    }

    @Test
    void rejectedTemplateVmReleasesWriteButKeepsPartialCreationForReview() throws Exception {
        String name = "rejected-template";
        when(gateway.createBaseImage(name, name, 1)).thenReturn(new StoredImage(1024, "/images/rejected"));
        when(gateway.createModelVm(name, "/images/rejected", "/home/xuyitong/isoFile/test.iso")).thenThrow(
                new ExternalOperationException("CREATE_MODEL_VM", ExternalOperationException.Outcome.FAILED, "VM rejected"));
        ResultActions response = mvc.perform(post("/api/vms/createModel").with(user(actor(7))).with(csrf())
                .param("vmName", name).param("size", "1").param("isoFileName", "test.iso"))
                .andExpect(status().isInternalServerError());
        assertOperation(response, actor(7), "CREATE_MODEL_VM", "REQUIRES_REVIEW");
        String id = JsonPath.read(response.andReturn().getResponse().getContentAsString(), "$.operationId");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM image_occupancy WHERE holder_id=?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM creation_name_reservation WHERE operation_id=?", Integer.class, id))
                .isEqualTo(2);
    }

    @Test
    void cloneAutoStartBlocksAncestorWriterUntilConfirmedDestroy() throws Exception {
        seedTree(1300);
        bindVm(131, 1300);
        jdbc.update("UPDATE img SET img_size=1, status=1, vm_img_path='/images/leaf' WHERE img_id=1302");
        when(gateway.createCloneVm("running-clone", "/images/leaf")).thenReturn(
                new VirtualizationGateway.VirtualMachineRuntime(true, 1, null, null, "running-clone"));

        ResultActions created = mvc.perform(post("/api/vms/createClone").with(user(actor(7))).with(csrf())
                .param("vmName", "running-clone").param("imgId", "1302")).andExpect(status().isOk());
        String id = JsonPath.read(created.andReturn().getResponse().getContentAsString(), "$.operationId");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM image_occupancy o JOIN vm v ON v.vm_id = o.vm_id
                WHERE v.vm_name = 'running-clone' AND o.holder_id = ?
                """, Integer.class, id)).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM vm v JOIN user_vm u ON u.vm_id=v.vm_id JOIN img_vm iv ON iv.vm_id=v.vm_id
                WHERE v.vm_name='running-clone' AND v.vm_type=1 AND v.vm_status=1 AND u.user_id=7 AND iv.img_id=1302
                """, Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pool_admission WHERE operation_id=?", Integer.class, id)).isZero();
        assertThat(vmAppService.startVm(7, "vm-131")).isEmpty();
        verify(gateway, never()).startVm("vm-131");
        when(gateway.forceStopVm("running-clone")).thenReturn(true);
        assertThat(vmAppService.destroyVm(7, "running-clone")).isPresent();
        assertThat(rows(1300)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lastCreationWriteRollsBackVmAndLinksButKeepsOriginalReservation(boolean template) throws Exception {
        String name = template ? "atomic-model" : "atomic-clone";
        var request = post(template ? "/api/vms/createModel" : "/api/vms/createClone")
                .with(user(actor(7))).with(csrf()).param("vmName", name);
        var runtime = new VirtualizationGateway.VirtualMachineRuntime(true, 1024, "mac", "host:5900", name);
        Answer<VirtualizationGateway.VirtualMachineRuntime> create = call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return runtime;
        };
        if (template) {
            request.param("size", "1").param("isoFileName", "test.iso");
            when(gateway.createBaseImage(name, name, 1)).thenReturn(new StoredImage(1024, "/images/atomic"));
            when(gateway.createModelVm(name, "/images/atomic", "/home/xuyitong/isoFile/test.iso")).thenAnswer(create);
        } else {
            seedTree(2600);
            jdbc.update("UPDATE img SET img_size=1, status=1, vm_img_path='/images/atomic' WHERE img_id=2602");
            request.param("imgId", "2602");
            when(gateway.createCloneVm(name, "/images/atomic")).thenAnswer(create);
        }

        int userLinks = jdbc.queryForObject("SELECT COUNT(*) FROM user_vm", Integer.class);
        int imageLinks = jdbc.queryForObject("SELECT COUNT(*) FROM img_vm", Integer.class);
        // Abort the last reservation release after the new VM ID has been bound to the image chain.
        jdbc.execute(template ? """
                CREATE TRIGGER reject_creation_release BEFORE DELETE ON creation_name_reservation FOR EACH ROW
                BEGIN IF OLD.resource_name = 'atomic-model' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'release failed'; END IF; END
                """ : """
                CREATE TRIGGER reject_creation_release BEFORE DELETE ON pool_admission FOR EACH ROW
                BEGIN IF OLD.pool_id = 2600 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'release failed'; END IF; END
                """);
        ResultActions response;
        try {
            response = mvc.perform(request).andExpect(status().isInternalServerError());
        } finally {
            jdbc.execute("DROP TRIGGER reject_creation_release");
        }
        assertOperation(response, actor(7), template ? "CREATE_MODEL_VM" : "CREATE_CLONE_VM", "REQUIRES_REVIEW");
        String id = JsonPath.read(response.andReturn().getResponse().getContentAsString(), "$.operationId");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vm WHERE vm_name=?", Integer.class, name)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_vm", Integer.class)).isEqualTo(userLinks);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM img_vm", Integer.class)).isEqualTo(imageLinks);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM image_occupancy WHERE holder_id=? AND vm_id IS NULL
                """, Integer.class, id)).isEqualTo(template ? 1 : 3);
        assertThat(jdbc.queryForObject("""
                SELECT i.status FROM img i JOIN image_occupancy o ON o.image_id=i.img_id
                WHERE o.holder_id=? AND o.mode='WRITE'
                """, Integer.class, id)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM creation_name_reservation WHERE operation_id=?",
                Integer.class, id)).isEqualTo(template ? 2 : 1);
        if (template) {
            verify(gateway).createModelVm(name, "/images/atomic", "/home/xuyitong/isoFile/test.iso");
        } else {
            assertThat(jdbc.queryForObject("SELECT operation_id FROM pool_admission WHERE pool_id=2600", String.class))
                    .isEqualTo(id);
            verify(gateway).createCloneVm(name, "/images/atomic");
        }
    }

    @Test
    void ancestorWriterRejectsCloneBeforeTaskAndGateway() throws Exception {
        seedTree(1310);
        jdbc.update("UPDATE img SET img_size=1, status=1, vm_img_path='/images/conflict' WHERE img_id=1312");
        assertThat(acquire(1310, 132, "existing")).isTrue();
        mvc.perform(post("/api/vms/createClone").with(user(actor(7))).with(csrf())
                        .param("vmName", "blocked-clone").param("imgId", "1312")).andExpect(status().isConflict());
        assertThat(rows(1310)).containsExactly("1310:WRITE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM operation_task WHERE command_snapshot='blocked-clone'",
                Integer.class)).isZero();
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cloneFailureKeepsTheChainOnlyForUncertainRemoteResult(boolean uncertain) throws Exception {
        int root = uncertain ? 1320 : 1330;
        seedTree(root);
        jdbc.update("UPDATE img SET img_size=1, status=1, vm_img_path='/images/failure' WHERE img_id=?", root + 2);
        String name = "failed-clone-" + root;
        when(gateway.createCloneVm(name, "/images/failure")).thenThrow(new ExternalOperationException("CREATE_VM",
                uncertain ? ExternalOperationException.Outcome.UNKNOWN : ExternalOperationException.Outcome.FAILED, "create failed"));
        ResultActions result = mvc.perform(post("/api/vms/createClone").with(user(actor(7))).with(csrf())
                .param("vmName", name).param("imgId", String.valueOf(root + 2))).andExpect(status().isInternalServerError());
        assertOperation(result, actor(7), "CREATE_CLONE_VM", uncertain ? "REQUIRES_REVIEW" : "FAILED");
        assertThat(rows(root)).hasSize(uncertain ? 3 : 0);
    }

    private User actor(int id) {
        User user = new User();
        user.setUserId(id);
        user.setRole(0);
        return user;
    }

    private void bindVm(int vmId, int imageId) {
        jdbc.update("INSERT INTO vm (vm_id, vm_name, vm_status, vm_type) VALUES (?, ?, 0, 0)", vmId, "vm-" + vmId);
        jdbc.update("INSERT INTO img_vm (vm_id, img_id) VALUES (?, ?)", vmId, imageId);
        jdbc.update("INSERT INTO user_vm (user_id, vm_id) VALUES (7, ?)", vmId);
    }

    private OperationE newOperation() {
        return OperationE.start(UUID.randomUUID().toString(), 7, OperationType.START_VM, LocalDateTime.now());
    }

    private boolean acquire(int imageId, int vmId, String holder) {
        return occupancy.tryAcquireForVmStart(imageId, vmId, holder, LocalDateTime.now());
    }

    private void seedTree(int root) {
        jdbc.update("INSERT INTO pool (id) VALUES (?)", root);
        for (int id = root; id <= root + 3; id++) {
            jdbc.update("INSERT INTO img (img_id, img_type, is_delete) VALUES (?, 0, 0)", id);
            jdbc.update("INSERT INTO img_pool (img_id, pool_id) VALUES (?, ?)", id, root);
        }
        jdbc.update("INSERT INTO img_child (img_id, img_child_id) VALUES (?, ?), (?, ?), (?, ?)",
                root, root + 1, root + 1, root + 2, root + 1, root + 3);
    }

    private List<String> rows(int root) {
        return jdbc.queryForList("""
                SELECT CONCAT(image_id, ':', mode) FROM image_occupancy
                WHERE image_id BETWEEN ? AND ? ORDER BY image_id, holder_id
                """, String.class, root, root + 3);
    }
}
