package ru.raskolnpc.npc.resident;

import org.junit.jupiter.api.Test;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.mockito.ArgumentCaptor;

import java.util.UUID;

import static org.mockito.Mockito.*;

import static org.junit.jupiter.api.Assertions.*;

class ResidentMovementControllerTest {
    @Test
    void triesASafeSideStepWhenDirectPathIsBlocked() {
        World world = mock(World.class);
        UUID worldId = UUID.randomUUID();
        when(world.getUID()).thenReturn(worldId);
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);

        Block blocked = mock(Block.class);
        when(blocked.isPassable()).thenReturn(false);
        when(blocked.getType()).thenReturn(Material.AIR);
        Block air = mock(Block.class);
        when(air.isPassable()).thenReturn(true);
        when(air.getType()).thenReturn(Material.AIR);
        Block floor = mock(Block.class);
        when(floor.getType()).thenReturn(Material.STONE);

        when(world.getBlockAt(any(Location.class))).thenAnswer(invocation -> {
            Location location = invocation.getArgument(0);
            return location.getZ() == 0.0 && location.getX() > 0.5 ? blocked : air;
        });
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(invocation -> {
            int y = invocation.getArgument(1);
            return y < 64 ? floor : air;
        });

        Entity entity = mock(Entity.class);
        when(entity.getLocation()).thenReturn(new Location(world, 0, 64, 0));
        when(entity.teleport(any(Location.class))).thenReturn(true);
        Location destination = new Location(world, 5, 64, 0);

        assertTrue(new ResidentMovementController(0.8).moveTowards(entity, destination));

        ArgumentCaptor<Location> movedTo = ArgumentCaptor.forClass(Location.class);
        verify(entity).teleport(movedTo.capture());
        assertNotEquals(0.0, movedTo.getValue().getZ(), 0.0001);
    }

    @Test
    void neverInspectsBlocksInAnUnloadedChunk() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(false);
        Entity entity = mock(Entity.class);
        when(entity.getLocation()).thenReturn(new Location(world, 0, 64, 0));

        assertFalse(new ResidentMovementController(0.8).moveTowards(
                entity, new Location(world, 5, 64, 0)));
        verify(world, never()).getBlockAt(any(Location.class));
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void refusesToMoveAcrossWorldsOrLargeHeightDifferences() {
        World currentWorld = mock(World.class);
        World otherWorld = mock(World.class);
        when(currentWorld.getUID()).thenReturn(UUID.randomUUID());
        when(otherWorld.getUID()).thenReturn(UUID.randomUUID());
        Entity entity = mock(Entity.class);
        when(entity.getLocation()).thenReturn(new Location(currentWorld, 0, 64, 0));

        ResidentMovementController controller = new ResidentMovementController(0.8);
        assertFalse(controller.moveTowards(entity, new Location(otherWorld, 5, 64, 0)));
        assertFalse(controller.moveTowards(entity, new Location(currentWorld, 5, 66, 0)));
        verify(entity, never()).teleport(any(Location.class));
        verify(currentWorld, never()).getBlockAt(any(Location.class));
    }

    @Test
    void doesNotTeleportWhenThereIsNoSolidFloor() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);

        Block passable = mock(Block.class);
        when(passable.isPassable()).thenReturn(true);
        when(passable.getType()).thenReturn(Material.AIR);
        Block airFloor = mock(Block.class);
        when(airFloor.getType()).thenReturn(Material.AIR);
        when(world.getBlockAt(any(Location.class))).thenReturn(passable);
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(invocation ->
                invocation.getArgument(1, Integer.class) == 63 ? airFloor : passable);

        Entity entity = mock(Entity.class);
        when(entity.getLocation()).thenReturn(new Location(world, 0, 64, 0));

        assertFalse(new ResidentMovementController(0.8).moveTowards(
                entity, new Location(world, 5, 64, 0)));
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void refusesHazardousFloorBlocks() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);

        Block passable = mock(Block.class);
        when(passable.isPassable()).thenReturn(true);
        when(passable.getType()).thenReturn(Material.AIR);
        Block magmaFloor = mock(Block.class);
        when(magmaFloor.getType()).thenReturn(Material.MAGMA_BLOCK);
        when(world.getBlockAt(any(Location.class))).thenReturn(passable);
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(invocation ->
                invocation.getArgument(1, Integer.class) == 63 ? magmaFloor : passable);

        Entity entity = mock(Entity.class);
        when(entity.getLocation()).thenReturn(new Location(world, 0, 64, 0));

        assertFalse(new ResidentMovementController(0.8).moveTowards(
                entity, new Location(world, 5, 64, 0)));
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void refusesHazardousHeadroomEvenWhenTheBlockIsPassable() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);

        Block air = mock(Block.class);
        when(air.isPassable()).thenReturn(true);
        when(air.getType()).thenReturn(Material.AIR);
        Block fire = mock(Block.class);
        when(fire.isPassable()).thenReturn(true);
        when(fire.getType()).thenReturn(Material.FIRE);
        Block floor = mock(Block.class);
        when(floor.getType()).thenReturn(Material.STONE);
        when(world.getBlockAt(any(Location.class))).thenReturn(air);
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(invocation -> {
            int y = invocation.getArgument(1);
            return y == 65 ? fire : floor;
        });

        Entity entity = mock(Entity.class);
        when(entity.getLocation()).thenReturn(new Location(world, 0, 64, 0));

        assertFalse(new ResidentMovementController(0.8).moveTowards(
                entity, new Location(world, 5, 64, 0)));
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void acceptsBoundedPositiveMovementStep() {
        assertDoesNotThrow(() -> new ResidentMovementController(0.8));
    }

    @Test
    void rejectsNonPositiveOrExcessiveMovementStep() {
        assertThrows(IllegalArgumentException.class, () -> new ResidentMovementController(0));
        assertThrows(IllegalArgumentException.class, () -> new ResidentMovementController(-0.1));
        assertThrows(IllegalArgumentException.class, () -> new ResidentMovementController(1.6));
    }

    @Test
    void findsABoundedRouteAroundAMultiBlockObstacle() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);

        Block passable = mock(Block.class);
        when(passable.isPassable()).thenReturn(true);
        when(passable.getType()).thenReturn(Material.AIR);
        Block blocked = mock(Block.class);
        when(blocked.isPassable()).thenReturn(false);
        when(blocked.getType()).thenReturn(Material.STONE);
        Block floor = mock(Block.class);
        when(floor.getType()).thenReturn(Material.STONE);

        when(world.getBlockAt(any(Location.class))).thenAnswer(invocation -> {
            Location location = invocation.getArgument(0);
            int x = location.getBlockX();
            int z = location.getBlockZ();
            boolean blockedStart = x == 0 && Math.abs(z) <= 1;
            boolean wall = x == 1 && z >= -2 && z <= 2;
            return blockedStart || wall ? blocked : passable;
        });
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(invocation -> {
            int y = invocation.getArgument(1);
            return y == 63 ? floor : passable;
        });

        Entity entity = mock(Entity.class);
        when(entity.getUniqueId()).thenReturn(UUID.randomUUID());
        when(entity.getLocation()).thenReturn(new Location(world, 0, 64, 0));
        when(entity.teleport(any(Location.class))).thenReturn(true);

        assertTrue(new ResidentMovementController(0.8).moveTowards(
                entity, new Location(world, 5, 64, 0)));

        ArgumentCaptor<Location> movedTo = ArgumentCaptor.forClass(Location.class);
        verify(entity).teleport(movedTo.capture());
        assertNotEquals(0.0, movedTo.getValue().getZ(), 0.0001,
                "The route should begin by leaving the blocked corridor.");
    }


    @Test
    void doesNotInspectOrLoadUnloadedChunksDuringBlockedRouteSearch() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.isChunkLoaded(anyInt(), anyInt())).thenAnswer(invocation ->
                invocation.getArgument(0, Integer.class) == 0);

        Block blocked = mock(Block.class);
        when(blocked.isPassable()).thenReturn(false);
        when(blocked.getType()).thenReturn(Material.STONE);
        Block passable = mock(Block.class);
        when(passable.isPassable()).thenReturn(true);
        when(passable.getType()).thenReturn(Material.AIR);
        Block floor = mock(Block.class);
        when(floor.getType()).thenReturn(Material.STONE);

        when(world.getBlockAt(any(Location.class))).thenAnswer(invocation -> {
            Location location = invocation.getArgument(0);
            return location.getBlockX() == 15 ? blocked : passable;
        });
        when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenAnswer(invocation ->
                invocation.getArgument(1, Integer.class) == 63 ? floor : passable);

        Entity entity = mock(Entity.class);
        when(entity.getUniqueId()).thenReturn(UUID.randomUUID());
        when(entity.getLocation()).thenReturn(new Location(world, 15.0, 64.0, 0.5));

        assertFalse(new ResidentMovementController(0.8).moveTowards(
                entity, new Location(world, 25.0, 64.0, 0.5)));

        ArgumentCaptor<Location> inspected = ArgumentCaptor.forClass(Location.class);
        verify(world, atLeastOnce()).getBlockAt(inspected.capture());
        assertTrue(inspected.getAllValues().stream()
                        .allMatch(location -> location.getBlockX() < 16),
                "Route search must not inspect blocks in an unloaded neighboring chunk.");
        verify(world, atLeastOnce()).isChunkLoaded(1, 0);
        verify(entity, never()).teleport(any(Location.class));
    }
}
