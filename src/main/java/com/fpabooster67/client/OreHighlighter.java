package com.fpabooster67.client;

import com.fpabooster67.FpaBooster67;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Подсветка руды (уголь, железо, алмазы) сквозь стены на любом расстоянии (во всех загруженных чанках)
 * и индикатор сверху, который всегда показывает, где ближайшая руда каждого вида и сколько до неё блоков.
 * Рамки включаются и выключаются кнопкой, индикатор выключить нельзя.
 */
@Mod.EventBusSubscriber(modid = FpaBooster67.MODID, value = Dist.CLIENT)
public final class OreHighlighter {

    /** Кнопка по умолчанию не назначена (GLFW_KEY_UNKNOWN): игрок выбирает её сам в настройках управления. */
    public static final KeyMapping TOGGLE_KEY = new KeyMapping(
            "key.fpabooster67.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN,
            "key.categories.fpabooster67");

    private static final int COAL = 0;
    private static final int IRON = 1;
    private static final int DIAMOND = 2;

    private static final String[] NAMES = {"Уголь", "Железо", "Алмаз"};
    /** Цвета рамок и надписей: уголь светло-серый, железо оранжевый, алмаз голубой. */
    private static final float[][] COLORS = {
            {0.85F, 0.85F, 0.85F},
            {1.00F, 0.60F, 0.25F},
            {0.20F, 0.95F, 1.00F},
    };
    private static final int[] TEXT_COLORS = {0xDDDDDD, 0xFF9940, 0x33F2FF};

    /** Сколько новых чанков просматриваем за один тик (чтобы не тормозило игру). */
    private static final int CHUNKS_PER_TICK = 2;

    private static final class Ore {
        final BlockPos pos;
        final int kind;

        Ore(BlockPos pos, int kind) {
            this.pos = pos;
            this.kind = kind;
        }
    }

    /** Найденная руда по чанкам. Чанк просматриваем один раз, когда он загрузился. */
    private static final Map<Long, List<Ore>> CHUNKS = new HashMap<>();
    private static ClientLevel lastLevel;
    private static final Ore[] NEAREST = new Ore[3];
    private static boolean enabled = true;
    private static int tickCounter;

    private OreHighlighter() {
    }

    private static int kindOf(BlockState state) {
        Block b = state.getBlock();
        if (b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE) {
            return COAL;
        }
        if (b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE) {
            return IRON;
        }
        if (b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE) {
            return DIAMOND;
        }
        return -1;
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        while (TOGGLE_KEY.consumeClick()) {
            if (mc.screen == null) {
                enabled = !enabled;
            }
        }
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        if (level == null || player == null) {
            CHUNKS.clear();
            Arrays.fill(NEAREST, null);
            lastLevel = null;
            return;
        }
        if (level != lastLevel) {
            // зашли в другой мир или измерение
            CHUNKS.clear();
            Arrays.fill(NEAREST, null);
            lastLevel = level;
        }

        int view = mc.options.getEffectiveRenderDistance();
        int pcx = player.getBlockX() >> 4;
        int pcz = player.getBlockZ() >> 4;

        // Забываем чанки, которые остались далеко позади
        CHUNKS.keySet().removeIf(key ->
                Math.abs(ChunkPos.getX(key) - pcx) > view + 2 || Math.abs(ChunkPos.getZ(key) - pcz) > view + 2);

        // Просматриваем новые загруженные чанки, начиная с ближних
        int budget = CHUNKS_PER_TICK;
        for (int r = 0; r <= view && budget > 0; r++) {
            for (int dx = -r; dx <= r && budget > 0; dx++) {
                for (int dz = -r; dz <= r && budget > 0; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue;
                    }
                    long key = ChunkPos.asLong(pcx + dx, pcz + dz);
                    if (CHUNKS.containsKey(key)) {
                        continue;
                    }
                    List<Ore> found = scanChunk(level, pcx + dx, pcz + dz);
                    if (found != null) {
                        CHUNKS.put(key, found);
                        budget--;
                    }
                }
            }
        }

        // Раз в 5 тиков: убираем сломанную руду и ищем ближайшую каждого вида
        if (++tickCounter >= 5) {
            tickCounter = 0;
            updateNearest(level, player);
        }
    }

    /** Ищем руду в одном чанке. Возвращает null, если чанк ещё не загружен. */
    private static List<Ore> scanChunk(ClientLevel level, int cx, int cz) {
        ChunkAccess chunk = level.getChunk(cx, cz, ChunkStatus.FULL, false);
        if (chunk == null) {
            return null;
        }
        List<Ore> found = new ArrayList<>();
        LevelChunkSection[] sections = chunk.getSections();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = sections[i];
            if (section == null || section.hasOnlyAir() || !section.maybeHas(state -> kindOf(state) >= 0)) {
                continue;
            }
            int baseY = chunk.getMinBuildHeight() + i * 16;
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        int kind = kindOf(section.getBlockState(x, y, z));
                        if (kind >= 0) {
                            found.add(new Ore(new BlockPos((cx << 4) + x, baseY + y, (cz << 4) + z), kind));
                        }
                    }
                }
            }
        }
        return found;
    }

    private static void updateNearest(ClientLevel level, LocalPlayer player) {
        Arrays.fill(NEAREST, null);
        double[] best = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
        Vec3 eye = player.getEyePosition();
        for (List<Ore> list : CHUNKS.values()) {
            // руду, которую сломали, убираем из списка
            list.removeIf(o -> kindOf(level.getBlockState(o.pos)) != o.kind);
            for (Ore o : list) {
                double d = Vec3.atCenterOf(o.pos).distanceToSqr(eye);
                if (d < best[o.kind]) {
                    best[o.kind] = d;
                    NEAREST[o.kind] = o;
                }
            }
        }
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS
                || !enabled || CHUNKS.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        PoseStack pose = event.getPoseStack();
        Vec3 cam = event.getCamera().getPosition();
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        VertexConsumer lines = buffers.getBuffer(OreRenderTypes.LINES_THROUGH_WALLS);

        pose.pushPose();
        pose.translate(-cam.x, -cam.y, -cam.z);
        for (List<Ore> list : CHUNKS.values()) {
            for (Ore ore : list) {
                float[] c = COLORS[ore.kind];
                LevelRenderer.renderLineBox(pose, lines, new AABB(ore.pos).inflate(0.002D),
                        c[0], c[1], c[2], 1.0F);
            }
        }
        pose.popPose();
        buffers.endBatch(OreRenderTypes.LINES_THROUGH_WALLS);
    }

    /** Индикатор сверху по центру: ближайшая руда каждого вида, куда идти и сколько блоков. Не выключается. */
    @SubscribeEvent
    public static void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.options.hideGui) {
            return;
        }
        GuiGraphics g = event.getGuiGraphics();
        int cx = g.guiWidth() / 2;
        for (int kind = 0; kind < 3; kind++) {
            Ore ore = NEAREST[kind];
            String text;
            int color;
            if (ore == null) {
                text = NAMES[kind] + ": не найден";
                color = 0x888888;
            } else {
                text = NAMES[kind] + ": " + describe(player, ore.pos);
                color = TEXT_COLORS[kind];
            }
            g.drawCenteredString(mc.font, text, cx, 4 + kind * 11, color);
        }
    }

    /** Например «прямо, вверх, 23 бл.»: куда идти относительно того, куда ты смотришь, и сколько блоков. */
    private static String describe(LocalPlayer player, BlockPos pos) {
        Vec3 target = Vec3.atCenterOf(pos);
        Vec3 eye = player.getEyePosition();
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        long blocks = Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz));

        StringBuilder sb = new StringBuilder();
        if (horizontal >= 1.5D) {
            // в Майнкрафте поворот вправо увеличивает угол; 0 градусов это взгляд на юг (+Z)
            double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
            double rel = Mth.wrapDegrees(targetYaw - player.getYRot());
            int sector = (int) Math.round(rel / 45.0D);
            switch (sector) {
                case 0:
                    sb.append("прямо");
                    break;
                case 1:
                    sb.append("прямо-вправо");
                    break;
                case 2:
                    sb.append("вправо");
                    break;
                case 3:
                    sb.append("назад-вправо");
                    break;
                case -1:
                    sb.append("прямо-влево");
                    break;
                case -2:
                    sb.append("влево");
                    break;
                case -3:
                    sb.append("назад-влево");
                    break;
                default:
                    sb.append("назад");
                    break;
            }
        }
        if (Math.abs(dy) >= 2.5D) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(dy > 0 ? "вверх" : "вниз");
        }
        if (sb.length() == 0) {
            sb.append("рядом");
        }
        sb.append(", ").append(blocks).append(" бл.");
        return sb.toString();
    }
}
