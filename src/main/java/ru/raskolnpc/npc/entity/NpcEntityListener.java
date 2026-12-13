package ru.raskolnpc.npc.entity;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import ru.raskolnpc.npc.lifecycle.NpcRecoveryService;

import java.util.Objects;

public final class NpcEntityListener implements Listener {
    private final NpcEntityManager entityManager;
    private final NpcRecoveryService recoveryService;

    public NpcEntityListener(NpcEntityManager entityManager,
                             NpcRecoveryService recoveryService) {
        this.entityManager = Objects.requireNonNull(entityManager, "entityManager");
        this.recoveryService = Objects.requireNonNull(recoveryService, "recoveryService");
    }

    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        recoveryService.onEntitiesLoad(event.getChunk(), event.getEntities());
    }

    @EventHandler
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        event.getEntities().forEach(entityManager::untrackAndPersistLocation);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityDeath(EntityDeathEvent event) {
        recoveryService.onEntityDeath(event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onCreatureSpawnLowest(org.bukkit.event.entity.CreatureSpawnEvent event) {
        entityManager.reportSpawnCancellationCheckpoint(event, EventPriority.LOWEST);
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = false)
    public void onCreatureSpawnLow(org.bukkit.event.entity.CreatureSpawnEvent event) {
        entityManager.reportSpawnCancellationCheckpoint(event, EventPriority.LOW);
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = false)
    public void onCreatureSpawnNormal(org.bukkit.event.entity.CreatureSpawnEvent event) {
        entityManager.reportSpawnCancellationCheckpoint(event, EventPriority.NORMAL);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = false)
    public void onCreatureSpawnHigh(org.bukkit.event.entity.CreatureSpawnEvent event) {
        entityManager.reportSpawnCancellationCheckpoint(event, EventPriority.HIGH);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onCreatureSpawnHighest(org.bukkit.event.entity.CreatureSpawnEvent event) {
        entityManager.reportSpawnCancellationCheckpoint(event, EventPriority.HIGHEST);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onCreatureSpawn(org.bukkit.event.entity.CreatureSpawnEvent event) {
        entityManager.reportCancelledNpcCompatibleSpawn(event);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemove(EntityRemoveEvent event) {
        entityManager.reportEntityRemoval(event.getEntity(), event.getCause());
    }
}
