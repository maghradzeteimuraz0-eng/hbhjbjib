package ghasthunter;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.mob.GhastEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import org.lwjgl.glfw.GLFW;

import java.util.*;
import java.util.function.Predicate;

/**
 * Ghast Hunter - press G to toggle.
 * Finds ghasts within 100 blocks, flies around walls to them, kills them,
 * eats golden apples, refills broken magma blocks, dumps loot in /ec.
 * Needs flight (creative / server fly) to move.
 */
public class GhastHunter implements ClientModInitializer {

    // ---- settings ----
    static final double RANGE = 100;
    static final float EAT_HEALTH = 12f;       // 6 hearts
    static final int EAT_FOOD = 10;            // 50% hunger bar
    static final double ATTACK_REACH = 2.9;
    static final double FLY_SPEED = 0.55;
    static final double SPRINT_SPEED = 1.0;     // used while sprinting (ctrl+W)
    static final boolean SPRINT = true;
    static final int MAX_NODES = 6000;
    static final int MAGMA_SCAN_RADIUS = 24;
    static final int DEPOSIT_AT = 64;          // tears + gunpowder carried
    static final int LOW_FREE_SLOTS = 3;

    private final Random rng = new Random();
    private MinecraftClient mc;
    private KeyBinding toggleKey;
    private boolean enabled;

    private int cooldown, atkDelay, replan, scanTimer;
    private List<Vec3d> path = new ArrayList<>();

    private final Set<BlockPos> magma = new LinkedHashSet<>();

    private boolean eating, eatStarted;
    private int eatTicks;

    private enum Ec { NONE, WAIT_OPEN, MOVING }
    private Ec ec = Ec.NONE;
    private int ecTimer;
    private long lastEcTick = -10000;
    private final Set<Integer> ecTried = new HashSet<>();
    private long tickCount;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.ghasthunter.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_G,
                KeyBinding.Category.create(Identifier.of("ghasthunter", "main"))));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    // ------------------------------------------------------------------ main loop

    private void tick(MinecraftClient c) {
        mc = c;
        ClientPlayerEntity p = c.player;
        ClientWorld w = c.world;

        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            if (!enabled) stop(c);
            if (p != null) p.sendMessage(Text.literal("Ghast hunter " + (enabled ? "on" : "off")), true);
        }
        if (!enabled || p == null || w == null || c.interactionManager == null) return;
        if (!p.getAbilities().allowFlying) {
            enabled = false;
            p.sendMessage(Text.literal("Ghast hunter needs flight"), true);
            return;
        }

        tickCount++;
        if (cooldown > 0) cooldown--;
        if (atkDelay > 0) atkDelay--;
        scanMagma(p, w);

        if (handleEnderChest(c, p)) return;
        if (c.currentScreen != null) return;
        if (handleEating(c, p)) return;

        p.getAbilities().flying = true;

        if (tryRepair(c, p, w, false)) return;

        GhastEntity ghast = nearestGhast(p, w);
        if (ghast != null) {
            hunt(c, p, w, ghast);
            return;
        }

        ItemEntity loot = nearestLoot(p, w);
        if (loot != null) {
            Vec3d lp = loot.getPos();
            navigate(p, w, lp, b -> b.getSquaredDistance(lp) < 1.5);
            return;
        }

        if (tryRepair(c, p, w, true)) return;

        if (shouldDeposit(p) && tickCount - lastEcTick > 600) {
            lastEcTick = tickCount;
            p.networkHandler.sendChatCommand("ec");
            ec = Ec.WAIT_OPEN;
            ecTimer = 0;
            ecTried.clear();
            return;
        }
        hover(p);
    }

    private void stop(MinecraftClient c) {
        c.options.useKey.setPressed(false);
        c.options.sprintKey.setPressed(false);
        eating = false;
        ec = Ec.NONE;
        path.clear();
    }

    // ------------------------------------------------------------------ hunting

    private GhastEntity nearestGhast(ClientPlayerEntity p, ClientWorld w) {
        GhastEntity best = null;
        double bd = RANGE * RANGE;
        for (GhastEntity g : w.getEntitiesByClass(GhastEntity.class, p.getBoundingBox().expand(RANGE), gh -> gh.isAlive())) {
            double d = g.squaredDistanceTo(p);
            if (d < bd) { bd = d; best = g; }
        }
        return best;
    }

    private void hunt(MinecraftClient c, ClientPlayerEntity p, ClientWorld w, GhastEntity g) {
        int sw = swordSlot(c, p);
        if (sw == -2) { hover(p); return; }
        if (sw >= 0) p.getInventory().setSelectedSlot(sw);

        Box gb = g.getBoundingBox();
        Vec3d eye = p.getEyePos();
        Vec3d near = closest(gb, eye);
        boolean clear = visible(w, p, eye, near);
        double dist = eye.distanceTo(near);

        if (dist <= ATTACK_REACH && clear) {
            hover(p);
            float rem = lookAt(p, gb.getCenter());
            // only ever hit the ghast itself, never fireballs, so nothing gets reflected into the magma
            if (rem < 12 && atkDelay <= 0 && p.getAttackCooldownProgress(0.5f) >= 0.96f) {
                c.interactionManager.attackEntity(p, g);
                p.swingHand(Hand.MAIN_HAND);
                atkDelay = rng.nextInt(3);
            }
            return;
        }

        lookAt(p, gb.getCenter());
        Vec3d center = gb.getCenter();
        navigate(p, w, center, cell -> {
            Vec3d e = new Vec3d(cell.getX() + 0.5, cell.getY() + 1.62, cell.getZ() + 0.5);
            Vec3d n = closest(gb, e);
            return e.distanceTo(n) <= ATTACK_REACH - 0.5 && visible(w, p, e, n);
        });
    }

    private boolean visible(ClientWorld w, ClientPlayerEntity p, Vec3d from, Vec3d to) {
        return w.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE, p)).getType() == HitResult.Type.MISS;
    }

    private static Vec3d closest(Box b, Vec3d v) {
        return new Vec3d(MathHelper.clamp(v.x, b.minX, b.maxX),
                MathHelper.clamp(v.y, b.minY, b.maxY),
                MathHelper.clamp(v.z, b.minZ, b.maxZ));
    }

    private ItemEntity nearestLoot(ClientPlayerEntity p, ClientWorld w) {
        ItemEntity best = null;
        double bd = 1e9;
        for (ItemEntity e : w.getEntitiesByClass(ItemEntity.class, p.getBoundingBox().expand(40),
                e -> (e.getStack().isOf(Items.GHAST_TEAR) || e.getStack().isOf(Items.GUNPOWDER))
                        && w.getFluidState(e.getBlockPos()).isEmpty())) {
            double d = e.squaredDistanceTo(p);
            if (d < bd) { bd = d; best = e; }
        }
        return best;
    }

    // ------------------------------------------------------------------ eating

    private boolean handleEating(MinecraftClient c, ClientPlayerEntity p) {
        if (eating) {
            eatTicks++;
            boolean using = p.isUsingItem();
            if (using) eatStarted = true;
            if ((eatStarted && !using) || eatTicks > 80) {
                eating = false;
                c.options.useKey.setPressed(false);
                cooldown = 6 + rng.nextInt(6);
                return false;
            }
            c.options.useKey.setPressed(true);
            hover(p);
            return true;
        }
        boolean hungry = p.getHealth() <= EAT_HEALTH || p.getHungerManager().getFoodLevel() <= EAT_FOOD;
        if (!hungry || cooldown > 0) return false;

        int slot = findHotbar(c, p, s -> s.isOf(Items.GOLDEN_APPLE));
        if (slot == -1) slot = findHotbar(c, p, s -> s.isOf(Items.ENCHANTED_GOLDEN_APPLE));
        if (slot == -1) return false;
        if (slot == -2) { hover(p); return true; }
        p.getInventory().setSelectedSlot(slot);
        eating = true;
        eatStarted = false;
        eatTicks = 0;
        return true;
    }

    // ------------------------------------------------------------------ magma repair

    private void scanMagma(ClientPlayerEntity p, ClientWorld w) {
        if (--scanTimer > 0) return;
        scanTimer = 30;
        BlockPos o = p.getBlockPos();
        int r = MAGMA_SCAN_RADIUS;
        for (BlockPos b : BlockPos.iterate(o.add(-r, -r / 2, -r), o.add(r, r / 2, r))) {
            if (w.getBlockState(b).isOf(Blocks.MAGMA_BLOCK) && magma.size() < 20000) magma.add(b.toImmutable());
        }
    }

    private BlockPos nextMissingMagma(ClientPlayerEntity p, ClientWorld w) {
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        Iterator<BlockPos> it = magma.iterator();
        while (it.hasNext()) {
            BlockPos b = it.next();
            if (!w.isChunkLoaded(b)) continue;
            BlockState s = w.getBlockState(b);
            if (s.isOf(Blocks.MAGMA_BLOCK)) continue;
            if (s.isAir() || s.isReplaceable()) {
                if (supportDir(w, b) == null) continue;
                double d = b.getSquaredDistance(p.getPos());
                if (d < bd) { bd = d; best = b; }
            } else {
                it.remove(); // something else is there now, leave it alone
            }
        }
        return best;
    }

    /** direction from the hole towards a solid neighbour we can click on (normal placement, no air place) */
    private Direction supportDir(ClientWorld w, BlockPos t) {
        for (Direction d : Direction.values()) {
            BlockPos n = t.offset(d);
            BlockState s = w.getBlockState(n);
            if (!s.isAir() && !s.isReplaceable() && !s.getCollisionShape(w, n).isEmpty()) return d;
        }
        return null;
    }

    private boolean tryRepair(MinecraftClient c, ClientPlayerEntity p, ClientWorld w, boolean allowMove) {
        BlockPos t = nextMissingMagma(p, w);
        if (t == null) return false;
        if (!allowMove && cooldown > 0) return false;

        Direction dir = supportDir(w, t);
        if (dir == null) return false;
        BlockPos nb = t.offset(dir);
        Direction face = dir.getOpposite();
        Vec3d hit = Vec3d.ofCenter(nb).add(face.getOffsetX() * 0.5, face.getOffsetY() * 0.5, face.getOffsetZ() * 0.5);

        if (p.getEyePos().distanceTo(hit) > 4.4) {
            if (!allowMove) return false;
            Vec3d tc = Vec3d.ofCenter(t);
            navigate(p, w, tc, cell -> new Vec3d(cell.getX() + 0.5, cell.getY() + 1.62, cell.getZ() + 0.5).distanceTo(hit) <= 3.6);
            return true;
        }

        if (p.getBoundingBox().intersects(new Box(t))) { // we're standing in the hole, step out
            p.setVelocity(p.getVelocity().add(0, 0.15, 0));
            return true;
        }

        int slot = findHotbar(c, p, s -> s.isOf(Items.MAGMA_BLOCK));
        if (slot == -1) return false;
        if (slot == -2) { hover(p); return true; }
        p.getInventory().setSelectedSlot(slot);
        hover(p);
        float rem = lookAt(p, hit);
        if (rem < 6 && cooldown <= 0) {
            c.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(hit, face, nb, false));
            p.swingHand(Hand.MAIN_HAND);
            cooldown = 2 + rng.nextInt(3);
        }
        return true;
    }

    // ------------------------------------------------------------------ ender chest

    private boolean shouldDeposit(ClientPlayerEntity p) {
        int carry = 0, free = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = p.getInventory().getStack(i);
            if (s.isEmpty()) free++;
            else if (s.isOf(Items.GHAST_TEAR) || s.isOf(Items.GUNPOWDER)) carry += s.getCount();
        }
        return carry >= DEPOSIT_AT || (carry > 0 && free <= LOW_FREE_SLOTS);
    }

    private boolean handleEnderChest(MinecraftClient c, ClientPlayerEntity p) {
        if (ec == Ec.NONE) return false;
        ecTimer++;
        boolean open = p.currentScreenHandler instanceof GenericContainerScreenHandler h
                && h != p.playerScreenHandler && h.getRows() == 3;
        if (ec == Ec.WAIT_OPEN) {
            if (open) { ec = Ec.MOVING; ecTimer = 0; }
            else if (ecTimer > 100) ec = Ec.NONE;
            hover(p);
            return true;
        }
        if (!open) { ec = Ec.NONE; return false; }
        hover(p);
        if (ecTimer % (2 + rng.nextInt(2)) != 0) return true;

        GenericContainerScreenHandler h = (GenericContainerScreenHandler) p.currentScreenHandler;
        for (int i = h.getRows() * 9; i < h.slots.size(); i++) {
            if (ecTried.contains(i)) continue;
            ItemStack s = h.getSlot(i).getStack();
            if (s.isOf(Items.GHAST_TEAR) || s.isOf(Items.GUNPOWDER)) {
                ecTried.add(i);
                c.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, p);
                return true;
            }
        }
        p.closeHandledScreen();
        ec = Ec.NONE;
        cooldown = 10;
        return true;
    }

    // ------------------------------------------------------------------ inventory helpers

    /** hotbar index, -1 if not found, -2 if it was just swapped in (try again next tick) */
    private int findHotbar(MinecraftClient c, ClientPlayerEntity p, Predicate<ItemStack> pr) {
        for (int i = 0; i < 9; i++) if (pr.test(p.getInventory().getStack(i))) return i;
        for (int i = 9; i < 36; i++) {
            if (pr.test(p.getInventory().getStack(i))) {
                c.interactionManager.clickSlot(p.playerScreenHandler.syncId, i, 8, SlotActionType.SWAP, p);
                cooldown = 4;
                return -2;
            }
        }
        return -1;
    }

    private int swordSlot(MinecraftClient c, ClientPlayerEntity p) {
        Item[] order = {Items.NETHERITE_SWORD, Items.DIAMOND_SWORD, Items.IRON_SWORD,
                Items.STONE_SWORD, Items.GOLDEN_SWORD, Items.WOODEN_SWORD};
        for (Item it : order)
            for (int i = 0; i < 9; i++) if (p.getInventory().getStack(i).isOf(it)) return i;
        return findHotbar(c, p, s -> s.isIn(ItemTags.SWORDS));
    }

    // ------------------------------------------------------------------ movement

    private void hover(ClientPlayerEntity p) {
        if (mc != null) mc.options.sprintKey.setPressed(false);
        p.setVelocity(p.getVelocity().multiply(0.7));
    }

    /** turns smoothly and a bit unevenly; returns roughly how many degrees are still left to turn */
    private float lookAt(ClientPlayerEntity p, Vec3d t) {
        Vec3d d = t.subtract(p.getEyePos());
        double h = Math.sqrt(d.x * d.x + d.z * d.z);
        float ty = (float) (MathHelper.atan2(d.z, d.x) * 57.29577951) - 90f;
        float tp = (float) -(MathHelper.atan2(d.y, h) * 57.29577951);
        float dy = MathHelper.wrapDegrees(ty - p.getYaw());
        float dp = tp - p.getPitch();
        float step = 8 + rng.nextFloat() * 12;
        p.setYaw(p.getYaw() + MathHelper.clamp(dy, -step, step));
        p.setPitch(MathHelper.clamp(p.getPitch() + MathHelper.clamp(dp, -step * 0.6f, step * 0.6f), -90, 90));
        return Math.max(Math.max(0, Math.abs(dy) - step), Math.max(0, Math.abs(dp) - step * 0.6f));
    }

    private void navigate(ClientPlayerEntity p, ClientWorld w, Vec3d heur, Predicate<BlockPos> goal) {
        if (--replan <= 0 || path.isEmpty()) {
            path = astar(p, w, heur, goal);
            replan = 8 + rng.nextInt(5);
        }
        if (path.isEmpty()) { hover(p); return; }
        Vec3d pos = p.getPos();
        while (path.size() > 1 && pos.squaredDistanceTo(path.get(0)) < 0.5) path.remove(0);

        int pick = 0;
        for (int i = Math.min(path.size() - 1, 10); i > 0; i--) {
            if (sweepClear(p, w, pos, path.get(i))) { pick = i; break; }
        }
        Vec3d to = path.get(pick).subtract(pos);
        double len = to.length();
        if (len < 0.05) { hover(p); return; }
        boolean sprint = SPRINT && len > 4;
        if (mc != null) mc.options.sprintKey.setPressed(sprint);
        p.setSprinting(sprint);
        double speed = Math.min(sprint ? SPRINT_SPEED : FLY_SPEED, len * 0.5) * (0.92 + rng.nextDouble() * 0.12);
        Vec3d want = to.multiply(speed / len);
        p.setVelocity(p.getVelocity().lerp(want, 0.3));
    }

    private boolean sweepClear(ClientPlayerEntity p, ClientWorld w, Vec3d from, Vec3d to) {
        Vec3d d = to.subtract(from);
        int steps = Math.max(1, (int) Math.ceil(d.length() / 0.3));
        for (int i = 1; i <= steps; i++) {
            Vec3d pt = from.add(d.multiply(i / (double) steps));
            Box b = p.getBoundingBox().offset(pt.subtract(p.getPos()));
            if (w.getBlockCollisions(p, b).iterator().hasNext()) return false;
            BlockPos bp = BlockPos.ofFloored(pt);
            if (!w.getFluidState(bp).isEmpty() || !w.getFluidState(bp.up()).isEmpty()) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ pathfinding (goes around walls)

    private static final class Node {
        final BlockPos pos; final Node parent; final double g, h, f; boolean closed;
        Node(BlockPos pos, Node parent, double g, double h) {
            this.pos = pos; this.parent = parent; this.g = g; this.h = h; this.f = g + h * 1.2;
        }
    }

    private boolean passable(ClientWorld w, BlockPos pos) {
        return cellFree(w, pos) && cellFree(w, pos.up());
    }

    private boolean cellFree(ClientWorld w, BlockPos pos) {
        BlockState s = w.getBlockState(pos);
        return s.getCollisionShape(w, pos).isEmpty() && s.getFluidState().isEmpty()
                && !s.isOf(Blocks.FIRE) && !s.isOf(Blocks.SOUL_FIRE);
    }

    private List<Vec3d> astar(ClientPlayerEntity p, ClientWorld w, Vec3d heur, Predicate<BlockPos> goal) {
        BlockPos start = p.getBlockPos();
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(n -> n.f));
        HashMap<BlockPos, Node> seen = new HashMap<>();
        Node s = new Node(start, null, 0, Vec3d.ofCenter(start).distanceTo(heur));
        open.add(s);
        seen.put(start, s);
        Node best = s;
        int n = 0;
        while (!open.isEmpty() && n++ < MAX_NODES) {
            Node cur = open.poll();
            if (cur.closed) continue;
            cur.closed = true;
            if (goal.test(cur.pos)) { best = cur; break; }
            if (cur.h < best.h) best = cur;
            for (Direction d : Direction.values()) {
                BlockPos np = cur.pos.offset(d);
                if (np.getSquaredDistance(start) > 115 * 115) continue;
                if (!passable(w, np)) continue;
                double g = cur.g + 1;
                Node ex = seen.get(np);
                if (ex != null && ex.g <= g) continue;
                Node nn = new Node(np, cur, g, Vec3d.ofCenter(np).distanceTo(heur));
                seen.put(np, nn);
                open.add(nn);
            }
        }
        LinkedList<Vec3d> out = new LinkedList<>();
        for (Node k = best; k != null; k = k.parent)
            out.addFirst(new Vec3d(k.pos.getX() + 0.5, k.pos.getY(), k.pos.getZ() + 0.5));
        return new ArrayList<>(out);
    }
}
