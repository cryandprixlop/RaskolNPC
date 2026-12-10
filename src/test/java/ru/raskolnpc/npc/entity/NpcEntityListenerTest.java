package ru.raskolnpc.npc.entity;

import org.bukkit.entity.Entity;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.junit.jupiter.api.Test;
import ru.raskolnpc.npc.lifecycle.NpcRecoveryService;

import static org.mockito.Mockito.*;

class NpcEntityListenerTest {
    @Test
    void reportsCancelledCreatureSpawnForNpcDiagnostics() {
        NpcEntityManager manager = mock(NpcEntityManager.class);
        NpcRecoveryService recovery = mock(NpcRecoveryService.class);
        NpcEntityListener listener = new NpcEntityListener(manager, recovery);
        org.bukkit.event.entity.CreatureSpawnEvent event =
                mock(org.bukkit.event.entity.CreatureSpawnEvent.class);

        listener.onCreatureSpawn(event);

        verify(manager).reportCancelledNpcCompatibleSpawn(event);
    }

    @Test
    void reportsRemovalCauseForTaggedNpcDiagnostics() {
        NpcEntityManager manager = mock(NpcEntityManager.class);
        NpcRecoveryService recovery = mock(NpcRecoveryService.class);
        NpcEntityListener listener = new NpcEntityListener(manager, recovery);
        Entity entity = mock(Entity.class);
        EntityRemoveEvent event = mock(EntityRemoveEvent.class);
        when(event.getEntity()).thenReturn(entity);
        when(event.getCause()).thenReturn(EntityRemoveEvent.Cause.PLUGIN);

        listener.onEntityRemove(event);

        verify(manager).reportEntityRemoval(entity, EntityRemoveEvent.Cause.PLUGIN);
    }
}
