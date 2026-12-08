package com.aerin.maidmcp;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 读取 Litematica(.litematic) 和 WorldEdit/Sponge(.schem) 蓝图，转成相对坐标的方块清单。
 * 只做读取，不改世界；方块状态按名称+属性还原，空气和结构空位会被跳过。
 */
public final class SchematicLoader {

    private SchematicLoader() {
    }

    public static final class PlanPart {
        public final int x;
        public final int y;
        public final int z;
        public final BlockState state;

        PlanPart(int x, int y, int z, BlockState state) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.state = state;
        }
    }

    public static final class Plan {
        public String source = "";
        public int width;
        public int height;
        public int length;
        public int skippedAir;
        public final java.util.List<PlanPart> parts = new java.util.ArrayList<>();
    }

    public static Plan load(Path file) throws Exception {
        CompoundTag root;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            root = NbtIo.readCompressed(in);
        }
        if (root == null) throw new IllegalStateException("文件不是有效的 NBT");
        Plan plan = new Plan();
        plan.source = file.getFileName().toString();
        if (root.contains("Regions")) {
            readLitematic(root, plan);
        } else if (root.contains("Blocks") || root.contains("Schematic") || root.contains("BlockData")) {
            readSponge(root, plan);
        } else {
            throw new IllegalStateException("认不出蓝图格式（既不是 litematic 也不是 schem）");
        }
        normalize(plan);
        return plan;
    }

    // ---------------- Litematica ----------------

    private static void readLitematic(CompoundTag root, Plan plan) {
        CompoundTag regions = root.getCompound("Regions");
        for (String name : regions.getAllKeys()) {
            CompoundTag region = regions.getCompound(name);
            CompoundTag posTag = region.getCompound("Position");
            CompoundTag sizeTag = region.getCompound("Size");
            int posX = posTag.getInt("x");
            int posY = posTag.getInt("y");
            int posZ = posTag.getInt("z");
            int rawX = sizeTag.getInt("x");
            int rawY = sizeTag.getInt("y");
            int rawZ = sizeTag.getInt("z");
            int sizeX = Math.abs(rawX);
            int sizeY = Math.abs(rawY);
            int sizeZ = Math.abs(rawZ);
            int startX = rawX < 0 ? posX + rawX + 1 : posX;
            int startY = rawY < 0 ? posY + rawY + 1 : posY;
            int startZ = rawZ < 0 ? posZ + rawZ + 1 : posZ;

            ListTag palette = region.getList("BlockStatePalette", Tag.TAG_COMPOUND);
            long[] data = region.getLongArray("BlockStates");
            if (palette.isEmpty()) continue;
            int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
            int perLong = 64 / bits;
            long mask = (1L << bits) - 1L;

            for (int y = 0; y < sizeY; y++) {
                for (int z = 0; z < sizeZ; z++) {
                    for (int x = 0; x < sizeX; x++) {
                        int index = (y * sizeZ + z) * sizeX + x;
                        long value = 0L;
                        int longIndex = index / perLong;
                        int offset = (index % perLong) * bits;
                        if (longIndex < data.length) {
                            value = (data[longIndex] >>> offset) & mask;
                        }
                        int paletteIndex = (int) value;
                        if (paletteIndex < 0 || paletteIndex >= palette.size()) continue;
                        BlockState state = parseState(palette.getCompound(paletteIndex));
                        if (state == null || state.isAir()) {
                            plan.skippedAir++;
                            continue;
                        }
                        plan.parts.add(new PlanPart(startX + x, startY + y, startZ + z, state));
                    }
                }
            }
        }
    }

    // ---------------- WorldEdit / Sponge ----------------

    private static void readSponge(CompoundTag root, Plan plan) {
        CompoundTag body = root.contains("Schematic") ? root.getCompound("Schematic") : root;
        int width = body.getShort("Width");
        int height = body.getShort("Height");
        int length = body.getShort("Length");
        CompoundTag blocks = body.contains("Blocks") ? body.getCompound("Blocks") : body;
        Tag paletteTag = blocks.get("Palette");
        if (paletteTag == null) paletteTag = body.get("Palette");
        if (paletteTag == null) return;

        int[] paletteIds = new int[0];
        BlockState[] paletteStates;
        if (paletteTag instanceof CompoundTag compound) {
            java.util.Map<String, BlockState> byName = new java.util.LinkedHashMap<>();
            int max = 0;
            java.util.List<String> keys = new java.util.ArrayList<>(compound.getAllKeys());
            for (String key : keys) {
                int id = compound.getInt(key);
                max = Math.max(max, id);
                byName.put(key, parseStateName(key));
            }
            paletteStates = new BlockState[max + 1];
            for (java.util.Map.Entry<String, BlockState> entry : byName.entrySet()) {
                paletteStates[compound.getInt(entry.getKey())] = entry.getValue();
            }
        } else if (paletteTag instanceof ListTag list) {
            paletteStates = new BlockState[list.size()];
            for (int i = 0; i < list.size(); i++) {
                paletteStates[i] = parseState(list.getCompound(i));
            }
        } else {
            return;
        }

        byte[] data = blocks.contains("Data") ? blocks.getByteArray("Data") : body.getByteArray("BlockData");
        if (data == null || data.length == 0) return;

        int total = width * height * length;
        int cursor = 0;
        for (int i = 0; i < total; i++) {
            int value = 0;
            int shift = 0;
            while (true) {
                if (cursor >= data.length) return;
                int b = data[cursor++] & 0xFF;
                value |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
                if (shift > 35) break;
            }
            BlockState state = value >= 0 && value < paletteStates.length ? paletteStates[value] : null;
            if (state == null || state.isAir()) {
                plan.skippedAir++;
                continue;
            }
            int x = i % width;
            int z = (i / width) % length;
            int y = i / (width * length);
            plan.parts.add(new PlanPart(x, y, z, state));
        }
    }

    // ---------------- 公共 ----------------

    private static void normalize(Plan plan) {
        if (plan.parts.isEmpty()) {
            plan.width = 0;
            plan.height = 0;
            plan.length = 0;
            return;
        }
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (PlanPart part : plan.parts) {
            minX = Math.min(minX, part.x);
            minY = Math.min(minY, part.y);
            minZ = Math.min(minZ, part.z);
            maxX = Math.max(maxX, part.x);
            maxY = Math.max(maxY, part.y);
            maxZ = Math.max(maxZ, part.z);
        }
        final int fx = minX, fy = minY, fz = minZ;
        java.util.List<PlanPart> shifted = new java.util.ArrayList<>(plan.parts.size());
        for (PlanPart part : plan.parts) {
            shifted.add(new PlanPart(part.x - fx, part.y - fy, part.z - fz, part.state));
        }
        plan.parts.clear();
        plan.parts.addAll(shifted);
        plan.width = maxX - minX + 1;
        plan.height = maxY - minY + 1;
        plan.length = maxZ - minZ + 1;
    }

    private static BlockState parseState(CompoundTag tag) {
        if (tag == null || !tag.contains("Name")) return null;
        StringBuilder sb = new StringBuilder(tag.getString("Name"));
        CompoundTag props = tag.getCompound("Properties");
        if (!props.isEmpty()) {
            sb.append('[');
            boolean first = true;
            for (String key : props.getAllKeys()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(key).append('=').append(props.getString(key));
            }
            sb.append(']');
        }
        return parseStateName(sb.toString());
    }

    @SuppressWarnings("unchecked")
    private static BlockState parseStateName(String text) {
        String name = text;
        String propText = "";
        int bracket = text.indexOf('[');
        if (bracket >= 0) {
            name = text.substring(0, bracket);
            int end = text.lastIndexOf(']');
            propText = end > bracket ? text.substring(bracket + 1, end) : "";
        }
        ResourceLocation id = ResourceLocation.tryParse(name);
        if (id == null) return Blocks.AIR.defaultBlockState();
        Block block = BuiltInRegistries.BLOCK.get(id);
        BlockState state = block.defaultBlockState();
        if (!propText.isBlank()) {
            for (String pair : propText.split(",")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String key = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                Property<?> property = block.getStateDefinition().getProperty(key);
                if (property == null) continue;
                state = setProperty(state, property, value);
            }
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState setProperty(BlockState state, Property<T> property, String value) {
        return property.getValue(value).map(v -> state.setValue(property, v)).orElse(state);
    }
}



