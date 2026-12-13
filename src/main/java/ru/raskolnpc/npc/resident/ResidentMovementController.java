package ru.raskolnpc.npc.resident;

import com.destroystokyo.paper.entity.Pathfinder;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Openable;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.util.BoundingBox;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.UUID;

/**
 * Moves AI-disabled resident entities along Paper's native mob path when available.
 * A bounded local search remains as a fallback for openable gates and unusual blocks.
 * All world access stays on the caller thread and never loads chunks.
 */
public final class ResidentMovementController {
    private static final int MAX_SEARCH_NODES = 96;
    private static final int MAX_SEARCH_RADIUS = 8;
    private static final int[][] DIRECTIONS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private static final class SearchNode {
        private final int x;
        private final int z;
        private final long key;
        private final int steps;
        private final int score;

        private SearchNode(int x, int z, int steps, int targetX, int targetZ) {
            this.x = x;
            this.z = z;
            this.key = key(x, z);
            this.steps = steps;
            this.score = steps + Math.abs(targetX - x) + Math.abs(targetZ - z);
        }
    }

    private static final class CachedRoute {
        private final UUID worldId;
        private final int targetX;
        private final int targetZ;
        private final List<Location> waypoints;
        private final boolean nativePath;
        private int index;

        private CachedRoute(UUID worldId, int targetX, int targetZ, List<Location> waypoints) {
            this(worldId, targetX, targetZ, waypoints, false);
        }

        private CachedRoute(UUID worldId, int targetX, int targetZ,
                            List<Location> waypoints, boolean nativePath) {
            this.worldId = worldId;
            this.targetX = targetX;
            this.targetZ = targetZ;
            this.waypoints = waypoints;
            this.nativePath = nativePath;
        }
    }

    private final double stepSize;
    private final Map<UUID, CachedRoute> routes = new HashMap<>();

    public ResidentMovementController(double stepSize) {
        if (!Double.isFinite(stepSize) || stepSize <= 0.0 || stepSize > 1.5) {
            throw new IllegalArgumentException("stepSize must be in (0, 1.5].");
        }
        this.stepSize = stepSize;
    }

    /** Advances an entity toward a destination without loading chunks or enabling AI. */
    public boolean moveTowards(Entity entity, Location destination) {
        Objects.requireNonNull(entity, "entity");
        Objects.requireNonNull(destination, "destination");
        Location current = entity.getLocation();
        World world = current.getWorld();
        if (world == null || destination.getWorld() == null
                || !world.getUID().equals(destination.getWorld().getUID())) {
            routes.remove(entity.getUniqueId());
            return false;
        }
        if (Math.abs(destination.getY() - current.getY()) > 1.0) {
            routes.remove(entity.getUniqueId());
            return false;
        }

        double dx = destination.getX() - current.getX();
        double dz = destination.getZ() - current.getZ();
        double distance = Math.sqrt(dx * dx + dz * dz);
        if (distance <= 0.35) {
            routes.remove(entity.getUniqueId());
            return true;
        }

        // Villagers and other mobs use Minecraft's own navigation graph first.
        // This avoids the old Manhattan-only route that hugged walls and corners.
        if (entity instanceof Mob) {
            return followOrFindRoute(entity, current, destination, world);
        }

        double directionX = dx / distance;
        double directionZ = dz / distance;
        double travel = Math.min(stepSize, distance);
        Location direct = step(current, directionX * travel, 0.0, directionZ * travel);
        if (isSafeStep(world, direct, false, false)) {
            routes.remove(entity.getUniqueId());
            return entity.teleport(direct);
        }

        // Preserve the cheap single-obstacle sidestep for non-mob entity providers.
        double forward = Math.min(travel, stepSize * 0.5);
        double lateral = Math.min(stepSize, 0.75);
        Location left = step(current,
                directionX * forward - directionZ * lateral, 0.0,
                directionZ * forward + directionX * lateral);
        if (isSafeStep(world, left, false, false) && entity.teleport(left)) {
            routes.remove(entity.getUniqueId());
            return true;
        }

        Location right = step(current,
                directionX * forward + directionZ * lateral, 0.0,
                directionZ * forward - directionX * lateral);
        if (isSafeStep(world, right, false, false) && entity.teleport(right)) {
            routes.remove(entity.getUniqueId());
            return true;
        }

        return followOrFindRoute(entity, current, destination, world);
    }

    private boolean followOrFindRoute(Entity entity, Location current,
                                      Location destination, World world) {
        UUID entityId = entity.getUniqueId();
        int targetX = destination.getBlockX();
        int targetZ = destination.getBlockZ();
        CachedRoute route = routes.get(entityId);
        if (route == null || !route.worldId.equals(world.getUID())
                || route.targetX != targetX || route.targetZ != targetZ) {
            route = findRoute(entity, current, destination, world);
            if (route == null) {
                routes.remove(entityId);
                return false;
            }
            routes.put(entityId, route);
        }

        while (route.index < route.waypoints.size()) {
            Location waypoint = route.waypoints.get(route.index);
            if (waypoint.getWorld() == null
                    || !world.getUID().equals(waypoint.getWorld().getUID())) {
                routes.remove(entityId);
                return false;
            }
            double wx = waypoint.getX() - current.getX();
            double wy = waypoint.getY() - current.getY();
            double wz = waypoint.getZ() - current.getZ();
            double distance = Math.sqrt(wx * wx + wy * wy + wz * wz);
            if (distance <= 0.25) {
                route.index++;
                continue;
            }

            double travel = Math.min(stepSize, distance);
            Location next = step(current, wx / distance * travel,
                    wy / distance * travel, wz / distance * travel);
            if (!isSafeStep(world, next, false, true, entity, current)) {
                // A native route can be valid for the mob's centre while too narrow
                // for its full hitbox. Re-plan around the obstruction instead of
                // asking Paper for the same unsafe route on every movement tick.
                if (route.nativePath) {
                    CachedRoute fallback = findGridRoute(entity, current, destination, world);
                    if (fallback != null) {
                        routes.put(entityId, fallback);
                        return followOrFindRoute(entity, current, destination, world);
                    }
                }
                routes.remove(entityId);
                return false;
            }
            boolean moved = entity.teleport(next);
            if (!moved) routes.remove(entityId);
            return moved;
        }

        routes.remove(entityId);
        double remainingX = destination.getX() - current.getX();
        double remainingZ = destination.getZ() - current.getZ();
        return Math.sqrt(remainingX * remainingX + remainingZ * remainingZ) <= 0.75;
    }

    private CachedRoute findRoute(Entity entity, Location current,
                                  Location destination, World world) {
        if (entity instanceof Mob mob) {
            CachedRoute nativeRoute = findNativeRoute(mob, destination, world);
            if (nativeRoute != null) return nativeRoute;
        }
        return findGridRoute(entity, current, destination, world);
    }

    /**
     * Uses Paper's native Minecraft navigation calculation without handing movement
     * control to vanilla AI. Door opening is enabled; closed fence gates are handled
     * by the local fallback because Minecraft does not classify every gate as a door.
     */
    private CachedRoute findNativeRoute(Mob mob, Location destination, World world) {
        try {
            Pathfinder pathfinder = mob.getPathfinder();
            pathfinder.setCanOpenDoors(true);
            pathfinder.setCanPassDoors(true);
            Pathfinder.PathResult result = pathfinder.findPath(destination);
            if (result == null || !result.canReachFinalPoint()) return null;

            List<Location> points = result.getPoints();
            int first = Math.max(0, result.getNextPointIndex());
            List<Location> remaining = new ArrayList<>();
            for (int i = first; i < points.size(); i++) {
                Location point = points.get(i);
                if (point == null || point.getWorld() == null
                        || !world.getUID().equals(point.getWorld().getUID())) continue;
                remaining.add(point.clone());
            }
            if (remaining.isEmpty()) {
                Location finalPoint = result.getFinalPoint();
                if (finalPoint != null && finalPoint.getWorld() != null
                        && world.getUID().equals(finalPoint.getWorld().getUID())) {
                    remaining.add(finalPoint.clone());
                }
            }
            return remaining.isEmpty() ? null
                    : new CachedRoute(world.getUID(), destination.getBlockX(),
                            destination.getBlockZ(), remaining, true);
        } catch (RuntimeException | LinkageError unavailable) {
            // Keep residents safe if a server fork exposes an incompatible pathfinder.
            return null;
        }
    }

    /** Inspects a bounded number of cells and never reads an unloaded chunk. */
    private CachedRoute findGridRoute(Entity entity, Location current,
                                      Location destination, World world) {
        int startX = current.getBlockX();
        int startZ = current.getBlockZ();
        int targetX = destination.getBlockX();
        int targetZ = destination.getBlockZ();
        PriorityQueue<SearchNode> open = new PriorityQueue<>(
                java.util.Comparator.comparingInt((SearchNode node) -> node.score)
                        .thenComparingInt(node -> node.steps));
        Map<Long, Long> parents = new HashMap<>();
        Map<Long, Integer> costs = new HashMap<>();
        SearchNode start = new SearchNode(startX, startZ, 0, targetX, targetZ);
        open.add(start);
        parents.put(start.key, start.key);
        costs.put(start.key, 0);
        SearchNode found = null;
        int inspected = 0;

        while (!open.isEmpty() && inspected < MAX_SEARCH_NODES) {
            SearchNode node = open.remove();
            if (node.steps != costs.getOrDefault(node.key, Integer.MAX_VALUE)) continue;
            inspected++;
            if (node.x == targetX && node.z == targetZ) {
                found = node;
                break;
            }
            for (int[] direction : DIRECTIONS) {
                int nextX = node.x + direction[0];
                int nextZ = node.z + direction[1];
                if (Math.abs(nextX - startX) > MAX_SEARCH_RADIUS
                        || Math.abs(nextZ - startZ) > MAX_SEARCH_RADIUS) continue;
                long nextKey = key(nextX, nextZ);
                int nextCost = node.steps + 1;
                if (nextCost >= costs.getOrDefault(nextKey, Integer.MAX_VALUE)) continue;
                Location candidate = new Location(world, nextX + 0.5,
                        current.getY(), nextZ + 0.5, current.getYaw(), current.getPitch());
                if (!isSafeEntityPosition(world, candidate, entity, current)) continue;
                parents.put(nextKey, node.key);
                costs.put(nextKey, nextCost);
                open.add(new SearchNode(nextX, nextZ, nextCost, targetX, targetZ));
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
        if (reversed.isEmpty()) return null;
        return new CachedRoute(world.getUID(), targetX, targetZ, reversed);
    }

    /**
     * Grid planning must account for the whole NPC body. Centre-only checks can
     * produce a route through a one-block gap that the villager cannot physically
     * traverse, causing it to repeat the same failed step indefinitely.
     */
    private static boolean isSafeEntityPosition(World world, Location candidate,
                                                Entity entity, Location origin) {
        if (!isSafeStep(world, candidate, false, false)) return false;
        BoundingBox currentBox = entity.getBoundingBox();
        if (currentBox == null) return true;

        BoundingBox candidateBox = currentBox.clone().shift(
                candidate.getX() - origin.getX(),
                candidate.getY() - origin.getY(),
                candidate.getZ() - origin.getZ());
        int minX = (int) Math.floor(candidateBox.getMinX());
        int maxX = (int) Math.floor(candidateBox.getMaxX() - 1.0E-7);
        int minZ = (int) Math.floor(candidateBox.getMinZ());
        int maxZ = (int) Math.floor(candidateBox.getMaxZ() - 1.0E-7);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
            }
        }
        return !world.hasCollisionsIn(candidateBox);
    }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    private static Location step(Location current, double dx, double dy, double dz) {
        Location next = current.clone().add(dx, dy, dz);
        if (Math.abs(dx) > 0.0001 || Math.abs(dz) > 0.0001) {
            // Minecraft yaw 0 faces south (+Z); this keeps the model facing its travel.
            next.setYaw((float) Math.toDegrees(Math.atan2(-dx, dz)));
        }
        next.setPitch(current.getPitch());
        return next;
    }

    /**
     * Validates the full entity hitbox, not only the block column under its centre.
     * This prevents villagers clipping their shoulders into walls and fence posts
     * while following a path made of block-centred waypoints.
     */
    private static boolean isSafeStep(World world, Location next,
                                      boolean allowOpenables, boolean openOpenables,
                                      Entity entity, Location current) {
        if (!isSafeStep(world, next, allowOpenables, openOpenables)) return false;
        BoundingBox currentBox = entity.getBoundingBox();
        if (currentBox == null) return true;

        double dx = next.getX() - current.getX();
        double dy = next.getY() - current.getY();
        double dz = next.getZ() - current.getZ();
        BoundingBox nextBox = currentBox.clone().shift(dx, dy, dz);

        int minX = (int) Math.floor(nextBox.getMinX());
        int maxX = (int) Math.floor(nextBox.getMaxX() - 1.0E-7);
        int minY = (int) Math.floor(nextBox.getMinY());
        int maxY = (int) Math.floor(nextBox.getMaxY() - 1.0E-7);
        int minZ = (int) Math.floor(nextBox.getMinZ());
        int maxZ = (int) Math.floor(nextBox.getMaxZ() - 1.0E-7);

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
                if (!openOpenables) continue;
                for (int y = minY; y <= maxY; y++) {
                    Block block = world.getBlockAt(x, y, z);
                    BlockData data = block.getBlockData();
                    if (data instanceof Openable openable && !openable.isOpen()) {
                        openable.setOpen(true);
                        block.setBlockData(data);
                    }
                }
            }
        }
        return !world.hasCollisionsIn(nextBox);
    }

    private static boolean isSafeStep(World world, Location next,
                                      boolean allowOpenables, boolean openOpenables) {
        int chunkX = next.getBlockX() >> 4;
        int chunkZ = next.getBlockZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) return false;

        Block feet = world.getBlockAt(next);
        Block head = world.getBlockAt(next.getBlockX(), next.getBlockY() + 1, next.getBlockZ());
        Block floor = world.getBlockAt(next.getBlockX(), next.getBlockY() - 1, next.getBlockZ());
        Material floorType = floor.getType();
        return canOccupy(feet, allowOpenables, openOpenables)
                && canOccupy(head, allowOpenables, openOpenables)
                && !isHazardous(feet.getType()) && !isHazardous(head.getType())
                && floorType.isSolid() && !isHazardous(floorType);
    }

    private static boolean canOccupy(Block block, boolean allowOpenables, boolean openOpenables) {
        if (block.isPassable()) return true;
        BlockData data = block.getBlockData();
        if (!(data instanceof Openable openable)) return false;
        if (openable.isOpen()) return true;
        if (openOpenables) {
            openable.setOpen(true);
            block.setBlockData(data);
            return block.isPassable() || openable.isOpen();
        }
        return allowOpenables;
    }

    private static boolean isHazardous(Material material) {
        return switch (material) {
            case LAVA, FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, SWEET_BERRY_BUSH,
                    POWDER_SNOW, CAMPFIRE, SOUL_CAMPFIRE, WITHER_ROSE, POINTED_DRIPSTONE -> true;
            default -> false;
        };
    }

    /** Drops cached routes for residents no longer present in the active roster. */
    public void retainEntities(java.util.Set<UUID> activeEntityIds) {
        routes.keySet().retainAll(activeEntityIds);
    }

    /** Clears all route state during service shutdown. */
    public void clear() {
        routes.clear();
    }
}
