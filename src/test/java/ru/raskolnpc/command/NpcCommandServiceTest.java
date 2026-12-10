package ru.raskolnpc.command;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import ru.raskolnpc.integration.towny.KingdomGuardService;
import ru.raskolnpc.integration.towny.TownyKingdomGuardAccess;
import ru.raskolnpc.integration.towny.TownyTownBankEconomy;
import ru.raskolnpc.storage.GuardHiringPaymentRepository;
import ru.raskolnpc.integration.towny.TownyNpcLimitService;
import ru.raskolnpc.integration.towny.TownyResidentService;
import ru.raskolnpc.npc.entity.NpcEntityManager;
import ru.raskolnpc.npc.lifecycle.NpcLifecycleService;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.model.NpcType;
import ru.raskolnpc.npc.registry.NpcRegistry;
import ru.raskolnpc.npc.resident.ResidentProfileService;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NpcCommandServiceTest {

    @Test
    void reportsWhetherTownyIntegrationIsConfigured() {
        NpcCommandService enabled = service(mock(TownyResidentService.class), new NpcRegistry());
        NpcCommandService standalone = service((TownyResidentService) null, new NpcRegistry());

        assertTrue(enabled.isTownyIntegrationEnabled());
        assertFalse(standalone.isTownyIntegrationEnabled());
    }

    @Test
    void refusesToListNpcsBeforeLifecycleIsReady() {
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.isReady()).thenReturn(false);
        NpcCommandService service = service(lifecycle, new NpcRegistry());

        assertThrows(IllegalStateException.class, service::list);
    }

    @Test
    void listsRegisteredNpcsInCreationOrder() {
        NpcRegistry registry = new NpcRegistry();
        NpcRecord newer = record("2026-01-02T00:00:00Z");
        NpcRecord older = record("2026-01-01T00:00:00Z");
        registry.put(newer);
        registry.put(older);
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.isReady()).thenReturn(true);

        List<NpcRecord> listed = service(lifecycle, registry).list();

        assertEquals(List.of(older, newer), listed);
        assertEquals(List.of(older, newer), listed.stream()
                .sorted(Comparator.comparing(NpcRecord::createdAt)).toList());
    }

    @Test
    void delegatesFindToLifecycle() {
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        var id = record("2026-01-01T00:00:00Z").id();
        when(lifecycle.find(id)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));

        assertTrue(service(lifecycle, new NpcRegistry()).find(id).join().isEmpty());
        verify(lifecycle).find(id);
    }


    @Test
    void resolvesPublicNpcIdsAndLegacyUuidsToTheSameStableIdentity() {
        NpcRegistry registry = new NpcRegistry();
        NpcRecord original = record("2026-01-01T00:00:00Z");
        var publicId = new ru.raskolnpc.npc.model.NpcId(original.id().value(), 1456);
        NpcRecord persisted = new NpcRecord(publicId, original.type(), original.name(),
                original.ownerUuid(), original.townId(), original.nationId(), original.state(),
                original.dataJson(), original.createdAt(), original.updatedAt(),
                original.entityUuid(), original.spawnLocation());
        registry.put(persisted);
        NpcCommandService commands = service(mock(NpcLifecycleService.class), registry);

        assertEquals(publicId, commands.resolveNpcId("1456").orElseThrow());
        assertEquals(publicId, commands.resolveNpcId(publicId.toString()).orElseThrow());
        assertEquals("1456", commands.displayNpcId(publicId));
        assertTrue(commands.resolveNpcId("9999").isEmpty());
        assertTrue(commands.resolveNpcId("not-an-id").isEmpty());
    }

    @Test
    void failsResidentCreationWhenTownAuthorizationFailsBeforePersistence() {
        Player player = mock(Player.class);
        when(player.getWorld()).thenReturn(mock(org.bukkit.World.class));
        when(player.getLocation()).thenReturn(mock(Location.class));
        TownyResidentService towny = mock(TownyResidentService.class);
        when(towny.resolveAndAuthorize(eq(player), any()))
                .thenThrow(new IllegalStateException("not authorized"));
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        NpcCommandService service = new NpcCommandService(mock(Plugin.class), lifecycle,
                new NpcRegistry(), mock(NpcEntityManager.class), towny,
                new TownyNpcLimitService(), 15);

        assertThrows(RuntimeException.class,
                () -> service.createResident("Resident", player).join());
        verify(lifecycle, never()).create(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void failsResidentCreationWhenTownLimitIsReachedBeforePersistence() {
        Player player = mock(Player.class);
        when(player.getWorld()).thenReturn(mock(org.bukkit.World.class));
        when(player.getLocation()).thenReturn(mock(Location.class));
        TownyResidentService towny = mock(TownyResidentService.class);
        when(towny.resolveAndAuthorize(eq(player), any()))
                .thenReturn(new TownyResidentService.TownAssignment("town-1", null));
        NpcRegistry registry = new NpcRegistry();
        for (int i = 0; i < 15; i++) {
            registry.put(NpcRecord.create(NpcType.RESIDENT, "Resident " + i,
                    null, "town-1", null, "{}"));
        }
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        NpcCommandService service = new NpcCommandService(mock(Plugin.class), lifecycle,
                registry, mock(NpcEntityManager.class), towny,
                new TownyNpcLimitService(), 15);

        assertThrows(RuntimeException.class,
                () -> service.createResident("Another", player).join());
        verify(lifecycle, never()).create(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectsOverflowingHireCostBeforeReservingGuardCapacityOrAccessingTowny() {
        assertOverflowingCostRejected(Double.MAX_VALUE, 1.0);
    }

    @Test
    void rejectsOverflowingDailyRentBeforeReservingGuardCapacityOrAccessingTowny() {
        assertOverflowingCostRejected(1.0, Double.MAX_VALUE);
    }

    private void assertOverflowingCostRejected(double baseHireCost, double baseDailyRent) {
        Player player = mock(Player.class);
        when(player.getWorld()).thenReturn(mock(org.bukkit.World.class));
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        KingdomGuardService limits = new KingdomGuardService();
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        NpcCommandService service = new NpcCommandService(mock(Plugin.class),
                mock(NpcLifecycleService.class), new NpcRegistry(),
                mock(NpcEntityManager.class), null, new TownyNpcLimitService(), 15,
                access, bank, limits, 30, baseHireCost, baseDailyRent);
        service.setGuardHiringPaymentRepository(journal);

        assertThrows(CompletionException.class,
                () -> service.hireGuard("Guard", 10, player).join());

        verifyNoInteractions(access, bank, journal);
        verify(player, never()).getLocation();
        try (KingdomGuardService.Reservation available =
                     limits.reserve("nation-1", 30, new NpcRegistry())) {
            assertNotNull(available, "invalid pricing must not leak a pending guard reservation");
        }
    }

    @Test
    void releasesGuardReservationAsSoonAsLifecycleCreationCompletes() {
        NpcRegistry registry = new NpcRegistry();
        KingdomGuardService guardLimits = new KingdomGuardService();
        for (int i = 0; i < 28; i++) {
            registry.put(NpcRecord.create(NpcType.GUARD, "Guard " + i,
                    null, "town-1", "nation-1", "{}"));
        }

        KingdomGuardService.Reservation reservation =
                guardLimits.reserve("nation-1", 30, registry);
        CompletableFuture<NpcRecord> creation = new CompletableFuture<>();
        CompletableFuture<NpcRecord> tracked =
                NpcCommandService.releaseReservationAfterCreation(creation, reservation);

        // One slot remains while creation is pending.
        try (KingdomGuardService.Reservation available =
                     guardLimits.reserve("nation-1", 30, registry)) {
            assertNotNull(available);
        }

        NpcRecord created = NpcRecord.create(NpcType.GUARD, "New guard",
                null, "town-1", "nation-1", "{}");
        registry.put(created);
        creation.complete(created);

        assertSame(created, tracked.join());
        // The newly registered guard counts once, and its pending reservation
        // has already been released, so the final slot remains available.
        try (KingdomGuardService.Reservation available =
                     guardLimits.reserve("nation-1", 30, registry)) {
            assertNotNull(available);
        }
        reservation.close(); // The outer operation's fallback close is idempotent.
    }

    @Test
    void administratorCanChangeProfessionWithoutStandingInTown() {
        Player player = mock(Player.class);
        when(player.getWorld()).thenReturn(mock(org.bukkit.World.class));
        when(player.hasPermission("raskolnpc.admin")).thenReturn(true);
        NpcRecord resident = NpcRecord.create(NpcType.RESIDENT, "Resident",
                null, "town-1", null, "{}");
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.find(resident.id())).thenReturn(
                CompletableFuture.completedFuture(Optional.of(resident)));
        ResidentProfileService profiles = mock(ResidentProfileService.class);
        var changed = new ru.raskolnpc.npc.resident.model.ResidentProfile(
                resident.id(), 30,
                ru.raskolnpc.npc.resident.model.ResidentProfession.BLACKSMITH,
                java.util.Set.of(), 75, 75, 75, 75, 75, 75, java.util.Map.of());
        when(profiles.changeProfession(resident.id(),
                ru.raskolnpc.npc.resident.model.ResidentProfession.BLACKSMITH, 0L))
                .thenReturn(CompletableFuture.completedFuture(changed));
        NpcCommandService service = new NpcCommandService(mock(Plugin.class), lifecycle,
                new NpcRegistry(), mock(NpcEntityManager.class), null,
                new TownyNpcLimitService(), 15);
        service.setResidentProfileService(profiles);

        assertSame(changed, service.changeResidentProfession(player, resident.id(),
                ru.raskolnpc.npc.resident.model.ResidentProfession.BLACKSMITH).join());
        verify(profiles).changeProfession(resident.id(),
                ru.raskolnpc.npc.resident.model.ResidentProfession.BLACKSMITH, 0L);
    }

    @Test
    void townManagerCanChangeProfessionOfResidentInTheirOwnTown() {
        Player player = mock(Player.class);
        when(player.getWorld()).thenReturn(mock(org.bukkit.World.class));
        when(player.hasPermission("raskolnpc.admin")).thenReturn(false);
        when(player.getLocation()).thenReturn(mock(Location.class));
        TownyResidentService towny = mock(TownyResidentService.class);
        when(towny.resolveAndAuthorize(eq(player), any()))
                .thenReturn(new TownyResidentService.TownAssignment("town-1", null));
        NpcRecord resident = NpcRecord.create(NpcType.RESIDENT, "Resident",
                null, "town-1", null, "{}");
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.find(resident.id())).thenReturn(
                CompletableFuture.completedFuture(Optional.of(resident)));
        ResidentProfileService profiles = mock(ResidentProfileService.class);
        var changed = new ru.raskolnpc.npc.resident.model.ResidentProfile(
                resident.id(), 30,
                ru.raskolnpc.npc.resident.model.ResidentProfession.FARMER,
                java.util.Set.of(), 75, 75, 75, 75, 75, 75, java.util.Map.of());
        when(profiles.changeProfession(resident.id(),
                ru.raskolnpc.npc.resident.model.ResidentProfession.FARMER, 0L))
                .thenReturn(CompletableFuture.completedFuture(changed));
        NpcCommandService service = new NpcCommandService(mock(Plugin.class), lifecycle,
                new NpcRegistry(), mock(NpcEntityManager.class), towny,
                new TownyNpcLimitService(), 15);
        service.setResidentProfileService(profiles);

        assertSame(changed, service.changeResidentProfession(player, resident.id(),
                ru.raskolnpc.npc.resident.model.ResidentProfession.FARMER).join());
        verify(towny).resolveAndAuthorize(eq(player), any());
        verify(profiles).changeProfession(resident.id(),
                ru.raskolnpc.npc.resident.model.ResidentProfession.FARMER, 0L);
    }

    @Test
    void townManagerCannotChangeProfessionOfResidentFromAnotherTown() {
        Player player = mock(Player.class);
        when(player.getWorld()).thenReturn(mock(org.bukkit.World.class));
        when(player.hasPermission("raskolnpc.admin")).thenReturn(false);
        when(player.getLocation()).thenReturn(mock(Location.class));
        TownyResidentService towny = mock(TownyResidentService.class);
        when(towny.resolveAndAuthorize(eq(player), any()))
                .thenReturn(new TownyResidentService.TownAssignment("town-2", null));
        NpcRecord resident = NpcRecord.create(NpcType.RESIDENT, "Resident",
                null, "town-1", null, "{}");
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.find(resident.id())).thenReturn(
                CompletableFuture.completedFuture(Optional.of(resident)));
        ResidentProfileService profiles = mock(ResidentProfileService.class);
        NpcCommandService service = new NpcCommandService(mock(Plugin.class), lifecycle,
                new NpcRegistry(), mock(NpcEntityManager.class), towny,
                new TownyNpcLimitService(), 15);
        service.setResidentProfileService(profiles);

        assertThrows(CompletionException.class, () -> service.changeResidentProfession(
                player, resident.id(),
                ru.raskolnpc.npc.resident.model.ResidentProfession.BLACKSMITH).join());
        verifyNoInteractions(profiles);
    }

    @Test
    void refusesGuardHiringWhenTownyPlacementCannotBeResolvedBeforeJournalOrBankAccess() {
        Player player = mock(Player.class);
        when(player.getLocation()).thenReturn(new Location(null, 0, 64, 0));
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenThrow(new IllegalStateException("Towny placement unavailable"));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        KingdomGuardService limits = new KingdomGuardService();
        NpcCommandService service = new NpcCommandService(mock(Plugin.class),
                mock(NpcLifecycleService.class), new NpcRegistry(),
                mock(NpcEntityManager.class), null, new TownyNpcLimitService(), 15,
                access, bank, limits, 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);

        assertThrows(CompletionException.class,
                () -> service.hireGuard("Guard", 1, player).join());

        verify(access).resolvePlacement(eq(player), any(Location.class));
        verifyNoInteractions(bank, journal);
        try (KingdomGuardService.Reservation available =
                     limits.reserve("nation-1", 30, new NpcRegistry())) {
            assertNotNull(available, "failed placement must not leak a guard reservation");
        }
    }

    @Test
    void doesNotWithdrawTownBankFundsWhenHiringJournalRejectsPaymentRecord() {
        Player player = mock(Player.class);
        when(player.getLocation()).thenReturn(new Location(null, 0, 64, 0));
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenReturn(new TownyKingdomGuardAccess.Placement("town-1", "nation-1", true));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        when(journal.create(any())).thenReturn(CompletableFuture.completedFuture(false));
        KingdomGuardService limits = new KingdomGuardService();
        NpcCommandService service = new NpcCommandService(mock(Plugin.class),
                mock(NpcLifecycleService.class), new NpcRegistry(),
                mock(NpcEntityManager.class), null, new TownyNpcLimitService(), 15,
                access, bank, limits, 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);

        assertThrows(CompletionException.class,
                () -> service.hireGuard("Guard", 1, player).join());

        verify(journal).create(any());
        verifyNoInteractions(bank);
        try (KingdomGuardService.Reservation available =
                     limits.reserve("nation-1", 30, new NpcRegistry())) {
            assertNotNull(available, "journal failure must release the pending guard reservation");
        }
    }

    @Test
    void movesConfirmedDebitToReviewWhenDebitConfirmationCannotBePersisted() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        Player player = mock(Player.class);
        when(player.getLocation()).thenReturn(new Location(null, 0, 64, 0));
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenReturn(new TownyKingdomGuardAccess.Placement("town-1", "nation-1", true));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        when(bank.withdraw(eq("town-1"), anyDouble(), anyString())).thenReturn(true);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        when(journal.create(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(journal.transition(anyString(), eq("IN_PROGRESS"), eq("DEBIT_CONFIRMED"), isNull()))
                .thenReturn(CompletableFuture.completedFuture(false));
        when(journal.transition(anyString(), eq("IN_PROGRESS"), eq("REVIEW_REQUIRED"), anyString()))
                .thenReturn(CompletableFuture.completedFuture(true));
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        NpcCommandService service = new NpcCommandService(plugin, lifecycle,
                new NpcRegistry(), mock(NpcEntityManager.class), null,
                new TownyNpcLimitService(), 15, access, bank,
                new KingdomGuardService(), 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);
        org.bukkit.scheduler.BukkitScheduler scheduler = mock(org.bukkit.scheduler.BukkitScheduler.class);
        try (org.mockito.MockedStatic<org.bukkit.Bukkit> bukkit =
                     mockStatic(org.bukkit.Bukkit.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            bukkit.when(org.bukkit.Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(1)).run();
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });

            assertThrows(CompletionException.class,
                    () -> service.hireGuard("Guard", 1, player).join());
        }

        verify(bank).withdraw(eq("town-1"), eq(100.0), anyString());
        verify(journal).transition(anyString(), eq("IN_PROGRESS"), eq("DEBIT_CONFIRMED"), isNull());
        verify(journal).transition(anyString(), eq("IN_PROGRESS"), eq("REVIEW_REQUIRED"), anyString());
        verifyNoInteractions(lifecycle);
    }


    @Test
    void completesGuardHireOnlyAfterDebitCreationBindingAndSpawnArePersisted() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        Player player = mock(Player.class);
        Location location = guardTestLocation();
        when(player.getLocation()).thenReturn(location);
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenReturn(new TownyKingdomGuardAccess.Placement("town-1", "nation-1", true));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        when(bank.withdraw(eq("town-1"), eq(100.0), anyString())).thenReturn(true);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        when(journal.create(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(journal.transition(anyString(), anyString(), anyString(), nullable(String.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(journal.attachNpcId(anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(true));
        NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Guard",
                player.getUniqueId(), "town-1", "nation-1", "{}",
                ru.raskolnpc.npc.entity.NpcSpawnLocation.from(location));
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.create(eq(NpcType.GUARD), eq("Guard"), any(), eq("town-1"),
                eq("nation-1"), anyString(),
                any(ru.raskolnpc.npc.entity.NpcSpawnLocation.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        NpcEntityManager entities = mock(NpcEntityManager.class);
        when(entities.spawnAsync(eq(guard), any(Location.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        NpcCommandService service = new NpcCommandService(plugin, lifecycle,
                new NpcRegistry(), entities, null, new TownyNpcLimitService(), 15,
                access, bank, new KingdomGuardService(), 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);
        org.bukkit.scheduler.BukkitScheduler scheduler =
                mock(org.bukkit.scheduler.BukkitScheduler.class);

        try (org.mockito.MockedStatic<org.bukkit.Bukkit> bukkit =
                     mockStatic(org.bukkit.Bukkit.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            bukkit.when(org.bukkit.Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(1)).run();
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });

            var result = service.hireGuard("Guard", 1, player).join();

            assertEquals(1, result.level());
            assertEquals(100.0, result.hireCost());
            assertEquals(10.0, result.dailyRent());
        }

        verify(bank).withdraw(eq("town-1"), eq(100.0), anyString());
        verify(lifecycle).create(eq(NpcType.GUARD), eq("Guard"), any(),
                eq("town-1"), eq("nation-1"), anyString(),
                any(ru.raskolnpc.npc.entity.NpcSpawnLocation.class));
        verify(journal).attachNpcId(anyString(), eq(guard.id().toString()));
        verify(entities).spawnAsync(eq(guard), any(Location.class));
        verify(journal).transition(anyString(), eq("IN_PROGRESS"),
                eq("DEBIT_CONFIRMED"), isNull());
        verify(journal).transition(anyString(), eq("DEBIT_CONFIRMED"),
                eq("COMPLETED"), isNull());
        verify(bank, never()).deposit(anyString(), anyDouble(), anyString());
    }

    @Test
    void routesSpawnedGuardToReviewWhenHireCompletionCannotBePersisted() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        Player player = mock(Player.class);
        Location location = guardTestLocation();
        when(player.getLocation()).thenReturn(location);
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenReturn(new TownyKingdomGuardAccess.Placement("town-1", "nation-1", true));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        when(bank.withdraw(eq("town-1"), eq(100.0), anyString())).thenReturn(true);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        when(journal.create(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(journal.transition(anyString(), anyString(), anyString(), nullable(String.class)))
                .thenAnswer(invocation -> {
                    String from = invocation.getArgument(1);
                    String to = invocation.getArgument(2);
                    return CompletableFuture.completedFuture(
                            !("DEBIT_CONFIRMED".equals(from) && "COMPLETED".equals(to)));
                });
        when(journal.attachNpcId(anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(true));
        NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Guard",
                player.getUniqueId(), "town-1", "nation-1", "{}",
                ru.raskolnpc.npc.entity.NpcSpawnLocation.from(location));
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.create(eq(NpcType.GUARD), eq("Guard"), any(), eq("town-1"),
                eq("nation-1"), anyString(),
                any(ru.raskolnpc.npc.entity.NpcSpawnLocation.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        NpcEntityManager entities = mock(NpcEntityManager.class);
        when(entities.spawnAsync(eq(guard), any(Location.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        NpcCommandService service = new NpcCommandService(plugin, lifecycle,
                new NpcRegistry(), entities, null, new TownyNpcLimitService(), 15,
                access, bank, new KingdomGuardService(), 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);
        org.bukkit.scheduler.BukkitScheduler scheduler =
                mock(org.bukkit.scheduler.BukkitScheduler.class);

        try (org.mockito.MockedStatic<org.bukkit.Bukkit> bukkit =
                     mockStatic(org.bukkit.Bukkit.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            bukkit.when(org.bukkit.Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(1)).run();
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });

            CompletionException failure = assertThrows(CompletionException.class,
                    () -> service.hireGuard("Guard", 1, player).join());
            assertNotNull(failure.getCause());
        }

        verify(lifecycle).create(eq(NpcType.GUARD), eq("Guard"), any(), eq("town-1"),
                eq("nation-1"), anyString(),
                any(ru.raskolnpc.npc.entity.NpcSpawnLocation.class));
        verify(journal).attachNpcId(anyString(), anyString());
        verify(entities).spawnAsync(eq(guard), any(Location.class));
        verify(bank).withdraw(eq("town-1"), eq(100.0), anyString());
        verify(bank, never()).deposit(anyString(), anyDouble(), anyString());
        verify(journal).transition(anyString(), eq("DEBIT_CONFIRMED"),
                eq("COMPLETED"), isNull());
        verify(journal).transition(anyString(), eq("DEBIT_CONFIRMED"),
                eq("REVIEW_REQUIRED"), contains("Guard spawned"));
    }

    @Test
    void refundsConfirmedHireOnlyAfterFailedSpawnHasBeenCleanedUp() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        Player player = mock(Player.class);
        Location location = guardTestLocation();
        when(player.getLocation()).thenReturn(location);
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenReturn(new TownyKingdomGuardAccess.Placement("town-1", "nation-1", true));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        when(bank.withdraw(eq("town-1"), eq(100.0), anyString())).thenReturn(true);
        when(bank.deposit(eq("town-1"), eq(100.0), anyString())).thenReturn(true);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        when(journal.create(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(journal.transition(anyString(), anyString(), anyString(), nullable(String.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(journal.attachNpcId(anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(true));
        NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Guard",
                player.getUniqueId(), "town-1", "nation-1", "{}",
                ru.raskolnpc.npc.entity.NpcSpawnLocation.from(location));
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.create(eq(NpcType.GUARD), eq("Guard"), any(), eq("town-1"),
                eq("nation-1"), anyString(),
                any(ru.raskolnpc.npc.entity.NpcSpawnLocation.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        when(lifecycle.delete(guard.id())).thenReturn(CompletableFuture.completedFuture(true));
        when(lifecycle.completeDeletion(guard.id()))
                .thenReturn(CompletableFuture.completedFuture(true));
        NpcEntityManager entities = mock(NpcEntityManager.class);
        when(entities.spawnAsync(eq(guard), any(Location.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("spawn failed")));
        when(entities.remove(guard.id())).thenReturn(true);
        NpcCommandService service = new NpcCommandService(plugin, lifecycle,
                new NpcRegistry(), entities, null, new TownyNpcLimitService(), 15,
                access, bank, new KingdomGuardService(), 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);
        org.bukkit.scheduler.BukkitScheduler scheduler =
                mock(org.bukkit.scheduler.BukkitScheduler.class);

        try (org.mockito.MockedStatic<org.bukkit.Bukkit> bukkit =
                     mockStatic(org.bukkit.Bukkit.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            bukkit.when(org.bukkit.Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(1)).run();
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });

            assertThrows(CompletionException.class,
                    () -> service.hireGuard("Guard", 1, player).join());
        }

        verify(entities).remove(guard.id());
        verify(lifecycle).delete(guard.id());
        verify(lifecycle).completeDeletion(guard.id());
        verify(bank).deposit(eq("town-1"), eq(100.0), anyString());
        verify(journal).transition(anyString(), eq("DEBIT_CONFIRMED"),
                eq("REFUND_IN_PROGRESS"), anyString());
        verify(journal).transition(anyString(), eq("REFUND_IN_PROGRESS"),
                eq("REFUNDED"), isNull());
    }

    @Test
    void routesGuardToReviewWhenNpcIdBindingThrowsAfterDebit() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        Player player = mock(Player.class);
        Location location = guardTestLocation();
        when(player.getLocation()).thenReturn(location);
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenReturn(new TownyKingdomGuardAccess.Placement("town-1", "nation-1", true));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        when(bank.withdraw(eq("town-1"), eq(100.0), anyString())).thenReturn(true);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        when(journal.create(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(journal.transition(anyString(), anyString(), anyString(), nullable(String.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(journal.attachNpcId(anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("database unavailable")));
        NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Guard",
                player.getUniqueId(), "town-1", "nation-1", "{}",
                ru.raskolnpc.npc.entity.NpcSpawnLocation.from(location));
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.create(eq(NpcType.GUARD), eq("Guard"), any(), eq("town-1"),
                eq("nation-1"), anyString(),
                any(ru.raskolnpc.npc.entity.NpcSpawnLocation.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        NpcEntityManager entities = mock(NpcEntityManager.class);
        NpcCommandService service = new NpcCommandService(plugin, lifecycle,
                new NpcRegistry(), entities, null, new TownyNpcLimitService(), 15,
                access, bank, new KingdomGuardService(), 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);
        org.bukkit.scheduler.BukkitScheduler scheduler =
                mock(org.bukkit.scheduler.BukkitScheduler.class);

        try (org.mockito.MockedStatic<org.bukkit.Bukkit> bukkit =
                     mockStatic(org.bukkit.Bukkit.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            bukkit.when(org.bukkit.Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(1)).run();
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });

            assertThrows(CompletionException.class,
                    () -> service.hireGuard("Guard", 1, player).join());
        }

        verify(bank).withdraw(eq("town-1"), eq(100.0), anyString());
        verify(bank, never()).deposit(anyString(), anyDouble(), anyString());
        verify(entities, never()).spawnAsync(any(), any(Location.class));
        verify(journal).transition(anyString(), eq("DEBIT_CONFIRMED"),
                eq("REVIEW_REQUIRED"), contains("attaching its ID"));
    }

    @Test
    void routesGuardToReviewWhenCompletionJournalThrowsAfterSpawn() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        Player player = mock(Player.class);
        Location location = guardTestLocation();
        when(player.getLocation()).thenReturn(location);
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenReturn(new TownyKingdomGuardAccess.Placement("town-1", "nation-1", true));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        when(bank.withdraw(eq("town-1"), eq(100.0), anyString())).thenReturn(true);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        when(journal.create(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(journal.transition(anyString(), anyString(), anyString(), nullable(String.class)))
                .thenAnswer(invocation -> {
                    String from = invocation.getArgument(1);
                    String to = invocation.getArgument(2);
                    if ("DEBIT_CONFIRMED".equals(from) && "COMPLETED".equals(to)) {
                        return CompletableFuture.failedFuture(new IllegalStateException("database unavailable"));
                    }
                    return CompletableFuture.completedFuture(true);
                });
        when(journal.attachNpcId(anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(true));
        NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Guard",
                player.getUniqueId(), "town-1", "nation-1", "{}",
                ru.raskolnpc.npc.entity.NpcSpawnLocation.from(location));
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.create(eq(NpcType.GUARD), eq("Guard"), any(), eq("town-1"),
                eq("nation-1"), anyString(),
                any(ru.raskolnpc.npc.entity.NpcSpawnLocation.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        NpcEntityManager entities = mock(NpcEntityManager.class);
        when(entities.spawnAsync(eq(guard), any(Location.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        NpcCommandService service = new NpcCommandService(plugin, lifecycle,
                new NpcRegistry(), entities, null, new TownyNpcLimitService(), 15,
                access, bank, new KingdomGuardService(), 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);
        org.bukkit.scheduler.BukkitScheduler scheduler =
                mock(org.bukkit.scheduler.BukkitScheduler.class);

        try (org.mockito.MockedStatic<org.bukkit.Bukkit> bukkit =
                     mockStatic(org.bukkit.Bukkit.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            bukkit.when(org.bukkit.Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(1)).run();
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });

            assertThrows(CompletionException.class,
                    () -> service.hireGuard("Guard", 1, player).join());
        }

        verify(entities).spawnAsync(eq(guard), any(Location.class));
        verify(bank).withdraw(eq("town-1"), eq(100.0), anyString());
        verify(bank, never()).deposit(anyString(), anyDouble(), anyString());
        verify(journal).transition(anyString(), eq("DEBIT_CONFIRMED"),
                eq("COMPLETED"), isNull());
        verify(journal).transition(anyString(), eq("DEBIT_CONFIRMED"),
                eq("REVIEW_REQUIRED"), contains("journal result is unknown"));
    }

    private Location guardTestLocation() {
        org.bukkit.World world = mock(org.bukkit.World.class);
        when(world.getUID()).thenReturn(java.util.UUID.randomUUID());
        return new Location(world, 10, 64, 10);
    }


    @Test
    void withholdsRefundAndRequiresReviewWhenSpawnFailureCleanupIsNotConfirmed() {
        Plugin plugin = mock(Plugin.class);
        when(plugin.isEnabled()).thenReturn(true);
        Player player = mock(Player.class);
        Location location = guardTestLocation();
        when(player.getLocation()).thenReturn(location);
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        TownyKingdomGuardAccess access = mock(TownyKingdomGuardAccess.class);
        when(access.resolvePlacement(eq(player), any(Location.class)))
                .thenReturn(new TownyKingdomGuardAccess.Placement("town-1", "nation-1", true));
        TownyTownBankEconomy bank = mock(TownyTownBankEconomy.class);
        when(bank.withdraw(eq("town-1"), eq(100.0), anyString())).thenReturn(true);
        GuardHiringPaymentRepository journal = mock(GuardHiringPaymentRepository.class);
        when(journal.create(any())).thenReturn(CompletableFuture.completedFuture(true));
        when(journal.transition(anyString(), anyString(), anyString(), nullable(String.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(journal.attachNpcId(anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(true));
        NpcRecord guard = NpcRecord.create(NpcType.GUARD, "Guard",
                player.getUniqueId(), "town-1", "nation-1", "{}",
                ru.raskolnpc.npc.entity.NpcSpawnLocation.from(location));
        NpcLifecycleService lifecycle = mock(NpcLifecycleService.class);
        when(lifecycle.create(eq(NpcType.GUARD), eq("Guard"), any(), eq("town-1"),
                eq("nation-1"), anyString(),
                any(ru.raskolnpc.npc.entity.NpcSpawnLocation.class)))
                .thenReturn(CompletableFuture.completedFuture(guard));
        when(lifecycle.delete(guard.id())).thenReturn(CompletableFuture.completedFuture(false));
        NpcEntityManager entities = mock(NpcEntityManager.class);
        when(entities.spawnAsync(eq(guard), any(Location.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("spawn failed")));
        NpcCommandService service = new NpcCommandService(plugin, lifecycle,
                new NpcRegistry(), entities, null, new TownyNpcLimitService(), 15,
                access, bank, new KingdomGuardService(), 30, 100, 10);
        service.setGuardHiringPaymentRepository(journal);
        org.bukkit.scheduler.BukkitScheduler scheduler =
                mock(org.bukkit.scheduler.BukkitScheduler.class);

        try (org.mockito.MockedStatic<org.bukkit.Bukkit> bukkit =
                     mockStatic(org.bukkit.Bukkit.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            bukkit.when(org.bukkit.Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(invocation -> {
                ((Runnable) invocation.getArgument(1)).run();
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });

            assertThrows(CompletionException.class,
                    () -> service.hireGuard("Guard", 1, player).join());
        }

        verify(entities).remove(guard.id());
        verify(lifecycle).delete(guard.id());
        verify(lifecycle, never()).completeDeletion(guard.id());
        verify(bank).withdraw(eq("town-1"), eq(100.0), anyString());
        verify(bank, never()).deposit(anyString(), anyDouble(), anyString());
        verify(journal).transition(anyString(), eq("DEBIT_CONFIRMED"),
                eq("REVIEW_REQUIRED"), contains("cleanup was not confirmed"));
    }

    @Test
    void concurrentGuardHiresCannotExceedNationLimitWhenOnlyOneSlotRemains() {
        NpcRegistry registry = new NpcRegistry();
        for (int i = 0; i < 29; i++) {
            registry.put(NpcRecord.create(NpcType.GUARD, "Guard " + i,
                    null, "town-1", "nation-1", "{}"));
        }

        KingdomGuardService limits = new KingdomGuardService();
        KingdomGuardService.Reservation first =
                limits.reserve("nation-1", 30, registry);

        assertThrows(ru.raskolnpc.integration.towny.TownyIntegrationException.class,
                () -> limits.reserve("nation-1", 30, registry),
                "a second in-flight hire must not take the final slot");

        first.close();

        try (KingdomGuardService.Reservation replacement =
                     limits.reserve("nation-1", 30, registry)) {
            assertNotNull(replacement,
                    "the slot must become available again after a failed hire releases its reservation");
        }
    }

    private NpcCommandService service(TownyResidentService towny, NpcRegistry registry) {
        return new NpcCommandService(mock(Plugin.class), mock(NpcLifecycleService.class),
                registry, mock(NpcEntityManager.class), towny,
                new TownyNpcLimitService(), 15);
    }

    private NpcCommandService service(NpcLifecycleService lifecycle, NpcRegistry registry) {
        return new NpcCommandService(mock(Plugin.class), lifecycle,
                registry, mock(NpcEntityManager.class), null,
                new TownyNpcLimitService(), 15);
    }

    private NpcRecord record(String createdAt) {
        return new NpcRecord(ru.raskolnpc.npc.model.NpcId.create(), NpcType.RESIDENT,
                "Test", null, null, null, ru.raskolnpc.npc.model.NpcState.UNLOADED,
                "{}", createdAt, createdAt, null, null);
    }
}
