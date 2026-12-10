package ru.raskolnpc.npc.entity;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.plugin.Plugin;
import ru.raskolnpc.npc.model.NpcRecord;

import java.util.Objects;

public final class PaperNpcEntityProvider implements NpcEntityProvider {
    private final Plugin plugin;
    private final NpcEntityTagger tagger;

    public PaperNpcEntityProvider(Plugin plugin, NpcEntityTagger tagger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.tagger = Objects.requireNonNull(tagger, "tagger");
    }

    @Override
    public Entity spawn(NpcRecord record, Location location) {
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(location, "location");
        if (location.getWorld() == null) {
            throw new NpcEntityException("Cannot spawn NPC without a loaded world.");
        }

        org.bukkit.entity.EntityType entityType =
                NpcEntityType.forNpcType(record.type()).entityType();
        final Entity entity;
        try {
            entity = location.getWorld().spawnEntity(location, entityType, false);
        } catch (RuntimeException spawnError) {
            String details = "Paper rejected NPC entity spawn: npc=" + record.id()
                    + ", npcType=" + record.type()
                    + ", entityType=" + entityType
                    + ", world=" + location.getWorld().getName()
                    + ", position=" + location.getBlockX() + ","
                    + location.getBlockY() + "," + location.getBlockZ()
                    + ", chunk=" + (location.getBlockX() >> 4) + ","
                    + (location.getBlockZ() >> 4)
                    + ", cause=" + spawnError.getClass().getName()
                    + ": " + spawnError.getMessage();
            plugin.getLogger().log(java.util.logging.Level.SEVERE, details, spawnError);
            throw new NpcEntityException(details, spawnError);
        }
        if (entity == null || !entity.isValid()) {
            String details = "NPC spawn returned no live entity: npc=" + record.id()
                    + ", type=" + entityType
                    + ", world=" + location.getWorld().getName()
                    + ", position=" + location.getBlockX() + ","
                    + location.getBlockY() + "," + location.getBlockZ();
            plugin.getLogger().warning(details);
            if (entity != null) entity.remove();
            throw new NpcEntityException(details);
        }
        try {
            tagger.tag(entity, record.id());
            entity.setCustomName(record.name());
            entity.setCustomNameVisible(true);
            if (!entity.isValid()) {
                throw new NpcEntityException("NPC entity was removed during initialization: "
                        + record.id());
            }
            if (entity instanceof Mob mob) {
                mob.setPersistent(true);
                mob.setRemoveWhenFarAway(false);
                // AI and combat behavior are enabled by their dedicated domain systems.
                mob.setAI(false);
            }
            return entity;
        } catch (RuntimeException exception) {
            if (entity.isValid()) entity.remove();
            plugin.getLogger().warning("Could not initialize NPC entity " + record.id()
                    + " (" + entity.getUniqueId() + "): " + exception.getMessage());
            throw new NpcEntityException("Could not initialize spawned NPC entity.", exception);
        }
    }
}
