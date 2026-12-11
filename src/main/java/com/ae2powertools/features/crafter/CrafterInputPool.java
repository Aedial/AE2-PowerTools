package com.ae2powertools.features.crafter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.item.ItemStack;

import appeng.api.storage.data.IAEItemStack;

import com.ae2powertools.util.SaturatingMath;


/**
 * Shared retained inputs and their reservations for a crafting cycle.
 */
final class CrafterInputPool {

    private static class Source {
        private final CrafterEntry entry;
        private final IAEItemStack stack;
        private long available;

        private Source(CrafterEntry entry, IAEItemStack stack) {
            this.entry = entry;
            this.stack = stack;
            this.available = stack.getStackSize();
        }
    }

    private static class Claim {
        private final Source source;
        private long available;

        private Claim(Source source, long available) {
            this.source = source;
            this.available = available;
        }
    }

    static class Use {
        private final Claim claim;
        private final long count;

        private Use(Claim claim, long count) {
            this.claim = claim;
            this.count = count;
        }
    }

    private static class Resource {
        private final IAEItemStack item;
        private final boolean durability;
        private final boolean fuzzy;
        private final long demand;
        private final long networkSupply;
        private final List<Claim> claims = new ArrayList<>();
        private long retainedSupply;

        private Resource(IAEItemStack item, boolean durability, boolean fuzzy, long demand, long networkSupply) {
            this.item = item;
            this.durability = durability;
            this.fuzzy = fuzzy;
            this.demand = demand;
            this.networkSupply = networkSupply;
        }

        private boolean matches(IAEItemStack stack) {
            if (!durability || !fuzzy) return item.isSameType(stack);

            ItemStack expected = item.createItemStack();
            ItemStack actual = stack.createItemStack();
            return expected.getItem() == actual.getItem() && ItemStack.areItemStackTagsEqual(expected, actual);
        }

        private long remainingDemand(boolean shortagesOnly) {
            long target = shortagesOnly ? Math.max(0L, demand - networkSupply) : demand;
            return Math.max(0L, target - retainedSupply);
        }
    }

    private final List<Source> sources = new ArrayList<>();
    private final Map<ItemStackKey, Resource> resources = new LinkedHashMap<>();

    CrafterInputPool(List<CrafterEntry> entries) {
        for (CrafterEntry entry : entries) {
            for (IAEItemStack stack : entry.getPendingInputs()) {
                if (stack != null && stack.getStackSize() > 0L) sources.add(new Source(entry, stack));
            }
        }

        sources.sort(Comparator.comparingInt((Source source) -> source.stack.createItemStack().getItemDamage())
            .reversed());
    }

    void addResource(ItemStackKey key, CrafterEntry entry, CrafterRecipeInfo.IngredientInfo ingredient,
                     long demand, long networkSupply) {
        boolean durability = ingredient.getType() == CrafterRecipeInfo.IngredientType.DURABILITY;
        resources.put(key, new Resource(ingredient.getItem(), durability,
            durability && entry.isFuzzyDurabilityEnabled(), demand, networkSupply));
    }

    void reserveInputs() {
        // Cover network shortages before reserving inputs that can replace network stock
        reserveInputs(true);
        reserveInputs(false);

        // Separate recipe slots need separate tools even when their combined durability is sufficient
        reserveDurabilityTools();
    }

    private void reserveInputs(boolean shortagesOnly) {
        for (Source source : sources) {
            while (source.available > 0L) {
                List<Resource> matches = new ArrayList<>();
                for (Resource resource : resources.values()) {
                    if (resource.remainingDemand(shortagesOnly) <= 0L || !resource.matches(source.stack)) continue;
                    if (unitsPerItem(resource, source.stack) > 0L) matches.add(resource);
                }

                if (matches.isEmpty()) break;

                long share = Math.max(1L, source.available / matches.size());
                for (Resource resource : matches) {
                    long units = unitsPerItem(resource, source.stack);
                    long needed = CrafterMath.ceilDivPositive(resource.remainingDemand(shortagesOnly), units);
                    long count = Math.min(source.available, Math.min(share, needed));
                    if (count <= 0L) continue;

                    resource.claims.add(new Claim(source, count));
                    resource.retainedSupply = SaturatingMath.saturatingAdd(resource.retainedSupply,
                        SaturatingMath.saturatingMultiply(count, units));
                    source.available -= count;
                }
            }
        }
    }

    private void reserveDurabilityTools() {
        for (Source source : sources) {
            if (source.available <= 0L) continue;

            List<Resource> matches = new ArrayList<>();
            for (Resource resource : resources.values()) {
                if (!resource.durability || resource.demand <= 0L || !resource.matches(source.stack)) continue;
                if (unitsPerItem(resource, source.stack) > 0L) matches.add(resource);
            }

            for (int i = 0; i < matches.size(); i++) {
                Resource resource = matches.get(i);
                long count = source.available / (matches.size() - i);
                if (count <= 0L) continue;

                resource.claims.add(new Claim(source, count));
                source.available -= count;
            }
        }
    }

    long getAvailable(ItemStackKey key) {
        Resource resource = resources.get(key);
        if (resource == null) return 0L;

        return Math.min(resource.demand,
            SaturatingMath.saturatingAdd(resource.networkSupply, resource.retainedSupply));
    }

    List<IAEItemStack> take(ItemStackKey key, long requested, List<Use> uses) {
        List<IAEItemStack> taken = new ArrayList<>();
        Resource resource = resources.get(key);
        if (resource == null) return taken;

        for (Claim claim : resource.claims) {
            if (requested <= 0L) break;
            if (claim.available <= 0L) continue;

            long units = unitsPerItem(resource, claim.source.stack);
            long count = Math.min(claim.available, CrafterMath.ceilDivPositive(requested, units));
            if (count <= 0L) continue;

            IAEItemStack stack = claim.source.stack.copy();
            stack.setStackSize(count);
            taken.add(stack);
            uses.add(new Use(claim, count));
            claim.available -= count;
            requested = Math.max(0L, requested - SaturatingMath.saturatingMultiply(count, units));
        }

        return taken;
    }

    void release(List<Use> uses) {
        for (Use use : uses) use.claim.available += use.count;
    }

    void commit(List<Use> uses) {
        for (Use use : uses) {
            Source source = use.claim.source;
            source.stack.setStackSize(source.stack.getStackSize() - use.count);
        }

        for (Source source : sources) {
            if (source.stack.getStackSize() <= 0L) {
                source.entry.getPendingInputs().removeIf(stack -> stack == source.stack);
            }
        }
    }

    private static long unitsPerItem(Resource resource, IAEItemStack stack) {
        if (!resource.durability) return 1L;

        ItemStack item = stack.createItemStack();
        return Math.max(0, item.getMaxDamage() - item.getItemDamage());
    }
}