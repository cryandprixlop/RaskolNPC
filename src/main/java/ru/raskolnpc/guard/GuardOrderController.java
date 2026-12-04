package ru.raskolnpc.guard;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.UUID;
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
    private static final int MAX_ROUTE_NODES = 96;
    private static final int MAX_ROUTE_RADIUS = 8;
    private static final int[][] ROUTE_DIRECTIONS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private static final class RouteNode {
        private final int x;
        private final int z;
        private final int steps;
        private final long key;
        private final int score;
        private final double distanceToGoal;

        private RouteNode(int x, int z, int steps, int goalX, int goalZ) {
            this.x = x;
            this.z = z;
            this.steps = steps;
            this.key = routeKey(x, z);
            int dx = goalX - x;
            int dz = goalZ - z;
            this.score = steps + Math.abs(dx) + Math.abs(dz);
            this.distanceToGoal = (double) dx * dx + (double) dz * dz;
        }
    }

    private static final class GuardRoute {
        private final UUID worldId;
        private final int targetX;
        private final int targetZ;
        private final List<Location> waypoints;
        private int index;

        private GuardRoute(UUID worldId, int targetX, int targetZ, List<Location> waypoints) {
            this.worldId = worldId;
            this.targetX = targetX;
            this.targetZ = targetZ;
            this.waypoints = waypoints;
        }
    }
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
    private final Map<ru.raskolnpc.npc.model.NpcId, GuardRoute> routes = new ConcurrentHashMap<>();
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
        routes.clear();
        patrolIndices.clear();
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
        routes.keySet().retainAll(activeGuardIds);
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
                || !current.getWorld().equals(target.getWorld())) {
            routes.remove(guard.id());
            return;
        }
        World world = current.getWorld();
        double dx = target.getX() - current.getX();
        double dy = target.getY() - current.getY();
        double dz = target.getZ() - current.getZ();
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (distance < 0.15) {
            routes.remove(guard.id());
            return;
        }
        double step = Math.min(movementStep, distance);
        Location next = current.clone().add(dx / distance * step,
                dy / distance * step, dz / distance * step);
        if (!world.isChunkLoaded(next.getBlockX() >> 4, next.getBlockZ() >> 4)) return;
        // Never inspect blocks or attempt a fallback outside the hiring Nation.
        if (!hasTerritoryAccess(next, guard.nationId())) return;
        if (isPassableStep(next)) {
            routes.remove(guard.id());
            next.setYaw(current.getYaw());
            next.setPitch(current.getPitch());
            entity.teleport(next);
            return;
        }

        // Preserve the cheap sidestep for a single blocked step. If both sides are
        // blocked, use a bounded route search rather than repeatedly stalling.
        Location sidestep = findSidestep(guard, current, dx, dz, step);
        if (sidestep != null && hasTerritoryAccess(sidestep, guard.nationId())) {
            routes.remove(guard.id());
            sidestep.setYaw(current.getYaw());
            sidestep.setPitch(current.getPitch());
            entity.teleport(sidestep);
            return;
        }
        followOrFindRoute(guard, entity, current, target, world);
    }

    private void followOrFindRoute(NpcRecord guard, Entity entity, Location current,
                                   Location target, World world) {
        int targetX = target.getBlockX();
        int targetZ = target.getBlockZ();
        GuardRoute route = routes.get(guard.id());
        if (route == null || !route.worldId.equals(world.getUID())
                || route.targetX != targetX || route.targetZ != targetZ) {
            route = findRoute(guard, current, target, world);
            if (route == null) {
                routes.remove(guard.id());
                return;
            }
            routes.put(guard.id(), route);
        }

        while (route.index < route.waypoints.size()) {
            Location waypoint = route.waypoints.get(route.index);
            double wx = waypoint.getX() - current.getX();
            double wz = waypoint.getZ() - current.getZ();
            double horizontalDistance = Math.sqrt(wx * wx + wz * wz);
            if (horizontalDistance <= 0.3) {
                route.index++;
                continue;
            }
            Location next = current.clone().add(
                    wx / horizontalDistance * Math.min(movementStep, horizontalDistance),
                    0.0,
                    wz / horizontalDistance * Math.min(movementStep, horizontalDistance));
            if (!world.isChunkLoaded(next.getBlockX() >> 4, next.getBlockZ() >> 4)
                    || !hasTerritoryAccess(next, guard.nationId())
                    || !isPassableStep(next)) {
                routes.remove(guard.id());
                return;
            }
            next.setYaw(current.getYaw());
            next.setPitch(current.getPitch());
            if (!entity.teleport(next)) routes.remove(guard.id());
            return;
        }
        routes.remove(guard.id());
    }

    /**
     * Finds a short local route around obstacles. Search is bounded by node count and
     * radius, and every candidate is checked for loaded chunks, passability and Nation
     * territory before any block is inspected.
     */
    private GuardRoute findRoute(NpcRecord guard, Location current,
                                 Location target, World world) {
        if (Math.abs(target.getY() - current.getY()) > 1.0) return null;
        int startX = current.getBlockX();
        int startZ = current.getBlockZ();
        int targetX = startX + clamp(target.getBlockX() - startX, -6, 6);
        int targetZ = startZ + clamp(target.getBlockZ() - startZ, -6, 6);
        if (targetX == startX && targetZ == startZ) return null;

        PriorityQueue<RouteNode> open = new PriorityQueue<>(
                java.util.Comparator.comparingInt((RouteNode node) -> node.score)
                        .thenComparingDouble(node -> node.distanceToGoal)
                        .thenComparingInt(node -> node.steps));
        Map<Long, Long> parents = new HashMap<>();
        Map<Long, Integer> costs = new HashMap<>();
        RouteNode start = new RouteNode(startX, startZ, 0, targetX, targetZ);
        open.add(start);
        parents.put(start.key, start.key);
        costs.put(start.key, 0);
        RouteNode found = null;
        int inspected = 0;

        while (!open.isEmpty() && inspected < MAX_ROUTE_NODES) {
            RouteNode node = open.remove();
            if (node.steps != costs.getOrDefault(node.key, Integer.MAX_VALUE)) continue;
            inspected++;
            if (node.x == targetX && node.z == targetZ) {
                found = node;
                break;
            }
            for (int[] direction : ROUTE_DIRECTIONS) {
                int nextX = node.x + direction[0];
                int nextZ = node.z + direction[1];
                if (Math.abs(nextX - startX) > MAX_ROUTE_RADIUS
                        || Math.abs(nextZ - startZ) > MAX_ROUTE_RADIUS) continue;
                long nextKey = routeKey(nextX, nextZ);
                int nextCost = node.steps + 1;
                if (nextCost >= costs.getOrDefault(nextKey, Integer.MAX_VALUE)) continue;
                Location candidate = new Location(world, nextX + 0.5,
                        current.getY(), nextZ + 0.5, current.getYaw(), current.getPitch());
                if (!world.isChunkLoaded(nextX >> 4, nextZ >> 4)
                        || !hasTerritoryAccess(candidate, guard.nationId())
                        || !isPassableStep(candidate)) continue;
                parents.put(nextKey, node.key);
                costs.put(nextKey, nextCost);
                open.add(new RouteNode(nextX, nextZ, nextCost, targetX, targetZ));
            }
        }
        if (found == null) return null;

        List<Location> reversed = new ArrayList<>();
        long cursor = found.key;
        while (cursor != start.key) {
            int x = (int) (cursor >> 32);
            int z = (int) cursor;
            reversed.add(new Location(world, x + 0.5, current.getY(), z + 0.5,
                    current.getYaw(), current.getPitch()));
            Long parent = parents.get(cursor);
            if (parent == null || parent == cursor) return null;
            cursor = parent;
        }
        java.util.Collections.reverse(reversed);
        return reversed.isEmpty() ? null : new GuardRoute(
                world.getUID(), target.getBlockX(), target.getBlockZ(), reversed);
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static long routeKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    private Location findSidestep(NpcRecord guard, Location current,
                                  double dx, double dz, double step) {
        double horizontalLength = Math.sqrt(dx * dx + dz * dz);
        if (horizontalLength < 0.001) return null;
        double sideX = -dz / horizontalLength;
        double sideZ = dx / horizontalLength;
        Location first = current.clone().add(sideX * step, 0, sideZ * step);
        if (first.getWorld().isChunkLoaded(first.getBlockX() >> 4, first.getBlockZ() >> 4)
                && hasTerritoryAccess(first, guard.nationId())
                && isPassableStep(first)) return first;
        Location second = current.clone().add(-sideX * step, 0, -sideZ * step);
        if (second.getWorld().isChunkLoaded(second.getBlockX() >> 4, second.getBlockZ() >> 4)
                && hasTerritoryAccess(second, guard.nationId())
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
        Material feet = location.getBlock().getType();
        Material head = location.clone().add(0, 1, 0).getBlock().getType();
        Material floor = location.clone().subtract(0, 1, 0).getBlock().getType();
        return location.getBlock().isPassable()
                && location.clone().add(0, 1, 0).getBlock().isPassable()
                && isSafeGround(feet, head, floor);
    }

    static boolean isSafeGround(Material feet, Material head, Material floor) {
        return floor.isSolid()
                && !isHazardous(feet) && !isHazardous(head) && !isHazardous(floor);
    }

    private static boolean isHazardous(Material material) {
        return switch (material) {
            case LAVA, FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, SWEET_BERRY_BUSH,
                    POWDER_SNOW, CAMPFIRE, SOUL_CAMPFIRE, WITHER_ROSE, POINTED_DRIPSTONE -> true;
            default -> false;
        };
    }

    private void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Guard order movement must run on the server thread.");
        }
    }
}
