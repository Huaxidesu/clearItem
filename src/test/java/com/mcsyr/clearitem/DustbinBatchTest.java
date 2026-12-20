package com.mcsyr.clearitem;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.Test;
import static org.junit.Assert.*;

public class DustbinBatchTest {
    private int pageReads;
    private int comparisons;

    // 在没有 Bukkit 服务端的环境中，以标记模拟不同的物品元数据。
    private final class Stack extends ItemStack {
        private final String tag;
        Stack(int amount, String tag) {
            super(Material.STONE, amount);
            this.tag = tag;
        }
        @Override public boolean isSimilar(ItemStack other) {
            ++comparisons;
            return other instanceof Stack && tag.equals(((Stack) other).tag);
        }
    }

    private Inventory page(ItemStack... slots) {
        return (Inventory) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Inventory.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getContents": ++pageReads; return slots.clone();
                    case "getItem": return slots[(int) args[0]];
                    case "setItem": slots[(int) args[0]] = (ItemStack) args[1]; return null;
                    case "getSize": return slots.length;
                    default: throw new AssertionError(method);
                }
            });
    }

    @Test public void fullPagesAreRecheckedPerItemWithoutSimilarityChecks() {
        ItemStack[] full = new ItemStack[54];
        Arrays.fill(full, new Stack(64, "a"));
        DustbinBatch batch = new DustbinBatch(Arrays.asList(page(full), page(full), page(Arrays.copyOf(full, 27))));
        ItemStack incoming = new Stack(1, "a");
        for (int i = 0; i < 10000; ++i) assertFalse(batch.insert(incoming));
        assertEquals(30000, pageReads);
        assertEquals(0, comparisons);
    }

    @Test public void respectsMetadataAndFirstEmptySlotInPageOrder() {
        ItemStack[] first = {new Stack(12, "b"), new Stack(62, "a")};
        ItemStack[] second = {null, new Stack(10, "a")};
        DustbinBatch batch = new DustbinBatch(Arrays.asList(page(first), page(second)));
        assertTrue(batch.insert(new Stack(5, "a")));
        assertEquals(12, first[0].getAmount());
        assertEquals(64, first[1].getAmount());
        assertEquals(3, second[0].getAmount());
        assertEquals(10, second[1].getAmount());
        assertTrue(batch.insert(new Stack(2, "a")));
        assertEquals(5, second[0].getAmount());
    }

    @Test public void doesNotOverwriteReplacedSlot() {
        ItemStack[] slots = {new Stack(1, "a"), null};
        DustbinBatch batch = new DustbinBatch(Arrays.asList(page(slots)));
        assertTrue(batch.insert(new Stack(1, "a")));
        slots[1] = new Stack(64, "b");
        ItemStack incoming = new Stack(64, "a");
        assertFalse(batch.insert(incoming));
        assertEquals(2, incoming.getAmount());
        assertEquals("b", ((Stack) slots[1]).tag);
    }

    @Test public void findsSlotFreedAfterBatchCachedFull() {
        ItemStack[] slots = {new Stack(64, "a"), new Stack(64, "b")};
        DustbinBatch batch = new DustbinBatch(Arrays.asList(page(slots)));
        assertFalse(batch.insert(new Stack(1, "c")));
        slots[0] = null;
        ItemStack incoming = new Stack(3, "c");
        assertTrue(batch.insert(incoming));
        assertSame(incoming, slots[0]);
    }

    @Test public void repeatedSuccessfulInsertsIndexPagesOnlyOnce() {
        ItemStack[] p0 = new ItemStack[54];
        ItemStack[] p1 = new ItemStack[54];
        ItemStack[] p2 = new ItemStack[27];
        DustbinBatch batch = new DustbinBatch(Arrays.asList(page(p0), page(p1), page(p2)));
        for (int i = 0; i < 135; ++i) assertTrue(batch.insert(new Stack(64, "a")));
        assertEquals(3, pageReads);
        assertEquals(0, comparisons);
    }
}
