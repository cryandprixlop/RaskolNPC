package ru.raskolnpc.guard;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import ru.raskolnpc.guard.model.GuardRentPayment;
import ru.raskolnpc.guard.model.GuardRentPaymentStatus;
import ru.raskolnpc.integration.towny.TownyTownBankEconomy;
import ru.raskolnpc.npc.entity.NpcEntityManager;
import ru.raskolnpc.npc.lifecycle.NpcLifecycleService;
import ru.raskolnpc.npc.model.NpcId;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.model.NpcState;
import ru.raskolnpc.npc.model.NpcType;
import ru.raskolnpc.npc.registry.NpcRegistry;
import ru.raskolnpc.storage.GuardRentPaymentRepository;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.time.Instant;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class GuardRentServiceTest {

    @Test
    void updatesExistingMetadataInsteadOfDuplicatingKeys() {
        String json = "{\"overdueDays\":1,\"nextRentAt\":100}";
        String updated = GuardRentService.metadata(json, 2, 200);

        assertEquals(1, updated.split("\"overdueDays\"").length - 1);
        assertEquals(1, updated.split("\"nextRentAt\"").length - 1);
        assertEquals(2.0, GuardRentService.number(updated, "overdueDays", -1));
        assertEquals(200.0, GuardRentService.number(updated, "nextRentAt", -1));
    }

    @Test
    void preservesUnrelatedGuardMetadata() {
        String original = "{\"level\":3,\"dailyRent\":30.0,\"payerTownId\":\"town-uuid\"}";
        String updated = GuardRentService.metadata(original, 2, 1_800_000_000L);

        assertEquals(3.0, GuardRentService.number(updated, "level", -1));
        assertEquals(30.0, GuardRentService.number(updated, "dailyRent", -1));
        assertEquals(2.0, GuardRentService.number(updated, "overdueDays", -1));
        assertEquals(1_800_000_000.0,
                GuardRentService.number(updated, "nextRentAt", -1));
        assertEquals("town-uuid", GuardRentService.string(updated, "payerTownId"));
    }

    @Test
    void returnsFallbackForMissingMetadata() {
        assertEquals(-1.0, GuardRentService.number("{}", "dailyRent", -1));
        assertNull(GuardRentService.string("{}", "payerTownId"));
    }

    @Test
    void paymentIdentifiersAreUuidBacked() {
        NpcId id = NpcId.create();
        assertEquals(id, NpcId.fromString(id.toString()));
    }

    @Test
    void existingPaidPaymentKeepsGuardLockedUntilNpcStateIsApplied() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("rent-lock-test"));
            NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
            when(lifecycle.isReady()).thenReturn(true);
            NpcEntityManager entities = mock(NpcEntityManager.class);
            TownyTownBankEconomy economy = mock(TownyTownBankEconomy.class);
            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcRegistry registry = new NpcRegistry();

            long now = Instant.now().getEpochSecond();
            NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Existing payment guard",
                    null, "town-id", null,
                    "{\"dailyRent\":10,\"payerTownId\":\"town-id\",\"overdueDays\":1,\"nextRentAt\":"
                            + (now - 10) + "}");
            registry.put(guard);
            GuardRentPayment existing = new GuardRentPayment(
                    "existing-paid", guard.id(), now - 10, "town-id", 10,
                    GuardRentPaymentStatus.PAID, 0, now + 86_400, null, null, null);
            CompletableFuture<Boolean> apply = new CompletableFuture<>();

            when(payments.createIfAbsent(any(GuardRentPayment.class)))
                    .thenReturn(CompletableFuture.completedFuture(false));
            when(payments.findByDue(guard.id(), now - 10))
                    .thenReturn(CompletableFuture.completedFuture(java.util.Optional.of(existing)));
            when(payments.applyPaid(eq("existing-paid"), any(NpcRecord.class)))
                    .thenReturn(apply);

            GuardRentService service = new GuardRentService(plugin, registry, lifecycle,
                    entities, economy, payments, 3);

            service.checkDueGuards();
            service.checkDueGuards();
            verify(payments, times(1)).createIfAbsent(any(GuardRentPayment.class));
            verify(payments, times(1)).applyPaid(eq("existing-paid"), any(NpcRecord.class));

            apply.complete(true);
            service.checkDueGuards();

            verify(payments, times(1)).createIfAbsent(any(GuardRentPayment.class));
            assertEquals(0.0, GuardRentService.number(
                    registry.get(guard.id()).orElseThrow().dataJson(), "overdueDays", -1));
        }
    }

    @Test
    void recoveryContinuesAfterOnePaymentFailsAndReportsTheFailure() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcRegistry registry = new NpcRegistry();

            GuardRentPayment first = paidPayment(registry, "first");
            GuardRentPayment second = paidPayment(registry, "second");
            when(payments.moveUnfinishedToReview(anyString()))
                    .thenReturn(CompletableFuture.completedFuture(0));
            when(payments.findByStatus(GuardRentPaymentStatus.PAID))
                    .thenReturn(CompletableFuture.completedFuture(List.of(first, second)));
            when(payments.findByStatus(GuardRentPaymentStatus.FAILED))
                    .thenReturn(CompletableFuture.completedFuture(List.of()));
            when(payments.applyPaid(eq("first"), any(NpcRecord.class)))
                    .thenReturn(CompletableFuture.failedFuture(
                            new IllegalStateException("simulated database failure")));
            when(payments.applyPaid(eq("second"), any(NpcRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));

            GuardRentService service = new GuardRentService(plugin, registry,
                    mock(NpcLifecycleService.class), mock(NpcEntityManager.class),
                    mock(TownyTownBankEconomy.class), payments, 3);

            CompletionException failure = assertThrows(CompletionException.class,
                    () -> service.recoverPendingPayments().join());

            assertTrue(failure.getCause().getMessage().contains("Could not recover 1 of 2"));
            assertEquals(1, failure.getCause().getSuppressed().length);
            verify(payments).applyPaid(eq("first"), any(NpcRecord.class));
            verify(payments).applyPaid(eq("second"), any(NpcRecord.class));
            assertTrue(registry.get(second.npcId()).isPresent());
        }
    }

    @Test
    void recoveryCompletesWhenEveryPaymentIsApplied() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcRegistry registry = new NpcRegistry();

            GuardRentPayment payment = paidPayment(registry, "paid");
            when(payments.moveUnfinishedToReview(anyString()))
                    .thenReturn(CompletableFuture.completedFuture(0));
            when(payments.findByStatus(GuardRentPaymentStatus.PAID))
                    .thenReturn(CompletableFuture.completedFuture(List.of(payment)));
            when(payments.findByStatus(GuardRentPaymentStatus.FAILED))
                    .thenReturn(CompletableFuture.completedFuture(List.of()));
            when(payments.applyPaid(eq("paid"), any(NpcRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));

            GuardRentService service = new GuardRentService(plugin, registry,
                    mock(NpcLifecycleService.class), mock(NpcEntityManager.class),
                    mock(TownyTownBankEconomy.class), payments, 3);

            assertDoesNotThrow(() -> service.recoverPendingPayments().join());
            verify(payments).applyPaid(eq("paid"), any(NpcRecord.class));
        }
    }


    @Test
    void recoveryWorksWithoutTownyEconomyAndAppliesPaidAndFailedPayments() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcRegistry registry = new NpcRegistry();

            GuardRentPayment paid = paidPayment(registry, "paid-without-towny");
            NpcRecord failedRecord = NpcRecord.create(NpcType.GUARD, "Failed guard",
                    null, "town-id", null,
                    "{\"dailyRent\":10,\"overdueDays\":0,\"nextRentAt\":100}");
            registry.put(failedRecord);
            GuardRentPayment failed = new GuardRentPayment(
                    "failed-without-towny", failedRecord.id(), 100, "town-id", 10,
                    GuardRentPaymentStatus.FAILED, 1, 200, null, null, null);

            when(payments.moveUnfinishedToReview(anyString()))
                    .thenReturn(CompletableFuture.completedFuture(0));
            when(payments.findByStatus(GuardRentPaymentStatus.PAID))
                    .thenReturn(CompletableFuture.completedFuture(List.of(paid)));
            when(payments.findByStatus(GuardRentPaymentStatus.FAILED))
                    .thenReturn(CompletableFuture.completedFuture(List.of(failed)));
            when(payments.applyPaid(eq("paid-without-towny"), any(NpcRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));
            when(payments.applyDebt(eq("failed-without-towny"), any(NpcRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));

            GuardRentService service = new GuardRentService(plugin, registry,
                    mock(NpcLifecycleService.class), mock(NpcEntityManager.class),
                    null, payments, 3);

            assertDoesNotThrow(() -> service.recoverPendingPayments().join());
            verify(payments).applyPaid(eq("paid-without-towny"), any(NpcRecord.class));
            verify(payments).applyDebt(eq("failed-without-towny"), any(NpcRecord.class));
        }
    }

    @Test
    void thirdConsecutiveRentFailureQueuesDeletionAndRemovesGuard() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            NpcRegistry registry = new NpcRegistry();
            NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Third debt guard",
                    null, "town-id", null,
                    "{\"dailyRent\":10,\"overdueDays\":2,\"nextRentAt\":300}");
            registry.put(guard);

            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
            NpcEntityManager entities = mock(NpcEntityManager.class);
            GuardRentPayment thirdFailure = new GuardRentPayment(
                    "third-failure", guard.id(), 300, "town-id", 10,
                    GuardRentPaymentStatus.FAILED, 3, 400, "insufficient funds", null, null);

            when(payments.moveUnfinishedToReview(anyString()))
                    .thenReturn(CompletableFuture.completedFuture(0));
            when(payments.findByStatus(GuardRentPaymentStatus.PAID))
                    .thenReturn(CompletableFuture.completedFuture(List.of()));
            when(payments.findByStatus(GuardRentPaymentStatus.FAILED))
                    .thenReturn(CompletableFuture.completedFuture(List.of(thirdFailure)));
            when(payments.applyDebtAndQueueDeletion("third-failure", guard.id()))
                    .thenReturn(CompletableFuture.completedFuture(true));
            when(lifecycle.completeDeletion(guard.id()))
                    .thenReturn(CompletableFuture.completedFuture(true));

            GuardRentService service = new GuardRentService(
                    plugin, registry, lifecycle, entities,
                    mock(TownyTownBankEconomy.class), payments, 3);

            assertDoesNotThrow(() -> service.recoverPendingPayments().join());

            verify(payments).applyDebtAndQueueDeletion("third-failure", guard.id());
            verify(entities).remove(guard.id());
            verify(lifecycle).completeDeletion(guard.id());
            assertTrue(registry.get(guard.id()).isEmpty());
        }
    }

    @Test
    void secondConsecutiveRentFailureMarksGuardInactiveWithoutDeletingIt() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            NpcRegistry registry = new NpcRegistry();
            NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Second debt guard",
                    null, "town-id", null,
                    "{\"dailyRent\":10,\"overdueDays\":1,\"nextRentAt\":200}");
            registry.put(guard);

            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
            NpcEntityManager entities = mock(NpcEntityManager.class);
            GuardRentPayment secondFailure = new GuardRentPayment(
                    "second-failure", guard.id(), 200, "town-id", 10,
                    GuardRentPaymentStatus.FAILED, 2, 300, "insufficient funds", null, null);

            when(payments.moveUnfinishedToReview(anyString()))
                    .thenReturn(CompletableFuture.completedFuture(0));
            when(payments.findByStatus(GuardRentPaymentStatus.PAID))
                    .thenReturn(CompletableFuture.completedFuture(List.of()));
            when(payments.findByStatus(GuardRentPaymentStatus.FAILED))
                    .thenReturn(CompletableFuture.completedFuture(List.of(secondFailure)));
            when(payments.applyDebt(eq("second-failure"), any(NpcRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));

            GuardRentService service = new GuardRentService(
                    plugin, registry, lifecycle, entities,
                    mock(TownyTownBankEconomy.class), payments, 3);

            assertDoesNotThrow(() -> service.recoverPendingPayments().join());

            verify(payments).applyDebt(eq("second-failure"), any(NpcRecord.class));
            verify(entities, never()).remove(guard.id());
            verify(lifecycle, never()).completeDeletion(guard.id());
            NpcRecord updated = registry.get(guard.id()).orElseThrow();
            assertEquals(NpcState.INACTIVE, updated.state());
            assertEquals(2.0, GuardRentService.number(updated.dataJson(), "overdueDays", -1));
        }
    }

    @Test
    void successfulDueRentIsWithdrawnOnceAndResetsDebt() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
            when(lifecycle.isReady()).thenReturn(true);
            NpcEntityManager entities = mock(NpcEntityManager.class);
            TownyTownBankEconomy economy = mock(TownyTownBankEconomy.class);
            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcRegistry registry = new NpcRegistry();
            long dueAt = Instant.now().getEpochSecond() - 10;
            NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Paid guard",
                    null, "town-id", null,
                    "{\\"dailyRent\\":10,\\"payerTownId\\":\\"town-id\\",\\"overdueDays\\":2,\\"nextRentAt\\":"
                            + dueAt + "}");
            registry.put(guard);

            when(economy.withdraw(eq("town-id"), eq(10.0), anyString())).thenReturn(true);
            when(payments.createIfAbsent(any(GuardRentPayment.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));
            when(payments.markPaid(anyString())).thenReturn(CompletableFuture.completedFuture(true));
            when(payments.applyPaid(anyString(), any(NpcRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));

            GuardRentService service = new GuardRentService(plugin, registry, lifecycle,
                    entities, economy, payments, 3);

            service.checkDueGuards();
            service.checkDueGuards();

            verify(economy, times(1)).withdraw(eq("town-id"), eq(10.0), anyString());
            verify(payments).markPaid(anyString());
            verify(payments).applyPaid(anyString(), any(NpcRecord.class));
            assertEquals(0.0, GuardRentService.number(
                    registry.get(guard.id()).orElseThrow().dataJson(), "overdueDays", -1));
        }
    }

    @Test
    void declinedDueRentMarksGuardInactiveAndIncrementsDebt() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
            when(lifecycle.isReady()).thenReturn(true);
            NpcEntityManager entities = mock(NpcEntityManager.class);
            TownyTownBankEconomy economy = mock(TownyTownBankEconomy.class);
            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcRegistry registry = new NpcRegistry();
            long dueAt = Instant.now().getEpochSecond() - 10;
            NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Unpaid guard",
                    null, "town-id", null,
                    "{\\"dailyRent\\":10,\\"payerTownId\\":\\"town-id\\",\\"overdueDays\\":1,\\"nextRentAt\\":"
                            + dueAt + "}");
            registry.put(guard);

            when(economy.withdraw(eq("town-id"), eq(10.0), anyString())).thenReturn(false);
            when(payments.createIfAbsent(any(GuardRentPayment.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));
            when(payments.markFailed(anyString(), anyString()))
                    .thenReturn(CompletableFuture.completedFuture(true));
            when(payments.applyDebt(anyString(), any(NpcRecord.class)))
                    .thenReturn(CompletableFuture.completedFuture(true));

            GuardRentService service = new GuardRentService(plugin, registry, lifecycle,
                    entities, economy, payments, 3);

            service.checkDueGuards();

            verify(economy).withdraw(eq("town-id"), eq(10.0), anyString());
            verify(payments).markFailed(anyString(), anyString());
            verify(payments).applyDebt(anyString(), any(NpcRecord.class));
            NpcRecord updated = registry.get(guard.id()).orElseThrow();
            assertEquals(NpcState.INACTIVE, updated.state());
            assertEquals(2.0, GuardRentService.number(updated.dataJson(), "overdueDays", -1));
        }
    }

    @Test
    void ambiguousDueRentIsFlaggedAndNeverAutomaticallyWithdrawnAgain() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("rent-ambiguous-test"));
            NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
            when(lifecycle.isReady()).thenReturn(true);
            NpcEntityManager entities = mock(NpcEntityManager.class);
            TownyTownBankEconomy economy = mock(TownyTownBankEconomy.class);
            GuardRentPaymentRepository payments = mock(GuardRentPaymentRepository.class);
            NpcRegistry registry = new NpcRegistry();
            long dueAt = Instant.now().getEpochSecond() - 10;
            NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Ambiguous rent guard",
                    null, "town-id", null,
                    "{\\"dailyRent\\":10,\\"payerTownId\\":\\"town-id\\",\\"overdueDays\\":0,\\"nextRentAt\\":"
                            + dueAt + "}");
            registry.put(guard);
            GuardRentPayment existing = new GuardRentPayment("ambiguous-payment", guard.id(),
                    dueAt, "town-id", 10, GuardRentPaymentStatus.REVIEW_REQUIRED,
                    1, dueAt + 86_400, "bank result unknown", null, null);

            when(economy.withdraw(eq("town-id"), eq(10.0), anyString()))
                    .thenThrow(new IllegalStateException("bank response lost"));
            when(payments.createIfAbsent(any(GuardRentPayment.class)))
                    .thenReturn(CompletableFuture.completedFuture(true),
                            CompletableFuture.completedFuture(false));
            when(payments.markReviewRequired(anyString(), anyString()))
                    .thenReturn(CompletableFuture.completedFuture(true));
            when(payments.findByDue(guard.id(), dueAt))
                    .thenReturn(CompletableFuture.completedFuture(java.util.Optional.of(existing)));

            GuardRentService service = new GuardRentService(plugin, registry, lifecycle,
                    entities, economy, payments, 3);

            service.checkDueGuards();
            service.checkDueGuards();

            verify(economy, times(1)).withdraw(eq("town-id"), eq(10.0), anyString());
            verify(payments).markReviewRequired(anyString(), contains("result is unknown"));
            verify(payments).findByDue(guard.id(), dueAt);
            verify(payments, never()).markPaid(anyString());
            verify(payments, never()).markFailed(anyString(), anyString());
        }
    }

    @Test
    void startAndPollingAreRejectedWithoutTownyEconomy() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            Plugin plugin = mock(Plugin.class);
            GuardRentService service = new GuardRentService(plugin, new NpcRegistry(),
                    mock(NpcLifecycleService.class), mock(NpcEntityManager.class),
                    null, mock(GuardRentPaymentRepository.class), 3);

            IllegalStateException startFailure = assertThrows(
                    IllegalStateException.class, service::start);
            assertTrue(startFailure.getMessage().contains("Towny economy adapter is unavailable"));
            IllegalStateException pollingFailure = assertThrows(
                    IllegalStateException.class, service::checkDueGuards);
            assertTrue(pollingFailure.getMessage().contains("Towny economy adapter is unavailable"));
        }
    }

    @Test
    void startFailsClearlyWhenSchedulerRejectsRentTask() {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            org.bukkit.scheduler.BukkitScheduler scheduler =
                    mock(org.bukkit.scheduler.BukkitScheduler.class);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTaskTimer(any(Plugin.class), any(Runnable.class),
                    anyLong(), anyLong())).thenThrow(new IllegalStateException("scheduler stopping"));

            Plugin plugin = mock(Plugin.class);
            when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("test"));
            GuardRentService service = new GuardRentService(plugin, new NpcRegistry(),
                    mock(NpcLifecycleService.class), mock(NpcEntityManager.class),
                    mock(TownyTownBankEconomy.class), mock(GuardRentPaymentRepository.class), 3);

            IllegalStateException failure = assertThrows(IllegalStateException.class, service::start);
            assertTrue(failure.getMessage().contains("Could not start"));
        }
    }

    private static GuardRentPayment paidPayment(
            NpcRegistry registry, String paymentId
    ) {
        NpcRecord record = NpcRecord.create(NpcType.GUARD, "Guard " + paymentId,
                null, "town-id", null,
                "{\"dailyRent\":10,\"overdueDays\":1,\"nextRentAt\":100}");
        registry.put(record);
        return new GuardRentPayment(paymentId, record.id(), 100, "town-id", 10,
                GuardRentPaymentStatus.PAID, 0, 200, null, null, null);
    }
}
