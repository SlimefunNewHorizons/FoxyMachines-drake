package me.gallowsdove.foxymachines.implementation.machines;

import me.mrCookieSlime.Slimefun.Objects.SlimefunItem.abstractItems.MachineRecipe;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MachineProcessStoreTest {

    private static final class InMemoryStorage implements MachineProcessStore.StorageBackend {
        private final Map<String, String> values = new HashMap<>();

        private String compositeKey(Location loc, String key) {
            return loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ() + ":" + key;
        }

        @Override
        public String get(Location location, String key) {
            return values.get(compositeKey(location, key));
        }

        @Override
        public void set(Location location, String key, String value) {
            String k = compositeKey(location, key);
            if (value == null) {
                values.remove(k);
            } else {
                values.put(k, value);
            }
        }

        boolean isEmpty() {
            return values.isEmpty();
        }
    }

    private static final class StubItemStack extends ItemStack {
        private final Material material;
        private final int amount;

        StubItemStack(Material material, int amount) {
            super();
            this.material = material;
            this.amount = amount;
        }

        @Override
        public Material getType() {
            return material;
        }

        @Override
        public int getAmount() {
            return amount;
        }

        @Override
        public ItemStack clone() {
            return new StubItemStack(material, amount);
        }
    }

    private static final MachineProcessStore.ItemCodec STUB_CODEC = new MachineProcessStore.ItemCodec() {
        @Override
        public String encode(ItemStack[] items) {
            StringBuilder sb = new StringBuilder();
            for (ItemStack item : items) {
                if (item != null && item.getAmount() > 0) {
                    if (sb.length() > 0) {
                        sb.append(';');
                    }
                    sb.append(item.getType().name()).append(':').append(item.getAmount());
                }
            }
            return sb.length() == 0 ? null : sb.toString();
        }

        @Override
        public ItemStack[] decode(String serialized) {
            if (serialized == null || serialized.isEmpty() || !serialized.contains(":")) {
                return null;
            }
            String[] parts = serialized.split(";");
            ItemStack[] out = new ItemStack[parts.length];
            for (int i = 0; i < parts.length; i++) {
                String[] kv = parts[i].split(":");
                if (kv.length != 2) {
                    return null;
                }
                try {
                    out[i] = new StubItemStack(Material.valueOf(kv[0]), Integer.parseInt(kv[1]));
                } catch (IllegalArgumentException ex) {
                    return null;
                }
            }
            return out;
        }
    };

    private static Block fakeBlock(int x, int y, int z) {
        Location location = new Location(null, x, y, z);
        return (Block) Proxy.newProxyInstance(
                Block.class.getClassLoader(),
                new Class<?>[] { Block.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getLocation":
                            return location.clone();
                        case "equals":
                            return proxy == args[0];
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "toString":
                            return "FakeBlock(" + x + "," + y + "," + z + ")";
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                }
        );
    }

    @Test
    void persistsProgressAndResumesAfterSimulatedRestart() {
        InMemoryStorage storage = new InMemoryStorage();
        Block blockBeforeRestart = fakeBlock(10, 64, -20);

        MachineProcessStore before = new MachineProcessStore(
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(),
                storage,
                STUB_CODEC
        );

        MachineRecipe recipe = new MachineRecipe(45, new ItemStack[0], new ItemStack[] {
                new StubItemStack(Material.NETHERITE_CHESTPLATE, 1)
        });
        before.start(blockBeforeRestart, recipe);
        before.setTimeLeft(blockBeforeRestart, 17);

        // Simulate server restart: new empty in-memory maps over the same BlockStorage backend
        Block blockAfterRestart = fakeBlock(10, 64, -20);
        MachineProcessStore after = new MachineProcessStore(
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(),
                storage,
                STUB_CODEC
        );

        MachineRecipe restored = after.getProcessing(blockAfterRestart);
        assertNotNull(restored);
        assertEquals(recipe.getTicks(), restored.getTicks());
        assertEquals(1, restored.getOutput().length);
        assertEquals(Material.NETHERITE_CHESTPLATE, restored.getOutput()[0].getType());
        assertEquals(1, restored.getOutput()[0].getAmount());
        assertEquals(17, after.getTimeLeft(blockAfterRestart));
    }

    @Test
    void claimForBreakRefundsActiveOutputAndPreventsConcurrentCompletionDupe() {
        InMemoryStorage storage = new InMemoryStorage();
        Block block = fakeBlock(1, 70, 2);
        Map<Block, MachineRecipe> processing = new ConcurrentHashMap<>();
        Map<Block, Integer> progress = new ConcurrentHashMap<>();
        MachineProcessStore store = new MachineProcessStore(processing, progress, storage, STUB_CODEC);

        MachineRecipe recipe = new MachineRecipe(10, new ItemStack[0], new ItemStack[] {
                new StubItemStack(Material.GOLD_INGOT, 1)
        });
        store.start(block, recipe);

        List<ItemStack> refund = store.claimForBreak(block);
        assertEquals(1, refund.size());
        assertEquals(Material.GOLD_INGOT, refund.get(0).getType());
        assertTrue(processing.isEmpty());
        assertTrue(progress.isEmpty());
        assertTrue(storage.isEmpty());

        // Concurrent ticker trying to complete the same recipe must lose the race (no dupe)
        assertFalse(store.complete(block, recipe));
        assertTrue(store.claimForBreak(block).isEmpty());
    }

    @Test
    void claimForBreakRightAfterRestartBeforeFirstTickRefundsPersistedOutput() {
        InMemoryStorage storage = new InMemoryStorage();
        Block beforeBlock = fakeBlock(-5, 80, 12);
        MachineProcessStore before = new MachineProcessStore(
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(),
                storage,
                STUB_CODEC
        );

        MachineRecipe recipe = new MachineRecipe(30, new ItemStack[0], new ItemStack[] {
                new StubItemStack(Material.POTION, 1)
        });
        before.start(beforeBlock, recipe);

        // Restart: new empty maps; player breaks block before any tick runs
        Block afterBlock = fakeBlock(-5, 80, 12);
        MachineProcessStore after = new MachineProcessStore(
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(),
                storage,
                STUB_CODEC
        );

        List<ItemStack> refund = after.claimForBreak(afterBlock);
        assertEquals(1, refund.size());
        assertEquals(Material.POTION, refund.get(0).getType());
        assertTrue(storage.isEmpty());
        assertNull(after.getProcessing(afterBlock));
    }

    @Test
    void completeClearsStateAndPreventsSubsequentBreakRefund() {
        InMemoryStorage storage = new InMemoryStorage();
        Block block = fakeBlock(4, 65, 9);
        MachineProcessStore store = new MachineProcessStore(
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(),
                storage,
                STUB_CODEC
        );

        MachineRecipe recipe = new MachineRecipe(5, new ItemStack[0], new ItemStack[] {
                new StubItemStack(Material.DIAMOND_PICKAXE, 1)
        });
        store.start(block, recipe);

        assertTrue(store.complete(block, recipe));
        assertTrue(storage.isEmpty());
        assertTrue(store.claimForBreak(block).isEmpty());
    }

    @Test
    void corruptedStoragePayloadDoesNotCrashAndPreservesRawEntry() {
        InMemoryStorage storage = new InMemoryStorage();
        Block block = fakeBlock(99, 64, 99);
        storage.set(block.getLocation(), MachineProcessStore.KEY_OUTPUT, "corrupted-not-valid");
        storage.set(block.getLocation(), MachineProcessStore.KEY_TIMELEFT, "12");

        MachineProcessStore store = new MachineProcessStore(
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(),
                storage,
                STUB_CODEC
        );

        assertNull(store.getProcessing(block));
        assertEquals("corrupted-not-valid", storage.get(block.getLocation(), MachineProcessStore.KEY_OUTPUT));
    }

    @Test
    void publicMachineMapsAreThreadSafeConcurrentHashMaps() {
        assertTrue(ImprovementForge.processing instanceof ConcurrentHashMap);
        assertTrue(ImprovementForge.progress instanceof ConcurrentHashMap);
        assertTrue(PotionMixer.processing instanceof ConcurrentHashMap);
        assertTrue(PotionMixer.progress instanceof ConcurrentHashMap);
    }

    @Test
    void setTimeLeftClampsNegativeValuesToZero() {
        InMemoryStorage storage = new InMemoryStorage();
        Block block = fakeBlock(7, 64, 8);
        MachineProcessStore store = new MachineProcessStore(
                new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(),
                storage,
                STUB_CODEC
        );

        MachineRecipe recipe = new MachineRecipe(1, new ItemStack[0], new ItemStack[] {
                new StubItemStack(Material.GOLD_INGOT, 1)
        });
        store.start(block, recipe);
        store.setTimeLeft(block, -5);

        assertEquals(0, store.getTimeLeft(block));
        assertEquals("0", storage.get(block.getLocation(), MachineProcessStore.KEY_TIMELEFT));
    }
}
