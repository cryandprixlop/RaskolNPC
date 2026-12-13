package ru.raskolnpc.npc.lifecycle;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.EntityType;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.EntityEquipment;
import ru.raskolnpc.guard.GuardEquipmentPersistenceService;
import ru.raskolnpc.storage.GuardEquipmentRepository;
import org.bukkit.Material;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.mockito.MockedStatic;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import ru.raskolnpc.npc.entity.NpcEntityManager;
import ru.raskolnpc.npc.entity.NpcEntityProvider;
import ru.raskolnpc.npc.entity.NpcEntityTagger;
import ru.raskolnpc.npc.entity.NpcSpawnLocation;
import ru.raskolnpc.npc.model.NpcId;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.model.NpcState;
import ru.raskolnpc.npc.model.NpcType;
import ru.raskolnpc.npc.registry.NpcRegistry;
import ru.raskolnpc.storage.NpcDeletionRepository;
import ru.raskolnpc.storage.NpcRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NpcRecoveryServiceTest {
    private ServerMock server;
    private Plugin plugin;
    private World world;
    private NpcRegistry registry;
    private NpcEntityManager entities;
    private NpcEntityProvider provider;
    private NpcEntityTagger tagger;
    private NpcRepository repository;
    private NpcDeletionRepository deletions;
    private NpcRecoveryService.ChunkTicketAccess chunkTicketAccess;
    private NpcRecoveryService recovery;

    @BeforeEach
    void setUp() {
        server = MockBukkit.mock();
        plugin = MockBukkit.createMockPlugin();
        world = server.addSimpleWorld("recovery-test");
        registry = new NpcRegistry();
        provider = mock(NpcEntityProvider.class);
        tagger = mock(NpcEntityTagger.class);
        repository = mock(NpcRepository.class);
        deletions = mock(NpcDeletionRepository.class);
        when(repository.update(any(NpcRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        when(deletions.findPending())
                .thenReturn(CompletableFuture.completedFuture(List.of()));
        when(deletions.complete(any(NpcId.class)))
                .thenReturn(CompletableFuture.completedFuture(true));
        entities = new NpcEntityManager(plugin, provider, tagger, repository, registry);
        chunkTicketAccess = mock(NpcRecoveryService.ChunkTicketAccess.class);
        when(chunkTicketAccess.add(any(org.bukkit.Chunk.class), eq(plugin))).thenReturn(true);
        recovery = new NpcRecoveryService(plugin, registry, entities, deletions, chunkTicketAccess);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void doesNotSpawnNpcWhenItsSpawnChunkIsNotLoaded() {
        NpcRecord record = recordAt(new Location(world, 160, 70, 160));
        registry.put(record);

        CompletableFuture<Void> result = recovery.recover();
        server.getScheduler().performOneTick();

        assertTrue(result.isDone());
        assertDoesNotThrow(result::join);
        verifyNoInteractions(provider);
    }

    @Test
    void removesPendingNpcWhenItsChunkLoadsAfterRecoveryStarts() {
        NpcId id = NpcId.create();
        Entity deletedEntity = mock(Entity.class);
        when(deletedEntity.isValid()).thenReturn(true);
        when(deletedEntity.getUniqueId()).thenReturn(UUID.randomUUID());
        when(tagger.read(deletedEntity)).thenReturn(Optional.of(id));
        when(deletions.findPending())
                .thenReturn(CompletableFuture.completedFuture(List.of(id)));

        CompletableFuture<Void> startup = recovery.recover();
        server.getScheduler().performOneTick();
        assertDoesNotThrow(startup::join);

        recovery.onEntitiesLoad(world.getChunkAt(0, 0), List.of(deletedEntity));
        server.getScheduler().performOneTick();

        verify(deletedEntity).remove();
        verify(deletions).complete(id);
    }

    @Test
    void doesNotRecoverNpcWhileItsDeletionIsPending() {
        Location savedLocation = new Location(world, 160.5, 70, 160.5);
        NpcRecord record = recordAt(savedLocation);
        registry.put(record);
        when(deletions.findPending())
                .thenReturn(CompletableFuture.completedFuture(List.of(record.id())));

        CompletableFuture<Void> startup = recovery.recover();
        server.getScheduler().performOneTick();
        assertDoesNotThrow(startup::join);

        world.loadChunk(10, 10);
        recovery.onEntitiesLoad(world.getChunkAt(10, 10), List.of());
        server.getScheduler().performTicks(3);

        verifyNoInteractions(provider);
        verify(deletions, never()).complete(record.id());
    }

    @Test
    void skipsPendingDeletionLookupForUnrelatedChunk() {
        NpcRecord record = recordAt(new Location(world, 160.5, 70, 160.5));
        registry.put(record);

        CompletableFuture<Void> startup = recovery.recover();
        server.getScheduler().performOneTick();
        assertDoesNotThrow(startup::join);
        clearInvocations(deletions);

        recovery.onEntitiesLoad(world.getChunkAt(0, 0), List.of());

        verify(deletions, never()).findPending();
    }

    @Test
    void doesNotRespawnAnNpcThatWasIntentionallyUnloaded() {
        NpcRecord record = recordAt(new Location(world, 160.5, 70, 160.5))
                .withState(NpcState.UNLOADED);
        registry.put(record);
        world.loadChunk(10, 10);

        CompletableFuture<Void> startup = recovery.recover();
        server.getScheduler().performTicks(2);
        assertDoesNotThrow(startup::join);

        recovery.onEntitiesLoad(world.getChunkAt(10, 10), List.of());
        server.getScheduler().performTicks(2);

        verifyNoInteractions(provider);
    }

    @Test
    void removesLoadedEntityForAnIntentionallyUnloadedNpc() {
        world.loadChunk(0, 0);
        Entity loadedEntity = createTrackedEntity();
        NpcRecord record = recordFor(loadedEntity).withState(NpcState.UNLOADED);
        registry.put(record);
        when(tagger.read(loadedEntity)).thenReturn(Optional.of(record.id()));

        CompletableFuture<Void> startup = recovery.recover();
        server.getScheduler().performTicks(2);
        assertDoesNotThrow(startup::join);

        assertFalse(loadedEntity.isValid());
        verifyNoInteractions(provider);
    }

    @Test
    void doesNotKeepUnloadedNpcInActiveEntityTracking() {
        Entity loadedEntity = createTrackedEntity();
        NpcRecord record = recordFor(loadedEntity);
        registry.put(record);
        when(tagger.read(loadedEntity)).thenReturn(Optional.of(record.id()));

        entities.trackLoaded(loadedEntity);
        assertEquals(loadedEntity, entities.find(record.id()).orElseThrow());

        recovery.onEntitiesUnload(List.of(loadedEntity));

        assertTrue(entities.find(record.id()).isEmpty());
        assertEquals(loadedEntity.getUniqueId(),
                registry.get(record.id()).orElseThrow().entityUuid());
        verifyNoInteractions(provider);
    }

    @Test
    void tracksReloadedResidentWithoutSpawningDuplicateEntity() {
        Entity loadedEntity = createTrackedEntity();
        NpcRecord record = NpcRecord.create(
                        NpcType.RESIDENT, "Reloaded resident", null, null, null, null)
                .withEntityBinding(loadedEntity.getUniqueId(),
                        NpcSpawnLocation.from(loadedEntity.getLocation()));
        registry.put(record);
        when(tagger.read(loadedEntity)).thenReturn(Optional.of(record.id()));

        entities.trackLoaded(loadedEntity);
        assertEquals(loadedEntity, entities.find(record.id()).orElseThrow());

        recovery.onEntitiesUnload(List.of(loadedEntity));
        assertTrue(entities.find(record.id()).isEmpty());

        
        recovery.recover();
        server.getScheduler().performOneTick();
        recovery.onEntitiesLoad(world.getChunkAt(0, 0), List.of(loadedEntity));
        server.getScheduler().performTicks(3);

        assertEquals(loadedEntity, entities.find(record.id()).orElseThrow());
        verifyNoInteractions(provider);
        verify(repository, never()).update(any(NpcRecord.class));
    }

    @Test
    void tracksReloadedNpcWithoutSpawningDuplicateEntity() {
        Entity loadedEntity = createTrackedEntity();
        NpcRecord record = recordFor(loadedEntity);
        registry.put(record);
        when(tagger.read(loadedEntity)).thenReturn(Optional.of(record.id()));

        entities.trackLoaded(loadedEntity);
        assertEquals(loadedEntity, entities.find(record.id()).orElseThrow());

        recovery.onEntitiesUnload(List.of(loadedEntity));
        assertTrue(entities.find(record.id()).isEmpty());

        
        assertTrue(loadedEntity.isValid());
        recovery.recover();
        server.getScheduler().performOneTick();

        recovery.onEntitiesLoad(world.getChunkAt(0, 0), List.of(loadedEntity));
        server.getScheduler().performTicks(3);

        assertEquals(loadedEntity, entities.find(record.id()).orElseThrow());
        verifyNoInteractions(provider);
        verify(repository, never()).update(any(NpcRecord.class));
    }

    @Test
    void restoresNpcWhenItsSpawnChunkLoadsAfterRecoveryStarts() {
        Location savedLocation = new Location(world, 160.5, 70, 160.5);
        NpcRecord record = recordAt(savedLocation);
        registry.put(record);

        CompletableFuture<Void> startup = recovery.recover();
        server.getScheduler().performOneTick();
        assertDoesNotThrow(startup::join);
        verifyNoInteractions(provider);

        Entity restoredEntity = mock(Entity.class);
        UUID restoredEntityId = UUID.randomUUID();
        when(restoredEntity.getUniqueId()).thenReturn(restoredEntityId);
        when(restoredEntity.isValid()).thenReturn(true);
        when(provider.spawn(eq(record), any(Location.class))).thenReturn(restoredEntity);

        world.loadChunk(10, 10);
        assertTrue(world.isChunkLoaded(10, 10));
        recovery.onEntitiesLoad(world.getChunkAt(10, 10), List.of());
        server.getScheduler().performTicks(4);

        verify(provider).spawn(eq(record), argThat(location ->
                location.getWorld().getUID().equals(world.getUID())
                        && location.getX() == savedLocation.getX()
                        && location.getY() == savedLocation.getY()
                        && location.getZ() == savedLocation.getZ()));
        verify(repository).update(argThat(updated ->
                updated.id().equals(record.id())
                        && restoredEntityId.equals(updated.entityUuid())));
        assertEquals(restoredEntityId, registry.get(record.id()).orElseThrow().entityUuid());
    }


    @Test
    void doesNotDropGuardEquipmentThatWillBeRestoredFromSnapshot() {
        LivingEntity deadGuard = mock(LivingEntity.class);
        UUID deadGuardId = UUID.randomUUID();
        when(deadGuard.getUniqueId()).thenReturn(deadGuardId);
        when(deadGuard.getLocation()).thenReturn(new Location(world, 2, 65, 2));
        NpcRecord guard = recordAt(new Location(world, 2, 65, 2))
                .withEntityBinding(deadGuardId, NpcSpawnLocation.from(
                        new Location(world, 2, 65, 2)));
        registry.put(guard);
        when(tagger.read(deadGuard)).thenReturn(Optional.of(guard.id()));
        List<ItemStack> drops = new java.util.ArrayList<>(
                List.of(new ItemStack(Material.IRON_SWORD)));
        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getEntity()).thenReturn(deadGuard);
        when(event.getDrops()).thenReturn(drops);

        recovery.onEntityDeath(event);

        assertTrue(drops.isEmpty(),
                "Guard gear is persisted and restored; it must not be duplicated as a death drop.");
    }

    @Test
    void preservesDropsWhenStaleGuardEntityDiesAfterItsReplacementIsBound() {
        UUID currentEntityId = UUID.randomUUID();
        UUID staleEntityId = UUID.randomUUID();
        NpcRecord guard = recordAt(new Location(world, 2, 65, 2))
                .withEntityBinding(currentEntityId, NpcSpawnLocation.from(
                        new Location(world, 2, 65, 2)));
        registry.put(guard);

        LivingEntity staleGuard = mock(LivingEntity.class);
        when(staleGuard.getUniqueId()).thenReturn(staleEntityId);
        when(tagger.read(staleGuard)).thenReturn(Optional.of(guard.id()));
        List<ItemStack> drops = new java.util.ArrayList<>(
                List.of(new ItemStack(Material.IRON_SWORD)));
        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getEntity()).thenReturn(staleGuard);
        when(event.getDrops()).thenReturn(drops);

        recovery.onEntityDeath(event);

        assertEquals(1, drops.size(),
                "A stale entity must not have its legitimate drops cleared.");
        verify(deletions, never()).findPending();
    }

    @Test
    void leavesVanillaDropsUntouchedWhenDeathChunkTicketCannotBeAcquired() {
        world.loadChunk(0, 0);
        NpcRecord guard = recordAt(new Location(world, 6.5, 70, 6.5));
        LivingEntity deadGuard = trackedGuard(guard);
        EntityDeathEvent event = deathEvent(deadGuard);
        when(chunkTicketAccess.add(any(org.bukkit.Chunk.class), eq(plugin)))
                .thenThrow(new IllegalStateException("ticket unavailable"));

        recovery.onEntityDeath(event);

        assertEquals(1, event.getDrops().size(),
                "If the death chunk cannot be protected, vanilla drops must remain on the event.");
        assertEquals(Material.IRON_SWORD, event.getDrops().getFirst().getType());
        verify(chunkTicketAccess, never()).remove(any(org.bukkit.Chunk.class), eq(plugin));
        verify(deletions, never()).findPending();
    }

    @Test
    void doesNotRemovePreExistingPluginChunkTicketAfterSuccessfulSnapshot() {
        world.loadChunk(0, 0);
        NpcRecord guard = recordAt(new Location(world, 6.5, 70, 6.5));
        registry.put(guard);
        when(chunkTicketAccess.add(any(org.bukkit.Chunk.class), eq(plugin))).thenReturn(false);
        when(deletions.findPending())
                .thenReturn(CompletableFuture.completedFuture(List.of(guard.id())));
        LivingEntity deadGuard = trackedGuard(guard);
        EntityDeathEvent event = deathEvent(deadGuard);

        recovery.onEntityDeath(event);
        server.getScheduler().performTicks(4);

        assertTrue(event.getDrops().isEmpty(),
                "The already-existing plugin ticket protects the chunk while the snapshot completes.");
        verify(chunkTicketAccess, times(1)).add(any(org.bukkit.Chunk.class), eq(plugin));
        verify(chunkTicketAccess, never()).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void restoresDeathDropsWhenDeletionBecomesPendingAfterEquipmentSnapshot() {
        world.loadChunk(0, 0);
        NpcRecord guard = recordAt(new Location(world, 6.5, 70, 6.5));
        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));
        when(deletions.findPending())
                .thenReturn(CompletableFuture.completedFuture(List.of(guard.id())));

        LivingEntity deadGuard = trackedGuard(guard);
        EntityDeathEvent event = deathEvent(deadGuard);
        recovery.onEntityDeath(event);
        assertTrue(event.getDrops().isEmpty());
        server.getScheduler().performTicks(5);

        assertTrue(world.getEntities().stream()
                        .filter(org.bukkit.entity.Item.class::isInstance)
                        .map(org.bukkit.entity.Item.class::cast)
                        .anyMatch(item -> item.getItemStack().getType() == Material.IRON_SWORD),
                "If deletion takes precedence over respawn, the original death drops must be restored.");
        verifyNoInteractions(provider);
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void restoresDeathDropsWhenDeletionStateCheckFailsAfterEquipmentSnapshot() {
        world.loadChunk(0, 0);
        NpcRecord guard = recordAt(new Location(world, 6.5, 70, 6.5));
        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));
        when(deletions.findPending()).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("simulated deletion-state read failure")));

        LivingEntity deadGuard = trackedGuard(guard);
        EntityDeathEvent event = deathEvent(deadGuard);
        recovery.onEntityDeath(event);
        assertTrue(event.getDrops().isEmpty());
        server.getScheduler().performTicks(5);

        assertTrue(world.getEntities().stream()
                        .filter(org.bukkit.entity.Item.class::isInstance)
                        .map(org.bukkit.entity.Item.class::cast)
                        .anyMatch(item -> item.getItemStack().getType() == Material.IRON_SWORD),
                "If deletion state cannot be checked, original death drops must be restored.");
        verifyNoInteractions(provider);
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void restoresDeathDropsWhenReplacementSpawnFailsAfterEquipmentSnapshot() {
        world.loadChunk(0, 0);
        NpcRecord guard = recordAt(new Location(world, 6.5, 70, 6.5));
        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));
        when(provider.spawn(any(NpcRecord.class), any(Location.class)))
                .thenThrow(new IllegalStateException("simulated replacement spawn failure"));

        LivingEntity deadGuard = trackedGuard(guard);
        EntityDeathEvent event = deathEvent(deadGuard);
        recovery.onEntityDeath(event);
        assertTrue(event.getDrops().isEmpty());
        server.getScheduler().performTicks(6);

        assertTrue(world.getEntities().stream()
                        .filter(org.bukkit.entity.Item.class::isInstance)
                        .map(org.bukkit.entity.Item.class::cast)
                        .anyMatch(item -> item.getItemStack().getType() == Material.IRON_SWORD),
                "If the replacement guard cannot spawn, the original death drops must be restored.");
        verify(provider).spawn(any(NpcRecord.class), any(Location.class));
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void restoresDeathDropsWhenEquipmentSnapshotThrowsSynchronously() {
        world.loadChunk(0, 0);
        NpcRecord guard = recordAt(new Location(world, 6.5, 70, 6.5));
        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));

        LivingEntity deadGuard = trackedGuard(guard);
        when(deadGuard.getEquipment().getItemInMainHand())
                .thenThrow(new IllegalStateException("simulated equipment serialization failure"));
        EntityDeathEvent event = deathEvent(deadGuard);

        recovery.onEntityDeath(event);
        assertTrue(event.getDrops().isEmpty(),
                "Drops are held until the synchronous snapshot failure is handled.");
        server.getScheduler().performTicks(5);

        assertTrue(world.getEntities().stream()
                        .filter(org.bukkit.entity.Item.class::isInstance)
                        .map(org.bukkit.entity.Item.class::cast)
                        .filter(item -> item.getItemStack().getType() == Material.IRON_SWORD)
                        .count() == 1,
                "The original death drop must be restored exactly once.");
        verifyNoInteractions(equipmentRepository);
        verify(chunkTicketAccess, times(1)).add(any(org.bukkit.Chunk.class), eq(plugin));
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void keepsDeathDropsForShutdownFallbackWhenPaperRejectsRestorationTask() {
        world.loadChunk(0, 0);
        Location deathLocation = new Location(world, 6.5, 70, 6.5);
        NpcRecord guard = recordAt(deathLocation);
        LivingEntity deadGuard = trackedGuard(guard);

        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class)))
                .thenReturn(CompletableFuture.failedFuture(
                        new IllegalStateException("simulated SQLite write failure")));
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));

        java.util.List<java.util.logging.LogRecord> logRecords = new java.util.ArrayList<>();
        java.util.logging.Handler logHandler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                logRecords.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        plugin.getLogger().addHandler(logHandler);

        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        doThrow(new IllegalStateException("simulated scheduler rejection"))
                .when(scheduler).runTask(eq(plugin), any(Runnable.class));
        EntityDeathEvent event = deathEvent(deadGuard);

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class, CALLS_REAL_METHODS)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);

            recovery.onEntityDeath(event);

            verify(scheduler).runTask(eq(plugin), any(Runnable.class));
            assertTrue(event.getDrops().isEmpty(),
                    "Drops stay captured while their restoration task is rejected.");
            verify(chunkTicketAccess, never()).remove(any(org.bukkit.Chunk.class), eq(plugin));
        } finally {
            plugin.getLogger().removeHandler(logHandler);
        }

        assertTrue(logRecords.stream().anyMatch(record ->
                        record.getMessage().contains("Could not schedule death-drop restoration")
                                && record.getMessage().contains("shutdown fallback")),
                "Scheduler rejection must be logged with the shutdown fallback explanation.");

        recovery.shutdown();

        assertTrue(world.getEntities().stream()
                        .filter(org.bukkit.entity.Item.class::isInstance)
                        .map(org.bukkit.entity.Item.class::cast)
                        .anyMatch(item -> item.getItemStack().getType() == Material.IRON_SWORD),
                "Shutdown must restore the captured original drops after scheduler rejection.");
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void restoresDeathDropsWhenGuardEquipmentSnapshotCannotBeSaved() {
        world.loadChunk(0, 0);
        UUID deadGuardId = UUID.randomUUID();
        Location deathLocation = new Location(world, 6.5, 70, 6.5);
        NpcRecord guard = recordAt(deathLocation).withEntityBinding(
                deadGuardId, NpcSpawnLocation.from(deathLocation));
        registry.put(guard);

        LivingEntity deadGuard = mock(LivingEntity.class);
        EntityEquipment equipment = mock(EntityEquipment.class);
        when(deadGuard.getUniqueId()).thenReturn(deadGuardId);
        when(deadGuard.getLocation()).thenReturn(deathLocation);
        when(deadGuard.getEquipment()).thenReturn(equipment);
        when(tagger.read(deadGuard)).thenReturn(Optional.of(guard.id()));

        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class)))
                .thenReturn(CompletableFuture.failedFuture(
                        new IllegalStateException("simulated SQLite write failure")));
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));

        List<ItemStack> drops = new java.util.ArrayList<>(
                List.of(new ItemStack(Material.IRON_SWORD)));
        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getEntity()).thenReturn(deadGuard);
        when(event.getDrops()).thenReturn(drops);

        recovery.onEntityDeath(event);
        assertTrue(drops.isEmpty(), "Drops are held until the equipment snapshot result is known.");
        server.getScheduler().performTicks(4);

        assertTrue(world.getEntities().stream()
                        .filter(org.bukkit.entity.Item.class::isInstance)
                        .map(org.bukkit.entity.Item.class::cast)
                        .anyMatch(item -> item.getItemStack().getType() == Material.IRON_SWORD),
                "The original death drops must be restored if the durable equipment save fails.");
        verifyNoInteractions(provider);
    }

    @Test
    void releasesDeathChunkTicketAfterSuccessfulEquipmentSnapshot() {
        world.loadChunk(0, 0);
        UUID deadGuardId = UUID.randomUUID();
        Location deathLocation = new Location(world, 6.5, 70, 6.5);
        NpcRecord guard = recordAt(deathLocation).withEntityBinding(
                deadGuardId, NpcSpawnLocation.from(deathLocation));
        registry.put(guard);

        LivingEntity deadGuard = mock(LivingEntity.class);
        EntityEquipment equipment = mock(EntityEquipment.class);
        when(deadGuard.getUniqueId()).thenReturn(deadGuardId);
        when(deadGuard.getLocation()).thenReturn(deathLocation);
        when(deadGuard.getEquipment()).thenReturn(equipment);
        when(tagger.read(deadGuard)).thenReturn(Optional.of(guard.id()));

        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class)))
                .thenReturn(CompletableFuture.completedFuture(null));
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));

        List<ItemStack> drops = new java.util.ArrayList<>(List.of(new ItemStack(Material.IRON_SWORD)));
        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getEntity()).thenReturn(deadGuard);
        when(event.getDrops()).thenReturn(drops);

        recovery.onEntityDeath(event);
        server.getScheduler().performTicks(4);

        assertTrue(drops.isEmpty());
        verify(chunkTicketAccess, times(1)).add(any(org.bukkit.Chunk.class), eq(plugin));
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void keepsSharedDeathChunkTicketUntilEverySnapshotCompletes() {
        world.loadChunk(0, 0);
        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        CompletableFuture<Void> firstSave = new CompletableFuture<>();
        CompletableFuture<Void> secondSave = new CompletableFuture<>();
        NpcRecord firstRecord = recordAt(new Location(world, 4.5, 70, 4.5));
        NpcRecord secondRecord = recordAt(new Location(world, 9.5, 70, 9.5));
        when(equipmentRepository.save(eq(firstRecord.id()), any(byte[].class))).thenReturn(firstSave);
        when(equipmentRepository.save(eq(secondRecord.id()), any(byte[].class))).thenReturn(secondSave);
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));

        LivingEntity firstGuard = trackedGuard(firstRecord);
        LivingEntity secondGuard = trackedGuard(secondRecord);
        EntityDeathEvent firstEvent = deathEvent(firstGuard);
        EntityDeathEvent secondEvent = deathEvent(secondGuard);

        recovery.onEntityDeath(firstEvent);
        recovery.onEntityDeath(secondEvent);
        assertTrue(firstEvent.getDrops().isEmpty());
        assertTrue(secondEvent.getDrops().isEmpty());
        verify(chunkTicketAccess, times(1)).add(any(org.bukkit.Chunk.class), eq(plugin));

        firstSave.complete(null);
        server.getScheduler().performTicks(3);
        verify(chunkTicketAccess, never()).remove(any(org.bukkit.Chunk.class), eq(plugin));

        secondSave.complete(null);
        server.getScheduler().performTicks(4);
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void releasesDeathChunkTicketAfterSnapshotFailureAndRestoresDrops() {
        world.loadChunk(0, 0);
        UUID deadGuardId = UUID.randomUUID();
        Location deathLocation = new Location(world, 6.5, 70, 6.5);
        NpcRecord guard = recordAt(deathLocation).withEntityBinding(
                deadGuardId, NpcSpawnLocation.from(deathLocation));
        registry.put(guard);
        LivingEntity deadGuard = mock(LivingEntity.class);
        EntityEquipment equipment = mock(EntityEquipment.class);
        when(deadGuard.getUniqueId()).thenReturn(deadGuardId);
        when(deadGuard.getLocation()).thenReturn(deathLocation);
        when(deadGuard.getEquipment()).thenReturn(equipment);
        when(tagger.read(deadGuard)).thenReturn(Optional.of(guard.id()));
        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("write failed")));
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));
        List<ItemStack> drops = new java.util.ArrayList<>(List.of(new ItemStack(Material.IRON_SWORD)));
        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getEntity()).thenReturn(deadGuard);
        when(event.getDrops()).thenReturn(drops);

        recovery.onEntityDeath(event);
        server.getScheduler().performTicks(4);

        assertTrue(drops.isEmpty());
        assertTrue(world.getEntities().stream()
                .filter(org.bukkit.entity.Item.class::isInstance)
                .map(org.bukkit.entity.Item.class::cast)
                .anyMatch(item -> item.getItemStack().getType() == Material.IRON_SWORD));
        verify(chunkTicketAccess, times(1)).add(any(org.bukkit.Chunk.class), eq(plugin));
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
    }

    @Test
    void restoresPendingGuardDeathDropsDuringShutdownWithoutWaitingForSnapshot() {
        world.loadChunk(0, 0);
        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        CompletableFuture<Void> pendingSave = new CompletableFuture<>();
        NpcRecord guard = recordAt(new Location(world, 6.5, 70, 6.5));
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class))).thenReturn(pendingSave);
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));

        LivingEntity deadGuard = trackedGuard(guard);
        EntityDeathEvent event = deathEvent(deadGuard);
        recovery.onEntityDeath(event);
        assertTrue(event.getDrops().isEmpty());

        recovery.shutdown();
        server.getScheduler().performTicks(2);

        long swordDrops = world.getEntities().stream()
                .filter(org.bukkit.entity.Item.class::isInstance)
                .map(org.bukkit.entity.Item.class::cast)
                .filter(item -> item.getItemStack().getType() == Material.IRON_SWORD)
                .count();
        assertEquals(1, swordDrops,
                "Pending original drops must be restored before the plugin shuts down.");
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));

        pendingSave.completeExceptionally(new IllegalStateException("late write failure"));
        server.getScheduler().performTicks(2);
        long swordDropsAfterLateFailure = world.getEntities().stream()
                .filter(org.bukkit.entity.Item.class::isInstance)
                .map(org.bukkit.entity.Item.class::cast)
                .filter(item -> item.getItemStack().getType() == Material.IRON_SWORD)
                .count();
        assertEquals(1, swordDropsAfterLateFailure,
                "A late async failure must not restore the same drops twice.");
    }

    @Test
    void doesNotStartRecoveryOrProcessChunkLoadsAfterShutdown() {
        recovery.shutdown();

        CompletableFuture<Void> rejected = recovery.recover();
        assertThrows(java.util.concurrent.CompletionException.class, rejected::join);

        recovery.onEntitiesLoad(world.getChunkAt(0, 0), List.of());

        verifyNoInteractions(provider);
        verify(deletions, never()).findPending();
    }

    @Test
    void doesNotRespawnGuardWhenSnapshotCompletesAfterShutdown() {
        world.loadChunk(0, 0);
        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        CompletableFuture<Void> pendingSave = new CompletableFuture<>();
        NpcRecord guard = recordAt(new Location(world, 6.5, 70, 6.5));
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class))).thenReturn(pendingSave);
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));

        LivingEntity deadGuard = trackedGuard(guard);
        EntityDeathEvent event = deathEvent(deadGuard);
        recovery.onEntityDeath(event);
        assertTrue(event.getDrops().isEmpty());

        recovery.shutdown();
        server.getScheduler().performTicks(2);
        pendingSave.complete(null);
        server.getScheduler().performTicks(4);

        verifyNoInteractions(provider);
        verify(chunkTicketAccess, times(1)).remove(any(org.bukkit.Chunk.class), eq(plugin));
        long swordDrops = world.getEntities().stream()
                .filter(org.bukkit.entity.Item.class::isInstance)
                .map(org.bukkit.entity.Item.class::cast)
                .filter(item -> item.getItemStack().getType() == Material.IRON_SWORD)
                .count();
        assertEquals(1, swordDrops,
                "A successful late snapshot must not respawn the guard or consume shutdown fallback drops.");
    }

    @Test
    void doesNotRespawnGuardWhenEquipmentSnapshotCannotBeSaved() {
        world.loadChunk(0, 0);
        UUID deadGuardId = UUID.randomUUID();
        Location savedLocation = new Location(world, 6.5, 70, 6.5);
        NpcRecord guard = recordAt(savedLocation).withEntityBinding(
                deadGuardId, NpcSpawnLocation.from(savedLocation));
        registry.put(guard);

        LivingEntity deadGuard = mock(LivingEntity.class);
        EntityEquipment equipment = mock(EntityEquipment.class);
        when(deadGuard.getUniqueId()).thenReturn(deadGuardId);
        when(deadGuard.getEquipment()).thenReturn(equipment);
        when(tagger.read(deadGuard)).thenReturn(Optional.of(guard.id()));

        GuardEquipmentRepository equipmentRepository = mock(GuardEquipmentRepository.class);
        when(equipmentRepository.save(eq(guard.id()), any(byte[].class)))
                .thenReturn(CompletableFuture.failedFuture(
                        new IllegalStateException("simulated SQLite write failure")));
        recovery.setGuardEquipmentPersistenceService(
                new GuardEquipmentPersistenceService(plugin, registry, entities, equipmentRepository));

        recovery.onEntityDeath(deadGuard);
        server.getScheduler().performTicks(3);

        verify(equipmentRepository).save(eq(guard.id()), any(byte[].class));
        verifyNoInteractions(provider);
        verify(deletions, never()).findPending();
    }

    @Test
    void restoresActiveNpcAfterItsBoundEntityDies() {
        world.loadChunk(0, 0);
        Location savedLocation = new Location(world, 6.5, 70, 6.5);
        Entity deadEntity = mock(Entity.class);
        UUID deadEntityId = UUID.randomUUID();
        when(deadEntity.getUniqueId()).thenReturn(deadEntityId);
        NpcRecord record = recordAt(savedLocation).withEntityBinding(
                deadEntityId, NpcSpawnLocation.from(savedLocation));
        registry.put(record);
        when(tagger.read(deadEntity)).thenReturn(Optional.of(record.id()));

        Entity restoredEntity = world.spawnEntity(
                savedLocation, org.bukkit.entity.EntityType.ZOMBIE);
        when(provider.spawn(eq(record), any(Location.class))).thenReturn(restoredEntity);

        recovery.onEntityDeath(deadEntity);
        server.getScheduler().performTicks(4);

        verify(provider).spawn(eq(record), argThat(location ->
                location.getWorld().getUID().equals(world.getUID())
                        && location.getX() == savedLocation.getX()
                        && location.getY() == savedLocation.getY()
                        && location.getZ() == savedLocation.getZ()));
        assertEquals(restoredEntity.getUniqueId(),
                registry.get(record.id()).orElseThrow().entityUuid());
        assertEquals(restoredEntity, entities.find(record.id()).orElseThrow());
    }

    @Test
    void doesNotRestoreActiveNpcWhenItsDeletionIsPendingAfterDeath() {
        Location savedLocation = new Location(world, 6.5, 70, 6.5);
        Entity deadEntity = mock(Entity.class);
        UUID deadEntityId = UUID.randomUUID();
        when(deadEntity.getUniqueId()).thenReturn(deadEntityId);
        NpcRecord record = recordAt(savedLocation).withEntityBinding(
                deadEntityId, NpcSpawnLocation.from(savedLocation));
        registry.put(record);
        when(tagger.read(deadEntity)).thenReturn(Optional.of(record.id()));
        when(deletions.findPending()).thenReturn(
                CompletableFuture.completedFuture(List.of(record.id())));

        recovery.onEntityDeath(deadEntity);
        server.getScheduler().performTicks(3);

        verifyNoInteractions(provider);
        verify(deletions, never()).complete(record.id());
    }

    @Test
    void ignoresDeathEventFromAnEntityThatIsNoLongerBoundToTheNpc() {
        Location savedLocation = new Location(world, 6.5, 70, 6.5);
        UUID currentEntityId = UUID.randomUUID();
        UUID staleEntityId = UUID.randomUUID();
        NpcRecord record = recordAt(savedLocation).withEntityBinding(
                currentEntityId, NpcSpawnLocation.from(savedLocation));
        registry.put(record);

        Entity staleEntity = mock(Entity.class);
        when(staleEntity.getUniqueId()).thenReturn(staleEntityId);
        when(tagger.read(staleEntity)).thenReturn(Optional.of(record.id()));

        recovery.onEntityDeath(staleEntity);

        verify(deletions, never()).findPending();
        verifyNoInteractions(provider);
        assertEquals(currentEntityId, registry.get(record.id()).orElseThrow().entityUuid());
    }

    @Test
    void restoresNpcOnlyOnceWhenDeathEventIsDeliveredMoreThanOnce() {
        world.loadChunk(0, 0);
        Location savedLocation = new Location(world, 6.5, 70, 6.5);
        UUID deadEntityId = UUID.randomUUID();
        NpcRecord record = recordAt(savedLocation).withEntityBinding(
                deadEntityId, NpcSpawnLocation.from(savedLocation));
        registry.put(record);

        Entity deadEntity = mock(Entity.class);
        when(deadEntity.getUniqueId()).thenReturn(deadEntityId);
        when(tagger.read(deadEntity)).thenReturn(Optional.of(record.id()));

        Entity restoredEntity = mock(Entity.class);
        when(restoredEntity.getUniqueId()).thenReturn(UUID.randomUUID());
        when(restoredEntity.isValid()).thenReturn(true);
        when(provider.spawn(eq(record), any(Location.class))).thenReturn(restoredEntity);

        recovery.onEntityDeath(deadEntity);
        recovery.onEntityDeath(deadEntity);
        server.getScheduler().performTicks(4);

        verify(deletions, times(1)).findPending();
        verify(provider, times(1)).spawn(eq(record), any(Location.class));
        assertEquals(restoredEntity.getUniqueId(),
                registry.get(record.id()).orElseThrow().entityUuid());
    }

    private LivingEntity trackedGuard(NpcRecord guard) {
        UUID entityId = UUID.randomUUID();
        NpcRecord bound = guard.withEntityBinding(entityId,
                NpcSpawnLocation.from(guard.spawnLocation().resolve()));
        registry.put(bound);
        LivingEntity entity = mock(LivingEntity.class);
        when(entity.getUniqueId()).thenReturn(entityId);
        when(entity.getLocation()).thenReturn(guard.spawnLocation().resolve());
        when(entity.getEquipment()).thenReturn(mock(EntityEquipment.class));
        when(tagger.read(entity)).thenReturn(Optional.of(bound.id()));
        return entity;
    }

    private EntityDeathEvent deathEvent(LivingEntity entity) {
        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getEntity()).thenReturn(entity);
        when(event.getDrops()).thenReturn(new java.util.ArrayList<>(
                List.of(new ItemStack(Material.IRON_SWORD))));
        return event;
    }

    private Entity createTrackedEntity() {
        world.loadChunk(0, 0);
        return world.spawnEntity(new Location(world, 2, 65, 2), EntityType.ZOMBIE);
    }

    private NpcRecord recordFor(Entity entity) {
        return NpcRecord.create(
                        NpcType.GUARD, "Recovery sentinel", null, null, null, null)
                .withEntityBinding(entity.getUniqueId(),
                        NpcSpawnLocation.from(entity.getLocation()));
    }

    private NpcRecord recordAt(Location location) {
        return NpcRecord.create(NpcType.GUARD, "Recovery sentinel",
                null, null, null, null, NpcSpawnLocation.from(location))
                .withState(NpcState.ACTIVE);
    }
}
