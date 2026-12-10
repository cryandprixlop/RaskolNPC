package ru.raskolnpc.npc.resident;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import ru.raskolnpc.npc.model.NpcId;
import ru.raskolnpc.npc.model.NpcRecord;
import ru.raskolnpc.npc.model.NpcType;
import ru.raskolnpc.npc.registry.NpcRegistry;
import ru.raskolnpc.npc.entity.NpcEntityManager;
import ru.raskolnpc.npc.resident.model.ResidentBehaviorData;
import ru.raskolnpc.npc.resident.model.ResidentDestination;
import ru.raskolnpc.npc.resident.model.ResidentProfile;
import ru.raskolnpc.npc.resident.model.ResidentSchedule;
import ru.raskolnpc.storage.ResidentProfileRepository;
import ru.raskolnpc.storage.ResidentQuestRepository;
import ru.raskolnpc.npc.resident.quest.ResidentQuestService;
import ru.raskolnpc.storage.ResidentScheduleRepository;

import java.time.DayOfWeek;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/** Cached, centrally scheduled execution of resident weekly schedules. */
public final class ResidentBehaviorService {
    private record LoadedData(
            List<ResidentBehaviorData> behavior,
            List<ResidentProfile> profiles
    ) { }

    private final Plugin plugin;
    private final NpcRegistry registry;
    private final NpcEntityManager entities;
    private final ResidentScheduleRepository repository;
    private final ResidentProfileRepository profileRepository;
    private volatile ResidentQuestRepository questRepository;
    private volatile ResidentQuestService productionService;
    private volatile int dailyStockConsumptionPercent = 10;
    private final ResidentSchedulePlanner planner = new ResidentSchedulePlanner();
    private final ResidentNeedsController needsController = new ResidentNeedsController();
    private final ResidentMovementController movement;
    private final ResidentWorkActionController workActions = new ResidentWorkActionController();
    private final int batchSize;
    private final long intervalTicks;
    private final Map<NpcId, ResidentBehaviorData> cache = new HashMap<>();
    private final Map<NpcId, ResidentProfile> profileCache = new HashMap<>();
    private final Set<NpcId> productionInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<NpcId> needsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicBoolean loading = new AtomicBoolean();
    private final AtomicLong lifecycleGeneration = new AtomicLong();
    private List<NpcRecord> residents = List.of();
    private int cursor;
    private int taskId = -1;
    private long behaviorTick;
    private long lastNeedsDay = Long.MIN_VALUE;
    private List<NpcRecord> needsQueue = List.of();
    private final Set<NpcId> needsProcessed = new HashSet<>();
    private int needsCursor;
    private boolean needsCycleActive;

    public ResidentBehaviorService(Plugin plugin, NpcRegistry registry,
            NpcEntityManager entities, ResidentScheduleRepository repository,
            ResidentProfileRepository profileRepository,
            int batchSize, long intervalTicks, double movementStep) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.entities = Objects.requireNonNull(entities, "entities");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.profileRepository = Objects.requireNonNull(profileRepository, "profileRepository");
        if (batchSize < 1 || intervalTicks < 1) {
            throw new IllegalArgumentException("Batch size and interval must be positive.");
        }
        this.batchSize = batchSize;
        this.intervalTicks = intervalTicks;
        this.movement = new ResidentMovementController(movementStep);
    }

    public void setBusinessStockRepository(ResidentQuestRepository repository) {
        this.questRepository = Objects.requireNonNull(repository, "repository");
    }

    public void setWorkActionIntervalTicks(long ticks) {
        workActions.setActionIntervalTicks(ticks);
    }

    public void setProductionService(ResidentQuestService service) {
        this.productionService = Objects.requireNonNull(service, "service");
    }

    public void setDailyStockConsumptionPercent(int percentage) {
        if (percentage < 0 || percentage > 100) {
            throw new IllegalArgumentException("Daily stock consumption must be between 0 and 100.");
        }
        this.dailyStockConsumptionPercent = percentage;
    }

    /** Loads behavior data and profession profiles in bulk, then starts one shared timer. */
    public CompletableFuture<Void> start() {
        if (!loading.compareAndSet(false, true)) {
            return taskId == -1
                    ? CompletableFuture.failedFuture(
                            new IllegalStateException("Resident behavior startup is already in progress."))
                    : CompletableFuture.completedFuture(null);
        }

        long generation = lifecycleGeneration.get();
        CompletableFuture<Void> started = new CompletableFuture<>();
        loadAllData().whenComplete((loaded, error) -> {
            if (generation != lifecycleGeneration.get()) {
                started.completeExceptionally(new IllegalStateException(
                        "Resident behavior startup was cancelled."));
                return;
            }
            if (!plugin.isEnabled()) {
                loading.set(false);
                started.completeExceptionally(new IllegalStateException(
                        "Plugin was disabled before resident behavior startup completed."));
                return;
            }
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (generation != lifecycleGeneration.get()) {
                        started.completeExceptionally(new IllegalStateException(
                                "Resident behavior startup was cancelled."));
                        return;
                    }
                    if (!plugin.isEnabled()) {
                        loading.set(false);
                        started.completeExceptionally(new IllegalStateException(
                                "Plugin was disabled before resident behavior scheduler startup."));
                        return;
                    }
                    if (error != null) {
                        loading.set(false);
                        plugin.getLogger().log(Level.SEVERE,
                                "Could not load resident behavior data.", error);
                        started.completeExceptionally(error);
                        return;
                    }
                    try {
                        applyLoadedData(loaded);
                        refreshResidentRoster();
                        if (taskId == -1) {
                            taskId = Bukkit.getScheduler().runTaskTimer(
                                    plugin, this::tick, intervalTicks, intervalTicks).getTaskId();
                        }
                        started.complete(null);
                    } catch (RuntimeException startupError) {
                        loading.set(false);
                        plugin.getLogger().log(Level.SEVERE,
                                "Could not initialize resident behavior scheduler.", startupError);
                        started.completeExceptionally(startupError);
                    }
                });
            } catch (RuntimeException schedulingError) {
                if (generation == lifecycleGeneration.get()) loading.set(false);
                plugin.getLogger().log(Level.SEVERE,
                        "Could not schedule resident behavior startup.", schedulingError);
                started.completeExceptionally(schedulingError);
            }
        });
        return started;
    }

    private java.util.concurrent.CompletableFuture<LoadedData> loadAllData() {
        return repository.findAllBehaviorData().thenCombine(
                profileRepository.findAll(), LoadedData::new);
    }

    private void applyLoadedData(LoadedData loaded) {
        cache.clear();
        loaded.behavior().forEach(snapshot -> cache.put(snapshot.npcId(), snapshot));
        profileCache.clear();
        loaded.profiles().forEach(profile -> profileCache.put(profile.npcId(), profile));
    }

    private void tick() {
        if (!Bukkit.isPrimaryThread() || residents.isEmpty()) return;
        behaviorTick++;
        World clockWorld = Bukkit.getWorlds().stream().findFirst().orElse(null);
        if (clockWorld == null) return;

        long dayNumber = Math.floorDiv(clockWorld.getFullTime(), 24000L);
        if (beginNeedsCycle(dayNumber)) {
            ResidentQuestRepository stocks = questRepository;
            int consumption = dailyStockConsumptionPercent;
            if (stocks != null && consumption > 0) {
                stocks.consumeBusinessStockDaily(consumption).whenComplete((changed, error) -> {
                    if (error != null) {
                        plugin.getLogger().log(Level.WARNING,
                                "Could not apply daily resident business stock consumption.", error);
                    } else if (changed > 0) {
                        plugin.getLogger().fine("Applied daily consumption to " + changed
                                + " resident business stock row(s).");
                    }
                });
            }
        }
        DayOfWeek day = DayOfWeek.of((int) Math.floorMod(dayNumber, 7L) + 1);
        int minute = (int) (clockWorld.getTime() * 1440L / 24000L);

        int processed = 0;
        while (processed < batchSize && processed < residents.size()) {
            if (cursor >= residents.size()) cursor = 0;
            NpcRecord resident = residents.get(cursor++);
            processed++;
            ResidentBehaviorData data = cache.get(resident.id());
            if (data == null) continue;

            Entity entity = entities.find(resident.id()).orElse(null);
            if (entity == null || !entity.isValid()) continue;

            World residentWorld = entity.getWorld();
            ResidentSchedule.Entry activeEntry = planner.findCurrentAtWorldTime(
                    data.schedule(), residentWorld.getFullTime(), residentWorld.getTime())
                    .orElse(null);
            ResidentDestination.DestinationType destinationType =
                    activeEntry == null
                            ? ResidentDestination.DestinationType.HOME
                            : activeEntry.destinationType();
            ResidentDestination destination = data.destinations().stream()
                    .filter(point -> point.type() == destinationType)
                    .findFirst().orElse(null);
            if (destination == null && destinationType != ResidentDestination.DestinationType.HOME) {
                destination = data.destinations().stream()
                        .filter(point -> point.type() == ResidentDestination.DestinationType.HOME)
                        .findFirst().orElse(null);
            }
            if (destination == null) continue;

            World targetWorld = Bukkit.getWorld(destination.worldId());
            if (targetWorld == null || !targetWorld.isChunkLoaded(
                    ((int) Math.floor(destination.x())) >> 4,
                    ((int) Math.floor(destination.z())) >> 4)) continue;
            Location target = new Location(targetWorld, destination.x(), destination.y(),
                    destination.z(), destination.yaw(), destination.pitch());
            movement.moveTowards(entity, target);

            if (activeEntry != null
                    && activeEntry.activity() == ResidentSchedule.Activity.WORK
                    && activeEntry.destinationType() == ResidentDestination.DestinationType.WORK
                    && entity.getWorld().equals(targetWorld)
                    && entity.getLocation().distanceSquared(target) <= 2.25) {
                ResidentProfile profile = profileCache.get(resident.id());
                if (profile != null) {
                    ResidentQuestService production = productionService;
                    if (production != null && !productionInFlight.contains(resident.id())
                            && workActions.performIfReady(resident.id(), entity, profile, behaviorTick)) {
                        productionInFlight.add(resident.id());
                        long generation = lifecycleGeneration.get();
                        production.produceAvailable(resident.id()).whenComplete((produced, error) -> {
                            if (generation != lifecycleGeneration.get()) return;
                            productionInFlight.remove(resident.id());
                            if (error != null) {
                                plugin.getLogger().log(Level.WARNING,
                                        "Resident production cycle failed for " + resident.id(), error);
                            } else if (Boolean.TRUE.equals(produced)) {
                                plugin.getLogger().fine(
                                        "Resident " + resident.id() + " completed a production recipe.");
                            }
                        });
                    }
                }
            }
        }
        processNeedsBatch(day, minute, dayNumber, clockWorld);
    }

    /**
     * Starts the initial needs pass after startup and later passes at day boundaries.
     * Returns true only for subsequent day changes, when business stock should be consumed.
     */
    boolean beginNeedsCycle(long dayNumber) {
        boolean firstCycle = lastNeedsDay == Long.MIN_VALUE;
        if (firstCycle || dayNumber != lastNeedsDay) {
            lastNeedsDay = dayNumber;
            needsProcessed.clear();
            needsQueue = residents;
            needsCursor = 0;
            needsCycleActive = !needsQueue.isEmpty();
            return !firstCycle;
        }
        return false;
    }

    /** Advances needs once per in-game day, processing only one configured batch per timer tick. */
    private void processNeedsBatch(DayOfWeek day, int minute, long serverDayNumber, World serverClockWorld) {
        int processed = 0;
        while (processed < batchSize && needsCursor < needsQueue.size()) {
            NpcRecord resident = needsQueue.get(needsCursor++);
            processed++;
            needsProcessed.add(resident.id());
            ResidentProfile current = profileCache.get(resident.id());
            if (current == null || !needsInFlight.add(resident.id())) continue;
            ResidentBehaviorData data = cache.get(resident.id());
            ResidentSchedule.Entry active = null;
            World needsWorld = serverClockWorld;
            long needsWorldDay = serverDayNumber;
            if (data != null) {
                // Loaded residents follow their own world's clock. Unloaded residents
                // use the server clock without forcing a chunk load.
                Entity entity = entities.find(resident.id()).orElse(null);
                if (entity != null && entity.isValid()) {
                    needsWorld = entity.getWorld();
                    needsWorldDay = Math.floorDiv(needsWorld.getFullTime(), 24000L);
                    active = planner.findCurrentAtWorldTime(
                            data.schedule(), needsWorld.getFullTime(), needsWorld.getTime())
                            .orElse(null);
                } else {
                    active = planner.findCurrent(data.schedule(), day, minute).orElse(null);
                }
            }
            ResidentSchedule.Activity activity = active == null
                    ? ResidentSchedule.Activity.REST : active.activity();
            ResidentProfile updated = needsController.advance(current, activity);
            java.util.UUID needsWorldId = needsWorld.getUID();
            long persistedWorldDay = needsWorldDay;
            long generation = lifecycleGeneration.get();
            profileRepository.saveNeedsIfNewDay(updated, needsWorldId, persistedWorldDay)
                    .whenComplete((saved, error) -> {
                        if (generation != lifecycleGeneration.get()) return;
                        Runnable finish = () -> {
                            if (generation != lifecycleGeneration.get()) return;
                            needsInFlight.remove(resident.id());
                            if (error != null) {
                                plugin.getLogger().log(Level.WARNING,
                                        "Could not persist daily needs for resident " + resident.id(), error);
                            } else if (Boolean.TRUE.equals(saved)
                                    && registry.get(resident.id()).isPresent()) {
                                profileCache.put(resident.id(), updated);
                            }
                        };
                        if (!plugin.isEnabled()) {
                            if (generation == lifecycleGeneration.get()) needsInFlight.remove(resident.id());
                            return;
                        }
                        try {
                            if (Bukkit.isPrimaryThread()) finish.run();
                            else Bukkit.getScheduler().runTask(plugin, finish);
                        } catch (RuntimeException schedulingError) {
                            if (generation == lifecycleGeneration.get()) needsInFlight.remove(resident.id());
                            plugin.getLogger().log(Level.WARNING,
                                    "Could not apply persisted resident needs to the runtime cache.",
                                    schedulingError);
                        }
                    });
        }
        if (needsCursor >= needsQueue.size()) {
            needsQueue = List.of();
            needsCursor = 0;
            needsCycleActive = false;
        }
    }

    /** Reloads schedules, destinations and profession profiles as one bulk snapshot. */
    public void reload() {
        if (!plugin.isEnabled()) return;
        long generation = lifecycleGeneration.get();
        loadAllData().whenComplete((loaded, error) -> {
            if (generation != lifecycleGeneration.get() || !plugin.isEnabled()) return;
            try {
                Bukkit.getScheduler().runTask(plugin, () -> {
                if (generation != lifecycleGeneration.get() || !plugin.isEnabled()) return;
                if (error != null) {
                    plugin.getLogger().log(Level.WARNING,
                            "Could not refresh resident behavior cache.", error);
                    return;
                }
                applyLoadedData(loaded);
                refreshResidentRoster();
                });
            } catch (RuntimeException schedulingError) {
                if (generation == lifecycleGeneration.get()) {
                    plugin.getLogger().log(Level.WARNING,
                            "Could not schedule resident behavior cache refresh.", schedulingError);
                }
            }
        });
    }

    public void stop() {
        lifecycleGeneration.incrementAndGet();
        if (taskId != -1) {
            Bukkit.getScheduler().cancelTask(taskId);
            taskId = -1;
        }
        movement.clear();
        cache.clear();
        profileCache.clear();
        workActions.clear();
        productionInFlight.clear();
        needsInFlight.clear();
        residents = List.of();
        cursor = 0;
        behaviorTick = 0;
        lastNeedsDay = Long.MIN_VALUE;
        needsQueue = List.of();
        needsProcessed.clear();
        needsCursor = 0;
        needsCycleActive = false;
        loading.set(false);
    }

    void refreshResidentRoster() {
        residents = registry.all().stream()
                .filter(record -> record.type() == NpcType.RESIDENT)
                .sorted(java.util.Comparator.comparing(record -> record.id().toString()))
                .toList();
        Set<NpcId> activeResidentIds = residents.stream()
                .map(NpcRecord::id)
                .collect(java.util.stream.Collectors.toSet());
        cache.keySet().retainAll(activeResidentIds);
        profileCache.keySet().retainAll(activeResidentIds);
        Set<java.util.UUID> activeEntityIds = new HashSet<>();
        for (NpcRecord resident : residents) {
            entities.find(resident.id())
                    .filter(Entity::isValid)
                    .map(Entity::getUniqueId)
                    .ifPresent(activeEntityIds::add);
        }
        movement.retainEntities(activeEntityIds);
        workActions.retainResidents(activeResidentIds);
        cursor = residents.isEmpty() ? 0 : Math.floorMod(cursor, residents.size());
        if (needsCycleActive) {
            needsQueue = residents.stream()
                    .filter(record -> !needsProcessed.contains(record.id()))
                    .toList();
            needsCursor = 0;
            if (needsQueue.isEmpty()) needsCycleActive = false;
        }
    }

    int residentCount() {
        return residents.size();
    }

    int pendingNeedsCount() {
        return Math.max(0, needsQueue.size() - needsCursor);
    }

    public int cachedResidentCount() {
        return cache.size();
    }
}
