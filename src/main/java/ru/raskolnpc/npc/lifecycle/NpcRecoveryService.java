package ru.raskolnpc.npc.lifecycle;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.plugin.Plugin;
import ru.raskolnpc.npc.entity.NpcEntityManager;
import ru.raskolnpc.npc.model.NpcType;
import ru.raskolnpc.guard.GuardEquipmentPersistenceService;
import ru.raskolnpc.npc.model.NpcId;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.model.NpcState;
import ru.raskolnpc.npc.registry.NpcRegistry;
import ru.raskolnpc.storage.NpcDeletionRepository;

import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public final class NpcRecoveryService {
    private final Plugin plugin;
    private final NpcRegistry registry;
    private final NpcEntityManager entities;
    private final NpcDeletionRepository deletions;
    private final ChunkTicketAccess chunkTicketAccess;
    private final Set<NpcId> deathRecoveries = ConcurrentHashMap.newKeySet();
    // Plugin chunk tickets keep the death location available until a failed
    // equipment snapshot can safely restore the vanilla drops.
    private final Map<ChunkKey, DeathDropTicketState> deathDropTickets = new HashMap<>();
    private final Set<PendingDeathDrops> pendingDeathDrops = ConcurrentHashMap.newKeySet();
    private volatile boolean shuttingDown;
    private volatile boolean started;
    private GuardEquipmentPersistenceService guardEquipment;

    public NpcRecoveryService(Plugin plugin, NpcRegistry registry,
                              NpcEntityManager entities,
                              NpcDeletionRepository deletions) {
        this(plugin, registry, entities, deletions, new PaperChunkTicketAccess());
    }

    NpcRecoveryService(Plugin plugin, NpcRegistry registry,
                       NpcEntityManager entities, NpcDeletionRepository deletions,
                       ChunkTicketAccess chunkTicketAccess) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.deletions = Objects.requireNonNull(deletions, "deletions");
        this.chunkTicketAccess = Objects.requireNonNull(chunkTicketAccess, "chunkTicketAccess");
    }

    interface ChunkTicketAccess {
        boolean add(Chunk chunk, Plugin plugin);
        void remove(Chunk chunk, Plugin plugin);
    }

    private static final class PaperChunkTicketAccess implements ChunkTicketAccess {
        @Override
        public boolean add(Chunk chunk, Plugin plugin) {
            return chunk.addPluginChunkTicket(plugin);
        }

        @Override
        public void remove(Chunk chunk, Plugin plugin) {
            chunk.removePluginChunkTicket(plugin);
        }
    }

    public void setGuardEquipmentPersistenceService(GuardEquipmentPersistenceService service) {
        this.guardEquipment = Objects.requireNonNull(service, "service");
    }

    public CompletableFuture<Void> recover() {
        if (!Bukkit.isPrimaryThread() || shuttingDown) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("NPC recovery must start on the server thread."));
        }
        started = true;
        return deletions.findPending().thenCompose(ids -> runOnMainThread(() -> {
            if (shuttingDown) return CompletableFuture.completedFuture(null);
            Set<NpcId> pending = Set.copyOf(ids);
            List<Entity> loadedEntities = Bukkit.getWorlds().stream()
                    .flatMap(world -> world.getEntities().stream())
                    .toList();
            CompletableFuture<?>[] removals = processLoadedEntities(loadedEntities, pending);
            CompletableFuture<?>[] spawns = recoverLoadedSpawnChunks(pending);
            CompletableFuture<?>[] all = java.util.Arrays.copyOf(
                    removals, removals.length + spawns.length);
            System.arraycopy(spawns, 0, all, removals.length, spawns.length);
            return CompletableFuture.allOf(all);
        }));
    }

    public void onEntitiesLoad(Chunk chunk, List<Entity> loadedEntities) {
        if (!Bukkit.isPrimaryThread() || !started || !plugin.isEnabled() || shuttingDown) return;
        if (!hasChunkRecoveryCandidate(chunk, loadedEntities)) return;
        deletions.findPending().whenComplete((ids, error) -> {
            if (error != null) {
                plugin.getLogger().log(Level.SEVERE,
                        "Could not read pending NPC deletions for a loaded chunk.", error);
                return;
            }
            runOnMainThread(() -> {
                if (shuttingDown) return CompletableFuture.completedFuture(null);
                Set<NpcId> pending = Set.copyOf(ids);
                CompletableFuture<?>[] removals =
                        processLoadedEntities(loadedEntities, pending);
                CompletableFuture<?>[] spawns = recoverChunk(chunk, pending);
                CompletableFuture<?>[] all = java.util.Arrays.copyOf(
                        removals, removals.length + spawns.length);
                System.arraycopy(spawns, 0, all, removals.length, spawns.length);
                return CompletableFuture.allOf(all);
            }).whenComplete((ignored, recoveryError) -> {
                if (recoveryError != null && plugin.isEnabled()) {
                    plugin.getLogger().log(Level.SEVERE,
                            "Could not reconcile NPCs in a newly loaded chunk.", recoveryError);
                }
            });
        });
    }

    /**
     * Recovers an NPC after an unexpected entity death. A durable deletion request
     * always wins; only the exact currently-bound entity of an active record qualifies.
     * Guard equipment is restored from the durable snapshot, so only that entity's
     * vanilla death drops are cleared. Other and stale entities keep their drops.
     */
    public void onEntityDeath(EntityDeathEvent event) {
        Objects.requireNonNull(event, "event");
        Entity deadEntity = event.getEntity();
        NpcId id = entities.getNpcId(deadEntity).orElse(null);
        NpcRecord record = id == null ? null : registry.get(id).orElse(null);
        boolean recoverableGuard = record != null && record.type() == NpcType.GUARD
                && record.state() == NpcState.ACTIVE
                && deadEntity.getUniqueId().equals(record.entityUuid());
        if (recoverableGuard) {
            List<org.bukkit.inventory.ItemStack> fallbackDrops = event.getDrops().stream()
                    .map(org.bukkit.inventory.ItemStack::clone).toList();
            Location deathLocation = deadEntity.getLocation().clone();
            DeathDropTicket ticket = acquireDeathDropTicket(deathLocation);
            if (ticket == null) {
                // Fail open: preserve vanilla drops rather than risk deleting them.
                plugin.getLogger().severe(
                        "Could not hold the guard death chunk; leaving vanilla death drops untouched.");
                return;
            }
            PendingDeathDrops pendingDrops =
                    new PendingDeathDrops(deathLocation, fallbackDrops, ticket);
            pendingDeathDrops.add(pendingDrops);
            boolean accepted = onEntityDeath(deadEntity, pendingDrops::fail,
                    pendingDrops::fail, pendingDrops::succeed);
            if (accepted) {
                event.getDrops().clear();
            } else {
                pendingDrops.succeed();
            }
            return;
        }
        onEntityDeath(deadEntity);
    }

    public void onEntityDeath(Entity deadEntity) {
        onEntityDeath(deadEntity, () -> { });
    }

    private void onEntityDeath(Entity deadEntity, Runnable onSnapshotFailure) {
        onEntityDeath(deadEntity, onSnapshotFailure, () -> { }, () -> { });
    }

    private boolean onEntityDeath(Entity deadEntity, Runnable onSnapshotFailure,
                                  Runnable onRecoveryFailure, Runnable onRecoverySuccess) {
        if (!Bukkit.isPrimaryThread() || !plugin.isEnabled() || shuttingDown) return false;
        var taggedId = entities.getNpcId(deadEntity);
        if (taggedId.isEmpty()) return false;
        NpcId id = taggedId.get();
        entities.untrack(deadEntity);
        NpcRecord record = registry.get(id).orElse(null);
        if (record == null || record.state() != NpcState.ACTIVE
                || !deadEntity.getUniqueId().equals(record.entityUuid())
                || !deathRecoveries.add(id)) return false;

        CompletableFuture<Void> snapshot;
        try {
            snapshot = guardEquipment == null
                    ? CompletableFuture.completedFuture(null) : guardEquipment.save(deadEntity);
        } catch (RuntimeException saveError) {
            snapshot = CompletableFuture.failedFuture(saveError);
        }
        snapshot.whenComplete((ignored, saveError) -> {
            if (saveError != null) {
                deathRecoveries.remove(id);
                if (plugin.isEnabled()) {
                    plugin.getLogger().log(Level.SEVERE,
                            "Could not save guard equipment before entity recovery: " + id, saveError);
                    runOnMainThread(() -> {
                        onSnapshotFailure.run();
                        return CompletableFuture.completedFuture(null);
                    }).whenComplete((nothing, restoreError) -> {
                        if (restoreError != null) {
                            plugin.getLogger().log(Level.SEVERE,
                                    "Could not schedule death-drop restoration after equipment snapshot failure: "
                                            + id + ". Drops remain pending for the synchronous plugin shutdown fallback.",
                                    restoreError);
                        }
                    });
                }
                return;
            }
            if (!plugin.isEnabled() || shuttingDown) return;
            continueDeathRecovery(deadEntity, id, onRecoveryFailure, onRecoverySuccess);
        });
        return true;
    }

    private DeathDropTicket acquireDeathDropTicket(Location location) {
        if (!Bukkit.isPrimaryThread() || location == null || location.getWorld() == null) return null;
        Chunk chunk = location.getChunk();
        ChunkKey key = new ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        DeathDropTicketState existing = deathDropTickets.get(key);
        if (existing != null) {
            existing.references++;
            return new DeathDropTicket(existing);
        }
        try {
            boolean added = chunkTicketAccess.add(chunk, plugin);
            DeathDropTicketState state = new DeathDropTicketState(key, chunk, added);
            deathDropTickets.put(key, state);
            return new DeathDropTicket(state);
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE,
                    "Could not add a temporary plugin chunk ticket for guard death drops.", error);
            return null;
        }
    }

    private void releaseDeathDropTicket(DeathDropTicketState ticket) {
        if (!Bukkit.isPrimaryThread()) {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> releaseDeathDropTicket(ticket));
            } catch (RuntimeException error) {
                if (plugin.isEnabled()) plugin.getLogger().log(Level.WARNING,
                        "Could not schedule guard death chunk ticket release.", error);
            }
            return;
        }
        if (deathDropTickets.get(ticket.key) != ticket) return;
        ticket.references--;
        if (ticket.references > 0) return;
        deathDropTickets.remove(ticket.key);
        if (ticket.ownsTicket && plugin.isEnabled()) {
            try {
                chunkTicketAccess.remove(ticket.chunk, plugin);
            } catch (RuntimeException error) {
                plugin.getLogger().log(Level.WARNING,
                        "Could not remove temporary guard death chunk ticket.", error);
            }
        }
    }

    private record ChunkKey(UUID worldId, int x, int z) { }

    private static final class DeathDropTicketState {
        private final ChunkKey key;
        private final Chunk chunk;
        private final boolean ownsTicket;
        private int references = 1;

        private DeathDropTicketState(ChunkKey key, Chunk chunk, boolean ownsTicket) {
            this.key = key;
            this.chunk = chunk;
            this.ownsTicket = ownsTicket;
        }
    }

    private final class DeathDropTicket {
        private final DeathDropTicketState state;
        private final AtomicBoolean released = new AtomicBoolean();

        private DeathDropTicket(DeathDropTicketState state) {
            this.state = state;
        }

        private void release() {
            if (released.compareAndSet(false, true)) {
                releaseDeathDropTicket(state);
            }
        }
    }

    /**
     * Resolves any death-drop fallback still waiting on an asynchronous equipment save.
     * During shutdown no replacement guard will be spawned, so original drops must be
     * restored instead of being silently discarded.
     */
    public void shutdown() {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("NPC recovery shutdown must run on the server thread.");
        }
        shuttingDown = true;
        for (PendingDeathDrops pending : List.copyOf(pendingDeathDrops)) {
            pending.fail();
        }
    }

    private final class PendingDeathDrops {
        private final Location location;
        private final List<org.bukkit.inventory.ItemStack> drops;
        private final DeathDropTicket ticket;
        private final AtomicBoolean resolved = new AtomicBoolean();

        private PendingDeathDrops(Location location,
                                  List<org.bukkit.inventory.ItemStack> drops,
                                  DeathDropTicket ticket) {
            this.location = location.clone();
            this.drops = drops.stream().map(org.bukkit.inventory.ItemStack::clone).toList();
            this.ticket = ticket;
        }

        private void fail() {
            if (!resolved.compareAndSet(false, true)) return;
            pendingDeathDrops.remove(this);
            try {
                restoreDeathDrops(location, drops);
            } finally {
                ticket.release();
            }
        }

        private void succeed() {
            if (!resolved.compareAndSet(false, true)) return;
            pendingDeathDrops.remove(this);
            ticket.release();
        }
    }

    private void restoreDeathDrops(Location location, List<org.bukkit.inventory.ItemStack> drops) {
        if (location == null || location.getWorld() == null) return;
        var world = location.getWorld();
        if (!world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            plugin.getLogger().severe(
                    "Guard death chunk unexpectedly unloaded despite its temporary plugin ticket; drops were not restored.");
            return;
        }
        for (org.bukkit.inventory.ItemStack drop : drops) {
            if (drop != null && !drop.getType().isAir() && drop.getAmount() > 0) {
                world.dropItemNaturally(location, drop);
            }
        }
    }
    private void continueDeathRecovery(Entity deadEntity, NpcId id,
                                       Runnable onRecoveryFailure, Runnable onRecoverySuccess) {
        deletions.findPending().whenComplete((pendingIds, error) -> {
            if (error != null) {
                deathRecoveries.remove(id);
                if (plugin.isEnabled()) {
                    plugin.getLogger().log(Level.SEVERE,
                            "Could not check deletion state after NPC death: " + id, error);
                    runOnMainThread(() -> {
                        onRecoveryFailure.run();
                        return CompletableFuture.completedFuture(null);
                    }).whenComplete((nothing, restoreError) -> {
                        if (restoreError != null) {
                            plugin.getLogger().log(Level.SEVERE,
                                    "Could not schedule death-drop fallback after deletion-state lookup failed: "
                                            + id + ". Drops remain pending for plugin shutdown.",
                                    restoreError);
                        }
                    });
                }
                return;
            }
            runOnMainThread(() -> {
                if (!plugin.isEnabled() || shuttingDown) {
                    onRecoveryFailure.run();
                    return CompletableFuture.completedFuture(null);
                }
                NpcRecord current = registry.get(id).orElse(null);
                if (pendingIds.contains(id) || current == null
                        || current.state() != NpcState.ACTIVE
                        || !deadEntity.getUniqueId().equals(current.entityUuid())) {
                    onRecoveryFailure.run();
                    return CompletableFuture.completedFuture(null);
                }
                Location location = current.spawnLocation() == null
                        ? null : current.spawnLocation().resolve();
                if (location == null || location.getWorld() == null
                        || !location.getWorld().isChunkLoaded(
                                location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
                    onRecoveryFailure.run();
                    return CompletableFuture.completedFuture(null);
                }
                return spawnAndRestoreEquipment(current, location).thenCompose(restored ->
                        runOnMainThread(() -> {
                            if (!plugin.isEnabled() || shuttingDown) {
                                onRecoveryFailure.run();
                            } else {
                                onRecoverySuccess.run();
                            }
                            return CompletableFuture.completedFuture(null);
                        }));
            }).whenComplete((ignored, recoveryError) -> {
                deathRecoveries.remove(id);
                if (recoveryError != null) {
                    if (plugin.isEnabled()) {
                        plugin.getLogger().log(Level.SEVERE,
                                "Could not restore NPC after entity death: " + id, recoveryError);
                        runOnMainThread(() -> {
                            onRecoveryFailure.run();
                            return CompletableFuture.completedFuture(null);
                        }).whenComplete((nothing, restoreError) -> {
                            if (restoreError != null) {
                                plugin.getLogger().log(Level.SEVERE,
                                        "Could not schedule death-drop fallback after guard recovery failed: "
                                                + id + ". Drops remain pending for plugin shutdown.",
                                        restoreError);
                            }
                        });
                    }
                }
            });
        });
    }

    public void onEntitiesUnload(List<Entity> unloadingEntities) {
        if (!Bukkit.isPrimaryThread()) return;
        unloadingEntities.forEach(entities::untrack);
    }

    private CompletableFuture<?>[] processLoadedEntities(
            List<Entity> loaded, Set<NpcId> pending) {
        return loaded.stream()
                .filter(Entity::isValid)
                .map(entity -> {
                    var taggedId = entities.getNpcId(entity);
                    if (taggedId.isEmpty()) return CompletableFuture.completedFuture(null);
                    NpcId id = taggedId.get();
                    if (!pending.contains(id)) {
                        var record = registry.get(id).orElse(null);
                        if (record == null || record.state() != NpcState.ACTIVE
                                || (record.entityUuid() != null
                                && !record.entityUuid().equals(entity.getUniqueId()))) {
                            entities.removeEntity(entity);
                            return CompletableFuture.completedFuture(null);
                        }
                        entities.trackLoaded(entity);
                        return CompletableFuture.completedFuture(null);
                    }
                    entities.removeEntity(entity);
                    return deletions.complete(id);
                })
                .toArray(CompletableFuture[]::new);
    }

    private boolean hasChunkRecoveryCandidate(Chunk chunk, List<Entity> loadedEntities) {
        boolean hasTaggedEntity = loadedEntities.stream()
                .filter(Entity::isValid)
                .anyMatch(entity -> entities.getNpcId(entity).isPresent());
        if (hasTaggedEntity) return true;
        return registry.all().stream().anyMatch(record -> isSpawnedInChunk(record, chunk));
    }

    private CompletableFuture<?>[] recoverLoadedSpawnChunks(Set<NpcId> pending) {
        return registry.all().stream()
                .map(record -> recoverRecordIfChunkLoaded(record, null, pending))
                .toArray(CompletableFuture[]::new);
    }

    private CompletableFuture<?>[] recoverChunk(Chunk chunk, Set<NpcId> pending) {
        return registry.all().stream()
                .map(record -> recoverRecordIfChunkLoaded(record, chunk, pending))
                .toArray(CompletableFuture[]::new);
    }

    private CompletableFuture<?> recoverRecordIfChunkLoaded(
            NpcRecord record, Chunk onlyChunk, Set<NpcId> pending) {
        if (shuttingDown || pending.contains(record.id()) || record.state() != NpcState.ACTIVE
                || deathRecoveries.contains(record.id())
                || !isSpawnedInChunk(record, onlyChunk)) {
            return CompletableFuture.completedFuture(null);
        }
        Location location = record.spawnLocation().resolve();
        if (location == null || location.getWorld() == null) {
            return CompletableFuture.completedFuture(null);
        }
        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        if (!location.getWorld().isChunkLoaded(chunkX, chunkZ)
                || entities.find(record.id()).isPresent()) {
            return CompletableFuture.completedFuture(null);
        }

        return spawnAndRestoreEquipment(record, location).whenComplete((restored, error) -> {
            if (error != null && plugin.isEnabled()) {
                plugin.getLogger().log(Level.SEVERE,
                        "Could not restore NPC " + record.id() + ".", error);
            }
        });
    }

    private CompletableFuture<NpcRecord> spawnAndRestoreEquipment(NpcRecord record, Location location) {
        return entities.spawnAsync(record, location).thenCompose(restored -> {
            if (guardEquipment == null || record.type() != NpcType.GUARD) {
                return CompletableFuture.completedFuture(restored);
            }
            Entity spawned = entities.find(record.id()).orElse(null);
            if (spawned == null) return CompletableFuture.failedFuture(
                    new IllegalStateException("Recovered guard entity is not tracked: " + record.id()));
            return guardEquipment.restore(record.id(), spawned).handle((ignored, restoreError) ->
                    restoreError).thenCompose(restoreError -> {
                if (restoreError == null) return CompletableFuture.completedFuture(restored);
                // Never leave a newly spawned guard active with default/empty gear when
                // its durable equipment snapshot could not be applied.
                return runOnMainThread(() -> {
                    if (spawned.isValid()) entities.removeEntity(spawned);
                    return CompletableFuture.completedFuture(null);
                }).thenCompose(ignored -> CompletableFuture.failedFuture(restoreError));
            });
        });
    }

    private boolean isSpawnedInChunk(NpcRecord record, Chunk chunk) {
        if (record.spawnLocation() == null) return false;
        Location location = record.spawnLocation().resolve();
        if (location == null || location.getWorld() == null) return false;
        if (chunk == null) return true;
        return chunk.getWorld().getUID().equals(location.getWorld().getUID())
                && chunk.getX() == (location.getBlockX() >> 4)
                && chunk.getZ() == (location.getBlockZ() >> 4);
    }

    private <T> CompletableFuture<T> runOnMainThread(
            java.util.concurrent.Callable<CompletableFuture<T>> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        if (!plugin.isEnabled()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Plugin is disabled."));
        }
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    action.call().whenComplete((value, error) -> {
                        if (error != null) result.completeExceptionally(error);
                        else result.complete(value);
                    });
                } catch (Exception exception) {
                    result.completeExceptionally(exception);
                }
            });
        } catch (RuntimeException exception) {
            result.completeExceptionally(exception);
        }
        return result;
    }
}
