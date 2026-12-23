package tr.kaktus;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Kaktüs farmı kurucu (skyblock, uçuşla). Sandıklardan kum, kaktüs ve ip alır; 200x200 gibi bir alanı kat kat kurar.
 *
 * Her sütun çiftinde düzen (E = (x+z) çift hücre, O = tek hücre), dikey 4'lük döngü: [KUM, KAKTÜS, BOŞ, İP]
 *   E sütunu kat y: P[y % 4]      O sütunu kat y: P[(y + 2) % 4]
 * Bu sayede kaktüsün yanında hep ip, büyüme hücresinin yanında hep kum olur; kum ipin üstünde durur.
 * Sohbete hiçbir şey yazılmaz. Komutlar: /kaktus ...   Tuş: Y (başlat/durdur)
 */
public class KaktusFarm implements ClientModInitializer {

    private static final int SAND = 0, CACTUS = 1, AIR = 2, STRING = 3;
    private static final String[] KIND = {"kum", "kaktus", "ip"};

    // ayar ve ilerleme
    private static int x1, z1, x2, z2, surfY;
    private static boolean has1 = false, has2 = false;
    private static final BlockPos[] chest = new BlockPos[3];
    private static int height = 40, speed = 1, delay = 2, take = 10;
    private static int level = 0, pass = 0, idx = 0, rounds = 0, placedInRound = 0;

    // çalışma durumu
    private static boolean running = false;
    private static String stopReason = "";
    private static String toast = null;
    private static long toastUntil = 0;
    private static long tickNo = 0;
    private static int cooldown = 0;
    private static int fails = 0, placedTotal = 0;
    private static BlockPos pendingPos = null;
    private static int pendingType = 0, pendingTries = 0;

    private enum Mode { BUILD, GO_CHEST, OPEN_CHEST, TAKE }
    private static Mode mode = Mode.BUILD;
    private static int needKind = 0, takeSlot = 0, taken = 0, openWait = 0, openTries = 0;

    private static KeyBinding toggleKey;

    @Override
    public void onInitializeClient() {
        load();
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.kaktus.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_Y, "category.kaktus"));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (toggleKey.wasPressed()) {
                if (running) stop("Durduruldu"); else start(mc);
            }
            tickNo++;
            if (running) {
                try {
                    tick(mc);
                } catch (Exception e) {
                    stop("Hata: " + e.getClass().getSimpleName());
                }
            }
        });
        HudRenderCallback.EVENT.register((ctx, tc) -> render(ctx));
        ClientCommandRegistrationCallback.EVENT.register((d, ra) -> d.register(ClientCommandManager.literal("kaktus")
                .then(ClientCommandManager.literal("kose").executes(c -> { setCorner(true); return 1; }))
                .then(ClientCommandManager.literal("karsi").executes(c -> { setCorner(false); return 1; }))
                .then(ClientCommandManager.literal("sandik")
                        .then(ClientCommandManager.argument("tur", StringArgumentType.word()).executes(c -> {
                            setChest(StringArgumentType.getString(c, "tur")); return 1;
                        })))
                .then(ClientCommandManager.literal("yukseklik")
                        .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 300)).executes(c -> {
                            height = IntegerArgumentType.getInteger(c, "n"); save(); show("Yükseklik: " + height + " kat", 3000); return 1;
                        })))
                .then(ClientCommandManager.literal("hiz")
                        .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 3)).executes(c -> {
                            speed = IntegerArgumentType.getInteger(c, "n"); save(); show("Hız: " + speed + "x", 3000); return 1;
                        })))
                .then(ClientCommandManager.literal("basla").executes(c -> { start(MinecraftClient.getInstance()); return 1; }))
                .then(ClientCommandManager.literal("durdur").executes(c -> { stop("Durduruldu"); return 1; }))
                .then(ClientCommandManager.literal("sifirla").executes(c -> {
                    level = 0; pass = 0; idx = 0; rounds = 0; placedInRound = 0; fails = 0; placedTotal = 0; save();
                    show("İlerleme sıfırlandı", 3000); return 1;
                }))
                .then(ClientCommandManager.literal("durum").executes(c -> { status(); return 1; }))));
    }

    // ---------- komutlar ----------

    private static BlockPos looked(MinecraftClient mc) {
        if (mc.crosshairTarget instanceof BlockHitResult b && b.getType() == HitResult.Type.BLOCK) return b.getBlockPos();
        return null;
    }

    private static void setCorner(boolean first) {
        MinecraftClient mc = MinecraftClient.getInstance();
        BlockPos b = looked(mc);
        if (b == null) { show("Bir bloğa bak (zemin bloğu)", 3000); return; }
        if (first) { x1 = b.getX(); z1 = b.getZ(); surfY = b.getY(); has1 = true; }
        else { x2 = b.getX(); z2 = b.getZ(); has2 = true; }
        save();
        if (has1 && has2) show("Alan: " + W() + " x " + D() + " · zemin Y=" + surfY, 4000);
        else show((first ? "1. köşe" : "2. köşe") + " ayarlandı: " + b.getX() + ", " + b.getZ(), 3000);
    }

    private static void setChest(String tur) {
        int k = tur.toLowerCase(Locale.ROOT).startsWith("kum") ? 0 : tur.toLowerCase(Locale.ROOT).startsWith("kak") ? 1
                : tur.toLowerCase(Locale.ROOT).startsWith("ip") ? 2 : -1;
        if (k < 0) { show("Tür: kum | kaktus | ip", 3000); return; }
        BlockPos b = looked(MinecraftClient.getInstance());
        if (b == null) { show("Bir sandığa bak", 3000); return; }
        chest[k] = b;
        save();
        show(KIND[k] + " sandığı: " + b.getX() + ", " + b.getY() + ", " + b.getZ(), 3000);
    }

    private static void status() {
        StringBuilder s = new StringBuilder();
        s.append(has1 && has2 ? "Alan " + W() + "x" + D() : "Alan yok").append(" · ").append(height).append(" kat · kat ")
                .append(level + 1).append(" · sandık ");
        for (int i = 0; i < 3; i++) s.append(chest[i] != null ? "✔" : "✘");
        show(s.toString(), 6000);
    }

    private static void start(MinecraftClient mc) {
        if (mc.player == null) return;
        if (!has1 || !has2) { show("Önce /kaktus kose ve /kaktus karsi", 4000); return; }
        for (int i = 0; i < 3; i++) if (chest[i] == null) { show("Sandık yok: /kaktus sandik " + KIND[i], 4000); return; }
        if (!mc.player.getAbilities().flying) { show("Önce uçuşu aç (çift zıpla)", 4000); return; }
        running = true;
        stopReason = "";
        mode = Mode.BUILD;
        pendingPos = null;
        cooldown = 0;
        show("Kaktüs farm başladı · kat " + (level + 1) + "/" + height, 3000);
    }

    private static void stop(String why) {
        running = false;
        stopReason = why;
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null) {
            mc.player.setVelocity(Vec3d.ZERO);
            if (mc.currentScreen instanceof GenericContainerScreen) mc.player.closeHandledScreen();
        }
        save();
        show(why, 6000);
    }

    // ---------- geometri ----------

    private static int minX() { return Math.min(x1, x2); }
    private static int minZ() { return Math.min(z1, z2); }
    private static int W() { return Math.abs(x1 - x2) + 1; }
    private static int D() { return Math.abs(z1 - z2) + 1; }

    private static int typeAt(int gx, int gz, int lvl) {
        int ph = ((gx + gz) & 1) == 0 ? lvl % 4 : (lvl + 2) % 4;
        return ph;   // 0 kum, 1 kaktüs, 2 boş, 3 ip
    }

    private static Block blockOf(int type) {
        return type == SAND ? Blocks.SAND : type == CACTUS ? Blocks.CACTUS : Blocks.TRIPWIRE;
    }

    private static Item itemOf(int type) {
        return type == SAND ? Items.SAND : type == CACTUS ? Items.CACTUS : Items.STRING;
    }

    private static boolean inPass(int type, int ps) {
        return ps == 0 ? (type == SAND || type == CACTUS) : type == STRING;
    }

    /** Sıradaki hücre: [x, z, type] ya da null (bitti). Yılan düzeninde, geçiş 0 = kum+kaktüs, geçiş 1 = ip. */
    private static int[] current(int limit) {
        int w = W(), total = w * D();
        int guard = 0;
        while (level < height) {
            while (pass <= 1) {
                while (idx < total) {
                    int r = idx / w, c = idx % w;
                    int gx = (r % 2 == 0) ? c : (w - 1 - c);
                    int t = typeAt(gx, r, level);
                    if (inPass(t, pass)) {
                        BlockPos pos = new BlockPos(minX() + gx, surfY + 1 + level, minZ() + r);
                        MinecraftClient mc = MinecraftClient.getInstance();
                        BlockState s = mc.world.getBlockState(pos);
                        if (s.isOf(blockOf(t))) { idx++; if (++guard > limit) return new int[]{-1, -1, -1}; continue; }
                        return new int[]{gx, r, t};
                    }
                    idx++;
                    if (++guard > limit) return new int[]{-1, -1, -1};
                }
                pass++;
                idx = 0;
            }
            // kat bitti: doğrulama turu (sunucu reddettiyse eksikleri tamamla)
            if (placedInRound > 0 && rounds < 2) { rounds++; placedInRound = 0; pass = 0; idx = 0; continue; }
            level++; pass = 0; idx = 0; rounds = 0; placedInRound = 0;
            save();
        }
        return null;
    }

    // ---------- ana döngü ----------

    private static void tick(MinecraftClient mc) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null || mc.interactionManager == null) return;
        if (p.isDead()) { stop("Öldün, durdu"); return; }
        if (!p.getAbilities().flying) { stop("Uçuş kapandı, durdu"); return; }
        if (mode == Mode.BUILD && mc.currentScreen != null) return;

        switch (mode) {
            case BUILD -> build(mc, p);
            case GO_CHEST -> goChest(mc, p);
            case OPEN_CHEST -> openChest(mc, p);
            case TAKE -> takeItems(mc, p);
        }
    }

    private static double maxSpeed() { return 0.28 + 0.07 * speed; }

    private static boolean moveTo(ClientPlayerEntity p, Vec3d t) {
        Vec3d d = t.subtract(p.getPos());
        double len = d.length();
        if (len < 0.12) { p.setVelocity(Vec3d.ZERO); return true; }
        double sp = Math.min(maxSpeed(), len * 0.6 + 0.03);
        p.setVelocity(d.multiply(sp / len));
        return false;
    }

    private static void build(MinecraftClient mc, ClientPlayerEntity p) {
        // önce son yerleştirmeyi doğrula
        if (pendingPos != null) {
            if (cooldown > 0) { cooldown--; return; }
            if (mc.world.getBlockState(pendingPos).isOf(blockOf(pendingType))) {
                pendingPos = null; idx++; placedTotal++; placedInRound++;
            } else if (++pendingTries >= 3) {
                pendingPos = null; idx++; fails++;
            } else {
                pendingPos = null;           // aynı hücreyi tekrar dene
            }
        }
        int[] cur = current(pendingTries > 0 ? 50 : 400);
        if (cur == null) { stop("Bitti: tüm katlar kuruldu"); return; }
        if (cur[2] < 0) return;               // atlama sınırı, sonraki tikte devam
        int type = cur[2];
        BlockPos pos = new BlockPos(minX() + cur[0], surfY + 1 + level, minZ() + cur[1]);
        BlockState here = mc.world.getBlockState(pos);
        if (!here.isAir()) { fails++; idx++; return; }

        // uçuş: hücrenin hemen üstünde dur
        Vec3d hover = new Vec3d(pos.getX() + 0.5, pos.getY() + 1.05, pos.getZ() + 0.5);
        Vec3d pp = p.getPos();
        double hd = Math.hypot(hover.x - pp.x, hover.z - pp.z);
        boolean near = hd < 1.1 && Math.abs(hover.y - pp.y) < 0.6;
        moveTo(p, hover);
        if (!near) return;
        if (cooldown > 0) { cooldown--; return; }

        // malzeme
        int slotIdx = type == SAND ? 0 : type == CACTUS ? 1 : 2;
        if (!ensureHotbar(p, itemOf(type), slotIdx)) {
            needKind = slotIdx;
            mode = Mode.GO_CHEST;
            openTries = 0;
            show(KIND[slotIdx] + " bitti, sandığa gidiliyor", 3000);
            return;
        }
        if (p.getInventory().getStack(slotIdx).isEmpty()) { cooldown = 2; return; }

        // tıklanacak yüz
        BlockPos support;
        Direction side;
        Vec3d hit;
        if (type == STRING) {
            support = null;
            side = null;
            hit = null;
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos nb = pos.offset(d);
                if (mc.world.getBlockState(nb).isOf(Blocks.CACTUS)) {
                    support = nb;
                    side = d.getOpposite();
                    hit = Vec3d.ofCenter(nb).add(side.getOffsetX() * 0.5, 0, side.getOffsetZ() * 0.5);
                    break;
                }
            }
            if (support == null) { fails++; idx++; return; }
        } else {
            support = pos.down();
            if (mc.world.getBlockState(support).isAir()) { fails++; idx++; return; }
            side = Direction.UP;
            hit = Vec3d.ofCenter(support).add(0, 0.5, 0);
        }
        if (p.getEyePos().distanceTo(hit) > 4.4) return;

        lookAt(p, hit);
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(hit, side, support, false));
        pendingPos = pos;
        pendingType = type;
        if (pendingTries > 0 && cooldown < 0) cooldown = 0;
        cooldown = Math.max(1, delay / Math.max(1, speed));
        if ((placedTotal & 63) == 0) save();
    }

    // ---------- envanter ----------

    private static int slotId(int invIndex) { return invIndex < 9 ? 36 + invIndex : invIndex; }

    private static int count(ClientPlayerEntity p, Item item) {
        int n = 0;
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < 36; i++) if (inv.getStack(i).isOf(item)) n += inv.getStack(i).getCount();
        return n;
    }

    private static boolean ensureHotbar(ClientPlayerEntity p, Item item, int hotbarIdx) {
        PlayerInventory inv = p.getInventory();
        if (inv.getStack(hotbarIdx).isOf(item)) { inv.setSelectedSlot(hotbarIdx); return true; }
        for (int j = 0; j < 36; j++) {
            if (inv.getStack(j).isOf(item)) {
                MinecraftClient mc = MinecraftClient.getInstance();
                mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, slotId(j), hotbarIdx, SlotActionType.SWAP, p);
                inv.setSelectedSlot(hotbarIdx);
                cooldown = 3;
                return true;
            }
        }
        return false;
    }

    private static int freeSlots(ClientPlayerEntity p) {
        int n = 0;
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < 36; i++) if (inv.getStack(i).isEmpty()) n++;
        return n;
    }

    // ---------- sandık ----------

    private static void goChest(MinecraftClient mc, ClientPlayerEntity p) {
        BlockPos c = chest[needKind];
        Vec3d hover = new Vec3d(c.getX() + 0.5, c.getY() + 1.1, c.getZ() + 0.5);
        if (!moveTo(p, hover)) return;
        Vec3d top = Vec3d.ofCenter(c).add(0, 0.5, 0);
        lookAt(p, top);
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, new BlockHitResult(top, Direction.UP, c, false));
        mode = Mode.OPEN_CHEST;
        openWait = 0;
    }

    private static void openChest(MinecraftClient mc, ClientPlayerEntity p) {
        p.setVelocity(Vec3d.ZERO);
        if (mc.currentScreen instanceof GenericContainerScreen) {
            mode = Mode.TAKE;
            takeSlot = 0;
            taken = 0;
            cooldown = 3;
            return;
        }
        if (++openWait > 30) {
            if (++openTries >= 4) { stop("Sandık açılmıyor (" + KIND[needKind] + ")"); return; }
            mode = Mode.GO_CHEST;
        }
    }

    private static void takeItems(MinecraftClient mc, ClientPlayerEntity p) {
        if (!(mc.currentScreen instanceof GenericContainerScreen gs)) { mode = Mode.BUILD; return; }
        if (cooldown > 0) { cooldown--; return; }
        GenericContainerScreenHandler h = gs.getScreenHandler();
        int n = h.getRows() * 9;
        Item item = itemOf(needKind == 0 ? SAND : needKind == 1 ? CACTUS : STRING);
        boolean done = taken >= take || freeSlots(p) == 0;
        if (!done) {
            while (takeSlot < n && !h.getSlot(takeSlot).getStack().isOf(item)) takeSlot++;
            if (takeSlot >= n) done = true;
            else {
                mc.interactionManager.clickSlot(h.syncId, takeSlot, 0, SlotActionType.QUICK_MOVE, p);
                takeSlot++;
                taken++;
                cooldown = 1;
                return;
            }
        }
        p.closeHandledScreen();
        mode = Mode.BUILD;
        cooldown = 5;
        if (taken == 0) stop("Sandık boş: " + KIND[needKind]);
    }

    // ---------- yardımcılar ----------

    private static void lookAt(ClientPlayerEntity p, Vec3d t) {
        Vec3d eye = p.getEyePos();
        double dx = t.x - eye.x, dy = t.y - eye.y, dz = t.z - eye.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        p.setYaw((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
        p.setPitch((float) -Math.toDegrees(Math.atan2(dy, h)));
    }

    private static void show(String msg, long ms) {
        toast = msg;
        toastUntil = System.currentTimeMillis() + ms;
    }

    private static void render(DrawContext ctx) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (toast != null && System.currentTimeMillis() < toastUntil) {
            ctx.drawTextWithShadow(mc.textRenderer, Text.literal(toast), 10, 20, 0xFFFFFFFF);
        }
        if (running && mc.player != null) {
            int total = W() * D();
            String s = "KAKTÜS FARM · kat " + (level + 1) + "/" + height + " · geçiş " + (pass + 1) + "/2 · " + idx + "/" + total
                    + " · " + placedTotal + " blok" + (fails > 0 ? " · hata " + fails : "")
                    + " · kum " + count(mc.player, Items.SAND) + " kaktüs " + count(mc.player, Items.CACTUS)
                    + " ip " + count(mc.player, Items.STRING);
            ctx.drawTextWithShadow(mc.textRenderer, Text.literal(s), 10, 8, 0xFF4CD964);
        } else if (!stopReason.isEmpty()) {
            ctx.drawTextWithShadow(mc.textRenderer, Text.literal(stopReason + " · kat " + (level + 1) + "/" + height), 10, 8, 0xFFE5534B);
        }
    }

    // ---------- kayıt ----------

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("kaktus.txt");
    }

    private static void save() {
        try {
            List<String> L = new ArrayList<>();
            L.add("# /kaktus komutlarıyla ayarlanır; elle de düzenlenebilir");
            L.add("has1=" + has1); L.add("x1=" + x1); L.add("z1=" + z1); L.add("surfy=" + surfY);
            L.add("has2=" + has2); L.add("x2=" + x2); L.add("z2=" + z2);
            for (int i = 0; i < 3; i++) if (chest[i] != null)
                L.add("sandik_" + KIND[i] + "=" + chest[i].getX() + "," + chest[i].getY() + "," + chest[i].getZ());
            L.add("yukseklik=" + height); L.add("hiz=" + speed); L.add("bekleme=" + delay); L.add("al=" + take);
            L.add("kat=" + level); L.add("gecis=" + pass); L.add("sira=" + idx);
            Files.write(file(), L);
        } catch (IOException ignored) {
        }
    }

    private static void load() {
        try {
            if (!Files.exists(file())) return;
            for (String l : Files.readAllLines(file())) {
                l = l.trim();
                if (l.isEmpty() || l.startsWith("#") || !l.contains("=")) continue;
                String k = l.substring(0, l.indexOf('=')).trim();
                String v = l.substring(l.indexOf('=') + 1).trim();
                try {
                    switch (k) {
                        case "has1" -> has1 = Boolean.parseBoolean(v);
                        case "has2" -> has2 = Boolean.parseBoolean(v);
                        case "x1" -> x1 = Integer.parseInt(v);
                        case "z1" -> z1 = Integer.parseInt(v);
                        case "x2" -> x2 = Integer.parseInt(v);
                        case "z2" -> z2 = Integer.parseInt(v);
                        case "surfy" -> surfY = Integer.parseInt(v);
                        case "yukseklik" -> height = Integer.parseInt(v);
                        case "hiz" -> speed = Math.max(1, Math.min(3, Integer.parseInt(v)));
                        case "bekleme" -> delay = Math.max(1, Integer.parseInt(v));
                        case "al" -> take = Math.max(1, Integer.parseInt(v));
                        case "kat" -> level = Integer.parseInt(v);
                        case "gecis" -> pass = Integer.parseInt(v);
                        case "sira" -> idx = Integer.parseInt(v);
                        default -> {
                            if (k.startsWith("sandik_")) {
                                String[] p = v.split(",");
                                BlockPos bp = new BlockPos(Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()), Integer.parseInt(p[2].trim()));
                                for (int i = 0; i < 3; i++) if (k.equals("sandik_" + KIND[i])) chest[i] = bp;
                            }
                        }
                    }
                } catch (RuntimeException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }
}
