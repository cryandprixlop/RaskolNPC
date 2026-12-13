package ru.raskolnpc.npc.resident;

import com.destroystokyo.paper.entity.Pathfinder;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Openable;
import org.bukkit.entity.Mob;
import org.bukkit.util.BoundingBox;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class ResidentMovementControllerNativePathTest {
    @Test
    void followsPaperPathAndTurnsTowardItsActualDirection() {
        World world = safeWorld();
        Mob mob = mock(Mob.class);
        Pathfinder pathfinder = mock(Pathfinder.class);
        Pathfinder.PathResult path = mock(Pathfinder.PathResult.class);
        Location current = new Location(world, 0.5, 64.0, 0.5);
        Location waypoint = new Location(world, 3.5, 64.0, 0.5);

        when(mob.getUniqueId()).thenReturn(UUID.randomUUID());
        when(mob.getLocation()).thenReturn(current);
        when(mob.getPathfinder()).thenReturn(pathfinder);
        when(pathfinder.findPath(any(Location.class))).thenReturn(path);
        when(path.canReachFinalPoint()).thenReturn(true);
        when(path.getNextPointIndex()).thenReturn(0);
        when(path.getPoints()).thenReturn(List.of(waypoint));
        when(mob.teleport(any(Location.class))).thenReturn(true);

        assertTrue(new ResidentMovementController(0.8).moveTowards(
                mob, new Location(world, 4.5, 64.0, 0.5)));

        verify(pathfinder).setCanOpenDoors(true);
        verify(pathfinder).setCanPassDoors(true);
        var moved = org.mockito.ArgumentCaptor.forClass(Location.class);
        verify(mob).teleport(moved.capture());
        assertEquals(-90.0f, moved.getValue().getYaw(), 0.01f);
    }

    @Test
    void opensClosedDoorOrFenceGateOnTheRoute() {
        World world = safeWorld();
        Mob mob = mock(Mob.class);
        Pathfinder pathfinder = mock(Pathfinder.class);
        Pathfinder.PathResult path = mock(Pathfinder.PathResult.class);
        Block gate = mock(Block.class);
        Openable openable = mock(Openable.class);
        Location current = new Location(world, 0.5, 64.0, 0.5);
        Location waypoint = new Location(world, 1.5, 64.0, 0.5);

        when(mob.getUniqueId()).thenReturn(UUID.randomUUID());
        when(mob.getLocation()).thenReturn(current);
        when(mob.getPathfinder()).thenReturn(pathfinder);
        when(pathfinder.findPath(any(Location.class))).thenReturn(path);
        when(path.canReachFinalPoint()).thenReturn(true);
        when(path.getNextPointIndex()).thenReturn(0);
        when(path.getPoints()).thenReturn(List.of(waypoint));
        when(mob.teleport(any(Location.class))).thenReturn(true);

        when(world.getBlockAt(any(Location.class))).thenAnswer(invocation -> {
            Location location = invocation.getArgument(0);
            return location.getBlockX() == 1 ? gate : passableBlock();
        });
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(invocation -> {
            int y = invocation.getArgument(1);
            return y == 63 ? solidFloor() : passableBlock();
        });
        when(gate.isPassable()).thenReturn(false, true);
        when(gate.getType()).thenReturn(Material.OAK_DOOR);
        when(gate.getBlockData()).thenReturn(openable);
        when(openable.isOpen()).thenReturn(false, true);

        assertTrue(new ResidentMovementController(0.8).moveTowards(
                mob, new Location(world, 2.5, 64.0, 0.5)));

        verify(openable).setOpen(true);
        verify(gate).setBlockData(openable);
        verify(mob).teleport(any(Location.class));
    }

    @Test
    void refusesToTeleportWhenTheFullVillagerHitboxWouldClipIntoAWall() {
        World world = safeWorld();
        Mob mob = mock(Mob.class);
        Pathfinder pathfinder = mock(Pathfinder.class);
        Pathfinder.PathResult path = mock(Pathfinder.PathResult.class);
        Location current = new Location(world, 0.5, 64.0, 0.5);
        Location waypoint = new Location(world, 3.5, 64.0, 0.5);

        when(mob.getUniqueId()).thenReturn(UUID.randomUUID());
        when(mob.getLocation()).thenReturn(current);
        when(mob.getBoundingBox()).thenReturn(
                new BoundingBox(0.2, 64.0, 0.2, 0.8, 65.8, 0.8));
        when(mob.getPathfinder()).thenReturn(pathfinder);
        when(pathfinder.findPath(any(Location.class))).thenReturn(path);
        when(path.canReachFinalPoint()).thenReturn(true);
        when(path.getNextPointIndex()).thenReturn(0);
        when(path.getPoints()).thenReturn(List.of(waypoint));
        when(world.hasCollisionsIn(any(BoundingBox.class))).thenReturn(true);

        assertFalse(new ResidentMovementController(0.8).moveTowards(
                mob, new Location(world, 4.5, 64.0, 0.5)));

        verify(world, atLeastOnce()).hasCollisionsIn(any(BoundingBox.class));
        verify(mob, never()).teleport(any(Location.class));
    }

    @Test
    void replansNativeRouteAroundAnObstacleThatBlocksTheFullVillagerHitbox() {
        World world = safeWorld();
        Mob mob = mock(Mob.class);
        Pathfinder pathfinder = mock(Pathfinder.class);
        Pathfinder.PathResult path = mock(Pathfinder.PathResult.class);
        Location current = new Location(world, 0.5, 64.0, 0.5);
        Location waypoint = new Location(world, 3.5, 64.0, 0.5);

        when(mob.getUniqueId()).thenReturn(UUID.randomUUID());
        when(mob.getLocation()).thenReturn(current);
        when(mob.getBoundingBox()).thenReturn(
                new BoundingBox(0.2, 64.0, 0.2, 0.8, 65.8, 0.8));
        when(mob.getPathfinder()).thenReturn(pathfinder);
        when(pathfinder.findPath(any(Location.class))).thenReturn(path);
        when(path.canReachFinalPoint()).thenReturn(true);
        when(path.getNextPointIndex()).thenReturn(0);
        when(path.getPoints()).thenReturn(List.of(waypoint));
        when(world.hasCollisionsIn(any(BoundingBox.class))).thenAnswer(invocation -> {
            BoundingBox box = invocation.getArgument(0);
            double centerX = (box.getMinX() + box.getMaxX()) / 2.0;
            double centerZ = (box.getMinZ() + box.getMaxZ()) / 2.0;
            return (centerX > 1.0 && centerX < 2.0 && centerZ < 1.0)
                    || centerZ < 0.0;
        });
        when(mob.teleport(any(Location.class))).thenReturn(true);

        assertTrue(new ResidentMovementController(0.8).moveTowards(
                mob, new Location(world, 4.5, 64.0, 0.5)));

        var moved = org.mockito.ArgumentCaptor.forClass(Location.class);
        verify(mob).teleport(moved.capture());
        assertTrue(moved.getValue().getX() < 1.0 || moved.getValue().getZ() > current.getZ(),
                "The fallback route should move around the blocked corridor.");
    }

    private static World safeWorld() {
        World world = mock(World.class);
        Block passable = passableBlock();
        Block floor = solidFloor();
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
        when(world.getBlockAt(any(Location.class))).thenReturn(passable);
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(invocation ->
                invocation.getArgument(1, Integer.class) == 63 ? floor : passable);
        return world;
    }

    private static Block passableBlock() {
        Block block = mock(Block.class);
        when(block.isPassable()).thenReturn(true);
        when(block.getType()).thenReturn(Material.AIR);
        return block;
    }

    private static Block solidFloor() {
        Block block = mock(Block.class);
        when(block.getType()).thenReturn(Material.STONE);
        return block;
    }
}
