package ru.raskolnpc.npc.resident;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.UUID;

/**
 * Moves AI-disabled resident entities in small, collision-checked teleport steps.
 * A bounded local A* search is used only when direct and lateral movement are blocked.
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
        private int index;

        private CachedRoute(UUID worldId, int targetX, int targetZ, List<Location> waypoints) {
            this.worldId = worldId;
            this.targetX = targetX;
            this.targetZ = targetZ;
            this.waypoints = waypoints;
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

        double directionX = dx / distance;
        double directionZ = dz / distance;
        double travel = Math.min(stepSize, distance);
        Location direct = step(current, directionX * travel, directionZ * travel);
        if (isSafeStep(world, direct)) {
            routes.remove(entity.getUniqueId());
            return entity.teleport(direct);
        }

        // Preserve the cheap single-obstacle sidestep before invoking route search.
        double forward = Math.min(travel, stepSize * 0.5);
        double lateral = Math.min(stepSize, 0.75);
        Location left = step(current,
                directionX * forward - directionZ * lateral,
                directionZ * forward + directionX * lateral);
        if (isSafeStep(world, left) && entity.teleport(left)) {
            routes.remove(entity.getUniqueId());
            return true;
        }

        Location right = step(current,
                directionX * forward + directionZ * lateral,
                directionZ * forward - directionX * lateral);
        if (isSafeStep(world, right) && entity.teleport(right)) {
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
            route = findRoute(current, destination, world);
            if (route == null) {
                routes.remove(entityId);
                return false;
            }
            routes.put(entityId, route);
        }

        while (route.index < route.waypoints.size()) {
            Location waypoint = route.waypoints.get(route.index);
            double wx = waypoint.getX() - current.getX();
            double wz = waypoint.getZ() - current.getZ();
            double distance = Math.sqrt(wx * wx + wz * wz);
            if (distance <= 0.25) {
                route.index++;
                continue;
            }
            Location next = step(current,
                    wx / distance * Math.min(stepSize, distance),
                    wz / distance * Math.min(stepSize, distance));
            if (!isSafeStep(world, next)) {
                routes.remove(entityId);
                return false;
            }
            boolean moved = entity.teleport(next);
            if (!moved) routes.remove(entityId);
            return moved;
        }
        routes.remove(entityId);
        return false;
    }

    /** Inspects at most MAX_SEARCH_NODES cells and never reads an unloaded chunk. */
    private CachedRoute findRoute(Location current, Location destination, World world) {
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
                if (!isSafeStep(world, candidate)) continue;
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

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    private static Location step(Location current, double dx, double dz) {
        Location next = current.clone().add(dx, 0.0, dz);
        next.setYaw(current.getYaw());
        next.setPitch(current.getPitch());
        return next;
    }

    private static boolean isSafeStep(World world, Location next) {
        int chunkX = next.getBlockX() >> 4;
        int chunkZ = next.getBlockZ() >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) return false;

        Block feet = world.getBlockAt(next);
        Block head = world.getBlockAt(next.getBlockX(), next.getBlockY() + 1, next.getBlockZ());
        Block floor = world.getBlockAt(next.getBlockX(), next.getBlockY() - 1, next.getBlockZ());
        Material feetType = feet.getType();
        Material headType = head.getType();
        Material floorType = floor.getType();
        return feet.isPassable() && head.isPassable()
                && !isHazardous(feetType) && !isHazardous(headType)
                && floorType.isSolid() && !isHazardous(floorType);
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