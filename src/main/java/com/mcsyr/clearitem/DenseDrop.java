package com.mcsyr.clearitem;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * 密集掉落物检测。
 * <p>
 * 性能模型：掉落事件只做一次常数开销的计数（取区块坐标、自增一个计数器），
 * 不做任何实体查询。计数器保存的是「上次实测数量 + 之后新增」，估算存量达到阈值时
 * 才把该区块登记进复核队列，由每 tick 运行的驱动任务逐个复核。复核只读取该区块的
 * 实体列表（{@link Chunk#getEntities()}），不再遍历整个世界，也不使用
 * {@code getNearbyEntities} 那样的立方体范围查询。
 * <p>
 * 常驻任务只有一个每 tick 运行的驱动任务：队列为空时它只做一次空判断，开销可忽略；
 * 队列非空时按「每 tick 最多复核多少个区块」与耗时预算领取，超出部分留到下一 tick，
 * 因此热区不会因为复核而出现单 tick 尖峰。提醒前一定会先复核真实数量，
 * 因此计数漂移不会造成误报。这依赖「掉落物必然触发 ItemSpawnEvent」这一前提，
 * 区块重新加载时从存档恢复的掉落物不计入（这类残留由每 15 分钟的定时清理处理）。
 * <p>
 * 复核结果达到 {@code ClearItem.ChunkMaxItems} 时立即清理该区块；
 * 达到 {@code DenseDrop.Threshold} 时向全服提醒，提醒里附带「传送」与「清理」两个按钮，
 * 两个按钮都只对持有 {@code ClearItem.Op.Command.DenseDrop} 的玩家生效。
 * 清理按 {@code DenseDrop.PurgeBatch} 分批跨 tick 执行，避免一次性移除上万件物品造成卡顿。
 */
public class DenseDrop {

    /** 各区块累计的掉落物计数 */
    private static final Map<String, Integer> Counts = new ConcurrentHashMap<>();

    /** 各区块上次提醒的时间（毫秒） */
    private static final Map<String, Long> LastAlert = new ConcurrentHashMap<>();

    /** 各区块取样到的掉落物位置，提醒里的坐标取自这里 */
    private static final Map<String, Location> Samples = new ConcurrentHashMap<>();

    /** 待复核区块队列，实体查询全部集中到驱动任务里执行 */
    private static final DenseDropQueue RecheckQueue = new DenseDropQueue();

    /** 各区块上次扫描所在的 tick，用于保证同一区块两次扫描之间留出间隔 */
    private static final Map<String, Long> LastScan = new ConcurrentHashMap<>();

    /** 驱动任务的 tick 计数器，每个服务端 tick 加一 */
    private static volatile long TickCounter;

    /** 驱动任务编号，-1 表示未启动 */
    private static int DriverTask = -1;

    /** 缓存下来的 {@code Chunk#getEntities} 方法，不同服务端版本返回类型不同，按实际类型处理 */
    private static volatile Method GetEntitiesMethod;

    /** 计数表的上限，超过后整体清空重新计数，避免长期运行后无限增长 */
    private static final int MaxTrackedChunks = 20000;

    private DenseDrop() {
    }

    /** 坐标所在区块的区块坐标，负数同样向下取整 */
    public static int toChunk(double coordinate) {
        return (int) Math.floor(coordinate) >> 4;
    }

    public static String chunkKey(String world, int chunkX, int chunkZ) {
        return world + ":" + chunkX + ":" + chunkZ;
    }

    public static boolean shouldAlert(int count, int threshold) {
        return threshold > 0 && count >= threshold;
    }

    /**
     * 估算的区块存量：上次实测数量加上之后新增的数量。
     * 溢出时饱和到 {@link Integer#MAX_VALUE}，避免负数把阈值判断带偏。
     */
    public static int estimate(int measured, int spawned) {
        if (spawned <= 0) {
            return Math.max(measured, 0);
        }
        long sum = (long) Math.max(measured, 0) + spawned;
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }

    /**
     * 估算存量是否需要复核。
     * <p>
     * 判定依据是「估算的存量」而不是「自上次复核以来新增的数量」：实测值低于阈值时
     * （合堆后实体数少于掉落次数），只补够差的那些数量就该再复核一次；
     * 按新增量判定会把已经攒下的差额一并吃掉，分批挖矿时要再攒满一整档才会复核，
     * 单区块存量早已过线却不提醒。
     */
    public static boolean needsRecheck(int estimated, int trigger) {
        return trigger > 0 && estimated >= trigger;
    }

    public static boolean isCoolingDown(long now, long lastAlertAt, int cooldownSeconds) {
        if (cooldownSeconds <= 0 || lastAlertAt <= 0) {
            return false;
        }
        return now - lastAlertAt < cooldownSeconds * 1000L;
    }

    /** 掉落事件入口：只做常数开销的计数，估算存量达到阈值时登记一次复核 */
    public static void onItemSpawn(Item item) {
        if (item == null) {
            return;
        }
        int trigger = triggerCount();
        if (trigger == Integer.MAX_VALUE) {
            return;
        }

        Location location = item.getLocation();
        if (location == null) {
            return;
        }
        World world = location.getWorld();
        if (world == null) {
            return;
        }

        int chunkX = toChunk(location.getX());
        int chunkZ = toChunk(location.getZ());
        String key = chunkKey(world.getName(), chunkX, chunkZ);

        // Counts 里存的就是估算存量，直接与阈值比较；不能在复核前改写它，
        // 否则实测偏低时这段增量会被丢掉，正是旧版的漏报原因。
        int estimated = increment(key);
        if (!needsRecheck(estimated, trigger)) {
            return;
        }
        requestRecheck(world, key, chunkX, chunkZ);
    }

    /**
     * 复核单个区块，由驱动任务在主线程调用。
     * <p>
     * 实测数量会覆盖估算值，成为下一轮的起点；区块已卸载或已无掉落物时丢弃该区块的状态。
     */
    private static void recheck(String key, World world, int chunkX, int chunkZ) {
        if (key == null || world == null) {
            return;
        }
        LastScan.put(key, TickCounter);
        ChunkStat stat = statChunk(world, chunkX, chunkZ);
        if (stat == null || stat.count <= 0) {
            forget(key);
            return;
        }
        Counts.put(key, stat.count);
        Samples.put(key, stat.sample);
        evaluate(world, chunkX, chunkZ, stat);
    }

    /** 启动复核驱动任务，重复调用无副作用 */
    public static void start() {
        if (DriverTask >= 0 || Main.plugin == null) {
            return;
        }
        DriverTask = Bukkit.getScheduler().runTaskTimer(Main.plugin, DenseDrop::tick, 1L, 1L).getTaskId();
    }

    /** 停止复核驱动任务并清空队列，插件停用或重载时调用 */
    public static void stop() {
        if (DriverTask >= 0) {
            Bukkit.getScheduler().cancelTask(DriverTask);
            DriverTask = -1;
        }
        RecheckQueue.clear();
        LastScan.clear();
    }

    /** 驱动任务：每个 tick 按预算领取待复核区块，队列为空时立即返回 */
    private static void tick() {
        ++TickCounter;
        if (RecheckQueue.isEmpty()) {
            return;
        }
        RecheckQueue.drain(TickCounter, verifyPerTick(), verifyBudgetNanos(), DenseDrop::recheck);
    }

    /**
     * 清理指定区块的掉落物，按 {@code DenseDrop.PurgeBatch} 分批跨 tick 执行。
     *
     * @param toDustbin     是否把物品放进公共垃圾箱
     * @param respectMinAge 是否保护未满最短存活时间的掉落物
     * @param callback      清理完成后的回调，可为 null
     */
    public static void purgeAsync(World world, int chunkX, int chunkZ, boolean toDustbin,
                                  boolean respectMinAge, PurgeCallback callback) {
        if (world == null) {
            if (callback != null) {
                callback.done(new Result());
            }
            return;
        }

        List<Item> targets = collectChunkItems(chunkEntities(world, chunkX, chunkZ), respectMinAge);
        forget(chunkKey(world.getName(), chunkX, chunkZ));
        if (targets.isEmpty()) {
            if (callback != null) {
                callback.done(new Result());
            }
            return;
        }
        Bukkit.getScheduler().runTask(Main.plugin, new PurgeJob(targets, toDustbin, callback));
    }

    /** 当前各区块的计数快照，供管理员排查使用 */
    public static String report() {
        List<Map.Entry<String, Integer>> entries = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : Counts.entrySet()) {
            if (entry.getValue() != null && entry.getValue() > 0) {
                entries.add(entry);
            }
        }
        if (entries.isEmpty()) {
            return "§b[ClearItem] §f当前没有记录到掉落物";
        }
        entries.sort((left, right) -> right.getValue() - left.getValue());
        StringBuilder builder = new StringBuilder("§b[ClearItem] §f区块掉落物计数（最多显示 10 条）：");
        int limit = Math.min(10, entries.size());
        for (int index = 0; index < limit; ++index) {
            Map.Entry<String, Integer> entry = entries.get(index);
            builder.append("\n§7 - §f").append(entry.getKey()).append(" §e").append(entry.getValue()).append(" §7件");
            Location sample = Samples.get(entry.getKey());
            if (sample != null) {
                builder.append(" §7@ ").append(format(sample.getX()))
                        .append(" ").append(format(sample.getY()))
                        .append(" ").append(format(sample.getZ()));
            }
        }
        return builder.toString();
    }

    /** 两个清理阈值中较小的那个；都未开启时返回 Integer.MAX_VALUE */
    private static int triggerCount() {
        int trigger = Integer.MAX_VALUE;
        int autoClear = nz(Main.ClearItemChunkMaxItems);
        if (autoClear > 0) {
            trigger = Math.min(trigger, autoClear);
        }
        if (alertEnabled()) {
            int threshold = nz(Main.DenseDropThreshold);
            if (threshold > 0) {
                trigger = Math.min(trigger, threshold);
            }
        }
        return trigger;
    }

    /** 提醒功能是否开启；关闭后只保留 ChunkMaxItems 的即时清理 */
    private static boolean alertEnabled() {
        return Main.DenseDropEnable == null || Main.DenseDropEnable;
    }

    private static int increment(String key) {
        if (Counts.size() > MaxTrackedChunks) {
            Counts.clear();
            Samples.clear();
            LastScan.clear();
            RecheckQueue.clear();
        }
        Integer value = Counts.merge(key, 1, (left, right) -> left + right);
        return value == null ? 0 : value;
    }

    /** 登记一次复核；同一区块已在队列中时不重复登记，两次扫描之间至少间隔若干 tick */
    private static void requestRecheck(World world, String key, int chunkX, int chunkZ) {
        long tick = TickCounter;
        Long last = LastScan.get(key);
        long notBefore = last == null ? tick : last + verifyGap();
        RecheckQueue.offer(key, world, chunkX, chunkZ, tick, notBefore);
    }

    /** 同一区块两次扫描之间的最小间隔（tick），至少为 1 */
    private static int verifyGap() {
        int gap = nz(Main.DenseDropVerifyGap);
        return gap < 1 ? 1 : gap;
    }

    /** 每 tick 最多复核几个区块，至少为 1，上限 256 */
    private static int verifyPerTick() {
        int value = nz(Main.DenseDropVerifyBatch);
        if (value < 1) {
            return 16;
        }
        return Math.min(value, 256);
    }

    /** 每 tick 复核的耗时预算，至少 1 毫秒 */
    private static long verifyBudgetNanos() {
        int millis = nz(Main.DenseDropVerifyBudgetMs);
        if (millis < 1) {
            millis = 2;
        }
        return millis * 1000000L;
    }

    /** 复核和即时清理共用本次区块快照，区块未加载时数量为零 */
    private static ChunkStat statChunk(World world, int chunkX, int chunkZ) {
        ChunkStat stat = new ChunkStat();
        stat.entities = chunkEntities(world, chunkX, chunkZ);
        for (Entity entity : stat.entities) {
            if (!(entity instanceof Item)) {
                continue;
            }
            ++stat.count;
            if (stat.sample == null) {
                stat.sample = entity.getLocation();
            }
        }
        return stat;
    }

    /** 收集指定区块内需要清理的掉落物，必须在主线程调用 */
    private static List<Item> collectChunkItems(List<Entity> entities, boolean respectMinAge) {
        List<Item> targets = new ArrayList<>();
        int minAge = nz(Main.ClearItemMinAge);
        for (Entity entity : entities) {
            if (!(entity instanceof Item)) {
                continue;
            }
            Item item = (Item) entity;
            if (respectMinAge && tools.isTooYoungToClear(item.getTicksLived(), minAge)) {
                continue;
            }
            targets.add(item);
        }
        return targets;
    }

    /**
     * 读取单个区块内的实体列表，区块未加载时返回空列表。
     * <p>
     * {@code Chunk#getEntities} 的返回类型在不同服务端版本上不一致（1.7.10 为 {@code Entity[]}，
     * 1.13 之后为 {@code Collection}），编译期只能固定一种签名，因此这里用反射调用并按实际类型展开；
     * 反射不可用时退回整个世界扫描再按区块过滤，行为仍然正确，只是开销更大。
     */
    private static List<Entity> chunkEntities(World world, int chunkX, int chunkZ) {
        List<Entity> entities = new ArrayList<>();
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return entities;
        }

        Object raw = null;
        try {
            Method method = GetEntitiesMethod;
            if (method == null) {
                method = Chunk.class.getMethod("getEntities");
                GetEntitiesMethod = method;
            }
            raw = method.invoke(world.getChunkAt(chunkX, chunkZ));
        } catch (Throwable throwable) {
            raw = null;
        }

        if (raw instanceof Entity[]) {
            return Arrays.asList((Entity[]) raw);
        }
        if (raw instanceof Collection) {
            for (Object value : (Collection<?>) raw) {
                if (value instanceof Entity) {
                    entities.add((Entity) value);
                }
            }
            return entities;
        }

        for (Entity entity : world.getEntities()) {
            Location location = entity.getLocation();
            if (location == null || location.getWorld() == null) {
                continue;
            }
            if (toChunk(location.getX()) != chunkX || toChunk(location.getZ()) != chunkZ) {
                continue;
            }
            entities.add(entity);
        }
        return entities;
    }

    private static void evaluate(World world, int chunkX, int chunkZ, ChunkStat stat) {
        int count = stat.count;
        Location sample = stat.sample;
        if (count <= 0 || sample == null) {
            return;
        }

        String key = chunkKey(world.getName(), chunkX, chunkZ);
        long now = System.currentTimeMillis();

        // 即时清理是硬性行为，不受提醒冷却影响；沿用旧语义：保护未满最短存活时间的物品，不放进垃圾箱
        if (nz(Main.ClearItemChunkMaxItems) > 0 && count >= nz(Main.ClearItemChunkMaxItems)) {
            List<Item> targets = collectChunkItems(stat.entities, true);
            if (targets.isEmpty()) {
                return;
            }
            LastAlert.put(key, now);
            forget(key);
            Bukkit.getScheduler().runTask(Main.plugin, new PurgeJob(targets, false, result -> {
                if (result.removed > 0) {
                    log("区块掉落物达到即时清理阈值 " + count + " 件，移除 " + result.removed
                            + " 件，位置 " + describe(world, sample));
                    broadcastChunkMaxItems(world, sample, result.removed);
                }
            }));
            return;
        }

        if (!alertEnabled() || !shouldAlert(count, nz(Main.DenseDropThreshold))) {
            return;
        }

        Long last = LastAlert.get(key);
        if (isCoolingDown(now, last == null ? 0L : last, nz(Main.DenseDropAlertCooldown))) {
            return;
        }
        LastAlert.put(key, now);
        log("区块掉落物达到提醒阈值 " + count + " 件，位置 " + describe(world, sample));
        alert(world, chunkX, chunkZ, count, sample);
    }

    /**
     * 全服提醒，附带传送与清理按钮。
     * <p>
     * 1.7.10 的聊天行可用宽度只有 320 像素，整句下发必然被拆行，中文没有空格可供回退，
     * 会出现半句被甩到下一行、按钮被从中间切断的情况，因此改为三条独立消息：
     * 第一条世界与数量，第二条坐标与两个按钮，第三条附近玩家。
     */
    private static void alert(World world, int chunkX, int chunkZ, int count, Location sample) {
        double x = sample.getX();
        double y = sample.getY();
        double z = sample.getZ();
        String worldName = world.getName();
        String coordX = format(x);
        String coordY = format(y);
        String coordZ = format(z);
        String nearby = nearbyPlayers(world, x, y, z, nz(Main.DenseDropNearbyRadius));

        TextComponent head = new TextComponent(text(Main.DenseDropMessageLineHead)
                .replace("%world%", tools.IncludeWorldAlias(worldName))
                .replace("%count%", String.valueOf(count)));
        TextComponent coord = new TextComponent(text(Main.DenseDropMessageLineCoord)
                .replace("%X%", coordX)
                .replace("%Y%", coordY)
                .replace("%Z%", coordZ));
        TextComponent playersLine = new TextComponent(text(Main.DenseDropMessageLinePlayers)
                .replace("%players%", nearby));

        TextComponent teleport = new TextComponent(text(Main.DenseDropMessageTpButton));
        teleport.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND,
                "/citem tp " + worldName + " " + coordX + " " + coordY + " " + coordZ));
        teleport.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new ComponentBuilder(text(Main.DenseDropMessageTpInfo)).create()));

        TextComponent clean = new TextComponent(text(Main.DenseDropMessageCleanButton));
        clean.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND,
                "/citem purge " + worldName + " " + chunkX + " " + chunkZ));
        clean.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new ComponentBuilder(text(Main.DenseDropMessageCleanInfo)).create()));

        Player[] online = Bukkit.getServer().getOnlinePlayers().toArray(new Player[0]);
        for (Player player : online) {
            player.spigot().sendMessage(head);
            player.spigot().sendMessage(coord, teleport, clean);
            player.spigot().sendMessage(playersLine);
        }
        Bukkit.getServer().getConsoleSender().sendMessage(consoleAlert(worldName, x, y, z, count, nearby));
    }

    /** 控制台提醒，保留单行文案，便于日志检索 */
    private static String consoleAlert(String worldName, double x, double y, double z, int count, String nearby) {
        return text(Main.DenseDropMessageAlert)
                .replace("%world%", tools.IncludeWorldAlias(worldName))
                .replace("%X%", format(x))
                .replace("%Y%", format(y))
                .replace("%Z%", format(z))
                .replace("%count%", String.valueOf(count))
                .replace("%players%", nearby);
    }

    private static void broadcastChunkMaxItems(World world, Location sample, int count) {
        String message = text(Main.ClearItemMessageClearChunkMaxItems)
                .replace("%world%", tools.IncludeWorldAlias(world.getName()))
                .replace("%X%", format(sample.getX()))
                .replace("%Y%", format(sample.getY()))
                .replace("%Z%", format(sample.getZ()))
                .replace("%count%", String.valueOf(count));
        Bukkit.getServer().broadcastMessage(message);
    }

    /**
     * 半径内的玩家名，逗号分隔；没有则返回配置里的占位文案。
     * <p>
     * 玩家名先去重，再按 {@code DenseDrop.MaxNearbyNames} 截断，超出部分合并为「等N人」，
     * 避免同一名玩家重复出现、玩家较多时该行无限增长。
     */
    private static String nearbyPlayers(World world, double x, double y, double z, int radius) {
        if (radius <= 0) {
            return text(Main.DenseDropMessageNoNearby);
        }
        Set<String> names = new LinkedHashSet<String>();
        double limit = (double) radius * radius;
        for (Player player : world.getPlayers()) {
            Location location = player.getLocation();
            double dx = location.getX() - x;
            double dy = location.getY() - y;
            double dz = location.getZ() - z;
            if (dx * dx + dy * dy + dz * dz > limit) {
                continue;
            }
            names.add(player.getName());
        }
        if (names.isEmpty()) {
            return text(Main.DenseDropMessageNoNearby);
        }
        int max = nz(Main.DenseDropMaxNearbyNames);
        StringBuilder builder = new StringBuilder();
        int shown = 0;
        for (String name : names) {
            if (max > 0 && shown >= max) {
                break;
            }
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(name);
            shown++;
        }
        if (max > 0 && names.size() > shown) {
            builder.append(text(Main.DenseDropMessageNearbyMore)
                    .replace("%more%", String.valueOf(names.size() - shown)));
        }
        return builder.toString();
    }

    /** 移除单件掉落物，放入垃圾箱并累计结果 */
    private static void removeItem(Item item, DustbinBatch bin, Result result) {
        if (item == null || !item.isValid()) {
            return;
        }
        ItemStack stack;
        Material type;
        int amount;
        try {
            stack = item.getItemStack();
            type = stack.getType();
            amount = stack.getAmount();
        } catch (Throwable throwable) {
            stack = null;
            type = null;
            amount = 0;
        }
        if (type == null || type == Material.AIR || amount <= 0) {
            ++result.removed;
            item.remove();
            return;
        }
        String name = type.name();
        if (Main.ClearItemWhiteList != null && Main.ClearItemWhiteList.contains(name)) {
            return;
        }
        if (bin != null && (Main.BlockBlackList == null || !Main.BlockBlackList.contains(name))) {
            // 单件物品入箱失败不能中断整批清理，Dustbin.addItem 内部会读取 ItemMeta
            try {
                if (Dustbin.addItem(stack, bin)) {
                    ++result.dustbin;
                }
            } catch (Throwable throwable) {
                Main.plugin.getLogger().warning("掉落物放入公共垃圾箱失败：" + throwable);
            }
        }
        ++result.removed;
        item.remove();
    }

    private static void forget(String key) {
        Counts.remove(key);
        Samples.remove(key);
        LastScan.remove(key);
        RecheckQueue.drop(key);
    }

    /**
     * 丢弃某个世界的全部计数。
     * 定时清理会清空整个世界，此时这些计数已经没有意义，继续保留只会在下次掉落时
     * 让复核立即触发并报出错误的数量。
     */
    public static void forgetWorld(String worldName) {
        if (worldName == null) {
            return;
        }
        String prefix = worldName + ":";
        Counts.keySet().removeIf(key -> key.startsWith(prefix));
        Samples.keySet().removeIf(key -> key.startsWith(prefix));
        LastScan.keySet().removeIf(key -> key.startsWith(prefix));
        RecheckQueue.dropPrefix(prefix);
    }

    /** 写一条审计日志，控制台消息不会落进 latest.log，排查时以日志为准 */
    private static void log(String message) {
        if (Main.plugin != null) {
            Main.plugin.getLogger().info("[密集掉落物] " + message);
        }
    }

    /** 世界名与坐标的简短描述 */
    private static String describe(World world, Location location) {
        if (world == null || location == null) {
            return "未知";
        }
        return world.getName() + " " + format(location.getX()) + " "
                + format(location.getY()) + " " + format(location.getZ());
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    /** 单个区块的统计结果 */
    private static final class ChunkStat {
        private List<Entity> entities;
        private int count;
        private Location sample;
    }

    /** 清理完成回调 */
    public interface PurgeCallback {
        void done(Result result);
    }

    /** 分批清理任务，每 tick 处理一批 */
    private static final class PurgeJob implements Runnable {
        private final List<Item> targets;
        private final boolean toDustbin;
        private final PurgeCallback callback;
        private final Result result = new Result();
        private int cursor;

        private PurgeJob(List<Item> targets, boolean toDustbin, PurgeCallback callback) {
            this.targets = targets;
            this.toDustbin = toDustbin;
            this.callback = callback;
        }

        @Override
        public void run() {
            int batch = nz(Main.DenseDropPurgeBatch);
            if (batch < 1) {
                batch = 500;
            }
            int end = Math.min(cursor + batch, targets.size());
            DustbinBatch bin = toDustbin && Main.PublicDustbinEnable ? new DustbinBatch(Dustbin.DustbinList) : null;
            for (; cursor < end; ++cursor) {
                removeItem(targets.get(cursor), bin, result);
            }
            if (cursor < targets.size()) {
                Bukkit.getScheduler().runTask(Main.plugin, this);
                return;
            }
            if (callback != null) {
                callback.done(result);
            }
        }
    }

    /** 一次清理的结果 */
    public static final class Result {
        /** 被移除的掉落物数量 */
        public int removed;
        /** 其中放进公共垃圾箱的数量 */
        public int dustbin;
    }
}
