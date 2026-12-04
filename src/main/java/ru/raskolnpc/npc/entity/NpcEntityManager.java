package ru.raskolnpc.npc.entity;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import ru.raskolnpc.npc.model.NpcId;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.registry.NpcRegistry;
import ru.raskolnpc.storage.NpcRepository;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public final class NpcEntityManager {
    private final Plugin plugin;
    private final NpcEntityProvider provider;
    private final NpcEntityTagger tagger;
    private final NpcRepository repository;
    private final NpcRegistry registry;
    private final Map<NpcId, UUID> liveEntities = new ConcurrentHashMap<>();
    private final Map<NpcId, PendingEntityBinding> pendingEntityBindings =
            new ConcurrentHashMap<>();
    private final Map<NpcId, CompletableFuture<Boolean>> pendingEntityBindingWrites =
            new ConcurrentHashMap<>();
    private final Map<NpcId, CompletableFuture<Void>> locationWriteTails =
            new ConcurrentHashMap<>();

    private record PendingEntityBinding(UUID entityUuid, NpcSpawnLocation location) {}

    public NpcEntityManager(Plugin plugin, NpcEntityProvider provider,
                            NpcEntityTagger tagger, NpcRepository repository,
                            NpcRegistry registry) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.provider = Objects.requireNonNull(provider, "provider");
        this.tagger = Objects.requireNonNull(tagger, "tagger");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * Spawns on the server thread and completes only after the entity binding
     * has been persisted. The returned record is safe to use as an operation result.
     */
    public CompletableFuture<NpcRecord> spawnAsync(NpcRecord record, Location location) {
        requireMainThread();
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(location, "location");
        if (liveEntities.containsKey(record.id())) {
            return CompletableFuture.failedFuture(
                    new NpcEntityException("NPC already has a live entity: " + record.id()));
        }

        final Entity entity;
        final NpcRecord boundRecord;
        try {
            entity = provider.spawn(record, location.clone());
            boundRecord = record.withEntityBinding(
                    entity.getUniqueId(), NpcSpawnLocation.from(location));
            liveEntities.put(record.id(), entity.getUniqueId());
            pendingEntityBindings.put(record.id(), new PendingEntityBinding(
                    entity.getUniqueId(), boundRecord.spawnLocation()));
        } catch (RuntimeException exception) {
            return CompletableFuture.failedFuture(exception);
        }

        CompletableFuture<NpcRecord> result = new CompletableFuture<>();
        CompletableFuture<Boolean> bindingWrite = repository.update(boundRecord);
        pendingEntityBindingWrites.put(record.id(), bindingWrite);
        bindingWrite.whenComplete((updated, error) -> {
            if (!plugin.isEnabled()) {
                result.completeExceptionally(new IllegalStateException(
                        "Plugin was disabled before NPC entity binding completed."));
                return;
            }
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null || !Boolean.TRUE.equals(updated)) {
                        entity.remove();
                        liveEntities.remove(record.id(), entity.getUniqueId());
                        clearPendingBinding(record.id(), entity.getUniqueId());
                        String detail = error == null
                                ? "Repository did not update the NPC record."
                                : error.getMessage();
                        result.completeExceptionally(new NpcEntityException(
                                "Could not persist entity binding for NPC "
                                        + record.id() + ": " + detail));
                        return;
                    }
                    if (!isSpawnedEntityAvailable(entity)) {
                        failMissingSpawn(record.id(), entity,
                                "The entity disappeared before its binding was finalized.", result);
                        return;
                    }
                    completePendingBinding(record.id(), entity.getUniqueId(), boundRecord)
                            .whenComplete((completed, persistError) -> {
                                if (persistError != null) {
                                    result.completeExceptionally(new NpcEntityException(
                                            "Could not persist the latest location for NPC "
                                                    + record.id() + ": " + persistError.getMessage()));
                                    return;
                                }
                                try {
                                    Bukkit.getScheduler().runTask(plugin, () -> {
                                        if (!isSpawnedEntityAvailable(entity)) {
                                            failMissingSpawn(record.id(), entity,
                                                    "The entity disappeared while its location was persisted.",
                                                    result);
                                        } else {
                                            result.complete(completed);
                                        }
                                    });
                                } catch (RuntimeException schedulingError) {
                                    result.completeExceptionally(new NpcEntityException(
                                            "Could not verify spawned entity for NPC " + record.id()
                                                    + ": " + schedulingError.getMessage()));
                                }
                            });
                });
            } catch (RuntimeException schedulingError) {
                plugin.getLogger().log(java.util.logging.Level.SEVERE,
                        "Could not schedule entity binding completion for NPC " + record.id()
                                + ". The spawned entity will remain tracked for shutdown cleanup.",
                        schedulingError);
                result.completeExceptionally(new NpcEntityException(
                        "Could not schedule entity binding completion for NPC " + record.id()
                                + ": " + schedulingError.getMessage()));
            }
        });
        return result;
    }

    /** Compatibility wrapper for internal callers that only need immediate spawning. */
    public Entity spawn(NpcRecord record, Location location) {
        requireMainThread();
        if (liveEntities.containsKey(record.id())) {
            throw new NpcEntityException("NPC already has a live entity: " + record.id());
        }
        Entity entity = provider.spawn(record, location.clone());
        NpcRecord boundRecord = record.withEntityBinding(
                entity.getUniqueId(), NpcSpawnLocation.from(location));
        liveEntities.put(record.id(), entity.getUniqueId());
        pendingEntityBindings.put(record.id(), new PendingEntityBinding(
                entity.getUniqueId(), boundRecord.spawnLocation()));
        CompletableFuture<Boolean> bindingWrite = repository.update(boundRecord);
        pendingEntityBindingWrites.put(record.id(), bindingWrite);
        bindingWrite.whenComplete((updated, error) -> {
            if (!plugin.isEnabled()) return;
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (error != null || !Boolean.TRUE.equals(updated)) {
                        entity.remove();
                        liveEntities.remove(record.id(), entity.getUniqueId());
                        clearPendingBinding(record.id(), entity.getUniqueId());
                        plugin.getLogger().severe("Could not persist entity binding for NPC "
                                + record.id() + (error == null ? "" : ": " + error.getMessage()));
                        return;
                    }
                    completePendingBinding(record.id(), entity.getUniqueId(), boundRecord)
                            .whenComplete((completed, persistError) -> {
                                if (persistError != null && plugin.isEnabled()) {
                                    plugin.getLogger().warning(
                                            "Could not persist the latest location for NPC " + record.id()
                                                    + ": " + persistError.getMessage());
                                }
                            });
                });
            } catch (RuntimeException schedulingError) {
                plugin.getLogger().log(java.util.logging.Level.SEVERE,
                        "Could not schedule entity binding completion for NPC " + record.id()
                                + ". The entity remains tracked for shutdown cleanup.",
                        schedulingError);
            }
        });
        return entity;
    }

    public Optional<Entity> find(NpcId id) {
        requireMainThread();
        UUID entityId = liveEntities.get(id);
        if (entityId == null) return Optional.empty();
        for (var world : Bukkit.getWorlds()) {
            Entity entity = world.getEntity(entityId);
            if (entity != null && entity.isValid()) return Optional.of(entity);
        }
        liveEntities.remove(id);
        return Optional.empty();
    }

    public boolean remove(NpcId id) {
        requireMainThread();
        Optional<Entity> entity = find(id);
        if (entity.isEmpty()) {
            UUID persistedEntityId = registry.get(id)
                    .map(NpcRecord::entityUuid)
                    .orElse(null);
            if (persistedEntityId != null) {
                entity = findLoadedEntity(persistedEntityId)
                        .filter(candidate -> tagger.read(candidate)
                                .filter(id::equals).isPresent());
            }
        }
        // Last-resort reconciliation for legacy records or stale entity UUIDs.
        if (entity.isEmpty()) {
            for (var world : Bukkit.getWorlds()) {
                for (Entity candidate : world.getEntities()) {
                    if (tagger.read(candidate).filter(id::equals).isPresent()) {
                        entity = Optional.of(candidate);
                        break;
                    }
                }
                if (entity.isPresent()) break;
            }
        }
        entity.ifPresent(this::removeEntity);
        liveEntities.remove(id);
        return entity.isPresent();
    }

    private Optional<Entity> findLoadedEntity(UUID entityId) {
        for (var world : Bukkit.getWorlds()) {
            Entity entity = world.getEntity(entityId);
            if (entity != null && entity.isValid()) return Optional.of(entity);
        }
        return Optional.empty();
    }

    public Optional<NpcId> getNpcId(Entity entity) {
        return tagger.read(entity);
    }

    /**
     * Records why a tagged NPC entity left the server. Paper fires this
     * monitoring event for plugin removals, despawns, deaths and unloads;
     * keeping it diagnostic-only avoids interfering with other plugins.
     */
    public void reportEntityRemoval(Entity entity,
                                    org.bukkit.event.entity.EntityRemoveEvent.Cause cause) {
        if (entity == null || cause == null) return;
        tagger.read(entity).ifPresent(id -> {
            Location location = entity.getLocation();
            String details = "Tagged NPC entity removed: npc=" + id
                    + ", entity=" + entity.getUniqueId()
                    + ", cause=" + cause.name()
                    + ", type=" + entity.getType()
                    + ", world=" + (location.getWorld() == null
                            ? "unknown" : location.getWorld().getName())
                    + ", position=" + location.getBlockX() + ","
                    + location.getBlockY() + "," + location.getBlockZ();
            // Chunk unload is a normal lifecycle event; manual plugin removal
            // and all other removal causes deserve operator attention.
            java.util.logging.Level level = cause
                    == org.bukkit.event.entity.EntityRemoveEvent.Cause.UNLOAD
                    ? java.util.logging.Level.INFO : java.util.logging.Level.WARNING;
            plugin.getLogger().log(level, details);
        });
    }

    /**
     * Reports cancelled custom creature spawns that match an entity type used by
     * RaskolNPC. A cancelled spawn cannot be tagged by the provider because
     * World#spawnEntity may return no live entity.
     */
    /**
     * Records cancellation state at a specific event priority to narrow down
     * which group of handlers first cancels an NPC-compatible custom spawn.
     */
    public void reportSpawnCancellationCheckpoint(
            org.bukkit.event.entity.CreatureSpawnEvent event,
            org.bukkit.event.EventPriority priority) {
        if (event == null
                || event.getSpawnReason()
                    != org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM) {
            return;
        }
        org.bukkit.entity.EntityType type = event.getEntityType();
        if (type != org.bukkit.entity.EntityType.VILLAGER
                && type != org.bukkit.entity.EntityType.IRON_GOLEM
                && type != org.bukkit.entity.EntityType.WOLF) {
            return;
        }
        if (!event.isCancelled()) return;
        Location location = event.getLocation();
        plugin.getLogger().warning("NPC-compatible spawn is cancelled by priority checkpoint: "
                + "priority=" + priority.name()
                + ", type=" + type
                + ", world=" + (location.getWorld() == null
                        ? "unknown" : location.getWorld().getName())
                + ", position=" + location.getBlockX() + ","
                + location.getBlockY() + "," + location.getBlockZ()
                + ". This identifies the priority stage, not the plugin.");
    }

    public void reportCancelledNpcCompatibleSpawn(
            org.bukkit.event.entity.CreatureSpawnEvent event) {
        if (event == null || !event.isCancelled()
                || event.getSpawnReason()
                    != org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM) {
            return;
        }
        org.bukkit.entity.EntityType type = event.getEntityType();
        if (type != org.bukkit.entity.EntityType.VILLAGER
                && type != org.bukkit.entity.EntityType.IRON_GOLEM
                && type != org.bukkit.entity.EntityType.WOLF) {
            return;
        }
        Location location = event.getLocation();
        String registeredHandlers = java.util.Arrays.stream(
                        org.bukkit.event.entity.CreatureSpawnEvent.getHandlerList()
                                .getRegisteredListeners())
                .map(listener -> listener.getPlugin().getName()
                        + "@" + listener.getPriority().name())
                .distinct()
                .sorted()
                .collect(java.util.stream.Collectors.joining(","));
        plugin.getLogger().warning("Cancelled custom creature spawn compatible with RaskolNPC: "
                + "type=" + type
                + ", reason=" + event.getSpawnReason()
                + ", world=" + (location.getWorld() == null
                        ? "unknown" : location.getWorld().getName())
                + ", position=" + location.getBlockX() + ","
                + location.getBlockY() + "," + location.getBlockZ()
                + ". Bukkit does not expose the cancelling plugin. "
                + "Registered CreatureSpawnEvent handlers (possible suspects, not proof): "
                + registeredHandlers);
    }

    public void trackLoaded(Entity entity) {
        requireMainThread();
        tagger.read(entity).ifPresent(id -> registry.get(id).ifPresent(record -> {
            UUID actual = entity.getUniqueId();
            UUID expected = record.entityUuid();
            if (expected != null) {
                if (expected.equals(actual)) liveEntities.putIfAbsent(id, actual);
                return;
            }

            if (liveEntities.putIfAbsent(id, actual) != null) return;
            NpcSpawnLocation initialLocation = NpcSpawnLocation.from(entity.getLocation());
            NpcRecord repaired = record.withEntityBinding(actual, initialLocation);
            pendingEntityBindings.put(id, new PendingEntityBinding(actual, initialLocation));
            CompletableFuture<Boolean> bindingWrite = repository.update(repaired);
            pendingEntityBindingWrites.put(id, bindingWrite);
            bindingWrite.whenComplete((updated, error) -> {
                if (!plugin.isEnabled()) return;
                try {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (error != null || !Boolean.TRUE.equals(updated)) {
                            liveEntities.remove(id, actual);
                            clearPendingBinding(id, actual);
                            plugin.getLogger().warning(
                                    "Could not repair the entity binding for NPC " + id
                                            + (error == null ? "." : ": " + error.getMessage()));
                            return;
                        }
                        completePendingBinding(id, actual, repaired)
                                .whenComplete((completed, persistError) -> {
                                    if (persistError != null && plugin.isEnabled()) {
                                        plugin.getLogger().warning(
                                                "Could not persist the latest location for NPC " + id
                                                        + ": " + persistError.getMessage());
                                    }
                                });
                    });
                } catch (RuntimeException schedulingError) {
                    liveEntities.remove(id, actual);
                    clearPendingBinding(id, actual);
                    plugin.getLogger().warning("Could not schedule entity binding repair for NPC "
                            + id + ": " + schedulingError.getMessage());
                }
            });
        }));
    }

    public void trackExistingLoadedWorlds() {
        requireMainThread();
        for (var world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntities()) trackLoaded(entity);
        }
    }

    public void removeEntity(Entity entity) {
        requireMainThread();
        tagger.read(entity).ifPresent(id -> liveEntities.remove(id, entity.getUniqueId()));
        if (entity.isValid()) entity.remove();
    }

    public void untrackAndPersistLocation(Entity entity) {
        requireMainThread();
        tagger.read(entity).ifPresent(id -> registry.get(id).ifPresent(record -> {
            UUID actual = entity.getUniqueId();
            NpcSpawnLocation location = NpcSpawnLocation.from(entity.getLocation());
            PendingEntityBinding pending = pendingEntityBindings.get(id);
            if (pending != null && pending.entityUuid().equals(actual)) {
                // Defer the location write until the initial UUID binding is persisted.
                // This avoids racing a conditional UPDATE against the first binding UPDATE.
                pendingEntityBindings.computeIfPresent(id, (ignored, current) ->
                        current.entityUuid().equals(actual)
                                ? new PendingEntityBinding(actual, location) : current);
                liveEntities.remove(id, actual);
                return;
            }
            // An unload may only update the location for the exact persisted binding.
            // A null or different UUID means this entity is stale or its binding is not ready.
            if (!actual.equals(record.entityUuid())) return;
            liveEntities.remove(id, actual);
            persistLocationInOrder(id, actual, location)
                    .whenComplete((updated, error) -> {
                        if (!plugin.isEnabled()) return;
                        try {
                            Bukkit.getScheduler().runTask(plugin, () -> {
                                if (error != null || !Boolean.TRUE.equals(updated)) {
                                    plugin.getLogger().warning(
                                            "Could not persist last known location for NPC " + id
                                                    + (error == null ? "." : ": " + error.getMessage()));
                                    return;
                                }
                                // Do not let a delayed unload completion overwrite a newer binding.
                                registry.get(id)
                                        .filter(current -> actual.equals(current.entityUuid()))
                                        .ifPresent(current -> registry.put(
                                                current.withEntityBinding(actual, location)));
                            });
                        } catch (RuntimeException schedulingError) {
                            plugin.getLogger().warning("Could not schedule location update for NPC "
                                    + id + ": " + schedulingError.getMessage());
                        }
                    });
        }));
    }

    private CompletableFuture<NpcRecord> completePendingBinding(
            NpcId id, UUID entityUuid, NpcRecord boundRecord) {
        pendingEntityBindingWrites.remove(id);
        PendingEntityBinding pending = pendingEntityBindings.remove(id);
        NpcSpawnLocation latestLocation = pending != null
                && pending.entityUuid().equals(entityUuid)
                ? pending.location() : boundRecord.spawnLocation();
        NpcRecord completed = boundRecord.withEntityBinding(entityUuid, latestLocation);
        registry.put(completed);
        if (Objects.equals(latestLocation, boundRecord.spawnLocation())) {
            return CompletableFuture.completedFuture(completed);
        }
        return persistLocationInOrder(id, entityUuid, latestLocation)
                .thenApply(updated -> {
                    if (!Boolean.TRUE.equals(updated)) {
                        throw new NpcEntityException(
                                "Could not persist the latest location for NPC " + id);
                    }
                    return completed;
                });
    }

    /**
     * Serializes location writes for one NPC while allowing different NPCs to
     * persist concurrently. A failed write does not block later location updates.
     */
    private CompletableFuture<Boolean> persistLocationInOrder(
            NpcId id, UUID entityUuid, NpcSpawnLocation location) {
        CompletableFuture<Void> previous = locationWriteTails.getOrDefault(
                id, CompletableFuture.completedFuture(null));
        CompletableFuture<Boolean> write = previous.handle((ignored, error) -> null)
                .thenCompose(ignored -> repository.updateEntityLocationIfBindingMatches(
                        id, entityUuid, location));
        CompletableFuture<Void> tail = write.handle((updated, error) -> null);
        locationWriteTails.put(id, tail);
        tail.whenComplete((ignored, error) -> locationWriteTails.remove(id, tail));
        return write;
    }

    private boolean isSpawnedEntityAvailable(Entity entity) {
        // Bukkit's validity flag is authoritative for a live entity. Avoid object-identity
        // comparisons against World#getEntity: server implementations and test doubles may
        // return different wrappers for the same UUID.
        return entity != null && entity.isValid();
    }

    private void failMissingSpawn(NpcId id, Entity entity, String reason,
                                  CompletableFuture<NpcRecord> result) {
        UUID entityUuid = entity.getUniqueId();
        if (entity.isValid()) entity.remove();
        liveEntities.remove(id, entityUuid);
        clearPendingBinding(id, entityUuid);
        plugin.getLogger().warning("NPC spawn verification failed for " + id
                + " (entity " + entityUuid + "): " + reason);
        result.completeExceptionally(new NpcEntityException(
                "NPC " + id + " was created in storage, but its world entity disappeared. "
                        + "Check other plugins' spawn/removal rules and server logs."));
    }

    private void clearPendingBinding(NpcId id, UUID entityUuid) {
        pendingEntityBindings.computeIfPresent(id, (ignored, pending) -> {
            if (!pending.entityUuid().equals(entityUuid)) return pending;
            pendingEntityBindingWrites.remove(id);
            return null;
        });
    }

    public void untrack(Entity entity) {
        requireMainThread();
        tagger.read(entity).ifPresent(id -> liveEntities.remove(id, entity.getUniqueId()));
    }

    /**
     * Persists the latest locations of currently tracked entities before plugin shutdown.
     * Writes are serialized behind any earlier unload-location write for the same NPC.
     * If an initial UUID binding is still pending, its completion is awaited before the
     * final location update is submitted.
     */
    public CompletableFuture<Void> persistLoadedLocations() {
        requireMainThread();
        java.util.List<CompletableFuture<Void>> writes = new java.util.ArrayList<>();
        for (Map.Entry<NpcId, UUID> entry : liveEntities.entrySet()) {
            NpcId id = entry.getKey();
            UUID entityUuid = entry.getValue();
            Entity entity = findLoadedEntity(entityUuid).orElse(null);
            if (entity == null || !entity.isValid()) continue;

            NpcRecord record = registry.get(id).orElse(null);
            if (record == null) continue;

            NpcSpawnLocation location = NpcSpawnLocation.from(entity.getLocation());
            PendingEntityBinding pending = pendingEntityBindings.get(id);
            if (pending == null && !entityUuid.equals(record.entityUuid())) continue;
            if (pending != null && pending.entityUuid().equals(entityUuid)) {
                pendingEntityBindings.remove(id, pending);
                CompletableFuture<Boolean> bindingWrite = pendingEntityBindingWrites.get(id);
                if (bindingWrite == null) {
                    writes.add(CompletableFuture.failedFuture(new NpcEntityException(
                            "Initial entity binding is unavailable during shutdown for NPC " + id)));
                    continue;
                }
                writes.add(bindingWrite.thenCompose(bound -> {
                    if (!Boolean.TRUE.equals(bound)) {
                        return CompletableFuture.failedFuture(new NpcEntityException(
                                "Initial entity binding failed during shutdown for NPC " + id));
                    }
                    return persistLocationInOrder(id, entityUuid, location);
                }).thenAccept(updated -> {
                    if (!Boolean.TRUE.equals(updated)) {
                        throw new java.util.concurrent.CompletionException(
                                new NpcEntityException("Could not persist shutdown location for NPC " + id));
                    }
                }));
                continue;
            }

            writes.add(persistLocationInOrder(id, entityUuid, location).thenAccept(updated -> {
                if (!Boolean.TRUE.equals(updated)) {
                    throw new java.util.concurrent.CompletionException(
                            new NpcEntityException("Could not persist shutdown location for NPC " + id));
                }
            }));
        }
        return CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new));
    }

    public void clear() {
        requireMainThread();
        for (UUID entityId : liveEntities.values()) {
            for (var world : Bukkit.getWorlds()) {
                Entity entity = world.getEntity(entityId);
                if (entity != null && entity.isValid()) {
                    entity.remove();
                    break;
                }
            }
        }
        liveEntities.clear();
    }

    private void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("NPC entity operations must run on the server thread.");
        }
    }
}
