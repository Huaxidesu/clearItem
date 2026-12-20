package com.mcsyr.clearitem;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.junit.Test;
import static org.junit.Assert.*;

public class DenseDropScanTest {
    private int reads;

    @Test public void protectedDropsRequireOneReadAndNoPurgeOrBroadcast() throws Exception {
        Item young = (Item) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Item.class},
            (obj, method, args) -> {
                if (method.getName().equals("getLocation")) return new Location(null, 1, 64, 1);
                if (method.getName().equals("getTicksLived")) return 20;
                throw new AssertionError(method);
            });
        Chunk chunk = (Chunk) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Chunk.class},
            (obj, method, args) -> {
                if (!method.getName().equals("getEntities")) throw new AssertionError(method);
                ++reads;
                return new Entity[]{young};
            });
        World world = (World) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{World.class},
            (obj, method, args) -> {
                switch (method.getName()) {
                    case "getName": return "protected";
                    case "getChunkAt": return chunk;
                    case "isChunkLoaded": return true;
                    default: throw new AssertionError(method);
                }
            });
        Integer age = Main.ClearItemMinAge, max = Main.ClearItemChunkMaxItems;
        try {
            Main.ClearItemMinAge = 60;
            Main.ClearItemChunkMaxItems = 1;
            Method check = DenseDrop.class.getDeclaredMethod("recheck", String.class, World.class, int.class, int.class);
            check.setAccessible(true);
            check.invoke(null, "protected:0:0", world, 0, 0);
            assertTrue(DenseDrop.report().contains("protected:0:0"));
        } finally {
            Main.ClearItemMinAge = age;
            Main.ClearItemChunkMaxItems = max;
            DenseDrop.forgetWorld("protected");
            assertEquals(1, reads);
        }
    }
}
