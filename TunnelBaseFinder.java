package com.meuclient.module.impl;

import com.meuclient.module.Category;
import com.meuclient.module.Module;
import com.meuclient.setting.BooleanSetting;
import com.meuclient.setting.NumberSetting;
import com.meuclient.util.InvUtil;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Tunnel Base Finder (v83, reescrito).
 *
 * Desce ate Y=-52 e abre um corredor 1x2 em linha reta. Tudo e feito do jeito "legitimo":
 *  - gira a cabeca ate o bloco (com velocidade limitada) antes de minerar;
 *  - confirma com raycast que o bloco esta realmente visivel e usa a face certa;
 *  - quebra pelo MultiPlayerGameMode (continueDestroyBlock), o mesmo caminho do clique do mouse,
 *    entao o tempo de quebra, a ferramenta e os pacotes sao os do vanilla.
 * Nao burla nada do servidor.
 */
public class TunnelBaseFinder extends Module {

    private enum Phase { DESCENDING, DETOUR, TUNNELING }

    private static TunnelBaseFinder instance;

    private static final int TARGET_Y = -52;
    private static final int LAVA_RADIUS = 4;   // horizontal
    private static final int LAVA_HEIGHT = 2;   // vertical
    private static final double REACH = 4.5D;

    private final NumberSetting rotationSpeed = add(new NumberSetting("Rotation speed", 45, 5, 180, 5));
    private final NumberSetting detourLength = add(new NumberSetting("Lava detour", 5, 2, 12, 1));
    private final NumberSetting detectRadius = add(new NumberSetting("Base detect radius", 4, 1, 8, 1));
    private final NumberSetting minHealth = add(new NumberSetting("Min health", 8, 0, 20, 1));
    private final BooleanSetting autoTool = add(new BooleanSetting("Auto tool", true));
    private final BooleanSetting stopAtDrops = add(new BooleanSetting("Stop at drops", true));

    private Phase phase = Phase.DESCENDING;
    private Direction direction = Direction.SOUTH;
    private BlockPos miningTarget;
    private BlockPos detourStart;
    private int lavaCooldown;
    private boolean wasNearLava;
    private int lavaTurns;
    private int minedSinceTurn;
    private int minedTotal;
    private int scanTimer;

    public TunnelBaseFinder() {
        super("Tunnel Base Finder", "Desce ate Y=-52 e minera um tunel, desviando de lava", Category.BASE_FINDING);
        instance = this;
    }

    // ------------------------------------------------------------------ ciclo de vida

    @Override
    public void onEnable() {
        phase = Phase.DESCENDING;
        miningTarget = null;
        detourStart = null;
        lavaCooldown = 0;
        wasNearLava = false;
        lavaTurns = 0;
        minedSinceTurn = 0;
        minedTotal = 0;
        scanTimer = 0;
        if (mc.player != null) {
            direction = Direction.fromYRot(mc.player.getYRot());
            if (direction.getAxis().isVertical()) direction = Direction.SOUTH;
        }
        releaseForward();
    }

    @Override
    public void onDisable() {
        releaseForward();
        if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
        miningTarget = null;
    }

    @Override
    public void onTick() {
        if (mc.player == null || mc.level == null || mc.gameMode == null) return;
        if (mc.screen != null || mc.player.isUsingItem()) {
            releaseForward();
            return;
        }
        if (mc.player.isDeadOrDying()) {
            setEnabled(false);
            return;
        }
        if (mc.player.getHealth() < minHealth.get()) {
            halt("Vida baixa, parando.");
            return;
        }

        if (lavaCooldown > 0) lavaCooldown--;

        // 1) base por perto?
        if (++scanTimer >= 4) {
            scanTimer = 0;
            BlockPos found = findBaseIndicator();
            if (found != null) {
                halt("Possivel base encontrada em " + found.getX() + " " + found.getY() + " " + found.getZ() + "!");
                return;
            }
        }

        // 2) lava por perto (so reage na "borda": quando a lava aparece)
        boolean nearLava = hasNearbyLava();
        if (!nearLava) wasNearLava = false;
        else if (!wasNearLava && lavaCooldown == 0) {
            wasNearLava = true;
            handleLava();
            return;
        }

        // 3) fase atual
        switch (phase) {
            case DESCENDING -> descend();
            case DETOUR -> {
                if (detourStart != null && manhattanXZ(mc.player.blockPosition(), detourStart) >= detourLength.get()) {
                    phase = Phase.DESCENDING;
                    detourStart = null;
                    releaseForward();
                    return;
                }
                tunnelStep();
            }
            case TUNNELING -> tunnelStep();
        }
    }

    // ------------------------------------------------------------------ fases

    private void descend() {
        releaseForward();
        BlockPos feet = mc.player.blockPosition();
        if (feet.getY() <= TARGET_Y) {
            phase = Phase.TUNNELING;
            return;
        }
        if (!mc.player.onGround()) return; // espera cair no buraco

        BlockPos below = feet.below();
        BlockState state = mc.level.getBlockState(below);
        if (state.isAir()) return;
        if (!state.getFluidState().isEmpty()) {
            if (state.getFluidState().is(FluidTags.LAVA)) handleLava();
            else halt("Fluido abaixo, parando.");
            return;
        }
        mine(below);
    }

    private void tunnelStep() {
        BlockPos feet = mc.player.blockPosition();
        BlockPos lower = feet.relative(direction);
        BlockPos upper = lower.above();

        if (adjacentToLava(lower) || adjacentToLava(upper)) {
            handleLava();
            return;
        }
        if (!mc.level.getFluidState(lower).isEmpty() || !mc.level.getFluidState(upper).isEmpty()) {
            halt("Agua a frente, parando.");
            return;
        }

        if (!mc.level.getBlockState(lower).isAir()) {
            releaseForward();
            mine(lower);
            return;
        }
        if (!mc.level.getBlockState(upper).isAir()) {
            releaseForward();
            mine(upper);
            return;
        }

        // caminho livre
        if (stopAtDrops.get() && mc.level.getBlockState(lower.below()).isAir()
                && mc.level.getBlockState(lower.below(2)).isAir()
                && mc.level.getBlockState(lower.below(3)).isAir()) {
            halt("Queda a frente, parando.");
            return;
        }
        walkForward();
    }

    // ------------------------------------------------------------------ mineracao (fluxo vanilla)

    private void mine(BlockPos pos) {
        BlockState state = mc.level.getBlockState(pos);
        if (state.isAir()) return;
        if (adjacentToLava(pos)) {
            handleLava();
            return;
        }
        if (state.getDestroySpeed(mc.level, pos) < 0.0F) {
            halt("Bloco inquebravel a frente, parando.");
            return;
        }

        Vec3 eye = mc.player.getEyePosition();
        Vec3 center = Vec3.atCenterOf(pos);
        if (eye.distanceToSqr(center) > REACH * REACH) return;

        // 1) vira a cabeca ate o bloco (limitado por "Rotation speed")
        double dx = center.x - eye.x;
        double dy = center.y - eye.y;
        double dz = center.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = horizontal < 0.1D
                ? mc.player.getYRot() // quase em cima: nao mexe no yaw (evita giro louco)
                : (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0D);
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
        if (!rotateTo(yaw, pitch)) return; // ainda girando

        // 2) confirma com raycast que o bloco esta visivel e pega a face real
        BlockHitResult hit = mc.level.clip(new ClipContext(
                eye, center, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, mc.player));
        Direction face = direction.getOpposite();
        if (hit.getType() == HitResult.Type.BLOCK) {
            if (!hit.getBlockPos().equals(pos)) return; // tem outro bloco na frente; espera ele sumir
            face = hit.getDirection();
        }

        // 3) ferramenta
        if (autoTool.get()) selectBestTool(state);

        // 4) quebra pelo mesmo caminho do clique do mouse
        if (miningTarget == null || !miningTarget.equals(pos)) {
            if (miningTarget != null && mc.level.getBlockState(miningTarget).isAir()) countMined();
            miningTarget = pos.immutable();
        }
        if (mc.gameMode.continueDestroyBlock(pos, face)) {
            mc.player.swing(InteractionHand.MAIN_HAND);
        }
        if (mc.level.getBlockState(pos).isAir()) {
            countMined();
            miningTarget = null;
        }
    }

    private void countMined() {
        minedTotal++;
        if (++minedSinceTurn >= 8) {
            minedSinceTurn = 0;
            lavaTurns = 0; // andou o bastante: zera o contador de desvios
        }
    }

    private void selectBestTool(BlockState state) {
        int cur = InvUtil.selectedSlot();
        int best = cur;
        float bestSpeed = mc.player.getInventory().getItem(cur).getDestroySpeed(state);
        for (int i = 0; i < 9; i++) {
            float sp = mc.player.getInventory().getItem(i).getDestroySpeed(state);
            if (sp > bestSpeed + 0.01F) {
                best = i;
                bestSpeed = sp;
            }
        }
        if (best != cur) InvUtil.selectSlot(best);
    }

    // ------------------------------------------------------------------ movimento / rotacao

    private void walkForward() {
        if (miningTarget != null) {
            mc.gameMode.stopDestroyBlock();
            miningTarget = null;
        }
        boolean aligned = rotateTo(direction.toYRot(), 0.0F);
        mc.options.keyUp.setDown(aligned);
        mc.options.keyDown.setDown(false);
        mc.options.keyLeft.setDown(false);
        mc.options.keyRight.setDown(false);
    }

    /** Gira ate o alvo com no maximo "Rotation speed" graus por tick. Retorna true quando chegou. */
    private boolean rotateTo(float yaw, float pitch) {
        float cy = mc.player.getYRot();
        float cp = mc.player.getXRot();
        float dyaw = Mth.wrapDegrees(yaw - cy);
        float dpitch = pitch - cp;
        float max = (float) rotationSpeed.get();
        mc.player.setYRot(cy + Mth.clamp(dyaw, -max, max));
        mc.player.setXRot(Mth.clamp(cp + Mth.clamp(dpitch, -max, max), -90.0F, 90.0F));
        return Math.abs(dyaw) <= max && Math.abs(dpitch) <= max;
    }

    private void releaseForward() {
        if (mc.options == null) return;
        mc.options.keyUp.setDown(false);
        mc.options.keyDown.setDown(false);
        mc.options.keyLeft.setDown(false);
        mc.options.keyRight.setDown(false);
    }

    // ------------------------------------------------------------------ lava

    private boolean hasNearbyLava() {
        BlockPos c = mc.player.blockPosition();
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int x = -LAVA_RADIUS; x <= LAVA_RADIUS; x++) {
            for (int y = -LAVA_HEIGHT; y <= LAVA_HEIGHT; y++) {
                for (int z = -LAVA_RADIUS; z <= LAVA_RADIUS; z++) {
                    p.set(c.getX() + x, c.getY() + y, c.getZ() + z);
                    if (mc.level.getFluidState(p).is(FluidTags.LAVA)) return true;
                }
            }
        }
        return false;
    }

    /** Lava no proprio bloco ou em qualquer vizinho direto (ela escorreria para o tunel ao quebrar). */
    private boolean adjacentToLava(BlockPos pos) {
        if (mc.level.getFluidState(pos).is(FluidTags.LAVA)) return true;
        for (Direction d : Direction.values()) {
            if (mc.level.getFluidState(pos.relative(d)).is(FluidTags.LAVA)) return true;
        }
        return false;
    }

    private int lavaOnPath(BlockPos origin, Direction dir, int steps) {
        int count = 0;
        for (int s = 1; s <= steps; s++) {
            BlockPos probe = origin.relative(dir, s);
            for (int dy = -1; dy <= 2; dy++) {
                if (mc.level.getFluidState(probe.above(dy)).is(FluidTags.LAVA)) count++;
            }
        }
        return count;
    }

    /** Interrompe a escavacao e escolhe a direcao horizontal com menos lava nos proximos 4 blocos. */
    private void handleLava() {
        releaseForward();
        if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
        miningTarget = null;

        if (++lavaTurns > 10) {
            halt("Lava demais ao redor, parando por seguranca.");
            return;
        }

        BlockPos origin = mc.player.blockPosition();
        Direction[] choices = { direction.getClockWise(), direction.getCounterClockWise(), direction.getOpposite() };
        Direction best = null;
        int bestLava = Integer.MAX_VALUE;
        for (Direction c : choices) {
            int lava = lavaOnPath(origin, c, 4);
            if (lava < bestLava) {
                bestLava = lava;
                best = c;
            }
        }
        if (best == null || bestLava > 0) {
            halt("Sem rota segura contra a lava, parando.");
            return;
        }

        direction = best;
        lavaCooldown = 30;
        if (phase == Phase.DESCENDING) {
            phase = Phase.DETOUR;
            detourStart = origin;
        }
        mc.player.displayClientMessage(Component.literal("[Tunnel Base Finder] Lava detectada: mudando de direcao."), true);
    }

    // ------------------------------------------------------------------ deteccao de base

    private BlockPos findBaseIndicator() {
        int r = (int) detectRadius.get();
        BlockPos c = mc.player.blockPosition();
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int x = -r; x <= r; x++) {
            for (int y = -r; y <= r; y++) {
                for (int z = -r; z <= r; z++) {
                    p.set(c.getX() + x, c.getY() + y, c.getZ() + z);
                    if (isBaseIndicator(mc.level.getBlockState(p))) return p.immutable();
                }
            }
        }
        return null;
    }

    private boolean isBaseIndicator(BlockState state) {
        if (state.isAir()) return false;
        // Sculk tem entidade de bloco mas e natural (Ancient City, ~Y -51): nao conta como base.
        if (state.is(Blocks.SCULK_SENSOR) || state.is(Blocks.CALIBRATED_SCULK_SENSOR)
                || state.is(Blocks.SCULK_SHRIEKER) || state.is(Blocks.SCULK_CATALYST)) return false;
        return state.hasBlockEntity()
                || state.is(Blocks.CRAFTING_TABLE)
                || state.is(Blocks.FURNACE)
                || state.is(Blocks.BLAST_FURNACE)
                || state.is(Blocks.SMOKER)
                || state.is(Blocks.ANVIL)
                || state.is(Blocks.CHIPPED_ANVIL)
                || state.is(Blocks.DAMAGED_ANVIL)
                || state.is(Blocks.ENCHANTING_TABLE)
                || state.is(Blocks.LOOM)
                || state.is(Blocks.CARTOGRAPHY_TABLE)
                || state.is(Blocks.SMITHING_TABLE)
                || state.is(Blocks.STONECUTTER)
                || state.is(Blocks.GRINDSTONE);
    }

    // ------------------------------------------------------------------ util

    private static int manhattanXZ(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ());
    }

    private void halt(String msg) {
        if (mc.player != null) {
            mc.player.displayClientMessage(Component.literal("[Tunnel Base Finder] " + msg), false);
        }
        setEnabled(false);
    }

    public static void renderOverlay(GuiGraphics graphics) {
        if (instance == null || !instance.isEnabled() || mc.player == null) return;
        String state = switch (instance.phase) {
            case DESCENDING -> "Descendo para Y=" + TARGET_Y + " (Y atual " + mc.player.blockPosition().getY() + ")";
            case DETOUR -> "Desviando de lava";
            case TUNNELING -> "Minerando " + instance.direction.getName();
        };
        graphics.drawString(mc.font,
                "Tunnel Base Finder: " + state + " | blocos: " + instance.minedTotal, 4, 208, 0xFFFF5555);
    }
}
