package ru.raskolnpc.guard;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import ru.raskolnpc.integration.PlayerSubjectResolver;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import ru.raskolnpc.guard.model.GuardOrder;
import ru.raskolnpc.integration.RelationshipPolicy;
import ru.raskolnpc.npc.entity.NpcEntityManager;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.model.NpcState;
import ru.raskolnpc.npc.registry.NpcRegistry;

import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Executes persisted guard movement orders on one shared, bounded scheduler.
 * It never loads chunks and advances movement only through passable blocks.
 */
public final class GuardOrderController {
    private final Plugin plugin;
    private final NpcRegistry registry;
    private final NpcEntityManager entities;
    private final GuardOrderService orders;
    private final int batchSize;
    private final double movementStep;
    private RelationshipPolicy relationships;
    private PlayerSubjectResolver playerSubjects = PlayerSubjectResolver.none();
    private double maxPursuitDistance;
    private GuardSquadService squadService;
    private GuardMoraleService moraleService;
    private BiPredicate<Location, String> territoryAccess = (location, nationId) -> true;
    private Predicate<Location> passabilityCheck = this::isPassableOnServer;
    private final Map<ru.raskolnpc.npc.model.NpcId, Integer> patrolIndices =
            new ConcurrentHashMap<>();
    private BukkitTask task;
    private int cursor;

    public GuardOrderController(Plugin plugin, NpcRegistry registry,
            NpcEntityManager entities, GuardOrderService orders,
            int batchSize, double movementStep) {
        this(plugin, registry, entities, orders, batchSize, movementStep, null, 0.0);
    }

    public GuardOrderController(Plugin plugin, NpcRegistry registry,
            NpcEntityManager entities, GuardOrderService orders,
            int batchSize, double movementStep, RelationshipPolicy relationships,
            double maxPursuitDistance) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.orders = Objects.requireNonNull(orders, "orders");
        this.batchSize = Math.max(1, batchSize);
        if (!Double.isFinite(movementStep) || movementStep <= 0 || movementStep > 1.5) {
            throw new IllegalArgumentException("movementStep must be greater than 0 and at most 1.5.");
        }
        this.movementStep = movementStep;
        if (!Double.isFinite(maxPursuitDistance) || maxPursuitDistance < 0
                || maxPursuitDistance > 32) {
            throw new IllegalArgumentException("maxPursuitDistance must be between 0 and 32.");
        }
        this.relationships = relationships;
        this.maxPursuitDistance = maxPursuitDistance;
    }

    public java.util.concurrent.CompletableFuture<Void> start() {
        requireMainThread();
        if (task != null) return java.util.concurrent.CompletableFuture.completedFuture(null);

        java.util.concurrent.CompletableFuture<Void> started =
                new java.util.concurrent.CompletableFuture<>();
        orders.loadAll().whenComplete((loaded, error) -> {
            if (!plugin.isEnabled()) {
                started.completeExceptionally(new IllegalStateException(
                        "Plugin was disabled before persisted guard orders finished loading."));
                return;
            }

            Runnable finishStartup = () -> {
                if (!plugin.isEnabled()) {
                    started.completeExceptionally(new IllegalStateException(
                            "Plugin was disabled before the guard order scheduler started."));
                    return;
                }
                if (error != null) {
                    plugin.getLogger().log(Level.SEVERE,
                            "Could not load persisted guard orders.", error);
                    started.completeExceptionally(error);
                    return;
                }
                if (task != null) {
                    started.complete(null);
                    return;
                }
                try {
                    task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 10L);
                    started.complete(null);
                } catch (RuntimeException schedulingError) {
                    plugin.getLogger().log(Level.SEVERE,
                            "Could not start the guard order scheduler.", schedulingError);
                    started.completeExceptionally(schedulingError);
                }
            };

            try {
                if (Bukkit.isPrimaryThread()) {
                    finishStartup.run();
                } else {
                    Bukkit.getScheduler().runTask(plugin, finishStartup);
                }
            } catch (RuntimeException schedulingError) {
                plugin.getLogger().log(Level.SEVERE,
                        "Could not schedule guard order startup on the server thread.",
                        schedulingError);
                started.completeExceptionally(schedulingError);
            }
        });
        return started;
    }

    public void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    /** Configures the optional bounded pursuit policy before the controller starts. */
    public void setPursuitPolicy(RelationshipPolicy relationships, double maxPursuitDistance) {
        setPursuitPolicy(relationships, maxPursuitDistance, PlayerSubjectResolver.none());
    }

    /** Configures bounded pursuit of verified hostile NPCs and Towny players. */
    public void setPursuitPolicy(RelationshipPolicy relationships, double maxPursuitDistance,
                                 PlayerSubjectResolver playerSubjects) {
        requireMainThread();
        if (!Double.isFinite(maxPursuitDistance) || maxPursuitDistance < 0
                || maxPursuitDistance > 32) {
            throw new IllegalArgumentException("maxPursuitDistance must be between 0 and 32.");
        }
        this.relationships = relationships;
        this.maxPursuitDistance = maxPursuitDistance;
        this.playerSubjects = Objects.requireNonNull(playerSubjects, "playerSubjects");
    }

    /** Restricts every guard movement step to the hiring nation territory. */
    public void setTerritoryAccess(BiPredicate<Location, String> territoryAccess) {
        requireMainThread();
        this.territoryAccess = Objects.requireNonNull(territoryAccess, "territoryAccess");
    }

    /** Supplies the preloaded squad snapshot used to keep members in formation. */
    public void setSquadService(GuardSquadService squadService) {
        requireMainThread();
        this.squadService = Objects.requireNonNull(squadService, "squadService");
    }

    /** Applies retreat-to-post movement while a guard is routed by low morale. */
    public void setMoraleService(GuardMoraleService moraleService) {
        requireMainThread();
        this.moraleService = Objects.requireNonNull(moraleService, "moraleService");
    }

    /** Public for deterministic MockBukkit tests; must be called on the server thread. */
    public void tick() {
        requireMainThread();
        orders.retainRegisteredGuards();
        var guards = registry.all().stream()
                .filter(record -> record.type() == ru.raskolnpc.npc.model.NpcType.GUARD)
                .sorted(java.util.Comparator.comparing(record -> record.id().toString()))
                .toList();
        if (guards.isEmpty()) {
            cursor = 0;
            patrolIndices.clear();
            return;
        }
        java.util.Set<ru.raskolnpc.npc.model.NpcId> activeGuardIds = guards.stream()
                .map(NpcRecord::id)
                .collect(java.util.stream.Collectors.toSet());
        patrolIndices.keySet().retainAll(activeGuardIds);
        Map<ru.raskolnpc.npc.model.NpcId, GuardOrder> activeOrders = new java.util.HashMap<>();
        for (GuardOrder order : orders.snapshot()) activeOrders.put(order.npcId(), order);
        int count = Math.min(batchSize, guards.size());
        int start = Math.floorMod(cursor, guards.size());
        for (int offset = 0; offset < count; offset++) {
            NpcRecord guard = guards.get((start + offset) % guards.size());
            execute(guard, activeOrders.get(guard.id()));
        }
        cursor = (start + count) % guards.size();
    }

    private void execute(NpcRecord record, GuardOrder order) {
        Entity entity = entities.find(record.id()).orElse(null);
        if (!(entity instanceof LivingEntity livingEntity)
                || !livingEntity.isValid() || livingEntity.isDead()
                || record.state() != NpcState.ACTIVE || record.entityUuid() == null
                || !record.entityUuid().equals(livingEntity.getUniqueId())) return;

        if (moraleService != null && moraleService.isRetreating(record.id())) {
            Location post = record.spawnLocation() == null
                    ? null : record.spawnLocation().resolve();
            if (post != null) moveOneStep(record, entity, post);
            return;
        }

        Location pursuitTarget = nearestVerifiedHostile(record, livingEntity);
        if (pursuitTarget != null) {
            moveOneStep(record, entity, pursuitTarget);
            return;
        }

        if (order == null) return;
        Location target = switch (order.type()) {
            case HOLD_POSITION -> null;
            case RETURN_TO_POST -> record.spawnLocation() == null
                    ? null : record.spawnLocation().resolve();
            case DEFEND, RALLY -> waypoint(order, 0);
            case PATROL -> nextPatrolTarget(order, entity.getLocation());
            case ESCORT -> escortTarget(order);
        };
        if (target == null) return;
        if (squadService != null && order != null) {
            target = squadService.formationTarget(record.id(), target, order.type());
        }
        moveOneStep(record, entity, target);
    }

    /**
     * Returns the nearest nearby registered hostile NPC or Towny-resolved player.
     * Unregistered entities, unresolved players, neutral relations and unknown relations are ignored.
     */
    private Location nearestVerifiedHostile(NpcRecord guard, Entity entity) {
        if (relationships == null || maxPursuitDistance <= 0
                || !(entity instanceof LivingEntity) || !entity.isValid()) return null;
        Location origin = entity.getLocation();
        if (origin.getWorld() == null) return null;
        double radiusSquared = maxPursuitDistance * maxPursuitDistance;
        return entity.getNearbyEntities(maxPursuitDistance, maxPursuitDistance,
                        maxPursuitDistance).stream()
                .filter(candidate -> candidate instanceof LivingEntity)
                .filter(candidate -> candidate.isValid() && !candidate.isDead())
                .filter(candidate -> candidate.getWorld().equals(origin.getWorld()))
                .filter(candidate -> candidate.getLocation().distanceSquared(origin) <= radiusSquared)
                .filter(candidate -> hasTerritoryAccess(candidate.getLocation(), guard.nationId()))
                .filter(candidate -> isVerifiedHostile(guard, candidate))
                .min(java.util.Comparator.comparingDouble(candidate ->
                        candidate.getLocation().distanceSquared(origin)))
                .map(Entity::getLocation)
                .map(Location::clone)
                .orElse(null);
    }

    private boolean isVerifiedHostile(NpcRecord guard, Entity candidate) {
        try {
            RelationshipPolicy.Subject victim;
            if (candidate instanceof Player player) {
                victim = playerSubjects.resolve(player).orElse(null);
                if (victim == null) return false;
            } else {
                var targetId = entities.getNpcId(candidate).orElse(null);
                if (targetId == null || targetId.equals(guard.id())) return false;
                NpcRecord target = registry.get(targetId).orElse(null);
                if (target == null || target.state() != NpcState.ACTIVE
                        || target.entityUuid() == null
                        || !target.entityUuid().equals(candidate.getUniqueId())) return false;
                victim = new RelationshipPolicy.Subject(
                        target.ownerUuid(), target.townId(), target.nationId());
            }
            RelationshipPolicy.Subject actor = new RelationshipPolicy.Subject(
                    guard.ownerUuid(), guard.townId(), guard.nationId());
            return relationships.mayTarget(actor, victim);
        } catch (RuntimeException | LinkageError unavailable) {
            // Unknown diplomacy or player membership must never become hostility.
            return false;
        }
    }

    private Location escortTarget(GuardOrder order) {
        Player owner = Bukkit.getPlayer(order.issuedBy());
        return owner == null || !owner.isOnline() ? null : owner.getLocation().clone();
    }

    private Location nextPatrolTarget(GuardOrder order, Location current) {
        if (order.waypoints().isEmpty()) return null;
        int index = Math.floorMod(patrolIndices.getOrDefault(order.npcId(), 0),
                order.waypoints().size());
        Location target = waypoint(order, index);
        if (target != null && current.getWorld() != null
                && current.getWorld().equals(target.getWorld())
                && current.distanceSquared(target) <= 1.0) {
            index = (index + 1) % order.waypoints().size();
            patrolIndices.put(order.npcId(), index);
            target = waypoint(order, index);
        }
        return target;
    }

    private Location waypoint(GuardOrder order, int index) {
        if (index < 0 || index >= order.waypoints().size()) return null;
        GuardOrder.Waypoint point = order.waypoints().get(index);
        World world = Bukkit.getWorld(point.worldId());
        return world == null ? null : new Location(world, point.x(), point.y(),
                point.z(), point.yaw(), point.pitch());
    }

    private void moveOneStep(NpcRecord guard, Entity entity, Location target) {
        Location current = entity.getLocation();
        if (current.getWorld() == null || target.getWorld() == null
                || !current.getWorld().equals(target.getWorld())) return;
        World world = current.getWorld();
        double dx = target.getX() - current.getX();
        double dy = target.getY() - current.getY();
        double dz = target.getZ() - current.getZ();
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (distance < 0.15) return;
        double step = Math.min(movementStep, distance);
        Location next = current.clone().add(dx / distance * step,
                dy / distance * step, dz / distance * step);
        if (!world.isChunkLoaded(next.getBlockX() >> 4, next.getBlockZ() >> 4)) return;
        // Check the intended step before querying blocks: territory lookup failures must
        // stop movement immediately, without attempting a fallback step.
        if (!hasTerritoryAccess(next, guard.nationId())) return;
        Location destination = isPassableStep(next) ? next : findSidestep(current, dx, dz, step);
        if (destination == null || !hasTerritoryAccess(destination, guard.nationId())) return;
        destination.setYaw(current.getYaw());
        destination.setPitch(current.getPitch());
        entity.teleport(destination);
    }

    private Location findSidestep(Location current, double dx, double dz, double step) {
        double horizontalLength = Math.sqrt(dx * dx + dz * dz);
        if (horizontalLength < 0.001) return null;
        double sideX = -dz / horizontalLength;
        double sideZ = dx / horizontalLength;
        Location first = current.clone().add(sideX * step, 0, sideZ * step);
        if (first.getWorld().isChunkLoaded(first.getBlockX() >> 4, first.getBlockZ() >> 4)
                && isPassableStep(first)) return first;
        Location second = current.clone().add(-sideX * step, 0, -sideZ * step);
        if (second.getWorld().isChunkLoaded(second.getBlockX() >> 4, second.getBlockZ() >> 4)
                && isPassableStep(second)) return second;
        return null;
    }

    private boolean hasTerritoryAccess(Location location, String nationId) {
        try {
            return territoryAccess.test(location, nationId);
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    void setPassabilityCheck(Predicate<Location> passabilityCheck) {
        this.passabilityCheck = Objects.requireNonNull(passabilityCheck, "passabilityCheck");
    }

    private boolean isPassableStep(Location location) {
        try {
            return passabilityCheck.test(location);
        } catch (RuntimeException | LinkageError unavailable) {
            // Unknown block state must never be treated as a safe movement destination.
            return false;
        }
    }

    private boolean isPassableOnServer(Location location) {
        return location.getBlock().isPassable()
                && location.clone().add(0, 1, 0).getBlock().isPassable();
    }

    private void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Guard order movement must run on the server thread.");
        }
    }
}
