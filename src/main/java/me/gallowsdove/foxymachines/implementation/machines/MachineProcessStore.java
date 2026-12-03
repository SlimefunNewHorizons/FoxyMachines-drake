package me.gallowsdove.foxymachines.implementation.machines;

import me.mrCookieSlime.Slimefun.Objects.SlimefunItem.abstractItems.MachineRecipe;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Thread-safe, BlockStorage-backed state store for FoxyMachines custom ticking machines
 * that consume inputs upfront ({@link ImprovementForge}, {@link ElectricGoldRefinery}, {@link PotionMixer}).
 *
 * <p>Persists the active recipe's output items, total ticks, and remaining ticks so that
 * server restarts resume in-flight operations and block breaks atomically refund pending outputs
 * without risking duplication against async {@code BlockTicker} threads.
 */
final class MachineProcessStore {
    static final String KEY_OUTPUT = "foxy_proc_out";
    static final String KEY_TOTAL_TICKS = "foxy_proc_ticks";
    static final String KEY_TIMELEFT = "foxy_proc_left";

    interface StorageBackend {
        @Nullable
        String get(@Nonnull Location location, @Nonnull String key);

        void set(@Nonnull Location location, @Nonnull String key, @Nullable String value);
    }

    interface ItemCodec {
        @Nullable
        String encode(@Nonnull ItemStack[] items);

        @Nullable
        ItemStack[] decode(@Nonnull String serialized);
    }

    private static final StorageBackend BLOCK_STORAGE_BACKEND = new StorageBackend() {
        @Nullable
        @Override
        public String get(@Nonnull Location location, @Nonnull String key) {
            return BlockStorage.getLocationInfo(location, key);
        }

        @Override
        public void set(@Nonnull Location location, @Nonnull String key, @Nullable String value) {
            BlockStorage.addBlockInfo(location, key, value);
        }
    };

    private static final ItemCodec YAML_BASE64_CODEC = new ItemCodec() {
        @Nullable
        @Override
        public String encode(@Nonnull ItemStack[] items) {
            List<ItemStack> valid = new ArrayList<>();
            for (ItemStack item : items) {
                if (item != null && !item.getType().isAir() && item.getAmount() > 0) {
                    valid.add(item.clone());
                }
            }
            if (valid.isEmpty()) {
                return null;
            }
            YamlConfiguration config = new YamlConfiguration();
            config.set("count", valid.size());
            for (int i = 0; i < valid.size(); i++) {
                config.set("item_" + i, valid.get(i));
            }
            return Base64.getEncoder().encodeToString(config.saveToString().getBytes(StandardCharsets.UTF_8));
        }

        @Nullable
        @Override
        public ItemStack[] decode(@Nonnull String serialized) {
            if (serialized.isEmpty()) {
                return null;
            }
            try {
                String yaml = new String(Base64.getDecoder().decode(serialized), StandardCharsets.UTF_8);
                YamlConfiguration config = new YamlConfiguration();
                config.loadFromString(yaml);
                int count = config.getInt("count", 0);
                if (count <= 0) {
                    return null;
                }
                List<ItemStack> items = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    ItemStack item = config.getItemStack("item_" + i);
                    if (item != null && !item.getType().isAir() && item.getAmount() > 0) {
                        items.add(item);
                    }
                }
                return items.isEmpty() ? null : items.toArray(new ItemStack[0]);
            } catch (IllegalArgumentException | InvalidConfigurationException ignored) {
                // Leave raw BlockStorage value untouched so an administrator can inspect/recover it.
                return null;
            }
        }
    };

    private final Map<Block, MachineRecipe> processing;
    private final Map<Block, Integer> progress;
    private final StorageBackend storage;
    private final ItemCodec codec;
    private final Object stateLock = new Object();

    MachineProcessStore(@Nonnull Map<Block, MachineRecipe> processing, @Nonnull Map<Block, Integer> progress) {
        this(processing, progress, BLOCK_STORAGE_BACKEND, YAML_BASE64_CODEC);
    }

    MachineProcessStore(
            @Nonnull Map<Block, MachineRecipe> processing,
            @Nonnull Map<Block, Integer> progress,
            @Nonnull StorageBackend storage,
            @Nonnull ItemCodec codec
    ) {
        this.processing = Objects.requireNonNull(processing, "processing");
        this.progress = Objects.requireNonNull(progress, "progress");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    void start(@Nonnull Block block, @Nonnull MachineRecipe recipe) {
        int ticks = Math.max(0, recipe.getTicks());
        synchronized (stateLock) {
            processing.put(block, recipe);
            progress.put(block, ticks);

            Location loc = block.getLocation();
            String encoded = codec.encode(recipe.getOutput());
            if (encoded != null) {
                storage.set(loc, KEY_OUTPUT, encoded);
                storage.set(loc, KEY_TOTAL_TICKS, Integer.toString(ticks));
                storage.set(loc, KEY_TIMELEFT, Integer.toString(ticks));
            }
        }
    }

    @Nullable
    MachineRecipe getProcessing(@Nonnull Block block) {
        MachineRecipe cached = processing.get(block);
        if (cached != null) {
            return cached;
        }
        return hydrateFromStorage(block);
    }

    int getTimeLeft(@Nonnull Block block) {
        Integer cached = progress.get(block);
        if (cached != null) {
            return cached;
        }
        if (hydrateFromStorage(block) != null) {
            return progress.getOrDefault(block, 0);
        }
        return 0;
    }

    void setTimeLeft(@Nonnull Block block, int timeLeft) {
        int clamped = Math.max(0, timeLeft);
        progress.put(block, clamped);
        storage.set(block.getLocation(), KEY_TIMELEFT, Integer.toString(clamped));
    }

    /**
     * Atomically completes the expected recipe. Returns {@code true} only if this caller won the
     * removal race (preventing duplication if {@link #claimForBreak(Block)} ran concurrently).
     */
    boolean complete(@Nonnull Block block, @Nonnull MachineRecipe expected) {
        synchronized (stateLock) {
            if (!processing.remove(block, expected)) {
                return false;
            }
            progress.remove(block);
            clearStorage(block.getLocation());
            return true;
        }
    }

    /**
     * Atomically claims and clears any in-flight recipe (from memory or persisted storage) when
     * the machine block is broken. Returns cloned output items to be dropped/refunded.
     */
    @Nonnull
    List<ItemStack> claimForBreak(@Nonnull Block block) {
        MachineRecipe active;
        synchronized (stateLock) {
            active = processing.remove(block);
            if (active == null) {
                active = readRecipeFromStorage(block.getLocation());
            }
            progress.remove(block);
            clearStorage(block.getLocation());
        }

        if (active == null || active.getOutput() == null) {
            return Collections.emptyList();
        }
        List<ItemStack> refund = new ArrayList<>();
        for (ItemStack output : active.getOutput()) {
            if (output != null && output.getAmount() > 0) {
                refund.add(output.clone());
            }
        }
        return refund;
    }

    static boolean fitsAll(@Nonnull BlockMenu inv, @Nullable ItemStack[] outputs, @Nonnull int[] outputSlots) {
        if (outputs == null) {
            return true;
        }
        for (ItemStack output : outputs) {
            if (output != null && output.getAmount() > 0 && !inv.fits(output, outputSlots)) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    private MachineRecipe hydrateFromStorage(@Nonnull Block block) {
        synchronized (stateLock) {
            MachineRecipe cached = processing.get(block);
            if (cached != null) {
                return cached;
            }
            Location loc = block.getLocation();
            MachineRecipe restored = readRecipeFromStorage(loc);
            if (restored == null) {
                return null;
            }
            int timeLeft = parseNonNegativeInt(storage.get(loc, KEY_TIMELEFT), 0);
            processing.put(block, restored);
            progress.put(block, timeLeft);
            return restored;
        }
    }

    @Nullable
    private MachineRecipe readRecipeFromStorage(@Nonnull Location loc) {
        String encoded = storage.get(loc, KEY_OUTPUT);
        if (encoded == null || encoded.isEmpty()) {
            return null;
        }
        ItemStack[] outputs = codec.decode(encoded);
        if (outputs == null || outputs.length == 0) {
            return null;
        }
        int timeLeft = parseNonNegativeInt(storage.get(loc, KEY_TIMELEFT), 0);
        int totalTicks = parseNonNegativeInt(storage.get(loc, KEY_TOTAL_TICKS), Math.max(1, timeLeft));
        MachineRecipe recipe = new MachineRecipe(0, new ItemStack[0], outputs);
        recipe.setTicks(Math.max(1, totalTicks));
        return recipe;
    }

    private void clearStorage(@Nonnull Location loc) {
        storage.set(loc, KEY_OUTPUT, null);
        storage.set(loc, KEY_TOTAL_TICKS, null);
        storage.set(loc, KEY_TIMELEFT, null);
    }

    private static int parseNonNegativeInt(@Nullable String raw, int fallback) {
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
