package ru.raskolnpc.guard;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.Material;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import ru.raskolnpc.guard.model.GuardOrder;
import ru.raskolnpc.integration.RelationshipPolicy;
import ru.raskolnpc.npc.entity.NpcEntityManager;
import ru.raskolnpc.npc.entity.NpcSpawnLocation;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.model.NpcType;
import ru.raskolnpc.npc.registry.NpcRegistry;
import ru.raskolnpc.storage.GuardOrderRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import org.mockito.ArgumentCaptor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class GuardOrderControllerTest {
    @Test
    void rejectsUnsafeGroundAndHazardsForGuardMovement() {
        assertTrue(GuardOrderController.isSafeGround(
                org.bukkit.Material.AIR, org.bukkit.Material.AIR, org.bukkit.Material.STONE));
        assertFalse(GuardOrderController.isSafeGround(
                org.bukkit.Material.AIR, org.bukkit.Material.AIR, org.bukkit.Material.AIR));
        assertFalse(GuardOrderController.isSafeGround(
                org.bukkit.Material.AIR, org.bukkit.Material.AIR, org.bukkit.Material.MAGMA_BLOCK));
        assertFalse(GuardOrderController.isSafeGround(
                org.bukkit.Material.FIRE, org.bukkit.Material.AIR, org.bukkit.Material.STONE));
        assertFalse(GuardOrderController.isSafeGround(
                org.bukkit.Material.AIR, org.bukkit.Material.POWDER_SNOW, org.bukkit.Material.STONE));
    }


    private ServerMock server;
    private org.bukkit.plugin.Plugin plugin;
    private World world;
    private NpcRegistry registry;
    private NpcEntityManager entities;
    private LivingEntity entity;
    private GuardOrderService orders;
    private NpcRecord guard;

    @BeforeEach
    void setUp() {
        server = MockBukkit.mock();
        plugin = MockBukkit.createMockPlugin();
        world = server.addSimpleWorld("guard-order-controller");
        world.loadChunk(0, 0);
        registry = new NpcRegistry();
        guard = NpcRecord.create(NpcType.GUARD, "Guard", null, "town", "nation", "{}")
                .withEntityBinding(UUID.randomUUID(),
                        NpcSpawnLocation.from(new Location(world, 0.5, 64, 0.5)));
        registry.put(guard);

        entity = mock(LivingEntity.class);
        when(entity.getUniqueId()).thenReturn(guard.entityUuid());
        when(entity.isValid()).thenReturn(true);
        when(entity.isDead()).thenReturn(false);
        when(entity.getLocation()).thenReturn(new Location(world, 0.5, 64, 0.5));
        entities = mock(NpcEntityManager.class);
        when(entities.find(guard.id())).thenReturn(Optional.of(entity));
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of()));
        orders = new GuardOrderService(registry, repository);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void startLoadsPersistedOrdersBeforeStartingMovementScheduler() {
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.DEFEND,
                List.of(point(5.5)), UUID.randomUUID(), 100L);
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        GuardOrderService persistedOrders = new GuardOrderService(registry, repository);
        GuardOrderController controller =
                createController(plugin, registry, entities, persistedOrders, 4, 0.6);

        controller.start().join();
        server.getScheduler().performTicks(20);

        verify(repository).findAll();
        verify(entity).teleport(any(Location.class));
        controller.stop();
    }

    @Test
    void startFailsWhenPersistedGuardOrdersCannotBeLoaded() {
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        when(repository.findAll()).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("SQLite unavailable")));
        GuardOrderService failingOrders = new GuardOrderService(registry, repository);
        GuardOrderController controller =
                createController(plugin, registry, entities, failingOrders, 4, 0.6);

        CompletableFuture<Void> started = controller.start();

        assertTrue(started.isCompletedExceptionally());
        assertThrows(java.util.concurrent.CompletionException.class, started::join);
    }

    @Test
    void patrolMovesInSmallStepsTowardLoadedWaypoint() {
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(point(5.5), point(10.5)), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        assertEquals(1, orders.loadAll().join());

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(entity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() > 0.5);
        assertTrue(destination.getValue().getX() <= 1.11);
        assertEquals(world.getUID(), destination.getValue().getWorld().getUID());
    }

    @Test
    void advancesTowardUnloadedDestinationWithoutLoadingItsChunk() {
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.DEFEND,
                List.of(new GuardOrder.Waypoint(world.getUID(), 40.5, 64, 0.5, 0, 0)),
                UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.tick();

        assertFalse(world.isChunkLoaded(2, 0));
        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(entity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() > 0.5);
        assertTrue(destination.getValue().getX() < 16.0);
        assertFalse(world.isChunkLoaded(2, 0));
    }

    @Test
    void holdPositionDoesNotMoveGuard() {
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.HOLD_POSITION,
                List.of(), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.tick();

        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void sidestepsAroundASingleBlockedMovementStep() {
        world.getBlockAt(1, 64, 0).setType(Material.STONE);
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(point(5.5), point(10.5)), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.setPassabilityCheck(location -> location.getBlockX() != 1);
        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(entity).teleport(destination.capture());
        assertEquals(0.5, destination.getValue().getX(), 0.001);
        assertTrue(destination.getValue().getZ() > 0.5);
    }

    @Test
    void findsBoundedRouteAroundMultiBlockObstacleWhenBothSidestepsAreBlocked() {
        world.loadChunk(-1, 0);
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(point(5.5), point(10.5)), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.setPassabilityCheck(location -> {
            int x = location.getBlockX();
            int z = location.getBlockZ();
            boolean wall = x == 1 && z >= -1 && z <= 1;
            boolean blockedApproach = x == 0 && (z == -1 || z == 1);
            return !wall && !blockedApproach;
        });

        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(entity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() < 0.5,
                "guard should take the first waypoint of a route around the blocked approach");
        assertEquals(0.5, destination.getValue().getZ(), 0.001);
    }

    @Test
    void pursuesOnlyVerifiedHostileRegisteredNpcWithinConfiguredRadius() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        LivingEntity hostileEntity = mock(LivingEntity.class);
        NpcRecord hostile = NpcRecord.create(
                NpcType.GUARD, "Hostile", null, "enemy-town", "enemy-nation", "{}");
        registerActiveHostile(hostile, hostileEntity);

        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(hostileEntity));
        when(hostileEntity.isValid()).thenReturn(true);
        when(hostileEntity.isDead()).thenReturn(false);
        when(hostileEntity.getWorld()).thenReturn(world);
        when(hostileEntity.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));
        when(entities.getNpcId(hostileEntity)).thenReturn(Optional.of(hostile.id()));

        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder hold = new GuardOrder(guard.id(), GuardOrder.Type.HOLD_POSITION,
                List.of(), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(hold)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() > origin.getX());
        assertTrue(destination.getValue().getX() <= 1.11);
    }

    @Test
    void skipsNearestHostileOutsideHiringTerritoryAndPursuesEligibleTarget() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        LivingEntity outsideTarget = mock(LivingEntity.class);
        LivingEntity insideTarget = mock(LivingEntity.class);
        NpcRecord outsideRecord = NpcRecord.create(
                NpcType.GUARD, "Outside hostile", null, "enemy-town", "enemy-nation", "{}");
        NpcRecord insideRecord = NpcRecord.create(
                NpcType.GUARD, "Inside hostile", null, "enemy-town-2", "enemy-nation-2", "{}");
        registerActiveHostile(outsideRecord, outsideTarget);
        registerActiveHostile(insideRecord, insideTarget);

        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(outsideTarget, insideTarget));
        for (LivingEntity candidate : List.of(outsideTarget, insideTarget)) {
            when(candidate.isValid()).thenReturn(true);
            when(candidate.isDead()).thenReturn(false);
            when(candidate.getWorld()).thenReturn(world);
        }
        when(outsideTarget.getLocation()).thenReturn(new Location(world, 0.5, 64, 1.5));
        when(insideTarget.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));
        when(entities.getNpcId(outsideTarget)).thenReturn(Optional.of(outsideRecord.id()));
        when(entities.getNpcId(insideTarget)).thenReturn(Optional.of(insideRecord.id()));

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.setTerritoryAccess((location, nationId) ->
                "nation".equals(nationId) && location.getZ() < 1.0);

        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() > origin.getX(),
                "guard should pursue the eligible target inside its hiring nation");
        assertEquals(origin.getZ(), destination.getValue().getZ(), 0.001);
    }

    @Test
    void pursuesNearestOfMultipleVerifiedHostileTargets() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        LivingEntity fartherHostile = mock(LivingEntity.class);
        LivingEntity nearerHostile = mock(LivingEntity.class);
        NpcRecord fartherRecord = NpcRecord.create(
                NpcType.GUARD, "Farther hostile", null, "enemy-town", "enemy-nation", "{}");
        NpcRecord nearerRecord = NpcRecord.create(
                NpcType.GUARD, "Nearer hostile", null, "enemy-town", "enemy-nation", "{}");
        registerActiveHostile(fartherRecord, fartherHostile);
        registerActiveHostile(nearerRecord, nearerHostile);

        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(fartherHostile, nearerHostile));
        for (LivingEntity candidate : List.of(fartherHostile, nearerHostile)) {
            when(candidate.isValid()).thenReturn(true);
            when(candidate.isDead()).thenReturn(false);
            when(candidate.getWorld()).thenReturn(world);
        }
        when(fartherHostile.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(nearerHostile.getLocation()).thenReturn(new Location(world, 0.5, 64, 2.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));
        when(entities.getNpcId(fartherHostile)).thenReturn(Optional.of(fartherRecord.id()));
        when(entities.getNpcId(nearerHostile)).thenReturn(Optional.of(nearerRecord.id()));

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity).teleport(destination.capture());
        assertEquals(origin.getX(), destination.getValue().getX(), 0.001,
                "guard should move toward the nearer target rather than the farther target");
        assertTrue(destination.getValue().getZ() > origin.getZ());
    }

    @Test
    void pursuesVerifiedHostileNpcEvenWhenGuardHasNoAssignedOrder() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        LivingEntity hostileEntity = mock(LivingEntity.class);
        NpcRecord hostile = NpcRecord.create(
                NpcType.GUARD, "Hostile", null, "enemy-town", "enemy-nation", "{}");
        registerActiveHostile(hostile, hostileEntity);

        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(hostileEntity));
        when(hostileEntity.isValid()).thenReturn(true);
        when(hostileEntity.isDead()).thenReturn(false);
        when(hostileEntity.getWorld()).thenReturn(world);
        when(hostileEntity.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));
        when(entities.getNpcId(hostileEntity)).thenReturn(Optional.of(hostile.id()));

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() > origin.getX());
        assertTrue(destination.getValue().getX() <= 1.11);
    }

    @Test
    void doesNotPursueUnknownOrUnregisteredTargets() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        LivingEntity unknownEntity = mock(LivingEntity.class);
        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(unknownEntity));
        when(unknownEntity.isValid()).thenReturn(true);
        when(unknownEntity.isDead()).thenReturn(false);
        when(unknownEntity.getWorld()).thenReturn(world);
        when(unknownEntity.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));
        when(entities.getNpcId(unknownEntity)).thenReturn(Optional.empty());

        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder patrol = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 5.5, 0, 0),
                        new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 10.5, 0, 0)),
                UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(patrol)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity).teleport(destination.capture());
        assertEquals(origin.getX(), destination.getValue().getX(), 0.001);
        assertTrue(destination.getValue().getZ() > origin.getZ());
    }


    @Test
    void pursuesPlayerOnlyWhenTownySubjectIsVerifiedHostile() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        Player enemyPlayer = mock(Player.class);
        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.isDead()).thenReturn(false);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0)).thenReturn(List.of(enemyPlayer));
        when(enemyPlayer.isValid()).thenReturn(true);
        when(enemyPlayer.isDead()).thenReturn(false);
        when(enemyPlayer.getWorld()).thenReturn(world);
        when(enemyPlayer.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6);
        controller.setPursuitPolicy(policy, 8.0, player ->
                Optional.of(new RelationshipPolicy.Subject(
                        player.getUniqueId(), "enemy-town", "enemy-nation")));
        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() > origin.getX());
    }

    @Test
    void resumesDurablePatrolWhenTargetLosesHostileStatus() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        LivingEntity hostileEntity = mock(LivingEntity.class);
        NpcRecord hostile = NpcRecord.create(
                NpcType.GUARD, "Hostile", null, "enemy-town", "enemy-nation", "{}");
        registerActiveHostile(hostile, hostileEntity);

        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(hostileEntity));
        when(hostileEntity.isValid()).thenReturn(true);
        when(hostileEntity.isDead()).thenReturn(false);
        when(hostileEntity.getWorld()).thenReturn(world);
        when(hostileEntity.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));
        when(entities.getNpcId(hostileEntity)).thenReturn(Optional.of(hostile.id()));

        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder patrol = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 5.5, 0, 0),
                        new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 10.5, 0, 0)),
                UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(patrol)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        java.util.concurrent.atomic.AtomicReference<RelationshipPolicy.DiplomacyRelation> relation =
                new java.util.concurrent.atomic.AtomicReference<>(
                        RelationshipPolicy.DiplomacyRelation.HOSTILE);
        RelationshipPolicy policy = new RelationshipPolicy((first, second) -> relation.get());
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);

        controller.tick();
        relation.set(RelationshipPolicy.DiplomacyRelation.NEUTRAL);
        controller.tick();

        ArgumentCaptor<Location> destinations = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity, times(2)).teleport(destinations.capture());
        assertTrue(destinations.getAllValues().get(0).getX() > origin.getX(),
                "first movement should pursue the hostile target");
        assertTrue(destinations.getAllValues().get(1).getZ() > origin.getZ(),
                "second movement should resume the persisted patrol order");
    }

    @Test
    void resumesDefendPostWhenHostileThreatBecomesNeutral() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        LivingEntity hostileEntity = mock(LivingEntity.class);
        NpcRecord hostile = NpcRecord.create(
                NpcType.GUARD, "Hostile", null, "enemy-town", "enemy-nation", "{}");
        registerActiveHostile(hostile, hostileEntity);

        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.isDead()).thenReturn(false);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(hostileEntity));
        when(hostileEntity.isValid()).thenReturn(true);
        when(hostileEntity.isDead()).thenReturn(false);
        when(hostileEntity.getWorld()).thenReturn(world);
        when(hostileEntity.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));
        when(entities.getNpcId(hostileEntity)).thenReturn(Optional.of(hostile.id()));

        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder defend = new GuardOrder(guard.id(), GuardOrder.Type.DEFEND,
                List.of(new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 8.5, 0, 0)),
                UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(defend)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        java.util.concurrent.atomic.AtomicReference<RelationshipPolicy.DiplomacyRelation> relation =
                new java.util.concurrent.atomic.AtomicReference<>(
                        RelationshipPolicy.DiplomacyRelation.HOSTILE);
        RelationshipPolicy policy = new RelationshipPolicy((first, second) -> relation.get());
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);

        controller.tick();
        relation.set(RelationshipPolicy.DiplomacyRelation.NEUTRAL);
        controller.tick();

        ArgumentCaptor<Location> destinations = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity, times(2)).teleport(destinations.capture());
        assertTrue(destinations.getAllValues().get(0).getX() > origin.getX(),
                "first movement should pursue the verified hostile target");
        assertTrue(destinations.getAllValues().get(1).getZ() > origin.getZ(),
                "second movement should resume the persisted defend post");
    }

    @Test
    void doesNotPursueDeadRegisteredTarget() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        LivingEntity deadEntity = mock(LivingEntity.class);
        NpcRecord hostile = NpcRecord.create(
                NpcType.GUARD, "Dead target", null, "enemy-town", "enemy-nation", "{}");
        registry.register(hostile);

        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(deadEntity));
        when(deadEntity.isValid()).thenReturn(true);
        when(deadEntity.isDead()).thenReturn(true);
        when(deadEntity.getWorld()).thenReturn(world);
        when(deadEntity.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));
        when(entities.getNpcId(deadEntity)).thenReturn(Optional.of(hostile.id()));

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.tick();

        verify(guardEntity, never()).teleport(any(Location.class));
    }


    @Test
    void failsClosedWhenTerritoryLookupThrowsDuringMovement() {
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(point(5.5), point(10.5)), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.setTerritoryAccess((location, nationId) -> {
            throw new IllegalStateException("Towny lookup unavailable");
        });

        assertDoesNotThrow(controller::tick);
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void deadGuardDoesNotMoveOrPursue() {
        when(entity.isDead()).thenReturn(true);
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder patrol = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(point(5.5), point(10.5)), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(patrol)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.tick();

        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void returnOrderMovesGuardTowardItsPersistedSpawnPost() {
        when(entity.getLocation()).thenReturn(new Location(world, 2.5, 64, 0.5));
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.RETURN_TO_POST,
                List.of(), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(entity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() < 2.5);
        assertTrue(destination.getValue().getX() >= 1.89);
        assertEquals(world.getUID(), destination.getValue().getWorld().getUID());
    }

    @Test
    void doesNotUseSidestepWhenItWouldCrossTheHiringNationBoundary() {
        world.getBlockAt(1, 64, 0).setType(Material.STONE);
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(point(5.5), point(10.5)), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.setPassabilityCheck(location -> location.getBlockX() != 1);
        controller.setTerritoryAccess((location, nationId) ->
                "nation".equals(nationId) && Math.abs(location.getZ() - 0.5) < 0.05);

        controller.tick();

        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void failsClosedWhenDiplomacyLookupThrowsDuringPursuit() {
        LivingEntity hostileEntity = mock(LivingEntity.class);
        NpcRecord hostile = NpcRecord.create(
                NpcType.GUARD, "Hostile", null, "enemy-town", "enemy-nation", "{}");
        registry.register(hostile);
        when(hostileEntity.isValid()).thenReturn(true);
        when(hostileEntity.isDead()).thenReturn(false);
        when(hostileEntity.getWorld()).thenReturn(world);
        when(hostileEntity.getLocation()).thenReturn(new Location(world, 2.5, 64, 0.5));
        when(entity.getNearbyEntities(8.0, 8.0, 8.0)).thenReturn(List.of(hostileEntity));
        when(entities.getNpcId(hostileEntity)).thenReturn(Optional.of(hostile.id()));

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> { throw new IllegalStateException("Diplomacy unavailable"); });
        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6, policy, 8.0);

        assertDoesNotThrow(controller::tick);
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void failsClosedWhenPlayerMembershipResolverThrowsDuringPursuit() {
        Player hostilePlayer = mock(Player.class);
        when(hostilePlayer.isValid()).thenReturn(true);
        when(hostilePlayer.isDead()).thenReturn(false);
        when(hostilePlayer.getWorld()).thenReturn(world);
        when(hostilePlayer.getLocation()).thenReturn(new Location(world, 2.5, 64, 0.5));
        when(entity.getNearbyEntities(8.0, 8.0, 8.0)).thenReturn(List.of(hostilePlayer));
        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.setPursuitPolicy(policy, 8.0, player -> {
            throw new IllegalStateException("Towny membership unavailable");
        });

        assertDoesNotThrow(controller::tick);
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void failsClosedWhenDiplomacyProviderThrowsLinkageErrorDuringPursuit() {
        LivingEntity hostileEntity = mock(LivingEntity.class);
        NpcRecord hostile = NpcRecord.create(
                NpcType.GUARD, "Hostile", null, "enemy-town", "enemy-nation", "{}");
        registry.register(hostile);
        when(hostileEntity.isValid()).thenReturn(true);
        when(hostileEntity.isDead()).thenReturn(false);
        when(hostileEntity.getWorld()).thenReturn(world);
        when(hostileEntity.getLocation()).thenReturn(new Location(world, 2.5, 64, 0.5));
        when(entity.getNearbyEntities(8.0, 8.0, 8.0)).thenReturn(List.of(hostileEntity));
        when(entities.getNpcId(hostileEntity)).thenReturn(Optional.of(hostile.id()));

        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> { throw new NoSuchMethodError("Towny API mismatch"); });
        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6, policy, 8.0);

        assertDoesNotThrow(controller::tick);
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void failsClosedWhenPlayerResolverThrowsLinkageErrorDuringPursuit() {
        Player hostilePlayer = mock(Player.class);
        when(hostilePlayer.isValid()).thenReturn(true);
        when(hostilePlayer.isDead()).thenReturn(false);
        when(hostilePlayer.getWorld()).thenReturn(world);
        when(hostilePlayer.getLocation()).thenReturn(new Location(world, 2.5, 64, 0.5));
        when(entity.getNearbyEntities(8.0, 8.0, 8.0)).thenReturn(List.of(hostilePlayer));
        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.setPursuitPolicy(policy, 8.0, player -> {
            throw new NoSuchMethodError("Towny membership API mismatch");
        });

        assertDoesNotThrow(controller::tick);
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void failsClosedWhenTerritoryProviderThrowsLinkageErrorDuringMovement() {
        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder order = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(point(5.5), point(10.5)), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(order)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.setTerritoryAccess((location, nationId) -> {
            throw new NoSuchMethodError("Territory API mismatch");
        });

        assertDoesNotThrow(controller::tick);
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void resumesPersistedPatrolWhenVerifiedHostilePlayerLeavesTownyRoster() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        Player hostilePlayer = mock(Player.class);
        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.isDead()).thenReturn(false);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(hostilePlayer));
        when(hostilePlayer.isValid()).thenReturn(true);
        when(hostilePlayer.isDead()).thenReturn(false);
        when(hostilePlayer.getWorld()).thenReturn(world);
        when(hostilePlayer.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));

        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder patrol = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 5.5, 0, 0),
                        new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 10.5, 0, 0)),
                UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(patrol)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        java.util.concurrent.atomic.AtomicReference<Optional<RelationshipPolicy.Subject>> subject =
                new java.util.concurrent.atomic.AtomicReference<>(Optional.of(
                        new RelationshipPolicy.Subject(UUID.randomUUID(), "enemy-town", "enemy-nation")));
        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.setPursuitPolicy(policy, 8.0, player -> subject.get());

        controller.tick();
        subject.set(Optional.empty());
        controller.tick();

        ArgumentCaptor<Location> destinations = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity, times(2)).teleport(destinations.capture());
        assertTrue(destinations.getAllValues().get(0).getX() > origin.getX(),
                "first movement should pursue the verified hostile player");
        assertTrue(destinations.getAllValues().get(1).getZ() > origin.getZ(),
                "second movement should resume the persisted patrol after roster resolution is lost");
    }

    @Test
    void resumesReturnToPostWhenVerifiedHostilePlayerLeavesTownyRoster() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        Player hostilePlayer = mock(Player.class);
        Location origin = new Location(world, 2.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.isDead()).thenReturn(false);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(hostilePlayer));
        when(hostilePlayer.isValid()).thenReturn(true);
        when(hostilePlayer.isDead()).thenReturn(false);
        when(hostilePlayer.getWorld()).thenReturn(world);
        when(hostilePlayer.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));

        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder returnOrder = new GuardOrder(guard.id(), GuardOrder.Type.RETURN_TO_POST,
                List.of(), UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(returnOrder)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        java.util.concurrent.atomic.AtomicReference<Optional<RelationshipPolicy.Subject>> subject =
                new java.util.concurrent.atomic.AtomicReference<>(Optional.of(
                        new RelationshipPolicy.Subject(UUID.randomUUID(), "enemy-town", "enemy-nation")));
        RelationshipPolicy policy = new RelationshipPolicy(
                (first, second) -> RelationshipPolicy.DiplomacyRelation.HOSTILE);
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.setPursuitPolicy(policy, 8.0, player -> subject.get());

        controller.tick();
        subject.set(Optional.empty());
        controller.tick();

        ArgumentCaptor<Location> destinations = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity, times(2)).teleport(destinations.capture());
        assertTrue(destinations.getAllValues().get(0).getX() > origin.getX(),
                "first movement should pursue the verified hostile player");
        assertTrue(destinations.getAllValues().get(1).getX() < origin.getX(),
                "second movement should resume the persisted return-to-post order");
    }

    @Test
    void resumesPersistedPatrolWhenVerifiedTownyPlayerBecomesNeutral() {
        LivingEntity guardEntity = mock(LivingEntity.class);
        when(guardEntity.getUniqueId()).thenReturn(guard.entityUuid());
        Player hostilePlayer = mock(Player.class);
        Location origin = new Location(world, 0.5, 64, 0.5);
        when(guardEntity.isValid()).thenReturn(true);
        when(guardEntity.isDead()).thenReturn(false);
        when(guardEntity.getLocation()).thenReturn(origin);
        when(guardEntity.getNearbyEntities(8.0, 8.0, 8.0))
                .thenReturn(List.of(hostilePlayer));
        when(hostilePlayer.isValid()).thenReturn(true);
        when(hostilePlayer.isDead()).thenReturn(false);
        when(hostilePlayer.getWorld()).thenReturn(world);
        when(hostilePlayer.getLocation()).thenReturn(new Location(world, 5.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(guardEntity));

        GuardOrderRepository repository = mock(GuardOrderRepository.class);
        GuardOrder patrol = new GuardOrder(guard.id(), GuardOrder.Type.PATROL,
                List.of(new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 5.5, 0, 0),
                        new GuardOrder.Waypoint(world.getUID(), 0.5, 64, 10.5, 0, 0)),
                UUID.randomUUID(), 100L);
        when(repository.findAll()).thenReturn(CompletableFuture.completedFuture(List.of(patrol)));
        orders = new GuardOrderService(registry, repository);
        orders.loadAll().join();

        java.util.concurrent.atomic.AtomicReference<RelationshipPolicy.DiplomacyRelation> relation =
                new java.util.concurrent.atomic.AtomicReference<>(
                        RelationshipPolicy.DiplomacyRelation.HOSTILE);
        RelationshipPolicy policy = new RelationshipPolicy((first, second) -> relation.get());
        GuardOrderController controller = createController(
                plugin, registry, entities, orders, 4, 0.6, policy, 8.0);
        controller.setPursuitPolicy(policy, 8.0, player ->
                Optional.of(new RelationshipPolicy.Subject(
                        player.getUniqueId(), "enemy-town", "enemy-nation")));

        controller.tick();
        relation.set(RelationshipPolicy.DiplomacyRelation.NEUTRAL);
        controller.tick();

        ArgumentCaptor<Location> destinations = ArgumentCaptor.forClass(Location.class);
        verify(guardEntity, times(2)).teleport(destinations.capture());
        assertTrue(destinations.getAllValues().get(0).getX() > origin.getX(),
                "first movement should pursue the verified hostile Towny player");
        assertTrue(destinations.getAllValues().get(1).getZ() > origin.getZ(),
                "second movement should resume patrol when the player becomes neutral");
    }

    private GuardOrder.Waypoint point(double x) {
        return new GuardOrder.Waypoint(world.getUID(), x, 64, 0.5, 0, 0);
    }
    @Test
    void lowMoraleGuardRetreatsTowardItsPersistedPostInsteadOfPursuingEnemies() {
        when(entity.getLocation()).thenReturn(new Location(world, 3.5, 64, 0.5));
        GuardMoraleService morale = mock(GuardMoraleService.class);
        when(morale.isRetreating(guard.id())).thenReturn(true);

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.setMoraleService(morale);

        controller.tick();

        ArgumentCaptor<Location> destination = ArgumentCaptor.forClass(Location.class);
        verify(entity).teleport(destination.capture());
        assertTrue(destination.getValue().getX() < 3.5);
        assertEquals(world.getUID(), destination.getValue().getWorld().getUID());
        verify(entity, never()).getNearbyEntities(anyDouble(), anyDouble(), anyDouble());
    }


    
    @Test
    void checksNationAccessBeforeInspectingSidestepBlocks() {
        when(entity.getLocation()).thenReturn(new Location(world, 1.5, 64, 0.5));
        GuardMoraleService morale = mock(GuardMoraleService.class);
        when(morale.isRetreating(guard.id())).thenReturn(true);

        java.util.concurrent.atomic.AtomicBoolean inspectedOutsideNation =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.setMoraleService(morale);
        controller.setTerritoryAccess((location, nationId) -> location.getX() <= 1.0);
        controller.setPassabilityCheck(location -> {
            if (location.getX() > 1.0) inspectedOutsideNation.set(true);
            return false;
        });

        controller.tick();

        assertFalse(inspectedOutsideNation.get(),
                "Sidestep candidates outside the hiring Nation must not be inspected.");
        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void doesNotMoveWhenPassabilityCheckFails() {
        when(entity.getLocation()).thenReturn(new Location(world, 3.5, 64, 0.5));
        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        GuardMoraleService morale = mock(GuardMoraleService.class);
        when(morale.isRetreating(guard.id())).thenReturn(true);
        controller.setMoraleService(morale);
        controller.setPassabilityCheck(location -> {
            throw new IllegalStateException("block state unavailable");
        });

        controller.tick();

        verify(entity, never()).teleport(any(Location.class));
    }

    @Test
    void doesNotMoveAStaleGuardEntityBinding() {
        LivingEntity staleGuard = mock(LivingEntity.class);
        when(staleGuard.getUniqueId()).thenReturn(UUID.randomUUID());
        when(staleGuard.isValid()).thenReturn(true);
        when(staleGuard.isDead()).thenReturn(false);
        when(staleGuard.getLocation()).thenReturn(new Location(world, 0.5, 64, 0.5));
        when(entities.find(guard.id())).thenReturn(Optional.of(staleGuard));

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.tick();

        verify(staleGuard, never()).teleport(any(Location.class));
    }

    @Test
    void doesNotMoveAnInactiveGuard() {
        registry.put(guard.withState(ru.raskolnpc.npc.model.NpcState.INACTIVE));

        GuardOrderController controller =
                createController(plugin, registry, entities, orders, 4, 0.6);
        controller.tick();

        verify(entity, never()).teleport(any(Location.class));
    }

    private GuardOrderController createController(org.bukkit.plugin.Plugin plugin,
            NpcRegistry registry, NpcEntityManager entities, GuardOrderService orders,
            int batchSize, double movementStep) {
        GuardOrderController controller = new GuardOrderController(
                plugin, registry, entities, orders, batchSize, movementStep);
        controller.setPassabilityCheck(this::isPassableForTest);
        return controller;
    }

    private GuardOrderController createController(org.bukkit.plugin.Plugin plugin,
            NpcRegistry registry, NpcEntityManager entities, GuardOrderService orders,
            int batchSize, double movementStep, RelationshipPolicy relationships,
            double maxPursuitDistance) {
        GuardOrderController controller = new GuardOrderController(plugin, registry, entities,
                orders, batchSize, movementStep, relationships, maxPursuitDistance);
        controller.setPassabilityCheck(this::isPassableForTest);
        return controller;
    }

    private boolean isPassableForTest(Location location) {
        // Movement intent tests do not depend on MockBukkit's incomplete block physics.
        // The dedicated sidestep test supplies an explicit blocked-step predicate.
        return true;
    }

    private void registerActiveHostile(NpcRecord record, LivingEntity entity) {
        UUID entityUuid = UUID.randomUUID();
        when(entity.getUniqueId()).thenReturn(entityUuid);
        registry.put(record.withEntityBinding(entityUuid, null));
    }
}
