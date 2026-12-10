package ru.raskolnpc.npc.registry;

import org.junit.jupiter.api.Test;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.model.NpcType;

import static org.junit.jupiter.api.Assertions.*;

class NpcRegistryTest {

    @Test
    void registersAndFindsRecord() {
        NpcRegistry registry = new NpcRegistry();
        NpcRecord record = NpcRecord.create(NpcType.GUARD, "Sentinel", null, null, null, null);

        assertTrue(registry.register(record));
        assertEquals(record, registry.get(record.id()).orElseThrow());
        assertEquals(1, registry.size());
    }

    @Test
    void preventsDuplicateRegistrationButAllowsExplicitReplacement() {
        NpcRegistry registry = new NpcRegistry();
        NpcRecord record = NpcRecord.create(NpcType.GUARD, "Sentinel", null, null, null, null);

        assertTrue(registry.register(record));
        assertFalse(registry.register(record));
        NpcRecord changed = record.withState(ru.raskolnpc.npc.model.NpcState.ACTIVE);
        registry.put(changed);

        assertEquals(changed, registry.get(record.id()).orElseThrow());
        assertEquals(1, registry.size());
    }


    @Test
    void resolvesFourDigitPublicIdWithoutChangingUuidIdentity() {
        NpcRegistry registry = new NpcRegistry();
        NpcRecord original = NpcRecord.create(NpcType.GUARD, "Sentinel", null, null, null, null);
        NpcRecord persisted = new NpcRecord(
                new ru.raskolnpc.npc.model.NpcId(original.id().value(), 1042),
                original.type(), original.name(), original.ownerUuid(), original.townId(),
                original.nationId(), original.state(), original.dataJson(),
                original.createdAt(), original.updatedAt(), original.entityUuid(),
                original.spawnLocation());
        registry.register(persisted);

        assertEquals(persisted, registry.getByPublicId(1042).orElseThrow());
        assertEquals(persisted, registry.get(original.id()).orElseThrow());
        assertTrue(registry.getByPublicId(1000).isEmpty());
        assertTrue(registry.getByPublicId(999).isEmpty());
    }

    @Test
    void unregistersAndClearsRecords() {
        NpcRegistry registry = new NpcRegistry();
        NpcRecord record = NpcRecord.create(NpcType.RESIDENT, "Mira", null, null, null, null);
        registry.register(record);

        assertEquals(record, registry.unregister(record.id()).orElseThrow());
        assertTrue(registry.get(record.id()).isEmpty());
        assertTrue(registry.all().isEmpty());

        registry.register(record);
        registry.clear();
        assertEquals(0, registry.size());
    }
}
