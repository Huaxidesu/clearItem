package com.mcsyr.clearitem;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import org.bukkit.World;

/**
 * 待复核区块队列。
 * <p>
 * 掉落事件里只登记区块，实体查询全部交给驱动任务在主线程逐 tick 领取执行。
 * 队列按先进先出排列，同一区块同时最多一个待处理项；每轮领取同时受数量与耗时两个预算限制，
 * 未领取的项原样留到下一轮，因此高负载时只是延后复核，不会丢项。
 * <p>
 * 同一区块的两次扫描之间可以要求间隔若干个 tick：入队时给出最早可执行的 tick，
 * 未到点的项会被轮转到队尾，不影响其它区块。
 */
final class DenseDropQueue {

    /** 单个区块的复核动作 */
    interface Handler {
        void run(String key, World world, int chunkX, int chunkZ);
    }

    /** 计时源，测试中可替换为假时钟 */
    interface Nanos {
        long now();
    }

    /** 一个待复核项 */
    private static final class Ticket {
        private final World world;
        private final int chunkX;
        private final int chunkZ;
        private final long notBefore;

        private Ticket(World world, int chunkX, int chunkZ, long notBefore) {
            this.world = world;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.notBefore = notBefore;
        }
    }

    private final ArrayDeque<String> order = new ArrayDeque<>();
    private final Map<String, Ticket> tickets = new HashMap<>();
    private final Nanos nanos;

    DenseDropQueue() {
        this(System::nanoTime);
    }

    DenseDropQueue(Nanos nanos) {
        this.nanos = nanos;
    }

    /**
     * 登记一个待复核区块。
     *
     * @return 本次是否真的入队；同一区块已在队列中时返回 false
     */
    boolean offer(String key, World world, int chunkX, int chunkZ, long tick, long notBefore) {
        if (key == null || tickets.containsKey(key)) {
            return false;
        }
        tickets.put(key, new Ticket(world, chunkX, chunkZ, Math.max(tick, notBefore)));
        order.addLast(key);
        return true;
    }

    boolean contains(String key) {
        return tickets.containsKey(key);
    }

    boolean isEmpty() {
        return order.isEmpty();
    }

    int size() {
        return order.size();
    }

    void clear() {
        order.clear();
        tickets.clear();
    }

    /** 丢弃单个区块的待复核项，区块卸载时使用 */
    boolean drop(String key) {
        if (tickets.remove(key) == null) {
            return false;
        }
        order.remove(key);
        return true;
    }

    /** 丢弃属于某个世界的全部待复核项，世界名后接冒号作为前缀 */
    void dropPrefix(String prefix) {
        if (prefix == null) {
            return;
        }
        order.removeIf(key -> key.startsWith(prefix));
        tickets.keySet().removeIf(key -> key.startsWith(prefix));
    }

    /**
     * 领取并处理一批待复核项。
     *
     * @param tick        当前驱动 tick
     * @param maxItems    本轮最多处理的项数，小于 1 时按 1 处理
     * @param budgetNanos 本轮耗时的软预算，处理完一项后超预算即停止
     * @return 本轮实际处理的项数
     */
    int drain(long tick, int maxItems, long budgetNanos, Handler handler) {
        int limit = maxItems < 1 ? 1 : maxItems;
        int handled = 0;
        int remaining = order.size();
        long started = nanos.now();
        while (handled < limit && remaining-- > 0) {
            String key = order.peekFirst();
            if (key == null) {
                break;
            }
            Ticket ticket = tickets.get(key);
            if (ticket == null) {
                order.pollFirst();
                continue;
            }
            if (ticket.notBefore > tick) {
                order.addLast(order.pollFirst());
                continue;
            }
            order.pollFirst();
            tickets.remove(key);
            handler.run(key, ticket.world, ticket.chunkX, ticket.chunkZ);
            ++handled;
            if (nanos.now() - started >= budgetNanos) {
                break;
            }
        }
        return handled;
    }
}
