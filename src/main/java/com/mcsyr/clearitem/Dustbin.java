package com.mcsyr.clearitem;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;

public class Dustbin {
    public static ArrayList<Inventory> DustbinList = new ArrayList<>();
    public static int binSize = 0;

    public Dustbin() {
    }

    public static synchronized void page() {
        for (Inventory inv : DustbinList) {
            ItemStack prev = new ItemStack(Material.BOOK);
            ItemMeta prevMeta = prev.getItemMeta();
            assert prevMeta != null;
            prevMeta.setDisplayName(Main.PublicDustbinPrePageName);
            ArrayList<String> prevLore = new ArrayList<>();
            prevLore.add(Main.PublicDustbinPrePageDes);
            prevMeta.setLore(prevLore);
            prev.setItemMeta(prevMeta);
            ItemStack next = new ItemStack(Material.BOOK);

            ItemMeta nextMeta = next.getItemMeta();
            assert nextMeta != null;
            nextMeta.setDisplayName(Main.PublicDustbinNextPageName);
            ArrayList<String> nextLore = new ArrayList<>();
            nextLore.add(Main.PublicDustbinNextPageDes);
            nextMeta.setLore(nextLore);
            next.setItemMeta(nextMeta);
            if (!inv.contains(prev)) {
                inv.setItem(inv.getSize() - 9, prev);
            }
            if (!inv.contains(next)) {
                inv.setItem(inv.getSize() - 1, next);
            }
        }
    }

    public static Boolean addItem(ItemStack itemStack) {
        return addItem(itemStack, new DustbinBatch(DustbinList));
    }

    static synchronized boolean addItem(ItemStack itemStack, DustbinBatch batch) {
        Main.DustbinLock = true;
        try {
            ItemMeta meta = itemStack.getItemMeta();
            if (meta != null && tools.isIncludedString(Main.PublicDustbinWhiteListName, meta.getDisplayName())) {
                return false;
            }
            return batch.insert(itemStack);
        } finally {
            Main.DustbinLock = false;
        }
    }

    public static synchronized void ClearDustbin() {
        for (Inventory inventory : DustbinList) {
            inventory.clear();
        }
    }

    static {
        int Size = Main.PublicDustbinSize;
        int PageSize = Size / 54;
        if (Size > 54) {
            for (int i = 0; i < PageSize; i++) {
                DustbinList.add(Bukkit.createInventory((InventoryHolder) null, 54, Main.PublicDustbinName + "第" + (i + 1) + "页"));
                binSize++;
            }
            if (((Size % 54 + 5) / 9) * 9 != 0) {
                DustbinList.add(Bukkit.createInventory((InventoryHolder) null, ((Size % 54 + 5) / 9) * 9, Main.PublicDustbinName + "第" + (binSize + 1) + "页"));
                binSize++;
            }
        } else {
            DustbinList.add(Bukkit.createInventory((InventoryHolder) null, Size, Main.PublicDustbinName + "第" + 1 + "页"));
            binSize++;
        }
        if(PageSize>1)
            page();
    }
}
