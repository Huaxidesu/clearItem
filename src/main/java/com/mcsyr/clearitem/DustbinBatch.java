package com.mcsyr.clearitem;

import java.util.List;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/** 一次清理批次的候选槽位。只记录位置，写入前重新读取实际物品。 */
final class DustbinBatch {
    private final List<Inventory> pages;
    private final long[] candidates;
    private int indexed;
    private int firstPage;

    DustbinBatch(List<Inventory> pages) {
        this.pages = pages;
        this.candidates = new long[pages.size()];
    }

    /**
     * 尝试放入一件物品。已有批次可能因玩家取走物品或垃圾箱被清空而低估了容量；
     * 若本次未扫描满一整轮就判满，则按当前库存重建候选槽位后重试一次。
     */
    boolean insert(ItemStack incoming) {
        boolean firstScan = indexed == 0 && firstPage == 0;
        if (insertCached(incoming)) {
            return true;
        }
        if (firstScan) {
            return false;
        }
        reset();
        return insertCached(incoming);
    }

    /** 清空批次缓存，下一次放入时重新读取每页内容。 */
    private void reset() {
        indexed = 0;
        firstPage = 0;
        for (int page = 0; page < candidates.length; ++page) {
            candidates[page] = 0L;
        }
    }

    /** 每页至多 54 格。按原顺序检查空槽和未满的堆叠，整页已满后跳过该页。 */
    private boolean insertCached(ItemStack incoming) {
        for (int page = firstPage; page < candidates.length; ++page) {
            Inventory inventory = pages.get(page);
            if (page >= indexed) {
                ItemStack[] slots = inventory.getContents();
                for (int i = 0; i < slots.length; ++i) {
                    if (slots[i] == null || slots[i].getAmount() < slots[i].getMaxStackSize()) {
                        candidates[page] |= 1L << i;
                    }
                }
                ++indexed;
            }
            for (long bits = candidates[page]; bits != 0; bits &= bits - 1) {
                int slot = Long.numberOfTrailingZeros(bits);
                ItemStack current = inventory.getItem(slot);
                if (current == null) {
                    inventory.setItem(slot, incoming);
                    if (incoming.getAmount() >= incoming.getMaxStackSize()) {
                        candidates[page] &= ~(1L << slot);
                    }
                    return true;
                }
                int space = current.getMaxStackSize() - current.getAmount();
                if (space <= 0) {
                    candidates[page] &= ~(1L << slot);
                    continue;
                }
                if (current.getType() != incoming.getType() || !current.isSimilar(incoming)) {
                    continue;
                }
                int amount = incoming.getAmount();
                current.setAmount(current.getAmount() + Math.min(space, amount));
                inventory.setItem(slot, current);
                if (amount >= space) {
                    candidates[page] &= ~(1L << slot);
                }
                if (amount <= space) {
                    return true;
                }
                incoming.setAmount(amount - space);
            }
            if (page == firstPage && candidates[page] == 0) {
                ++firstPage;
            }
        }
        return false;
    }
}

